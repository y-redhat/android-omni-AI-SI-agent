package com.example.aiagent.linealpha.send

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.calibDataStore by preferencesDataStore("line_alpha_calib")

class CalibrationStore(private val ctx: Context) {

    data class Ratio(val xRatio: Float, val yRatio: Float)

    suspend fun save(
        orientation: Int, width: Int, height: Int, fontScaleBucket: Int,
        x: Float, y: Float
    ) {
        val xR = (x / width).coerceIn(0f, 1f)
        val yR = (y / height).coerceIn(0f, 1f)
        ctx.calibDataStore.edit { prefs ->
            prefs[floatPreferencesKey("x_${orientation}_${width}_${height}_${fontScaleBucket}")] = xR
            prefs[floatPreferencesKey("y_${orientation}_${width}_${height}_${fontScaleBucket}")] = yR
        }
    }

    suspend fun load(
        orientation: Int, width: Int, height: Int, fontScaleBucket: Int
    ): Ratio? {
        val prefs = ctx.calibDataStore.data.first()
        val x = prefs[floatPreferencesKey("x_${orientation}_${width}_${height}_${fontScaleBucket}")]
        val y = prefs[floatPreferencesKey("y_${orientation}_${width}_${height}_${fontScaleBucket}")]
        return if (x != null && y != null) Ratio(x, y) else null
    }
}
