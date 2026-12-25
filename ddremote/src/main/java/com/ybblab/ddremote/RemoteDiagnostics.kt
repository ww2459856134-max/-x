package com.ybblab.ddremote

import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 远程控制诊断日志：只保存在进程内存中，不再写入 Download/DSH-Go 或应用私有目录。
 * 退出进程/清空后丢弃；旧版本留在本地的诊断 txt 会由 purgeLegacyFiles() 清掉。
 */
object RemoteDiagnostics {
    private val buffer = StringBuilder()
    private const val MAX_BYTES = 80_000

    @Synchronized
    fun clear(context: Context) {
        buffer.setLength(0)
        purgeLegacyFiles(context)
    }

    @Synchronized
    fun read(context: Context): String = buffer.toString().takeLast(60_000)

    @Synchronized
    fun append(context: Context, tag: String, text: String) {
        val entry = "\n=== ${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())} $tag ===\n$text\n"
        buffer.append(entry)
        if (buffer.length > MAX_BYTES) buffer.delete(0, buffer.length - MAX_BYTES)
    }

    /** 清理旧版本写入本地的诊断文件；当前版本不再落盘。 */
    fun purgeLegacyFiles(context: Context) {
        runCatching { File(context.filesDir, "remote_diag.txt").delete() }
        runCatching {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DSH-Go")
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith("点击助手远程诊断") && file.name.endsWith(".txt")) {
                    file.delete()
                }
            }
        }
        runCatching {
            context.contentResolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf("点击助手远程诊断%.txt", "Download/DSH-Go%"),
            )
        }
    }
}
