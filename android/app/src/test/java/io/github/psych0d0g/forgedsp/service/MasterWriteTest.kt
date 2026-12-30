package io.github.psych0d0g.forgedsp.service

import com.hoho.android.usbserial.driver.UsbSerialPort
import io.github.psych0d0g.forgedsp.usb.UsbLink
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The real service on a simulated Forge: master writes while the knob turns (#61, #57), whose answer is
 *  whose (#58), the port gone in the handshake (#62). */
class MasterWriteTest {
    private class Rig(@Volatile var master: Int, @Volatile var delayMs: Long = 0, status: ForgeService.Status = ForgeService.Status.ONLINE,
                      onBaud: () -> Unit = {}) {
        val svc = ForgeService()
        /** master writes as they reach the Forge: value and time */
        val sets = CopyOnWriteArrayList<Pair<Int, Long>>()
        val gui = CopyOnWriteArrayList<String>()
        /** sets the Forge does not answer (and does not take) */
        @Volatile var lose = 0
        @Volatile var pings = 0
        /** answers late but in order, as behind a slow request */
        private val late = Executors.newSingleThreadScheduledExecutor { r -> Thread(r).apply { isDaemon = true } }
        private val onBytes = ForgeService::class.java.getDeclaredMethod("onBytes", ByteArray::class.java).apply { isAccessible = true }

        init {
            val port = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(UsbSerialPort::class.java)) { _, m, a ->
                when (m.name) {
                    "write" -> forge(String(a[0] as ByteArray, Charsets.ISO_8859_1))
                    "setParameters" -> onBaud()
                }
                null
            } as UsbSerialPort
            val gone = ForgeService::class.java.getDeclaredMethod("onGone").apply { isAccessible = true }
            val link = UsbLink::class.java.declaredConstructors.first { it.parameterCount == 3 }.apply { isAccessible = true }
                .newInstance(port, { _: ByteArray -> }, { gone.invoke(svc); Unit })
            set("link", link)
            set("status", status)
            set("gui", { b: ByteArray -> gui.addAll(String(b, Charsets.ISO_8859_1).split("\r\n", "\n").filter { it.isNotEmpty() }); Unit })
            if (status == ForgeService.Status.ONLINE) { val d = delayMs; delayMs = 0; runBlocking { svc.readMaster() }; delayMs = d }
        }

        fun get(name: String): Any? = ForgeService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(svc)
        fun set(name: String, v: Any) = ForgeService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(svc, v)
        fun answer(l: String) {
            val send = Runnable { onBytes.invoke(svc, (l + "\r\n").toByteArray(Charsets.ISO_8859_1)) }
            if (delayMs == 0L) send.run() else late.schedule(send, delayMs, TimeUnit.MILLISECONDS)
        }

        private fun forge(text: String) = text.split("\r\n").filter { it.isNotEmpty() }.forEach { line ->
            val set = Regex("""^set\.1 event\.65\.value=(\d+)""").find(line)
            when {
                line == "get.1 system.ping" -> pings++
                line == "get.1 modc.*" -> answer("<.1 modc.1=[1,16,00000000,65,0,0,0,00000000]")
                line == "get.1 event.65.value" -> answer("<.1 event.65.value=$master")
                line == "get.1 event.65.init" -> answer("<.1 event.65.init=171")
                set != null -> {
                    val v = set.groupValues[1].toInt()
                    sets.add(v to System.currentTimeMillis())
                    if (lose > 0) lose-- else { master = v; answer("*.1 event.65.value ok") }
                }
            }
        }

        fun guiLine(l: String) = svc.guiWrite((l + "\r\n").toByteArray(Charsets.ISO_8859_1))
        fun until(ms: Long = 3000, ok: () -> Boolean): Boolean {
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end) { if (ok()) return true; Thread.sleep(5) }
            return ok()
        }
    }

    @Test fun everyDetentGoesOutWhileTheKnobTurns() {
        // answers 300 ms late, detents every 100 ms; before, the next value waited for the answer
        val r = Rig(100, delayMs = 300)
        val at = mutableListOf<Long>()
        for (v in 102..112 step 2) { at.add(System.currentTimeMillis()); r.svc.setMaster(v); Thread.sleep(100) }
        assertTrue(r.until { r.svc.masterValue == 112 })
        // at most MASTER_OPEN on their way: with 300 ms that is just every detent
        val seen = r.sets.map { it.first }
        assertTrue("$seen", seen.size >= 5 && seen.last() == 112)
        assertTrue("first steps at once", seen.take(3) == listOf(102, 104, 106))
        for (n in 0..2) assertTrue("step $n after ${r.sets[n].second - at[n]} ms", r.sets[n].second - at[n] < 100)
    }

    @Test fun theProbeForABootloaderDoesNotKeepTheServiceQuiet() {
        // #95: the GUI asks for a bootloader when it connects; the first firmware line ends the silence
        val r = Rig(150)
        r.svc.guiWriteRaw(byteArrayOf(0x1b, 0x01, 0x00, 0x01, 0x0e, 0x01, 0x14))
        assertTrue(r.svc.quiet)
        r.answer("<.1 system.ping=\"pong\"")
        assertFalse(r.svc.quiet)
        r.svc.setMaster(152)
        assertTrue(r.until { r.master == 152 && r.svc.masterValue == 152 })
    }

    @Test fun aForgeThatAnswersTheGuiAgainIsConnectedAgain() {
        // restarted, not up yet when the service looked for it
        val r = Rig(150, status = ForgeService.Status.NO_ANSWER)
        r.answer("!.1 system.uptime error")
        Thread.sleep(50)
        assertEquals(0, r.pings)
        r.answer("<.1 system.uptime=12")
        assertTrue(r.until { r.pings > 0 })
        assertEquals(ForgeService.Status.CONNECTING, r.svc.status)
    }

    @Test fun unpluggedWhileTheGuiLooksForABootloader() {
        val probe = byteArrayOf(0x1b, 0x01, 0x00, 0x01, 0x0e, 0x01, 0x14)
        fun gone(r: Rig) = ForgeService::class.java.getDeclaredMethod("onGone").apply { isAccessible = true }.invoke(r.svc)
        val r = Rig(150)
        r.svc.guiWriteRaw(probe)
        gone(r)
        assertFalse(r.svc.quiet)
        // a bootloader answered, or an update runs: the GUI goes on with it on the next connection
        val b = Rig(150)
        b.svc.guiWriteRaw(probe)
        b.answer("\u0003\u0014")
        gone(b)
        assertTrue(b.svc.quiet)
        val u = Rig(150)
        u.guiLine("set.1 system.boot=1")
        gone(u)
        assertTrue(u.svc.quiet)
    }

    @Test fun anUpdateKeepsTheServiceQuiet() {
        val r = Rig(150)
        r.guiLine("set.1 system.boot=1")
        assertTrue(r.svc.quiet)
        r.answer("*.1 system.boot ok")
        assertTrue("the last line before the bootloader", r.svc.quiet)
        r.svc.guiWriteRaw(byteArrayOf(0x1b, 0x01, 0x00, 0x01, 0x0e, 0x01, 0x14))
        r.answer("<.1 system.ping=\"pong\"")
        assertTrue(r.svc.quiet)
    }

    @Test fun theLastValueAlwaysArrives() {
        val r = Rig(150)
        repeat(40) { n ->
            // around the end of the writing job
            r.svc.setMaster(140 + n % 7); Thread.sleep((n * 7 % 90).toLong()); r.svc.setMaster(141 + n % 5)
            assertTrue("round $n", r.until(1000) { r.master == 141 + n % 5 && r.svc.masterValue == r.master })
        }
    }

    @Test fun unconfirmedValueGoesOutOnceMore() {
        val r = Rig(150)
        r.lose = 1
        r.svc.setMaster(148)
        assertTrue(r.until { r.svc.masterValue == 148 })
        assertEquals(listOf(148, 148), r.sets.map { it.first })
        // never answered: twice, then the master stays what the Forge confirmed last
        r.lose = 9
        r.svc.setMaster(120)
        assertTrue(r.until { r.get("masterJob") == null })
        assertEquals(listOf(148, 148, 120, 120), r.sets.map { it.first })
        assertEquals(148, r.svc.masterValue)
        assertEquals(148, r.svc.masterGoal)
    }

    @Test fun jumpUpIsARampAndATurnBackEndsIt() {
        val r = Rig(masterValue(-40.0))
        r.svc.setMaster(255)
        assertEquals(255, r.svc.masterGoal)
        assertTrue(r.until { r.sets.size >= 4 })
        r.svc.setMaster(masterValue(-45.0))
        assertTrue(r.until { r.master == masterValue(-45.0) && r.get("masterJob") == null })
        val v = r.sets.map { it.first }
        assertTrue("$v", v.dropLast(1).zipWithNext().all { (a, b) -> b - a <= 12 } && v.max() < 230)
        // all the way
        r.svc.setMaster(255)
        assertTrue(r.until { r.master == 255 })
    }

    @Test fun guiEndsARamp() {
        val r = Rig(masterValue(-50.0))
        r.svc.setMaster(255)
        assertTrue(r.until { r.sets.size >= 3 })
        r.guiLine("set.1 event.65.value=${masterValue(-55.0)}")
        assertTrue(r.until { r.get("masterJob") == null })
        assertTrue("${r.sets}", r.sets.takeLast(2).any { it.first == masterValue(-55.0) } && r.master < masterValue(-35.0))
    }

    @Test fun masterSteps() {
        assertEquals(100, ForgeService.masterStep(200, 100))
        assertEquals(212, ForgeService.masterStep(200, 212))
        assertEquals(206, ForgeService.masterStep(200, 255))
        // from muted: below -60 dB at once
        assertEquals(141, ForgeService.masterStep(0, 255))
        assertEquals(120, ForgeService.masterStep(0, 120))
    }

    @Test fun guiGetsItsOwnConfirmation() {
        // #58: the service took the confirmation of the GUI's write as its own
        val r = Rig(150, delayMs = 100)
        r.guiLine("set.1 event.65.value=149")
        r.svc.setMaster(147)
        assertTrue(r.until { r.svc.masterValue == 147 })
        assertEquals(listOf("*.1 event.65.value ok"), r.gui.toList())
        assertEquals(1, r.sets.count { it.first == 147 })
    }

    @Test fun anotherDeviceOfTheChainHasItsOwnMaster() {
        val r = Rig(150)
        r.guiLine("set.2 event.65.value=255")
        r.answer("*.2 event.65.value ok")
        r.answer("<.2 event.65.value=255")
        assertEquals(150, r.svc.masterValue)
    }

    @Test fun lateAnswerIsNotTheNextOnes() {
        var t = 0L
        val w = SetWrites<String> { t }
        val ok = Line.parse("*.1 gain.out.1 ok")!!
        w.sent("set.1 gain.out.1=5\r\n", true, listOf("a"))
        t = 2000
        w.sent("set.1 gain.out.1=6\r\nset.1 mute.out.1=1", true, listOf("b", "c"))
        assertEquals("a", w.answered(ok)!!.waiter)   // still waiting: not too old
        w.gaveUp("b")
        assertEquals("b", w.answered(ok)!!.waiter)
        assertEquals("c", w.answered(Line.parse("!.1 mute.out.1 error")!!)!!.waiter)
        assertEquals(null, w.answered(ok))
    }

    @Test fun oldPollDoesNotPullTheMasterBack() {
        val r = Rig(150, delayMs = 150)
        r.svc.setMaster(156)
        assertTrue(r.until { r.sets.size == 1 })
        ForgeService::class.java.getDeclaredMethod("onBytes", ByteArray::class.java).apply { isAccessible = true }
            .invoke(r.svc, "<.1 event.65.value=150\r\n".toByteArray())
        assertEquals(156, r.svc.masterGoal)
        assertTrue(r.until { r.svc.masterValue == 156 })
        assertEquals(listOf("<.1 event.65.value=150"), r.gui.toList())   // the GUI's own poll, passed on
    }

    @Test fun masterIsReadAgainAfterAPresetAndARestart() {
        val r = Rig(200)
        val restarts = ForgeService::class.java.getDeclaredMethod("restarts", Line::class.java).apply { isAccessible = true }
        for (l in listOf("#.1 preset.loaded=2", "#.1 system.boot=ok")) assertEquals(l, true, restarts.invoke(r.svc, Line.parse(l)!!))
        for (l in listOf("<.1 preset.loaded=2", "#.1 system.supply=1")) assertEquals(l, false, restarts.invoke(r.svc, Line.parse(l)!!))
        r.answer("<.1 system.uptime=[500,12]")
        r.master = 90
        r.answer("<.1 system.uptime=[505,12]")
        Thread.sleep(100)
        assertEquals(200, r.svc.masterValue)
        r.answer("<.1 system.uptime=[3,12]")
        assertTrue(r.until { r.svc.masterValue == 90 })
    }

    @Test fun portGoneInTheHandshake() {
        // #62: usb-serial-for-android works on the closed connection
        for (e in listOf(NullPointerException("controlTransfer"), java.io.IOException("failed"), IllegalStateException("closed"))) {
            val r = Rig(100, status = ForgeService.Status.CONNECTING) { throw e }
            val m = ForgeService::class.java.declaredMethods.first { it.name == "handshake" }.apply { isAccessible = true }
            runBlocking { kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { c -> m.invoke(r.svc, c) } }
            assertEquals(ForgeService.Status.SEARCHING, r.svc.status)
            assertEquals(null, r.get("link"))
            r.svc.setBaud(38400)   // the GUI, afterwards: nothing happens
        }
        assertFalse(HeadUnit.controlsVolume(null))
    }
}
