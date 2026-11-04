package com.example.aiagent.linealpha.persistence

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.aiagent.linealpha.model.SendRecord
import com.example.aiagent.linealpha.model.SendState
import java.security.MessageDigest

class AlphaDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE send_records (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                conversation TEXT NOT NULL,
                reply_hash TEXT NOT NULL,
                state TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                UNIQUE(conversation, reply_hash)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS send_records")
        onCreate(db)
    }

    fun findSendRecord(conversation: String, replyHash: String): SendRecord? {
        val db = readableDatabase
        val cursor = db.query(
            "send_records",
            arrayOf("id", "conversation", "reply_hash", "state", "updated_at"),
            "conversation = ? AND reply_hash = ?",
            arrayOf(conversation, replyHash),
            null, null, null
        )
        return cursor.use { c ->
            if (c.moveToFirst()) {
                SendRecord(
                    id = c.getLong(0),
                    conversation = c.getString(1),
                    replyHash = c.getString(2),
                    state = try { SendState.valueOf(c.getString(3)) } catch (_: Exception) { SendState.UNKNOWN },
                    updatedAt = c.getLong(4)
                )
            } else null
        }
    }

    fun insertSendRecord(record: SendRecord): Long {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("conversation", record.conversation)
            put("reply_hash", record.replyHash)
            put("state", record.state.name)
            put("updated_at", record.updatedAt)
        }
        return db.insertWithOnConflict("send_records", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun updateSendState(id: Long, state: SendState, updatedAt: Long) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("state", state.name)
            put("updated_at", updatedAt)
        }
        db.update("send_records", values, "id = ?", arrayOf(id.toString()))
    }

    companion object {
        private const val DB_NAME = "line_alpha.db"
        private const val DB_VERSION = 1

        fun sha256(input: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}
