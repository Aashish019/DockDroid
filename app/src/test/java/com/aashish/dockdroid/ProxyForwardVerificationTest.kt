package com.aashish.dockdroid

import com.aashish.dockdroid.vm.PortForwardMessages
import com.aashish.dockdroid.vm.ProxyForwardVerification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Author review 2027-01-01: verifyProxyForwarding falls back
 * to guest :22 when the target port is not listening; the UI
 * must not still say "test channel OK" for that outcome.
 */
class ProxyForwardVerificationTest {

    @Test
    fun `target listening says test channel OK`() {
        val message = PortForwardMessages.proxyForwarding(
            hostPort = 8081,
            guestPort = 8081,
            verification = ProxyForwardVerification.TargetListening(
                note = "test channel to guest 8081 opened OK",
            ),
        )
        assertEquals(
            "Forwarding 8081 → guest 8081 " +
                "(app proxy, test channel OK; QEMU " +
                "dynamic forward failed)",
            message,
        )
    }

    @Test
    fun `target not listening does not claim test channel OK`() {
        val verification =
            ProxyForwardVerification.TargetNotListening(
                note = "forwarding verified via guest sshd :22",
                guestPort = 8081,
            )
        val message = PortForwardMessages.proxyForwarding(
            hostPort = 8081,
            guestPort = 8081,
            verification = verification,
        )
        assertTrue(
            message.contains(
                "nothing is listening on guest port 8081 yet"
            )
        )
        assertTrue(message.startsWith("Forward ready"))
        assertFalse(message.contains("test channel OK"))
        assertEquals(8081, verification.guestPort)
    }

    @Test
    fun `forwarding refused saves for next start with real error`() {
        val message = PortForwardMessages.savedForNextStart(
            hostPort = 8081,
            guestPort = 8081,
            errorMessage = "channel refused",
        )
        assertEquals(
            "Saved 8081 → guest 8081. " +
                "It will apply next time the VM starts " +
                "(app proxy failed: channel refused)",
            message,
        )
        assertFalse(message.contains("test channel OK"))
    }
}
