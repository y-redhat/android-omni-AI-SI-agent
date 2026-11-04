package com.example.aiagent

import android.content.Context
import com.example.aiagent.AppLogger

object NotifSettings {
    private const val PREF = "notif_prefs"

    fun isReadAllowed(ctx: Context, pkg: String): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getBoolean("read_$pkg", false)

    fun setReadAllowed(ctx: Context, pkg: String, allowed: Boolean) {
        val ok = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putBoolean("read_$pkg", allowed).commit()
        AppLogger.log("NotifSettings: setReadAllowed pkg=$pkg allowed=$allowed commit=$ok")
    }

    fun isSummarizeAllowed(ctx: Context, pkg: String): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getBoolean("sum_$pkg", false)

    fun setSummarizeAllowed(ctx: Context, pkg: String, allowed: Boolean) {
        val ok = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putBoolean("sum_$pkg", allowed).commit()
        AppLogger.log("NotifSettings: setSummarizeAllowed pkg=$pkg allowed=$allowed commit=$ok")
    }

    fun getReadAllowedPackages(ctx: Context): Set<String> =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .all.filterKeys { it.startsWith("read_") }
            .filterValues { (it as? Boolean) == true }
            .keys.map { it.removePrefix("read_") }
            .toSet()
}
