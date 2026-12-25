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
    @Volatile internal var server: RemoteHttpServer? = null
    private var process: Process? = null
    private var targetUrl: String? = null

    @Synchronized
    fun start(context: Context, target: String) {
        if (process?.isAlive == true && targetUrl == target) return
        stopLocked(clearState = false)
        targetUrl = target
        _state.value = State(starting = true)
        val appContext = context.applicationContext
        Thread({
            try {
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
                    process = child
                    if (targetUrl != target) {
                        child.destroy()
                        return@Thread
                    }
                }
                val recent = ArrayDeque<String>()
                var lastError: String? = null
                var sawUrl = false
                child.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        Log.i("DDRemoteTunnel", line)
                        if (line.startsWith("TOUCHTOOL_TUNNEL_ERROR=")) {
                            lastError = line.substringAfter("=").trim()
                            recent.addLast(lastError ?: "")
                            while (recent.size > 8) recent.removeFirst()
                        } else if (line.startsWith("TOUCHTOOL_TUNNEL_URL=")) {
                            val url = line.substringAfter("=").trim()
                            val uri = runCatching { URI(url) }.getOrNull()
                            val host = uri?.host
                            if (host != null && host.endsWith(".hostc.app")) {
                                sawUrl = true
                                RemoteHttpServer.publicHost = host
                                _state.value = State(running = true, url = url, host = host)
                            }
                        } else {
                            recent.addLast(line)
                            while (recent.size > 8) recent.removeFirst()
                        }
                    }
                }
                val exit = child.waitFor()
                if (!sawUrl) {
                    val detail = lastError ?: recent.takeLast(2).joinToString(" | ").ifBlank { "exit $exit" }
                    throw IllegalStateException("hostc tunnel did not publish an address: $detail")
                }
                if (!_state.value.running) {
                    throw IllegalStateException("hostc tunnel did not publish an address")
                }
                synchronized(this@QuickTunnel) {
                    if (targetUrl == target) {
                        process = null
                        RemoteHttpServer.publicHost = null
                        _state.value = State(error = "hostc tunnel closed (exit $exit): ${lastError ?: "no details"}")
                    }
                }
            } catch (error: Throwable) {
                Log.w("DDRemoteTunnel", "Public tunnel failed", error)
                synchronized(this@QuickTunnel) {
                    if (targetUrl == target) {
                        process = null
                        RemoteHttpServer.publicHost = null
                        _state.value = State(error = error.message ?: error.javaClass.simpleName)
                    }
                }
            }
        }, "hostc-tunnel").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun stop() {
        stopLocked(clearState = true)
    }

    private fun stopLocked(clearState: Boolean) {
        targetUrl = null
        process?.let { runCatching { it.destroy() } }
        process = null
        RemoteHttpServer.publicHost = null
        server?.closePublicLoopback()
        if (clearState) _state.value = State()
    }
}
