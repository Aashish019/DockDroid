package com.aashish.dockdroid

import com.aashish.dockdroid.vm.GuestDockerDaemon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GuestDockerDaemonTest {

    @Test
    fun `daemon json is shell-safe and tuned`() {
        // Embedded single-quoted in healCommand: must not contain '.
        assertTrue(!GuestDockerDaemon.DAEMON_JSON.contains('\''))
        assertTrue(GuestDockerDaemon.DAEMON_JSON.contains("max-concurrent-downloads\": 10"))
        assertTrue(GuestDockerDaemon.DAEMON_JSON.contains("\"log-driver\": \"local\""))
        assertTrue(GuestDockerDaemon.DAEMON_JSON.contains("\"live-restore\": true"))
        // Never pin storage driver / break port publishing.
        assertTrue(!GuestDockerDaemon.DAEMON_JSON.contains("storage-driver"))
        assertTrue(!GuestDockerDaemon.DAEMON_JSON.contains("iptables"))
        assertTrue(!GuestDockerDaemon.DAEMON_JSON.contains("bridge"))
    }

    @Test
    fun `heal writes once and never clobbers existing config`() {
        val root = Files.createTempDirectory("dockdroid-daemon").toFile()
        try {
            assertEquals(
                GuestDockerDaemon.Outcome.WRITTEN, runHeal(root),
            )
            val file = File(root, "etc/docker/daemon.json")
            assertEquals(GuestDockerDaemon.DAEMON_JSON, file.readText())

            // Existing config (e.g. registry mirror) untouched.
            file.writeText("{\"registry-mirrors\": [\"https://m.example\"]}\n")
            assertEquals(
                GuestDockerDaemon.Outcome.EXISTS, runHeal(root),
            )
            assertTrue(file.readText().contains("registry-mirrors"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `outcome parsing`() {
        assertEquals(
            GuestDockerDaemon.Outcome.WRITTEN,
            GuestDockerDaemon.outcome("DOCKER-DAEMON-WRITTEN"),
        )
        assertEquals(
            GuestDockerDaemon.Outcome.EXISTS,
            GuestDockerDaemon.outcome("noise\nDOCKER-DAEMON-EXISTS\n"),
        )
        assertEquals(
            GuestDockerDaemon.Outcome.UNKNOWN,
            GuestDockerDaemon.outcome("nope"),
        )
    }

    private fun runHeal(root: File): GuestDockerDaemon.Outcome {
        val proc = ProcessBuilder(
            "sh", "-c",
            GuestDockerDaemon.healCommand(
                root = root.absolutePath,
                sudo = "",
            ),
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("heal exit code, output: $out", 0, proc.waitFor())
        return GuestDockerDaemon.outcome(out)
    }
}
