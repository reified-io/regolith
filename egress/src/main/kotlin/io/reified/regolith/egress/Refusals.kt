package io.reified.regolith.egress

/**
 * What the proxy says about the names it refuses. The names are the sandbox's to choose, so what one of them
 * can make a log hold is bounded: a name is told once a minute, a sandbox has [MAX_LINES] lines a minute for
 * all of its names, and a name is printed short and in printable characters only. What was left out is
 * counted once the minute is over, with the next refusal of anyone.
 */
internal class Refusals(private val report: (String) -> Unit, private val now: () -> Long = System::nanoTime) {
    private class Window(val who: String, val started: Long) {
        val names = HashSet<String>()
        var skipped = 0
    }

    private val windows = HashMap<String, Window>()

    // the sandbox is part of the key: an address passes to the next one while the old one is still counted.
    @Synchronized
    fun add(sandbox: String?, source: String, name: String, why: String) {
        val who = "sandbox=[$sandbox] source=[$source]"
        val shown = printable(name)
        windows.values.removeIf { it.over().also { over -> if (over && it.skipped > 0) report("Refused: ${it.who} more=[${it.skipped}]") } }
        val window = windows.getOrPut(who) { Window(who, now()) }
        if (shown in window.names) return

        if (window.names.size >= MAX_LINES) {
            window.skipped++
            return
        }
        window.names += shown
        report("Refused: $who name=[$shown] reason=[$why]")
    }

    private fun Window.over(): Boolean = now() - started >= WINDOW_NANOS

    // a newline in a name would otherwise start a line of the sandbox's own.
    private fun printable(name: String): String {
        val cut = name.take(MAX_NAME).map { if (it in ' '..'~') it else '?' }.joinToString("")

        return if (name.length > MAX_NAME) "$cut..." else cut
    }

    private companion object {
        const val WINDOW_NANOS = 60L * 1_000_000_000
        const val MAX_LINES = 30
        const val MAX_NAME = 253
    }
}
