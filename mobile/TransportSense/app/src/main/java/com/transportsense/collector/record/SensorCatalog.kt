package com.transportsense.collector.record

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import org.json.JSONObject

/** The motion / environment sensors that are sampled into sensors.csv. */
object SensorCatalog {
    class Spec(val key: String, val displayName: String, val optional: Boolean, vararg val types: Int)

    val SPECS = listOf(
        Spec("acc", "Accelerometer", false, Sensor.TYPE_ACCELEROMETER),
        Spec("gyr", "Gyroscope", false, Sensor.TYPE_GYROSCOPE),
        Spec("mag", "Magnetometer", false, Sensor.TYPE_MAGNETIC_FIELD),
        // Orientation is derived from the rotation vector (falls back to the game rotation vector)
        Spec("ori", "Orientation", false, Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR),
        Spec("grav", "Gravity", false, Sensor.TYPE_GRAVITY),
        Spec("lin", "Linear acceleration", false, Sensor.TYPE_LINEAR_ACCELERATION),
        // Altitude is derived from pressure
        Spec("pres", "Pressure", false, Sensor.TYPE_PRESSURE),
        // Very few phones have an ambient temperature sensor; battery temperature is always logged.
        Spec("temp", "Ambient temperature", true, Sensor.TYPE_AMBIENT_TEMPERATURE),
    )

    fun resolve(sm: SensorManager, spec: Spec): Sensor? =
        spec.types.asSequence().mapNotNull { sm.getDefaultSensor(it) }.firstOrNull()

    @Volatile
    private var cachedMissing: List<String>? = null

    /** Required sensors that this phone does not have. */
    fun missingRequired(ctx: Context): List<String> = cachedMissing ?: run {
        val sm = ctx.getSystemService(SensorManager::class.java)
        val list = if (sm == null) SPECS.map { it.displayName }
        else SPECS.filter { !it.optional && resolve(sm, it) == null }.map { it.displayName }
        cachedMissing = list
        list
    }

    fun describe(sm: SensorManager): JSONObject = JSONObject().apply {
        SPECS.forEach { spec ->
            val s = resolve(sm, spec)
            put(spec.key, if (s == null) JSONObject.NULL else JSONObject().apply {
                put("name", s.name)
                put("vendor", s.vendor)
                put("type", s.type)
                put("string_type", s.stringType)
                put("resolution", s.resolution.toDouble())
                put("max_range", s.maximumRange.toDouble())
                put("min_delay_us", s.minDelay)
                put("max_rate_hz", if (s.minDelay > 0) 1_000_000.0 / s.minDelay else 0.0)
            })
        }
    }
}
