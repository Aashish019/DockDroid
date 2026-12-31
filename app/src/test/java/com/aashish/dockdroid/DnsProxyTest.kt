package com.aashish.dockdroid

import com.aashish.dockdroid.vm.DnsPacket
import com.aashish.dockdroid.vm.DnsProxyState
import com.aashish.dockdroid.vm.GuestDns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsProxyTest {

    /** Minimal A query for registry-1.docker.io, id 0x1234, RD set. */
    private fun query(): ByteArray {
        val name = "registry-1.docker.io"
        val labels = name.split(".")
        val bytes = mutableListOf<Byte>()
        bytes += listOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00).map { it.toByte() }
        for (label in labels) {
            bytes += label.length.toByte()
            label.forEach { bytes += it.code.toByte() }
        }
        bytes += 0
        bytes += listOf(0x00, 0x01, 0x00, 0x01).map { it.toByte() } // A IN
        return bytes.toByteArray()
    }

    @Test
    fun `parses query header and question`() {
        val q = query()
        val header = DnsPacket.parseHeader(q)
        assertNotNull(header)
        assertEquals(0x1234, header!!.id)
        assertFalse(header.isResponse)
        assertFalse(header.truncated)
        assertEquals(1, header.questionCount)
        assertTrue(DnsPacket.isQuery(q))
        assertEquals("registry-1.docker.io", DnsPacket.questionName(q))
        assertEquals(q.size, DnsPacket.questionEnd(q))
    }

    @Test
    fun `rejects malformed and response packets`() {
        assertNull(DnsPacket.parseHeader(byteArrayOf(1, 2, 3)))
        assertFalse(DnsPacket.isQuery(byteArrayOf()))
        val response = query().also { it[2] = 0x81.toByte() } // QR set
        assertTrue(DnsPacket.parseHeader(response)!!.isResponse)
        assertFalse(DnsPacket.isQuery(response))
        val truncatedName = query().copyOf(16)
        assertNull(DnsPacket.questionEnd(truncatedName))
        assertFalse(DnsPacket.isQuery(truncatedName))
    }

    @Test
    fun `servfail echoes id and question with rcode 2`() {
        val q = query()
        val fail = DnsPacket.servfail(q)
        assertNotNull(fail)
        val header = DnsPacket.parseHeader(fail!!)!!
        assertEquals(0x1234, header.id)
        assertTrue(header.isResponse)
        assertEquals(2, fail[3].toInt() and 0x0F)
        assertEquals("registry-1.docker.io", DnsPacket.questionName(fail))
        // Answer/authority/additional counts zeroed.
        assertEquals(0, fail[7].toInt())
        assertNull(DnsPacket.servfail(byteArrayOf(1, 2)))
    }

    @Test
    fun `guest target prefers proxy when bound else patched slirp`() {
        DnsProxyState.reset()
        assertEquals(GuestDns.SLIRP_DNS, DnsProxyState.guestTarget())
        DnsProxyState.udp53Bound = true
        assertEquals(GuestDns.PROXY_DNS, DnsProxyState.guestTarget())
        DnsProxyState.reset()
        assertEquals(GuestDns.SLIRP_DNS, DnsProxyState.guestTarget())
    }
}
