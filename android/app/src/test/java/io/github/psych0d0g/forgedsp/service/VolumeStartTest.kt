package io.github.psych0d0g.forgedsp.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** absolute volume (#31): the start value of the master, never louder at a switch by the user (H5). */
class VolumeStartTest {
    private val range = 60
    private val mx = 15

    /** effective level in dB: Android's attenuation x master (absolute: Android at 0 dB) */
    private fun level(master: Int, attDb: Double) = masterDb(master) + attDb

    @Test fun switchOnTheStartValueNeverGetsLouder() {
        // master unchanged on the start value of the Forge (-10 dB), Android attenuates by 25 dB
        val init = masterValue(-10.0)
        val v = VolumeControl.startValue(init, null, init, switched = true, i = 8, mx = mx, rangeDb = range) { -25f }
        assertEquals(masterValue(-35.0), v)
        assertTrue(level(v, 0.0) <= level(init, -25.0))
        // the same at -42 dB (171): -67 dB is below the range of 60 dB, muted
        assertEquals(0, VolumeControl.startValue(171, null, 171, switched = true, i = 8, mx = mx, rangeDb = range) { -25f })
    }

    @Test fun switchNeverLouderInAnyCase() {
        for (m in listOf(0, 1, 100, 171, 200, 235, 255)) for (att in listOf(0f, -3f, -25f, -80f, Float.NEGATIVE_INFINITY)) {
            val v = VolumeControl.startValue(m, m, m, switched = true, i = 15, mx = mx, rangeDb = range) { att }
            assertTrue("m=$m att=$att -> $v", v <= m)
            if (v != 0) assertTrue(level(v, 0.0) <= level(m, att.toDouble()) + 0.25)
        }
        // attenuation unknown: muted, not full level
        assertEquals(0, VolumeControl.startValue(235, null, 235, switched = true, i = 10, mx = mx, rangeDb = range) { null })
    }

    @Test fun connectKeepsTheStartCases() {
        // the Forge just started with its own start value: that value (Android goes to full level)
        assertEquals(171, VolumeControl.startValue(171, null, 171, switched = false, i = 8, mx = mx, rangeDb = range) { -25f })
        // reconnect to the master of the last absolute session
        assertEquals(200, VolumeControl.startValue(200, 200, 171, switched = false, i = 8, mx = mx, rangeDb = range) { -25f })
        // start value at -127 dB: Android's index, at most 30 % of the range
        assertEquals(VolumeControl.indexValue(5, mx, range), VolumeControl.startValue(1, null, 1, switched = false, i = 12, mx = mx, rangeDb = range) { 0f })
        // other master on connect: never louder either
        assertEquals(masterValue(-30.0), VolumeControl.startValue(masterValue(-20.0), null, 171, switched = false, i = 8, mx = mx, rangeDb = range) { -10f })
    }
}
