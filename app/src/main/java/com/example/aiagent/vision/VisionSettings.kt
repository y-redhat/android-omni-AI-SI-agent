package com.example.aiagent.vision

import android.content.Context

object VisionSettings {
    private const val PREF = "vision_settings"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_CONSENTED = "consented"
    private const val KEY_BLOCKED_APPS = "blocked_apps"
    private const val KEY_MAX_STEPS = "max_steps"
    private const val KEY_DAILY_RUNS = "daily_runs"
    private const val KEY_DAILY_RUNS_DATE = "daily_runs_date"
    private const val MAX_DAILY_RUNS = 50

    private val DEFAULT_BLOCKED = setOf(
        "com.android.settings",
        "com.android.vending",
        "com.google.android.apps.walletnfcrel",
        "jp.naver.line.android",
        "com.android.phone",
        "com.android.mms",
        "com.paypal.android.p2pmobile",
        "com.ubercab.eats",
        "jp.mufg.bk.applisp.app",
        "jp.co.mizuhobank.banking",
        "jp.co.smbc.direct",
        "jp.postbank.app",
    )

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun hasConsented(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getBoolean(KEY_CONSENTED, false)

    fun setConsented(ctx: Context, v: Boolean) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_CONSENTED, v).apply()
    }

    fun getBlockedApps(ctx: Context): Set<String> {
        val pref = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return pref.getStringSet(KEY_BLOCKED_APPS, DEFAULT_BLOCKED) ?: DEFAULT_BLOCKED
    }

    fun setBlockedApps(ctx: Context, apps: Set<String>) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_BLOCKED_APPS, apps).apply()
    }

    fun addBlockedApp(ctx: Context, pkg: String) {
        setBlockedApps(ctx, getBlockedApps(ctx) + pkg)
    }

    fun removeBlockedApp(ctx: Context, pkg: String) {
        setBlockedApps(ctx, getBlockedApps(ctx) - pkg)
    }

    fun isPackageAllowed(ctx: Context, pkg: String): Boolean {
        if (pkg.isBlank()) return false
        return pkg !in getBlockedApps(ctx)
    }

    fun getMaxSteps(ctx: Context): Int =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getInt(KEY_MAX_STEPS, 15)

    fun setMaxSteps(ctx: Context, v: Int) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putInt(KEY_MAX_STEPS, v.coerceIn(3, 30)).apply()
    }

    fun getDailyRuns(ctx: Context): Int {
        val pref = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault()).format(java.util.Date())
        val savedDate = pref.getString(KEY_DAILY_RUNS_DATE, "")
        if (savedDate != today) return 0
        return pref.getInt(KEY_DAILY_RUNS, 0)
    }

    fun recordRun(ctx: Context) {
        val pref = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault()).format(java.util.Date())
        val savedDate = pref.getString(KEY_DAILY_RUNS_DATE, "")
        val editor = pref.edit()
        if (savedDate != today) {
            editor.putString(KEY_DAILY_RUNS_DATE, today)
            editor.putInt(KEY_DAILY_RUNS, 1)
        } else {
            editor.putInt(KEY_DAILY_RUNS, pref.getInt(KEY_DAILY_RUNS, 0) + 1)
        }
        editor.apply()
    }

    fun canRun(ctx: Context, foregroundPackage: String?): Boolean {
        if (!isEnabled(ctx)) return false
        if (!hasConsented(ctx)) return false
        if (foregroundPackage.isNullOrBlank()) return false
        if (!isPackageAllowed(ctx, foregroundPackage)) return false
        if (getDailyRuns(ctx) >= MAX_DAILY_RUNS) return false
        return true
    }
}