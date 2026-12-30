package io.github.psych0d0g.forgedsp.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** GALA speed from GPS (#49): valid fixes, smoothing, loss of the fix, send interval, GALA block. */
class SpeedFilterTest {
    @Test fun noFixNoSpeed() {
        val f = SpeedFilter()
        assertNull(f.kmh(0))
        assertFalse(f.offer(null, null, 0, 0))          // no speed in the fix
        assertFalse(f.offer(20f, null, 5000, 1000))     // too old
        assertFalse(f.offer(20f, 8f, 0, 1000))          // too inaccurate
        assertNull(f.kmh(1000))
    }

    @Test fun smoothsAndConverts() {
        val f = SpeedFilter()
        assertFalse(f.offer(20f, 0.5f, 100, 1000))      // 72 km/h: first fix, waits for a second one
        assertNull(f.kmh(1000))
        assertTrue(f.offer(20f, null, 100, 2000))       // agrees: taken
        assertEquals(72, f.kmh(2000))
        f.offer(25f, null, 100, 3000)                   // 90 km/h, halfway
        assertEquals(81, f.kmh(3000))
        f.offer(25f, null, 100, 4000)
        assertEquals(86, f.kmh(4000))
    }

    @Test fun standstillIsZeroAndLimit() {
        val f = SpeedFilter()
        f.offer(0.6f, null, 0, 0)                       // 2.2 km/h: GPS wanders
        f.offer(0.6f, null, 0, 1000)
        assertEquals(0, f.kmh(1000))
        val g = SpeedFilter(maxRiseKmhPerS = 1000.0)
        g.offer(200f, null, 0, 0)
        g.offer(200f, null, 0, 1000)
        assertEquals(SpeedFilter.MAX_KMH, g.kmh(1000))
    }

    @Test fun lossOfFixStopsTheSpeed() {
        val f = SpeedFilter()
        f.offer(20f, null, 0, 0)
        f.offer(20f, null, 0, 1000)
        assertEquals(72, f.kmh(3000))
        assertNull(f.kmh(4000))                         // 3 s without a fix: nothing to send
        // a new fix after the gap starts fresh, without the old value, once a second one agrees
        f.offer(10f, null, 0, 10_000)
        assertNull(f.kmh(10_000))
        f.offer(10.5f, null, 0, 11_000)
        assertEquals(38, f.kmh(11_000))
    }

    @Test fun outlierAfterAGapIsNotTaken() {
        // M9: tunnel exit / cold start, no accuracy given: a first fix of 180 km/h, then the real 50 km/h
        val f = SpeedFilter()
        f.offer(50f, null, 0, 0)
        assertNull(f.kmh(0))                            // a single fix after a gap counts for nothing
        f.offer(13.9f, null, 0, 1000)                   // 50 km/h: does not agree, the new candidate
        assertNull(f.kmh(1000))
        f.offer(14f, null, 0, 2000)                     // agrees: 50 km/h, not the outlier
        assertEquals(50, f.kmh(2000))
        // an outlier while driving: the rise is limited (15 km/h per second), falling is not
        f.offer(50f, null, 0, 3000)
        assertEquals(65, f.kmh(3000))
        f.offer(14f, null, 0, 4000)
        assertTrue(f.kmh(4000)!! < 65)
        f.offer(0f, null, 0, 5000)
        f.offer(0f, null, 0, 6000)
        f.offer(0f, null, 0, 7000)
        f.offer(0f, null, 0, 8000)
        f.offer(0f, null, 0, 9000)
        assertEquals(0, f.kmh(9000))
        // reset() is a gap as well
        f.reset()
        f.offer(30f, null, 0, 10_000)
        assertNull(f.kmh(10_000))
    }

    @Test fun intervalBelowTheTimeout() {
        assertEquals(1000, SpeedFilter.interval(0))      // default 3 s
        assertEquals(1000, SpeedFilter.interval(30))
        assertEquals(750, SpeedFilter.interval(15))
        assertEquals(200, SpeedFilter.interval(2))
    }

    @Test fun galaBlockOnTheCommandSource() {
        val cmd = Modc(10, 1, 110, listOf(10, 20, 0, 0), flags = "0F001E0C", sets = "00001400")
        val pulse = Modc(5, 1, 110, listOf(10, 0, 0, 0), flags = "0F011E0C", sets = "00000000")
        val off = Modc(3, 0, 110, listOf(10, 0, 0, 0), flags = "0F001E0C", sets = "00000000")
        assertEquals(20, SpeedFilter.galaTimeout(listOf(cmd)))
        assertEquals(20, SpeedFilter.galaTimeout(listOf(off, cmd)))
        assertNull(SpeedFilter.galaTimeout(listOf(cmd, pulse)))   // the first block (5) takes pulses
        assertNull(SpeedFilter.galaTimeout(emptyList()))
        assertEquals(0, SpeedFilter.byteOf("1E0C", 0))            // printed without leading zeros
        assertEquals(0x0C, SpeedFilter.byteOf("1E0C", 3))
    }

    @Test fun modcLineCarriesFlagsAndSets() {
        val m = Line.modc(Line.parse("<.1 modc.10=[1,110,0F001E0C,10,20,0,0,00001400]")!!)!!
        assertEquals("0F001E0C", m.flags)
        assertEquals(20, SpeedFilter.galaTimeout(listOf(m)))
    }

    @Test fun settingsKeepTheSource() {
        val s = Settings.fromJson("""{"speedSource":"GPS"}""")
        assertEquals(SpeedSource.GPS, s.speedSource)
        assertEquals(SpeedSource.OFF, Settings.fromJson("""{"speedSource":"NONSENSE"}""").speedSource)
        assertEquals(SpeedSource.GPS, Settings.fromJson(s.toJson()).speedSource)
    }
}
