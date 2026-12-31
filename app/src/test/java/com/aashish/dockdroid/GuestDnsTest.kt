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
        // Phone evidence 2026-12-31: 1.1.1.1 lookup timed out during
        // nginx deploy; slirp 10.0.2.3 worked in the Termux reference.
        assertEquals("10.0.2.3", GuestDns.SLIRP_DNS)
        assertEquals("10.0.2.3", VmConfig.DEFAULT.guestDns)
    }

    @Test
    fun `needsHeal detects legacy pin only`() {
        assertTrue(GuestDns.needsHeal("nameserver 1.1.1.1\n"))
        assertTrue(GuestDns.needsHeal("# comment\n  nameserver 1.1.1.1 \n"))
        assertFalse(GuestDns.needsHeal("nameserver 10.0.2.3\n"))
        assertFalse(GuestDns.needsHeal(""))
        // Not a nameserver line / different address: no heal.
        assertFalse(GuestDns.needsHeal("# nameserver 1.1.1.1\n"))
        assertFalse(GuestDns.needsHeal("nameserver 1.1.1.10\n"))
    }

    @Test
    fun `heal command rewrites both files only when legacy pin present`() {
        val cmd = GuestDns.healCommand()
        assertTrue(cmd.contains("grep -qsE"))
        assertTrue(cmd.contains("/etc/resolv.conf /etc/resolv.conf.head"))
        assertTrue(cmd.contains("sudo tee /etc/resolv.conf.head"))
        assertTrue(cmd.contains("sudo tee /etc/resolv.conf"))
        assertTrue(cmd.contains("nameserver 10.0.2.3"))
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
        assertTrue(hint != null && hint.contains("10.0.2.3"))
        assertNull(GuestDns.deployErrorHint("manifest unknown"))
        assertNull(GuestDns.deployErrorHint(""))
    }
}
