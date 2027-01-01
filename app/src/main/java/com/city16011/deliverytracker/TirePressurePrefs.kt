package com.city16011.deliverytracker

import android.content.Context

data class TirePressureSettings(
    val front: Double = 33.0,
    val rear: Double = 40.0,
    val unit: String = "PSI",
    val sensorBound: Boolean = false
)

object TirePressurePrefs {
    private const val PREFS_NAME = "tire_pressure_prefs"
    private const val KEY_FRONT = "front"
    private const val KEY_REAR = "rear"
    private const val KEY_UNIT = "unit"
    private const val KEY_SENSOR_BOUND = "sensor_bound"

    fun load(context: Context): TirePressureSettings {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return TirePressureSettings(
            front = prefs.getFloat(KEY_FRONT, 33f).toDouble(),
            rear = prefs.getFloat(KEY_REAR, 40f).toDouble(),
            unit = prefs.getString(KEY_UNIT, "PSI")?.takeIf { it in setOf("PSI", "bar", "kPa") } ?: "PSI",
            sensorBound = prefs.getBoolean(KEY_SENSOR_BOUND, false)
        )
    }

    fun save(context: Context, front: Double, rear: Double, unit: String): Boolean {
        if (!front.isFinite() || !rear.isFinite() || front <= 0.0 || rear <= 0.0 ||
            front > 250.0 || rear > 250.0 || unit !in setOf("PSI", "bar", "kPa")
        ) return false
        return runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putFloat(KEY_FRONT, front.toFloat())
                .putFloat(KEY_REAR, rear.toFloat())
                .putString(KEY_UNIT, unit)
                .apply()
            true
        }.getOrDefault(false)
    }

    fun setSensorBound(context: Context, bound: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_SENSOR_BOUND, bound)
            .apply()
    }
}
