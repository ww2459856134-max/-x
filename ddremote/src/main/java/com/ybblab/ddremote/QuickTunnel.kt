// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.URI

/**
 * hostc.app public tunnel client. hostc is account-free, supports WebSockets and gives a random
 * HTTPS URL. Our small Go client terminates the multiplexed tunnel and forwards both HTTP and
 * WebSocket streams to the phone's own HTTPS listener, preserving its certificate pin.
 */
object QuickTunnel {
    data class State(
        val starting: Boolean = false,
        val running: Boolean = false,
        val url: String? = null,
        val host: String? = null,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    /** 诊断日志：hostc 进程的输出行与 App 侧生命周期事件，带时间戳，跨重连累积。 */
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs = _logs.asStateFlow()

    private fun log(line: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())
        val stamped = "$ts  $line"
        synchronized(_logs) {
            _logs.value = (_logs.value + stamped).takeLast(40)
        }
        Log.i("DDRemoteTunnel", line)
    }
    @Volatile internal var server: RemoteHttpServer? = null
    private var process: Process? = null
    private var targetUrl: String? = null

    /** 重连代数：start/stop 各推进一代，旧守护线程发现自己过代就退出。 */
    @Volatile private var generation = 0

    @Synchronized
    fun start(context: Context, target: String) {
        if (process?.isAlive == true && targetUrl == target) return
        stopLocked(clearState = false)
        targetUrl = target
        generation += 1
        val myGen = generation
        _logs.value = emptyList()
        log("启动公网隧道 → $target")
        _state.value = State(starting = true)
        val appContext = context.applicationContext
        Thread({
            var backoff = 5_000L
            while (generation == myGen) {
                var published = false
                try {
                    published = runAttempt(appContext, target, myGen)
                    if (generation != myGen) return@Thread
                    // 进程退出＝隧道掉线：清掉发布状态后走下面的退避重连
                    synchronized(this@QuickTunnel) {
                        process = null
                        RemoteHttpServer.publicHost = null
                    }
                } catch (error: Throwable) {
                    Log.w("DDRemoteTunnel", "Public tunnel failed", error)
                    if (generation != myGen) return@Thread
                    log("隧道启动异常: ${error.message ?: error.javaClass.simpleName}")
                    _state.value = State(error = error.message ?: error.javaClass.simpleName)
                }
                try {
                    Thread.sleep(backoff)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (generation != myGen) return@Thread
                backoff = (backoff * 2).coerceAtMost(30_000L)
                if (published) log("隧道进程退出，${backoff / 1000}s 后自动重连")
                // 发布过地址的属于掉线重连（显示“启动中”）；从未成功的保留 error 文案供诊断
                _state.value = if (published) State(starting = true) else _state.value.copy(starting = true)
            }
        }, "hostc-tunnel").apply { isDaemon = true }.start()
    }

    /** 起一次 hostc 进程并阻塞到它退出；返回是否成功发布过公网地址。 */
    private fun runAttempt(appContext: Context, target: String, myGen: Int): Boolean {
        val binary = File(appContext.applicationInfo.nativeLibraryDir, "libhostc.so")
        if (!binary.isFile) throw IllegalStateException("hostc binary is missing")
        if (target.startsWith("https://127.0.0.1:${RemoteHttpServer.PUBLIC_PORT}")) {
            val currentServer = server ?: throw IllegalStateException("remote control is not running")
            if (!currentServer.openPublicLoopback()) throw IllegalStateException("loopback tunnel listener is unavailable")
        }
        val resolvDir = File("/data/data/${appContext.packageName}/f").also { it.mkdirs() }
        val resolv = File(resolvDir, "resolv.conf")
        resolv.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        val builder = ProcessBuilder(binary.absolutePath, target)
        builder.environment()["GODEBUG"] = "netdns=go"
        builder.environment()["HOME"] = appContext.filesDir.absolutePath
        builder.redirectInput(resolv)
        builder.redirectErrorStream(true)
        val child = builder.start()
        synchronized(this@QuickTunnel) {
            if (generation != myGen) {
                child.destroy()
                throw InterruptedException("superseded")
            }
            process = child
        }
        var sawUrl = false
        var lastError: String? = null
        val recent = ArrayDeque<String>()
        log("hostc 进程已启动")
        child.inputStream.bufferedReader().useLines { lines ->
            for (line in lines) {
                if (!line.startsWith("TOUCHTOOL_TUNNEL_URL=")) log(line)
                if (line.startsWith("TOUCHTOOL_TUNNEL_ERROR=")) {
                    lastError = line.substringAfter("=").trim()
                    recent.addLast(lastError ?: "")
                    while (recent.size > 8) recent.removeFirst()
                    // 已发布地址后仍持续报错（如云端长连接失败）也要透到界面
                    if (sawUrl) {
                        _state.value = _state.value.copy(error = lastError)
                    }
                } else if (line.startsWith("TOUCHTOOL_TUNNEL_URL=")) {
                    val url = line.substringAfter("=").trim()
                    val uri = runCatching { URI(url) }.getOrNull()
                    val host = uri?.host
                    if (host != null && host.endsWith(".hostc.app")) {
                        sawUrl = true
                        RemoteHttpServer.publicHost = host
                        _state.value = State(running = true, url = url, host = host)
                    } else {
                        log("忽略异常地址: $url")
                    }
                } else {
                    recent.addLast(line)
                    while (recent.size > 8) recent.removeFirst()
                }
            }
        }
        child.waitFor()
        log("hostc 进程退出，exit=${runCatching { child.exitValue() }.getOrNull() ?: "?"}")
        if (!sawUrl) {
            val detail = lastError ?: recent.takeLast(2).joinToString(" | ").ifBlank { "exit" }
            throw IllegalStateException("hostc tunnel did not publish an address: $detail")
        }
        return true
    }

    @Synchronized
    fun stop() {
        if (_state.value.running || _state.value.starting) log("用户停止公网隧道")
        stopLocked(clearState = true)
    }

    private fun stopLocked(clearState: Boolean) {
        generation += 1
        targetUrl = null
        process?.let { runCatching { it.destroy() } }
        process = null
        RemoteHttpServer.publicHost = null
        server?.closePublicLoopback()
        if (clearState) _state.value = State()
    }
}
