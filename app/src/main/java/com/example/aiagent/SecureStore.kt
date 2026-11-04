package com.example.aiagent

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

object SecureStore {
    private const val FILE = "secure_agent_prefs"
    private const val KEY_GROQ = "groq_api_key"
    private const val KEY_SARASHINA = "sarashina_api_key"
    private const val KEY_BEAM = "beam_api_key"

    private fun prefs(ctx: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(ctx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            ctx, FILE, masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun getGroqKey(ctx: Context): String =
        prefs(ctx).getString(KEY_GROQ, "") ?: ""

    fun setGroqKey(ctx: Context, key: String) {
        prefs(ctx).edit().putString(KEY_GROQ, key.trim()).apply()
    }

    fun hasGroqKey(ctx: Context): Boolean = getGroqKey(ctx).startsWith("gsk_")

    fun getSarashinaKey(ctx: Context): String =
        prefs(ctx).getString(KEY_SARASHINA, "") ?: ""

    fun setSarashinaKey(ctx: Context, key: String) {
        prefs(ctx).edit().putString(KEY_SARASHINA, key.trim()).apply()
    }

    fun hasSarashinaKey(ctx: Context): Boolean =
        getSarashinaKey(ctx).isNotBlank()

    fun getBeamKey(ctx: Context): String =
        prefs(ctx).getString(KEY_BEAM, "") ?: ""

    fun setBeamKey(ctx: Context, key: String) {
        prefs(ctx).edit().putString(KEY_BEAM, key.trim()).apply()
    }

    fun hasBeamKey(ctx: Context): Boolean = getBeamKey(ctx).isNotBlank()
}
