#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
SHL (Sussex-Huawei Locomotion) preview veri setini TimescaleDB'ye yükler.

Kullanım (önce IAP tüneli açık olmalı, localhost:5433):

    python shl_update.py SHLDataset_preview_v1 --dry-run
    python shl_update.py SHLDataset_preview_v1 --only User1/220617 --tables location,battery
    python shl_update.py SHLDataset_preview_v1

Özellikler
- users / trips / recording_sessions satırlarını klasör yapısından üretir.
- Her dosya tek bir transaction içinde COPY ile yüklenir: ya tamamı girer ya hiçbiri.
- Tekrar çalıştırmak güvenlidir: verisi zaten olan (oturum, tablo) çiftleri atlanır.
- --dry-run veritabanına hiç bağlanmaz; yalnızca dosyaları okuyup satır sayar.
"""
import argparse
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


# ----------------------------------------------------------------------------
# Küçük yardımcılar
# ----------------------------------------------------------------------------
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


# ----------------------------------------------------------------------------
# Satır ayrıştırıcılar: (satır, session_id) -> COPY satırı | None (atla)
# Bozuk satırda ValueError / IndexError fırlatırlar.
# ----------------------------------------------------------------------------
def p_motion(line, sid):
    f = line.split()
    if len(f) != 23:
        raise ValueError("23 sütun bekleniyordu")
    rest = f[1:]
    if rest.count("NaN") == 22:          # sensörler henüz başlamamış
        return None
    return ts(float(f[0])) + "\t" + sid + "\t" + "\t".join(rest).replace("NaN", NULL)


def p_location(line, sid):
    f = line.split()
    lat, lon = to_float(f[4]), to_float(f[5])
    if lat is None or lon is None or not -90 <= lat <= 90 or not -180 <= lon <= 180:
        return None
    return "\t".join((ts(float(f[0])), sid, f_txt(f[3]), repr(lat), repr(lon), f_txt(f[6])))


def p_gps(line, sid):
    f = line.split()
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
    return "\t".join((ts(float(f[0])), sid, str(n), j_txt(sats)))


def p_wifi(line, sid):
    f = line.rstrip("\r\n").split(";")
    t = ts(float(f[0]))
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
    return "\t".join((t, sid, str(n), j_txt(aps)))


def p_cells(line, sid):
    f = line.split()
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
    return "\t".join((ts(float(f[0])), sid, str(n), cnt("LTE"), cnt("GSM"),
                      cnt("WCDMA"), j_txt(entries)))


def p_api(line, sid):
    f = line.split()
    if len(f) < 11:
        raise ValueError("11 sütun bekleniyordu")
    return "\t".join([ts(float(f[0])), sid] + [i_txt(x) for x in f[3:11]])


def p_battery(line, sid):
    f = line.split()
    level = to_int(f[3])
    if level is not None and not 0 <= level <= 100:
        level = None
    return "\t".join((ts(float(f[0])), sid, NULL if level is None else str(level), f_txt(f[4])))


def p_ambient(line, sid):
    f = line.split()
    return "\t".join((ts(float(f[0])), sid, f_txt(f[3]), f_txt(f[4])))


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

    def p_label(line, sid):
        f = line.split()
        if len(f) < 7:
            raise ValueError("en az 7 sütun bekleniyordu")
        return "\t".join((ts(float(f[0])), sid, lab(f[1], valid_c), lab(f[2], valid_f),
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


def feed(path, parser, sid, write):
    """Dosyayı okuyup COPY satırlarını write() ile gönderir."""
    rows = skipped = bad = 0
    buf = []
    size = os.path.getsize(path) or 1
    t0 = last = time.time()
    with open(path, "r", encoding="utf-8", errors="replace", newline="\n") as fh:
        for line in fh:
            if not line.strip():
                continue
            try:
                out = parser(line, sid)
            except (ValueError, IndexError):
                bad += 1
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
    if bad > max(10, 0.01 * (rows + skipped + bad)):
        raise TooManyBadLines("%d bozuk satır (dosya düzeni beklenenden farklı)" % bad)
    return rows, skipped, bad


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


def trip_bounds(files):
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
    if lo is None or hi is None:
        return None, None
    return EPOCH + timedelta(milliseconds=lo), EPOCH + timedelta(milliseconds=hi)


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


def load_file(conn, table, cols, sid, start, end, path, parser):
    """Dönen: (durum, satır, atlanan, bozuk)"""
    if conn is None:                                    # --dry-run
        r, s, b = feed(path, parser, sid, lambda text: None)
        return "deneme", r, s, b
    day = timedelta(days=1)
    with conn.transaction():
        exists = conn.execute(
            "SELECT 1 FROM %s WHERE session_id = %%s AND time >= %%s AND time <= %%s LIMIT 1" % table,
            (sid, start - day, end + day)).fetchone()
        if exists:
            return "zaten var", 0, 0, 0
        with conn.cursor() as cur:
            with cur.copy("COPY %s (%s) FROM STDIN" % (table, cols)) as cp:
                r, s, b = feed(path, parser, sid, cp.write)
    return "yüklendi", r, s, b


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
    ap.add_argument("--dry-run", action="store_true",
                    help="veritabanına bağlanmadan dosyaları oku ve satır say")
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
    if args.dry_run:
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
            sys.exit("Bağlanılamadı (tünel açık mı, bilgiler doğru mu?):\n%s" % e)
        vc, vf, vr, pos_ids = check_lookups(conn)
        print("Bağlantı tamam, sabit tablolar SHL ile uyumlu.\n")

    p_label = make_label_parser(vc, vf, vr)
    summary, failed = [], 0
    t_all = time.time()

    try:
        for user, rec, files in recs:
            start, end = trip_bounds(files)
            if start is None:
                print("[%s/%s] zaman aralığı okunamadı, atlandı" % (user, rec))
                failed += 1
                continue
            print("[%s/%s] %s -> %s" % (user, rec, start.strftime("%Y-%m-%d %H:%M"), end.strftime("%H:%M")))
            trip_id = ensure_trip(conn, user, start, end) if conn else None

            sessions = {}
            for p in POSITIONS:
                has_any = any(("%s_%s.txt" % (p, k)) in files for k in TABLES)
                if not has_any:
                    continue
                sessions[p] = str(ensure_session(conn, trip_id, pos_ids[p], start, end)) if conn \
                    else str(uuid.uuid4())

            for kind in kinds:
                for p, sid in sessions.items():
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
                    try:
                        status, r, s, b = load_file(conn, table, cols, sid, start, end, path, parser)
                    except TooManyBadLines as e:
                        status, r, s, b = "HATA: %s" % e, 0, 0, 0
                        failed += 1
                    except Exception as e:
                        if conn is not None and conn.closed:
                            raise
                        status, r, s, b = "HATA: %s" % str(e).strip().splitlines()[0], 0, 0, 0
                        failed += 1
                    extra = ""
                    if s:
                        extra += ", %s boş/geçersiz satır atlandı" % format(s, ",")
                    if b:
                        extra += ", %d bozuk satır" % b
                    print("      %s: %s satır, %.0f sn%s" % (status, format(r, ","), time.time() - t0, extra),
                          flush=True)
                    summary.append((table, status, r))
    except KeyboardInterrupt:
        print("\nDurduruldu. Yarım kalan dosya geri alındı; tekrar çalıştırınca kaldığı yerden devam eder.")
        sys.exit(130)
    except Exception as e:
        if conn is not None and conn.closed:
            print("\nBAĞLANTI KOPTU: %s" % str(e).strip().splitlines()[0])
            print("Tünel penceresini kontrol et, gerekirse yeniden aç ve scripti tekrar çalıştır.")
            print("Tamamlanan dosyalar atlanır, yarım kalan dosya baştan yüklenir.")
            sys.exit(1)
        raise

    print("\n=== ÖZET (%.1f dk) ===" % ((time.time() - t_all) / 60))
    totals = {}
    for table, status, r in summary:
        key = (table, status.split(":")[0])
        n, rows = totals.get(key, (0, 0))
        totals[key] = (n + 1, rows + r)
    for (table, status), (n, rows) in sorted(totals.items()):
        print("  %-18s %-10s %3d dosya %15s satır" % (table, status, n, format(rows, ",")))
    if failed:
        print("\n%d dosya/kayıt HATA verdi; yukarıdaki HATA satırlarına bak." % failed)
        sys.exit(1)
    print("\nBitti.")


if __name__ == "__main__":
    main()