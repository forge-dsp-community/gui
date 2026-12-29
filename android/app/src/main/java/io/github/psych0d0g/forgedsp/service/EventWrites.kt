package io.github.psych0d0g.forgedsp.service

/**
 * Values of the event writes on their way to the Forge (#54). It confirms "set.1 event.N.value=v" with
 * "*.1 event.N.value ok", without the value; so the value of the line that went out is kept until its
 * confirmation. The Forge answers one line after the other: the oldest write of a register is the one
 * confirmed. Without Android classes, for the unit tests.
 */
class EventWrites(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private class Write(val register: String, val value: Int, val own: Boolean, val at: Long)
    private val open = ArrayDeque<Write>()

    /** lines about to go out; own: written by the service itself, which takes over its value on its own */
    @Synchronized fun sent(text: String, own: Boolean) {
        for (l in text.split('\r', '\n')) {
            val m = SET.find(l) ?: continue
            val v = m.groupValues[2].toIntOrNull()?.takeIf { it in 0..255 } ?: continue
            open.addLast(Write(m.groupValues[1], v, own, now()))
        }
    }

    /** an answer line: the value the Forge now has if it confirms a write that was not the service's own */
    @Synchronized fun confirmed(l: Line): Int? {
        if (l.device != 1 || l.kind != '*' && l.kind != '!') return null
        // a write whose answer got lost must not lend its value to a later confirmation
        val t = now()
        open.removeAll { t - it.at > KEEP_MS }
        val i = open.indexOfFirst { it.register == l.register }
        if (i < 0) return null
        val w = open.removeAt(i)
        return w.value.takeIf { l.kind == '*' && !w.own }
    }

    companion object {
        /** as long as the GUI waits for an answer (protocol/client.ts) */
        const val KEEP_MS = 1500L
        // the value may be followed by the checksum ";XX"
        private val SET = Regex("""^\s*set\.1\s+(event\.\d+\.value)=\s*(\d+)\s*(?:;.*)?$""")
    }
}
