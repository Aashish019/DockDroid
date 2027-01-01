package com.aashish.dockdroid

import com.aashish.dockdroid.vm.GuestSshForwarding
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Runtime heal for Alpine's shipped `AllowTcpForwarding no`,
 * which refuses the app proxy's SSH direct-tcpip channels
 * (author review 2027-01-01). The echo-tunnel proxy test
 * cannot catch sshd policy — these tests pin the heal command
 * construction; the live test channel in
 * DockerController.verifyProxyForwarding is the on-device proof.
 */
class GuestSshForwardingTest {

    @Test
    fun `heal command rewrites all forwarding lines to local`() {
        val cmd = GuestSshForwarding.healCommand()
        // sed rewrites commented and uncommented lines alike
        // (sshd uses the first obtained value).
        assertTrue(cmd.contains("sed -i"))
        assertTrue(
            cmd.contains(
                "'s/^#\\?AllowTcpForwarding.*/AllowTcpForwarding local/'"
            )
        )
        assertTrue(cmd.contains("/etc/ssh/sshd_config"))
        // Append fallback when no line exists at all.
        assertTrue(cmd.contains("tee -a /etc/ssh/sshd_config"))
    }

    @Test
    fun `heal command validates and reloads not restarts`() {
        val cmd = GuestSshForwarding.healCommand()
        assertTrue(cmd.contains("sudo sshd -t"))
        // Reload = SIGHUP, existing sessions survive; pidfile
        // fallback if the OpenRC script has no reload.
        assertTrue(cmd.contains("rc-service sshd reload"))
        assertTrue(cmd.contains("kill -HUP"))
        assertFalse(cmd.contains("rc-service sshd restart"))
        assertFalse(cmd.contains("rc-service sshd stop"))
    }

    @Test
    fun `heal command is idempotent with ok short circuit`() {
        val cmd = GuestSshForwarding.healCommand()
        // Already-local (and no conflicting line) => SSH-FWD-OK,
        // no edit, no reload.
        assertTrue(cmd.contains("echo SSH-FWD-OK"))
        assertTrue(cmd.contains("(no|yes|remote|all)"))
        assertTrue(cmd.contains("echo SSH-FWD-HEALED"))
    }

    @Test
    fun `heal output parsing`() {
        assertTrue(GuestSshForwarding.wasHealed("SSH-FWD-HEALED\n"))
        assertFalse(GuestSshForwarding.wasHealed("SSH-FWD-OK\n"))
        assertTrue(GuestSshForwarding.isConfirmed("SSH-FWD-OK"))
        assertTrue(GuestSshForwarding.isConfirmed("noise\nSSH-FWD-HEALED"))
        assertFalse(GuestSshForwarding.isConfirmed(""))
        assertFalse(GuestSshForwarding.isConfirmed("sed: error"))
    }
}
