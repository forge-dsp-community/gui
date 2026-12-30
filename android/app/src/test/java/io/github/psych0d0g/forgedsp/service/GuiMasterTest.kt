package io.github.psych0d0g.forgedsp.service

import com.hoho.android.usbserial.driver.UsbSerialPort
import io.github.psych0d0g.forgedsp.usb.UsbLink
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.lang.reflect.Proxy

/** #54: a volume key right after a change of the master in the GUI steps from the new master. */
class GuiMasterTest {
    /** the real service on a port with a Forge behind it that answers as the firmware: a set without its value */
    private class Rig(var master: Int, val answerSets: Boolean = true) {
        val svc = ForgeService()
        val written = mutableListOf<String>()
        private val onBytes = ForgeService::class.java.getDeclaredMethod("onBytes", ByteArray::class.java).apply { isAccessible = true }

        init {
            val port = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(UsbSerialPort::class.java)) { _, m, a ->
                if (m.name == "write") forge(String(a[0] as ByteArray, Charsets.ISO_8859_1).trim())
                null
            } as UsbSerialPort
            val link = UsbLink::class.java.declaredConstructors.first { it.parameterCount == 3 }.apply { isAccessible = true }
                .newInstance(port, { _: ByteArray -> }, { })
            set("link", link)
            set("status", ForgeService.Status.ONLINE)
            runBlocking { svc.readMaster() }
        }

        private fun set(name: String, v: Any) = ForgeService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(svc, v)
        fun answer(l: String) { onBytes.invoke(svc, (l + "\r\n").toByteArray(Charsets.ISO_8859_1)) }

        private fun forge(line: String) {
            written.add(line)
            val set = Regex("""^set\.1 event\.65\.value=(\d+)""").find(line)
            when {
                line == "get.1 modc.*" -> answer("<.1 modc.1=[1,16,00000000,65,0,0,0,00000000]")
                line == "get.1 event.65.value" -> answer("<.1 event.65.value=$master")
                line == "get.1 event.65.init" -> answer("<.1 event.65.init=171")
                set != null -> { master = set.groupValues[1].toInt(); if (answerSets) answer("*.1 event.65.value ok") }
            }
        }

        fun gui(line: String) = svc.guiWrite((line + "\r\n").toByteArray(Charsets.ISO_8859_1))
        /** the master one key up sets (MIRROR_FIXED) */
        fun keyUp() = VolumeControl.fixedStep(svc.masterValue!!, 1, 1.0, 60)
    }

    @Test fun keyAfterGuiChangeStepsFromTheNewMaster() {
        val r = Rig(masterValue(-20.0))
        assertEquals(masterValue(-20.0), r.svc.masterValue)
        r.gui("set.1 event.65.value=${masterValue(-50.0)}")
        assertEquals(masterValue(-50.0), r.master)
        // before: -19 dB, 31 dB louder than the Forge was
        assertEquals(masterValue(-49.0), r.keyUp())
    }

    @Test fun lineOfAnotherAppCountsAsWell() {
        val r = Rig(masterValue(-20.0))
        runBlocking { r.svc.request("set.1 event.65.value=155;3F", fromOutside = true) }
        assertEquals(155, r.svc.masterValue)
    }

    @Test fun onlyConfirmedMasterWritesCount() {
        val r = Rig(200, answerSets = false)
        r.gui("set.1 event.65.value=100")
        assertEquals(200, r.svc.masterValue)
        r.answer("!.1 event.65.value error")
        assertEquals(200, r.svc.masterValue)
        r.gui("set.1 event.66.value=90")
        r.answer("*.1 event.66.value ok")
        assertEquals(200, r.svc.masterValue)
    }

    @Test fun confirmationsInTheOrderOfTheWrites() {
        var t = 0L
        val w = SetWrites<Any> { t }
        val ok = Line.parse("*.1 event.65.value ok")!!
        // the value a confirmation gives the master if the line was not the service's own
        fun SetWrites<Any>.confirmed(l: Line) = answered(l)?.takeIf { !it.own && l.device == 1 }?.value
        w.sent("set.1 event.65.value=120\r\n", own = false)
        w.sent("set.1 event.65.value=122\r\n", own = true)
        w.sent("set.1 event.65.value=100\r\nset.2 event.65.value=255\r\n", own = false)
        assertNull(w.confirmed(Line.parse("*.2 event.65.value ok")!!))
        assertEquals(120, w.confirmed(ok))
        assertNull(w.confirmed(ok))          // the service's own
        assertEquals(100, w.confirmed(ok))
        assertNull(w.confirmed(ok))
        // an answer that never came: the next confirmation is not taken for it
        w.sent("set.1 event.65.value=250\r\n", own = false)
        t = SetWrites.KEEP_MS + 1
        w.sent("set.1 event.65.value=80\r\n", own = false)
        assertEquals(80, w.confirmed(ok))
    }
}
