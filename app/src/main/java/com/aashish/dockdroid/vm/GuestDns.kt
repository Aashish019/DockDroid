package com.aashish.dockdroid.vm

/**
 * Guest DNS: use QEMU slirp's built-in DNS forwarder at 10.0.2.3,
 * NOT a public resolver pinned directly.
 *
 * Phone evidence (author, 2026-12-31): with guest DNS pinned to
 * 1.1.1.1 (netdev dns=1.1.1.1 + /etc/resolv.conf.head), deploying
 * nginx:alpine in the app failed with
 *   lookup registry-1.docker.io on 1.1.1.1:53: i/o timeout
 * (guest 10.0.2.15 -> 1.1.1.1 UDP). Her manual Termux VM, using
 * slirp's default DNS (10.0.2.3, forwarded to the host resolver),
 * pulled hello-world and nginx fine on the same phone/network.
 * Direct public-resolver UDP from the guest is evidently blocked or
 * unreliable on her network; slirp forwarding goes through the
 * host's normal resolver path and works.
 *
 * The guest-v1 image already in the wild has 1.1.1.1 baked into
 * /etc/resolv.conf.head + /etc/resolv.conf, so the app heals it at
 * runtime (see healCommand) instead of forcing a re-download.
 * Future images bake 10.0.2.3 (scripts/provision-alpine.sh).
 * Containers inherit the guest resolv.conf, so healing the guest
 * also fixes container DNS; there is deliberately no Docker
 * daemon.json DNS pin.
 */
object GuestDns {
    /** slirp DNS forwarder; also the netdev dns= value handed out by DHCP. */
    const val SLIRP_DNS = "10.0.2.3"

    /** Legacy pinned resolver that timed out on the author's phone. */
    const val LEGACY_PINNED_DNS = "1.1.1.1"

    private val LEGACY_NAMESERVER =
        Regex("""(?m)^\s*nameserver\s+1\.1\.1\.1\s*$""")

    /** True if a resolv.conf(.head) body pins the legacy resolver. */
    fun needsHeal(resolvConfBody: String): Boolean =
        LEGACY_NAMESERVER.containsMatchIn(resolvConfBody)

    /**
     * Idempotent guest shell command: if either resolv.conf.head or
     * resolv.conf pins 1.1.1.1, rewrite both to 10.0.2.3 (head so it
     * survives DHCP renewals/reboots, resolv.conf for right now);
     * otherwise do nothing. Prints DNS-HEALED or DNS-OK so the app
     * can log which happened. Uses sudo (docker user has NOPASSWD
     * sudo in the guest image — scripts/provision-alpine.sh).
     * Pure string construction, unit-tested.
     */
    fun healCommand(): String =
        "if grep -qsE '^[[:space:]]*nameserver[[:space:]]+" +
            "1\\.1\\.1\\.1[[:space:]]*$' " +
            "/etc/resolv.conf /etc/resolv.conf.head; then " +
            "printf 'nameserver $SLIRP_DNS\\n' | " +
            "sudo tee /etc/resolv.conf.head >/dev/null && " +
            "printf 'nameserver $SLIRP_DNS\\n' | " +
            "sudo tee /etc/resolv.conf >/dev/null && " +
            "echo DNS-HEALED; " +
            "else echo DNS-OK; fi"

    /** Parse healCommand output: true if it rewrote the files. */
    fun wasHealed(output: String): Boolean =
        output.lineSequence().any { it.trim() == "DNS-HEALED" }

    /**
     * Extra hint for deploy/pull failures that look like DNS, so the
     * snackbar points at guest DNS/network instead of leaving a raw
     * daemon error. Null when the error does not look like DNS.
     */
    fun deployErrorHint(errorText: String): String? {
        val text = errorText.lowercase()
        val dnsLike = "lookup" in text || "no such host" in text ||
            "name resolution" in text || "server misbehaving" in text
        if (!dnsLike) return null
        return "Hint: this looks like a guest DNS failure. The guest " +
            "should resolve via slirp DNS $SLIRP_DNS (healed " +
            "automatically on VM ready); check the phone has network " +
            "and retry — if it persists, see Logs."
    }
}
