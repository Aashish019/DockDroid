package com.aashish.dockdroid

import com.aashish.dockdroid.vm.QmpException
import com.aashish.dockdroid.vm.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotTest {

    @Test
    fun `hmp commands and load args`() {
        assertEquals("savevm dockdroid-ready", Snapshot.saveCommand())
        assertEquals("delvm dockdroid-ready", Snapshot.deleteCommand())
        assertEquals(listOf("-loadvm", "dockdroid-ready"), Snapshot.loadArgs())
    }

    @Test
    fun `marker round trips`() {
        val encoded = Snapshot.encodeMarker(1234L, 5678L, 9012L)
        val marker = Snapshot.decodeMarker(encoded)
        assertEquals(Snapshot.Marker(1234L, 5678L, 9012L), marker)
        assertTrue(Snapshot.isMarkerUsable(marker, currentDiskBytes = 999L))
    }

    @Test
    fun `bad marker is not usable`() {
        assertNull(Snapshot.decodeMarker(""))
        assertNull(Snapshot.decodeMarker("not-a-number\n1\n2\n"))
        assertFalse(Snapshot.isMarkerUsable(null, currentDiskBytes = 100L))
        assertFalse(
            Snapshot.isMarkerUsable(
                Snapshot.Marker(1L, 2L, 3L), currentDiskBytes = 0L,
            )
        )
    }

    @Test
    fun `savevm success replies accepted`() {
        // Empty and progress output are success.
        Snapshot.interpretReply("", "savevm")
        Snapshot.interpretReply("100% complete", "savevm")
    }

    @Test(expected = QmpException::class)
    fun `savevm error reply throws`() {
        Snapshot.interpretReply(
            "Error: Device 'virtio-blk' does not support snapshots",
            "savevm",
        )
    }
}
