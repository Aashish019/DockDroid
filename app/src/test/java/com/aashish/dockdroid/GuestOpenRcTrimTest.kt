package com.aashish.dockdroid

import com.aashish.dockdroid.vm.GuestOpenRcTrim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GuestOpenRcTrimTest {
    private fun runShell(root: File, command: String): String {
        val process = ProcessBuilder("sh", "-c", command)
            .redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText()
        assertEquals(out, 0, process.waitFor())
        return out
    }

    @Test
    fun `openrc trim heal idempotent on fake guest`() {
        val root = Files.createTempDirectory("dockdroid-openrc").toFile()
        try {
            File(root, "etc/runlevels/boot").mkdirs()
            File(root, "etc/runlevels/default").mkdirs()
            File(root, "etc/init.d").mkdirs()
            File(root, "etc/conf.d").mkdirs()
            File(root, "etc/docker").mkdirs()
            File(root, "etc/rc.conf").writeText(
                "#rc_parallel=\"NO\"\nrc_tty_number=12\n" +
                    "#rc_timeout_stopsec=\"90\"\n"
            )
            for (svc in listOf(
                "networking", "dockdroid-ssh-key", "sshd", "docker",
                "swap", "cloud-getty",
            )) {
                File(root, "etc/init.d/$svc").writeText("#!/bin/sh\n")
            }
            for (svc in listOf("swap", "cloud-getty")) {
                Files.createSymbolicLink(
                    File(root, "etc/runlevels/boot/$svc").toPath(),
                    File(root, "etc/init.d/$svc").toPath(),
                )
            }
            for (svc in listOf("sshd", "networking", "chronyd")) {
                File(root, "etc/runlevels/default/$svc")
                    .writeText("x")
            }
            File(root, "etc/conf.d/docker").writeText(
                "#DOCKER_RETRY=\"TERM/60/KILL/10\"\n"
            )
            File(root, "etc/docker/daemon.json").writeText(
                "{\n  \"live-restore\": true\n}\n"
            )
            val cmd = GuestOpenRcTrim.healCommand(
                root = root.absolutePath, sudo = "",
            )
            assertEquals(
                GuestOpenRcTrim.Outcome.OK,
                GuestOpenRcTrim.outcome(runShell(root, cmd)),
            )
            val rc = File(root, "etc/rc.conf").readText()
            assertTrue(rc.contains("rc_parallel=\"YES\""))
            assertTrue(rc.contains("rc_tty_number=1"))
            assertTrue(rc.contains("rc_timeout_stopsec=\"30\""))
            assertFalse(File(root, "etc/runlevels/boot/swap").exists())
            assertFalse(
                File(root, "etc/runlevels/boot/cloud-getty").exists()
            )
            assertFalse(
                File(root, "etc/runlevels/default/sshd").exists()
            )
            assertTrue(
                File(root, "etc/runlevels/default/chronyd").exists()
            )
            for (svc in listOf(
                "networking", "dockdroid-ssh-key", "sshd", "docker",
            )) {
                assertTrue(
                    svc,
                    File(root, "etc/runlevels/boot/$svc").exists(),
                )
            }
            assertTrue(
                File(root, "etc/conf.d/docker").readText()
                    .contains("DOCKER_RETRY=\"TERM/25/KILL/5\"")
            )
            assertTrue(
                File(root, "etc/conf.d/sshd").readText()
                    .contains("key_types_to_generate=\"ed25519\"")
            )
            val daemon = File(root, "etc/docker/daemon.json").readText()
            assertTrue(daemon.contains("\"shutdown-timeout\": 5"))
            assertTrue(daemon.contains("\"live-restore\": true"))
            // Idempotent: second run, no duplicate keys.
            runShell(root, cmd)
            assertEquals(
                1,
                File(root, "etc/rc.conf").readText()
                    .split("rc_parallel=").size - 1,
            )
            assertEquals(
                1,
                File(root, "etc/docker/daemon.json").readText()
                    .split("shutdown-timeout").size - 1,
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
