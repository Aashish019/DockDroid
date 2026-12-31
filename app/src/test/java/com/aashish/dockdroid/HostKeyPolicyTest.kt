package com.aashish.dockdroid

import com.aashish.dockdroid.vm.HostKeyPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostKeyPolicyTest {

    @Test
    fun `loopback VM endpoint accepts new or changed host key`() {
        // Guest host keys generate on first boot (none baked into the
        // public image), so reinstall/new image must not break SSH.
        assertEquals(
            HostKeyPolicy.Decision.ACCEPT_AND_UPDATE_KNOWN_HOSTS,
            HostKeyPolicy.decide("127.0.0.1", 2222, expectedSshHostPort = 2222),
        )
    }

    @Test
    fun `non-loopback host is rejected`() {
        assertEquals(
            HostKeyPolicy.Decision.REJECT,
            HostKeyPolicy.decide("192.168.1.10", 2222, expectedSshHostPort = 2222),
        )
        assertEquals(
            HostKeyPolicy.Decision.REJECT,
            HostKeyPolicy.decide("example.com", 22, expectedSshHostPort = 2222),
        )
        assertEquals(
            HostKeyPolicy.Decision.REJECT,
            HostKeyPolicy.decide("localhost", 2222, expectedSshHostPort = 2222),
        )
    }

    @Test
    fun `unexpected loopback port is rejected`() {
        assertEquals(
            HostKeyPolicy.Decision.REJECT,
            HostKeyPolicy.decide("127.0.0.1", 22, expectedSshHostPort = 2222),
        )
    }

    @Test
    fun `acceptance is logged with reason`() {
        val msg = HostKeyPolicy.logMessage(
            "127.0.0.1", 2222,
            HostKeyPolicy.Decision.ACCEPT_AND_UPDATE_KNOWN_HOSTS,
        )
        assertTrue(msg.contains("new or changed"))
        assertTrue(msg.contains("known_hosts"))
    }
}
