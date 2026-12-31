package com.aashish.dockdroid.vm

/**
 * Guest DNS — three paths, in the order the app prefers them.
 *
 * Phone evidence (author, 2026-12-31): nginx deploy in the app
 * failed DNS BOTH ways — lookup on 1.1.1.1:53 i/o timeout, and
 * after healing to slirp 10.0.2.3, lookup on 10.0.2.3:53 i/o
 * timeout. Her manual Termux VM pulled fine. Root cause, verified
 * from the bundled binaries: Termux's libslirp reads upstream
 * resolvers from /data/data/com.termux/files/usr/etc/resolv.conf
 * (exact string in libslirp.so; libgio-2.0.so too). That file is
 * in Termux's private data, unreadable from DockDroid, so slirp's
 * 10.0.2.3 forwarder had no upstream. Fixes, layered:
 *
 *  1. App DNS proxy (DnsProxyServer) on 127.0.0.1:53; guest uses
 *     10.0.2.2 (slirp gateway = host loopback). Preferred when the
 *     bind succeeds — Android may refuse port 53 (privileged).
 *  2. Patched slirp: fetch-termux-qemu.py rewrites the hardcoded
 *     resolv.conf path in libslirp/libgio to
 *     /data/data/com.aashish.dockdroid/r.conf and the app writes
 *     the phone's system DNS servers there before launching QEMU,
 *     so 10.0.2.3 forwarding works as it did in Termux.
 *  3. DNS-over-TCP fallback: QEMU guestfwd 10.0.2.100:53 ->
 *     127.0.0.1:5353 (app proxy TCP listener). Needs a resolver
 *     honouring `options use-vc` (Docker daemon's Go resolver
 *     does; musl's likely does not), so it is a documented manual
 *     fallback, not the automatic target. See MEASUREMENTS.md.
 *
 * The guest-v1 image baked in 1.1.1.1; later heals wrote 10.0.2.3.
 * The app heals resolv.conf(.head) to the currently live target
 * (DnsProxyState.guestTarget()) at READY and before deploy.
 * Containers inherit guest resolv.conf; no daemon.json DNS pin.
 */
object GuestDns {
    /** slirp DNS forwarder (patched libslirp reads app r.conf). */
    const val SLIRP_DNS = "10.0.2.3"

    /** App DNS proxy via slirp gateway (= host 127.0.0.1:53). */
    const val PROXY_DNS = "10.0.2.2"

    /** guestfwd DNS-over-TCP fallback address inside the guest. */
    const val GUESTFWD_DNS = "10.0.2.100"

    /** Legacy pinned resolver that timed out on the author's phone. */
    const val LEGACY_PINNED_DNS = "1.1.1.1"

    /** Every nameserver value a heal may need to replace. */
    val KNOWN_TARGETS = listOf(LEGACY_PINNED_DNS, SLIRP_DNS, PROXY_DNS)

    private fun nameserverRegex(address: String) =
        Regex("""(?m)^\s*nameserver\s+${Regex.escape(address)}\s*$""")

    /**
     * True if a resolv.conf(.head) body does not already point at
     * [target] (legacy pin, the other live path, or no nameserver).
     */
    fun needsHeal(resolvConfBody: String, target: String): Boolean =
        !nameserverRegex(target).containsMatchIn(resolvConfBody)

    /** Back-compat: heal check against the slirp target. */
    fun needsHeal(resolvConfBody: String): Boolean =
        needsHeal(resolvConfBody, SLIRP_DNS)

    /**
     * Idempotent guest shell command: unless BOTH resolv.conf and
     * resolv.conf.head already point at [target], rewrite both to
     * it (head survives DHCP renewals/reboots, resolv.conf is for
     * right now). Prints DNS-HEALED or DNS-OK. Uses sudo (docker
     * user has NOPASSWD sudo in the guest image). Pure string
     * construction, unit-tested. [target] is validated against the
     * known set so it can never smuggle shell syntax.
     */
    fun healCommand(target: String = SLIRP_DNS): String {
        require(target in KNOWN_TARGETS) { "unknown DNS target: $target" }
        val escaped = target.replace(".", "\\.")
        return "if grep -qsE '^[[:space:]]*nameserver[[:space:]]+" +
            "$escaped[[:space:]]*$' /etc/resolv.conf && " +
            "grep -qsE '^[[:space:]]*nameserver[[:space:]]+" +
            "$escaped[[:space:]]*$' /etc/resolv.conf.head; then " +
            "echo DNS-OK; else " +
            "printf 'nameserver $target\\n' | " +
            "sudo tee /etc/resolv.conf.head >/dev/null && " +
            "printf 'nameserver $target\\n' | " +
            "sudo tee /etc/resolv.conf >/dev/null && " +
            "echo DNS-HEALED; fi"
    }

    /** Parse healCommand output: true if it rewrote the files. */
    fun wasHealed(output: String): Boolean =
        output.lineSequence().any { it.trim() == "DNS-HEALED" }

    /**
     * Content for the app-side r.conf that patched libslirp/libgio
     * read as their upstream resolv.conf. Falls back to public
     * resolvers only when the phone reports no DNS servers (better
     * than an empty file, which is the original bug).
     */
    fun resolvConfContent(upstreams: List<String>): String {
        val servers = upstreams
            .map { it.trim() }
            .filter { it.matches(Regex("""[0-9a-fA-F:.]+""")) }
            .distinct()
            .ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
        return servers.joinToString("") { "nameserver $it\n" }
    }

    /**
     * Extra hint for deploy/pull failures that look like DNS.
     * Null when the error does not look like DNS.
     */
    fun deployErrorHint(errorText: String): String? {
        val text = errorText.lowercase()
        val dnsLike = "lookup" in text || "no such host" in text ||
            "name resolution" in text || "server misbehaving" in text
        if (!dnsLike) return null
        return "Hint: this looks like a guest DNS failure. The guest " +
            "should resolve via the app DNS proxy $PROXY_DNS or " +
            "patched slirp $SLIRP_DNS (healed automatically on VM " +
            "ready — check the Logs tab for the DNS proxy line); " +
            "check the phone has network and retry."
    }
}
