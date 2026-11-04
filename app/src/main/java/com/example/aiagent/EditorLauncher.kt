package com.example.aiagent

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

object EditorLauncher {
    fun openInEditor(ctx: Context, file: File): Boolean = try {
        val uri = FileProvider.getUriForFile(
            ctx, "${ctx.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "text/plain")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
        true
    } catch (e: Exception) {
        AppLogger.log("エディタ起動失敗: ${e.message}")
        false
    }
}
