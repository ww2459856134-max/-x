// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.URI
import java.util.regex.Pattern

/**
 * A Cloudflare Quick Tunnel (trycloudflare.com) that exposes the phone's LAN listener without an account.
 * The cloudflared process is a patched official Android/Termux build shipped as libcloudflared.so.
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
    private val urlPattern = Pattern.compile("https://([a-zA-Z0-9-]+)\\.trycloudflare\\.com")

    @Synchronized
    fun start(context: Context, target: String) {
        if (process?.isAlive == true && targetUrl == target) return
        stopLocked(clearState = false)
        targetUrl = target
        _state.value = State(starting = true)
        val appContext = context.applicationContext
        Thread({
            try {
                val binary = File(appContext.applicationInfo.nativeLibraryDir, "libcloudflared.so")
                if (!binary.isFile) throw IllegalStateException("cloudflared binary is missing")
                if (target.startsWith("https://127.0.0.1:${RemoteHttpServer.PUBLIC_PORT}")) {
                    val currentServer = server ?: throw IllegalStateException("remote control is not running")
                    if (!currentServer.openPublicLoopback()) throw IllegalStateException("loopback tunnel listener is unavailable")
                }
                // The Termux build reads this exact path; the APK carries a same-length patched string.
                val resolvDir = File("/data/data/${appContext.packageName}/f").also { it.mkdirs() }
                val resolv = File(resolvDir, "resolv.conf")
                resolv.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
                val builder = ProcessBuilder(
                    binary.absolutePath, "tunnel", "--no-autoupdate", "--edge-ip-version", "4",
                    "--protocol", "http2", "--url", target, "--no-tls-verify",
                )
                builder.environment()["GODEBUG"] = "netdns=go"
                builder.environment()["SSL_CERT_DIR"] =
                    "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts"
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
                val reader = child.inputStream.bufferedReader()
                var sawUrl = false
                val recent = ArrayDeque<String>()
                reader.useLines { lines ->
                    for (line in lines) {
                        Log.i("DDRemoteTunnel", line)
                        if (!sawUrl) {
                            recent.addLast(line)
                            while (recent.size > 8) recent.removeFirst()
                            val match = urlPattern.matcher(line)
                            if (match.find()) {
                                val url = match.group()
                                val host = match.group(1)
                                // cloudflared logs the provisioning API endpoint first; that is not the tunnel.
                                if (!host.equals("api", ignoreCase = true) && !host.equals("www", ignoreCase = true)) {
                                    sawUrl = true
                                    RemoteHttpServer.publicHost = host
                                    _state.value = State(running = true, url = url, host = host)
                                }
                            }
                        }
                    }
                }
                if (!sawUrl) {
                    throw IllegalStateException("cloudflared did not publish a trycloudflare.com URL: " +
                        recent.takeLast(2).joinToString(" | "))
                }
            } catch (error: Throwable) {
                Log.w("DDRemoteTunnel", "Quick tunnel failed", error)
                synchronized(this@QuickTunnel) {
                    if (targetUrl == target) {
                        process = null
                        RemoteHttpServer.publicHost = null
                        _state.value = State(error = error.message ?: error.javaClass.simpleName)
                    }
                }
            } finally {
                synchronized(this@QuickTunnel) {
                    if (process?.isAlive != true && targetUrl == target && _state.value.running) {
                        process = null
                        RemoteHttpServer.publicHost = null
                        _state.value = State(error = "Cloudflare tunnel stopped")
                    }
                }
            }
        }, "cloudflare-quick-tunnel").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun stop() {
        stopLocked(clearState = true)
    }

    private fun stopLocked(clearState: Boolean) {
        targetUrl = null
        process?.let { child ->
            runCatching { child.destroy() }
        }
        process = null
        RemoteHttpServer.publicHost = null
        server?.closePublicLoopback()
        if (clearState) _state.value = State()
    }
}
