package com.aashish.dockdroid

import com.aashish.dockdroid.vm.GuestGrubTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GuestGrubTimeoutTest {

    @Test
    fun `heal command targets grub configs with sudo`() {
        val cmd = GuestGrubTimeout.healCommand()
        assertTrue(cmd.contains("/boot/grub/grub.cfg"))
        assertTrue(cmd.contains("/boot/efi/EFI/*/grub.cfg"))
        // Alpine cloud layout variants + unmounted-ESP fallback
        // (author phone heal reported NOT_FOUND 2027-01-01).
        assertTrue(cmd.contains("/boot/EFI/*/grub.cfg"))
        assertTrue(cmd.contains("/efi/EFI/*/grub.cfg"))
        assertTrue(cmd.contains("mount -t vfat"))
        assertTrue(cmd.contains("umount"))
        assertTrue(cmd.contains("/etc/default/grub"))
        assertTrue(cmd.contains("sudo sed -i"))
        assertTrue(cmd.contains("set timeout=1"))
        assertTrue(cmd.contains("GRUB_TIMEOUT=1"))
        // Never regenerate grub.cfg: entries must not be rewritten.
        assertTrue(!cmd.contains("grub-mkconfig"))
        assertTrue(!cmd.contains("update-grub"))
    }

    @Test
    fun `outcome parsing`() {
        assertEquals(
            GuestGrubTimeout.Outcome.HEALED,
            GuestGrubTimeout.outcome("noise\nGRUB-TIMEOUT-HEALED\n"),
        )
        assertEquals(
            GuestGrubTimeout.Outcome.OK,
            GuestGrubTimeout.outcome("GRUB-TIMEOUT-OK"),
        )
        assertEquals(
            GuestGrubTimeout.Outcome.NOT_FOUND,
            GuestGrubTimeout.outcome("GRUB-TIMEOUT-NOT-FOUND"),
        )
        assertEquals(
            GuestGrubTimeout.Outcome.UNKNOWN,
            GuestGrubTimeout.outcome("something else"),
        )
    }

    /**
     * Run the exact heal command (root-prefixed, no sudo)
     * against a fake guest filesystem: timeout=5 heals to 1,
     * second run is OK/idempotent, entries untouched,
     * timeout=0 also heals (recovery window), missing config
     * is NOT_FOUND not an error.
     */
    @Test
    fun `heal command executed against fake guest files`() {
        val root = Files.createTempDirectory("dockdroid-grub").toFile()
        try {
            val grubCfg = File(root, "boot/grub/grub.cfg")
            grubCfg.parentFile!!.mkdirs()
            grubCfg.writeText(
                "set timeout=5\n" +
                    "menuentry 'Alpine Linux' {\n" +
                    "  linux /vmlinuz-virt root=/dev/vda3\n}\n"
            )
            val defaults = File(root, "etc/default/grub")
            defaults.parentFile!!.mkdirs()
            defaults.writeText("#GRUB_TIMEOUT=10\nGRUB_DISTRIBUTOR=Alpine\n")

            val first = runHeal(root)
            assertEquals(GuestGrubTimeout.Outcome.HEALED, first)
            assertTrue(grubCfg.readText().contains("set timeout=1\n"))
            assertTrue(grubCfg.readText().contains("menuentry 'Alpine Linux'"))
            assertTrue(grubCfg.readText().contains("root=/dev/vda3"))
            assertTrue(defaults.readText().contains("GRUB_TIMEOUT=1\n"))
            assertTrue(defaults.readText().contains("GRUB_DISTRIBUTOR=Alpine"))

            // Idempotent: second run changes nothing.
            val before = grubCfg.readText() to defaults.readText()
            assertEquals(GuestGrubTimeout.Outcome.OK, runHeal(root))
            assertEquals(before, grubCfg.readText() to defaults.readText())

            // timeout=0 (no recovery window) heals back to 1.
            grubCfg.writeText(grubCfg.readText().replace("set timeout=1", "set timeout=0"))
            assertEquals(GuestGrubTimeout.Outcome.HEALED, runHeal(root))
            assertTrue(grubCfg.readText().contains("set timeout=1\n"))

            // No GRUB config at all: NOT_FOUND, exit 0.
            val empty = Files.createTempDirectory("dockdroid-nogrub").toFile()
            try {
                assertEquals(
                    GuestGrubTimeout.Outcome.NOT_FOUND,
                    runHeal(empty),
                )
            } finally {
                empty.deleteRecursively()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `heal finds grub cfg under EFI alpine layout`() {
        val root = Files.createTempDirectory("dockdroid-grub-efi").toFile()
        try {
            val cfg = File(root, "boot/efi/EFI/alpine/grub.cfg")
            cfg.parentFile!!.mkdirs()
            cfg.writeText("set timeout=5\nmenuentry 'Alpine' {}\n")
            assertEquals(GuestGrubTimeout.Outcome.HEALED, runHeal(root))
            assertTrue(cfg.readText().contains("set timeout=1"))
            assertEquals(GuestGrubTimeout.Outcome.OK, runHeal(root))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `heal trims limine timeout in alpine tiny layout`() {
        // guest-v1 verified 2027-01-01: Limine, ESP at /boot,
        // stock `timeout: 10` — no GRUB config exists.
        val root = Files.createTempDirectory("dockdroid-limine").toFile()
        try {
            val cfg = File(root, "boot/limine/limine.conf")
            cfg.parentFile!!.mkdirs()
            cfg.writeText(
                "timeout: 10\nserial: yes\n\n/Alpine Linux\n" +
                    "    protocol: efi\n    path: boot():/vmlinuz-virt\n"
            )
            assertEquals(GuestGrubTimeout.Outcome.HEALED, runHeal(root))
            assertTrue(cfg.readText().contains("timeout: 1\n"))
            assertTrue(cfg.readText().contains("path: boot():/vmlinuz-virt"))
            assertEquals(GuestGrubTimeout.Outcome.OK, runHeal(root))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun runHeal(root: File): GuestGrubTimeout.Outcome {
        val proc = ProcessBuilder(
            "sh", "-c",
            GuestGrubTimeout.healCommand(
                root = root.absolutePath,
                sudo = "",
            ),
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("heal exit code, output: $out", 0, proc.waitFor())
        return GuestGrubTimeout.outcome(out)
    }
}
