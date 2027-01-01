package com.aashish.dockdroid

import com.aashish.dockdroid.vm.QmpChannel
import com.aashish.dockdroid.vm.QmpClient
import com.aashish.dockdroid.vm.QmpNotConnectedException
import com.aashish.dockdroid.vm.QmpPowerdownOutcome
import com.aashish.dockdroid.vm.ShutdownPolicy
import com.aashish.dockdroid.vm.VmStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Regression tests for the phone bug of 2027-01-01: QmpClient set
 * LocalSocket.soTimeout BEFORE connect(). Android's LocalSocket
 * only creates its fd in connect(), so every QMP call threw
 * IOException("socket not created") — breaking savevm,
 * hostfwd_add, and system_powerdown (Stop VM killed QEMU
 * uncleanly). LocalSocket cannot run on the JVM, so these tests
 * drive QmpClient through a fake [QmpChannel] that records call
 * order and can fail setup the way the real socket did.
 */
class QmpClientTest {

    private class FakeChannel(
        private val replies: String = "",
        private val connectError: IOException? = null,
        private val timeoutError: IOException? = null,
    ) : QmpChannel {
        val calls = mutableListOf<String>()
        val written = ByteArrayOutputStream()

        override fun connect() {
            calls += "connect"
            connectError?.let { throw it }
        }

        override fun setSoTimeout(timeoutMs: Int) {
            calls += "setSoTimeout($timeoutMs)"
            timeoutError?.let { throw it }
        }

        override val inputStream: InputStream
            get() {
                calls += "inputStream"
                return ByteArrayInputStream(replies.toByteArray())
            }

        override val outputStream: OutputStream
            get() {
                calls += "outputStream"
                return written
            }

        override fun close() {
            calls += "close"
        }
    }

    private fun client(channel: FakeChannel) =
        QmpClient(File("/tmp/qmp.sock")) { channel }

    @Test
    fun `connect happens before soTimeout and stream access`() {
        val channel = FakeChannel()
        QmpClient.openChannel(channel, 10_000, "/tmp/qmp.sock")
        assertEquals(listOf("connect", "setSoTimeout(10000)"), channel.calls)
    }

    @Test
    fun `execute connects before soTimeout and streams`() = runBlocking {
        val channel = FakeChannel(
            replies = """
                {"QMP":{"version":{},"capabilities":[]}}
                {"return":{}}
                {"return":{}}
            """.trimIndent() + "\n"
        )
        client(channel).systemPowerdown()
        assertEquals(
            listOf("connect", "setSoTimeout(10000)", "inputStream", "outputStream", "close"),
            channel.calls,
        )
        assertTrue(channel.written.toString().contains("system_powerdown"))
    }

    @Test
    fun `connect failure maps to never-connected outcome`() {
        val channel = FakeChannel(connectError = IOException("socket not created"))
        val e = assertThrows(QmpNotConnectedException::class.java) {
            QmpClient.openChannel(channel, 10_000, "/tmp/qmp.sock")
        }
        assertTrue(e.message!!.contains("socket not created"))
        // soTimeout must not be touched on an unconnected socket.
        assertEquals(listOf("connect"), channel.calls)
        // stopVm() maps QmpNotConnectedException to NEVER_CONNECTED:
        // short grace, never the accepted/rejected graces.
        assertEquals(
            ShutdownPolicy.SHORT_GRACE_MS,
            ShutdownPolicy.graceMs(VmStatus.READY, QmpPowerdownOutcome.NEVER_CONNECTED),
        )
    }

    @Test
    fun `soTimeout setup failure also maps to never-connected`() = runBlocking {
        val channel = FakeChannel(timeoutError = IOException("socket not created"))
        assertThrows(QmpNotConnectedException::class.java) {
            runBlocking { client(channel).systemPowerdown() }
        }
        assertEquals(listOf("connect", "setSoTimeout(10000)", "close"), channel.calls)
        assertEquals(
            ShutdownPolicy.SHORT_GRACE_MS,
            ShutdownPolicy.graceMs(VmStatus.RUNNING, QmpPowerdownOutcome.NEVER_CONNECTED),
        )
    }
}
