package io.github.psych0d0g.forgedsp.service

/**
 * The set lines on their way to the Forge, of the service, the GUI and other apps (#54, #58). The Forge
 * answers one line after the other, so a "*" (or "!") belongs to the oldest open set of its register:
 *  - whoever sent that line gets the answer; before, a set of the service took the confirmation of a GUI
 *    write to the same register and the GUI ran into its timeout (#58);
 *  - "*" carries no value, the value of the line that went out counts (#54);
 *  - several sets of one register may be on their way at once (#61).
 * Without Android classes, for the unit tests.
 */
class SetWrites<W : Any>(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    /** waiter: the request of the service or of another app that waits for the answer, null = the GUI's line */
    class Write<W>(val device: Int, val register: String, val value: Int?, val own: Boolean, val waiter: W?, val at: Long) {
        /** the request still waits: its line does not get too old */
        @Volatile var waiting = waiter != null
    }
    private val open = ArrayDeque<Write<W>>()

    /** lines about to go out; own: written by the service itself. waiters: for the set lines, in order */
    @Synchronized fun sent(text: String, own: Boolean, waiters: List<W> = emptyList()) {
        var n = 0
        for (l in text.split('\r', '\n')) {
            val m = SET.find(l) ?: continue
            open.addLast(Write(m.groupValues[1].toIntOrNull() ?: continue, m.groupValues[2],
                m.groupValues[3].trim().toIntOrNull(), own, waiters.getOrNull(n++), now()))
        }
    }

    /** an answer line: the write it belongs to, null = none known */
    @Synchronized fun answered(l: Line): Write<W>? {
        if (l.kind != '*' && l.kind != '!') return null
        // a write whose answer got lost must not take a later one
        val t = now()
        open.removeAll { !it.waiting && t - it.at > KEEP_MS }
        val i = open.indexOfFirst { it.device == l.device && it.register == l.register }
        return if (i < 0) null else open.removeAt(i)
    }

    /** the request gave up; an answer that comes late is still its own */
    @Synchronized fun gaveUp(w: W) { for (x in open) if (x.waiter === w) x.waiting = false }

    @Synchronized fun clear() = open.clear()

    companion object {
        /** as long as the GUI waits for an answer (protocol/client.ts) */
        const val KEEP_MS = 1500L
        // the value may be followed by the checksum ";XX"
        private val SET = Regex("""^\s*set\.(\d+)\s+([^\s=]+)=([^;]*)""")
    }
}
