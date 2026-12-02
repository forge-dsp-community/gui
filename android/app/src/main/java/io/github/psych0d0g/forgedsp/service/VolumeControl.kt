package io.github.psych0d0g.forgedsp.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings as SystemSettings
import kotlin.math.roundToInt

/**
 * The Android volume on the Forge master (#29), as set in [Settings.volumeMode]:
 *  - MIRROR: the media volume (STREAM_MUSIC) sets the master; index/max over rangeDb, 0 = muted.
 *    Android still attenuates as well (digital USB audio: before the Forge).
 *  - MIRROR_FIXED: Android stays one step below its top (full level to the Forge, a step up is
 *    still seen); every change is a step of stepDb on the master, then Android goes back.
 *  - REMOTE: a media session with remote playback and its own volume provider (as a cast device):
 *    the volume keys set the Forge while no other media session takes them.
 *  - ABSOLUTE (#31, system installation only): absolute volume on the USB audio device, Android
 *    plays at 0 dB and its index sets the master ([AbsoluteVolume]); only while the Forge answers.
 * The own ROM will do this natively; this is for head units with a stock system.
 */
class VolumeControl(private val svc: ForgeService) {
    private fun log(msg: String) = android.util.Log.i(TAG, msg)
    private val am = svc.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    private var mode = VolumeMode.OFF
    private var s = Settings()
    private var last = -1                // last seen index of STREAM_MUSIC
    private var virtualDb = 0.0          // MIRROR_FIXED / REMOTE: the master in dB
    private var session: MediaSession? = null
    val absolute = AbsoluteVolume(svc) { i, mx -> main.post { fromIndex(i, mx) } }
    private val devices = object : AudioDeviceCallback() {
        // the XMOS (sound) may come up after the CP2102 (control)
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) { if (mode == VolumeMode.ABSOLUTE) tryAbsolute() }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            if (mode == VolumeMode.ABSOLUTE && AbsoluteVolume.usbOutput(am) == null) absolute.disable()
        }
    }

    init {
        // a full level on the USB output left by an earlier process goes back to the index
        AbsoluteVolume.clearPolicy(am)
    }

    private val max get() = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    private val index get() = am.getStreamVolume(AudioManager.STREAM_MUSIC)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            // android.media.VOLUME_CHANGED_ACTION (not public, but sent by every Android since 4)
            val stream = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
            if (stream == -1 || stream == AudioManager.STREAM_MUSIC) changed()
        }
    }
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = changed()
    }
    private var listening = false

    fun apply(new: Settings) {
        val was = mode
        s = new
        mode = new.volumeMode
        if (was != mode) {
            log("mode $was -> $mode (master ${svc.masterValue}, index $index/$max)")
            // switched on by the user (not the first settings of the service): never louder (H5)
            switched = mode == VolumeMode.ABSOLUTE && applied
            // MIRROR_FIXED parks Android one step below its top: back to the index of the master, else
            // the next mode (MIRROR) or OFF starts from almost full Android level
            if (was == VolumeMode.MIRROR_FIXED) svc.masterValue?.let { m -> setIndex(toIndex(m, max), "leave MIRROR_FIXED") }
            stopListening()
            session?.release()
            session = null
            if (was == VolumeMode.ABSOLUTE) { absolute.disable(); am.unregisterAudioDeviceCallback(devices); coupled = null }
            last = -1
            when (mode) {
                VolumeMode.OFF -> {}
                VolumeMode.ABSOLUTE -> am.registerAudioDeviceCallback(devices, main)
                VolumeMode.MIRROR, VolumeMode.MIRROR_FIXED -> startListening()
                VolumeMode.REMOTE -> main.post { startSession() }
            }
        }
        applied = true
        onConnected()
    }

    /** connected (again): the master from the Forge as the start, or the Android volume to the Forge */
    fun onConnected() = main.post {
        svc.masterValue?.let { virtualDb = masterDb(it) }
        log("connected: mode $mode master ${svc.master} value ${svc.masterValue} init ${svc.masterInit} index $index/$max")
        when (mode) {
            VolumeMode.MIRROR -> { last = -1; changed() }
            VolumeMode.MIRROR_FIXED -> park()
            VolumeMode.REMOTE -> startSession()
            VolumeMode.ABSOLUTE -> tryAbsolute()
            VolumeMode.OFF -> {}
        }
    }

    /** the Forge does not answer (any more): no absolute volume without control, at once */
    fun onOffline() = absolute.disable()

    /** the master changed on the Forge (GUI, other apps, the Forge itself) */
    fun onMaster(value: Int) = main.post {
        if (mode == VolumeMode.ABSOLUTE && absolute.active) { coupled = value; absolute.follow(toIndex(value, absolute.max)) }
    }

    /** master value while absolute was last on (this process): the Forge kept it, Android was at full level */
    private var coupled: Int? = null
    private var starting = false
    /** settings applied once (the service start is not a switch by the user) */
    private var applied = false
    /** the user switched absolute on and it is not on yet: start never louder than before ([startValue]) */
    private var switched = false

    /**
     * Into absolute volume. From enable() on Android plays at full level and the master alone sets the
     * level, so the master is set first and enable() follows once it is written. Start value: [startValue].
     * Without a known master (block not found, no answer) it stays off: full level needs the master.
     */
    private fun tryAbsolute() {
        if (svc.status != ForgeService.Status.ONLINE || absolute.active || starting) return
        val m = svc.masterValue ?: return
        val mx = absolute.max
        val i = index.coerceIn(0, mx)
        val target = startValue(m, coupled, svc.masterInit, switched, i, mx, s.rangeDb) {
            val out = AbsoluteVolume.usbOutput(am)?.type ?: AudioDeviceInfo.TYPE_USB_HEADSET
            runCatching { am.getStreamVolumeDb(AudioManager.STREAM_MUSIC, i, out) }.getOrNull()
        }
        android.util.Log.i("ForgeVol", "absolute: master $m init ${svc.masterInit} index $i/$mx switched $switched -> $target")
        starting = true
        if (m != target) svc.setMaster(target)
        whenMaster(target, 40) { ok ->
            starting = false
            if (!ok || mode != VolumeMode.ABSOLUTE || svc.status != ForgeService.Status.ONLINE) return@whenMaster
            if (absolute.enable(toIndex(target, mx))) { coupled = svc.masterValue; switched = false }
            android.util.Log.i("ForgeVol", "absolute ${absolute.active} ${absolute.error}")
            svc.stateChanged()
        }
    }

    /** waits (on the main thread) until the master is written, at most tries x 50 ms */
    private fun whenMaster(v: Int, tries: Int, then: (Boolean) -> Unit) {
        if (svc.masterValue == v) then(true)
        else if (tries <= 0) then(false)
        else main.postDelayed({ whenMaster(v, tries - 1, then) }, 50)
    }

    private fun indexValue(i: Int, mx: Int): Int = indexValue(i, mx, s.rangeDb)

    /** index of the Android volume -> master, as MIRROR: index/max over rangeDb, 0 = muted */
    private fun fromIndex(i: Int, mx: Int) {
        val v = indexValue(i, mx)
        if (absolute.active) coupled = v
        svc.setMaster(v)
    }

    private fun toIndex(value: Int, mx: Int): Int {
        if (value == 0) return 0
        val db = masterDb(value).coerceIn(-s.rangeDb.toDouble(), 0.0)
        return (mx * (1.0 + db / s.rangeDb)).roundToInt().coerceIn(1, mx)
    }

    private fun startListening() {
        if (listening) return
        listening = true
        val f = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        if (Build.VERSION.SDK_INT >= 33) svc.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") svc.registerReceiver(receiver, f)
        svc.contentResolver.registerContentObserver(SystemSettings.System.CONTENT_URI, true, observer)
        main.post { if (mode == VolumeMode.MIRROR_FIXED) park() else changed() }
    }

    private fun stopListening() {
        if (!listening) return
        listening = false
        runCatching { svc.unregisterReceiver(receiver) }
        runCatching { svc.contentResolver.unregisterContentObserver(observer) }
    }

    /** MIRROR_FIXED: Android one step below the top */
    private fun park() {
        val ref = (max - 1).coerceAtLeast(0)
        last = ref
        // our own change comes back as an event too; it reads index == last and is ignored
        if (index != ref) runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, ref, 0) }
    }

    private fun changed() {
        val i = index
        if (i == last) return
        val m = svc.masterValue
        when (mode) {
            VolumeMode.MIRROR -> {
                // master unknown (not connected, block not read): nothing, the connect syncs again
                if (m == null) { log("mirror: index $i, master unknown, ignored"); return }
                if (last < 0) {
                    // first sync (switch, connect): never louder; a higher Android index follows the master
                    val (v, idx) = mirrorSync(i, max, m, s.rangeDb)
                    if (idx != null) { log("mirror: sync index $i -> $idx (master $m)"); last = idx; setIndex(idx, "mirror sync") }
                    else { log("mirror: sync master $m -> $v (index $i)"); last = i; if (v != m) svc.setMaster(v) }
                    return
                }
                last = i
                val v = indexValue(i, max, s.rangeDb)
                log("mirror: index $i/$max -> master $v")
                svc.setMaster(v)
            }
            VolumeMode.MIRROR_FIXED -> {
                val delta = if (last < 0) 0 else i - last
                if (delta != 0) {
                    // step from the master as the Forge has it (GUI, other apps); unknown: no step
                    if (m == null) log("mirror fixed: step $delta, master unknown, ignored")
                    else {
                        val v = fixedStep(m, delta, s.stepDb, s.rangeDb)
                        virtualDb = if (v == 0) -s.rangeDb.toDouble() else masterDb(v)
                        log("mirror fixed: step $delta, master $m -> $v")
                        svc.setMaster(v)
                    }
                }
                park()
            }
            else -> {}
        }
    }

    private fun setIndex(i: Int, why: String) {
        if (index != i) runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, i.coerceIn(0, max), 0) }
            .onFailure { log("$why: setStreamVolume failed: ${it.message}") }
    }

    // --- REMOTE --------------------------------------------------------------------------------------
    private fun steps() = s.rangeDb * 2   // 0.5 dB per step, as the master

    private fun remoteStep(m: Int) = if (m == 0) 0 else ((masterDb(m) + s.rangeDb) * 2).roundToInt().coerceIn(0, steps())

    private fun startSession() {
        val n = steps()
        // without a known master no session: the provider started at the top (n) before, the first
        // key up then set the master to 0 dB
        val m0 = svc.masterValue ?: run { log("remote: master unknown, no session yet"); return }
        val provider = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, n, remoteStep(m0)) {
            override fun onSetVolumeTo(volume: Int) = set(volume)
            override fun onAdjustVolume(direction: Int) {
                // from the master as the Forge has it now (GUI or other apps may have changed it)
                val m = svc.masterValue ?: run { log("remote: key $direction, master unknown, ignored"); return }
                set(remoteStep(m) + direction * (s.stepDb * 2).roundToInt().coerceAtLeast(1))
            }
            private fun set(v: Int) {
                if (svc.masterValue == null) { log("remote: set $v, master unknown, ignored"); return }
                val x = v.coerceIn(0, n)
                currentVolume = x
                val value = if (x == 0) 0 else masterValue(x / 2.0 - s.rangeDb)
                log("remote: step $x/$n -> master $value")
                svc.setMaster(value)
            }
        }
        val ms = session ?: MediaSession(svc, "ForgeDSP").also { session = it }
        ms.setPlaybackToRemote(provider)
        // MediaSessionService gives the volume keys only to a session whose playback state is active
        // (MediaSessionStack.getDefaultVolumeSession: checkPlaybackActiveState(true)); without a state
        // the keys went to STREAM_MUSIC. No actions: the session takes no media buttons.
        ms.setPlaybackState(PlaybackState.Builder().setActions(0).setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build())
        ms.isActive = true
        log("remote: session active, step ${remoteStep(m0)}/$n (master $m0)")
    }

    fun stop() {
        absolute.disable()
        runCatching { am.unregisterAudioDeviceCallback(devices) }
        stopListening()
        session?.release()
        session = null
    }

    companion object {
        private const val TAG = "ForgeVol"

        /**
         * MIRROR, first sync (switch, connect): (master, null) = master from Android's index i, only if
         * that is not louder than the master m now; (m, index) = Android's index follows the master
         * instead (index i maps above m). Never louder: before, a switch or a connect with a high
         * Android index (e.g. 29/30 left by MIRROR_FIXED) set the master to about 0 dB.
         */
        fun mirrorSync(i: Int, mx: Int, m: Int, rangeDb: Int): Pair<Int, Int?> {
            val v = indexValue(i, mx, rangeDb)
            if (v <= m) return v to null
            val idx = if (m == 0) 0 else (mx * (1.0 + masterDb(m).coerceIn(-rangeDb.toDouble(), 0.0) / rangeDb)).toInt().coerceIn(0, mx)
            return m to idx
        }

        /** MIRROR_FIXED: master m one key step (delta, +up) of stepDb further; at or below -rangeDb muted */
        fun fixedStep(m: Int, delta: Int, stepDb: Double, rangeDb: Int): Int {
            val base = if (m == 0) -rangeDb.toDouble() else masterDb(m)
            val db = (base + delta * stepDb).coerceIn(-rangeDb.toDouble(), 0.0)
            return if (db <= -rangeDb) 0 else masterValue(db)
        }

        /** ABSOLUTE after a start of the Forge with a start value at or below -rangeDb: Android's index at
         *  most this part of its range (30 %, as the Forge's own safe start value; -42 dB at 60 dB). Only a
         *  start value: there is no maximum, the full level stays reachable. */
        const val START_FRAC = 0.3

        fun indexValue(i: Int, mx: Int, rangeDb: Int): Int =
            if (i <= 0) 0 else masterValue(-rangeDb * (1.0 - i.toDouble() / mx.coerceAtLeast(1)))

        /**
         * Start value of the master for absolute volume (pure, unit tests). m: master now, coupled: master of
         * the last absolute session of this process, init: event.N.init of the master, switched: the user
         * just switched the mode on, i/mx: Android's index, attDb: Android's attenuation of index i on the
         * USB output in dB (null = unknown).
         *  - switched by the user: master + Android's attenuation, so the level (attenuation x master) never
         *    gets louder at the switch, whatever the start value of the Forge (H5);
         *  - the master of the last absolute session (reconnect, Forge kept running): as it is;
         *  - the Forge just started with a start value at or below -rangeDb (1 = -127 dB in the default
         *    tables): Android's index, the last volume, at most START_FRAC of the range;
         *  - the Forge just started with its own start value (master = event.N.init): that value;
         *  - else: master + attenuation as at a switch.
         */
        fun startValue(m: Int, coupled: Int?, init: Int?, switched: Boolean, i: Int, mx: Int, rangeDb: Int, attDb: () -> Float?): Int {
            fun neverLouder(): Int {
                val att = attDb()?.takeIf { it.isFinite() }?.toDouble()?.coerceAtMost(0.0) ?: -200.0
                val db = masterDb(m) + att
                return if (m == 0 || db <= -rangeDb) 0 else minOf(m, masterValue(db))
            }
            return when {
                switched -> neverLouder()
                m == coupled -> m
                m == 0 || masterDb(m) <= -rangeDb -> indexValue(minOf(i, (mx * START_FRAC).roundToInt()), mx, rangeDb)
                m == init -> m
                else -> neverLouder()
            }
        }
    }
}
