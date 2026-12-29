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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    private var lastLine = 0L
    private val connectLock = Mutex()
    private var keepalive: Job? = null

    // --- own requests: answers by register ------------------------------------------------------
    private class Waiter(val reg: String, val isSet: Boolean) {
        val wild = reg.endsWith("*")
        val prefix = reg.removeSuffix("*")
        val lines = mutableListOf<Line>()
        val done = CompletableDeferred<Unit>()
        @Volatile var last = System.currentTimeMillis()
        /** #33: only the kind of answer this request gets: a get "<" (or "!"), a set "*" (or "!"); an event
         *  or the confirmation of a GUI write to the same register answered a get of another app before */
        fun takes(l: Line): Boolean {
            val kindOk = if (isSet) l.kind == '*' || l.kind == '!' else l.kind == '<' || l.kind == '!'
            return kindOk && (if (wild) l.register.startsWith(prefix) else l.register == reg)
        }
    }
    private val waiters = CopyOnWriteArrayList<Waiter>()
    private val lineBuf = StringBuilder()
    /** #54: event writes of the GUI and of other apps, their values count once the Forge confirmed them */
    private val eventWrites = EventWrites()

    private fun onBytes(b: ByteArray) {
        lastLine = System.currentTimeMillis()
        // bootloader (raw mode): every byte to the GUI as it comes
        if (quiet) { gui?.invoke(b); return }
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

    /** handles one line; true if a request of the service or of another app took it */
    private fun onLine(l: Line): Boolean {
        var taken = false
        for (w in waiters) if (w.takes(l)) {
            synchronized(w.lines) { w.lines.add(l) }
            w.last = System.currentTimeMillis()
            if (!w.wild) w.done.complete(Unit)
            taken = true
        }
        if (l.isEvent) CommandReceiver.event(this, l.raw)
        if (l.isEvent && l.register == "preset.loaded") level?.onPresetLoaded(l.value)
        if (master?.any { l.register == "event.$it.value" } == true) l.value?.trim()?.toIntOrNull()?.let { masterValue = it; notifyState(); volume?.onMaster(it) }
        // #54: "*" carries no value; before, a volume key stepped from the master before the GUI's change.
        // Not to onMaster: ABSOLUTE would move Android's index at every step of the fader, and the index
        // coming back would write an older master over the fader.
        eventWrites.confirmed(l)?.let { v ->
            if (master?.any { l.register == "event.$it.value" } == true) { masterValue = v; notifyState() }
        }
        return taken
    }

    /** writes one line or raw bytes; serialised, the port takes one write at a time. own: a line of the
     *  service itself, not of the GUI or another app (#54) */
    @Synchronized
    private fun send(data: ByteArray, own: Boolean = true): Boolean {
        val l = link ?: return false
        // before the write: the answer may come before write() returns
        if (!quiet) eventWrites.sent(String(data, Charsets.ISO_8859_1), own)
        return runCatching { l.write(data) }.isSuccess
    }

    /** a request of the service (or of another app): its answer lines; wildcard registers until quiet */
    suspend fun request(line: String, timeoutMs: Long = 1500, fromOutside: Boolean = false): List<Line> {
        if (viaHost) return if (status != Status.ONLINE && !fromOutside) emptyList() else hostRequest(line, timeoutMs)
        if (quiet || status != Status.ONLINE && !fromOutside && status != Status.CONNECTING) return emptyList()
        val reg = Line.requestRegister(line) ?: return emptyList()
        val w = Waiter(reg, line.trimStart().startsWith("set"))
        waiters.add(w)
        try {
            if (!send((line.trimEnd() + "\r\n").toByteArray(Charsets.ISO_8859_1), own = !fromOutside)) return emptyList()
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
        }
        return synchronized(w.lines) { w.lines.toList() }
    }

    /** several set lines in one write (the Forge then saves its values frame once, #50); the answer
     *  lines of each, in order */
    suspend fun requestBatch(lines: List<String>, timeoutMs: Long = 1500): List<List<Line>> {
        if (viaHost) return if (status != Status.ONLINE) emptyList() else lines.map { hostRequest(it, timeoutMs) }
        if (quiet || status != Status.ONLINE) return emptyList()
        val ws = lines.map { l -> Waiter(Line.requestRegister(l) ?: return emptyList(), l.trimStart().startsWith("set")) }
        waiters.addAll(ws)
        try {
            val bytes = lines.joinToString("") { it.trimEnd() + "\r\n" }.toByteArray(Charsets.ISO_8859_1)
            if (!send(bytes)) return emptyList()
            withTimeoutOrNull(timeoutMs) { for (w in ws) w.done.await() }
        } finally {
            waiters.removeAll(ws.toSet())
        }
        return ws.map { w -> synchronized(w.lines) { w.lines.toList() } }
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
        if (!ok) { l.setBaud(FAST); ok = ping() }
        if (!ok) { l.setBaud(38400); ok = ping() }
        if (!ok) { setStatus(Status.NO_ANSWER); return }
        if (l.baud != FAST && request("set.1 system.baud.usb=${FAST / 1200}", 1000).any { it.kind == '*' }) {
            delay(30)
            l.setBaud(FAST)
            if (!ping()) l.setBaud(38400)
        }
        readMaster()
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
        if (v != null || master == null) masterValue = v
        // port firmware only (the original never answers get event.N.init)
        masterInit = master?.firstOrNull()?.let { e -> request("get.1 event.$e.init", 800).firstOrNull { it.kind == '<' }?.value?.trim()?.toIntOrNull() }
        android.util.Log.i("ForgeVol", "readMaster: ${blocks.size} blocks, master events $master value $masterValue init $masterInit")
        notifyState()
    }

    private fun startKeepalive() {
        keepalive?.cancel()
        keepalive = scope.launch {
            var misses = 0
            while (isActive) {
                delay(10_000)
                // the GUI polls by itself; the fast rate falls back after 30 s without a line
                if (gui != null || quiet || System.currentTimeMillis() - lastLine < 8000) { misses = 0; continue }
                if (ping()) misses = 0 else if (++misses >= 2) { setStatus(Status.CONNECTING); connectLock.withLock { handshake() }; misses = 0 }
            }
        }
    }

    private fun onGone() {
        android.util.Log.i("ForgeSvc", "gone")
        link?.close()
        link = null
        keepalive?.cancel()
        setStatus(Status.SEARCHING)
        guiGone?.invoke()
    }

    // --- master volume ------------------------------------------------------------------------------
    private var masterJob: Job? = null
    @Volatile private var masterWant: Int? = null

    /** sets the master (event value 0..255); the latest value wins, at most one write per 60 ms */
    fun setMaster(value: Int) {
        if (master == null) return
        masterWant = value.coerceIn(0, 255)
        if (masterJob?.isActive == true) return
        masterJob = scope.launch {
            while (true) {
                val v = masterWant ?: break
                masterWant = null
                var ok = true
                for (e in master ?: break) if (request("set.1 event.$e.value=$v", 800).none { it.kind == '*' }) ok = false
                // only what the Forge confirmed; before, a lost write still showed as the new master
                if (ok) masterValue = v
                else android.util.Log.w("ForgeVol", "setMaster $v: no confirmation (quiet=$quiet status=$status), master stays $masterValue")
                notifyState()
                delay(60)
            }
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
        quiet = boot || (quiet && System.currentTimeMillis() - lastRaw < 3000)
        if (quiet != wasQuiet) android.util.Log.i("ForgeSvc", "quiet $quiet (line)")
        send(data, own = false)
    }
    @Volatile private var lastRaw = 0L
    /** raw bytes of the GUI (bootloader): the service keeps quiet */
    fun guiWriteRaw(data: ByteArray) {
        // gui#64: the bootloader probe of the GUI on connecting; only a Forge the host cannot talk to may sit
        // in its bootloader (an update that failed): then the port is released and the GUI talks to it directly
        if (viaHost) { if (status == Status.NO_ANSWER) startDirect(null); return }
        if (!quiet) android.util.Log.i("ForgeSvc", "quiet true (raw ${data.size} bytes)")
        quiet = true
        lastRaw = System.currentTimeMillis()
        send(data)
    }
    fun setBaud(baud: Int) { if (!viaHost) runCatching { link?.setBaud(baud) } }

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
                        eventWrites.sent(a.line, own = false)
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
                        l.setBaud(FAST)
                        if (ping()) { request("set.1 system.baud.usb=32", 600); delay(30) }
                        l.setBaud(38400)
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
        val s = new.forTransport(hostMode)
        val levelChanged = s.extLevel != settings.extLevel
        settings = s
        Settings.save(this, s)
        volume?.apply(s)
        applySpeed(s)
        if (levelChanged) level?.onConfig()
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
        settings = loaded.forTransport(hostMode)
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
        }
        applySpeed(settings)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        connect()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        instance = null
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

        /** starts the service in the foreground; only with the USB permission or the host service (gui#64) (Android 14+ needs it for
         * the type connectedDevice, and a foreground start must reach startForeground) */
        fun start(ctx: Context): Boolean {
            if (!permitted(ctx) && !HostLink.available(ctx)) return false
            val i = Intent(ctx, ForgeService::class.java)
            return runCatching { if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i) }.isSuccess
        }
    }
}
