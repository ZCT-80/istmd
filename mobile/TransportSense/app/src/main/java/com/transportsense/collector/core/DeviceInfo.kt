package com.transportsense.collector.core

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import androidx.core.content.ContextCompat

object DeviceInfo {
    fun deviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    private fun batteryIntent(ctx: Context): Intent? =
        runCatching { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()

    fun batteryPercent(ctx: Context): Int {
        val i = batteryIntent(ctx) ?: return -1
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) level * 100 / scale else -1
    }

    fun batteryTempC(ctx: Context): Float {
        val t = batteryIntent(ctx)?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: return Float.NaN
        return if (t == Int.MIN_VALUE) Float.NaN else t / 10f
    }

    fun freeStorageMb(ctx: Context): Long = runCatching {
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        StatFs(dir.path).availableBytes / (1024L * 1024L)
    }.getOrDefault(-1L)

    fun gpsEnabled(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(LocationManager::class.java)?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true
    }.getOrDefault(false)
}

object Permissions {
    fun required(): Array<String> = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    fun has(ctx: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED

    fun missing(ctx: Context): List<String> = required().filterNot { has(ctx, it) }

    fun allGranted(ctx: Context): Boolean = missing(ctx).isEmpty()

    fun hasLocation(ctx: Context): Boolean = has(ctx, Manifest.permission.ACCESS_FINE_LOCATION)

    fun hasBluetooth(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || has(ctx, Manifest.permission.BLUETOOTH_CONNECT)
}
