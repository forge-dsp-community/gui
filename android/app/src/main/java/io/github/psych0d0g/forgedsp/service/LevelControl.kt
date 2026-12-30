package io.github.psych0d0g.forgedsp.service

import android.content.Context
import android.os.SystemClock
import io.github.psych0d0g.forgedsp.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * External level control of the service (#50): steps of [LevelReceiver] move the target "sub" (the
 * outputs of [ExtLevelConfig]) relative to its base level, written with set gain.out.N as the GUI does
 * (the Forge stores it in the values frame of the preset). Fast steps are collected ([StepCoalescer]),
 * base and offset are kept per preset in the app and checked against the Forge at every connect and
 * after a preset change ([ExtLevelMath.sync]). Never above the top of the output scale.
 */
class LevelControl(private val svc: ForgeService) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = svc.getSharedPreferences("forge", Context.MODE_PRIVATE)
    private val io = Mutex()
    private val overlay = LevelOverlay(svc)

    /** state per preset (0 = unknown preset) */
    private val states = HashMap<Int, ExtLevelState>()
    @Volatile var preset = 0
        private set
    @Volatile var scale: OutScale? = null
        private set
    /** the state was checked against the Forge since the connect */
    @Volatile var synced = false
        private set
    @Volatile var lastError = ""
        private set

    // steps not yet written (guarded by this)
    private val batch = StepCoalescer()
    private var startOffset = 0
    private var want: Int? = null
    /** offset as last written or shown, the start of the next batch */
    private var shown = 0
    private var flushJob: Job? = null

    init {
        runCatching {
            prefs.getString(KEY, null)?.let { s ->
                val o = JSONObject(s)
                for (k in o.keys()) ExtLevelState.fromJson(o.optJSONObject(k))?.let { states[k.toIntOrNull() ?: 0] = it }
            }
        }
    }

    private fun save() {
        val o = JSONObject()
        synchronized(states) { for ((k, v) in states) o.put(k.toString(), v.toJson()) }
        prefs.edit().putString(KEY, o.toString()).apply()
    }

    private fun state(): ExtLevelState? = synchronized(states) { states[preset] }

    /** a move by deltaDb; "" = taken, else why not (logged by the receiver) */
    fun adjust(deltaDb: Double): String {
        if (svc.status != ForgeService.Status.ONLINE) return "not connected"
        if (svc.quiet) return "busy (firmware update)"
        val cfg = svc.settings.extLevel
        val sc = scale ?: OutScale.SAFE
        val st = state()
        val (off, top) = synchronized(this) {
            if (want == null) startOffset = shown
            val from = want ?: startOffset
            val b = st?.takeIf { synced && it.outputs == cfg.outputs }?.let { ExtLevelMath.bounds(it.base, cfg, sc) }
            val next = if (b != null) ExtLevelMath.step(from, deltaDb, b, sc) else from + ExtLevelMath.steps(deltaDb, sc)
            want = next
            shown = next
            batch.offer(SystemClock.elapsedRealtime())
            next to (b != null && next == b.last && deltaDb > 0)
        }
        overlay.show(text(off, top))
        schedule()
        return ""
    }

    /** offset back to 0 (the base level), from the GUI */
    fun reset() {
        synchronized(this) { want = null; batch.clear() }
        scope.launch { io.withLock { syncNow(0, absolute = 0) } }
    }

    private fun schedule() {
        synchronized(this) {
            if (flushJob != null) return
            flushJob = scope.launch {
                while (true) {
                    // the job ends under the lock, so a step after it starts a new one
                    val due = synchronized(this@LevelControl) { batch.dueAt().also { if (it == null) flushJob = null } } ?: break
                    val wait = due - SystemClock.elapsedRealtime()
                    if (wait > 0) { delay(wait); continue }
                    val delta = synchronized(this@LevelControl) {
                        val w = want
                        want = null
                        batch.clear()
                        if (w == null) null else w - startOffset
                    } ?: continue
                    io.withLock { syncNow(delta) }
                }
            }
        }
    }

    // --- connection ---------------------------------------------------------------------------------
    fun onConnected() {
        scope.launch {
            io.withLock {
                scale = OutScale.parse(svc.request("get.1 gain.out.scale").firstOrNull { it.kind == '<' }?.value)
                svc.request("get.1 preset.loaded").firstOrNull { it.kind == '<' }?.value?.trim()?.toIntOrNull()?.let { preset = it }
                syncNow(0)
            }
        }
    }

    fun onOffline() {
        synced = false
        synchronized(this) {
            // steps without the Forge are dropped, not written later
            want = null
            batch.clear()
        }
    }

    /** #.1 preset.loaded=N: the levels of that preset (checked once the load settled) */
    fun onPresetLoaded(value: String?) {
        val n = value?.trim()?.toIntOrNull() ?: return
        synced = false
        scope.launch {
            delay(1500)
            io.withLock { preset = n; syncNow(0) }
        }
    }

    /** the config changed (GUI): check again (other outputs: their levels become the base) */
    fun onConfig() {
        if (svc.status != ForgeService.Status.ONLINE) return
        scope.launch { io.withLock { syncNow(0) } }
    }

    /** reads the outputs, syncs the stored state, moves by delta (raw steps) or to an absolute offset and
     *  writes the result in one go; false if the Forge did not take it */
    private suspend fun syncNow(delta: Int, absolute: Int? = null): Boolean {
        val cfg = svc.settings.extLevel
        val sc = scale ?: OutScale.SAFE
        val all = svc.request("get.1 gain.out").firstOrNull { it.kind == '<' }?.value
            ?.trim()?.removePrefix("[")?.removeSuffix("]")?.split(',')?.map { it.trim().toIntOrNull() }
        val cur = cfg.outputs.map { o -> all?.getOrNull(o - 1) }
        if (all == null || cur.any { it == null }) return fail("gain.out not read")
        val now = cur.map { it!! }
        var (st, w) = ExtLevelMath.sync(now, state(), cfg, sc)
        val confirmed = st.offset
        if (delta != 0 || absolute != null) {
            val b = ExtLevelMath.bounds(st.base, cfg, sc)
            st = st.copy(offset = (absolute ?: (st.offset + delta)).coerceIn(b.first, b.last))
            w = ExtLevelMath.writes(cfg.outputs, now, ExtLevelMath.apply(st.base, st.offset, sc))
        }
        if (w.isNotEmpty()) {
            // base and offset only once the Forge confirmed every output; until then the write is pending,
            // so a partial write is recognised at the next sync and the base does not move up (M8)
            synchronized(states) { states[preset] = st.copy(offset = confirmed, pending = st.offset) }
            save()
            val lines = w.map { (o, v) -> "set.1 gain.out.$o=$v" }
            val ans = svc.requestBatch(lines, 1500)
            if (ans.size != lines.size || ans.any { a -> a.none { it.kind == '*' } }) return fail("Forge did not confirm ${lines.joinToString()}")
            // the GUI shares the line: the new levels as events into its model
            for ((o, v) in w) svc.toGui("#.1 gain.out.$o=$v")
            android.util.Log.i(LevelReceiver.TAG, "sub offset ${st.offset} -> ${lines.joinToString()}")
        }
        synchronized(states) { states[preset] = st.copy(pending = null) }
        save()
        synced = true
        lastError = ""
        val moved = synchronized(this) {
            val changed = want == null && shown != st.offset
            if (want == null) shown = st.offset
            changed
        }
        // the Forge had other levels than expected (or the bounds cut the turn): show what holds now
        if (moved && delta != 0) overlay.show(text(st.offset, false))
        svc.stateChanged()
        return true
    }

    private fun fail(why: String): Boolean {
        lastError = why
        android.util.Log.w(LevelReceiver.TAG, why)
        return false
    }

    private fun text(offset: Int, top: Boolean): String {
        val db = offset * (scale ?: OutScale.SAFE).step
        val v = (if (db > 0) "+" else if (db < 0) "−" else "±") +
            (if (db % 1.0 == 0.0) String.format(Locale.getDefault(), "%.0f", kotlin.math.abs(db)) else String.format(Locale.getDefault(), "%.1f", kotlin.math.abs(db)))
        return svc.getString(if (top) R.string.level_overlay_max else R.string.level_overlay, v)
    }

    /** for the GUI (Bridge.settings) */
    fun snapshot(): JSONObject {
        val st = state()
        val o = JSONObject().put("target", ExtLevelConfig.TARGET_SUB).put("preset", preset).put("synced", synced).put("error", lastError)
            .put("scale", scale?.toJson() ?: JSONObject.NULL)
        if (st != null) o.put("outputs", JSONArray(st.outputs)).put("base", JSONArray(st.base)).put("offset", st.offset)
        return o
    }

    fun stop() {
        overlay.hide()
        scope.cancel()
    }

    companion object {
        private const val KEY = "ext_level"
    }
}
