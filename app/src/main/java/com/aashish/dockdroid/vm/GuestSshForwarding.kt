package com.aashish.dockdroid.vm

/**
 * SSH local forwarding policy in the guest — required by the
 * app TCP proxy (TcpForwardProxy), which relays phone ports to
 * guest ports over SSH direct-tcpip channels. That is SSH
 * "local" forwarding from sshd's point of view, and Alpine's
 * openssh package ships `AllowTcpForwarding no` in
 * sshd_config, so every direct-tcpip channel is refused with
 * "administratively prohibited" until this is changed
 * (author review, 2027-01-01 — the proxy bound the phone port
 * and reported success while every relay would have failed).
 *
 * New guest images get `AllowTcpForwarding local` baked in by
 * scripts/provision-alpine.sh. Images already on phones (the
 * author's guest-v1) are healed at runtime by the app over SSH
 * with passwordless sudo: edit sshd_config, validate with
 * `sshd -t`, reload sshd (SIGHUP — existing sessions survive,
 * only the listener re-reads config). Runs once per boot at
 * READY and again before the first proxy use if that failed.
 *
 * "local" (not "yes"/"all"): permits direct-tcpip channels the
 * app opens, still forbids remote (-R) forwarding listeners in
 * the guest. Loopback-only hostfwd means only the app can reach
 * sshd anyway.
 */
object GuestSshForwarding {
    const val CONFIG_PATH = "/etc/ssh/sshd_config"
    const val SETTING = "AllowTcpForwarding local"

    /**
     * Idempotent guest shell command. Prints SSH-FWD-OK when
     * every AllowTcpForwarding line already says "local" (no
     * edit, no reload), otherwise rewrites all such lines
     * (sshd uses the FIRST obtained value, so a stray later
     * "no" must not survive either — rewriting all is safest),
     * appends the setting if no line exists, validates the
     * config, reloads sshd, prints SSH-FWD-HEALED.
     *
     * Reload, not restart: `rc-service sshd reload` on Alpine
     * OpenRC sends SIGHUP to the listener; established sessions
     * (including the exec running this command and any
     * terminal) are untouched. Fallback is SIGHUP via the
     * pidfile directly, in case the init script has no reload.
     * Pure string construction, unit-tested.
     */
    fun healCommand(): String =
        "if grep -qs '^$SETTING' $CONFIG_PATH && " +
            "! grep -qsE '^AllowTcpForwarding[[:space:]]+" +
            "(no|yes|remote|all)' $CONFIG_PATH; then " +
            "echo SSH-FWD-OK; else " +
            "sudo sed -i 's/^#\\?AllowTcpForwarding.*/$SETTING/' " +
            "$CONFIG_PATH && " +
            "{ grep -qs '^$SETTING' $CONFIG_PATH || " +
            "echo '$SETTING' | sudo tee -a $CONFIG_PATH >/dev/null; } && " +
            "sudo sshd -t && " +
            "{ sudo rc-service sshd reload || " +
            "sudo kill -HUP \"\$(cat /run/sshd.pid 2>/dev/null || " +
            "cat /var/run/sshd.pid)\"; } && " +
            "echo SSH-FWD-HEALED; fi"

    /** Parse healCommand output: true if it edited + reloaded. */
    fun wasHealed(output: String): Boolean =
        output.lineSequence().any { it.trim() == "SSH-FWD-HEALED" }

    /** True if healCommand output confirms policy is in place. */
    fun isConfirmed(output: String): Boolean =
        output.lineSequence().any {
            it.trim() == "SSH-FWD-OK" || it.trim() == "SSH-FWD-HEALED"
        }
}
