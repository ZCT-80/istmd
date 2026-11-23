package com.transportsense.collector.record

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.telephony.CellInfo
import android.telephony.TelephonyManager
import android.util.Log
import com.transportsense.collector.BuildConfig
import com.transportsense.collector.core.Permissions
import com.transportsense.collector.model.Position
import com.transportsense.collector.model.TransportMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

data class SessionInfo(
    val sessionId: String,
    val position: Position,
    val label: TransportMode,
    val rateHz: Int,
    /** Wall-clock start time on the hand phone (same for all phones of a session). */
    val handStartWallMs: Long,
    /** This phone's clock minus the hand phone's clock, in ms (0 on the hand phone, null if unknown). */
    val clockOffsetMs: Long?,
    val clockRttMs: Long?,
    val peersAtStart: List<String>,
)

data class RecorderSnapshot(
    val elapsedMs: Long,
    val samples: Long,
    val actualHz: Float,
    val satsUsed: Int,
    val satsInView: Int,
    val hasRecentFix: Boolean,
    val locationFixes: Long,
)

/**
 * Records one session on this phone.
 *
 * Motion/environment sensors are registered at ~2x the target rate and a dedicated
 * ticker thread samples the latest value of every sensor on a fixed grid
 * (sample-and-hold) at exactly `rateHz`, giving one aligned row per tick in sensors.csv.
 * Location, GNSS satellites, battery and cell info are event based and go to their own files.
 */
@SuppressLint("MissingPermission")
class SessionRecorder(private val ctx: Context, val info: SessionInfo) : SensorEventListener {

    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val lm = ctx.getSystemService(LocationManager::class.java)
    private val tm: TelephonyManager? = ctx.getSystemService(TelephonyManager::class.java)
    private val bm: BatteryManager? = ctx.getSystemService(BatteryManager::class.java)

    val dir: File = File(
        sessionsRoot(ctx),
        "${dayFormat().format(Date())}/${info.sessionId}_${info.position.code}_${info.label.name}",
    )

    private val sensorThread = HandlerThread("ts-sensors", Process.THREAD_PRIORITY_DISPLAY)
    private lateinit var handler: Handler
    private var tickerThread: Thread? = null
    private val running = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null

    private lateinit var sensorsCsv: CsvWriter
    private lateinit var locationCsv: CsvWriter
    private lateinit var satellitesCsv: CsvWriter
    private lateinit var batteryCsv: CsvWriter
    private lateinit var cellCsv: CsvWriter

    // time anchors: monotonic elapsedRealtime -> wall clock, fixed for the whole session
    private var wall0 = 0L
    private var el0Ns = 0L
    private var endWall = 0L

    // latest sensor values (guarded by lock)
    private val lock = Any()
    private val acc = nanArray(3)
    private val gyr = nanArray(3)
    private val mag = nanArray(3)
    private val grav = nanArray(3)
    private val lin = nanArray(3)
    private val rot = nanArray(4)
    private var rotLen = 0
    private var pressure = Float.NaN
    private var temperature = Float.NaN
    private var oriSensor: Sensor? = null

    private val samples = AtomicLong()
    private val fixes = AtomicLong()
    @Volatile private var satsUsed = 0
    @Volatile private var satsInView = 0
    @Volatile private var lastFixElapsed = 0L
    @Volatile private var latestOffset: Long? = info.clockOffsetMs
    @Volatile private var latestRtt: Long? = info.clockRttMs

    private var snapLastSamples = 0L
    private var snapLastNs = 0L
    private var snapHz = 0f

    // ---------------------------------------------------------------- lifecycle

    fun start() {
        if (!running.compareAndSet(false, true)) return
        if (!dir.mkdirs() && !dir.isDirectory) {
            running.set(false)
            throw IllegalStateException("Cannot create ${dir.absolutePath}")
        }
        wall0 = System.currentTimeMillis()
        el0Ns = SystemClock.elapsedRealtimeNanos()

        sensorsCsv = CsvWriter(File(dir, "sensors.csv"), SENSORS_HEADER)
        locationCsv = CsvWriter(File(dir, "location.csv"), LOCATION_HEADER)
        satellitesCsv = CsvWriter(File(dir, "gnss_satellites.csv"), SATELLITES_HEADER)
        batteryCsv = CsvWriter(File(dir, "battery.csv"), BATTERY_HEADER)
        cellCsv = CsvWriter(File(dir, "cell.csv"), CellLogger.HEADER)

        sensorThread.start()
        handler = Handler(sensorThread.looper)

        // Motion sensors: 2x oversampling, never faster than 200 Hz.
        val periodUs = maxOf(1_000_000 / (info.rateHz * 2), 5_000)
        if (sm != null) {
            SensorCatalog.SPECS.forEach { spec ->
                val s = SensorCatalog.resolve(sm, spec) ?: return@forEach
                if (spec.key == "ori") oriSensor = s
                sm.registerListener(this, s, periodUs, handler)
            }
        }

        if (lm != null && Permissions.hasLocation(ctx)) {
            val providers = runCatching { lm.allProviders }.getOrDefault(emptyList())
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (p in providers) {
                    runCatching { lm.requestLocationUpdates(p, 1000L, 0f, locationListener, sensorThread.looper) }
                        .onFailure { Log.w(TAG, "location $p", it) }
                }
            }
            runCatching { lm.registerGnssStatusCallback(gnssCallback, handler) }
                .onFailure { Log.w(TAG, "gnss", it) }
        }

        wakeLock = ctx.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TransportSense:recording")
            ?.apply { setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L) }

        snapLastNs = el0Ns
        tickerThread = Thread(::tickerLoop, "ts-ticker").apply { start() }
        handler.post(periodic)
        writeMeta("recording")
    }

    fun stop(status: String) {
        if (!running.compareAndSet(true, false)) return
        tickerThread?.let { LockSupport.unpark(it); runCatching { it.join(1500) } }
        runCatching { sm?.unregisterListener(this) }
        runCatching { lm?.removeUpdates(locationListener) }
        runCatching { lm?.unregisterGnssStatusCallback(gnssCallback) }
        handler.removeCallbacksAndMessages(null)
        endWall = wallMs(SystemClock.elapsedRealtimeNanos())
        listOf(sensorsCsv, locationCsv, satellitesCsv, batteryCsv, cellCsv).forEach { it.close() }
        writeMeta(status)
        sensorThread.quitSafely()
        runCatching { wakeLock?.release() }
    }

    fun updateClock(offsetMs: Long, rttMs: Long) {
        latestOffset = offsetMs
        latestRtt = rttMs
    }

    @Synchronized
    fun snapshot(): RecorderSnapshot {
        val now = SystemClock.elapsedRealtimeNanos()
        val n = samples.get()
        val dt = (now - snapLastNs) / 1e9f
        if (dt >= 0.5f) {
            snapHz = (n - snapLastSamples) / dt
            snapLastSamples = n
            snapLastNs = now
        }
        return RecorderSnapshot(
            elapsedMs = (now - el0Ns) / 1_000_000,
            samples = n,
            actualHz = snapHz,
            satsUsed = satsUsed,
            satsInView = satsInView,
            hasRecentFix = lastFixElapsed > 0 && SystemClock.elapsedRealtime() - lastFixElapsed < 5_000,
            locationFixes = fixes.get(),
        )
    }

    private fun wallMs(elapsedNs: Long): Long = wall0 + (elapsedNs - el0Ns) / 1_000_000

    // ---------------------------------------------------------------- sensors

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        synchronized(lock) {
            when (e.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> copy3(v, acc)
                Sensor.TYPE_GYROSCOPE -> copy3(v, gyr)
                Sensor.TYPE_MAGNETIC_FIELD -> copy3(v, mag)
                Sensor.TYPE_GRAVITY -> copy3(v, grav)
                Sensor.TYPE_LINEAR_ACCELERATION -> copy3(v, lin)
                Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR -> if (e.sensor == oriSensor) {
                    rotLen = minOf(v.size, 4)
                    for (i in 0 until rotLen) rot[i] = v[i]
                }
                Sensor.TYPE_PRESSURE -> pressure = v[0]
                Sensor.TYPE_AMBIENT_TEMPERATURE -> temperature = v[0]
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun tickerLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val periodNs = 1_000_000_000L / info.rateHz
        val sb = StringBuilder(512)
        val a = FloatArray(3); val g = FloatArray(3); val m = FloatArray(3)
        val gr = FloatArray(3); val li = FloatArray(3)
        val r4 = FloatArray(4); val r3 = FloatArray(3)
        val rm = FloatArray(9); val ori = FloatArray(3); val q = FloatArray(4)
        var next = SystemClock.elapsedRealtimeNanos() + periodNs

        while (running.get()) {
            var now = SystemClock.elapsedRealtimeNanos()
            while (now < next && running.get()) {
                LockSupport.parkNanos(next - now)
                now = SystemClock.elapsedRealtimeNanos()
            }
            if (!running.get()) break

            var rl = 0
            var p = Float.NaN
            var t = Float.NaN
            synchronized(lock) {
                acc.copyInto(a); gyr.copyInto(g); mag.copyInto(m); grav.copyInto(gr); lin.copyInto(li)
                rl = rotLen
                if (rl >= 4) rot.copyInto(r4) else if (rl == 3) rot.copyInto(r3, 0, 0, 3)
                p = pressure; t = temperature
            }

            var az = Float.NaN; var pitch = Float.NaN; var roll = Float.NaN
            var qw = Float.NaN; var qx = Float.NaN; var qy = Float.NaN; var qz = Float.NaN
            if (rl >= 3) {
                val rv = if (rl >= 4) r4 else r3
                SensorManager.getRotationMatrixFromVector(rm, rv)
                SensorManager.getOrientation(rm, ori)
                az = Math.toDegrees(ori[0].toDouble()).toFloat()
                pitch = Math.toDegrees(ori[1].toDouble()).toFloat()
                roll = Math.toDegrees(ori[2].toDouble()).toFloat()
                SensorManager.getQuaternionFromVector(q, rv)
                qw = q[0]; qx = q[1]; qy = q[2]; qz = q[3]
            }
            val alt = if (p.isNaN()) Float.NaN else SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, p)

            sb.setLength(0)
            sb.append(wallMs(now)).append(',').append(now)
            f(sb, a[0]); f(sb, a[1]); f(sb, a[2])
            f(sb, g[0]); f(sb, g[1]); f(sb, g[2])
            f(sb, m[0]); f(sb, m[1]); f(sb, m[2])
            f(sb, az); f(sb, pitch); f(sb, roll)
            f(sb, qw); f(sb, qx); f(sb, qy); f(sb, qz)
            f(sb, gr[0]); f(sb, gr[1]); f(sb, gr[2])
            f(sb, li[0]); f(sb, li[1]); f(sb, li[2])
            f(sb, p); f(sb, alt); f(sb, t)
            sensorsCsv.line(sb)
            samples.incrementAndGet()

            next += periodNs
            // If we fell far behind (e.g. long GC pause), skip ahead instead of bursting.
            if (now - next > 500_000_000L) next = now + periodNs
        }
    }

    // ---------------------------------------------------------------- location / GNSS

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(l: Location) = writeLocation(l)
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    private fun writeLocation(l: Location) {
        if (l.provider == LocationManager.GPS_PROVIDER) {
            lastFixElapsed = SystemClock.elapsedRealtime()
        }
        fixes.incrementAndGet()
        val sb = StringBuilder(256)
        sb.append(wallMs(l.elapsedRealtimeNanos)).append(',')
            .append(l.elapsedRealtimeNanos).append(',')
            .append(l.time).append(',')
            .append(l.provider ?: "").append(',')
            .append(l.latitude).append(',')
            .append(l.longitude)
        d(sb, if (l.hasAltitude()) l.altitude else Double.NaN)
        f(sb, if (l.hasAccuracy()) l.accuracy else Float.NaN)
        f(sb, if (l.hasVerticalAccuracy()) l.verticalAccuracyMeters else Float.NaN)
        f(sb, if (l.hasSpeed()) l.speed else Float.NaN)
        f(sb, if (l.hasSpeedAccuracy()) l.speedAccuracyMetersPerSecond else Float.NaN)
        f(sb, if (l.hasBearing()) l.bearing else Float.NaN)
        f(sb, if (l.hasBearingAccuracy()) l.bearingAccuracyDegrees else Float.NaN)
        locationCsv.line(sb)
    }

    private val gnssCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val ts = wallMs(SystemClock.elapsedRealtimeNanos())
            var used = 0
            val sb = StringBuilder(128)
            for (i in 0 until status.satelliteCount) {
                val u = status.usedInFix(i)
                if (u) used++
                sb.setLength(0)
                sb.append(ts).append(',')
                    .append(status.getSvid(i)).append(',')
                    .append(constellationName(status.getConstellationType(i)))
                f(sb, status.getCn0DbHz(i))
                f(sb, status.getElevationDegrees(i))
                f(sb, status.getAzimuthDegrees(i))
                sb.append(',').append(if (u) 1 else 0)
                    .append(',').append(if (status.hasAlmanacData(i)) 1 else 0)
                    .append(',').append(if (status.hasEphemerisData(i)) 1 else 0)
                f(sb, if (status.hasCarrierFrequencyHz(i)) status.getCarrierFrequencyHz(i) else Float.NaN)
                satellitesCsv.line(sb)
            }
            satsInView = status.satelliteCount
            satsUsed = used
        }

        override fun onStopped() {
            satsInView = 0
            satsUsed = 0
        }
    }

    // ---------------------------------------------------------------- periodic: battery, cell, flush, meta

    private var periodicCount = 0L
    private val periodic = object : Runnable {
        override fun run() {
            if (!running.get()) return
            periodicCount++
            runCatching { if (periodicCount % 2 == 0L) writeBattery() }.onFailure { Log.w(TAG, "battery", it) }
            runCatching { if (periodicCount % 5 == 1L) requestCells() }.onFailure { Log.w(TAG, "cell", it) }
            if (periodicCount % 2 == 0L) {
                listOf(sensorsCsv, locationCsv, satellitesCsv, batteryCsv, cellCsv).forEach { it.flush() }
            }
            if (periodicCount % 10 == 0L) writeMeta("recording")
            handler.postDelayed(this, 1000)
        }
    }

    private fun writeBattery() {
        val i: Intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val pct = if (level >= 0 && scale > 0) level * 100f / scale else Float.NaN
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val voltage = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
        val current = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE
        val sb = StringBuilder(96)
        sb.append(wallMs(SystemClock.elapsedRealtimeNanos()))
        f(sb, pct)
        f(sb, if (temp == Int.MIN_VALUE) Float.NaN else temp / 10f)
        sb.append(',').append(if (voltage >= 0) voltage.toString() else "")
        sb.append(',').append(if (current == Int.MIN_VALUE) "" else current.toString())
        sb.append(',').append(batteryStatusName(i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)))
        sb.append(',').append(i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0))
        sb.append(',').append(i.getIntExtra(BatteryManager.EXTRA_HEALTH, 0))
        batteryCsv.line(sb)
    }

    private val handlerExecutor = Executor { r -> if (running.get()) handler.post(r) }

    private fun requestCells() {
        val t = tm ?: return
        if (!Permissions.hasLocation(ctx)) return
        if (Build.VERSION.SDK_INT >= 29) {
            t.requestCellInfoUpdate(handlerExecutor, object : TelephonyManager.CellInfoCallback() {
                override fun onCellInfo(cellInfo: MutableList<CellInfo>) = writeCells(cellInfo)
            })
        } else {
            writeCells(t.allCellInfo ?: emptyList())
        }
    }

    private fun writeCells(cells: List<CellInfo>) {
        if (!running.get()) return
        val t = tm ?: return
        val ts = wallMs(SystemClock.elapsedRealtimeNanos())
        val netType = runCatching { t.dataNetworkType }.getOrNull()
        val operator = runCatching { t.networkOperatorName }.getOrNull()
        CellLogger.rows(ts, cells, operator, netType).forEach { cellCsv.line(it) }
    }

    // ---------------------------------------------------------------- meta.json

    @Synchronized
    private fun writeMeta(status: String) {
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val end = if (status == "recording") wallMs(nowNs) else endWall
        val o = JSONObject().apply {
            put("format_version", 1)
            put("app_version", BuildConfig.VERSION_NAME)
            put("session_id", info.sessionId)
            put("position", info.position.name)
            put("label", info.label.name)
            put("label_display", info.label.displayName)
            put("rate_hz", info.rateHz)
            put("status", status)
            put("start_wall_ms", wall0)
            put("start_elapsed_ns", el0Ns)
            put("end_wall_ms", end)
            put("duration_ms", end - wall0)
            put("samples", samples.get())
            put("location_fixes", fixes.get())
            put("timezone", TimeZone.getDefault().id)
            put("hand_start_wall_ms", info.handStartWallMs)
            put("clock_offset_ms_at_start", info.clockOffsetMs ?: JSONObject.NULL)
            put("clock_rtt_ms_at_start", info.clockRttMs ?: JSONObject.NULL)
            put("clock_offset_ms_latest", latestOffset ?: JSONObject.NULL)
            put("clock_rtt_ms_latest", latestRtt ?: JSONObject.NULL)
            put("clock_note", "clock_offset = this phone clock - hand phone clock; hand_time = timestamp_ms - clock_offset")
            put("peers_at_start", JSONArray(info.peersAtStart))
            put("device", JSONObject().apply {
                put("manufacturer", Build.MANUFACTURER)
                put("model", Build.MODEL)
                put("android", Build.VERSION.RELEASE)
                put("sdk", Build.VERSION.SDK_INT)
            })
            if (sm != null) put("sensors", SensorCatalog.describe(sm))
            put("files", JSONObject().apply {
                if (::sensorsCsv.isInitialized) {
                    put("sensors.csv", sensorsCsv.rows)
                    put("location.csv", locationCsv.rows)
                    put("gnss_satellites.csv", satellitesCsv.rows)
                    put("battery.csv", batteryCsv.rows)
                    put("cell.csv", cellCsv.rows)
                }
            })
        }
        runCatching {
            val tmp = File(dir, "meta.json.tmp")
            tmp.writeText(o.toString(2))
            if (!tmp.renameTo(File(dir, "meta.json"))) {
                File(dir, "meta.json").writeText(o.toString(2))
                tmp.delete()
            }
        }.onFailure { Log.e(TAG, "meta write failed", it) }
    }

    // ---------------------------------------------------------------- helpers

    companion object {
        private const val TAG = "SessionRecorder"

        const val SENSORS_HEADER =
            "timestamp_ms,elapsed_ns," +
                "acc_x,acc_y,acc_z," +
                "gyr_x,gyr_y,gyr_z," +
                "mag_x,mag_y,mag_z," +
                "ori_azimuth_deg,ori_pitch_deg,ori_roll_deg," +
                "quat_w,quat_x,quat_y,quat_z," +
                "grav_x,grav_y,grav_z," +
                "linacc_x,linacc_y,linacc_z," +
                "pressure_hpa,altitude_m,temperature_c"
        const val LOCATION_HEADER =
            "timestamp_ms,elapsed_ns,gps_time_ms,provider,latitude,longitude,altitude_m,accuracy_m," +
                "vertical_accuracy_m,speed_mps,speed_accuracy_mps,bearing_deg,bearing_accuracy_deg"
        const val SATELLITES_HEADER =
            "timestamp_ms,svid,constellation,cn0_dbhz,elevation_deg,azimuth_deg,used_in_fix," +
                "has_almanac,has_ephemeris,carrier_freq_hz"
        const val BATTERY_HEADER =
            "timestamp_ms,level_pct,temperature_c,voltage_mv,current_ua,status,plugged,health"

        fun sessionsRoot(ctx: Context): File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "sessions")
        fun dayFormat() = SimpleDateFormat("yyyy-MM-dd", Locale.US)

        private fun nanArray(n: Int) = FloatArray(n) { Float.NaN }

        private fun copy3(src: FloatArray, dst: FloatArray) {
            dst[0] = src[0]; dst[1] = src[1]; dst[2] = src[2]
        }

        private fun f(sb: StringBuilder, v: Float) {
            sb.append(',')
            if (!v.isNaN()) sb.append(v)
        }

        private fun d(sb: StringBuilder, v: Double) {
            sb.append(',')
            if (!v.isNaN()) sb.append(v)
        }

        fun constellationName(t: Int): String = when (t) {
            GnssStatus.CONSTELLATION_GPS -> "GPS"
            GnssStatus.CONSTELLATION_SBAS -> "SBAS"
            GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
            GnssStatus.CONSTELLATION_QZSS -> "QZSS"
            GnssStatus.CONSTELLATION_BEIDOU -> "BEIDOU"
            GnssStatus.CONSTELLATION_GALILEO -> "GALILEO"
            7 -> "IRNSS"
            else -> "UNKNOWN"
        }

        private fun batteryStatusName(s: Int): String = when (s) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            BatteryManager.BATTERY_STATUS_FULL -> "full"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
            else -> "unknown"
        }
    }
}
