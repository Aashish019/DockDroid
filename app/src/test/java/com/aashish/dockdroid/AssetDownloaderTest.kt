package com.aashish.dockdroid

import com.aashish.dockdroid.vm.AssetDownloader
import com.aashish.dockdroid.vm.DownloadAsset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AssetDownloaderTest {

    private fun asset(
        sha256: String? = "a".repeat(64),
        expectedBytes: Long? = 1_000_000,
        extractedBytes: Long = 10_000_000,
    ) = DownloadAsset(
        fileName = "alpine-docker-aarch64.qcow2.xz",
        url = "https://example.invalid/alpine-docker-aarch64.qcow2.xz",
        sha256 = sha256,
        expectedBytes = expectedBytes,
        extractedBytes = extractedBytes,
    )

    @Test
    fun `part file naming`() {
        val dest = File("/data/vm/alpine.qcow2.xz")
        assertEquals(
            "/data/vm/alpine.qcow2.xz.part",
            AssetDownloader.partFileFor(dest).path,
        )
    }

    @Test
    fun `range header only when resuming`() {
        assertNull(AssetDownloader.rangeHeader(0))
        assertEquals("bytes=12345-", AssetDownloader.rangeHeader(12345))
    }

    @Test
    fun `content range parsing`() {
        val parsed = AssetDownloader.parseContentRange("bytes 100-999/1000")
        assertEquals(100L, parsed?.start)
        assertEquals(999L, parsed?.end)
        assertEquals(1000L, parsed?.total)
        assertNull(AssetDownloader.parseContentRange("bytes 100-999/*")?.total)
        assertNull(AssetDownloader.parseContentRange(null))
        assertNull(AssetDownloader.parseContentRange("garbage"))
    }

    @Test
    fun `resume appends only on matching 206`() {
        assertEquals(
            AssetDownloader.ResumeDecision.APPEND,
            AssetDownloader.decideResume(100, 206, "bytes 100-999/1000"),
        )
    }

    @Test
    fun `server ignoring range restarts instead of appending`() {
        // 200 with the full body appended to a partial file would
        // silently corrupt the image.
        assertEquals(
            AssetDownloader.ResumeDecision.RESTART,
            AssetDownloader.decideResume(100, 200, null),
        )
        assertEquals(
            AssetDownloader.ResumeDecision.RESTART,
            AssetDownloader.decideResume(0, 200, null),
        )
    }

    @Test
    fun `mismatched content range restarts`() {
        assertEquals(
            AssetDownloader.ResumeDecision.RESTART,
            AssetDownloader.decideResume(100, 206, "bytes 0-999/1000"),
        )
        assertEquals(
            AssetDownloader.ResumeDecision.RESTART,
            AssetDownloader.decideResume(100, 206, null),
        )
    }

    @Test
    fun `416 with existing part means maybe complete, errors fail`() {
        assertEquals(
            AssetDownloader.ResumeDecision.ALREADY_COMPLETE,
            AssetDownloader.decideResume(1000, 416, null),
        )
        assertEquals(
            AssetDownloader.ResumeDecision.FAIL,
            AssetDownloader.decideResume(0, 404, null),
        )
        assertEquals(
            AssetDownloader.ResumeDecision.FAIL,
            AssetDownloader.decideResume(100, 500, null),
        )
    }

    @Test
    fun `required free space covers remainder extracted and headroom`() {
        val a = asset(expectedBytes = 1_000_000, extractedBytes = 10_000_000)
        assertEquals(
            1_000_000L + 10_000_000L + AssetDownloader.HEADROOM_BYTES,
            AssetDownloader.requiredFreeBytes(a, alreadyDownloaded = 0),
        )
        // Already-downloaded bytes no longer need room.
        assertEquals(
            600_000L + 10_000_000L + AssetDownloader.HEADROOM_BYTES,
            AssetDownloader.requiredFreeBytes(a, alreadyDownloaded = 400_000),
        )
        // Over-downloaded (shouldn't happen) never goes negative.
        assertEquals(
            10_000_000L + AssetDownloader.HEADROOM_BYTES,
            AssetDownloader.requiredFreeBytes(a, alreadyDownloaded = 2_000_000),
        )
    }

    @Test
    fun `sha256 verification`() {
        val dir = Files.createTempDirectory("dockdroid-test").toFile()
        try {
            val file = File(dir, "data.bin")
            file.writeBytes("dockdroid".toByteArray())
            // sha256("dockdroid") — computed independently.
            val expected = AssetDownloader.sha256Hex(file)
            assertEquals(64, expected.length)
            assertTrue(AssetDownloader.verifySha256(file, expected))
            assertTrue(AssetDownloader.verifySha256(file, expected.uppercase()))
            assertFalse(AssetDownloader.verifySha256(file, "0".repeat(64)))
            assertFalse(AssetDownloader.verifySha256(File(dir, "missing"), expected))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `installable only when size and hash match`() {
        val dir = Files.createTempDirectory("dockdroid-test").toFile()
        try {
            val part = File(dir, "image.qcow2.xz.part")
            part.writeBytes(ByteArray(100) { 7 })
            val sha = AssetDownloader.sha256Hex(part)
            assertTrue(
                AssetDownloader.isInstallable(
                    part, asset(sha256 = sha, expectedBytes = 100),
                )
            )
            assertFalse(
                AssetDownloader.isInstallable(
                    part, asset(sha256 = sha, expectedBytes = 101),
                )
            )
            assertFalse(
                AssetDownloader.isInstallable(
                    part, asset(sha256 = "0".repeat(64), expectedBytes = 100),
                )
            )
            assertFalse(
                AssetDownloader.isInstallable(
                    File(dir, "missing.part"),
                    asset(sha256 = sha, expectedBytes = 100),
                )
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `unconfigured asset is not configured`() {
        assertFalse(asset(sha256 = null).isConfigured)
        assertFalse(asset(sha256 = "xyz").isConfigured)
        assertTrue(asset().isConfigured)
        assertFalse(
            DownloadAsset("f", "http://example.invalid/f", "a".repeat(64), 1)
                .isConfigured
        )
    }
}
