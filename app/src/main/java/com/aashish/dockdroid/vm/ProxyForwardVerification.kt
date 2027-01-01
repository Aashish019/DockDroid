package com.aashish.dockdroid.vm

/**
 * Outcome of verifying the app-proxy (SSH direct-tcpip) path
 * before a port forward is reported as live.
 *
 * The two success outcomes must not be conflated in the UI
 * (author review 2027-01-01): a test channel to guest sshd
 * (:22) proves SSH forwarding works, but it does NOT prove
 * anything is listening on the target guest port. Reporting
 * "test channel OK" for the fallback would tell the user the
 * service is reachable when it is not.
 *
 * Forwarding refused / heal failed is not represented here:
 * that path throws, and the caller saves the forward for the
 * next VM start with the real error (see
 * [PortForwardMessages.savedForNextStart]).
 */
sealed interface ProxyForwardVerification {
    /** Human note for Logs (heal outcome + channel detail). */
    val note: String

    /** Test channel to the target guest port opened: service listening. */
    data class TargetListening(
        override val note: String,
    ) : ProxyForwardVerification

    /**
     * Forwarding verified via guest sshd (:22), but the target
     * guest port refused the test channel: nothing listening
     * there yet. The forward is still created — it will work
     * once the service starts — but the UI must say so.
     */
    data class TargetNotListening(
        override val note: String,
        val guestPort: Int,
    ) : ProxyForwardVerification
}

/**
 * Pure UI message selection for port-forward outcomes, kept
 * separate from the ViewModel so all outcomes are unit-tested
 * without Android/SSH.
 */
object PortForwardMessages {

    /** App-proxy forward created; wording depends on verification. */
    fun proxyForwarding(
        hostPort: Int,
        guestPort: Int,
        verification: ProxyForwardVerification,
        exposeLan: Boolean = false,
    ): String = (when (verification) {
        is ProxyForwardVerification.TargetListening ->
            "Forwarding $hostPort → guest $guestPort " +
                "(app proxy, test channel OK; QEMU " +
                "dynamic forward failed)"
        is ProxyForwardVerification.TargetNotListening ->
            "Forward ready $hostPort → guest $guestPort, " +
                "but nothing is listening on guest port " +
                "$guestPort yet (app proxy; it will work " +
                "once the service starts)"
    }) + lanSuffix(exposeLan)

    /** LAN warning suffix for server-mode forwards. Pure. */
    fun lanSuffix(exposeLan: Boolean): String =
        if (exposeLan) {
            " LAN-exposed: reachable from other devices " +
                "on your network via the phone IP."
        } else ""

    /** Proxy/heal failed: forward saved for boot-time hostfwd. */
    fun savedForNextStart(
        hostPort: Int,
        guestPort: Int,
        errorMessage: String?,
        exposeLan: Boolean = false,
    ): String =
        "Saved $hostPort → guest $guestPort. " +
            "It will apply next time the VM starts " +
            "(app proxy failed: $errorMessage)" +
            lanSuffix(exposeLan)
}
