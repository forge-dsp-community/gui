package io.github.psych0d0g.forgedsp.service

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/*
 * External level controls (#50): another app (the car app of the head unit, e.g. for a second rotary
 * knob) moves the level of a target ("sub" = outputs 7+8 by default) step by step, relative to a stored
 * base level. Pure logic here (unit tests); the service part is [LevelControl], the intent [LevelReceiver].
 * Units: raw values of gain.out (the scale of the device, 0.5 dB per step), offsets in the same steps.
 * Mirrored for the GUI in src/lib/device/extlevel.ts.
 */

/** the target "sub": outputs (1-based), step per detent and the range relative to the base level, in dB */
data class ExtLevelConfig(
    val outputs: List<Int> = listOf(7, 8),
    val stepDb: Double = 1.0,
    val minDb: Int = -20,
    val maxDb: Int = 3,
) {
    fun toJson(): JSONObject = JSONObject().put("outputs", JSONArray(outputs)).put("stepDb", stepDb).put("minDb", minDb).put("maxDb", maxDb)

    companion object {
        const val TARGET_SUB = "sub"

        fun fromJson(o: JSONObject?, base: ExtLevelConfig = ExtLevelConfig()): ExtLevelConfig {
            if (o == null) return base
            val outs = o.optJSONArray("outputs")?.let { a -> (0 until a.length()).map { a.optInt(it, 0) } } ?: base.outputs
            return ExtLevelConfig(
                outputs = outs.filter { it in 1..16 }.distinct().sorted().ifEmpty { base.outputs },
                // whole half dB
                stepDb = ((o.optDouble("stepDb", base.stepDb).takeIf { !it.isNaN() } ?: base.stepDb).coerceIn(0.5, 6.0) * 2).roundToInt() / 2.0,
                minDb = o.optInt("minDb", base.minDb).coerceIn(-60, 0),
                maxDb = o.optInt("maxDb", base.maxDb).coerceIn(0, 12),
            )
        }
    }
}

/** gain.out.scale = [min, max, raw value of 0 dB, dB per step, dB at min(, channels)] */
data class OutScale(val min: Int, val max: Int, val zero: Int, val step: Double) {
    fun db(raw: Int) = (raw - zero) * step
    fun toJson(): JSONObject = JSONObject().put("min", min).put("max", max).put("zero", zero).put("step", step)

    companion object {
        /** without a scale: never above 0 dB (raw 223 of the Forge), the range of the original otherwise */
        val SAFE = OutScale(0, 223, 223, 0.5)

        fun parse(v: String?): OutScale? {
            val p = v?.trim()?.removePrefix("[")?.removeSuffix("]")?.split(',')?.map { it.trim() } ?: return null
            if (p.size < 4) return null
            val min = p[0].toIntOrNull() ?: return null
            val max = p[1].toIntOrNull() ?: return null
            val zero = p[2].toIntOrNull() ?: return null
            val step = p[3].toDoubleOrNull()?.takeIf { it > 0 } ?: return null
            // set gain.out takes 0..255 (forge-dsp-firmware, cmd_set_gain)
            return if (min in 0..255 && max in min..255) OutScale(min, max, zero, step) else null
        }
    }
}

/** base level per output (raw, in the order of [outputs]) and the offset on top (raw steps); pending: an
 *  offset being written (or written without confirmation of every output), on the same base (M8) */
data class ExtLevelState(val outputs: List<Int>, val base: List<Int>, val offset: Int = 0, val pending: Int? = null) {
    fun toJson(): JSONObject = JSONObject().put("outputs", JSONArray(outputs)).put("base", JSONArray(base)).put("offset", offset)
        .also { o -> pending?.let { o.put("pending", it) } }

    companion object {
        fun fromJson(o: JSONObject?): ExtLevelState? {
            if (o == null) return null
            val outs = o.optJSONArray("outputs") ?: return null
            val base = o.optJSONArray("base") ?: return null
            if (outs.length() != base.length() || outs.length() == 0) return null
            return ExtLevelState((0 until outs.length()).map { outs.optInt(it) }, (0 until base.length()).map { base.optInt(it) }, o.optInt("offset", 0),
                if (o.has("pending")) o.optInt("pending") else null)
        }
    }
}

object ExtLevelMath {
    /** raw steps of a dB value on the scale */
    fun steps(db: Double, scale: OutScale): Int = (db / scale.step).roundToInt()

    /** allowed offsets: the range of the config, and no output above the top of the scale (never more gain
     *  than the output allows) or below its bottom */
    fun bounds(base: List<Int>, cfg: ExtLevelConfig, scale: OutScale): IntRange {
        var lo = steps(cfg.minDb.toDouble(), scale)
        var hi = steps(cfg.maxDb.toDouble(), scale)
        for (b in base) {
            hi = minOf(hi, scale.max - b)
            lo = maxOf(lo, scale.min - b)
        }
        // a base outside the scale (cannot come from the device): no move up at all
        if (hi < lo) lo = hi
        return lo..hi
    }

    /** the raw value of every output for an offset; never outside the scale */
    fun apply(base: List<Int>, offset: Int, scale: OutScale): List<Int> = base.map { (it + offset).coerceIn(scale.min, scale.max) }

    /** one move by deltaDb from the offset, inside the bounds */
    fun step(offset: Int, deltaDb: Double, bounds: IntRange, scale: OutScale): Int =
        (offset + (deltaDb / scale.step).roundToInt()).coerceIn(bounds.first, bounds.last)

    /** what the device holds against the stored state: the state to go on with and what to write
     *  (output -> raw, empty = nothing). cur = gain.out of the configured outputs as read.
     *  - nothing stored or other outputs: the current levels become the base, offset 0
     *  - the device holds base + offset: kept (offset pulled into the bounds if the config changed)
     *  - the device holds the base (e.g. a preset loaded again) and an offset is stored: written again
     *  - a write was not confirmed (pending): the device holds the pending offset on every output (taken),
     *    or every output holds a level our writes could have left (base + an offset inside the bounds, a
     *    part was written, maybe more than once): the stored offset is written again. The base stays, so
     *    the top (base + maxDb) never moves up after failures (M8)
     *  - anything else (the level was changed in the GUI or by a preset): that is the new base, offset 0 */
    fun sync(cur: List<Int>, state: ExtLevelState?, cfg: ExtLevelConfig, scale: OutScale): Pair<ExtLevelState, Map<Int, Int>> {
        if (state == null || state.outputs != cfg.outputs || state.base.size != cur.size) return ExtLevelState(cfg.outputs, cur, 0) to emptyMap()
        val b = bounds(state.base, cfg, scale)
        val p = state.pending
        val old = apply(state.base, state.offset, scale)
        val part = p?.let { apply(state.base, it, scale) }
        val from = when {
            cur == old || (cur == state.base && state.offset != 0) -> state.offset
            part != null && cur == part -> p
            part != null && run {
                val lo = apply(state.base, minOf(b.first, 0), scale)
                val hi = apply(state.base, maxOf(b.last, 0), scale)
                cur.indices.all { cur[it] in lo[it]..hi[it] || cur[it] == old[it] || cur[it] == part[it] }
            } -> state.offset
            else -> return ExtLevelState(cfg.outputs, cur, 0) to emptyMap()
        }
        val off = from.coerceIn(b.first, b.last)
        return state.copy(offset = off, pending = null) to writes(cfg.outputs, cur, apply(state.base, off, scale))
    }

    fun writes(outputs: List<Int>, cur: List<Int>, want: List<Int>): Map<Int, Int> =
        outputs.indices.filter { cur.getOrNull(it) != want[it] }.associate { outputs[it] to want[it] }
}

/**
 * Collects the steps of a fast turn (#50): every gain write ends in the EEPROM of the Forge (the values
 * frame, saved once the changes stop), so a turn is written once it pauses for [quietMs], during a long
 * turn at most every [maxMs]. Times in ms of any monotonic clock.
 */
class StepCoalescer(private val quietMs: Long = 250, private val maxMs: Long = 1000) {
    private var first = -1L
    private var last = -1L
    val pending get() = first >= 0

    fun offer(now: Long) {
        if (first < 0) first = now
        last = now
    }

    /** when the collected steps are to be written; null = none waiting */
    fun dueAt(): Long? = if (first < 0) null else minOf(last + quietMs, first + maxMs)

    fun due(now: Long) = dueAt()?.let { now >= it } ?: false

    fun clear() { first = -1; last = -1 }
}

/** the intent of another app, checked: a move of target by deltaDb, or why not */
sealed class LevelRequest {
    data class Move(val target: String, val deltaDb: Double) : LevelRequest()
    /** #60: the master as its raw value */
    data class Master(val value: Int) : LevelRequest()
    data class Bad(val why: String) : LevelRequest()

    companion object {
        const val TARGET_MASTER = "master"

        /** stepDb: extra step_db (signed dB); steps: extra steps (signed detents of the configured step);
         *  step_db wins. A move is at most 24 dB. */
        fun parse(action: String?, target: String?, stepDb: Int?, steps: Int?, cfg: ExtLevelConfig, value: Int? = null): LevelRequest {
            if (action != LevelReceiver.ACTION_ADJUST) return Bad("unknown action $action")
            val t = target?.trim()?.lowercase().orEmpty()
            if (t == TARGET_MASTER) return if (value in 0..255) Master(value!!) else Bad("no value 0..255")
            if (t != ExtLevelConfig.TARGET_SUB) return Bad("unknown target '$t'")
            val d = when {
                stepDb != null -> stepDb.toDouble()
                steps != null -> steps * cfg.stepDb
                else -> return Bad("no step_db")
            }
            if (d == 0.0) return Bad("step 0")
            return Move(t, d.coerceIn(-24.0, 24.0))
        }
    }
}
