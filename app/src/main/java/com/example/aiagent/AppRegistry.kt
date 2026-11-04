package com.example.aiagent

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object AppRegistry {

    data class AppInfo(val label: String, val packageName: String)

    @Volatile private var apps: List<AppInfo> = emptyList()
    @Volatile private var promptList: String = ""
    @Volatile private var isScanned: Boolean = false

    private const val MAX_PROMPT_APPS = 60

    /** 非同期スキャン。完了で onDone が呼ばれる */
    fun scanAsync(context: Context, onDone: (() -> Unit)? = null) {
        val startedAt = System.currentTimeMillis()
        CoroutineScope(Dispatchers.IO).launch {
            scan(context)
            AppLogger.log("[PERF] AppRegistry scan completed in ${System.currentTimeMillis() - startedAt}ms")
            withContext(Dispatchers.Main) {
                onDone?.invoke()
            }
        }
    }

    fun scan(context: Context) {
        try {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION")
            val resolved = pm.queryIntentActivities(intent, 0)

            val list = resolved.mapNotNull { ri ->
                val ai = ri.activityInfo ?: return@mapNotNull null
                val label = try {
                    ai.loadLabel(pm).toString().trim()
                } catch (e: Exception) { null }
                if (label.isNullOrBlank()) null
                else AppInfo(sanitize(label), ai.packageName)
            }
                .distinctBy { it.packageName }
                .sortedBy { it.label }

            apps = list

            val sb = StringBuilder()
            list.take(MAX_PROMPT_APPS).forEach { app ->
                sb.append(app.label).append('=').append(app.packageName).append('\n')
            }
            promptList = sb.toString()
            isScanned = true

            AppLogger.log("AppRegistry: ${list.size} apps cached")
        } catch (e: Exception) {
            AppLogger.log("AppRegistry: scan failed ${e.message}")
        }
    }

    private fun sanitize(label: String): String {
        return label
            .replace("\n", " ")
            .replace("\r", " ")
            .replace("=", "")
            .replace("|", "/")
            .trim()
    }

    fun getPromptList(): String = promptList
    fun isReady(): Boolean = isScanned && apps.isNotEmpty()
    fun getAppCount(): Int = apps.size

    fun getTopApps(limit: Int): List<AppInfo> =
        apps.sortedBy { it.label }.take(limit)

    fun getAllApps(): List<AppInfo> = apps

    private const val ALIAS_PREF = "app_alias_prefs"

    private fun getAliases(ctx: Context?): Map<String, String> {
        if (ctx == null) return emptyMap()
        val prefs = ctx.getSharedPreferences(ALIAS_PREF, Context.MODE_PRIVATE)
        return prefs.all.mapValues { it.value as? String ?: "" }.filterValues { it.isNotBlank() }
    }

    fun addAlias(ctx: Context, spokenName: String, packageName: String) {
        val key = normalize(spokenName)
        if (key.isBlank() || packageName.isBlank()) return
        ctx.getSharedPreferences(ALIAS_PREF, Context.MODE_PRIVATE)
            .edit().putString(key, packageName).apply()
    }

    /** Exact label match only (no fuzzy). */
    fun findExact(ctx: Context? = null, query: String): String? {
        if (query.isBlank()) return null
        val key = normalize(query)
        getAliases(ctx)[key]?.let { return it }
        return apps.firstOrNull { normalize(it.label) == key }?.packageName
    }

    /** Fuzzy fallback: exact -> startsWith -> contains -> pkg contains. */
    fun findFuzzy(ctx: Context? = null, query: String): String? {
        if (query.isBlank()) return null
        val key = normalize(query)

        getAliases(ctx)[key]?.let { return it }
        apps.firstOrNull { normalize(it.label) == key }?.let { return it.packageName }
        apps.firstOrNull { normalize(it.label).startsWith(key) }?.let { return it.packageName }
        apps.firstOrNull { normalize(it.label).contains(key) }?.let { return it.packageName }
        apps.firstOrNull { it.packageName.lowercase().contains(key) }?.let { return it.packageName }
        return null
    }

    private fun normalize(s: String): String =
        s.lowercase().replace(" ", "").replace("　", "").trim()

    fun dumpToLog() {
        AppLogger.log("===== App list (${apps.size}) =====")
        apps.forEach { AppLogger.log("${it.label} | ${it.packageName}") }
        AppLogger.log("====================================")
    }
}
