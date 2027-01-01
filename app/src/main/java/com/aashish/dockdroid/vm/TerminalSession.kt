package com.aashish.dockdroid.vm

/**
 * Pure helpers for the in-app terminal.
 *
 * The terminal is a real interactive SSH shell channel (JSch
 * "shell" with a pty) into the guest as the docker user — see
 * DockerController.openShell. Output rendering is deliberately
 * simple: ANSI escape sequences are stripped and text is shown
 * monospace. A full VT100 emulator (cursor addressing, colours,
 * alternate screen for vim/top) is out of scope; full-screen
 * programs will look garbled, line-oriented commands
 * (docker ps, df -h, logs) read fine.
 */
object TerminalText {
    // CSI sequences: ESC [ params final-byte; OSC: ESC ] ... BEL
    // or ESC \; plus other two-char escapes and charset selects.
    private val CSI = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val OSC = Regex("\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)")
    private val ESC_OTHER = Regex("\u001B(?:\\([A-Za-z0-9]|[=>M78c])")

    /**
     * Strip ANSI escapes and normalise line endings for display.
     * Carriage returns (progress redraws) collapse to the last
     * segment of the line, so `docker pull` progress does not
     * flood the buffer with every intermediate state.
     */
    fun stripAnsi(text: String): String {
        var out = OSC.replace(text, "")
        out = CSI.replace(out, "")
        out = ESC_OTHER.replace(out, "")
        out = out.replace("\r\n", "\n")
        // split("\n"), not lines(): lines() also splits on bare
        // \r, which would keep every progress redraw segment.
        return out.split("\n").joinToString("\n") { line ->
            // Bare \r = redraw same line; keep only final segment.
            line.substringAfterLast('\r')
        }
    }
}

/**
 * Bounded terminal output buffer: keeps at most [maxLines]
 * lines (and a hard char cap) so a chatty command cannot OOM
 * the app. Thread-safe; the SSH reader thread appends while
 * the UI reads snapshots. Pure, unit-tested.
 *
 * Decoding is STATEFUL across chunks (author review
 * 2027-01-01): the reader gets arbitrary byte-chunk boundaries,
 * so "\r\n" can split between reads (old per-chunk stripAnsi
 * treated the trailing "\r" as a redraw and lost the line),
 * and ANSI CSI/OSC sequences can split mid-sequence. This
 * buffer therefore runs a small state machine over the char
 * stream: escape state, pending-CR state, and the current
 * partial line all persist between append() calls.
 *  - "\r" then "\n" (even split across chunks) = one newline.
 *  - "\r" then printable text = redraw: partial line replaced.
 *  - CSI (ESC [ ... final), OSC (ESC ] ... BEL / ESC \), charset
 *    selects (ESC ( X) and two-char escapes are consumed even
 *    when split across chunks.
 */
class TerminalBuffer(
    private val maxLines: Int = MAX_LINES,
    private val maxChars: Int = MAX_CHARS,
) {
    private val lines = ArrayDeque<String>()
    private var partial = StringBuilder()

    private enum class DecodeState { NORMAL, ESC, CSI, OSC, OSC_ESC, CHARSET }

    private var decodeState = DecodeState.NORMAL

    /** Saw '\r'; next char decides newline vs redraw. */
    private var pendingCr = false

    @Synchronized
    fun append(chunk: String) {
        for (ch in chunk) {
            when (decodeState) {
                DecodeState.NORMAL -> appendNormal(ch)
                DecodeState.ESC -> decodeState = when (ch) {
                    '[' -> DecodeState.CSI
                    ']' -> DecodeState.OSC
                    '(' -> DecodeState.CHARSET
                    else -> DecodeState.NORMAL // two-char escape
                }
                DecodeState.CSI -> {
                    // Parameter/intermediate bytes 0x20-0x3F, then
                    // one final byte 0x40-0x7E ends the sequence.
                    if (ch in '@'..'~') decodeState = DecodeState.NORMAL
                }
                DecodeState.OSC -> decodeState = when (ch) {
                    '\u0007' -> DecodeState.NORMAL
                    '\u001B' -> DecodeState.OSC_ESC
                    else -> DecodeState.OSC
                }
                DecodeState.OSC_ESC -> decodeState =
                    if (ch == '\\') DecodeState.NORMAL else DecodeState.OSC
                DecodeState.CHARSET -> decodeState = DecodeState.NORMAL
            }
        }
        while (lines.size > maxLines) lines.removeFirst()
        // Hard cap even for one gigantic line / partial prompt.
        while (totalChars() > maxChars && lines.isNotEmpty()) {
            lines.removeFirst()
        }
        if (partial.length > maxChars) {
            partial.delete(0, partial.length - maxChars)
        }
    }

    private fun appendNormal(ch: Char) {
        when (ch) {
            '\u001B' -> decodeState = DecodeState.ESC
            '\r' -> {
                // A second bare '\r' redraws again; the line is
                // replaced when the next printable char arrives.
                pendingCr = true
            }
            '\n' -> {
                // CRLF (pendingCr) and bare LF both end the line
                // exactly once — no line lost on a split CRLF.
                pendingCr = false
                lines.addLast(partial.toString())
                partial = StringBuilder()
            }
            else -> {
                if (pendingCr) {
                    // Redraw: discard the previous segment.
                    partial = StringBuilder()
                    pendingCr = false
                }
                partial.append(ch)
            }
        }
    }

    @Synchronized
    fun snapshot(): String =
        (lines + partial.toString()).joinToString("\n")

    @Synchronized
    fun clear() {
        lines.clear()
        partial = StringBuilder()
        decodeState = DecodeState.NORMAL
        pendingCr = false
    }

    @Synchronized
    fun lineCount(): Int = lines.size

    private fun totalChars(): Int =
        lines.sumOf { it.length + 1 } + partial.length

    companion object {
        const val MAX_LINES = 2_000
        const val MAX_CHARS = 256 * 1024
    }
}

/** Quick-command chips shown above the terminal input. */
object TerminalCommands {
    val QUICK: List<String> = listOf(
        "docker ps",
        "docker images",
        "df -h",
        "free -m",
        "uptime",
    )

    /** Bytes for Ctrl-C (ETX) on a pty. */
    const val CTRL_C: Byte = 0x03
}
