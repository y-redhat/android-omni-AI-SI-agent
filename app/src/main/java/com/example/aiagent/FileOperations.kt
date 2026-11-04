package com.example.aiagent

import android.content.Context
import android.os.Environment
import com.example.aiagent.linealpha.persistence.PathPolicy
import java.io.File

object FileOperations {

    fun changeExtension(ctx: Context, path: String, newExt: String): File? {
        val src = PathPolicy.sanitize(ctx, path) ?: return null
        if (!src.exists()) return null
        val newName = src.nameWithoutExtension + "." + newExt.trimStart('.')
        val dst = File(src.parentFile, newName)
        return if (src.renameTo(dst)) dst else null
    }

    fun rename(ctx: Context, path: String, newName: String): File? {
        val src = PathPolicy.sanitize(ctx, path) ?: return null
        if (!src.exists()) return null
        if (newName.contains('/') || newName.contains("..")) return null
        val dst = File(src.parentFile, newName)
        return if (src.renameTo(dst)) dst else null
    }

    fun copy(ctx: Context, srcPath: String, dstPath: String): Boolean = try {
        val src = PathPolicy.sanitize(ctx, srcPath) ?: return false
        val dst = PathPolicy.sanitize(ctx, dstPath) ?: return false
        src.copyTo(dst, overwrite = true); true
    } catch (e: Exception) { AppLogger.log("コピー失敗: ${e.message}"); false }

    fun move(ctx: Context, srcPath: String, dstPath: String): Boolean = try {
        val src = PathPolicy.sanitize(ctx, srcPath) ?: return false
        val dst = PathPolicy.sanitize(ctx, dstPath) ?: return false
        if (src.renameTo(dst)) true
        else { src.copyTo(dst, overwrite = true); src.delete() }
    } catch (e: Exception) { false }

    fun delete(ctx: Context, path: String): Boolean =
        PathPolicy.sanitize(ctx, path)?.let { runCatching { it.deleteRecursively() }.getOrDefault(false) } ?: false

    fun createTextFile(ctx: Context, path: String, content: String = ""): File? = try {
        val f = PathPolicy.sanitize(ctx, path) ?: return null
        f.parentFile?.mkdirs()
        f.writeText(content)
        f
    } catch (e: Exception) { null }

    fun listFiles(ctx: Context, dir: String): List<String> =
        try { PathPolicy.sanitize(ctx, dir)?.listFiles()?.map { it.name } ?: emptyList() }
        catch (e: Exception) { emptyList() }

    fun resolvePublicPath(subDir: String = ""): File {
        val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return if (subDir.isBlank()) base else File(base, subDir)
    }
}
