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

    // #76: master -20 -> -50 dB in the GUI, Android's index still at 20 of 30; before, a key up set -18 dB
    @Test fun keyAfterAGuiChangeStepsFromTheMaster() {
        assertEquals(masterValue(-18.0), VolumeControl.indexValue(21, mx, range))
        assertEquals(6, VolumeControl.rebase(21, 20, masterValue(-50.0), mx, range))
        assertEquals(4, VolumeControl.rebase(19, 20, masterValue(-50.0), mx, range))
        // the master turned up in the GUI: no drop to the old index
        assertEquals(26, VolumeControl.rebase(11, 10, masterValue(-10.0), mx, range))
        // the slider dragged: never beyond where it was dragged to
        assertEquals(25, VolumeControl.rebase(25, 5, masterValue(-30.0), mx, range))
        assertEquals(4, VolumeControl.rebase(5, 20, masterValue(-50.0), mx, range))
        assertEquals(0, VolumeControl.rebase(0, 20, masterValue(-50.0), mx, range))
        assertEquals(1, VolumeControl.rebase(21, 20, 0, mx, range))
    }

    @Test fun rebaseMovesInTheDirectionOfTheKeyAndNeverFar() {
        for (range in listOf(20, 25, 60, 100)) for (mx in listOf(15, 30)) for (m in 1..255) for (was in 1 until mx) {
            if (masterDb(m) <= -range) continue
            val up = VolumeControl.indexValue(VolumeControl.rebase(was + 1, was, m, mx, range), mx, range)
            val down = VolumeControl.indexValue(VolumeControl.rebase(was - 1, was, m, mx, range), mx, range)
            val step = 2.0 * range / mx
            assertTrue("range=$range mx=$mx m=$m was=$was up=$up", up >= m && up - m <= 1.5 * step + 2)
            assertTrue("range=$range mx=$mx m=$m was=$was down=$down", down <= m && (down == 0 || m - down <= 1.5 * step + 2))
        }
    }

    // #94: the GUI at -50 dB with the default range of 25 dB: a key up muted (MIRROR_FIXED) or jumped to -23 dB
    @Test fun keyUpBelowTheRangeIsOneStep() {
        val m = masterValue(-50.0)
        assertEquals(masterValue(-49.0), VolumeControl.fixedStep(m, 1, 1.0, 25))
        assertEquals(0, VolumeControl.fixedStep(m, -1, 1.0, 25))
        assertEquals(masterValue(-24.0), VolumeControl.fixedStep(0, 1, 1.0, 25))
        assertEquals(masterValue(-49.0), VolumeControl.belowRange(2, 1, m, 25, 25))
        assertEquals(masterValue(-47.0), VolumeControl.belowRange(4, 1, m, 25, 25))
        assertEquals(null, VolumeControl.belowRange(0, 1, m, 25, 25))
        assertEquals(null, VolumeControl.belowRange(10, 1, m, 25, 25))
        assertEquals(null, VolumeControl.belowRange(2, 1, masterValue(-25.0), 25, 25))
        assertEquals(null, VolumeControl.belowRange(1, 0, 0, 25, 25))
    }
}
