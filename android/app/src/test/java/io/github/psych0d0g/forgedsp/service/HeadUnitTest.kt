package io.github.psych0d0g.forgedsp.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A ROM that serves the Forge itself (#60, #63), what other apps may set (#57), the settings (#73). */
class HeadUnitTest {
    private val off = Settings()
    private val mirror = Settings(volumeMode = VolumeMode.MIRROR)

    @Test fun romVolumeStates() {
        for (s in listOf("coupled", "taken", "waiting", " Coupled ")) assertTrue(s, HeadUnit.controlsVolume(s))
        for (s in listOf(null, "", "off", "app")) assertFalse("$s", HeadUnit.controlsVolume(s))
    }

    @Test fun modeGoesOffUnlessForced() {
        assertEquals(VolumeMode.OFF, mirror.forRom("coupled").volumeMode)
        assertEquals(mirror, mirror.forRom("app"))
        assertEquals(mirror, mirror.forRom(null))
        val forced = mirror.copy(forceVolume = true)
        assertEquals(forced, forced.forRom("coupled"))
        assertEquals(forced, Settings.fromJson(forced.toJson()))
        // switched off: the next mode is asked for again
        assertFalse(forced.copy(volumeMode = VolumeMode.OFF).forRom("coupled").forceVolume)
    }

    @Test fun portStaysWithTheRom() {
        assertTrue(HeadUnit.leavesPort(true, null, off))
        assertTrue(HeadUnit.leavesPort(false, "coupled", off))
        assertFalse(HeadUnit.leavesPort(false, null, off))
        // something the user switched on needs the port
        assertFalse(HeadUnit.leavesPort(true, "off", mirror))
        assertFalse(HeadUnit.leavesPort(true, null, off.copy(speedSource = SpeedSource.GPS)))
    }

    @Test fun masterByIntent() {
        fun p(v: Int?) = LevelRequest.parse(LevelReceiver.ACTION_ADJUST, "Master", null, null, ExtLevelConfig(), v)
        assertEquals(LevelRequest.Master(0), p(0))
        assertEquals(LevelRequest.Master(255), p(255))
        for (v in listOf(null, -1, 256)) assertTrue("$v", p(v) is LevelRequest.Bad)
    }

    @Test fun linesOfOtherApps() {
        for (l in listOf("get.1 system.boot", "get.1 *", "set.1 system.kmh=50", "set.1 preset.select=2", "set.1 mute.out.1=1", "set.1 event.65.value=100;3F"))
            assertTrue(l, CommandReceiver.allowed(l))
        for (l in listOf("set.1 system.boot=1", "set.1 sy.bo=1", "set.1 SYSTEM.reinit=1", "set.1 preset.erase=1", "set.1 pr.er=1", "set.1 preset.copy=1", "set.1 system2.boot=1", "set.1"))
            assertFalse(l, CommandReceiver.allowed(l))
    }

    @Test fun rangeOfAnUpdateStays() {
        assertEquals(25, Settings().rangeDb)
        // stored before: kept, no level changes
        assertEquals(60, Settings.fromJson("""{"volumeMode":"MIRROR","rangeDb":60}""").rangeDb)
        // the lowest step is about -22 dB on usual index ranges
        for (mx in listOf(15, 30)) assertEquals(-23.7, masterDb(VolumeControl.indexValue(1, mx, 25)), 0.6)
    }

    @Test fun limitOnlyDown() {
        assertEquals(-10, Settings.fromJson("""{"maxDb":-10}""").maxDb)
        assertEquals(0, Settings.fromJson("""{"maxDb":6}""").maxDb)
        assertEquals(0, Settings().maxDb)
    }
}
