package io.github.psych0d0g.forgedsp.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** gui#64: choice of the transport, what becomes of the GUI's lines through the host service. */
class HostTransportTest {
    @Test fun hostOnlyWhenResolvableAndGranted() {
        assertEquals(TransportKind.HOST, TransportChoice.choose(hostResolvable = true, permissionGranted = true))
        assertEquals(TransportKind.USB, TransportChoice.choose(hostResolvable = true, permissionGranted = false))
        assertEquals(TransportKind.USB, TransportChoice.choose(hostResolvable = false, permissionGranted = true))
        assertEquals(TransportKind.USB, TransportChoice.choose(hostResolvable = false, permissionGranted = false))
    }

    @Test fun rateIsNeverSent() {
        assertEquals(HostLines.Action.Drop, HostLines.classify("set.1 system.baud.usb=384"))
        assertEquals(HostLines.Action.Drop, HostLines.classify("  SET.1 system.baud.usb=32\r"))
        assertEquals(HostLines.Action.Drop, HostLines.classify("set.2 system.baud.usb=32"))
    }

    @Test fun bootGoesDirect() {
        assertEquals(HostLines.Action.Direct("set.1 system.boot=1"), HostLines.classify("set.1 system.boot=1\r\n"))
    }

    @Test fun emptyLinesAreSkipped() {
        assertEquals(HostLines.Action.Skip, HostLines.classify(""))
        assertEquals(HostLines.Action.Skip, HostLines.classify(" \r"))
    }

    @Test fun otherLinesGoToTheHost() {
        assertEquals(HostLines.Action.Forward("get.1 system.ping", HostLines.TIMEOUT_MS), HostLines.classify("get.1 system.ping\r\n"))
        assertEquals(HostLines.Action.Forward("set.1 event.65.value=200", HostLines.TIMEOUT_MS), HostLines.classify("set.1 event.65.value=200"))
        // reading the rate is fine, only setting it is the host's
        assertEquals(HostLines.Action.Forward("get.1 system.baud.usb", HostLines.TIMEOUT_MS), HostLines.classify("get.1 system.baud.usb"))
        // wildcards: many lines, longer
        assertEquals(HostLines.Action.Forward("get.1 modc.*", HostLines.TIMEOUT_WILD_MS), HostLines.classify("get.1 modc.*"))
    }

    @Test fun refusalLine() {
        assertEquals("!.1 system.foo nein", HostLines.refusal("set.1 system.foo=1", "nein"))
        assertEquals("!.2 gain.out nein", HostLines.refusal("get.2 gain.out", "nein"))
        val l = Line.parse(HostLines.refusal("set.1 system.foo=1", "refused"))!!
        assertTrue(l.isError)
        assertEquals("system.foo", l.register)
    }

    @Test fun hostStates() {
        assertEquals(ForgeService.Status.SEARCHING, HostLines.status(0))
        assertEquals(ForgeService.Status.CONNECTING, HostLines.status(1))
        assertEquals(ForgeService.Status.NO_ANSWER, HostLines.status(2))
        assertEquals(ForgeService.Status.ONLINE, HostLines.status(3))
        assertEquals(ForgeService.Status.SEARCHING, HostLines.status(42))
    }

    @Test fun splitterJoinsWrites() {
        val s = LineSplitter()
        assertEquals(emptyList<String>(), s.feed("get.1 sys".toByteArray()))
        assertEquals(listOf("get.1 system.ping"), s.feed("tem.ping\r\n\r\n".toByteArray()).filter { it.isNotEmpty() })
        assertEquals(listOf("a", "b"), s.feed("a\nb\r\n".toByteArray()).filter { it.isNotEmpty() })
    }

    // review H3: through the host service the app never publishes a volume mode other than OFF
    @Test fun hostForcesVolumeOff() {
        for (m in VolumeMode.values()) {
            val s = Settings(volumeMode = m, rangeDb = 50, autostart = false)
            val h = s.forTransport(host = true)
            assertEquals(VolumeMode.OFF, h.volumeMode)
            assertEquals(s.copy(volumeMode = VolumeMode.OFF), h)   // nothing else changes
            assertEquals(s, s.forTransport(host = false))
        }
    }

    // review H4: a failed bind is tried again, growing, capped; no fallback to USB
    @Test fun rebindBackoff() {
        assertEquals(1000L, HostLines.rebindDelayMs(0))
        assertEquals(2000L, HostLines.rebindDelayMs(1))
        assertEquals(16_000L, HostLines.rebindDelayMs(4))
        assertEquals(30_000L, HostLines.rebindDelayMs(5))
        assertEquals(30_000L, HostLines.rebindDelayMs(1000))
        assertEquals(1000L, HostLines.rebindDelayMs(-3))
    }
}
