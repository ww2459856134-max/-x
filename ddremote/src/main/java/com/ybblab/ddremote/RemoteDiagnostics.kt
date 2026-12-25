package com.ybblab.ddremote

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 远程控制诊断日志：优先写公共 Download/DSH-Go，失败时通过 MediaStore 写入（无需存储权限）。 */
object RemoteDiagnostics {
    @Synchronized
    fun clear(context: Context) {
        runCatching { File(context.filesDir, "remote_diag.txt").writeText("") }
        runCatching {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DSH-Go")
            File(dir, "点击助手远程诊断.txt").writeText("")
        }
        runCatching {
            context.contentResolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.Downloads.DISPLAY_NAME}=?",
                arrayOf("点击助手远程诊断.txt"),
            )
        }
    }

    @Synchronized
    fun read(context: Context): String =
        runCatching { File(context.filesDir, "remote_diag.txt").readText().takeLast(60_000) }.getOrDefault("")

    @Synchronized
    fun append(context: Context, tag: String, text: String) {
        val entry = "\n=== ${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())} $tag ===\n$text\n"
        var content: String
        try {
            val f = File(context.filesDir, "remote_diag.txt")
            f.appendText(entry)
            content = f.readText().takeLast(80_000)
        } catch (_: Throwable) {
            content = entry
        }
        try {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DSH-Go")
            if (!dir.exists()) dir.mkdirs()
            File(dir, "点击助手远程诊断.txt").writeText(content)
            return
        } catch (_: Throwable) {
        }
        try {
            val resolver = context.contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            runCatching {
                resolver.delete(collection, "${MediaStore.Downloads.DISPLAY_NAME}=?", arrayOf("点击助手远程诊断.txt"))
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "点击助手远程诊断.txt")
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DSH-Go")
            }
            val uri = resolver.insert(collection, values) ?: return
            resolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
        } catch (_: Throwable) {
        }
    }
}
