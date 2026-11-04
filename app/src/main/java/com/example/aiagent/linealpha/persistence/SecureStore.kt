package com.example.aiagent.linealpha.persistence

import android.content.Context
import com.example.aiagent.SecureStore as MainSecureStore

object SecureStore {
    fun getApiKey(ctx: Context, provider: String): String =
        if (provider == "sarashina") MainSecureStore.getSarashinaKey(ctx)
        else MainSecureStore.getGroqKey(ctx)

    fun setApiKey(ctx: Context, provider: String, key: String) {
        if (provider == "sarashina") MainSecureStore.setSarashinaKey(ctx, key)
        else MainSecureStore.setGroqKey(ctx, key)
    }
}
