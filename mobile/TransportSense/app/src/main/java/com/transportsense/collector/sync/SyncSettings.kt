package com.transportsense.collector.sync

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.UUID

data class SyncConfig(
    val serverUrl: String = "",
    val apiToken: String = "",
    val autoUpload: Boolean = true,
    val wifiOnly: Boolean = true,
    val copyToDocuments: Boolean = true,
    /** Stable random id of this phone (never shared between phones). */
    val deviceId: String = "",
    /** When the server settings were last received from the hand phone (0 = never). */
    val receivedFromHandAt: Long = 0,
) {
    val isServerConfigured: Boolean
        get() = serverUrl.startsWith("http://") || serverUrl.startsWith("https://")

    /** The part of the settings the hand phone distributes to the other phones. */
    fun sharedJson(): JSONObject = JSONObject()
        .put("url", serverUrl)
        .put("token", apiToken)
        .put("auto", autoUpload)
        .put("wifi", wifiOnly)
        .put("docs", copyToDocuments)
}

object SyncSettings {
    private const val PREFS = "sync"
    private val _config = MutableStateFlow(SyncConfig())
    val config: StateFlow<SyncConfig> = _config.asStateFlow()
    @Volatile private var loaded = false

    fun init(ctx: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            var id = p.getString("device_id", null)
            if (id.isNullOrBlank()) {
                id = UUID.randomUUID().toString()
                p.edit().putString("device_id", id).apply()
            }
            _config.value = SyncConfig(
                serverUrl = p.getString("url", "") ?: "",
                apiToken = p.getString("token", "") ?: "",
                autoUpload = p.getBoolean("auto", true),
                wifiOnly = p.getBoolean("wifi", true),
                copyToDocuments = p.getBoolean("docs", true),
                deviceId = id,
                receivedFromHandAt = p.getLong("from_hand_at", 0),
            )
            loaded = true
        }
    }

    fun current(ctx: Context): SyncConfig {
        init(ctx)
        return _config.value
    }

    fun update(ctx: Context, cfg: SyncConfig) {
        init(ctx)
        val c = cfg.copy(serverUrl = cfg.serverUrl.trim().trimEnd('/'), apiToken = cfg.apiToken.trim(), deviceId = _config.value.deviceId)
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("url", c.serverUrl)
            .putString("token", c.apiToken)
            .putBoolean("auto", c.autoUpload)
            .putBoolean("wifi", c.wifiOnly)
            .putBoolean("docs", c.copyToDocuments)
            .putLong("from_hand_at", c.receivedFromHandAt)
            .apply()
        _config.value = c
    }

    /** Applies settings sent by the hand phone. Returns true if anything changed. */
    fun applyFromHand(ctx: Context, o: JSONObject): Boolean {
        val cur = current(ctx)
        val next = cur.copy(
            serverUrl = o.optString("url", cur.serverUrl),
            apiToken = o.optString("token", cur.apiToken),
            autoUpload = o.optBoolean("auto", cur.autoUpload),
            wifiOnly = o.optBoolean("wifi", cur.wifiOnly),
            copyToDocuments = o.optBoolean("docs", cur.copyToDocuments),
        )
        val changed = next != cur
        update(ctx, next.copy(receivedFromHandAt = System.currentTimeMillis()))
        return changed
    }
}
