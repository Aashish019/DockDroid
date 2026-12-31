package com.aashish.dockdroid.vm

/** How the QMP `system_powerdown` attempt in stopVm() ended. */
enum class QmpPowerdownOutcome {
    /** QMP connected and QEMU accepted the ACPI powerdown request. */
    ACCEPTED,

    /**
     * QMP connected, but the powerdown did not succeed (QEMU returned an
     * error, or the connection broke after connecting). No clean-shutdown
     * signal was delivered, but QEMU itself is clearly up.
     */
    REJECTED,

    /**
     * QMP never connected at all (socket missing / connection refused,
     * even after brief retries). QEMU is most likely still in early
     * startup, before its QMP socket exists.
     */
    NEVER_CONNECTED,
}

/**
 * How long stopVm() waits for QEMU to exit before destroy().
 *
 * The status alone must not decide this: a fully booted guest stays
 * [VmStatus.RUNNING] (not READY) whenever SSH/Docker never answers —
 * e.g. a missing SSH key — and killing that guest after a short grace
 * risks corrupting its filesystem. So the short grace is only for a
 * guest that cannot have much to lose yet:
 *
 *  - STARTING: QEMU has only just launched (or Stop arrived during
 *    launch); the guest is in firmware/early boot, where ACPI powerdown
 *    is often ignored anyway. Short grace.
 *  - QMP NEVER_CONNECTED (any status): the QMP socket never appeared,
 *    so QEMU is almost certainly still starting up rather than running
 *    a booted guest. Short grace.
 *  - RUNNING/READY + ACCEPTED: a booted guest is doing a clean ACPI
 *    shutdown. Under TCG (software emulation) that can be slow — guest
 *    services stopping, filesystems syncing — so give it a full 60 s
 *    before escalating to destroy().
 *  - RUNNING/READY + REJECTED: QEMU is up and the guest is booted with
 *    filesystems mounted read-write, but no shutdown signal was
 *    delivered, so the guest will not exit on its own. 30 s lets
 *    in-flight writes settle before the kill (safer than the short
 *    grace) without making the user wait the full clean-shutdown
 *    minute for an exit that is not coming.
 *
 * Pure logic, unit-tested in ShutdownPolicyTest.
 */
object ShutdownPolicy {

    const val SHORT_GRACE_MS = 8_000L
    const val REJECTED_GRACE_MS = 30_000L
    const val CLEAN_SHUTDOWN_GRACE_MS = 60_000L

    fun graceMs(statusBeforeStop: VmStatus, outcome: QmpPowerdownOutcome): Long =
        when {
            statusBeforeStop == VmStatus.STARTING -> SHORT_GRACE_MS
            outcome == QmpPowerdownOutcome.NEVER_CONNECTED -> SHORT_GRACE_MS
            outcome == QmpPowerdownOutcome.ACCEPTED -> CLEAN_SHUTDOWN_GRACE_MS
            else -> REJECTED_GRACE_MS
        }
}
