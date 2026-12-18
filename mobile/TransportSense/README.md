# TransportSense – 4 telefonlu, senkronize etiketli veri toplama

Android uygulaması (Kotlin + Jetpack Compose, minSdk 26 / Android 8.0, targetSdk 35).
Aynı kişi üzerinde **El (Hand), Göğüs (Chest), Sırt çantası (Backpack), Arka cep (Back Pocket)**
konumlarındaki 4 telefondan aynı anda, aynı etiket ve aynı örnekleme hızıyla veri toplar.
Her telefon veriyi **kendi üzerinde** saklar; Bluetooth yalnızca kontrol ve durum için kullanılır.

## Derleme

1. Android Studio (Ladybug veya daha yeni) ile `TransportSense` klasörünü açın.
2. Gradle senkronizasyonu bitince `app` → Run ya da `./gradlew assembleDebug`.
   APK: `app/build/outputs/apk/debug/app-debug.apk`. Aynı APK 4 telefona da kurulur.

Sürümler: AGP 8.7.3, Kotlin 2.0.21, Gradle 8.10.2, Compose BOM 2024.12.01.

## Kullanım

1. **Eşleştirme (bir kez):** Android Bluetooth ayarlarından El telefonunu diğer 3 telefonla eşleştirin.
2. Uygulamayı 4 telefonda da açın, izinleri verin, **konumu seçin** (her açılışta sorulur, son seçim hatırlanır).
3. El telefonunda **Select phones** → eşleşmiş 3 telefonu işaretleyin → **Connect**.
   Telefonlar bağlandıkça kendi konumlarını bildirir; her slotta durum görünür:
   bağlantı, batarya, boş alan, GPS, saat farkı (clock offset / RTT), eksik sensörler.
   Bağlantılar her 10 saniyede bir otomatik yeniden denenir (seçim kaydedilir).
4. **Transport mode** (11 sınıf) ve **Sampling rate** (10/20/50/100 Hz) seçin → **Start recording**.
   Bir veya daha fazla telefon bağlı/hazır değilse sorunlar listelenir ve **Start anyway** seçeneği sunulur.
5. Kayıt sırasında El telefonu: etiket, hız, süre, gerçek frekans, örnek sayısı, GPS uyduları, batarya
   ve **diğer 3 telefonun canlı durumu** (kaydediyor mu, süre, Hz, son görülme). Diğer telefonlar da
   tüm grubun durumunu görür.
6. **Stop recording on all phones** tümünü durdurur. Ekran kapalıyken kayıt devam eder (foreground service + wake lock).

### Bağlantı koparsa
- Takipçi telefon kayda **kendi başına devam eder** (veri yerel).
- Yeniden bağlandığında: oturum hâlâ sürüyorsa aynı oturuma katılır; El durdurmuşsa otomatik olarak durdurulur.
- Oturum başladıktan sonra bağlanan telefon da otomatik olarak aynı oturuma katılır (geç katılım).
- Her telefonda "Stop on this phone only" ile yalnız o telefon durdurulabilir.

## Veri ekranı (Data sekmesi)
- Toplam süre, oturum, gün, boyut, örnek sayısı; sınıf dağılımı şeridi.
- **By mode:** 11 sınıfın her biri için süre, yüzde, oturum sayısı; dokununca gün ve konum kırılımı.
- **By day:** her gün için sınıf bazında süreler, günü ZIP olarak paylaşma.
- **Sessions:** tek tek oturumlar; paylaş (ZIP) / sil.
- Konuma göre filtre (All / Hand / Chest / Backpack / Back Pocket).

## Erişim ve sunucuya aktarım (Sync sekmesi)

- **Documents kopyası:** Biten her oturum otomatik olarak telefonun herkese açık
  `Dahili depolama/Documents/TransportSense/<gün>/<oturum>/` klasörüne kopyalanır
  (Dosyalar uygulaması, USB ve Google Drive/Syncthing gibi senkron uygulamaları buradan görür).
  Uygulama içinden silmek bu kopyayı silmez. Sync sekmesinden kapatılabilir.
- **Sunucuya yükleme:** Sync sekmesine sunucu adresi ve API token girilir (yalnızca El telefonunda;
  diğer telefonlara Bluetooth bağlantısında otomatik gönderilir). Biten oturumlar arka planda
  (WorkManager) gzip'lenip yüklenir; varsayılan olarak yalnızca Wi‑Fi'de. Kesinti olursa
  dosya bazında kaldığı yerden devam eder, saatte bir bekleyenler tekrar denenir.
  "Upload now" her ağda hemen dener. Her oturumun durumu Data → Sessions'ta görünür.
- Sunucunun uygulaması gereken API: **docs/API.md** (önerilen PostgreSQL tabloları dahil).
- Her oturum klasöründeki `sync.json` kopyalama/yükleme durumunu tutar (veri dosyası değildir).

## Dosya yapısı

```
Android/data/com.transportsense.collector/files/sessions/
  2026-11-23/
    20261123_081530_a3f1_CHEST_BUS/
      meta.json
      sensors.csv          # sabit frekanslı ızgara (seçilen Hz)
      location.csv         # GPS + network konum, ~1 Hz
      gnss_satellites.csv  # her uydu için bir satır, ~1 Hz
      battery.csv          # 2 sn'de bir
      cell.csv             # 5 sn'de bir, görülen her hücre için bir satır
```
Oturum kimliği (`20261123_081530_a3f1`) 4 telefonda **aynıdır**; klasör adı konum ve etiketi de içerir.
Dosyalar PC'ye USB (MTP) ile `Android/data/...` altından ya da uygulamadaki paylaş (ZIP) ile alınabilir.

### sensors.csv
`timestamp_ms, elapsed_ns, acc_x..z (m/s²), gyr_x..z (rad/s), mag_x..z (µT), ori_azimuth_deg, ori_pitch_deg,
ori_roll_deg, quat_w..z, grav_x..z, linacc_x..z, pressure_hpa, altitude_m, temperature_c`

- Sensörler hedef hızın ~2 katıyla dinlenir; ayrı bir zamanlayıcı iş parçacığı her `1/Hz` saniyede tüm
  sensörlerin son değerini tek satıra yazar (sample-and-hold). Böylece tüm kanallar hizalıdır.
- Orientation, rotation vector'dan (yoksa game rotation vector) hesaplanır. Altitude, basınçtan
  (standart atmosfer) türetilir. Ortam sıcaklık sensörü çoğu telefonda yoktur → boş kalır;
  batarya sıcaklığı `battery.csv` içinde her zaman vardır.
- Boş hücre = o sensör yok / henüz değer gelmedi.

### Diğer dosyalar
- `location.csv`: `timestamp_ms, elapsed_ns, gps_time_ms, provider, latitude, longitude, altitude_m, accuracy_m, vertical_accuracy_m, speed_mps, speed_accuracy_mps, bearing_deg, bearing_accuracy_deg`
- `gnss_satellites.csv`: `timestamp_ms, svid, constellation, cn0_dbhz, elevation_deg, azimuth_deg, used_in_fix, has_almanac, has_ephemeris, carrier_freq_hz`
- `battery.csv`: `timestamp_ms, level_pct, temperature_c, voltage_mv, current_ua, status, plugged, health`
- `cell.csv`: `timestamp_ms, registered, type (LTE/NR/GSM/WCDMA/…), mcc, mnc, cid, tac_lac, pci_psc_bsic, arfcn, dbm, asu, level, rsrp, rsrq, sinr_rssnr, timing_advance, operator, data_network_type`

### Zaman hizalama
`timestamp_ms` her telefonun kendi saatidir (oturum başında monotonik saate sabitlenir, NTP sıçramalarından etkilenmez).
El telefonu bağlantı boyunca NTP benzeri ping/pong ile her telefonun saat farkını ölçer (en düşük RTT'li örnek):

```
clock_offset_ms = bu telefonun saati - El telefonunun saati
el_zamanı = timestamp_ms - clock_offset_ms
```
`meta.json` içinde `clock_offset_ms_at_start` ve `clock_offset_ms_latest` (sapma kontrolü için) bulunur.

```python
import json, pandas as pd
meta = json.load(open("meta.json"))
df = pd.read_csv("sensors.csv")
df["t_hand_ms"] = df["timestamp_ms"] - (meta["clock_offset_ms_latest"] or 0)
```

## Mimari (kısa)

| Dosya | Görev |
|---|---|
| `core/Collector.kt` | Rol yönetimi, Bluetooth bağlantıları, oturum başlat/durdur, saat senkronu, saniyelik durum |
| `bt/Protocol.kt`, `bt/BtLink.kt` | RFCOMM üzerinden satır bazlı JSON mesajlar (HELLO, PING/PONG, CLOCK, START, STOP, STATUS, GROUP) |
| `record/SessionRecorder.kt` | Sensör, GPS, GNSS, batarya, hücresel kayıt ve `meta.json` |
| `service/CollectorService.kt` | Foreground service (location + connectedDevice) ve bildirim |
| `core/Readiness.kt` | Başlatma öncesi kontroller |
| `data/SessionRepository.kt` | Kayıtlı oturumların okunması, istatistikler, ZIP |
| `ui/*` | Compose ekranları |

El telefonu istemci, diğerleri RFCOMM sunucusudur (Bluetooth Classic; eşleşme gerekir).

## Notlar
- Xiaomi, Huawei, Samsung gibi markalarda arka plan kısıtlamaları kaydı kesebilir: menüden
  **Disable battery optimisation** seçin ve gerekirse uygulamayı "kısıtlamasız" yapın.
- Hücresel bilgi için konum izni ve açık konum servisi gerekir.
- 100 Hz'de yaklaşık 80 MB/saat/telefon CSV verisi oluşur.
