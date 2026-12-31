package com.aashish.dockdroid

import com.aashish.dockdroid.vm.QmpPowerdownOutcome
import com.aashish.dockdroid.vm.ShutdownPolicy
import com.aashish.dockdroid.vm.VmStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class ShutdownPolicyTest {

    @Test
    fun `starting guest gets short grace whatever qmp did`() {
        // QEMU only just launched; guest is in firmware/early boot.
        assertEquals(
            ShutdownPolicy.SHORT_GRACE_MS,
            ShutdownPolicy.graceMs(VmStatus.STARTING, QmpPowerdownOutcome.NEVER_CONNECTED),
        )
        assertEquals(
            ShutdownPolicy.SHORT_GRACE_MS,
            ShutdownPolicy.graceMs(VmStatus.STARTING, QmpPowerdownOutcome.ACCEPTED),
        )
        assertEquals(
            ShutdownPolicy.SHORT_GRACE_MS,
            ShutdownPolicy.graceMs(VmStatus.STARTING, QmpPowerdownOutcome.REJECTED),
        )
    }

    @Test
    fun `running guest with accepted powerdown gets full clean grace`() {
        // Regression: a fully booted guest stays RUNNING when SSH/Docker
        // never answers (e.g. missing key). It must not get the short
        // early-stop grace — killing it mid-shutdown risks disk
        // corruption. 60 s because TCG guest shutdown can be slow.
        assertEquals(60_000L, ShutdownPolicy.CLEAN_SHUTDOWN_GRACE_MS)
        assertEquals(
            ShutdownPolicy.CLEAN_SHUTDOWN_GRACE_MS,
            ShutdownPolicy.graceMs(VmStatus.RUNNING, QmpPowerdownOutcome.ACCEPTED),
        )
    }

    @Test
    fun `ready guest with accepted powerdown gets full clean grace`() {
        assertEquals(
            ShutdownPolicy.CLEAN_SHUTDOWN_GRACE_MS,
            ShutdownPolicy.graceMs(VmStatus.READY, QmpPowerdownOutcome.ACCEPTED),
        )
    }

    @Test
    fun `qmp never connected gets short grace`() {
        // Socket never appeared even after retries: QEMU is almost
        // certainly still starting up, not running a booted guest.
        assertEquals(
            ShutdownPolicy.SHORT_GRACE_MS,
            ShutdownPolicy.graceMs(VmStatus.RUNNING, QmpPowerdownOutcome.NEVER_CONNECTED),
        )
        assertEquals(
            ShutdownPolicy.SHORT_GRACE_MS,
            ShutdownPolicy.graceMs(VmStatus.READY, QmpPowerdownOutcome.NEVER_CONNECTED),
        )
    }

    @Test
    fun `booted guest with rejected powerdown gets intermediate grace`() {
        // QMP connected (QEMU is up, guest booted, filesystems mounted
        // rw) but no shutdown signal was delivered, so the guest will
        // not exit on its own: longer than the short grace so writes
        // can settle, shorter than the clean-shutdown minute.
        assertEquals(
            ShutdownPolicy.REJECTED_GRACE_MS,
            ShutdownPolicy.graceMs(VmStatus.RUNNING, QmpPowerdownOutcome.REJECTED),
        )
        assertEquals(
            ShutdownPolicy.REJECTED_GRACE_MS,
            ShutdownPolicy.graceMs(VmStatus.READY, QmpPowerdownOutcome.REJECTED),
        )
    }
}
