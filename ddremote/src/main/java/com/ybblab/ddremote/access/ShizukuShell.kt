// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.access

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import rikka.shizuku.Shizuku
import moe.shizuku.server.IShizukuService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * What Shizuku offers this app: whether it is installed and running, runs as the shell or root, and
 * has let this app use it.
 */
data class ShizukuState(
    val installed: Boolean = false,
    val running: Boolean = false,
    val supportedVersion: Boolean = true,
    /** Shizuku started over ADB runs as the shell; started with root it runs as root. Either will do. */
    val usableIdentity: Boolean = false,
    /** Started with root: the engine still runs as the shell, and it survives a reboot only if Shizuku does. */
    val root: Boolean = false,
    val authorized: Boolean = false,
    /** The user chose "deny and don't ask again"; only Shizuku's own app can undo it. */
    val permissionBlocked: Boolean = false
) {
    val ready: Boolean get() = running && supportedVersion && usableIdentity && authorized
    val canRequestPermission: Boolean get() = running && supportedVersion && usableIdentity && !authorized && !permissionBlocked
}

class ShizukuShell(private val context: Context) {
    private val launcher = java.io.File(context.applicationInfo.nativeLibraryDir, "libremote_shell.so")
    private val _state = MutableStateFlow(ShizukuState())
    val state: StateFlow<ShizukuState> = _state.asStateFlow()
    private val bindLock = Any()
    private val generation = AtomicLong()
    @Volatile private var service: IShizukuShellService? = null
    @Volatile private var connection: ServiceConnection? = null
    private val serviceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context, ShizukuShellService::class.java))
            .tag("remote-shell").processNameSuffix("shizuku_shell")
            // A new APK gets a new helper process, never the old one's.
            .version(context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.hashCode())
            .daemon(false)
    }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky { refresh() }
            Shizuku.addBinderDeadListener {
                generation.incrementAndGet()
                service = null
                connection = null
                refresh()
            }
        }
    }

    fun refresh(): ShizukuState {
        val installed = runCatching { context.packageManager.getPackageInfo(PACKAGE_NAME, 0) }.isSuccess
        val next = runCatching {
            if (!Shizuku.pingBinder()) ShizukuState(installed = installed)
            else {
                val supported = !Shizuku.isPreV11() && Shizuku.getVersion() >= MIN_VERSION
                val uid = Shizuku.getUid()
                ShizukuState(installed = installed, running = true, supportedVersion = supported,
                    usableIdentity = uid == SHELL_UID || uid == ROOT_UID, root = uid == ROOT_UID,
                    authorized = supported && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED,
                    permissionBlocked = supported && Shizuku.shouldShowRequestPermissionRationale())
            }
        }.getOrElse { ShizukuState(installed = installed) }
        _state.value = next
        return next
    }

    /** Shizuku's own dialog asking the user to let this app use it; only on an explicit action. */
    suspend fun requestAuthorization(): Boolean {
        val current = refresh()
        if (current.ready) return true
        if (!current.canRequestPermission) return false
        return suspendCancellableCoroutine { continuation ->
            lateinit var listener: Shizuku.OnRequestPermissionResultListener
            listener = Shizuku.OnRequestPermissionResultListener { code, result ->
                if (code == REQUEST_CODE) {
                    Shizuku.removeRequestPermissionResultListener(listener)
                    refresh()
                    if (continuation.isActive) continuation.resume(result == PackageManager.PERMISSION_GRANTED)
                }
            }
            Shizuku.addRequestPermissionResultListener(listener)
            continuation.invokeOnCancellation { Shizuku.removeRequestPermissionResultListener(listener) }
            try { Shizuku.requestPermission(REQUEST_CODE) } catch (_: Exception) {
                Shizuku.removeRequestPermissionResultListener(listener)
                if (continuation.isActive) continuation.resume(false)
            }
        }
    }

    /**
     * Runs [command] as the shell through Shizuku; output, or a line starting "[SHIZUKU_" when it could
     * not. Shizuku running as root first switches to the shell, as the Root way does.
     */
    @Synchronized
    fun shell(command: String, timeoutMs: Long): String {
        val state = refresh()
        if (!state.ready) return "[SHIZUKU_UNAVAILABLE]"
        val asShell = if (state.root) "exec ${quote(launcher.absolutePath)} ${quote(command)}" else command
        return execute(asShell, timeoutMs)
    }

    /** Run directly with Shizuku's own identity (root if Shizuku was started as root). */
    fun shellRoot(command: String, timeoutMs: Long): String {
        val state = refresh()
        if (!state.ready) return "[SHIZUKU_UNAVAILABLE]"
        if (!state.root) return "[SHIZUKU_NOT_ROOT]"
        return execute(command, timeoutMs)
    }

    private fun executeViaBinderProcess(command: String, timeoutMs: Long): String? {
        if (!Shizuku.pingBinder()) return null
        val binder = Shizuku.getBinder() ?: return null
        val service = IShizukuService.Stub.asInterface(binder)
        val remote = service.newProcess(arrayOf("sh", "-c", command), null, null)
        val out = StringBuilder()
        val err = StringBuilder()
        val t1 = Thread {
            runCatching {
                ParcelFileDescriptor.AutoCloseInputStream(remote.inputStream).use {
                    out.append(String(it.readBytes(), Charsets.UTF_8))
                }
            }
        }.apply { isDaemon = true }
        val t2 = Thread {
            runCatching {
                ParcelFileDescriptor.AutoCloseInputStream(remote.errorStream).use {
                    err.append(String(it.readBytes(), Charsets.UTF_8))
                }
            }
        }.apply { isDaemon = true }
        t1.start()
        t2.start()
        val finished = try {
            remote.waitForTimeout(timeoutMs.coerceIn(100L, 120_000L), null)
        } catch (_: Throwable) {
            runCatching { remote.waitFor() }
            true
        }
        if (!finished) {
            runCatching { remote.destroy() }
            return "[SHIZUKU_TIMEOUT]"
        }
        val exit = runCatching { remote.exitValue() }.getOrDefault(0)
        t1.join(1_500L)
        t2.join(1_500L)
        val text = (out.toString() + err.toString()).trimEnd()
        if (exit != 0) {
            val first = text.lineSequence().firstOrNull().orEmpty().take(200)
            return "[SHIZUKU_EXIT] code=$exit $first".trimEnd()
        }
        return text
    }

    private fun execute(command: String, timeoutMs: Long): String {
        // 直接调用 Shizuku 服务端的 newProcess：无需 Shizuku 用户服务进程，避免 Vivo 上绑定/所有者校验问题。
        try {
            executeViaBinderProcess(command, timeoutMs)?.let { return it }
        } catch (error: Exception) {
            return "[SHIZUKU_ERROR] ${error.javaClass.simpleName}"
        }
        return try {
            val remote = bind() ?: return "[SHIZUKU_SERVICE_UNAVAILABLE]"
            val result = remote.execute(command, timeoutMs)
            if (!remote.asBinder().isBinderAlive) release()
            result
        } catch (error: Exception) {
            release()
            if (error is InterruptedException) Thread.currentThread().interrupt()
            "[SHIZUKU_ERROR] ${error.javaClass.simpleName}"
        }
    }

    private fun bind(): IShizukuShellService? = synchronized(bindLock) {
        service?.takeIf { it.asBinder().isBinderAlive }?.let { return@synchronized it }
        val attempt = generation.incrementAndGet()
        val latch = CountDownLatch(1)
        val callback = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (generation.get() == attempt && binder != null) service = IShizukuShellService.Stub.asInterface(binder)
                latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                if (generation.get() == attempt) service = null
                latch.countDown()
            }
        }
        connection = callback
        // CME fix (2230): the library's ShizukuServiceConnection iterates its listeners map on the
        // main thread without locking — bind/unbind from coroutine threads races that iteration
        // (ConcurrentModificationException). All library-level bind/unbind calls go through the
        // main thread to serialize with it. On the main thread itself we run inline: posting here
        // would deadlock the latch.await below behind the queued bind.
        val doBind = Runnable { runCatching { Shizuku.bindUserService(serviceArgs, callback) } }
        if (Looper.myLooper() == Looper.getMainLooper()) doBind.run()
        else Handler(Looper.getMainLooper()).post(doBind)
        if (!latch.await(BIND_TIMEOUT_S, TimeUnit.SECONDS)) { release(); return@synchronized null }
        val bound = service
        val owned = bound != null && runCatching {
            bound.setOwner(context.packageName)
            bound.asBinder().isBinderAlive
        }.getOrDefault(false)
        val usable = if (owned) {
            runCatching { bound!!.uid }.getOrNull()?.let { it == SHELL_UID || it == ROOT_UID } ?: false
        } else false
        if (usable) bound else { release(); null }
    }

    /** Ends the helper process; the engine it started runs on by itself. */
    fun release() {
        generation.incrementAndGet()
        service = null
        val callback = connection
        connection = null
        if (callback != null) {
            // Detach the callback first, so the old process's late death cannot clear a new binding.
            val unbind = Runnable {
                runCatching { Shizuku.unbindUserService(serviceArgs, callback, false) }
                runCatching { Shizuku.unbindUserService(serviceArgs, null, true) }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) unbind.run()
            else Handler(Looper.getMainLooper()).post(unbind)
        }
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun openManager(): Boolean = runCatching {
        val intent = context.packageManager.getLaunchIntentForPackage(PACKAGE_NAME) ?: return false
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    fun openDownload(): Boolean = runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DOWNLOAD_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    companion object {
        const val PACKAGE_NAME = "moe.shizuku.privileged.api"
        const val DOWNLOAD_URL = "https://shizuku.rikka.app/download/"
        private const val SHELL_UID = 2000
        private const val ROOT_UID = 0
        private const val MIN_VERSION = 12
        private const val REQUEST_CODE = 4096
        private const val BIND_TIMEOUT_S = 20L
    }
}
