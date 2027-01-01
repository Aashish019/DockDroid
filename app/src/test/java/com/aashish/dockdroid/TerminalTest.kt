package com.aashish.dockdroid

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
    fun `quick commands and ctrl c`() {
        assertTrue("docker ps" in TerminalCommands.QUICK)
        assertTrue("df -h" in TerminalCommands.QUICK)
        assertEquals(0x03.toByte(), TerminalCommands.CTRL_C)
    }
}
