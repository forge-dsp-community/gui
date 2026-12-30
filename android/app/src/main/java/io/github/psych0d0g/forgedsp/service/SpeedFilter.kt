package io.github.psych0d0g.forgedsp.service

import kotlin.math.roundToInt

/**
 * GALA speed from GPS (#49), without Android parts (unit tests): which fixes count, smoothing, and how
 * often the service sends `set system.kmh`.
 *
 * A fix is valid when it has a speed, is at most [maxAgeMs] old and its speed accuracy (if the receiver
 * gives one) is at most [maxAccuracy] m/s. After a gap (no counting fix for [maxAgeMs], start, reset) a
 * single fix counts for nothing: it waits for a second valid fix within [maxAgeMs] that agrees with it
 * (at most [agreeKmh] + [maxRiseKmhPerS] per second apart), the smoothing starts again from that one (M9:
 * a stray first fix at a tunnel exit or a cold start, often without accuracy, does not set GALA high).
 * Then the speed is smoothed exponentially ([alpha] per fix, about 1 Hz) and rises by at most
 * [maxRiseKmhPerS] per second (falls freely); below [standstillKmh] it is 0 (GPS wanders when the car
 * stands). Without a counting fix for [maxAgeMs] [kmh] is null: the service sends nothing and the
 * firmware falls back to 0 km/h after the timeout of the GALA block.
 */
class SpeedFilter(
    private val alpha: Double = 0.5,
    private val maxAgeMs: Long = 2500,
    private val maxAccuracy: Float = 3f,
    private val standstillKmh: Double = 3.0,
    private val agreeKmh: Double = 10.0,
    private val maxRiseKmhPerS: Double = 15.0,
) {
    private var smooth: Double? = null
    private var lastMs = 0L
    // the first valid fix after a gap, waiting for a second one
    private var candidate: Double? = null
    private var candidateMs = 0L

    /** one location; speed in m/s (null = none), accuracy in m/s (null = unknown), ageMs: age of the fix
     *  when it arrives, nowMs: a monotonic clock. True if it counted (a first fix after a gap does not). */
    @Synchronized
    fun offer(speed: Float?, accuracy: Float?, ageMs: Long, nowMs: Long): Boolean {
        if (speed == null || speed.isNaN() || speed < 0f || ageMs > maxAgeMs) return false
        if (accuracy != null && accuracy > maxAccuracy) return false
        val k = (speed * 3.6).coerceAtMost(MAX_KMH.toDouble())
        val t = nowMs - ageMs
        val prev = smooth
        if (prev != null && nowMs - lastMs <= maxAgeMs) {
            val dt = (t - lastMs).coerceAtLeast(0L) / 1000.0
            smooth = minOf(prev + alpha * (k - prev), maxOf(prev, prev + maxRiseKmhPerS * dt))
            lastMs = t
            return true
        }
        // after a gap the old value says nothing: start again, from a second fix that agrees
        smooth = null
        val c = candidate
        val dt = (t - candidateMs).coerceAtLeast(0L) / 1000.0
        if (c != null && t - candidateMs in 0..maxAgeMs && kotlin.math.abs(k - c) <= agreeKmh + maxRiseKmhPerS * dt) {
            smooth = k
            lastMs = t
            candidate = null
            return true
        }
        candidate = k
        candidateMs = t
        return false
    }

    /** the smoothed speed in km/h (0..[MAX_KMH]), null without a counting fix in the last [maxAgeMs] */
    @Synchronized
    fun kmh(nowMs: Long): Int? {
        val s = smooth ?: return null
        if (nowMs - lastMs > maxAgeMs) { smooth = null; return null }
        return if (s < standstillKmh) 0 else s.roundToInt().coerceIn(0, MAX_KMH)
    }

    @Synchronized
    fun reset() { smooth = null; lastMs = 0L; candidate = null }

    companion object {
        /** the firmware takes 0..300 km/h (gala_set_kmh) */
        const val MAX_KMH = 300

        /** ms between two `set system.kmh`: once a second, but at most half the timeout of the GALA block
         *  (Sets 3, 0.1 s; 0 = 3 s), not below 200 ms */
        fun interval(timeoutDs: Int): Long = ((if (timeoutDs <= 0) 30 else timeoutDs) * 100L / 2).coerceIn(200, 1000)

        /** the timeout (Sets 3, 0.1 s) of the GALA block that acts (type 110, the first one that is on, as in
         *  the firmware), if it takes the speed from the command (Flags 2 = 0); null = nobody listens */
        fun galaTimeout(blocks: List<Modc>): Int? =
            blocks.sortedBy { it.n }.firstOrNull { it.enable != 0 && it.type == GALA_TYPE }
                ?.takeIf { byteOf(it.flags, 1) == 0 }?.let { byteOf(it.sets, 2) }

        const val GALA_TYPE = 110

        /** byte i (0 = first) of a 4-byte field as the firmware prints it ("1E0C0000", first byte first) */
        fun byteOf(hex: String, i: Int): Int {
            val s = hex.trim().padStart(8, '0')
            return s.substring(2 * i, 2 * i + 2).toIntOrNull(16) ?: 0
        }
    }
}
