package io.github.psych0d0g.forgedsp.service

/**
 * The host service of the head unit ROM (gui#64): which way the app talks to the Forge, and what becomes
 * of each line of the GUI on that way. Without Android classes, for the unit tests.
 */
enum class TransportKind { HOST, USB }

object TransportChoice {
    /** the host service when the ROM has it (resolvable) and granted the app its permission; else USB-serial */
    fun choose(hostResolvable: Boolean, permissionGranted: Boolean): TransportKind =
        if (hostResolvable && permissionGranted) TransportKind.HOST else TransportKind.USB
}

object HostLines {
    sealed class Action {
        /** goes to IForgeHost.command */
        data class Forward(val line: String, val timeoutMs: Int) : Action()
        /** the rate: the host service keeps it (the line is not sent) */
        object Drop : Action()
        /** system.boot: release the port, then on over USB directly (firmware update) */
        data class Direct(val line: String) : Action()
        /** nothing to send (an empty line ends the Forge's line buffer; the host service does that itself) */
        object Skip : Action()
    }

    private val BAUD = Regex("""^set\.\d+\s+system\.baud\.usb""", RegexOption.IGNORE_CASE)
    private val BOOT = Regex("""^set\.\d+\s+system\.boot""", RegexOption.IGNORE_CASE)

    /** a wildcard answer comes in many lines: the host service collects them up to its timeout */
    const val TIMEOUT_MS = 1500
    const val TIMEOUT_WILD_MS = 4000

    fun classify(line: String): Action {
        val l = line.trim()
        if (l.isEmpty()) return Action.Skip
        if (BAUD.containsMatchIn(l)) return Action.Drop
        if (BOOT.containsMatchIn(l)) return Action.Direct(l)
        val wild = Line.requestRegister(l)?.endsWith("*") == true
        return Action.Forward(l, if (wild) TIMEOUT_WILD_MS else TIMEOUT_MS)
    }

    /** the error line for the GUI when the host refuses a line: "!.N reg why", N from the request (default 1) */
    fun refusal(line: String, why: String): String {
        val m = Regex("""^\s*(?:get|set)\.(\d+)\s+([^=\s]+)""").find(line)
        return "!.${m?.groupValues?.get(1) ?: "1"} ${m?.groupValues?.get(2) ?: "?"} $why"
    }

    /** wait before binding the host service again after a failed bind (attempt 0, 1, …): 1 s doubling up to 30 s.
     *  With the host service present the app never falls back to USB (it would take the port from the ROM). */
    fun rebindDelayMs(attempt: Int): Long = (1000L shl attempt.coerceIn(0, 5)).coerceAtMost(30_000L)

    /** IForgeHost.getState / onState -> status of the service: 0 NO_DEVICE, 1 TAKEN, 2 NO_ANSWER, 3 ONLINE */
    fun status(state: Int): ForgeService.Status = when (state) {
        3 -> ForgeService.Status.ONLINE
        2 -> ForgeService.Status.NO_ANSWER
        1 -> ForgeService.Status.CONNECTING   // the port is held elsewhere (or released for an update)
        else -> ForgeService.Status.SEARCHING
    }
}

/** bytes of the GUI into whole lines (a write may end mid-line); CR and LF end a line */
class LineSplitter {
    private val buf = StringBuilder()
    fun feed(data: ByteArray): List<String> {
        val out = mutableListOf<String>()
        for (x in data) {
            val c = (x.toInt() and 0xFF).toChar()
            if (c == '\n' || c == '\r') {
                if (buf.isNotEmpty()) { out.add(buf.toString()); buf.setLength(0) } else if (c == '\n') out.add("")
            } else if (buf.length < 4096) buf.append(c)
        }
        return out
    }
    fun clear() = buf.setLength(0)
}
