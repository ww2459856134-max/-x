// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * OpenHole (openhole.dev) public tunnel: no account, no token, no same-Wi-Fi requirement.
 * It forwards HTTP/WebSockets to a loopback proxy which TLS-connects to the phone's public listener.
 * The proxy keeps the phone's own TLS certificate / pairing pin intact while OpenHole terminates public TLS.
 */
object QuickTunnel {
    data class State(
        val starting: Boolean = false,
        val running: Boolean = false,
        val url: String? = null,
        val host: String? = null,
        val error: String? = null,
    )

    private const val PROXY_PORT = 47823
    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()
    private val urlPattern = Pattern.compile("https://([a-zA-Z0-9-]+)\\.ophl\\.link", Pattern.CASE_INSENSITIVE)
    @Volatile internal var server: RemoteHttpServer? = null
    private var process: Process? = null
    private var proxy: TlsProxy? = null
    private var targetUrl: String? = null

    @Synchronized
    fun start(context: Context, target: String) {
        if (process?.isAlive == true && targetUrl == target) return
        stopLocked(clearState = false)
        targetUrl = target
        _state.value = State(starting = true)
        val appContext = context.applicationContext
        Thread({
            var localProxy: TlsProxy? = null
            try {
                val binary = File(appContext.applicationInfo.nativeLibraryDir, "libopenhole.so")
                if (!binary.isFile) throw IllegalStateException("OpenHole binary is missing")
                val uri = URI(target)
                if (target.startsWith("https://127.0.0.1:${RemoteHttpServer.PUBLIC_PORT}")) {
                    val currentServer = server ?: throw IllegalStateException("remote control is not running")
                    if (!currentServer.openPublicLoopback()) throw IllegalStateException("loopback tunnel listener is unavailable")
                }
                localProxy = TlsProxy(uri.host, if (uri.port > 0) uri.port else 443, PROXY_PORT)
                localProxy.start()
                localProxy.selfTest()
                proxy = localProxy
                val resolvDir = File("/data/data/${appContext.packageName}/f").also { it.mkdirs() }
                val resolv = File(resolvDir, "resolv.conf")
                resolv.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
                val builder = ProcessBuilder(binary.absolutePath, PROXY_PORT.toString(), "--host", "127.0.0.1")
                builder.environment()["GODEBUG"] = "netdns=go"
                builder.environment()["SSL_CERT_DIR"] =
                    "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts"
                val configHome = File(appContext.filesDir, ".config").also { it.mkdirs() }
                builder.environment()["HOME"] = appContext.filesDir.absolutePath
                builder.environment()["XDG_CONFIG_HOME"] = configHome.absolutePath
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
                var sawUrl = false
                child.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        Log.i("DDRemoteTunnel", line)
                        if (!sawUrl) {
                            recent.addLast(line)
                            while (recent.size > 8) recent.removeFirst()
                            val match = urlPattern.matcher(line)
                            if (match.find()) {
                                val host = match.group(1)
                                if (!host.equals("www", ignoreCase = true)) {
                                    val fullHost = "$host.ophl.link"
                                    sawUrl = true
                                    RemoteHttpServer.publicHost = fullHost
                                    _state.value = State(running = true, url = "https://$fullHost", host = fullHost)
                                }
                            }
                        }
                    }
                }
                if (!sawUrl) {
                    throw IllegalStateException("OpenHole did not publish an ophl.link URL: " +
                        recent.takeLast(2).joinToString(" | "))
                }
            } catch (error: Throwable) {
                Log.w("DDRemoteTunnel", "Public tunnel failed", error)
                localProxy?.stop()
                synchronized(this@QuickTunnel) {
                    if (targetUrl == target) {
                        process = null
                        RemoteHttpServer.publicHost = null
                        _state.value = State(error = error.message ?: error.javaClass.simpleName)
                    }
                }
            }
        }, "open-hole-tunnel").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun stop() {
        stopLocked(clearState = true)
    }

    private fun stopLocked(clearState: Boolean) {
        targetUrl = null
        process?.let { runCatching { it.destroy() } }
        process = null
        proxy?.stop()
        proxy = null
        RemoteHttpServer.publicHost = null
        server?.closePublicLoopback()
        if (clearState) _state.value = State()
    }

    /** Plain HTTP from OpenHole -> TLS to the phone's public listener; leaves the Host header intact. */
    private class TlsProxy(
        private val targetHost: String,
        private val targetPort: Int,
        private val listenPort: Int,
    ) {
        private val clients = ConcurrentHashMap.newKeySet<Socket>()
        private var serverSocket: ServerSocket? = null
        private val ssl: SSLContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }), SecureRandom())
        }

        fun start() {
            val socket = ServerSocket(listenPort, 16, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            Thread({
                while (!socket.isClosed) {
                    val client = try { socket.accept() } catch (_: Throwable) { break }
                    clients.add(client)
                    Thread({ bridge(client) }, "open-hole-proxy").apply { isDaemon = true }.start()
                }
            }, "open-hole-proxy-accept").apply { isDaemon = true }.start()
        }

        private fun bridge(client: Socket) {
            var upstream: SSLSocket? = null
            try {
                upstream = ssl.socketFactory.createSocket() as SSLSocket
                upstream.useClientMode = true
                upstream.sslParameters = upstream.sslParameters.also { it.endpointIdentificationAlgorithm = null }
                upstream.connect(InetSocketAddress(targetHost, targetPort), 10_000)
                upstream.soTimeout = 30_000
                upstream.startHandshake()
                clients.add(upstream)
                val fromClient = Thread {
                    runCatching { client.getInputStream().copyTo(upstream.outputStream) }
                    runCatching { upstream.shutdownOutput() }
                }.apply { isDaemon = true }
                val fromServer = Thread {
                    runCatching { upstream.inputStream.copyTo(client.outputStream) }
                    runCatching { client.shutdownOutput() }
                }.apply { isDaemon = true }
                fromClient.start(); fromServer.start()
                fromClient.join()
                fromServer.join(2_000)
            } catch (error: Throwable) {
                Log.d("DDRemoteTunnel", "proxy connection failed: ${error.javaClass.simpleName}")
            } finally {
                runCatching { upstream?.close() }
                runCatching { client.close() }
                clients.remove(client)
                upstream?.let { clients.remove(it) }
            }
        }

        fun selfTest() {
            val probe = Socket("127.0.0.1", listenPort)
            try {
                probe.soTimeout = 10_000
                probe.getOutputStream().write(
                    "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)
                )
                probe.getOutputStream().flush()
                val reader = probe.getInputStream().bufferedReader(Charsets.UTF_8)
                val line = reader.readLine()
                if (line == null || !line.startsWith("HTTP/1.1 200")) {
                    throw IllegalStateException("TLS proxy self-test failed: ${line ?: "no response"}")
                }
            } finally {
                runCatching { probe.close() }
            }
        }

        fun stop() {
            runCatching { serverSocket?.close() }
            clients.forEach { runCatching { it.close() } }
            clients.clear()
        }
    }
}
