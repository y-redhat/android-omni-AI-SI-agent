package com.example.aiagent.linealpha.persistence

import android.content.Context
import android.os.Environment
import java.io.File

object PathPolicy {
    fun sanitize(ctx: Context, rawPath: String): File? {
        if (rawPath.isBlank()) return null
        val normalized = rawPath.replace("\\", "/").replace(Regex("/+"), "/").trim()
        if (normalized.contains("..")) return null
        val file = File(normalized)
        val canonical: File = try { file.canonicalFile } catch (_: Throwable) { return null }

        val codingRoot = File(ctx.filesDir, "coding_workspace").canonicalFile
        val downloadRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).canonicalFile

        val base = when {
            canonical.startsWith(codingRoot) -> codingRoot
            canonical.startsWith(downloadRoot) -> downloadRoot
            else -> return null
        }

        val rel = canonical.relativeTo(base).path
        if (rel.startsWith("..")) return null
        return canonical
    }
}
