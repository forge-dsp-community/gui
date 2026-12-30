package io.github.psych0d0g.forgedsp.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import io.github.psych0d0g.forgedsp.R
import io.github.psych0d0g.forgedsp.ui.MainActivity
import io.github.psych0d0g.forgedsp.usb.UsbLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The connection to the Forge (#29), a foreground service: it holds the USB port with or without the
 * GUI, keeps the fast rate alive, lets the Android volume act on the Forge master ([VolumeControl])
 * and carries the lines of other apps ([CommandReceiver]). The GUI binds to it and gets every byte
 * from the Forge; its own requests and the service's are told apart by register (both match
 * answers strictly). During a firmware update (the GUI sent system.boot or raw bytes) the service
 * sends nothing.
 *
 * gui#64: on a head unit whose ROM has the Forge host service ([HostLink]) the service talks through it
 * instead of the USB port: lines go to IForgeHost.command, events come from its callback; the rate, the
 * handshake and the keepalive are the host's. The volume bridge ([VolumeControl]) and the external level
 * controls ([LevelControl]) are off there (the ROM does both). A firmware update releases the port of the
 * host ([startDirect]) and runs over USB directly as before; afterwards the host takes it back.
 */
class ForgeService : Service() {
    enum class Status { SEARCHING, NO_PERMISSION, CONNECTING, ONLINE, NO_ANSWER }

    inner class LocalBinder : Binder() { val service get() = this@ForgeService }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val binder = LocalBinder()
    @Volatile private var link: UsbLink? = null
    /** gui#64: the host service of the ROM; null = USB-serial (decided once, in onCreate) */
    var host: HostLink? = null
        private set
    val hostMode get() = host != null
    /** a firmware update over USB directly while the host released the port */
    @Volatile var direct = false
        private set
    private val viaHost get() = host != null && !direct
    @Volatile var status = Status.SEARCHING
        private set
    @Volatile var quiet = false
        private set
    /** the GUI: every received byte; null = not attached */
    @Volatile private var gui: ((ByteArray) -> Unit)? = null
    private var guiGone: (() -> Unit)? = null
    private val statusListeners = CopyOnWriteArrayList<(Status) -> Unit>()
    @Volatile var settings: Settings = Settings()
        private set
    private var volume: VolumeControl? = null
    /** external level controls (#50, [LevelReceiver]) */
    var level: LevelControl? = null
        private set
    /** events of the volume block that make the master, null = none */
    @Volatile var master: List<Int>? = null
        private set
    @Volatile var masterValue: Int? = null
        private set
    /** start value of the master event (event.N.init, the Forge sets the master to it when it starts); null = unknown */
    @Volatile var masterInit: Int? = null
        private set
    /** a Forge behind the first one in the RS485 chain (gui#30): the events of its master, null = it has no volume block */
    private class Far(val events: List<Int>?, @Volatile var value: Int?)
    /** the Forges behind the first, by device number; known until the USB is gone (one that restarts comes back) */
    private val chain = java.util.concurrent.ConcurrentHashMap<Int, Far>()
    /** a Forge answered there, but its blocks could not be read */
    @Volatile private var chainUnread = false
    private val chainLock = Mutex()
    @Volatile private var chainSeen = 0L
    private var lastLine = 0L
    private val connectLock = Mutex()
    private var keepalive: Job? = null

    // --- own requests: answers by register ------------------------------------------------------
    private class Waiter(val reg: String, val isSet: Boolean, val device: Int?) {
        val wild = reg.endsWith("*")
        val prefix = reg.removeSuffix("*")
        val lines = mutableListOf<Line>()
        val done = CompletableDeferred<Unit>()
        @Volatile var last = System.currentTimeMillis()
        /** #33: only the kind of answer this request gets: a get "<" (or "!"), a set "*" (or "!"); an event
         *  or the confirmation of a GUI write to the same register answered a get of another app before */
        fun takes(l: Line): Boolean {
            val kindOk = if (isSet) l.kind == '*' || l.kind == '!' else l.kind == '<' || l.kind == '!'
            // the same register of another Forge of the chain is not the answer (gui#30)
            return kindOk && (device == null || l.device == device) && (if (wild) l.register.startsWith(prefix) else l.register == reg)
        }
    }
    private val waiters = CopyOnWriteArrayList<Waiter>()
    private val lineBuf = StringBuilder()
    /** #54, #58: every set line on its way, to tell whose the confirmation is and what it confirms */
    private val setWrites = SetWrites<Waiter>()

    private fun onBytes(b: ByteArray) {
        lastLine = System.currentTimeMillis()
        // bootloader (raw mode): every byte to the GUI as it comes
        if (quiet) { rawAnswered = true; gui?.invoke(b); if (!booting && firmwareTalks(b)) endQuiet(); return }
        val toGui = java.io.ByteArrayOutputStream()
        synchronized(lineBuf) {
            for (x in b) {
                val c = (x.toInt() and 0xFF).toChar()
                if (c == '\n') {
                    val text = lineBuf.toString()
                    lineBuf.setLength(0)
                    val l = Line.parse(text)
                    // #33: a line that answers a request of the service or of another app is theirs; the GUI
                    // shares the line and took such answers for its own requests (lists read short, answers shifted)
                    val taken = l != null && onLine(l)
                    if (!taken) { toGui.write(text.toByteArray(Charsets.ISO_8859_1)); toGui.write('\n'.code) }
                } else if (c != '\r' && lineBuf.length < 4096) lineBuf.append(c)
            }
        }
        if (toGui.size() > 0) gui?.invoke(toGui.toByteArray())
    }

    /** set…system.boot went out: quiet until the update is through */
    @Volatile private var booting = false
    private val probed = StringBuilder()
    /**
     * #95: the GUI looks for a waiting bootloader each time it connects, and the service kept quiet for at least
     * 3 s after it: volume keys and level steps were dropped, the levels were not read. A line of the firmware
     * ends it at once. The bootloader never sends one (its frames are binary).
     */
    private fun firmwareTalks(b: ByteArray): Boolean = synchronized(probed) {
        probed.append(String(b, Charsets.ISO_8859_1))
        val hit = FIRMWARE_LINE.containsMatchIn(probed)
        if (hit) probed.setLength(0) else if (probed.length > 512) probed.delete(0, probed.length - 256)
        hit
    }

    private fun endQuiet() {
        quiet = false
        synchronized(lineBuf) { lineBuf.setLength(0) }
        android.util.Log.i("ForgeSvc", "quiet false (the firmware answers)")
        if (status == Status.NO_ANSWER) heardAgain()
        resync()
    }

    /**
     * #94, #96: the Forge restarted (its USB bridge stays) and was not up yet when the service looked for it. The
     * GUI finds it again by its own polls, the service stayed at NO_ANSWER: the page worked, the volume did not.
     */
    private fun heardAgain() {
        scope.launch {
            connectLock.withLock {
                if (status != Status.NO_ANSWER || link == null || quiet) return@withLock
                android.util.Log.i("ForgeSvc", "the Forge answers again")
                setStatus(Status.CONNECTING)
                handshake()
            }
        }
    }

    /** what the service could not read while it kept quiet */
    private fun resync() {
        if (status != Status.ONLINE) return
        if (master == null || masterValue == null) scope.launch { readMaster(); volume?.onConnected() }
        if (level?.synced == false) level?.onConnected()
    }

    /** handles one line; true if a request of the service or of another app took it */
    private fun onLine(l: Line): Boolean {
        var taken = false
        if (status == Status.NO_ANSWER && (l.kind == '<' || l.kind == '*')) heardAgain()
        val set = setWrites.answered(l)
        for (w in waiters) if (if (set != null) w === set.waiter else w.takes(l)) {
            synchronized(w.lines) { w.lines.add(l) }
            w.last = System.currentTimeMillis()
            if (!w.wild) w.done.complete(Unit)
            taken = true
        }
        // the late answer of a request that gave up is not the GUI's either
        if (set?.waiter != null) taken = true
        if (l.isEvent) CommandReceiver.event(this, l.raw)
        if (l.device == 1 && l.isEvent && l.register == "preset.loaded") level?.onPresetLoaded(l.value)
        // device 1 only: the others of an RS485 chain have their own master
        if (l.device == 1 && master?.any { l.register == "event.$it.value" } == true) {
            if (set != null) {
                // #54: "*" carries no value, that of the confirmed line counts
                if (l.kind == '*' && set.value in 0..255) masterIs(set.value!!, set.own)
            } else l.value?.trim()?.toIntOrNull()?.let {
                // #61: a poll answered while newer values are on their way is out of date: it pulled the
                // Android volume back while the knob was still turning
                if (!masterBusy) masterIs(it, own = false)
            }
        }
        if (l.device > 1) chain[l.device]?.let { f ->
            if (f.events?.any { l.register == "event.$it.value" } == true) {
                if (set != null) { if (l.kind == '*' && set.value in 0..255) f.value = set.value }
                else l.value?.trim()?.toIntOrNull()?.let { f.value = it }
            }
        }
        if (restarts(l)) scope.launch { if (l.device == 1) readMaster() else readChain() }
        // the GUI talks to a Forge the service does not know yet (switched on later)
        else if (l.device > 1 && l.kind == '<' && !chain.containsKey(l.device) && status == Status.ONLINE && System.currentTimeMillis() - chainSeen > 5000) {
            chainSeen = System.currentTimeMillis()
            scope.launch { readChain() }
        }
        return taken
    }

    private fun masterIs(v: Int, own: Boolean) {
        if (!own && v != masterValue) { masterForeign++; masterLast = null }
        masterValue = v
        notifyState()
        if (!own) volume?.onMaster(v)
    }

    /** by device: each Forge of the chain counts for itself */
    private val uptimeS = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    /** #57: another preset, or the Forge started again: the volume block and the master may be others */
    private fun restarts(l: Line): Boolean {
        if (l.isEvent) return l.register == "preset.loaded" || l.register == "system.boot"
        if (l.kind != '<' || l.register != "system.uptime") return false
        val s = l.value?.let { Regex("""\d+""").find(it) }?.value?.toLongOrNull() ?: return false
        val back = s < (uptimeS.put(l.device, s) ?: -1L)
        return back
    }

    /** writes one line or raw bytes; serialised, the port takes one write at a time. own: a line of the
     *  service itself, not of the GUI or another app (#54) */
    @Synchronized
    private fun send(data: ByteArray, own: Boolean = true, sets: List<Waiter> = emptyList()): Boolean {
        val l = link ?: return false
        // before the write: the answer may come before write() returns
        if (!quiet) setWrites.sent(String(data, Charsets.ISO_8859_1), own, sets)
        return runCatching { l.write(data) }.isSuccess
    }

    /** a request of the service (or of another app): its answer lines; wildcard registers until quiet */
    suspend fun request(line: String, timeoutMs: Long = 1500, fromOutside: Boolean = false): List<Line> {
        if (viaHost) return if (status != Status.ONLINE && !fromOutside) emptyList() else hostRequest(line, timeoutMs)
        if (quiet || status != Status.ONLINE && !fromOutside && status != Status.CONNECTING) return emptyList()
        val reg = Line.requestRegister(line) ?: return emptyList()
        val w = Waiter(reg, line.trimStart().startsWith("set"), Line.requestDevice(line))
        waiters.add(w)
        try {
            if (!send((line.trimEnd() + "\r\n").toByteArray(Charsets.ISO_8859_1), own = !fromOutside, sets = if (w.isSet) listOf(w) else emptyList())) return emptyList()
            if (w.wild) {
                val start = System.currentTimeMillis()
                while (true) {
                    delay(20)
                    val now = System.currentTimeMillis()
                    val n = synchronized(w.lines) { w.lines.size }
                    if (n == 0 && now - start > timeoutMs) break
                    if (n > 0 && now - w.last > 250) break
                }
            } else withTimeoutOrNull(timeoutMs) { w.done.await() }
        } finally {
            waiters.remove(w)
            setWrites.gaveUp(w)
        }
        return synchronized(w.lines) { w.lines.toList() }
    }

    /** several set lines in one write (the Forge then saves its values frame once, #50); the answer
     *  lines of each, in order */
    suspend fun requestBatch(lines: List<String>, timeoutMs: Long = 1500): List<List<Line>> {
        if (viaHost) return if (status != Status.ONLINE) emptyList() else lines.map { hostRequest(it, timeoutMs) }
        return collect(post(lines) ?: return emptyList(), timeoutMs)
    }

    /** the lines out in one write, without waiting; null = not sent */
    private fun post(lines: List<String>): List<Waiter>? {
        if (quiet || status != Status.ONLINE) return null
        val ws = lines.map { l -> Waiter(Line.requestRegister(l) ?: return null, l.trimStart().startsWith("set"), Line.requestDevice(l)) }
        waiters.addAll(ws)
        val bytes = lines.joinToString("") { it.trimEnd() + "\r\n" }.toByteArray(Charsets.ISO_8859_1)
        if (send(bytes, sets = ws.filter { it.isSet })) return ws
        drop(ws)
        return null
    }

    private suspend fun collect(ws: List<Waiter>, timeoutMs: Long): List<List<Line>> {
        try {
            withTimeoutOrNull(timeoutMs) { for (w in ws) w.done.await() }
        } finally {
            drop(ws)
        }
        return ws.map { w -> synchronized(w.lines) { w.lines.toList() } }
    }

    private fun drop(ws: List<Waiter>) {
        waiters.removeAll(ws.toSet())
        ws.forEach { setWrites.gaveUp(it) }
    }

    /** a request through the host service: its answer lines (none when refused or not connected) */
    private suspend fun hostRequest(line: String, timeoutMs: Long): List<Line> {
        val h = host ?: return emptyList()
        val a = HostLines.classify(line) as? HostLines.Action.Forward ?: return emptyList()
        val r = withContext(Dispatchers.IO) { h.command(a.line, maxOf(timeoutMs.toInt(), 100)) }
        if (r is HostLink.Result.Refused) android.util.Log.w("ForgeSvc", "host refused '$line': ${r.why}")
        return (r as? HostLink.Result.Lines)?.lines?.mapNotNull { Line.parse(it) } ?: emptyList()
    }

    /** a line for the GUI only, as if the Forge sent it (e.g. levels the service wrote, #50) */
    fun toGui(line: String) { gui?.invoke((line + "\r\n").toByteArray(Charsets.ISO_8859_1)) }

    // --- connection ---------------------------------------------------------------------------------
    /** looks for the Forge and connects (without asking for the permission: the activities do that) */
    fun connect() {
        scope.launch {
            connectLock.withLock {
                // gui#64: the host connects; only its state matters
                if (viaHost) { onHostState(host?.state() ?: 0, force = true); return@withLock }
                if (link != null && status == Status.ONLINE) return@withLock
                val driver = UsbLink.find(this@ForgeService)
                if (driver == null) { setStatus(Status.SEARCHING); return@withLock }
                val um = getSystemService(Context.USB_SERVICE) as UsbManager
                if (!um.hasPermission(driver.device)) { setStatus(Status.NO_PERMISSION); return@withLock }
                setStatus(Status.CONNECTING)
                if (link == null) {
                    link = runCatching {
                        UsbLink.open(this@ForgeService, driver, 38400, onData = ::onBytes, onGone = ::onGone)
                    }.getOrNull()
                    if (link == null) { setStatus(Status.NO_ANSWER); return@withLock }
                }
                // #41: the GUI talks to the bootloader (firmware update): no handshake, no rate
                // change (it would spoil the rate the bootloader measured); the port stays at 38400
                if (quiet) { setStatus(Status.CONNECTING); return@withLock }
                handshake()
            }
        }
    }

    private suspend fun ping() = request("get.1 system.ping", 600).any { it.kind == '<' }

    /** the GUI lost the line (gui-ng#42): the service finds the rate again; it alone switches the rate
     *  in the app (the GUI switching it as well while the service connected left both sides apart) */
    @Volatile private var lastRecover = 0L
    fun recover() {
        if (viaHost) return   // the host finds the rate
        scope.launch {
            connectLock.withLock {
                if (link == null || quiet) return@withLock
                // the line works (bytes in the last 3 s), the service is connecting anyway, or it just did:
                // a handshake would only set the status back (T02 waited for ONLINE)
                val now = System.currentTimeMillis()
                if (status == Status.CONNECTING || status == Status.SEARCHING || now - lastLine < 3000 || now - lastRecover < 10000) return@withLock
                lastRecover = now
                setStatus(Status.CONNECTING)
                handshake()
            }
        }
    }

    private suspend fun handshake() {
        val l = link ?: return
        android.util.Log.i("ForgeSvc", "handshake at ${l.baud} quiet=$quiet")
        send("\r\n".toByteArray())
        // the Forge may be at the fast rate of an earlier session (back to 38400 after 30 s)
        var ok = ping()
        if (!ok) { if (!l.setBaud(FAST)) return; ok = ping() }
        if (!ok) { if (!l.setBaud(38400)) return; ok = ping() }
        // #62: unplugged meanwhile: onGone has set the status, the next attach connects again
        if (link !== l) return
        if (!ok) { setStatus(Status.NO_ANSWER); return }
        if (l.baud != FAST && request("set.1 system.baud.usb=${FAST / 1200}", 1000).any { it.kind == '*' }) {
            delay(30)
            if (!l.setBaud(FAST)) return
            if (!ping() && !l.setBaud(38400)) return
        }
        readMaster()
        // before anything sets the volume: absolute volume plays at full level, so every Forge has to follow
        readChain(300)
        if (link !== l) return
        foreground()
        setStatus(Status.ONLINE)
        startKeepalive()
        volume?.onConnected()
        level?.onConnected()
    }

    /** the volume block and its value (control blocks can change: read again on demand) */
    suspend fun readMaster() {
        val blocks = request("get.1 modc.*", 2500).mapNotNull { Line.modc(it) }
        // no answer (busy line, GUI in a firmware update): keep what is known; before, the master went
        // to null and every volume mode stopped (setMaster does nothing without the block)
        if (blocks.isEmpty()) {
            android.util.Log.w("ForgeVol", "readMaster: no modc answer (quiet=$quiet status=$status), kept master $master value $masterValue")
            return
        }
        master = masterEvents(blocks)
        galaTimeout = SpeedFilter.galaTimeout(blocks)
        val v = master?.firstOrNull()?.let { e -> request("get.1 event.$e.value").firstOrNull { it.kind == '<' }?.value?.trim()?.toIntOrNull() }
        if (v != null && !masterBusy || master == null) masterValue = v
        // port firmware only (the original never answers get event.N.init)
        masterInit = master?.firstOrNull()?.let { e -> request("get.1 event.$e.init", 800).firstOrNull { it.kind == '<' }?.value?.trim()?.toIntOrNull() }
        android.util.Log.i("ForgeVol", "readMaster: ${blocks.size} blocks, master events $master value $masterValue init $masterInit")
        notifyState()
    }

    /**
     * The Forges behind the first one (gui#30): their volume block, so the volume keys set every master. A known
     * one that does not answer now (it loads a preset, it restarts) stays; the USB gone clears them all.
     */
    suspend fun readChain(pingMs: Long = 600) {
        if (!chainLock.tryLock()) return
        try {
            chainUnread = false
            for (n in 2..CHAIN_MAX) {
                if (request("get.$n system.ping", pingMs).none { it.kind == '<' }) { if (chain.containsKey(n)) continue else break }
                val blocks = request("get.$n modc.*", 2500).mapNotNull { Line.modc(it) }
                if (blocks.isEmpty()) { if (!chain.containsKey(n)) chainUnread = true; continue }
                val ev = masterEvents(blocks)
                val v = ev?.firstOrNull()?.let { e -> request("get.$n event.$e.value").firstOrNull { it.kind == '<' }?.value?.trim()?.toIntOrNull() }
                chain[n] = Far(ev, v)
                android.util.Log.i("ForgeVol", "chain: device $n, master events $ev value $v")
            }
        } finally { chainLock.unlock() }
        volume?.onChain()
    }

    /** every Forge behind the first has a volume block and its master at v (true without a chain) */
    fun chainAt(v: Int) = !chainUnread && chain.values.all { it.events != null && it.value == v }
    /** every Forge behind the first can be set */
    fun chainFollows() = !chainUnread && chain.values.all { it.events != null }

    private val far = Channel<Int>(Channel.CONFLATED)
    private var farJob: Job? = null
    /** the value set last */
    @Volatile private var farWant = -1
    /**
     * The master of the Forges behind the first. On its own way: the first one, which the driver turns, never
     * waits for the chain; of the values that come meanwhile the latest wins.
     */
    fun setChain(v: Int) {
        if (chain.isEmpty()) return
        synchronized(masterLock) {
            if (farJob == null) farJob = scope.launch { for (x in far) writeChain(x) }
        }
        farWant = v
        far.trySend(v)
    }

    private suspend fun writeChain(v: Int) {
        // a Forge that loads a preset passes nothing on for a while
        for (attempt in 1..3) {
            val lines = chain.toSortedMap().flatMap { (n, f) -> (f.events ?: emptyList()).map { "set.$n event.$it.value=$v" } }
            if (lines.isEmpty()) return
            val ans = requestBatch(lines, MASTER_WAIT_MS)
            if (viaHost) for ((i, l) in lines.withIndex()) if (ans.getOrNull(i)?.any { it.kind == '*' } == true) chain[Line.requestDevice(l)]?.value = v
            if (ans.size == lines.size && ans.all { a -> a.any { it.kind == '*' } }) return
            if (status != Status.ONLINE || quiet || farWant != v) return
            delay(300)
        }
        android.util.Log.w("ForgeVol", "chain: master $v not confirmed")
    }

    private fun startKeepalive() {
        keepalive?.cancel()
        keepalive = scope.launch {
            var misses = 0
            var looks = 0
            while (isActive) {
                delay(10_000)
                // the second Forge may start later than the first
                if (chain.isEmpty() && looks < 3 && status == Status.ONLINE && !quiet) { looks++; readChain() }
                if (quietForNothing()) {
                    android.util.Log.i("ForgeSvc", "quiet false (no bootloader answered)")
                    quiet = false
                    setStatus(Status.CONNECTING); connectLock.withLock { handshake() }
                    misses = 0; continue
                }
                if (quiet) { misses = 0; continue }
                // the GUI polls by itself, but not in the background (#96: after a restart of the Forge nobody looked
                // for it then); the fast rate falls back after 30 s without a line
                val idle = System.currentTimeMillis() - lastLine
                if (status == Status.ONLINE && idle < (if (gui != null) 15_000 else 8000)) { misses = 0; continue }
                if (status == Status.ONLINE && ping()) misses = 0
                else if (status == Status.NO_ANSWER || ++misses >= 2) { setStatus(Status.CONNECTING); connectLock.withLock { handshake() }; misses = 0 }
            }
        }
    }

    private fun onGone() {
        android.util.Log.i("ForgeSvc", "gone")
        link?.close()
        link = null
        // #96: unplugged while the GUI looked for a bootloader and nothing had answered yet: the silence belonged to
        // this connection. The next one never got past CONNECTING with it. In an update it stays (#41).
        if (!booting && !rawAnswered) quiet = false
        setWrites.clear()
        uptimeS.clear()
        chain.clear()
        chainUnread = false
        setStatus(Status.SEARCHING)
        guiGone?.invoke()
        // last: a handshake of the keepalive may be what called this (#62)
        keepalive?.cancel()
    }

    // --- master volume ------------------------------------------------------------------------------
    private val masterLock = Any()
    private var masterJob: Job? = null
    private var masterWant: Int? = null
    private var masterRetried = false
    /** masterWant is the rest of a way up, not a new value */
    private var masterRamp = false
    private val masterKick = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var masterLast: Int? = null
    /** where the master is going: the value set last while it is on its way, else the master. Steps start from
     *  here, else the steps of a fast turn get lost */
    val masterGoal: Int? get() = (if (masterBusy) masterLast else null) ?: masterValue
    /** own master writes the Forge has not answered yet */
    private val masterOpen = java.util.concurrent.atomic.AtomicInteger()
    /** counts the changes of the master by others (GUI, other apps, the Forge) */
    @Volatile private var masterForeign = 0
    private val masterBusy get() = masterOpen.get() > 0 || synchronized(masterLock) { masterWant != null }

    /**
     * Sets the master (event value 0..255). #61: every step is to be heard while the knob turns, so a value
     * goes out every [MASTER_PACE_MS] without waiting for the confirmation of the one before (at most
     * [MASTER_OPEN] on their way; the answers behind a slow request came up to 800 ms later); of the values
     * within one pace the latest wins. A long way up goes in short steps ([masterStep], #57). If the last
     * value is not confirmed it goes out once more.
     */
    fun setMaster(value: Int) {
        if (master == null) return
        synchronized(masterLock) {
            masterWant = value.coerceIn(0, 255)
            masterLast = masterWant
            masterRetried = false
            masterRamp = false
            // decided under the lock: before, a value set while the job was ending got lost (#57)
            if (masterJob == null) masterJob = scope.launch { writeMaster() }
        }
        masterKick.trySend(Unit)
    }

    private suspend fun writeMaster() {
        val open = ArrayDeque<kotlinx.coroutines.Deferred<Boolean>>()
        var sent = masterValue ?: 0
        var foreign = masterForeign
        while (true) {
            val want = synchronized(masterLock) {
                // the GUI moved the master while it was on its way up: the GUI's value stays
                if (masterRamp && foreign != masterForeign) masterWant = null
                masterRamp = false
                masterWant.also { masterWant = null }
            }
            if (want == null) {
                // nothing newer: the next answer or a new value, whichever comes first
                var ok = true
                if (open.isNotEmpty()) {
                    ok = select<Boolean?> { open.first().onAwait { it }; masterKick.onReceive { null } } ?: continue
                    open.removeFirst()
                }
                if (!ok && open.isEmpty()) {
                    android.util.Log.w("ForgeVol", "setMaster $sent: no confirmation (quiet=$quiet status=$status), master stays $masterValue")
                    // not over a change somebody else made since
                    if (status == Status.ONLINE && !quiet && foreign == masterForeign)
                        synchronized(masterLock) { if (masterWant == null && !masterRetried) { masterWant = sent; masterRetried = true } }
                    // the next steps start from what the Forge has
                    sent = masterValue ?: 0
                }
                val end = synchronized(masterLock) { (masterWant == null && open.isEmpty()).also { if (it) masterJob = null } }
                if (end) return
                continue
            }
            // the GUI moved the master meanwhile: the way up starts there
            if (foreign != masterForeign) { foreign = masterForeign; sent = masterValue ?: sent }
            val v = masterStep(sent, want)
            if (v != want) synchronized(masterLock) { if (masterWant == null) { masterWant = want; masterRamp = true } }
            while (open.size >= MASTER_OPEN) open.removeFirst().await()
            sent = v
            masterOpen.incrementAndGet()
            val lines = (master ?: emptyList()).map { "set.1 event.$it.value=$v" }
            setChain(v)
            // sent here, in order; only the answers are waited for aside
            val ws = if (viaHost) null else post(lines)
            open.addLast(scope.async {
                try {
                    val ans = when {
                        viaHost -> requestBatch(lines, MASTER_WAIT_MS)
                        ws != null -> collect(ws, MASTER_WAIT_MS)
                        else -> emptyList()
                    }
                    val ok = lines.isNotEmpty() && ans.size == lines.size && ans.all { a -> a.any { it.kind == '*' } }
                    if (ok && viaHost) masterIs(v, own = true)
                    ok
                } finally { masterOpen.decrementAndGet() }
            })
            delay(MASTER_PACE_MS)
        }
    }

    // --- GALA speed from GPS (#49) -------------------------------------------------------------------
    /** timeout (0.1 s) of the GALA block on the command source, null = none: then nothing is sent */
    @Volatile var galaTimeout: Int? = null
        private set
    var gps: GpsSpeed? = null
        private set
    /** elapsedRealtime of the last set system.kmh the Forge confirmed, 0 = none */
    @Volatile var kmhSentAt = 0L
        private set
    private var speedJob: Job? = null

    /** source GPS: listen and send the speed within the timeout of the block; only with a valid fix
     *  (without one nothing goes out and the firmware falls back to 0 km/h) */
    private fun applySpeed(s: Settings) {
        val g = gps ?: return
        if (s.speedSource != SpeedSource.GPS) {
            speedJob?.cancel(); speedJob = null
            scope.launch(Dispatchers.Main) { g.stop() }
            return
        }
        scope.launch(Dispatchers.Main) {
            refreshForeground()
            if (g.start() && !locationInForeground && Build.VERSION.SDK_INT >= 29) g.background()
        }
        if (speedJob?.isActive == true) return
        speedJob = scope.launch {
            while (isActive) {
                val t = galaTimeout
                delay(if (t == null) 1000 else SpeedFilter.interval(t))
                val k = g.kmh() ?: continue
                if (t == null || status != Status.ONLINE || quiet) continue
                if (request("set.1 system.kmh=$k", 800).any { it.kind == '*' }) kmhSentAt = android.os.SystemClock.elapsedRealtime()
            }
        }
    }

    /** the location permission was answered (activity) */
    fun locationAnswered(granted: Boolean) {
        gps?.denied = !granted
        if (!granted && settings.speedSource == SpeedSource.GPS) gps?.let { scope.launch(Dispatchers.Main) { it.stop(); it.start() } }
        else applySpeed(settings)
    }

    // --- GUI ------------------------------------------------------------------------------------------
    /** the bridge of the activity the GUI runs in; only it detaches again (gui-ng#42: after the USB
     *  permission dialog Android recreates the activity, the old one attached late or detached in its
     *  onDestroy and took the lines away from the new page) */
    @Volatile private var guiOwner: Any? = null
    fun attachGui(owner: Any, onData: (ByteArray) -> Unit, onGone: () -> Unit) {
        android.util.Log.i("ForgeSvc", "attach gui ${owner.hashCode()}")
        guiOwner = owner
        gui = onData
        guiGone = onGone
        quiet = false
        connect()
    }
    fun detachGui(owner: Any) {
        if (guiOwner !== owner) return
        android.util.Log.i("ForgeSvc", "detach gui ${owner.hashCode()}")
        guiOwner = null
        gui = null
        guiGone = null
        quiet = false
        lastLine = 0
        hostSplit.clear()
        // the port back to the host unless a GUI comes back (#42: a recreated activity attaches again at once)
        if (direct) scope.launch { delay(10_000); if (gui == null) endDirect("GUI gone") }
        else scope.launch { delay(10_000); leavePort() }
    }
    /** a line of the GUI; set…system.boot starts the bootloader: quiet until the next ordinary line.
     *  #41: a line while the bootloader is being talked to (raw bytes in the last 3 s, e.g. a rate check
     *  of the GUI) keeps it quiet, else the binary answers of the bootloader went into the line parser
     *  and the update stopped ("bootloader no longer answers"). */
    fun guiWrite(data: ByteArray) {
        if (viaHost) { hostGuiWrite(data); return }
        val text = String(data, Charsets.ISO_8859_1)
        val wasQuiet = quiet
        val boot = Regex("""^\s*set\S*\s+system\.boot""").containsMatchIn(text)
        if (boot) booting = true
        quiet = boot || (quiet && System.currentTimeMillis() - lastRaw < 3000)
        if (!quiet) booting = false
        if (quiet != wasQuiet) android.util.Log.i("ForgeSvc", "quiet $quiet (line)")
        send(data, own = false)
        if (wasQuiet && !quiet) resync()
    }
    @Volatile private var lastRaw = 0L
    /** something came back since the GUI looked for a bootloader */
    @Volatile private var rawAnswered = false
    /** quiet for a bootloader that is not there: nothing answered the search of the GUI and it gave up (#62: the
     *  Forge restarted while the app connected, both sides at different rates). Nobody ended this silence. */
    private fun quietForNothing() = quiet && !booting && !rawAnswered && System.currentTimeMillis() - lastRaw > QUIET_MAX_MS
    /** raw bytes of the GUI (bootloader): the service keeps quiet */
    fun guiWriteRaw(data: ByteArray) {
        // gui#64: the bootloader probe of the GUI on connecting; only a Forge the host cannot talk to may sit
        // in its bootloader (an update that failed): then the port is released and the GUI talks to it directly
        if (viaHost) { if (status == Status.NO_ANSWER) startDirect(null); return }
        if (!quiet) { booting = false; rawAnswered = false; synchronized(probed) { probed.setLength(0) } }
        if (!quiet) android.util.Log.i("ForgeSvc", "quiet true (raw ${data.size} bytes)")
        quiet = true
        lastRaw = System.currentTimeMillis()
        send(data)
    }
    fun setBaud(baud: Int) { if (!viaHost) link?.setBaud(baud) }

    // --- host service (gui#64) ------------------------------------------------------------------------
    private val hostSplit = LineSplitter()
    /** the GUI's lines one after the other (its answers in order) */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val hostGuiDispatcher = Dispatchers.IO.limitedParallelism(1)

    private fun hostGuiWrite(data: ByteArray) {
        val lines = synchronized(hostSplit) { hostSplit.feed(data) }
        for (l in lines) when (val a = HostLines.classify(l)) {
            HostLines.Action.Skip, HostLines.Action.Drop -> {}
            is HostLines.Action.Direct -> startDirect(a.line)
            is HostLines.Action.Forward -> scope.launch(hostGuiDispatcher) {
                if (direct) { guiWrite((a.line + "\r\n").toByteArray(Charsets.ISO_8859_1)); return@launch }
                val h = host ?: return@launch
                when (val r = h.command(a.line, a.timeoutMs)) {
                    is HostLink.Result.Lines -> {
                        lastLine = System.currentTimeMillis()
                        setWrites.sent(a.line, own = false)
                        for (x in r.lines) { Line.parse(x)?.let { onLine(it) }; toGui(x.trimEnd('\r', '\n')) }
                    }
                    is HostLink.Result.Refused -> toGui(HostLines.refusal(a.line, "refused by the host service: ${r.why}"))
                    HostLink.Result.NotConnected -> {}
                }
            }
        }
    }

    private fun onHostState(state: Int, force: Boolean = false) {
        if (direct) return
        val s = HostLines.status(state)
        if (s == status && !force) return
        val was = status
        if (s != was) setStatus(s)
        if (s == Status.ONLINE && was != Status.ONLINE) scope.launch { foreground(); readMaster() }
    }

    /** an event line (#) of the Forge from the host: as if it came from the port */
    private fun onHostEvent(line: String) {
        if (direct) return
        onBytes((line.trimEnd('\r', '\n') + "\r\n").toByteArray(Charsets.ISO_8859_1))
    }

    private var directJob: Job? = null
    private var renewJob: Job? = null

    /**
     * Firmware update with the host service: release its port, open the CP2102 here as before (USB
     * permission asked if needed) and bring the Forge to 38400 (the bootloader measures the rate there);
     * then the line bootLine (set system.boot) goes out and everything runs as without the host. Without
     * bootLine (a Forge in its bootloader already) only the port is opened. The release is renewed while it
     * lasts, at most [DIRECT_MAX_MS]; [endDirect] gives it back.
     */
    fun startDirect(bootLine: String?) {
        val h = host ?: return
        synchronized(this) { if (direct) return; direct = true }
        android.util.Log.i("ForgeSvc", "direct over USB (firmware update), boot=${bootLine != null}")
        val since = System.currentTimeMillis()
        setStatus(Status.CONNECTING)
        renewJob = scope.launch {
            while (isActive) {
                delay(RELEASE_RENEW_MS)
                if (System.currentTimeMillis() - since > DIRECT_MAX_MS) { endDirect("took too long"); break }
                h.releasePort(RELEASE_S)
            }
        }
        directJob = scope.launch {
            if (!h.releasePort(RELEASE_S)) { endDirect("host did not release the port", fromJob = true); return@launch }
            delay(300)
            val driver = UsbLink.find(this@ForgeService) ?: run { endDirect("no CP2102", fromJob = true); return@launch }
            if (!UsbLink.permit(this@ForgeService, driver.device)) { endDirect("USB permission refused", fromJob = true); return@launch }
            val ok = connectLock.withLock {
                if (link == null) link = runCatching {
                    UsbLink.open(this@ForgeService, driver, 38400, onData = ::onBytes, onGone = ::onGone)
                }.getOrNull()
                val l = link ?: return@withLock false
                if (bootLine != null) {
                    // the host left the Forge at its rate (fast; back to 38400 only after 30 s without a line)
                    send("\r\n".toByteArray())
                    if (!ping()) {
                        if (!l.setBaud(FAST)) return@withLock false
                        if (ping()) { request("set.1 system.baud.usb=32", 600); delay(30) }
                        if (!l.setBaud(38400)) return@withLock false
                    }
                    setStatus(Status.ONLINE)
                }
                true
            }
            if (!ok) { endDirect("USB port could not be opened", fromJob = true); return@launch }
            if (bootLine != null) guiWrite((bootLine + "\r\n").toByteArray(Charsets.ISO_8859_1))
        }
    }

    /** the firmware update is through (GUI) or gave up: close the port, the host takes it back at once */
    fun endDirect(why: String, fromJob: Boolean = false) {
        if (!direct) return
        android.util.Log.i("ForgeSvc", "direct ends: $why")
        renewJob?.cancel()
        if (!fromJob) directJob?.cancel()
        scope.launch {
            connectLock.withLock {
                keepalive?.cancel()
                link?.close()
                link = null
                quiet = false
                synchronized(lineBuf) { lineBuf.setLength(0) }
                direct = false
                host?.let { h -> h.releasePort(1); onHostState(h.state(), force = true) }
            }
        }
    }


    // --- settings, state ------------------------------------------------------------------------------
    fun updateSettings(new: Settings) {
        val s = new.forTransport(hostMode).forRom(if (hostMode) null else HeadUnit.volumeState(this))
        val levelChanged = s.extLevel != settings.extLevel
        settings = s
        Settings.save(this, s)
        volume?.apply(s)
        applySpeed(s)
        if (levelChanged) level?.onConfig()
    }

    /** #60: once the ROM sets the master the app's volume mode goes off, unless the user forced it */
    private val romVolume by lazy {
        object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                val state = HeadUnit.volumeState(this@ForgeService)
                android.util.Log.i("ForgeVol", "volume of the ROM: $state")
                if (settings.forRom(state) != settings) updateSettings(settings)
            }
        }
    }

    /** #63: the GUI is closed and a service of the ROM serves the Forge: the port goes back to it (Android
     *  attaches the kernel driver again on release). The master stays as it is (#60). */
    private suspend fun leavePort() {
        if (hostMode || gui != null || !HeadUnit.leavesPort(this, settings)) return
        android.util.Log.i("ForgeSvc", "port back to the ROM")
        connectLock.withLock {
            if (gui != null) return@withLock
            keepalive?.cancel()
            link?.close()
            link = null
            setWrites.clear()
            setStatus(Status.SEARCHING)
        }
        if (gui == null && MainActivity.current == null) stopSelf()
    }

    fun onStatus(fn: (Status) -> Unit) { statusListeners.add(fn); fn(status) }
    /** the GUI talks through the service right now (gui-ng#34: reconnect it when the Forge comes back) */
    val guiAttached get() = gui != null
    fun offStatus(fn: (Status) -> Unit) { statusListeners.remove(fn) }

    private fun setStatus(s: Status) {
        android.util.Log.i("ForgeSvc", "status $s quiet=$quiet gui=${gui != null}")
        status = s
        if (s != Status.ONLINE) { volume?.onOffline(); level?.onOffline() }
        statusListeners.forEach { it(s) }
        notifyState()
    }

    /** absolute volume and the like for the GUI */
    val absolute get() = volume?.absolute
    fun stateChanged() = notifyState()

    private fun notifyState() {
        if (!inForeground) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTE_ID, note())
    }

    private fun note(): Notification {
        val text = when (status) {
            Status.ONLINE -> masterValue?.takeIf { master != null }?.let {
                getString(R.string.note_online_master, if (it == 0) "−∞" else String.format(Locale.getDefault(), "%.1f", masterDb(it)))
            } ?: getString(R.string.note_online)
            Status.CONNECTING -> getString(R.string.note_connecting)
            Status.NO_PERMISSION -> getString(R.string.note_no_permission)
            Status.NO_ANSWER -> getString(R.string.note_no_answer)
            Status.SEARCHING -> getString(R.string.note_searching)
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_note).setContentTitle(getString(R.string.app_name)).setContentText(text)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).build()
    }

    // --- lifecycle --------------------------------------------------------------------------------------
    @Volatile private var inForeground = false
    /** the foreground service runs with the type location (#49): GPS also with the GUI closed */
    @Volatile private var locationInForeground = false

    /** foreground with the notification; from Android 14 the type connectedDevice needs the USB
     * permission first: until then the service runs bound to the GUI and comes forward later.
     * #49: with the source GPS and the location permission also the type location; Android refuses it
     * for a start from the background (boot) before the app was opened: then without it */
    private fun foreground() {
        if (inForeground) return
        inForeground = startFg(wantLocation())
    }

    private fun wantLocation() = settings.speedSource == SpeedSource.GPS && gps?.permitted() == true

    private fun startFg(location: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 29) return runCatching { startForeground(NOTE_ID, note()) }.isSuccess
        val base = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (location && runCatching { startForeground(NOTE_ID, note(), base or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) }.isSuccess) {
            locationInForeground = true
            return true
        }
        locationInForeground = false
        return runCatching { startForeground(NOTE_ID, note(), base) }.isSuccess
    }

    /** the GUI is in front (or the source changed): take the type location now, Android allows it from the foreground */
    fun refreshForeground() {
        if (!inForeground) { foreground(); return }
        val want = wantLocation()
        if (want == locationInForeground) return
        startFg(want)
        if (locationInForeground) gps?.let { g -> scope.launch(Dispatchers.Main) { g.stop(); g.start() } }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // gui#64: the transport first; with the host service of the ROM the volume mode is always OFF (review H3)
        if (HostLink.available(this)) host = HostLink(this, { onHostState(it) }, ::onHostEvent).also { it.bind() }
        val loaded = Settings.load(this)
        settings = loaded.forTransport(hostMode).forRom(HeadUnit.volumeState(this))
        if (settings != loaded) Settings.save(this, settings) else Settings.publish(this, settings)
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.note_channel), NotificationManager.IMPORTANCE_LOW))
        }
        gps = GpsSpeed(this)
        foreground()
        // gui#64: with the host service of the ROM the volume and the external levels are the ROM's. A failed
        // bind does not fall back to USB: HostLink binds again with backoff (review H4)
        if (host == null) {
            volume = VolumeControl(this).also { it.apply(settings) }
            level = LevelControl(this)
            // #60: the ROM's volume coupling switched on or off
            runCatching { contentResolver.registerContentObserver(HeadUnit.volumeStateUri, false, romVolume) }
        }
        applySpeed(settings)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // #63: also when Android starts the service again by itself
        if (!hostMode && gui == null && MainActivity.current == null && HeadUnit.leavesPort(this, settings)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        connect()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        instance = null
        if (host == null) runCatching { contentResolver.unregisterContentObserver(romVolume) }
        volume?.stop()
        level?.stop()
        gps?.stop()
        if (direct) host?.releasePort(1)
        host?.unbind()
        scope.cancel()
        link?.close()
        link = null
        super.onDestroy()
    }

    companion object {
        const val FAST = 460800
        /** a whole answer of the firmware, e.g. `<.1 system.ping="pong"` */
        private val FIRMWARE_LINE = Regex("""[<*]\.\d+ [a-z]+\.[a-z0-9.]+(=[ -~]*| ok)\r?\n""")
        private const val QUIET_MAX_MS = 10_000L
        /** as many as the GUI looks for (CHAIN_MAX in app.svelte.ts) */
        private const val CHAIN_MAX = 6
        private const val MASTER_PACE_MS = 40L
        private const val MASTER_WAIT_MS = 800L
        private const val MASTER_OPEN = 3

        /** #57: the next value on the way from the master now to want: down and small steps at once, a jump
         *  up in steps of 3 dB (75 dB/s), from -60 dB on: an app that sets the Android volume to its maximum
         *  does not hit with the full level, and a turn back ends it. Pure, unit tested. */
        fun masterStep(now: Int, want: Int): Int {
            val from = maxOf(now, 255 - 2 * 60)
            return if (want - from <= 12) want else from + 6
        }
        /** gui#64: release of the host's port for an update, renewed while it runs */
        private const val RELEASE_S = 120
        private const val RELEASE_RENEW_MS = 60_000L
        private const val DIRECT_MAX_MS = 20 * 60_000L
        private const val CHANNEL = "forge"
        private const val NOTE_ID = 1
        /** the running service, for the receivers */
        @Volatile var instance: ForgeService? = null
            private set

        /** a Forge with USB permission is plugged in */
        fun permitted(ctx: Context): Boolean {
            val d = UsbLink.find(ctx)?.device ?: return false
            return (ctx.getSystemService(Context.USB_SERVICE) as UsbManager).hasPermission(d)
        }

        /** without the GUI (plugged in, boot): not if a service of the ROM serves the Forge (#63) */
        fun startInBackground(ctx: Context): Boolean =
            if (!HostLink.available(ctx) && HeadUnit.leavesPort(ctx, Settings.load(ctx))) false else start(ctx)

        /** starts the service in the foreground; only with the USB permission or the host service (gui#64) (Android 14+ needs it for
         * the type connectedDevice, and a foreground start must reach startForeground) */
        fun start(ctx: Context): Boolean {
            if (!permitted(ctx) && !HostLink.available(ctx)) return false
            val i = Intent(ctx, ForgeService::class.java)
            return runCatching { if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i) }.isSuccess
        }
    }
}
