package com.aashish.dockdroid.vm

/**
 * Timeouts for SSH/Docker operations against the emulated guest.
 *
 * Sized from the author's phone measurements (2026-12-31, aarch64,
 * 2 vCPU, 2048 MB, Termux, TCG): `docker run --rm hello-world` took
 * 1m37s on first run (with pull) and 50s cached. A cached trivial
 * container taking 50s means even "simple" actions need minutes of
 * headroom, and the old 30s default could kill a healthy-but-slow
 * command. These are deliberately generous; the UI shows progress and
 * elapsed time instead of pretending actions are instant.
 */
object DockerTimeouts {
    /** Cap for SSH session/channel connect, inside the overall budget. */
    const val SSH_CONNECT_MS = 30_000

    /** Readiness probe; repeated by the service poller, so shorter. */
    const val READY_PROBE_MS = 45_000

    /** `docker ps` — read-only, but the daemon may be busy emulating. */
    const val LIST_MS = 90_000

    /** `docker logs --tail` — read-only, same reasoning as [LIST_MS]. */
    const val LOGS_MS = 90_000

    /** `docker start` of an existing container (cached run was 50s). */
    const val START_MS = 180_000

    /** `docker stop` (guest-side grace period stretches under TCG). */
    const val STOP_MS = 180_000

    /** `docker restart` = stop + start, so more than either alone. */
    const val RESTART_MS = 240_000

    /** `docker run -d` deploy, possibly pulling the image first. */
    const val DEPLOY_MS = 600_000

    /** `docker compose up -d`, possibly pulling several images. */
    const val COMPOSE_UP_MS = 600_000

    /** `sudo poweroff`; the command itself should return or drop SSH. */
    const val POWEROFF_MS = 60_000

    /** Default for any other exec. */
    const val DEFAULT_MS = 90_000

    /** Clear timeout wording: what, how long, and that guest may finish. */
    fun timeoutMessage(operation: String, timeoutMs: Int): String =
        "Timed out after ${timeoutMs / 1000}s waiting for $operation. " +
            "The guest is very slow under emulation and may still finish " +
            "in the background — refresh the Containers tab in a minute " +
            "before retrying."
}

/**
 * Thread-safe set of in-flight action keys, used to reject duplicate
 * taps/actions even if a UI event slips through a disabled button.
 * Pure (no Android deps) so it is unit-testable.
 */
class InFlightActions {
    private val keys = mutableSetOf<String>()

    /** Returns true if [key] was free and is now held. */
    @Synchronized
    fun tryAcquire(key: String): Boolean = keys.add(key)

    @Synchronized
    fun release(key: String) {
        keys.remove(key)
    }

    @Synchronized
    fun isBusy(key: String): Boolean = key in keys

    @Synchronized
    fun anyBusyWithPrefix(prefix: String): Boolean = keys.any { it.startsWith(prefix) }
}

/** One in-progress slow action, shown in the UI with elapsed time. */
data class BusyAction(
    val key: String,
    val label: String,
    val startedAtMs: Long,
) {
    fun elapsedSeconds(nowMs: Long): Long =
        ((nowMs - startedAtMs) / 1000).coerceAtLeast(0)

    fun statusText(nowMs: Long): String =
        "$label… ${elapsedSeconds(nowMs)}s elapsed. " +
            "Container actions can take a minute or more under emulation."
}
