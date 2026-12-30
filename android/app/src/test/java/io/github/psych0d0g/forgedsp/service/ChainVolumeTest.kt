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

/** The master of a second Forge in the RS485 chain follows the volume keys (gui#30); the real service, two simulated Forges. */
class ChainVolumeTest {
    /** second: the modc line of device 2 without its prefix, null = there is no second Forge */
    private class Rig(@Volatile var second: String? = "1,16,00000000,81,0,0,0,00000000") {
        val svc = ForgeService()
        val tx = CopyOnWriteArrayList<String>()
        val gui = CopyOnWriteArrayList<String>()
        /** device 2 answers no set (it loads a preset) */
        @Volatile var deaf = 0
        private val onBytes = ForgeService::class.java.getDeclaredMethod("onBytes", ByteArray::class.java).apply { isAccessible = true }

        init {
            val port = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(UsbSerialPort::class.java)) { _, m, a ->
                if (m.name == "write") String(a[0] as ByteArray, Charsets.ISO_8859_1).split("\r\n").filter { it.isNotEmpty() }.forEach { forge(it) }
                null
            } as UsbSerialPort
            val link = UsbLink::class.java.declaredConstructors.first { it.parameterCount == 3 }.apply { isAccessible = true }
                .newInstance(port, { _: ByteArray -> }, { })
            set("link", link)
            set("status", ForgeService.Status.ONLINE)
            set("gui", { b: ByteArray -> gui.addAll(String(b, Charsets.ISO_8859_1).split("\r\n", "\n").filter { it.isNotEmpty() }); Unit })
            runBlocking { svc.readMaster(); svc.readChain() }
        }
        fun set(name: String, v: Any) = ForgeService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(svc, v)
        fun answer(l: String) { onBytes.invoke(svc, (l + "\r\n").toByteArray(Charsets.ISO_8859_1)) }

        private fun forge(line: String) {
            tx.add(line)
            val n = line.substringAfter('.').substringBefore(' ').toInt()
            val two = second
            if (n > 2 || n == 2 && two == null) return
            val ev = if (n == 1) 65 else 81
            val reg = line.substringAfter(' ')
            when {
                reg == "system.ping" -> answer("<.$n system.ping=\"pong\"")
                reg == "modc.*" -> answer("<.$n modc.1=[${if (n == 1) "1,16,00000000,65,0,0,0,00000000" else two}]")
                reg == "event.$ev.value" -> answer("<.$n event.$ev.value=100")
                reg == "event.65.init" -> answer("<.1 event.65.init=171")
                line.startsWith("set") -> if (n == 2 && deaf > 0) deaf-- else answer("*.$n ${reg.substringBefore('=')} ok")
            }
        }
        fun sets(n: Int) = tx.filter { it.startsWith("set.$n ") }
        fun until(ms: Long = 4000, ok: () -> Boolean): Boolean {
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end) { if (ok()) return true; Thread.sleep(5) }
            return ok()
        }
    }

    @Test fun aKeySetsBothWithTheirOwnEvents() {
        val r = Rig()
        r.svc.setMaster(104)
        assertTrue(r.until { r.svc.masterValue == 104 && r.svc.chainAt(104) })
        assertEquals("set.1 event.65.value=104", r.sets(1).last())
        assertEquals("set.2 event.81.value=104", r.sets(2).last())
        assertTrue("answers of the service stay away from the GUI: ${r.gui}", r.gui.isEmpty())
    }

    @Test fun aSilentSecondForgeDoesNotHoldUpTheFirst() {
        val r = Rig()
        r.deaf = 1
        val from = System.currentTimeMillis()
        for (v in 102..112 step 2) { r.svc.setMaster(v); Thread.sleep(50) }
        assertTrue(r.until { r.svc.masterValue == 112 })
        assertTrue("first after ${System.currentTimeMillis() - from} ms", System.currentTimeMillis() - from < 700)
        // the latest value reaches it once it answers again
        assertTrue(r.until { r.svc.chainAt(112) })
    }

    @Test fun theLastValueIsTriedAgain() {
        val r = Rig()
        r.deaf = 2
        r.svc.setMaster(104)
        assertTrue(r.until { r.svc.chainAt(104) })
        assertEquals(3, r.sets(2).size)
    }

    @Test fun withoutASecondForgeNothingGoesToIt() {
        val r = Rig(second = null)
        assertTrue(r.svc.chainFollows())
        r.svc.setMaster(104)
        assertTrue(r.until { r.svc.masterValue == 104 })
        assertTrue(r.svc.chainAt(104))
        assertTrue(r.sets(2).isEmpty())
    }

    @Test fun aSecondForgeWithoutVolumeBlockCannotFollow() {
        val r = Rig(second = "1,3,00000000,65,0,0,0,00000000")
        assertFalse(r.svc.chainFollows())
        r.svc.setMaster(104)
        assertTrue(r.until { r.svc.masterValue == 104 })
        assertTrue(r.sets(2).isEmpty())
    }

    @Test fun oneSwitchedOnLaterIsFoundWhenTheGuiTalksToIt() {
        val r = Rig(second = null)
        r.second = "1,16,00000000,81,0,0,0,00000000"
        r.svc.guiWrite("get.2 system.uptime\r\n".toByteArray())
        r.answer("<.2 system.uptime=\"3 s\"")
        assertTrue("the GUI's answer stays its own", r.gui.any { it.startsWith("<.2 system.uptime") })
        assertTrue(r.until { r.svc.setMaster(106); Thread.sleep(50); r.sets(2).isNotEmpty() })
    }

    @Test fun theUptimeOfOneForgeIsNotARestartOfTheOther() {
        val r = Rig()
        val from = r.tx.size
        for (i in 0..3) { r.answer("<.1 system.uptime=\"${900 + i} s\""); r.answer("<.2 system.uptime=\"${20 + i} s\"") }
        Thread.sleep(200)
        assertEquals(from, r.tx.size)
    }
}
