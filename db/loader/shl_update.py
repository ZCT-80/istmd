#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
SHL (Sussex-Huawei Locomotion) preview veri setini TimescaleDB'ye yükler.

TRIP TANIMI
Bir trip = bir yolculuk: kişinin bir yerden bir yere gidişi. Aktarmalar ve
yürüyüşler aynı trip'in parçasıdır. Label.txt'teki etiketlerden şöyle çıkarılır:
  - Hareket etiketleri (Walk, Run, Bike, Car, Bus, Train, Subway) yolculuğu oluşturur.
  - Arada --max-gap-min dakikadan (varsayılan 10) kısa duraklamalar (Still ya da
    etiketsiz; ör. durakta bekleme) yolculuğu bölmez.
  - Daha uzun bir duraklama yolculuğu bitirir.
  - --min-trip-min dakikadan (varsayılan 5) kısa yolculuklar sayılmaz.
Trip dışında kalan veriler (evde/ofiste durma vb.) yüklenmez.

Kullanım:

    python shl_update.py SHLDataset_preview_v1 --list-trips
    python shl_update.py SHLDataset_preview_v1 --port 5434 --dbname istmd --user postgres --only User1/220617 --tables battery,location
    python shl_update.py SHLDataset_preview_v1 --port 5434 --dbname istmd --user postgres

Özellikler
- --list-trips veritabanına bağlanmadan bulunan yolculukları listeler.
- users / trips / recording_sessions satırlarını üretir: her trip için telefon
  konumu başına (hand, bag, hips, torso) bir oturum.
- Her dosya tek bir transaction içinde COPY ile yüklenir: ya tamamı girer ya hiçbiri.
- Tekrar çalıştırmak güvenlidir: verisi zaten olan (dosya, tablo) çiftleri atlanır.
  DİKKAT: --max-gap-min / --min-trip-min değerlerini veri yükledikten sonra
  değiştirme; trip sınırları değişir. Önce veritabanını sıfırla.
- --dry-run veritabanına hiç bağlanmaz; yalnızca dosyaları okuyup satır sayar.
- --max-trips N her kayıttan yalnızca en kısa N yolculuğu yükler (inceleme için
  küçük örnek). Tam yükleme yapılmış bir veritabanında kullanma; ayrı bir
  veritabanına yükle.
- --reset yüklemeden önce bütün trip / oturum / sensör verisini siler (sabit
  tablolar kalır). Trip kuralını değiştireceksen ya da yarım / karışık bir
  yüklemeyi düzeltmek istiyorsan bununla başla.
- Veritabanında aynı kayıt için farklı sınırlarla (başka trip kuralıyla)
  açılmış trip varsa o kayıt yüklenmez; karışık veri oluşmaz.

DOKÜMAN (doc_dataset.pdf) İLE VERİ ARASINDAKİ FARKLAR
- <position>_Cells.txt: alan sırası dokümandaki gibi değil. Dosyalardaki gerçek
  düzen CELL_FIELDS'te; 2147483647 (Android'de "bilinmiyor") NULL yazılır.
- <position>_Motion.txt: User1'in 110517 sonrası kayıtlarında irtifa ve
  sıcaklık sütunları 0 (doküman 3.2). Ölçüm olmadığı için NULL yazılır.
- Label.txt: sütun sırası doküman 3.11'deki gibi (trafik, tünel, sosyal);
  sayfa 2'deki özet sıra yanlış. Yemek etiketi (8. sütun) ve DeprCells
  dosyaları için veritabanında yer yok, yüklenmez.
"""
import argparse
import bisect
import getpass
import json
import math
import os
import sys
import time
import uuid
from datetime import datetime, timedelta, timezone

EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)
NULL = "\\N"
DATASET_SOURCE = "SHL_Original"
SAMPLING_RATE_HZ = 100
POSITIONS = ["hand", "bag", "hips", "torso"]
BATCH_LINES = 5000
OUTSIDE = object()          # satır hiçbir trip'e düşmüyor
DAY_MS = 86400000.0

# SHL dokümantasyonundaki etiket ID'leri (0 = Null -> veritabanında NULL)
EXPECT_COARSE = {1: "still", 2: "walk", 3: "run", 4: "bike", 5: "car",
                 6: "bus", 7: "train", 8: "subway"}
EXPECT_FINE = {1: "still;stand;outside", 2: "still;stand;inside",
               3: "still;sit;outside", 4: "still;sit;inside",
               5: "walking;outside", 6: "walking;inside", 7: "run", 8: "bike",
               9: "car;driver", 10: "car;passenger", 11: "bus;stand",
               12: "bus;sit", 13: "bus;up;stand", 14: "bus;up;sit",
               15: "train;stand", 16: "train;sit", 17: "subway;stand",
               18: "subway;sit"}
EXPECT_ROAD = {1: "city", 2: "motorway", 3: "countryside", 4: "dirtroad"}

# <position>_Cells.txt içindeki gerçek alan sırası (tipten sonra gelenler).
# Doküman 3.9'daki LTE / GSM sırası dosyalarla uyuşmuyor; bu sıra User1-3'ün
# bütün dosyalarında doğrulandı (LTE 9, GSM 8, WCDMA 9 alan).
CELL_FIELDS = {
    "LTE": ("registered", "ci", "mcc", "mnc", "pci", "tac", "asu", "dbm", "level"),
    "GSM": ("registered", "cid", "lac", "mcc", "mnc", "asu", "dbm", "level"),
    "WCDMA": ("registered", "cid", "lac", "mcc", "mnc", "psc", "asu", "dbm", "level"),
}
CELL_UNKNOWN = 2147483647     # Android Integer.MAX_VALUE = değer yok

DATA_TABLES = ["imu_data", "label_streams", "location_data", "gps_data", "wifi_data",
               "cell_data", "api_activity_data", "battery_data", "ambient_data"]


# ----------------------------------------------------------------------------
# Küçük yardımcılar
# ----------------------------------------------------------------------------
def dt(ms):
    return EPOCH + timedelta(milliseconds=ms)


def ts(ms):
    """Unix epoch milisaniye -> 'YYYY-MM-DD HH:MM:SS.ffffff+00:00'"""
    return (EPOCH + timedelta(milliseconds=ms)).isoformat(sep=" ")


def to_float(s):
    try:
        v = float(s)
    except ValueError:
        return None
    return v if math.isfinite(v) else None


def to_int(s):
    v = to_float(s)
    return None if v is None else int(v)


def f_txt(s):
    v = to_float(s)
    return NULL if v is None else repr(v)


def i_txt(s):
    v = to_int(s)
    return NULL if v is None else str(v)


def esc(s):
    """COPY text formatı için kaçış."""
    return (s.replace("\\", "\\\\").replace("\t", "\\t")
             .replace("\n", "\\n").replace("\r", "\\r"))


def j_txt(obj):
    return esc(json.dumps(obj, ensure_ascii=False, allow_nan=False))


def clean(s):
    return s.replace("\x00", "")


def numval(tok):
    """Sayıysa sayı, NaN ise None, değilse metin."""
    try:
        return int(tok)
    except ValueError:
        pass
    try:
        v = float(tok)
    except ValueError:
        return clean(tok)
    return v if math.isfinite(v) else None


def dur_txt(ms):
    m = int(round(ms / 60000.0))
    return "%d sa %02d dk" % (m // 60, m % 60) if m >= 60 else "%d dk" % m


# ----------------------------------------------------------------------------
# Trip (yolculuk) çıkarma
# ----------------------------------------------------------------------------
def label_runs(path):
    """Label.txt -> [[başlangıç_ms, bitiş_ms, coarse_etiket], ...] (ardışık aynı etiketler tek parça)"""
    runs, cur = [], None
    with open(path, "r", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            f = line.split(None, 2)
            if len(f) < 2:
                continue
            ms = to_float(f[0])
            if ms is None:
                continue
            c = to_int(f[1]) or 0
            if cur is not None and cur[2] == c:
                cur[1] = ms
            else:
                cur = [ms, ms, c]
                runs.append(cur)
    return runs


def build_trips(runs, max_gap_ms, min_trip_ms):
    """Hareket parçalarını, kısa duraklamaları yutarak yolculuklara birleştirir."""
    trips, cur = [], None
    for s, e, c in runs:
        if c <= 1:                       # 0 = etiketsiz, 1 = Still
            continue
        if cur is not None and s - cur["end"] <= max_gap_ms:
            cur["end"] = e
            if cur["modes"][-1][0] == c:
                cur["modes"][-1][1] += e - s
            else:
                cur["modes"].append([c, e - s])
        else:
            if cur is not None:
                trips.append(cur)
            cur = {"start": s, "end": e, "modes": [[c, e - s]]}
    if cur is not None:
        trips.append(cur)
    return [t for t in trips if t["end"] - t["start"] >= min_trip_ms]


def modes_txt(modes):
    """Yolculuktaki ulaşım türü sırası (1 dakikadan kısa parçalar gösterilmez)."""
    names = []
    shown = [m for m in modes if m[1] >= 60000] or modes
    for c, _ in shown:
        n = EXPECT_COARSE.get(c, "etiket %d" % c).capitalize()
        if not names or names[-1] != n:
            names.append(n)
    if len(names) > 14:
        names = names[:14] + ["..."]
    return " > ".join(names)


def print_trips(trips, rec_lo, rec_hi):
    total = sum(t["end"] - t["start"] for t in trips)
    print("   %d yolculuk, toplam %s (kayıt süresi %s)" % (len(trips), dur_txt(total), dur_txt(rec_hi - rec_lo)))
    for i, t in enumerate(trips, 1):
        print("   %2d) %s -> %s UTC  %9s   %s" % (
            i, dt(t["start"]).strftime("%H:%M"), dt(t["end"]).strftime("%H:%M"),
            dur_txt(t["end"] - t["start"]), modes_txt(t["modes"])))


class Router:
    """Zaman damgasına göre satırın hangi oturuma (trip'e) ait olduğunu bulur."""

    def __init__(self, intervals):          # [(başlangıç_ms, bitiş_ms, session_id_str)], sıralı
        self.iv = intervals
        self.starts = [i[0] for i in intervals]
        self.lo, self.hi, self.sid = 1.0, 0.0, None

    def __call__(self, ms):
        if self.lo <= ms <= self.hi:
            return self.sid
        i = bisect.bisect_right(self.starts, ms) - 1
        if i >= 0 and ms <= self.iv[i][1]:
            self.lo, self.hi, self.sid = self.iv[i]
            return self.sid
        return None


# ----------------------------------------------------------------------------
# Satır ayrıştırıcılar: (satır, pick) -> COPY satırı | None (geçersiz) | OUTSIDE
# pick(ms) satırın oturum kimliğini verir. Bozuk satırda ValueError / IndexError.
# ----------------------------------------------------------------------------
def p_motion(line, pick):
    f = line.split()
    if len(f) != 23:
        raise ValueError("23 sütun bekleniyordu")
    ms = float(f[0])
    sid = pick(ms)
    if sid is None:
        return OUTSIDE
    rest = f[1:]
    if rest.count("NaN") == 22:          # sensörler henüz başlamamış
        return None
    # User1 (110517 sonrası): irtifa ve sıcaklık ölçülmemiş, dosyada 0 yazıyor
    if rest[20][:2] == "0." and rest[21][:2] == "0." and float(rest[20]) == 0.0 and float(rest[21]) == 0.0:
        rest[20] = rest[21] = NULL
    return ts(ms) + "\t" + sid + "\t" + "\t".join(rest).replace("NaN", NULL)


def p_location(line, pick):
    f = line.split()
    ms = float(f[0])
    sid = pick(ms)
    if sid is None:
        return OUTSIDE
    lat, lon = to_float(f[4]), to_float(f[5])
    if lat is None or lon is None or not -90 <= lat <= 90 or not -180 <= lon <= 180:
        return None
    return "\t".join((ts(ms), sid, f_txt(f[3]), repr(lat), repr(lon), f_txt(f[6])))


def p_gps(line, pick):
    f = line.split()
    ms = float(f[0])
    sid = pick(ms)
    if sid is None:
        return OUTSIDE
    rest = f[3:]
    if not rest:
        raise ValueError("eksik sütun")
    if len(rest) == 1:
        n, sats = to_int(rest[0]) or 0, []
    else:
        body = rest[:-1]
        if len(body) % 4:
            raise ValueError("uydu alanları 4'ün katı değil")
        sats = [{"id": to_int(body[i]), "snr": to_float(body[i + 1]),
                 "azimuth": to_float(body[i + 2]), "elevation": to_float(body[i + 3])}
                for i in range(0, len(body), 4)]
        n = to_int(rest[-1])
        if n is None:
            n = len(sats)
    return "\t".join((ts(ms), sid, str(n), j_txt(sats)))


def p_wifi(line, pick):
    f = line.rstrip("\r\n").split(";")
    ms = float(f[0])
    sid = pick(ms)
    if sid is None:
        return OUTSIDE
    n = to_int(f[3]) if len(f) > 3 else 0
    rest = f[4:]
    while rest and rest[-1] == "" and len(rest) % 5:
        rest.pop()
    if len(rest) % 5 == 0:
        aps = [{"bssid": clean(rest[i]), "ssid": clean(rest[i + 1]),
                "rssi": to_int(rest[i + 2]), "frequency": to_int(rest[i + 3]),
                "capabilities": clean(rest[i + 4])}
               for i in range(0, len(rest), 5)]
    else:                                 # SSID içinde ';' var: ham sakla
        aps = [{"raw": clean(";".join(rest))}]
    if n is None:
        n = len(aps)
    return "\t".join((ts(ms), sid, str(n), j_txt(aps)))


def p_cells(line, pick):
    f = line.split()
    ms = float(f[0])
    sid = pick(ms)
    if sid is None:
        return OUTSIDE
    n = to_int(f[3])
    entries, cur = [], None
    for tok in f[4:]:
        if tok.isalpha() and tok.isupper():       # LTE / GSM / WCDMA
            cur = {"type": tok, "fields": []}
            entries.append(cur)
        elif cur is None:
            raise ValueError("hücre tipi bekleniyordu")
        else:
            cur["fields"].append(numval(tok))
    if n is None:
        n = len(entries)
    cnt = lambda typ: str(sum(1 for e in entries if e["type"] == typ))
    return "\t".join((ts(ms), sid, str(n), cnt("LTE"), cnt("GSM"), cnt("WCDMA"),
                      j_txt([cell_obj(e) for e in entries])))


def cell_obj(entry):
    """{"type", "fields": [...]} -> alan adlarıyla sözlük (düzen beklenmedikse olduğu gibi kalır)."""
    names = CELL_FIELDS.get(entry["type"])
    vals = entry["fields"]
    if names is None or len(vals) != len(names):
        return entry
    out = {"type": entry["type"]}
    for k, v in zip(names, vals):
        out[k] = None if v == CELL_UNKNOWN else v
    if out["registered"] is not None:
        out["registered"] = bool(out["registered"])
    return out


def p_api(line, pick):
    f = line.split()
    if len(f) < 11:
        raise ValueError("11 sütun bekleniyordu")
    ms = float(f[0])
    sid = pick(ms)
    if sid is None:
        return OUTSIDE
    return "\t".join([ts(ms), sid] + [i_txt(x) for x in f[3:11]])


def p_battery(line, pick):
    f = line.split()
    ms = float(f[0])
    sid = pick(ms)
    if sid is None:
        return OUTSIDE
    level = to_int(f[3])
    if level is not None and not 0 <= level <= 100:
        level = None
    return "\t".join((ts(ms), sid, NULL if level is None else str(level), f_txt(f[4])))


def p_ambient(line, pick):
    f = line.split()
    ms = float(f[0])
    sid = pick(ms)
    if sid is None:
        return OUTSIDE
    return "\t".join((ts(ms), sid, f_txt(f[3]), f_txt(f[4])))


def make_label_parser(valid_c, valid_f, valid_r):
    def lab(s, valid):
        v = to_int(s)
        if not v:                         # 0 veya NaN -> etiket yok
            return NULL
        if v not in valid:
            raise ValueError("bilinmeyen etiket id %s" % v)
        return str(v)

    def flag(s):
        v = to_int(s)
        return NULL if v is None else ("t" if v else "f")

    def p_label(line, pick):
        f = line.split()
        if len(f) < 7:
            raise ValueError("en az 7 sütun bekleniyordu")
        ms = float(f[0])
        sid = pick(ms)
        if sid is None:
            return OUTSIDE
        return "\t".join((ts(ms), sid, lab(f[1], valid_c), lab(f[2], valid_f),
                          lab(f[3], valid_r), flag(f[4]), flag(f[5]), flag(f[6])))
    return p_label


# kind -> (tablo, sütunlar, ayrıştırıcı)
TABLES = {
    "motion": ("imu_data",
               "time, session_id, acc_x, acc_y, acc_z, gyro_x, gyro_y, gyro_z, "
               "mag_x, mag_y, mag_z, ori_w, ori_x, ori_y, ori_z, grav_x, grav_y, grav_z, "
               "linacc_x, linacc_y, linacc_z, pressure, altitude, temperature", p_motion),
    "location": ("location_data", "time, session_id, accuracy, latitude, longitude, altitude", p_location),
    "gps": ("gps_data", "time, session_id, satellites_visible, satellite_info", p_gps),
    "wifi": ("wifi_data", "time, session_id, wifi_count, access_points", p_wifi),
    "cells": ("cell_data", "time, session_id, cell_count, lte_count, gsm_count, wcdma_count, cells_info", p_cells),
    "api": ("api_activity_data",
            "time, session_id, still_confidence, on_foot_confidence, walking_confidence, "
            "running_confidence, on_bicycle_confidence, in_vehicle_confidence, "
            "tilting_confidence, unknown_confidence", p_api),
    "battery": ("battery_data", "time, session_id, battery_level, temperature", p_battery),
    "ambient": ("ambient_data", "time, session_id, lux, temperature", p_ambient),
}
LABEL_TABLE = ("label_streams",
               "time, session_id, coarse_label_id, fine_label_id, road_label_id, "
               "traffic_label, tunnel_label, social_label")
# küçük tablolar önce, en büyükler (label, motion) sonda
ORDER = ["battery", "ambient", "api", "cells", "location", "gps", "wifi", "label", "motion"]


# ----------------------------------------------------------------------------
# Dosya okuma
# ----------------------------------------------------------------------------
class TooManyBadLines(Exception):
    pass


def feed(path, parser, pick, write):
    """Dosyayı okuyup COPY satırlarını write() ile gönderir.
    Dönen: (yüklenen, trip dışı, geçersiz, bozuk)"""
    rows = outside = skipped = bad = 0
    buf = []
    t0 = last = time.time()
    with open(path, "r", encoding="utf-8", errors="replace", newline="\n") as fh:
        for line in fh:
            if not line.strip():
                continue
            try:
                out = parser(line, pick)
            except (ValueError, IndexError):
                bad += 1
                continue
            if out is OUTSIDE:
                outside += 1
                continue
            if out is None:
                skipped += 1
                continue
            buf.append(out)
            rows += 1
            if len(buf) >= BATCH_LINES:
                write("\n".join(buf) + "\n")
                buf.clear()
                now = time.time()
                if now - last > 15:
                    last = now
                    print("      ... %s satır, %.0f sn" % (format(rows, ","), now - t0), flush=True)
    if buf:
        write("\n".join(buf) + "\n")
    if bad > max(10, 0.01 * (rows + outside + skipped + bad)):
        raise TooManyBadLines("%d bozuk satır (dosya düzeni beklenenden farklı)" % bad)
    return rows, outside, skipped, bad


def first_last_ms(path):
    """Dosyanın ilk ve son satırındaki zaman damgası (ms)."""
    def first_field(raw):
        s = raw.decode("utf-8", "replace").strip()
        return to_float(s.replace(";", " ").split()[0]) if s else None
    with open(path, "rb") as fh:
        first = fh.readline()
        fh.seek(0, os.SEEK_END)
        size = fh.tell()
        fh.seek(max(0, size - 65536))
        tail = [l for l in fh.read().split(b"\n") if l.strip()]
    return first_field(first), (first_field(tail[-1]) if tail else None)


def read_inf(path):
    out = {}
    with open(path, "r", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            if ":" in line:
                k, v = line.split(":", 1)
                out[k.strip().lower()] = v.strip()
    return out


def discover(root, only):
    """(user, kayıt klasörü, {küçük harfli dosya adı: yol}) üretir."""
    only = only.replace("\\", "/").strip("/").lower() if only else None
    for user in sorted(os.listdir(root)):
        upath = os.path.join(root, user)
        if not os.path.isdir(upath) or not user.lower().startswith("user"):
            continue
        for rec in sorted(os.listdir(upath)):
            rpath = os.path.join(upath, rec)
            if not os.path.isdir(rpath):
                continue
            key = (user + "/" + rec).lower()
            if only and only not in (key, user.lower()):
                continue
            files = {n.lower(): os.path.join(rpath, n) for n in os.listdir(rpath)
                     if os.path.isfile(os.path.join(rpath, n))}
            yield user, rec, files


def rec_bounds(files):
    """Kaydın (gün klasörünün) ilk ve son zaman damgası, ms."""
    lo = hi = None
    inf = files.get("00inf.txt")
    if inf:
        d = read_inf(inf)
        lo, hi = to_float(d.get("timemsmin", "")), to_float(d.get("timemsmax", ""))
    if lo is None or hi is None:
        cands = [files[n] for n in files if n == "label.txt" or n.endswith("_motion.txt")]
        cands = cands or [files[n] for n in files
                          if any(n == "%s_%s.txt" % (p, k) for p in POSITIONS for k in TABLES)]
        for path in cands[:4]:
            a, b = first_last_ms(path)
            if a is not None:
                lo = a if lo is None else min(lo, a)
            if b is not None:
                hi = b if hi is None else max(hi, b)
    return lo, hi


# ----------------------------------------------------------------------------
# Veritabanı
# ----------------------------------------------------------------------------
def norm(name):
    return "".join(name.lower().split())


def check_lookups(conn):
    """Etiket ve konum tablolarının SHL ID'leriyle uyuştuğunu doğrular."""
    problems = []

    def check(table, expect):
        got = {r[0]: norm(r[1]) for r in conn.execute(
            "SELECT label_id, label_name FROM %s" % table).fetchall()}
        for k, v in expect.items():
            g = got.get(k)
            if g is None:
                problems.append("%s: id %d (%s) yok" % (table, k, v))
            elif g != v and not (g.startswith(v) or v.startswith(g)):
                problems.append("%s: id %d veritabanında '%s', SHL'de '%s'" % (table, k, g, v))
        return set(got)

    vc = check("label_coarse_types", EXPECT_COARSE)
    vf = check("label_fine_types", EXPECT_FINE)
    vr = check("label_road_types", EXPECT_ROAD)
    pos = {norm(r[1]): r[0] for r in conn.execute(
        "SELECT position_id, position_name FROM phone_positions").fetchall()}
    for p in POSITIONS:
        if p not in pos:
            problems.append("phone_positions: '%s' yok" % p)
    if problems:
        print("\nHATA: veritabanındaki sabit tablolar SHL ile uyuşmuyor, yükleme yapılmadı:")
        for p in problems:
            print("  - " + p)
        sys.exit(2)
    return vc, vf, vr, pos


def reset_db(conn, assume_yes):
    """Bütün trip / oturum / sensör verisini siler; sabit tablolara dokunmaz."""
    print("SIFIRLAMA: şu tablolardaki bütün satırlar silinecek:")
    for t in ["users", "trips", "recording_sessions"] + DATA_TABLES:
        n = conn.execute("SELECT count(*) FROM %s" % t).fetchone()[0]
        print("   %-20s %14s satır" % (t, format(n, ",")))
    if not assume_yes and input("Devam etmek için 'evet' yaz: ").strip().lower() != "evet":
        sys.exit("Vazgeçildi, hiçbir şey silinmedi.")
    conn.execute("TRUNCATE %s, recording_sessions, trips, users" % ", ".join(DATA_TABLES))
    print("Silindi.\n")


def foreign_trips(conn, user, lo, hi, spans):
    """Bu kaydın zaman aralığında, şimdiki trip kuralıyla uyuşmayan mevcut trip'ler."""
    want = {(dt(s), dt(e)) for s, e, _, _ in spans}
    rows = conn.execute(
        "SELECT start_time, end_time FROM trips WHERE user_id = %s AND dataset_source = %s "
        "AND start_time <= %s AND end_time >= %s ORDER BY start_time",
        (user, DATASET_SOURCE, dt(hi), dt(lo))).fetchall()
    return [r for r in rows if (r[0], r[1]) not in want]


def ensure_trip(conn, user, start, end):
    with conn.transaction():
        conn.execute("INSERT INTO users (user_id) VALUES (%s) ON CONFLICT (user_id) DO NOTHING", (user,))
        row = conn.execute(
            "SELECT trip_id FROM trips WHERE user_id = %s AND dataset_source = %s AND start_time = %s",
            (user, DATASET_SOURCE, start)).fetchone()
        if row:
            return row[0]
        return conn.execute(
            "INSERT INTO trips (user_id, dataset_source, start_time, end_time) "
            "VALUES (%s, %s, %s, %s) RETURNING trip_id",
            (user, DATASET_SOURCE, start, end)).fetchone()[0]


def ensure_session(conn, trip_id, position_id, start, end):
    with conn.transaction():
        row = conn.execute(
            "SELECT session_id FROM recording_sessions WHERE trip_id = %s AND position_id = %s",
            (trip_id, position_id)).fetchone()
        if row:
            return row[0]
        return conn.execute(
            "INSERT INTO recording_sessions (trip_id, position_id, sampling_rate_hz, start_time, end_time) "
            "VALUES (%s, %s, %s, %s, %s) RETURNING session_id",
            (trip_id, position_id, SAMPLING_RATE_HZ, start, end)).fetchone()[0]


def load_file(conn, table, cols, sids, lo, hi, path, parser, pick):
    """Dönen: (durum, yüklenen, trip dışı, geçersiz, bozuk)"""
    if conn is None:                                    # --dry-run
        return ("deneme",) + feed(path, parser, pick, lambda text: None)
    with conn.transaction():
        exists = conn.execute(
            "SELECT 1 FROM %s WHERE session_id = ANY(%%s) AND time >= %%s AND time <= %%s LIMIT 1" % table,
            (sids, dt(lo - DAY_MS), dt(hi + DAY_MS))).fetchone()
        if exists:
            return "zaten var", 0, 0, 0, 0
        with conn.cursor() as cur:
            with cur.copy("COPY %s (%s) FROM STDIN" % (table, cols)) as cp:
                res = feed(path, parser, pick, cp.write)
    return ("yüklendi",) + res


# ----------------------------------------------------------------------------
def main():
    try:
        sys.stdout.reconfigure(errors="replace")
    except Exception:
        pass
    ap = argparse.ArgumentParser(description="SHL preview veri setini TimescaleDB'ye yükler.")
    ap.add_argument("root", nargs="?", default="SHLDataset_preview_v1",
                    help="SHLDataset_preview_v1 klasörünün yolu")
    ap.add_argument("--host", default="localhost")
    ap.add_argument("--port", type=int, default=5433)
    ap.add_argument("--dbname", help="veritabanı adı")
    ap.add_argument("--user", help="veritabanı kullanıcısı")
    ap.add_argument("--only", help="yalnızca bu kullanıcı ya da kayıt, örn. User1 veya User1/220617")
    ap.add_argument("--tables", default="all",
                    help="virgülle ayrılmış liste: " + ",".join(ORDER) + " (varsayılan: all)")
    ap.add_argument("--trip-mode", choices=["journey", "day"], default="journey",
                    help="journey: etiketlerden yolculuk çıkar (varsayılan); day: her gün klasörü tek trip")
    ap.add_argument("--max-gap-min", type=float, default=10.0,
                    help="yolculuğu bölmeyen en uzun duraklama, dakika (varsayılan 10)")
    ap.add_argument("--min-trip-min", type=float, default=5.0,
                    help="bundan kısa yolculuklar sayılmaz, dakika (varsayılan 5)")
    ap.add_argument("--max-trips", type=int, default=0,
                    help="örnek yükleme: her kayıttan yalnızca en kısa N yolculuğu al (varsayılan 0 = hepsi)")
    ap.add_argument("--list-trips", action="store_true",
                    help="veritabanına bağlanmadan bulunan yolculukları listele ve çık")
    ap.add_argument("--dry-run", action="store_true",
                    help="veritabanına bağlanmadan dosyaları oku ve satır say")
    ap.add_argument("--reset", action="store_true",
                    help="yüklemeden önce bütün trip / oturum / sensör verisini sil (sabit tablolar kalır)")
    ap.add_argument("--yes", action="store_true", help="--reset için onay sorma")
    args = ap.parse_args()

    if not os.path.isdir(args.root):
        sys.exit("Klasör bulunamadı: %s" % args.root)
    kinds = ORDER if args.tables == "all" else [k.strip().lower() for k in args.tables.split(",") if k.strip()]
    unknown = [k for k in kinds if k not in ORDER]
    if unknown:
        sys.exit("Bilinmeyen tablo türü: %s. Geçerliler: %s" % (", ".join(unknown), ", ".join(ORDER)))
    kinds = [k for k in ORDER if k in kinds]

    recs = list(discover(args.root, args.only))
    if not recs:
        sys.exit("Yüklenecek kayıt klasörü bulunamadı (root=%s, only=%s)" % (args.root, args.only))

    conn = None
    if args.list_trips or args.dry_run:
        if args.dry_run and not args.list_trips:
            print("DENEME MODU: veritabanına hiçbir şey yazılmayacak.\n")
        vc, vf, vr = set(EXPECT_COARSE), set(EXPECT_FINE), set(EXPECT_ROAD)
        pos_ids = {p: i + 1 for i, p in enumerate(POSITIONS)}
    else:
        try:
            import psycopg
        except ImportError:
            sys.exit('psycopg kurulu değil. Önce şunu çalıştır:  pip install "psycopg[binary]"')
        dbname = args.dbname or input("Veritabanı adı: ").strip()
        user = args.user or input("Kullanıcı adı: ").strip()
        password = os.environ.get("PGPASSWORD") or getpass.getpass("Şifre (yazarken görünmez): ")
        try:
            conn = psycopg.connect(host=args.host, port=args.port, dbname=dbname, user=user,
                                   password=password, autocommit=True, connect_timeout=20)
        except psycopg.OperationalError as e:
            sys.exit("Bağlanılamadı (veritabanı çalışıyor mu, bilgiler doğru mu?):\n%s" % e)
        vc, vf, vr, pos_ids = check_lookups(conn)
        print("Bağlantı tamam (%s:%d/%s), sabit tablolar SHL ile uyumlu.\n" % (args.host, args.port, dbname))
        if args.reset:
            reset_db(conn, args.yes)

    if args.trip_mode == "journey":
        print("Trip kuralı: %g dk'dan kısa duraklamalar yolculuğu bölmez, %g dk'dan kısa yolculuklar sayılmaz.\n"
              % (args.max_gap_min, args.min_trip_min))

    p_label = make_label_parser(vc, vf, vr)
    summary, failed = [], 0
    t_all = time.time()

    try:
        for user, rec, files in recs:
            lo, hi = rec_bounds(files)
            if lo is None or hi is None:
                print("[%s/%s] zaman aralığı okunamadı, atlandı" % (user, rec))
                failed += 1
                continue
            print("[%s/%s] %s -> %s UTC" % (user, rec, dt(lo).strftime("%Y-%m-%d %H:%M"), dt(hi).strftime("%H:%M")))

            # --- trip'leri belirle: [(trip başlangıç, trip bitiş, satır aralığı başı, sonu)]
            if args.trip_mode == "journey":
                if "label.txt" not in files:
                    print("   Label.txt yok, yolculuk çıkarılamadı; atlandı")
                    failed += 1
                    continue
                trips = build_trips(label_runs(files["label.txt"]),
                                    args.max_gap_min * 60000.0, args.min_trip_min * 60000.0)
                if args.max_trips > 0 and len(trips) > args.max_trips:
                    keep = sorted(trips, key=lambda t: t["end"] - t["start"])[:args.max_trips]
                    trips = sorted(keep, key=lambda t: t["start"])
                    print("   ÖRNEK: yalnızca en kısa %d yolculuk alınıyor" % args.max_trips)
                print_trips(trips, lo, hi)
                spans = [(t["start"], t["end"], t["start"], t["end"]) for t in trips]
            else:
                spans = [(lo, hi, lo - DAY_MS, hi + DAY_MS)]
                print("   tek trip (bütün gün)")
            if args.list_trips or not spans:
                continue
            if conn is not None:
                other = foreign_trips(conn, user, lo, hi, spans)
                if other:
                    print("   HATA: veritabanında bu kayıt için farklı sınırlı %d trip var (ilk: %s -> %s)."
                          % (len(other), other[0][0].strftime("%H:%M:%S"), other[0][1].strftime("%H:%M:%S")))
                    print("   Başka bir trip kuralıyla yüklenmiş; karışmaması için atlandı. --reset ile temizle.")
                    failed += 1
                    continue

            # --- trip ve oturum satırları
            routers, sid_lists = {}, {}
            present = [p for p in POSITIONS if any(("%s_%s.txt" % (p, k)) in files for k in TABLES)]
            for t_start, t_end, r_lo, r_hi in spans:
                trip_id = ensure_trip(conn, user, dt(t_start), dt(t_end)) if conn else None
                for p in present:
                    sid = ensure_session(conn, trip_id, pos_ids[p], dt(t_start), dt(t_end)) if conn \
                        else uuid.uuid4()
                    routers.setdefault(p, []).append((r_lo, r_hi, str(sid)))
                    sid_lists.setdefault(p, []).append(sid)

            # --- veri dosyaları
            for kind in kinds:
                for p in present:
                    if kind == "label":
                        path, (table, cols), parser = files.get("label.txt"), LABEL_TABLE, p_label
                        shown = "Label.txt -> %s" % p
                    else:
                        table, cols, parser = TABLES[kind]
                        path = files.get("%s_%s.txt" % (p, kind))
                        shown = os.path.basename(path) if path else ""
                    if not path:
                        continue
                    mb = os.path.getsize(path) / 1e6
                    print("   %-22s -> %-18s (%.1f MB)" % (shown, table, mb), flush=True)
                    t0 = time.time()
                    r = o = s = b = 0
                    try:
                        status, r, o, s, b = load_file(conn, table, cols, sid_lists[p], lo, hi,
                                                       path, parser, Router(routers[p]))
                    except TooManyBadLines as e:
                        status = "HATA: %s" % e
                        failed += 1
                    except Exception as e:
                        if conn is not None and conn.closed:
                            raise
                        status = "HATA: %s" % str(e).strip().splitlines()[0]
                        failed += 1
                    extra = ""
                    if o:
                        extra += ", %s satır trip dışı" % format(o, ",")
                    if s:
                        extra += ", %s boş/geçersiz satır atlandı" % format(s, ",")
                    if b:
                        extra += ", %d bozuk satır" % b
                    print("      %s: %s satır, %.0f sn%s" % (status, format(r, ","), time.time() - t0, extra),
                          flush=True)
                    summary.append((table, status, r, o))
    except KeyboardInterrupt:
        print("\nDurduruldu. Yarım kalan dosya geri alındı; tekrar çalıştırınca kaldığı yerden devam eder.")
        sys.exit(130)
    except Exception as e:
        if conn is not None and conn.closed:
            print("\nBAĞLANTI KOPTU: %s" % str(e).strip().splitlines()[0])
            print("Veritabanını/tüneli kontrol et ve scripti tekrar çalıştır.")
            print("Tamamlanan dosyalar atlanır, yarım kalan dosya baştan yüklenir.")
            sys.exit(1)
        raise

    if args.list_trips:
        if failed:
            sys.exit(1)
        return

    print("\n=== ÖZET (%.1f dk) ===" % ((time.time() - t_all) / 60))
    totals = {}
    for table, status, r, o in summary:
        key = (table, status.split(":")[0])
        n, rows, out = totals.get(key, (0, 0, 0))
        totals[key] = (n + 1, rows + r, out + o)
    for (table, status), (n, rows, out) in sorted(totals.items()):
        print("  %-18s %-10s %3d dosya %14s satır  (%s trip dışı)"
              % (table, status, n, format(rows, ","), format(out, ",")))
    if failed:
        print("\n%d dosya/kayıt HATA verdi; yukarıdaki HATA satırlarına bak." % failed)
        sys.exit(1)
    print("\nBitti.")


if __name__ == "__main__":
    main()