package com.aashish.dockdroid.vm

/**
 * Timeouts for SSH/Docker operations against the emulated guest.
 *
 * Sized from the author's phone measurements (2026-12-31, aarch64,
 * 2048 MB, Termux, TCG, bridge network): at 2 vCPU,
 * `docker run --rm hello-world` took 1m37s on first run (with pull)
 * and 50s cached (single sample). At 4 vCPUs the first run after boot
 * took 2m7s, then 60.6s / 58.1s / 58.7s cached — no speedup from
 * 4 vCPUs, so the app defaults to 2 (see VmConfig). A cached trivial
 * container taking ~50-60s means even "simple" actions need minutes
 * of headroom, and the old 30s default could kill a healthy-but-slow
 * command. The first command after boot is much slower again (127s
 * vs ~59s cached), so it gets [FIRST_COMMAND_EXTRA_MS] on top of its
 * normal budget. These are deliberately generous; the UI shows
 * progress and elapsed time instead of pretending actions are instant.
 */
object DockerTimeouts {
    /** Cap for SSH session/channel connect, inside the overall budget. */
    const val SSH_CONNECT_MS = 30_000

    /**
     * Readiness probe (`docker info`). Repeated by the service poller
     * for as long as QEMU is alive, so one probe timing out never
     * declares failure — but a single probe still gets 120s so a
     * ~2-minute first Docker response after boot can succeed in one
     * attempt instead of being cut off and retried (each retry adds
     * SSH + daemon load to an already struggling guest). A guest that
     * is not up yet still fails fast: the SSH connect inside this
     * budget is capped at [SSH_CONNECT_MS], and a refused forwarded
     * port returns immediately.
     */
    const val READY_PROBE_MS = 120_000

    /**
     * Extra budget for the first user Docker command after boot.
     * Measured: first hello-world run after boot 127s vs ~59s for
     * subsequent cached runs at 4 vCPUs — cold daemon/containerd/page
     * cache roughly doubles even a trivial command, and the base
     * budgets for ps/logs (90s) are below that 127s. +180s covers the
     * observed first-command penalty with headroom for slower phones
     * and for a first deploy that also pulls. See
     * [FirstCommandTracker] for what counts as "first".
     */
    const val FIRST_COMMAND_EXTRA_MS = 180_000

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

    /** `docker rm -f` — force-remove, incl. stopping if running. */
    const val REMOVE_MS = 180_000

    /** `docker rmi` — layer deletion on the emulated guest disk. */
    const val IMAGE_REMOVE_MS = 180_000

    /** `docker run -d` deploy, possibly pulling the image first. */
    const val DEPLOY_MS = 600_000

    /** `docker compose up -d`, possibly pulling several images. */
    const val COMPOSE_UP_MS = 600_000

    /** `docker compose config -q` — parse/validate only, no pull. */
    const val COMPOSE_CONFIG_MS = 120_000

    /** `docker compose down` — stop + remove several containers. */
    const val COMPOSE_DOWN_MS = 300_000

    /** `sudo poweroff`; the command itself should return or drop SSH. */
    const val POWEROFF_MS = 60_000

    /** Default for any other exec. */
    const val DEFAULT_MS = 90_000

    /** Overall budget for [baseMs], extended for the first command. */
    fun budgetMs(baseMs: Int, firstCommand: Boolean): Int =
        baseMs + if (firstCommand) FIRST_COMMAND_EXTRA_MS else 0

    /** Clear timeout wording: what, how long, and that guest may finish. */
    fun timeoutMessage(
        operation: String,
        timeoutMs: Int,
        firstCommand: Boolean = false,
    ): String =
        "Timed out after ${timeoutMs / 1000}s waiting for $operation. " +
            (if (firstCommand) {
                "This was the first Docker command after boot, which is " +
                    "much slower than later ones (cold caches under " +
                    "emulation). "
            } else "") +
            "The guest is very slow under emulation and may still finish " +
            "in the background — refresh the Containers tab in a minute " +
            "before retrying."
}

/**
 * Tracks whether any user Docker command has succeeded since the VM
 * was started, so the first one can get
 * [DockerTimeouts.FIRST_COMMAND_EXTRA_MS].
 *
 * The readiness probe deliberately does NOT consume the allowance:
 * the VM only becomes READY after a probe succeeds, so counting the
 * probe would mean no user command ever qualified — and `docker info`
 * answering does not warm the container start/ps paths anyway.
 * A command that fails or times out also does not consume it: the
 * guest is presumably still cold (and may still be finishing that
 * command in the background), so the next attempt keeps the extra.
 *
 * Reset on VM start and on cleanup after exit, so each boot gets a
 * fresh first-command allowance. Pure/thread-safe, unit-testable.
 */
class FirstCommandTracker {
    private var succeeded = false

    /** True until the first successful user Docker command this boot. */
    @Synchronized
    fun isFirstCommand(): Boolean = !succeeded

    @Synchronized
    fun markSucceeded() {
        succeeded = true
    }

    /** New boot (or VM stopped): the next command is "first" again. */
    @Synchronized
    fun reset() {
        succeeded = false
    }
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
