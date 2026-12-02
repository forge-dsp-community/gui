package io.github.psych0d0g.forgedsp.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** MIRROR / MIRROR_FIXED: never louder at a sync, steps from the master the Forge has. */
class VolumeModesTest {
    private val range = 60
    private val mx = 30

    @Test fun mirrorSyncHighIndexFollowsTheMaster() {
        // Android at 29/30 (left by MIRROR_FIXED), master at the start value -42 dB (171):
        // before, the master went to -2 dB; now Android's index goes down to the master
        val (v, idx) = VolumeControl.mirrorSync(29, mx, 171, range)
        assertEquals(171, v)
        assertEquals(9, idx)
        assertTrue(VolumeControl.indexValue(idx!!, mx, range) <= 171)
    }

    @Test fun mirrorSyncLowIndexSetsTheMaster() {
        val (v, idx) = VolumeControl.mirrorSync(5, mx, 171, range)
        assertNull(idx)
        assertEquals(VolumeControl.indexValue(5, mx, range), v)
        assertTrue(v <= 171)
    }

    @Test fun mirrorSyncNeverLouder() {
        for (m in listOf(0, 1, 100, 171, 200, 254, 255)) for (i in 0..mx) {
            val (v, idx) = VolumeControl.mirrorSync(i, mx, m, range)
            assertTrue("i=$i m=$m -> $v", v <= m)
            if (idx != null) assertTrue("i=$i m=$m idx=$idx", VolumeControl.indexValue(idx, mx, range) <= m)
        }
    }

    @Test fun fixedStepFromTheMaster() {
        assertEquals(masterValue(-41.0), VolumeControl.fixedStep(171, 1, 1.0, range))
        assertEquals(masterValue(-43.0), VolumeControl.fixedStep(171, -1, 1.0, range))
        // top stays the top, bottom mutes, muted steps up from -rangeDb
        assertEquals(255, VolumeControl.fixedStep(255, 3, 1.0, range))
        assertEquals(0, VolumeControl.fixedStep(masterValue(-59.5), -1, 1.0, range))
        assertEquals(masterValue(-59.0), VolumeControl.fixedStep(0, 1, 1.0, range))
    }
}
