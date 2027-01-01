package com.aashish.dockdroid

import com.aashish.dockdroid.vm.LogText
import com.aashish.dockdroid.vm.TerminalBuffer
import com.aashish.dockdroid.vm.TerminalCommands
import com.aashish.dockdroid.vm.TerminalText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalTest {

    @Test
    fun `ansi escapes stripped`() {
        assertEquals(
            "hello world",
            TerminalText.stripAnsi("\u001B[1;32mhello\u001B[0m world"),
        )
        assertEquals(
            "title",
            TerminalText.stripAnsi("\u001B]0;window title\u0007title"),
        )
        assertEquals(
            "a\nb",
            TerminalText.stripAnsi("a\r\nb"),
        )
    }

    @Test
    fun `carriage return redraw keeps final segment`() {
        assertEquals(
            "Downloading 100%",
            TerminalText.stripAnsi("Downloading 10%\rDownloading 100%"),
        )
    }

    @Test
    fun `buffer caps lines and keeps partial prompt`() {
        val buffer = TerminalBuffer(maxLines = 3, maxChars = 10_000)
        buffer.append("one\ntwo\nthree\nfour\n")
        buffer.append("docker@alpine:~$ ")
        assertEquals(3, buffer.lineCount())
        assertEquals(
            "two\nthree\nfour\ndocker@alpine:~$ ",
            buffer.snapshot(),
        )
        buffer.clear()
        assertEquals("", buffer.snapshot())
    }

    @Test
    fun `buffer hard char cap`() {
        val buffer = TerminalBuffer(maxLines = 100, maxChars = 20)
        buffer.append("0123456789\n0123456789\n0123456789\n")
        assertTrue(buffer.snapshot().length <= 20)
    }

    @Test
    fun `split crlf across chunks keeps the line`() {
        // Author review 2027-01-01: per-chunk stripAnsi treated
        // a trailing '\r' as redraw and lost the line when
        // "\r\n" split between reads.
        val buffer = TerminalBuffer()
        buffer.append("hello\r")
        buffer.append("\nworld\r\n")
        assertEquals("hello\nworld\n", buffer.snapshot())
    }

    @Test
    fun `split redraw across chunks replaces segment`() {
        val buffer = TerminalBuffer()
        buffer.append("Downloading 10%\r")
        buffer.append("Downloading 100%\n")
        assertEquals("Downloading 100%\n", buffer.snapshot())
    }

    @Test
    fun `split ansi csi across chunks`() {
        val buffer = TerminalBuffer()
        buffer.append("\u001B[1;3")
        buffer.append("2mhello\u001B[")
        buffer.append("0m world\n")
        assertEquals("hello world\n", buffer.snapshot())
    }

    @Test
    fun `split osc across chunks`() {
        val buffer = TerminalBuffer()
        buffer.append("\u001B]0;window ti")
        buffer.append("tle\u0007prompt$ ")
        assertEquals("prompt$ ", buffer.snapshot())
        // OSC terminated by ESC \ split between the two chars.
        val buffer2 = TerminalBuffer()
        buffer2.append("\u001B]0;title\u001B")
        buffer2.append("\\after\n")
        assertEquals("after\n", buffer2.snapshot())
    }

    @Test
    fun `char by char chunks equal whole chunk`() {
        val text = "\u001B[32mok\u001B[0m\r\nprogress 10%\rprogress 100%\r\ndone"
        val whole = TerminalBuffer().apply { append(text) }
        val drip = TerminalBuffer()
        for (ch in text) drip.append(ch.toString())
        assertEquals(whole.snapshot(), drip.snapshot())
        assertEquals("ok\nprogress 100%\ndone", drip.snapshot())
    }

    @Test
    fun `log display strips grub menu ansi garbage`() {
        // Author screenshot 2027-01-01: GRUB menu cursor
        // addressing/colours rendered as "[01;01H[36m..." in
        // the Logs tab. Words must survive, escapes must not.
        val raw = "BdsDxe: starting Boot0001\r\n" +
            "\u001B[2J\u001B[01;01H\u001B[36m\u001B[40m" +
            "GNU GRUB  version 2.12" +
            "\u001B[04;22H\u001B[32mAlpine Linux" +
            "\u001B[23;26HThe highlighted entry will be " +
            "executed automatically in 1s.\r\n" +
            "Linux version 6.12\r\n"
        val cleaned = LogText.cleanForDisplay(raw)
        assertTrue(cleaned.contains("BdsDxe: starting Boot0001"))
        assertTrue(cleaned.contains("GNU GRUB  version 2.12"))
        assertTrue(cleaned.contains("Alpine Linux"))
        assertTrue(cleaned.contains("executed automatically in 1s."))
        assertTrue(cleaned.contains("Linux version 6.12"))
        assertTrue(!cleaned.contains("\u001B"))
        assertTrue(!cleaned.contains("[01;01H"))
        assertTrue(!cleaned.contains("[36m"))
    }

    @Test
    fun `log display strips orphan csi fragment from tail truncation`() {
        // takeLast() can cut the ESC off a sequence at the
        // start of the tail, leaving "[01;01H" behind.
        assertEquals(
            "hello\n",
            LogText.cleanForDisplay("[2J[01;01Hhello\n"),
        )
        // Bracketed text later in the log is real content.
        assertEquals(
            "ok [2J not an escape\n",
            LogText.cleanForDisplay("ok [2J not an escape\n"),
        )
        assertEquals("", LogText.cleanForDisplay(""))
    }

    @Test
    fun `log display drops stray control chars keeps tab`() {
        assertEquals(
            "a\tb\n",
            LogText.cleanForDisplay("a\u0007\u0008\tb\u007F\n"),
        )
    }

    @Test
    fun `quick commands and ctrl c`() {
        assertTrue("docker ps" in TerminalCommands.QUICK)
        assertTrue("df -h" in TerminalCommands.QUICK)
        assertEquals(0x03.toByte(), TerminalCommands.CTRL_C)
    }
}
