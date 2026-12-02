package io.github.psych0d0g.forgedsp.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock

/**
 * The speed from the GPS receiver for GALA (#49): LocationManager, GPS provider, one fix a second,
 * smoothed by [SpeedFilter]. Only the location permission of the app; it is asked by the activity when
 * the source is switched on (Bridge.setSettings), never before.
 */
class GpsSpeed(private val ctx: Context) {
    enum class State { OFF, NO_PERMISSION, DENIED, DISABLED, BACKGROUND, NO_FIX, FIX }

    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    val filter = SpeedFilter()
    @Volatile var state = State.OFF
        private set
    @Volatile var denied = false
    private var listening = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) { offer(l) }
        override fun onProviderEnabled(provider: String) { if (state == State.DISABLED) state = State.NO_FIX }
        override fun onProviderDisabled(provider: String) { filter.reset(); state = State.DISABLED }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    fun permitted(): Boolean = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** starts the updates (main looper); without the permission only the state; true if it listens */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (listening) return true
        if (!permitted()) { state = if (denied) State.DENIED else State.NO_PERMISSION; return false }
        if (!lm.allProviders.contains(LocationManager.GPS_PROVIDER)) { state = State.DISABLED; return false }
        return runCatching {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
            listening = true
            state = if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) State.NO_FIX else State.DISABLED
        }.onFailure { android.util.Log.w("ForgeGps", "no location updates: ${it.message}"); state = State.BACKGROUND }.isSuccess
    }

    fun stop() {
        if (listening) runCatching { lm.removeUpdates(listener) }
        listening = false
        filter.reset()
        state = State.OFF
    }

    /** the foreground service may not use the location (started in the background without the location
     *  type): updates come rarely or not at all */
    fun background() { if (listening && state != State.FIX) state = State.BACKGROUND }

    private fun offer(l: Location) {
        val now = SystemClock.elapsedRealtime()
        val age = (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000
        val acc = if (Build.VERSION.SDK_INT >= 26 && l.hasSpeedAccuracy()) l.speedAccuracyMetersPerSecond else null
        val ok = filter.offer(if (l.hasSpeed()) l.speed else null, acc, age, now)
        state = if (ok) State.FIX else State.NO_FIX
    }

    /** the smoothed speed, null without a valid fix (then also the state goes back to NO_FIX) */
    fun kmh(): Int? {
        val k = filter.kmh(SystemClock.elapsedRealtime())
        if (k == null && state == State.FIX) state = State.NO_FIX
        return k
    }
}
