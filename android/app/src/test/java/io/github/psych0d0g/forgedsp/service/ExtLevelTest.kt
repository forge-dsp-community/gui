package io.github.psych0d0g.forgedsp.service

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** External level controls (#50): offset bounds, the top of the output, sync, collecting steps, the intent. */
class ExtLevelTest {
    private val sc = OutScale(0, 255, 223, 0.5)
    private val cfg = ExtLevelConfig()

    @Test fun scaleParse() {
        assertEquals(OutScale(0, 235, 223, 0.5), OutScale.parse("[0,235,223,0.5,-111.5,8]"))
        assertNull(OutScale.parse("[0,300,223,0.5]"))
        assertNull(OutScale.parse(null))
    }

    @Test fun boundsOfConfig() {
        // base -10 dB: -20 .. +3 dB = -40 .. +6 steps
        assertEquals(-40..6, ExtLevelMath.bounds(listOf(203, 203), cfg, sc))
    }

    @Test fun neverAboveTopOfOutput() {
        // top 235 = +6 dB, base +4 dB (231): only 4 steps (+2 dB) up, the higher output decides
        val top = OutScale(0, 235, 223, 0.5)
        assertEquals(4, ExtLevelMath.bounds(listOf(231, 225), cfg, top).last)
        assertEquals(4, ExtLevelMath.step(0, 3.0, ExtLevelMath.bounds(listOf(231, 225), cfg, top), top))
        assertEquals(listOf(235, 235), ExtLevelMath.apply(listOf(235, 240), 6, top))
        // base at the bottom: never below 0
        assertEquals(-10, ExtLevelMath.bounds(listOf(10, 50), cfg, sc).first)
    }

    @Test fun stepsInsideRange() {
        val b = ExtLevelMath.bounds(listOf(200, 200), cfg, sc)
        var off = 0
        repeat(10) { off = ExtLevelMath.step(off, 1.0, b, sc) }
        assertEquals(6, off)                       // +3 dB
        off = ExtLevelMath.step(off, -1.0, b, sc)  // down again at once, not after the surplus steps
        assertEquals(4, off)
        off = ExtLevelMath.step(off, -30.0, b, sc)
        assertEquals(-40, off)                     // -20 dB
    }

    @Test fun syncFirstAndKnown() {
        val (s1, w1) = ExtLevelMath.sync(listOf(200, 201), null, cfg, sc)
        assertEquals(ExtLevelState(listOf(7, 8), listOf(200, 201), 0), s1)
        assertTrue(w1.isEmpty())
        val st = ExtLevelState(listOf(7, 8), listOf(200, 201), 4)
        val (s2, w2) = ExtLevelMath.sync(listOf(204, 205), st, cfg, sc)
        assertEquals(st, s2)
        assertTrue(w2.isEmpty())
    }

    @Test fun syncRestoresOffsetOnBase() {
        val st = ExtLevelState(listOf(7, 8), listOf(200, 201), 4)
        val (s, w) = ExtLevelMath.sync(listOf(200, 201), st, cfg, sc)
        assertEquals(4, s.offset)
        assertEquals(mapOf(7 to 204, 8 to 205), w)
    }

    @Test fun syncRebasesOnOtherLevel() {
        val st = ExtLevelState(listOf(7, 8), listOf(200, 201), 4)
        val (s, w) = ExtLevelMath.sync(listOf(190, 191), st, cfg, sc)
        assertEquals(ExtLevelState(listOf(7, 8), listOf(190, 191), 0), s)
        assertTrue(w.isEmpty())
        // other outputs configured: their levels become the base
        val (s2, _) = ExtLevelMath.sync(listOf(180), st, cfg.copy(outputs = listOf(6)), sc)
        assertEquals(ExtLevelState(listOf(6), listOf(180), 0), s2)
    }

    @Test fun partialWriteDoesNotMoveTheTop() {
        // M8: base 200/201, offset 0, top +3 dB = +6 steps. A move to +6 is pending; the Forge confirms only
        // output 7. Again and again: the top must stay at base + 6, the base must not wander up.
        val base = listOf(200, 201)
        var st = ExtLevelState(listOf(7, 8), base, 0, pending = 6)
        var cur = listOf(206, 201)
        repeat(5) {
            val (s, w) = ExtLevelMath.sync(cur, st, cfg, sc)
            assertEquals(base, s.base)
            assertEquals(0, s.offset)
            assertNull(s.pending)
            assertEquals(mapOf(7 to 200), w)                   // back to the confirmed level
            val top = ExtLevelMath.bounds(s.base, cfg, sc).last
            assertEquals(6, top)
            // the next move to the top fails on output 8 again
            st = s.copy(pending = top)
            cur = listOf(base[0] + top, cur[1])
        }
        // the pending move arrived on every output: taken
        val (s, w) = ExtLevelMath.sync(listOf(206, 207), st, cfg, sc)
        assertEquals(ExtLevelState(listOf(7, 8), base, 6), s)
        assertTrue(w.isEmpty())
        // a level outside of what our writes can leave (GUI): new base as before
        assertEquals(listOf(215, 201), ExtLevelMath.sync(listOf(215, 201), st, cfg, sc).first.base)
        // pending survives the preferences
        assertEquals(st, ExtLevelState.fromJson(st.toJson()))
        assertNull(ExtLevelState.fromJson(ExtLevelState(listOf(7), listOf(1), 0).toJson())!!.pending)
    }

    @Test fun syncPullsOffsetIntoNewRange() {
        val st = ExtLevelState(listOf(7, 8), listOf(200, 200), 6)
        val (s, w) = ExtLevelMath.sync(listOf(206, 206), st, cfg.copy(maxDb = 1), sc)
        assertEquals(2, s.offset)
        assertEquals(mapOf(7 to 202, 8 to 202), w)
    }

    @Test fun coalescesFastTurn() {
        val c = StepCoalescer(quietMs = 250, maxMs = 1000)
        assertNull(c.dueAt())
        c.offer(0); c.offer(80); c.offer(160)
        assertEquals(410L, c.dueAt())
        assertFalse(c.due(400))
        assertTrue(c.due(410))
        c.clear()
        // a long turn: written at least every second
        for (t in 0L..1500L step 100) c.offer(t)
        assertEquals(1000L, c.dueAt())
    }

    @Test fun parsesIntent() {
        val a = LevelReceiver.ACTION_ADJUST
        assertEquals(LevelRequest.Move("sub", 2.0), LevelRequest.parse(a, "sub", 2, null, cfg))
        assertEquals(LevelRequest.Move("sub", -1.0), LevelRequest.parse(a, " SUB ", -1, 5, cfg))      // step_db wins
        assertEquals(LevelRequest.Move("sub", 1.5), LevelRequest.parse(a, "sub", null, 3, cfg.copy(stepDb = 0.5)))
        assertEquals(LevelRequest.Move("sub", 24.0), LevelRequest.parse(a, "sub", 100, null, cfg))
        assertTrue(LevelRequest.parse(a, "front", 1, null, cfg) is LevelRequest.Bad)
        assertTrue(LevelRequest.parse(a, "sub", null, null, cfg) is LevelRequest.Bad)
        assertTrue(LevelRequest.parse(a, "sub", 0, null, cfg) is LevelRequest.Bad)
        assertTrue(LevelRequest.parse("other", "sub", 1, null, cfg) is LevelRequest.Bad)
    }

    @Test fun configJson() {
        val c = ExtLevelConfig.fromJson(JSONObject("""{"outputs":[8,7,7,20],"stepDb":0.7,"minDb":-80,"maxDb":30}"""))
        assertEquals(ExtLevelConfig(listOf(7, 8), 0.5, -60, 12), c)
        assertEquals(cfg, ExtLevelConfig.fromJson(cfg.toJson()))
        assertEquals(cfg, Settings.fromJson(Settings().toJson()).extLevel)
        val st = ExtLevelState(listOf(7, 8), listOf(200, 201), -3)
        assertEquals(st, ExtLevelState.fromJson(st.toJson()))
    }
}
