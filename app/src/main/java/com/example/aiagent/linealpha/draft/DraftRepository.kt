package com.example.aiagent.linealpha.draft

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.aiagent.AppLogger

class DraftRepository(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE drafts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                fingerprint TEXT NOT NULL,
                content TEXT NOT NULL,
                status TEXT NOT NULL,
                reason TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS drafts")
        onCreate(db)
    }

    fun saveBlocked(fingerprint: String, reasonCode: String) {
        saveDraft(fingerprint, "[ブロック済み]", "BLOCKED", reasonCode)
        AppLogger.log("Draft: ブロック理由=$reasonCode")
    }

    fun saveForManualReview(fingerprint: String, text: String, reasonCode: String) {
        saveDraft(fingerprint, text, "MANUAL_REVIEW", reasonCode)
        AppLogger.log("Draft: 手動確認用として保存 (reason=$reasonCode)")
    }

    private fun saveDraft(fingerprint: String, text: String, status: String, reason: String) {
        try {
            val values = ContentValues().apply {
                put("fingerprint", fingerprint)
                put("content", DraftCrypto.encrypt(text))
                put("status", status)
                put("reason", reason)
                put("created_at", System.currentTimeMillis())
            }
            writableDatabase.insert("drafts", null, values)
        } catch (e: Exception) {
            AppLogger.log("Draft保存エラー: ${e.message}")
        }
    }

    fun loadAll(): List<Pair<Long, String>> {
        val out = mutableListOf<Pair<Long, String>>()
        readableDatabase.query("drafts", arrayOf("id", "content"),
            null, null, null, null, "created_at DESC").use { c ->
            while (c.moveToNext()) {
                out += c.getLong(0) to DraftCrypto.decrypt(c.getString(1) ?: "")
            }
        }
        return out
    }


    companion object {
        private const val DB_NAME = "line_alpha_drafts.db"
        private const val DB_VERSION = 1
    }
}
