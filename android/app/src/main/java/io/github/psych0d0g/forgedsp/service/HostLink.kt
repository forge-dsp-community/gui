package io.github.psych0d0g.forgedsp.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.avin.avant4.car.forgehost.IForgeHost
import com.avin.avant4.car.forgehost.IForgeHostCallback

/**
 * The Forge host service of the head unit ROM (gui#64): a system service there holds the Forge's port for
 * good; the app sends its lines through it instead of opening the CP2102 itself. Bound for the life of
 * [ForgeService]; Android binds again by itself when the host's process restarts.
 */
class HostLink(
    private val ctx: Context,
    private val onState: (Int) -> Unit,
    private val onEvent: (String) -> Unit,
) {
    sealed class Result {
        data class Lines(val lines: List<String>) : Result()
        /** the host has no Forge (exception 1, or the binder is gone) */
        object NotConnected : Result()
        /** the host refuses the line (exception 2) */
        data class Refused(val why: String) : Result()
    }

    @Volatile private var host: IForgeHost? = null
    @Volatile var bound = false
        private set

    private val callback = object : IForgeHostCallback.Stub() {
        override fun onState(state: Int) = this@HostLink.onState(state)
        override fun onEvent(line: String?) { if (line != null) this@HostLink.onEvent(line) }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, b: IBinder?) {
            val h = IForgeHost.Stub.asInterface(b) ?: return
            host = h
            android.util.Log.i(TAG, "host service connected")
            // the host reports its state at once on registering
            runCatching { h.registerCallback(callback) }.onFailure { android.util.Log.w(TAG, "registerCallback", it) }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            android.util.Log.w(TAG, "host service gone")
            host = null
            onState(0)
        }
        override fun onBindingDied(name: ComponentName?) {
            // only a new bind brings it back
            host = null
            runCatching { ctx.unbindService(this) }
            bound = false
            onState(0)
            bind()
        }
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var closed = false
    private var attempt = 0
    private val retry = Runnable { if (!closed && !bound) bind() }

    /** binds the host service; a failed bind (the host's process restarting) is tried again with backoff,
     *  never given up for USB while the host service exists (review H4) */
    fun bind(): Boolean {
        if (closed) return false
        main.removeCallbacks(retry)
        bound = runCatching { ctx.bindService(intent(), conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        android.util.Log.i(TAG, "bind host service: $bound")
        if (bound) attempt = 0 else {
            runCatching { ctx.unbindService(conn) }   // Android wants it even after a failed bind
            val d = HostLines.rebindDelayMs(attempt++)
            android.util.Log.w(TAG, "bind failed, again in $d ms")
            main.postDelayed(retry, d)
        }
        return bound
    }

    fun unbind() {
        closed = true
        main.removeCallbacks(retry)
        host?.let { h -> runCatching { h.unregisterCallback(callback) } }
        host = null
        if (bound) runCatching { ctx.unbindService(conn) }
        bound = false
    }

    val connected get() = host != null

    fun state(): Int = host?.let { h -> runCatching { h.state }.getOrNull() } ?: 0

    /** one line; blocking (binder), not on the main thread */
    fun command(line: String, timeoutMs: Int): Result {
        val h = host ?: return Result.NotConnected
        return try {
            Result.Lines(h.command(line, timeoutMs)?.filterNotNull() ?: emptyList())
        } catch (e: Exception) {
            // android.os.ServiceSpecificException (not in the SDK stubs here): its public field errorCode
            val code = runCatching { e.javaClass.getField("errorCode").getInt(e) }.getOrNull()
            if (code == 2) return Result.Refused(e.message ?: "not allowed")
            android.util.Log.w(TAG, "command $line", e)
            Result.NotConnected
        }
    }

    /** the port free for a firmware update for `seconds` (1..600; a new call sets the time again); true = free */
    fun releasePort(seconds: Int): Boolean {
        val h = host ?: return false
        return runCatching { h.releasePort(seconds.coerceIn(1, 600)) }
            .onFailure { android.util.Log.w(TAG, "releasePort $seconds", it) }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "ForgeHost"
        const val ACTION = "com.avin.avant4.car.action.FORGE_HOST"
        const val PACKAGE = "com.avin.avant4.car"
        const val PERMISSION = "com.avin.avant4.car.permission.FORGE_HOST"

        private fun intent() = Intent(ACTION).setPackage(PACKAGE)

        /** the ROM has the host service and granted the app its permission */
        fun available(ctx: Context): Boolean = choose(ctx) == TransportKind.HOST

        fun choose(ctx: Context): TransportKind {
            val resolvable = runCatching { ctx.packageManager.queryIntentServices(intent(), 0).isNotEmpty() }.getOrDefault(false)
            val granted = ctx.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
            return TransportChoice.choose(resolvable, granted)
        }
    }
}
