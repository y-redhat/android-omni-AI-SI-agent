package com.example.aiagent.linealpha

import android.content.Context

object PerConversationGate {
    private const val PREF = "line_alpha_per_conv"
    private const val MODE_ALL = "all"
    private const val MODE_WHITELIST = "whitelist"
    private const val MODE_BLACKLIST = "blacklist"
    private const val KEY_MODE = "mode"
    private const val KEY_LIST = "list"

    fun getMode(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_MODE, MODE_ALL) ?: MODE_ALL

    fun setMode(ctx: Context, mode: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_MODE, mode).apply()
    }

    fun getList(ctx: Context): Set<String> =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getStringSet(KEY_LIST, emptySet())?.toSet() ?: emptySet()

    fun setList(ctx: Context, list: Set<String>) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putStringSet(KEY_LIST, list).apply()
    }

    fun addTo(ctx: Context, name: String) { setList(ctx, getList(ctx) + name) }
    fun removeFrom(ctx: Context, name: String) { setList(ctx, getList(ctx) - name) }

    fun shouldReply(ctx: Context, conversationName: String?): Boolean {
        if (conversationName.isNullOrBlank()) return getMode(ctx) != MODE_WHITELIST
        val list = getList(ctx)

        fun normalize(s: String): String {
            var out = s.replace(Regex("[\\s　]+"), "")
                .replace(Regex("(さん|様|ちゃん|君|くん)$"), "")
                .lowercase()
            out = out.map { char ->
                if (char.code in 0xFF01..0xFF5E) (char.code - 0xFEE0).toChar() else char
            }.joinToString("")
            return out
        }

        val target = normalize(conversationName)
        if (target.isBlank()) return getMode(ctx) != MODE_WHITELIST

        val isMatch = list.any { entry ->
            val normalizedEntry = normalize(entry)
            if (normalizedEntry.isBlank()) return@any false
            target.contains(normalizedEntry) || normalizedEntry.contains(target)
        }

        return when (getMode(ctx)) {
            MODE_WHITELIST -> isMatch
            MODE_BLACKLIST -> !isMatch
            else -> true
        }
    }
}
