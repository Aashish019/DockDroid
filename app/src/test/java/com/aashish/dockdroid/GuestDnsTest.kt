package com.aashish.dockdroid

import com.aashish.dockdroid.vm.GuestDns
import com.aashish.dockdroid.vm.VmConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestDnsTest {

    @Test
    fun `default guest dns is slirp forwarder not public resolver`() {
        // Phone evidence 2026-12-31: 1.1.1.1 AND unpatched 10.0.2.3
        // both timed out in-app (Termux libslirp reads Termux's
        // private resolv.conf). DHCP still offers 10.0.2.3 (dns=
        // cannot be the 10.0.2.2 proxy — QEMU rejects it); the heal
        // retargets resolv.conf to the live path.
        assertEquals("10.0.2.3", GuestDns.SLIRP_DNS)
        assertEquals("10.0.2.2", GuestDns.PROXY_DNS)
        assertEquals("10.0.2.3", VmConfig.DEFAULT.guestDns)
    }

    @Test
    fun `needsHeal detects anything not already at target`() {
        assertTrue(GuestDns.needsHeal("nameserver 1.1.1.1\n"))
        assertTrue(GuestDns.needsHeal("# comment\n  nameserver 1.1.1.1 \n"))
        assertFalse(GuestDns.needsHeal("nameserver 10.0.2.3\n"))
        // The other live path is also healed to the current target.
        assertTrue(GuestDns.needsHeal("nameserver 10.0.2.3\n", GuestDns.PROXY_DNS))
        assertTrue(GuestDns.needsHeal("nameserver 10.0.2.2\n", GuestDns.SLIRP_DNS))
        assertFalse(GuestDns.needsHeal("nameserver 10.0.2.2\n", GuestDns.PROXY_DNS))
        assertTrue(GuestDns.needsHeal(""))
        assertTrue(GuestDns.needsHeal("# nameserver 10.0.2.3\n"))
        assertTrue(GuestDns.needsHeal("nameserver 10.0.2.30\n"))
    }

    @Test
    fun `heal command rewrites both files only when legacy pin present`() {
        val cmd = GuestDns.healCommand()
        assertTrue(cmd.contains("grep -qsE"))
        assertTrue(cmd.contains("/etc/resolv.conf &&"))
        assertTrue(cmd.contains("/etc/resolv.conf.head; then"))
        assertTrue(cmd.contains("sudo tee /etc/resolv.conf.head"))
        assertTrue(cmd.contains("sudo tee /etc/resolv.conf"))
        assertTrue(cmd.contains("nameserver 10.0.2.3"))
        val proxyCmd = GuestDns.healCommand(GuestDns.PROXY_DNS)
        assertTrue(proxyCmd.contains("nameserver 10.0.2.2"))
        assertTrue(cmd.contains("echo DNS-HEALED"))
        assertTrue(cmd.contains("echo DNS-OK"))
        // The only 1.1.1.1 mention is the grep pattern being healed.
        assertFalse(cmd.contains("nameserver 1.1.1.1"))
    }

    @Test
    fun `wasHealed parses output`() {
        assertTrue(GuestDns.wasHealed("DNS-HEALED\n"))
        assertFalse(GuestDns.wasHealed("DNS-OK\n"))
        assertFalse(GuestDns.wasHealed(""))
    }

    @Test
    fun `deploy error hint only for dns failures`() {
        val phoneError = "failed to resolve reference \"docker.io/" +
            "library/nginx:alpine\": dial tcp: lookup " +
            "registry-1.docker.io on 1.1.1.1:53: i/o timeout"
        val hint = GuestDns.deployErrorHint(phoneError)
        assertTrue(hint != null && hint.contains("10.0.2.2"))
        assertNull(GuestDns.deployErrorHint("manifest unknown"))
        assertNull(GuestDns.deployErrorHint(""))
    }
}

class GuestDnsResolvConfTest {
    @org.junit.Test
    fun `r conf content lists system servers with public fallback`() {
        assertEquals(
            "nameserver 192.168.1.1\nnameserver 8.8.8.8\n",
            GuestDns.resolvConfContent(listOf("192.168.1.1", "8.8.8.8", "192.168.1.1")),
        )
        assertEquals(
            "nameserver 1.1.1.1\nnameserver 8.8.8.8\n",
            GuestDns.resolvConfContent(emptyList()),
        )
        // Junk is filtered, never written into r.conf.
        assertEquals(
            "nameserver 1.1.1.1\nnameserver 8.8.8.8\n",
            GuestDns.resolvConfContent(listOf("evil; rm -rf /")),
        )
    }
}
