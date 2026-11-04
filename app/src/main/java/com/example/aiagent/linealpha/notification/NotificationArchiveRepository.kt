package com.example.aiagent.linealpha.notification

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.aiagent.AppLogger
import com.example.aiagent.linealpha.model.IncomingNotification
import com.example.aiagent.linealpha.draft.DraftCrypto

class NotificationArchiveRepository(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE notif_archive (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                conversation TEXT NOT NULL,
                sender TEXT,
                text TEXT NOT NULL,
                posted_at INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX idx_conv_time ON notif_archive(conversation, posted_at DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS notif_archive")
        onCreate(db)
    }

    fun insert(notification: IncomingNotification) {
        try {
            val conv = notification.conversationTitle ?: notification.sender ?: "unknown"
            writableDatabase.insert("notif_archive", null, ContentValues().apply {
                put("conversation", conv)
                put("sender", notification.sender)
                put("text", DraftCrypto.encrypt(notification.text ?: ""))
                put("posted_at", notification.postedAt)
            })
            writableDatabase.execSQL(
                """
                DELETE FROM notif_archive WHERE id NOT IN (
                    SELECT id FROM notif_archive
                    WHERE conversation = ?
                    ORDER BY posted_at DESC LIMIT 50
                ) AND conversation = ?
                """.trimIndent(),
                arrayOf(conv, conv)
            )
        } catch (e: Throwable) {
            AppLogger.log("NotifArchive: insert失敗 ${e.message}")
        }
    }

    fun getRecent(conversation: String, limit: Int = 10): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        try {
            readableDatabase.query(
                "notif_archive",
                arrayOf("sender", "text"),
                "conversation = ?",
                arrayOf(conversation),
                null, null,
                "posted_at DESC",
                limit.toString()
            ).use { c ->
                while (c.moveToNext()) {
                    val sender = c.getString(0) ?: "相手"
                    val text = DraftCrypto.decrypt(c.getString(1) ?: "")
                    if (text.isNotBlank()) out += sender to text
                }
            }
        } catch (e: Throwable) {
            AppLogger.log("NotifArchive: query失敗 ${e.message}")
        }
        return out.reversed()
    }

    fun countRecent(conversation: String): Int {
        return try {
            readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM notif_archive WHERE conversation = ?",
                arrayOf(conversation)
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (_: Throwable) { 0 }
    }

    companion object {
        private const val DB_NAME = "line_notif_archive.db"
        private const val DB_VERSION = 2
    }
}
