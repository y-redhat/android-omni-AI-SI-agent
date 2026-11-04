package com.example.aiagent

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager

object Perf {
    private const val PREFS = "agent_prefs"
    private const val FORCE_LIGHT_KEY = "force_light"

    @Volatile var forceLight: Boolean = false

    fun load(context: Context) {
        forceLight = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(FORCE_LIGHT_KEY, false)
    }

    fun setForceLight(context: Context, enabled: Boolean) {
        forceLight = enabled
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(FORCE_LIGHT_KEY, enabled).apply()
    }

    fun isLight(context: Context): Boolean {
        if (forceLight) return true
        val power = context.getSystemService(PowerManager::class.java)
        if (power?.isPowerSaveMode == true) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            power?.currentThermalStatus?.let { it >= PowerManager.THERMAL_STATUS_MODERATE } == true
        ) return true
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
        return memory.lowMemory
    }

    fun maxSteps(context: Context): Int = if (isLight(context)) 6 else 10
}
