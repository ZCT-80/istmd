# TransportSense Ingest API – sözleşme (v1)

Bu doküman, uygulamanın **beklediği** sunucu arayüzünü tanımlar. Uygulama tarafı
(`app/src/main/java/.../sync/`) bu sözleşmeye göre yazılmıştır; sunucu tarafı henüz yok.

- Taban adres uygulamadaki **Sync → Server URL** alanıdır (ör. `https://data.example.org`). Tüm yollar `/api/v1` ile başlar.
- Gövdeler JSON (UTF-8), dosyalar gzip.
- Yükleme birimi: **bir telefonun bir oturumu** (= telefondaki bir oturum klasörü).
  Aynı oturumu 4 telefon ayrı ayrı yükler; ortak anahtar `session_id`'dir.

## Kimlik doğrulama ve başlıklar

| Başlık | Değer |
|---|---|
| `Authorization` | `Bearer <API token>` (Sync ekranındaki token; boşsa gönderilmez) |
| `X-Device-Id` | Telefonun kalıcı rastgele UUID'si (Sync ekranının altında görünür) |
| `User-Agent` | `TransportSense/<sürüm>` |

Token El telefonunda girilir ve Bluetooth ile diğer telefonlara otomatik dağıtılır.

## Akış

```
POST /api/v1/uploads                      → oturumu kaydet, sunucuda olan dosyaları öğren
PUT  /api/v1/uploads/{upload_id}/files/{name}   (eksik her dosya için)
POST /api/v1/uploads/{upload_id}/complete → doğrula ve veritabanına aktar
```
Kesinti olursa uygulama baştan aynı `POST /uploads` ile başlar; sunucu daha önce aldığı dosyaları
`received_files` içinde bildirir, uygulama yalnızca eksikleri gönderir. Tüm çağrılar **idempotent** olmalıdır.

`upload_id = <session_id>_<POSITION>_<device_id'nin tiresiz ilk 12 karakteri>`
örnek: `20261123_081530_a3f1_CHEST_4f9c2a7be01d`

---

### `GET /api/v1/health`
Bağlantı testi (Sync → Test connection).
`200 {"status": "ok"}` — token geçersizse `401`.

### `POST /api/v1/uploads`
```json
{
  "upload_id": "20261123_081530_a3f1_CHEST_4f9c2a7be01d",
  "session_id": "20261123_081530_a3f1",
  "position": "CHEST",
  "label": "BUS",
  "rate_hz": 50,
  "status": "completed",
  "device_id": "4f9c2a7b-e01d-4c6e-9a3b-1f0c2d3e4a5b",
  "device": {"manufacturer": "samsung", "model": "SM-G991B", "android": "14", "sdk": 34},
  "meta": { "...": "meta.json içeriğinin tamamı" },
  "files": [
    {"name": "sensors.csv", "size": 41234567, "sha256": "…", "rows": 180000, "compressed_size": 9876543},
    {"name": "location.csv", "size": 123456, "sha256": "…", "rows": 3600, "compressed_size": 34567},
    {"name": "gnss_satellites.csv", "...": "…"},
    {"name": "battery.csv", "...": "…"},
    {"name": "cell.csv", "...": "…"}
  ]
}
```
- `position`: `HAND | CHEST | BACKPACK | BACK_POCKET`
- `label`: `STILL | WALKING | RUNNING | BICYCLE | CAR | BUS | TRAIN | METRO | MINIBUS | FERRY | SCOOTER`
- `status`: `completed | interrupted | superseded` (interrupted = uygulama kayıt sırasında kapandı; veri yine geçerli, süre son 10 sn içinde kesilmiş olabilir)
- `sha256`, `size`: **sıkıştırılmamış** dosyanın değerleri.

Yanıt `200` veya `201`:
```json
{
  "upload_id": "20261123_081530_a3f1_CHEST_4f9c2a7be01d",
  "status": "open",
  "received_files": [{"name": "location.csv", "sha256": "…"}]
}
```
- `status: "imported"` dönerse oturum zaten aktarılmıştır; uygulama başarılı sayar ve hiçbir dosya göndermez.
- Aynı `upload_id` farklı bir dosya listesiyle tekrar gelirse sunucu yeni listeyi esas almalıdır.

### `PUT /api/v1/uploads/{upload_id}/files/{name}`
- Gövde: dosyanın **gzip** hali, `Content-Type: application/gzip`, `Content-Length` sabit.
- Başlıklar: `X-Content-SHA256` (gzip gövdenin sha256'sı), `X-Original-SHA256`, `X-Original-Size`.
- Sunucu gövdeyi açıp `X-Original-SHA256` ile karşılaştırmalı; uyuşmazsa `409`.
- Yanıt `200/201` `{"name": "sensors.csv", "sha256": "<original sha256>", "stored": true}`
- Aynı dosya tekrar gönderilirse üzerine yazılır (idempotent).
- Büyük dosyalar: 100 Hz'de 1 saatlik `sensors.csv` ≈ 80 MB ham, ≈ 15–25 MB gzip. Sunucunun gövde limiti en az 200 MB olmalı.

### `POST /api/v1/uploads/{upload_id}/complete`
Gövde `{}`. Sunucu `files` listesindeki tüm dosyaların geldiğini doğrular, veritabanına aktarır
(senkron ya da kuyruğa alarak).
- `200 {"status": "imported"}` veya `202 {"status": "queued"}` → uygulama "uploaded" olarak işaretler.
- Eksik dosya varsa `409 {"missing_files": ["cell.csv"], "error": "files missing"}` → uygulama sonra tekrar dener (eksikleri yeniden gönderir).

## Hata kodları ve uygulamanın davranışı

| Kod | Uygulama |
|---|---|
| 2xx | başarılı |
| 401, 403 | **token hatası**: o telefonda otomatik yükleme durur, ayarlar değişince/“Upload now” ile tekrar dener |
| 408, 409, 425, 429, 5xx, ağ hatası | üstel geri çekilmeyle tekrar (WorkManager) |
| diğer 4xx | o oturum "failed"; saatlik kontrolde en fazla 8 deneme, "Upload now" ile her zaman |

Hata gövdesi önerisi: `{"error": "açıklama"}` — metin Sync ekranında gösterilir.

## Ne zaman yüklenir?
- Oturum bitince (Wi-Fi şartı açıksa Wi-Fi gelince), ayrıca saatte bir bekleyenler için kontrol.
- Sync ekranındaki **Upload now** her ağda hemen dener.
- Kayıt süren oturum hiçbir zaman yüklenmez.

---

## Önerilen veritabanı yapısı (PostgreSQL, isteğe bağlı TimescaleDB)

Sunucu tarafı yazılırken başlangıç noktası olarak:

```sql
CREATE TABLE sessions (              -- 4 telefonun ortak oturumu
    session_id        text PRIMARY KEY,
    label             text NOT NULL,
    rate_hz           int  NOT NULL,
    hand_start_wall   timestamptz
);

CREATE TABLE recordings (            -- bir telefonun bir oturumu (= upload_id)
    upload_id         text PRIMARY KEY,
    session_id        text REFERENCES sessions,
    position          text NOT NULL,
    device_id         uuid NOT NULL,
    device            jsonb,
    status            text,
    start_wall        timestamptz,
    duration_ms       bigint,
    samples           bigint,
    clock_offset_ms   bigint,         -- meta.clock_offset_ms_latest (yoksa _at_start)
    meta              jsonb,
    imported_at       timestamptz,
    UNIQUE (session_id, position, device_id)
);

CREATE TABLE sensor_samples (
    upload_id   text REFERENCES recordings,
    t           timestamptz NOT NULL,  -- El saatine göre: timestamp_ms - clock_offset_ms
    t_local_ms  bigint,                -- telefonun kendi timestamp_ms değeri
    elapsed_ns  bigint,
    acc_x real, acc_y real, acc_z real,
    gyr_x real, gyr_y real, gyr_z real,
    mag_x real, mag_y real, mag_z real,
    ori_azimuth real, ori_pitch real, ori_roll real,
    quat_w real, quat_x real, quat_y real, quat_z real,
    grav_x real, grav_y real, grav_z real,
    lin_x real, lin_y real, lin_z real,
    pressure_hpa real, altitude_m real, temperature_c real
);
CREATE INDEX ON sensor_samples (upload_id, t);
-- TimescaleDB: SELECT create_hypertable('sensor_samples', 't');

CREATE TABLE locations (upload_id text, t timestamptz, gps_time_ms bigint, provider text,
    lat double precision, lon double precision, altitude_m double precision, accuracy_m real,
    vertical_accuracy_m real, speed_mps real, speed_accuracy_mps real, bearing_deg real, bearing_accuracy_deg real);
CREATE TABLE gnss_satellites (upload_id text, t timestamptz, svid int, constellation text, cn0_dbhz real,
    elevation_deg real, azimuth_deg real, used_in_fix boolean, has_almanac boolean, has_ephemeris boolean, carrier_freq_hz real);
CREATE TABLE battery (upload_id text, t timestamptz, level_pct real, temperature_c real, voltage_mv int,
    current_ua int, status text, plugged int, health int);
CREATE TABLE cells (upload_id text, t timestamptz, registered boolean, type text, mcc text, mnc text, cid text,
    tac_lac text, pci_psc_bsic text, arfcn text, dbm int, asu int, level int, rsrp int, rsrq int,
    sinr_rssnr int, timing_advance int, operator text, data_network_type text);
```

Aktarım notları:
- CSV'lerin ilk satırı başlıktır; boş hücre = NULL. Sütunlar README.md'de.
- `t = to_timestamp((timestamp_ms - clock_offset_ms) / 1000.0)` ile 4 telefon aynı zaman eksenine gelir.
- Hızlı yükleme için `COPY ... FROM STDIN (FORMAT csv, HEADER true)` önerilir (gunzip edilmiş akıştan).
- Ham gzip dosyaları ayrıca saklanırsa tablolar yeniden üretilebilir.
