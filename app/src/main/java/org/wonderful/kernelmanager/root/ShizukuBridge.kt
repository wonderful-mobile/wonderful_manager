package org.wonderful.kernelmanager.root

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.wonderful.kernelmanager.BuildConfig
import rikka.shizuku.Shizuku

/**
 * Manages Shizuku binder state, permission prompts, and the bound [ShizukuShellService].
 * All Shizuku API calls are guarded so devices without Shizuku never throw.
 */
object ShizukuBridge {
    const val PERMISSION_REQUEST_CODE = 4031

    private val bindMutex = Mutex()

    @Volatile
    private var service: IShizukuShellService? = null

    @Volatile
    private var pendingBind: CompletableDeferred<IShizukuShellService?>? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShizukuShellService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = if (binder != null && binder.pingBinder()) {
                IShizukuShellService.Stub.asInterface(binder)
            } else {
                null
            }
            service = svc
            pendingBind?.complete(svc)
            pendingBind = null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            pendingBind?.complete(null)
            pendingBind = null
        }
    }

    val isBinderAlive: Boolean
        get() = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    val isPreV11: Boolean
        get() = runCatching { Shizuku.isPreV11() }.getOrDefault(true)

    val hasPermission: Boolean
        get() = runCatching {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    val needsPermission: Boolean
        get() = isBinderAlive && !isPreV11 && !hasPermission

    val shizukuUid: Int
        get() = runCatching {
            if (Shizuku.pingBinder()) Shizuku.getUid() else -1
        }.getOrDefault(-1)

    fun requestPermission() {
        runCatching {
            if (Shizuku.pingBinder() && !Shizuku.isPreV11() && !hasPermission) {
                Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
            }
        }
    }

    suspend fun ensureBound(timeoutMs: Long = 2500L): IShizukuShellService? {
        if (!hasPermission) {
            service = null
            return null
        }
        service?.takeIf { runCatching { it.asBinder().pingBinder() }.getOrDefault(false) }?.let {
            return it
        }
        return bindMutex.withLock {
            service?.takeIf { runCatching { it.asBinder().pingBinder() }.getOrDefault(false) }?.let {
                return@withLock it
            }
            val deferred = CompletableDeferred<IShizukuShellService?>()
            pendingBind = deferred
            val started = runCatching {
                Shizuku.bindUserService(userServiceArgs, connection)
                true
            }.getOrDefault(false)
            if (!started) {
                pendingBind = null
                return@withLock null
            }
            withTimeoutOrNull(timeoutMs) { deferred.await() } ?: run {
                pendingBind = null
                service?.takeIf { runCatching { it.asBinder().pingBinder() }.getOrDefault(false) }
            }
        }
    }

    suspend fun exec(command: String): ShellResult {
        val svc = ensureBound() ?: return ShellResult(-1, "")
        return try {
            val raw = svc.exec(command) ?: return ShellResult(-1, "")
            val nl = raw.indexOf('\n')
            if (nl < 0) {
                ShellResult(raw.trim().toIntOrNull() ?: -1, "")
            } else {
                val code = raw.substring(0, nl).trim().toIntOrNull() ?: -1
                ShellResult(code, raw.substring(nl + 1))
            }
        } catch (_: Throwable) {
            service = null
            ShellResult(-1, "")
        }
    }

    fun unbind() {
        runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
        service = null
        pendingBind?.complete(null)
        pendingBind = null
    }
}
