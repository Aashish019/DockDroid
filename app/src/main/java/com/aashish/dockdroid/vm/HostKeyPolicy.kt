package com.aashish.dockdroid.vm

/**
 * SSH host-key policy for the guest connection.
 *
 * The public guest image contains NO SSH host keys (a baked-in host
 * private key would be shared by every install). Host keys are
 * generated inside the guest on first boot, so they differ per
 * install and change again if the image is re-provisioned. A strict
 * pinned known_hosts would then permanently break SSH after a
 * reinstall/new image.
 *
 * Policy: accept-new (and accept-changed, updating known_hosts)
 * ONLY for the loopback VM endpoint 127.0.0.1:<sshHostPort> — QEMU
 * hostfwd bound to 127.0.0.1, our own guest, no network attacker
 * model beyond other apps on the phone racing the port while the VM
 * is stopped. Any non-loopback host or unexpected port is rejected:
 * there is no such connection in this app, and silently accepting
 * host keys elsewhere would be a real vulnerability.
 *
 * Every acceptance is logged by the caller (DockerController) so a
 * changed key is visible, never silent.
 */
object HostKeyPolicy {

    enum class Decision { ACCEPT_AND_UPDATE_KNOWN_HOSTS, REJECT }

    fun decide(host: String, port: Int, expectedSshHostPort: Int): Decision =
        if (host == "127.0.0.1" && port == expectedSshHostPort) {
            Decision.ACCEPT_AND_UPDATE_KNOWN_HOSTS
        } else {
            Decision.REJECT
        }

    fun logMessage(host: String, port: Int, decision: Decision): String =
        when (decision) {
            Decision.ACCEPT_AND_UPDATE_KNOWN_HOSTS ->
                "SSH host key for $host:$port is new or changed; " +
                    "accepting and updating known_hosts. Expected after " +
                    "first boot / reinstall: the guest image ships no " +
                    "host keys and generates them on first boot."
            Decision.REJECT ->
                "SSH host key for $host:$port rejected: only the " +
                    "loopback VM endpoint may use accept-new."
        }
}
