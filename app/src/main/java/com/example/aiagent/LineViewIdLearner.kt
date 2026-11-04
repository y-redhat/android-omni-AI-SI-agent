package com.example.aiagent

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.example.aiagent.AppLogger

object LineViewIdLearner {
    private const val PREF = "line_view_id_prefs"
    private const val KEY_ROW_ID = "talk_row_view_id"
    private const val KEY_VERSION = "learned_line_version"
    private const val LINE_PKG = "jp.naver.line.android"
    private const val KEY_ENABLED = "learning_enabled"

    fun isLearningEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)

    fun setLearningEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    @Suppress("DEPRECATION")
    fun getLineVersion(ctx: Context): String = try {
        val pi = ctx.packageManager.getPackageInfo(LINE_PKG, 0)
        "${pi.versionName}:${pi.versionCode}"
    } catch (_: Throwable) { "unknown" }

    fun getLearnedRowId(ctx: Context): String? =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_ROW_ID, null)

    fun reset(ctx: Context): Boolean {
        return try {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().apply()
            AppLogger.log("LineViewIdLearner: 学習データをリセットしました")
            true
        } catch (e: Throwable) {
            AppLogger.log("LineViewIdLearner: リセット失敗 ${e.message}")
            false
        }
    }

    /** 蟄ｦ呈ｸ医∩ｧ縲√°､LINE舌繧ｸｧｳ悟､峨ｏ｣ｦ↑代ｌｰ true */
    fun isUpToDate(ctx: Context): Boolean {
        val pref = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val savedVer = pref.getString(KEY_VERSION, null) ?: return false
        val savedId = pref.getString(KEY_ROW_ID, null) ?: return false
        return savedVer == getLineVersion(ctx) && savedId.isNotBlank()
    }

    /**
     * 医繧ｯ隕ｧ九ｉ縲瑚｡後い繧､ΒｮviewId縲阪ｒ蟄ｦ偵☆繧九
     * 迴ｾ蝨ｨｮ逕ｻ髱｢後ヨｼ繧ｯ隕ｧｧｪｴ蜷医 null 繧定ｿ斐☆亥ｭｦ偵＠ｪｼ峨
     */
    fun learnIfNeeded(ctx: Context, root: AccessibilityNodeInfo): String? {
        if (isUpToDate(ctx)) return getLearnedRowId(ctx)

        val freq = mutableMapOf<String, Int>()
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectCandidates(root, candidates)

        for (node in candidates) {
            val id = node.viewIdResourceName ?: continue
            if (!id.startsWith(LINE_PKG)) continue
            freq[id] = (freq[id] ?: 0) + 1
        }

        AppLogger.log("LineViewIdLearner: 候補ID=${freq.entries.sortedByDescending { it.value }.take(10)}")

        val best = freq.entries
            .filter { it.value >= 3 }
            .filter { entry ->
                val id = entry.key.lowercase()
                val isNoise = id.contains("badge") || id.contains("tab") ||
                              id.contains("icon") || id.contains("button") ||
                              id.contains("indicator") || id.contains("unread") ||
                              id.contains("smart_ch") || id.contains("ad_") ||
                              id.contains("sponsor")
                !isNoise
            }
            .maxByOrNull { it.value } ?: return null
        val rowId = best.key
        val version = getLineVersion(ctx)

        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY_ROW_ID, rowId)
            .putString(KEY_VERSION, version)
            .apply()

        AppLogger.log("LineViewIdLearner: 学習完了 rowId=$rowId version=$version count=${best.value}")
        return rowId
    }

    private fun collectCandidates(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        try {
            if (node.isClickable && hasTextChild(node)) out.add(node)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collectCandidates(child, out)
                if (out.none { it === child }) {
                    runCatching { child.recycle() }
                }
            }
        } catch (_: Throwable) {}
    }
    private fun hasTextChild(node: AccessibilityNodeInfo): Boolean {
        try {
            if (!node.text.isNullOrBlank()) return true
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                if (hasTextChild(c)) return true
            }
        } catch (_: Throwable) {}
        return false
    }
}
