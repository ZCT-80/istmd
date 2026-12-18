package com.transportsense.collector.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Live status of one phone. Every phone builds its own status once per second;
 * followers send it to the hand phone, the hand phone broadcasts the statuses of
 * all phones back to everybody (GROUP message).
 */
data class PeerStatus(
    val position: Position? = null,
    val deviceName: String = "",
    val recording: Boolean = false,
    val sessionId: String? = null,
    val label: TransportMode? = null,
    val rateHz: Int = 0,
    val elapsedMs: Long = 0,
    val samples: Long = 0,
    val actualHz: Float = 0f,
    val battery: Int = -1,
    val batteryTempC: Float = Float.NaN,
    val freeMb: Long = -1,
    val gpsEnabled: Boolean = false,
    val satsUsed: Int = 0,
    val satsInView: Int = 0,
    val hasFix: Boolean = false,
    val missingSensors: List<String> = emptyList(),
    val permissionsOk: Boolean = true,
    val clockSynced: Boolean = false,
    /** Filled in by the hand phone when it broadcasts the group. */
    val linkOk: Boolean = true,
    val lastSeenSec: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("pos", position?.name ?: "")
        put("name", deviceName)
        put("rec", recording)
        put("sid", sessionId ?: "")
        put("label", label?.name ?: "")
        put("rate", rateHz)
        put("el", elapsedMs)
        put("n", samples)
        put("hz", if (actualHz.isFinite()) actualHz.toDouble() else 0.0)
        put("bat", battery)
        if (batteryTempC.isFinite()) put("btemp", batteryTempC.toDouble())
        put("free", freeMb)
        put("gps", gpsEnabled)
        put("su", satsUsed)
        put("sv", satsInView)
        put("fix", hasFix)
        put("miss", JSONArray(missingSensors))
        put("perm", permissionsOk)
        put("clk", clockSynced)
        put("link", linkOk)
        put("seen", lastSeenSec)
    }

    companion object {
        fun fromJson(o: JSONObject): PeerStatus {
            val miss = o.optJSONArray("miss")
            return PeerStatus(
                position = Position.fromName(o.optString("pos")),
                deviceName = o.optString("name"),
                recording = o.optBoolean("rec"),
                sessionId = o.optString("sid").ifBlank { null },
                label = TransportMode.fromName(o.optString("label")),
                rateHz = o.optInt("rate"),
                elapsedMs = o.optLong("el"),
                samples = o.optLong("n"),
                actualHz = o.optDouble("hz", 0.0).toFloat(),
                battery = o.optInt("bat", -1),
                batteryTempC = if (o.has("btemp")) o.optDouble("btemp").toFloat() else Float.NaN,
                freeMb = o.optLong("free", -1),
                gpsEnabled = o.optBoolean("gps"),
                satsUsed = o.optInt("su"),
                satsInView = o.optInt("sv"),
                hasFix = o.optBoolean("fix"),
                missingSensors = if (miss == null) emptyList() else List(miss.length()) { miss.optString(it) },
                permissionsOk = o.optBoolean("perm", true),
                clockSynced = o.optBoolean("clk"),
                linkOk = o.optBoolean("link", true),
                lastSeenSec = o.optInt("seen"),
            )
        }
    }
}
