package com.aashish.dockdroid

import com.aashish.dockdroid.vm.BootStageTime
import com.aashish.dockdroid.vm.BootStageTracker
import com.aashish.dockdroid.vm.BootStages
import com.aashish.dockdroid.vm.BootTiming
import com.aashish.dockdroid.vm.StopTiming
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BootTimerTest {

    /** Author phone test 2027-01-02: VM 349s, SSH/Docker 410s. */
    private fun authorTiming() = BootTiming(
        startedAtMs = 1_000_000L,
        stages = listOf(
            BootStageTime(BootStages.Stage.QEMU_LAUNCH, 0),
            BootStageTime(BootStages.Stage.SSHD, 349_000),
            BootStageTime(BootStages.Stage.READY, 410_000),
        ),
        finished = true,
    )

    @Test
    fun `headline shows ready vm and ssh docker`() {
        assertEquals(
            "READY in 410s (VM 349s, SSH/Docker 410s)",
            authorTiming().headline(nowMs = 9_999_999L),
        )
    }

    @Test
    fun `live headline while booting`() {
        val timing = BootTiming(startedAtMs = 10_000L)
        assertEquals("Booting… 123s", timing.headline(133_000L))
        assertEquals(123_000L, timing.elapsedMs(133_000L))
    }

    @Test
    fun `vm time falls back when sshd line missed`() {
        val timing = BootTiming(
            startedAtMs = 0,
            stages = listOf(
                BootStageTime(BootStages.Stage.OPENRC, 300_000),
                BootStageTime(BootStages.Stage.DOCKERD, 340_000),
                BootStageTime(BootStages.Stage.READY, 400_000),
            ),
            finished = true,
        )
        assertEquals(340_000L, timing.vmElapsedMs)
        assertTrue(
            timing.headline(0).contains("(VM 340s,")
        )
    }

    @Test
    fun `share text has headline and stage lines`() {
        val text = authorTiming().shareText(nowMs = 0)
        assertTrue(text.contains("READY in 410s (VM 349s, SSH/Docker 410s)"))
        assertTrue(text.contains("[boot +349.0s] sshd starting (serial)"))
        assertTrue(text.contains("[boot +410.0s] Docker READY"))
        assertTrue(text.contains("SSH/Docker = Docker fully open"))
    }

    @Test
    fun `encode decode roundtrip and garbage`() {
        val timing = authorTiming().copy(resumeSnapshot = true)
        assertEquals(timing, BootTiming.decode(timing.encode()))
        assertNull(BootTiming.decode(null))
        assertNull(BootTiming.decode(""))
        assertNull(BootTiming.decode("garbage"))
        assertNull(BootTiming.decode("v2|1|1|0|READY:5"))
    }

    @Test
    fun `tracker snapshot feeds timer`() {
        var now = 5_000L
        val tracker = BootStageTracker(startedAtMs = 0) { now }
        tracker.mark(BootStages.Stage.QEMU_LAUNCH)
        now = 349_000L
        tracker.onLine("Server listening on 0.0.0.0 port 22.")
        var snapshot = tracker.snapshot()
        assertFalse(snapshot.finished)
        assertEquals(349_000L, snapshot.vmElapsedMs)
        now = 410_000L
        tracker.mark(BootStages.Stage.READY)
        snapshot = tracker.snapshot()
        assertTrue(snapshot.finished)
        assertEquals(
            "READY in 410s (VM 349s, SSH/Docker 410s)",
            snapshot.headline(now),
        )
    }

    @Test
    fun `stop timing headline and encode roundtrip`() {
        val live = StopTiming(startedAtMs = 1_000L)
        assertEquals("Stopping… 12s", live.headline(13_000L))
        val done = StopTiming(
            startedAtMs = 1_000L,
            durationMs = 63_000L,
            outcome = "grace expired, QEMU killed",
        )
        assertEquals(
            "Stopped in 63s (grace expired, QEMU killed)",
            done.headline(999_000L),
        )
        assertEquals(done, StopTiming.decode(done.encode()))
        assertNull(StopTiming.decode("garbage"))
        assertNull(StopTiming.decode(null))
    }
}
