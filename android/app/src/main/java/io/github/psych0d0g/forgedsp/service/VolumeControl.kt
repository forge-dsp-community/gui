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
        // a full level on the USB output left by an earlier process goes back to the index; not if it may be
        // the one of the ROM's own volume coupling (#60)
        if (!HeadUnit.controlsVolume(HeadUnit.volumeState(svc))) AbsoluteVolume.clearPolicy(am)
    }

    private val max get() = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    private val index get() = am.getStreamVolume(AudioManager.STREAM_MUSIC)

    /** the master was changed by others (GUI, the Forge) and is not where Android's index says (#76) */
    private var foreign = false
    private var followedAt = 0L
    private val follow = Runnable { followMaster() }
    private fun now() = android.os.SystemClock.elapsedRealtime()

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
        val range = s.rangeDb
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
            foreign = false
            main.removeCallbacks(follow)
            when (mode) {
                VolumeMode.OFF -> {}
                VolumeMode.ABSOLUTE -> am.registerAudioDeviceCallback(devices, main)
                VolumeMode.MIRROR, VolumeMode.MIRROR_FIXED -> startListening()
                VolumeMode.REMOTE -> main.post { startSession() }
            }
        }
        // #73: another range: the same index is another master, so the index follows the master
        else if (range != s.rangeDb && mode == VolumeMode.ABSOLUTE) svc.masterValue?.let { onMaster(it) }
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

    /**
     * The Forges behind the first were read (gui#30). Android plays at full level in absolute volume: one that
     * restarted or was switched on later gets the master at once, one without a volume block ends it.
     */
    fun onChain() = main.post {
        if (mode != VolumeMode.ABSOLUTE) return@post
        if (!absolute.active) { tryAbsolute(); return@post }
        if (!svc.chainFollows()) { log("absolute: a Forge of the chain has no volume block"); absolute.disable(); svc.stateChanged() }
        else svc.masterGoal?.let { if (!svc.chainAt(it)) svc.setChain(it) }
    }

    /** the Forge does not answer (any more): no absolute volume without control, at once */
    fun onOffline() = absolute.disable()

    /**
     * The master as others set it (GUI, other apps, the Forge itself). MIRROR and ABSOLUTE take the master
     * from Android's index, which does not know of it: a key up after the GUI had turned the master down
     * jumped up to the old volume (#76). From here on index changes count as steps from the master
     * ([rebase]); the index itself follows once the fader rests.
     */
    fun onMaster(value: Int) = main.post {
        when {
            mode == VolumeMode.ABSOLUTE && absolute.active -> coupled = value
            mode == VolumeMode.MIRROR && last >= 0 -> {}
            else -> return@post
        }
        main.removeCallbacks(follow)
        foreign = value != out(last, max)
        if (foreign) main.postDelayed(follow, FOLLOW_MS)
    }

    private fun followMaster() {
        val m = svc.masterValue ?: return
        if (!foreign) return
        // a key pressed just now, its event still on the way: moving the index here swallowed it (#94)
        if (index != last && last >= 0) { indexMoved(index, max); return }
        val i = toIndex(m, max)
        when (mode) {
            VolumeMode.ABSOLUTE -> if (absolute.active) moveIndex(i)
            // Android attenuates by the index as well: only down, going up would add to the GUI's change
            VolumeMode.MIRROR -> if (i < last) moveIndex(i)
            else -> {}
        }
    }

    /** our own change of the index; it comes back as an event that reads index == last and is ignored */
    private fun moveIndex(i: Int) {
        last = i
        followedAt = now()
        setIndex(i, "follow the master")
    }

    /** the master of an index as it goes out */
    private fun out(i: Int, mx: Int) = minOf(indexValue(i, mx, s.rangeDb), masterValue(s.maxDb.toDouble()))
    private fun write(v: Int) = svc.setMaster(minOf(v, masterValue(s.maxDb.toDouble())))

    /** MIRROR, ABSOLUTE: Android's index changed (not by us) */
    private fun indexMoved(i: Int, mx: Int) {
        val was = last
        last = i
        main.removeCallbacks(follow)
        var v = out(i, mx)
        val m = svc.masterGoal
        if (foreign && was >= 0 && m != null) {
            val t = rebase(i, was, m, mx, s.rangeDb)
            v = out(t, mx)
            val low = belowRange(i, was, m, mx, s.rangeDb)
            if (low != null) { v = minOf(low, out(1, mx)); if (i != 1) moveIndex(1) }   // the index still says nothing: foreign stays
            else if (t == i || t < i || mode == VolumeMode.ABSOLUTE) { foreign = false; if (t != i) moveIndex(t) }
        }
        log("$mode: index $was -> $i/$mx, master $m -> $v")
        if (absolute.active) coupled = v
        svc.setMaster(v)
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
        if (!svc.chainFollows()) { log("absolute: a Forge of the chain has no volume block, stays off"); return }
        val m = svc.masterValue ?: return
        val mx = absolute.max
        val i = index.coerceIn(0, mx)
        val target = minOf(masterValue(s.maxDb.toDouble()), startValue(m, coupled, svc.masterInit, switched, i, mx, s.rangeDb) {
            val out = AbsoluteVolume.usbOutput(am)?.type ?: AudioDeviceInfo.TYPE_USB_HEADSET
            runCatching { am.getStreamVolumeDb(AudioManager.STREAM_MUSIC, i, out) }.getOrNull()
        })
        android.util.Log.i("ForgeVol", "absolute: master $m init ${svc.masterInit} index $i/$mx switched $switched -> $target")
        starting = true
        if (m != target) svc.setMaster(target)
        if (!svc.chainAt(target)) svc.setChain(target)
        whenMaster(target, 40) { ok ->
            starting = false
            if (!ok || mode != VolumeMode.ABSOLUTE || svc.status != ForgeService.Status.ONLINE) return@whenMaster
            val start = toIndex(target, mx)
            last = start
            followedAt = now()
            foreign = target != out(start, mx)
            if (absolute.enable(start)) { coupled = svc.masterValue; switched = false }
            android.util.Log.i("ForgeVol", "absolute ${absolute.active} ${absolute.error}")
            svc.stateChanged()
        }
    }

    /** waits (on the main thread) until the master is written, at most tries x 50 ms */
    private fun whenMaster(v: Int, tries: Int, then: (Boolean) -> Unit) {
        if (svc.masterValue == v && svc.chainAt(v)) then(true)
        else if (tries <= 0) then(false)
        else main.postDelayed({ whenMaster(v, tries - 1, then) }, 50)
    }

    /** index of the Android volume -> master, as MIRROR: index/max over rangeDb, 0 = muted */
    private fun fromIndex(i: Int, mx: Int) {
        if (!absolute.active || i == last) return
        // a key pressed just before we moved the index: Android has our index already
        if (now() - followedAt < 500 && i != index) return
        indexMoved(i, mx)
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
        val m = svc.masterGoal
        when (mode) {
            VolumeMode.MIRROR -> {
                // master unknown (not connected, block not read): nothing, the connect syncs again
                if (m == null) { log("mirror: index $i, master unknown, ignored"); return }
                if (last < 0) {
                    // first sync (switch, connect): never louder; a higher Android index follows the master
                    val (v, idx) = mirrorSync(i, max, m, s.rangeDb)
                    if (idx != null) { log("mirror: sync index $i -> $idx (master $m)"); last = idx; setIndex(idx, "mirror sync") }
                    else { log("mirror: sync master $m -> $v (index $i)"); last = i; if (v != m) write(v) }
                    foreign = idx != null
                    return
                }
                indexMoved(i, max)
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
                        write(v)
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
                val m = svc.masterGoal ?: run { log("remote: key $direction, master unknown, ignored"); return }
                if (direction == 0) return
                val v = fixedStep(m, direction, s.stepDb, s.rangeDb)
                currentVolume = remoteStep(v)
                log("remote: key $direction, master $m -> $v")
                write(v)
            }
            private fun set(v: Int) {
                if (svc.masterValue == null) { log("remote: set $v, master unknown, ignored"); return }
                val x = v.coerceIn(0, n)
                currentVolume = x
                val value = if (x == 0) 0 else masterValue(x / 2.0 - s.rangeDb)
                log("remote: step $x/$n -> master $value")
                write(value)
            }
        }
        // Android hands the keys to the provider only through the handler of a callback: without one it drops
        // them, and the mode did nothing (#94)
        val ms = session ?: MediaSession(svc, "ForgeDSP").also { it.setCallback(object : MediaSession.Callback() {}, main); session = it }
        ms.setPlaybackToRemote(provider)
        // MediaSessionService gives the volume keys only to a session whose playback state is active
        // (MediaSessionStack.getDefaultVolumeSession: checkPlaybackActiveState(true)); without a state
        // the keys went to STREAM_MUSIC. No actions: the session takes no media buttons.
        ms.setPlaybackState(PlaybackState.Builder().setActions(0).setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build())
        ms.isActive = true
        log("remote: session active, step ${remoteStep(m0)}/$n (master $m0)")
    }

    fun stop() {
        main.removeCallbacks(follow)
        absolute.disable()
        runCatching { am.unregisterAudioDeviceCallback(devices) }
        stopListening()
        session?.release()
        session = null
    }

    companion object {
        private const val TAG = "ForgeVol"
        /** the fader in the GUI rests: Android's index follows (#76) */
        private const val FOLLOW_MS = 400L

        /**
         * #76: Android's index went from was to i while the master m belongs to another index: the index the
         * step really means. As many steps from the master; never further than to i itself (the volume slider
         * dragged there), but at least one step in the direction of the change. 0 = muted.
         */
        fun rebase(i: Int, was: Int, m: Int, mx: Int, rangeDb: Int): Int {
            if (i <= 0) return 0
            val pos = if (m == 0) 0.0 else mx * (1.0 + masterDb(m).coerceAtLeast(-rangeDb.toDouble()) / rangeDb)
            // a master of an index is rounded to 0.5 dB
            val eps = mx * 0.25 / rangeDb + 1e-6
            return if (i > was) {
                val base = kotlin.math.floor(pos + eps).toInt()
                minOf(base + (i - was), maxOf(i, base + 1)).coerceIn(1, mx)
            } else {
                val base = kotlin.math.ceil(pos - eps).toInt()
                maxOf(base - (was - i), minOf(i, base - 1)).coerceIn(0, mx)
            }
        }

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

        /**
         * The GUI set the master below the range (e.g. -50 dB at a range of 25 dB): keys up go in steps of the
         * range from there. The lowest index would be a jump (to -23 dB). null = the index counts: the master is
         * in the range, a way down, or the slider dragged further than a few keys.
         */
        fun belowRange(i: Int, was: Int, m: Int, mx: Int, rangeDb: Int): Int? =
            if (m == 0 || masterDb(m) >= -rangeDb || i - was !in 1..3) null
            else masterValue(masterDb(m) + (i - was) * rangeDb.toDouble() / mx)

        /** MIRROR_FIXED, REMOTE: master m one key step (delta, +up) of stepDb further; down to -rangeDb or below:
         *  muted; up from below the range (set by the GUI): a step from there, not muted */
        fun fixedStep(m: Int, delta: Int, stepDb: Double, rangeDb: Int): Int {
            val base = if (m == 0) -rangeDb.toDouble() else masterDb(m)
            val db = (base + delta * stepDb).coerceAtMost(0.0)
            return if (db <= -rangeDb && (delta <= 0 || m == 0)) 0 else masterValue(db)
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
