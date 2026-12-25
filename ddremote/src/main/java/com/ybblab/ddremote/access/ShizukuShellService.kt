// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.access

import android.os.Binder
import android.os.Process
import androidx.annotation.Keep
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Started by Shizuku in a process of its own, as the shell or, when Shizuku was started with root, as
 * root. It only runs the command that starts the engine (which then lives on by itself); this process is
 * let go right after.
 */
@Keep
class ShizukuShellService : IShizukuShellService.Stub() {
    @Volatile private var ownerUid: Int = -1

    private fun checkCaller() {
        val caller = Binder.getCallingUid()
        if (caller == Process.myUid()) return
        if (ownerUid < 10_000 || caller != ownerUid) {
            throw SecurityException("caller is not the owning app")
        }
    }

    override fun setOwner(packageName: String) {
        // 直接记录绑定方的 UID：用户服务运行在 shell 进程里，调用 PackageManager 会触发 Vivo 主题资源
        // 初始化（/data/bbkcore/theme/vivo 无权限）而失败，导致每次绑定都被误判为不可用。
        val caller = Binder.getCallingUid()
        if (caller < 10_000) throw SecurityException("caller is not an application")
        ownerUid = caller
    }

    override fun getUid(): Int {
        checkCaller()
        return Process.myUid()
    }

    override fun execute(command: String, timeoutMs: Long): String {
        checkCaller()
        if (Process.myUid() != SHELL_UID && Process.myUid() != ROOT_UID) return "[SHIZUKU_IDENTITY] uid=${Process.myUid()}"
        return try {
            val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
            runCatching { process.outputStream.close() }
            val reader = process.inputStream.bufferedReader()
            val text = StringBuilder()
            val pump = Thread {
                runCatching { reader.use { r -> r.forEachLine { if (text.length < MAX_OUTPUT_CHARS) text.appendLine(it) } } }
            }.apply { isDaemon = true }
            pump.start()
            if (!process.waitFor(timeoutMs.coerceIn(1, MAX_TIMEOUT_MS), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                runCatching { reader.close() }
                pump.join(500)
                "[SHIZUKU_TIMEOUT]"
            } else {
                pump.join(2_000)
                val out = text.toString().trimEnd()
                val exit = process.exitValue()
                if (exit != 0) "[SHIZUKU_EXIT] code=$exit ${out.lineSequence().firstOrNull().orEmpty().take(200)}".trimEnd()
                else out
            }
        } catch (error: Exception) {
            "[SHIZUKU_ERROR] ${error.javaClass.simpleName}"
        }
    }

    override fun destroy() {
        checkCaller()
        exitProcess(0)
    }

    private companion object {
        const val SHELL_UID = 2000
        const val ROOT_UID = 0
        const val MAX_OUTPUT_CHARS = 128_000
        const val MAX_TIMEOUT_MS = 120_000L
    }
}
