package com.aashish.dockdroid

import com.aashish.dockdroid.vm.DiskCacheMode
import com.aashish.dockdroid.vm.GuestKernelCmdline
import com.aashish.dockdroid.vm.GuestTuning
import com.aashish.dockdroid.vm.QemuCommand
import com.aashish.dockdroid.vm.ServerSettings
import com.aashish.dockdroid.vm.VmConfig
import com.aashish.dockdroid.vm.VmPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GuestTuningTest {

    @Test
    fun `new server defaults are safe`() {
        val s = ServerSettings.DEFAULT
        assertFalse(s.directKernelBoot)
        assertTrue(s.guestIoTuning)
        assertFalse(s.zramSwap)
        assertFalse(s.ext4NoBarrier)
        assertFalse(s.quietBoot)
        assertTrue(s.qemuNoDefaults) // phone 193/253 vs 339
        assertEquals(DiskCacheMode.WRITEBACK, s.diskCacheMode)
        assertEquals(
            DiskCacheMode.WRITEBACK,
            DiskCacheMode.fromPref("nonsense"),
        )
        assertEquals(
            DiskCacheMode.WRITETHROUGH,
            DiskCacheMode.WRITEBACK.next(),
        )
        assertEquals(
            DiskCacheMode.WRITEBACK,
            DiskCacheMode.UNSAFE.next(),
        )
    }

    @Test
    fun `cmdline flags combine mitigations and quiet`() {
        assertEquals(
            listOf("mitigations=off", "quiet", "loglevel=3"),
            GuestKernelCmdline.flags(true, true),
        )
        assertEquals(
            emptyList<String>(),
            GuestKernelCmdline.flags(false, false),
        )
        assertEquals(
            "root=/dev/vda quiet loglevel=3 mitigations=off",
            GuestKernelCmdline.withFlags(
                "root=/dev/vda quiet loglevel=3",
                GuestKernelCmdline.flags(true, true),
            ),
        )
    }

    /** Run a heal command against a fake guest FS + stub PATH. */
    private fun runShell(
        root: File,
        command: String,
        stubs: Map<String, String> = emptyMap(),
    ): String {
        val bin = File(root, "stubbin").apply { mkdirs() }
        stubs.forEach { (name, body) ->
            File(bin, name).apply {
                writeText("#!/bin/sh\n$body\n")
                setExecutable(true)
            }
        }
        val process = ProcessBuilder("sh", "-c", command)
            .redirectErrorStream(true)
            .apply {
                environment()["PATH"] =
                    bin.absolutePath + ":" +
                    System.getenv("PATH")
            }
            .start()
        val out = process.inputStream.bufferedReader().readText()
        assertEquals(out, 0, process.waitFor())
        return out
    }

    @Test
    fun `cmdline heal adds quiet flags idempotently`() {
        val root = Files.createTempDirectory("dockdroid-quiet").toFile()
        try {
            val limine = File(root, "boot/limine/limine.conf")
            limine.parentFile?.mkdirs()
            limine.writeText(
                "timeout: 1\n/Alpine\n" +
                    "    cmdline: root=LABEL=/ mitigations=off\n"
            )
            val cmd = GuestKernelCmdline.healCommand(
                root = root.absolutePath, sudo = "",
                flags = GuestKernelCmdline.flags(true, true),
            )
            assertEquals(
                GuestKernelCmdline.Outcome.HEALED,
                GuestKernelCmdline.outcome(runShell(root, cmd)),
            )
            val healed = limine.readText()
            assertTrue(healed.contains("mitigations=off quiet loglevel=3"))
            assertEquals(
                GuestKernelCmdline.Outcome.OK,
                GuestKernelCmdline.outcome(runShell(root, cmd)),
            )
            assertEquals(1, healed.split("loglevel=3").size - 1)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `guest tuning scheduler ext4 and zram`() {
        val root = Files.createTempDirectory("dockdroid-tuning").toFile()
        try {
            val scheduler = File(
                root, "sys/block/vda/queue/scheduler",
            )
            scheduler.parentFile?.mkdirs()
            scheduler.writeText("none [mq-deadline] kyber\n")
            File(root, "proc").mkdirs()
            File(root, "proc/swaps").writeText(
                "Filename Type Size Used Priority\n"
            )
            File(root, "proc/meminfo").writeText(
                "MemTotal:        2048000 kB\n"
            )
            val zramDir = File(root, "sys/block/zram0")
            zramDir.mkdirs()
            File(zramDir, "comp_algorithm").writeText("lzo [lz4]\n")
            File(zramDir, "disksize").writeText("0\n")
            val stubs = mapOf(
                "modprobe" to "exit 0",
                "mount" to "exit 0",
                "mkswap" to "exit 0",
                "swapon" to "exit 0",
            )
            val out = runShell(
                root,
                GuestTuning.healCommand(
                    ioTuning = true, zramSwap = true,
                    ext4NoBarrier = true,
                    root = root.absolutePath, sudo = "",
                ),
                stubs,
            )
            assertEquals(
                GuestTuning.Outcome.APPLIED,
                GuestTuning.outcome(out),
            )
            assertTrue(out.contains("TUNING-scheduler=ok"))
            assertTrue(out.contains("TUNING-ext4=ok"))
            assertTrue(out.contains("TUNING-nobarrier=ok"))
            assertTrue(out.contains("TUNING-zram=ok"))
            // 1.5 x 2048000 kB written to disksize.
            assertEquals(
                "3072000K",
                File(zramDir, "disksize").readText().trim(),
            )
            assertEquals(
                "lz4",
                File(zramDir, "comp_algorithm").readText().trim(),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `guest tuning scheduler switches and zram idempotent`() {
        val root = Files.createTempDirectory("dockdroid-tuning2").toFile()
        try {
            val scheduler = File(
                root, "sys/block/vda/queue/scheduler",
            )
            scheduler.parentFile?.mkdirs()
            scheduler.writeText("[none] mq-deadline\n")
            File(root, "proc").mkdirs()
            File(root, "proc/swaps").writeText(
                "Filename Type Size Used Priority\n" +
                    "/dev/zram0 partition 3072000 0 100\n"
            )
            val out = runShell(
                root,
                GuestTuning.healCommand(
                    ioTuning = true, zramSwap = true,
                    ext4NoBarrier = false,
                    root = root.absolutePath, sudo = "",
                ),
                mapOf("modprobe" to "exit 0", "mount" to "exit 0"),
            )
            assertTrue(out.contains("TUNING-scheduler=ok"))
            assertEquals(
                "mq-deadline", scheduler.readText().trim(),
            )
            assertTrue(out.contains("TUNING-zram=ok"))
            assertFalse(out.contains("nobarrier"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `qemu nodefaults and cache modes`() {
        val dir = Files.createTempDirectory("dockdroid-qemu").toFile()
        try {
            val paths = VmPaths(dir, dir.absolutePath)
            // Default config: nodefaults ON (phone evidence).
            assertTrue(
                QemuCommand.build(paths, kvmAvailable = false)
                    .joinToString(" ").contains("-nodefaults")
            )
            val plain = QemuCommand.build(
                paths,
                config = VmConfig(qemuNoDefaults = false),
                kvmAvailable = false,
            ).joinToString(" ")
            assertFalse(plain.contains("-nodefaults"))
            assertTrue(plain.contains("cache=writeback"))
            val tuned = QemuCommand.build(
                paths,
                config = VmConfig(
                    qemuNoDefaults = true,
                    diskCacheMode = DiskCacheMode.UNSAFE,
                    useIoThread = false,
                ),
                kvmAvailable = false,
            ).joinToString(" ")
            assertTrue(tuned.contains("-nodefaults -no-user-config"))
            assertTrue(tuned.contains("-serial stdio"))
            assertTrue(tuned.contains("if=virtio,cache=unsafe"))
            val through = QemuCommand.build(
                paths,
                config = VmConfig(
                    diskCacheMode = DiskCacheMode.WRITETHROUGH,
                ),
                kvmAvailable = false,
            ).joinToString(" ")
            assertTrue(through.contains("cache=writethrough"))
            // Direct-kernel decision helper mirrors build().
            assertFalse(
                QemuCommand.usesDirectKernel(
                    paths, VmConfig(directKernelBoot = true),
                ),
            )
            paths.kernel.writeBytes(byteArrayOf(1))
            paths.initrd.writeBytes(byteArrayOf(2))
            assertTrue(
                QemuCommand.usesDirectKernel(
                    paths, VmConfig(directKernelBoot = true),
                ),
            )
            assertFalse(
                QemuCommand.usesDirectKernel(paths, VmConfig()),
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
