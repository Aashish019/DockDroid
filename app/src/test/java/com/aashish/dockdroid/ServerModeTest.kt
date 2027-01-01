package com.aashish.dockdroid

import com.aashish.dockdroid.vm.AvfProbe
import com.aashish.dockdroid.vm.BootStageTracker
import com.aashish.dockdroid.vm.BootStages
import com.aashish.dockdroid.vm.GuestKernelCmdline
import com.aashish.dockdroid.vm.PortForwardMessages
import com.aashish.dockdroid.vm.ProxyForwardVerification
import com.aashish.dockdroid.vm.ServerSettings
import com.aashish.dockdroid.vm.WatchdogPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ServerModeTest {

    @Test
    fun `server defaults are conservative`() {
        val s = ServerSettings.DEFAULT
        assertFalse(s.autoStartOnLaunch)
        assertFalse(s.watchdogRestartVm)
        assertTrue(s.qemuIoThread)
        assertTrue(s.mitigationsOff)
    }

    @Test
    fun `watchdog needs consecutive failures and resets`() {
        val policy = WatchdogPolicy()
        assertEquals(
            WatchdogPolicy.Decision.LOG_FAILURE,
            policy.onProbe(success = false, restartEnabled = true),
        )
        assertEquals(
            WatchdogPolicy.Decision.LOG_FAILURE,
            policy.onProbe(success = false, restartEnabled = true),
        )
        // One success resets the counter.
        assertEquals(
            WatchdogPolicy.Decision.OK,
            policy.onProbe(success = true, restartEnabled = true),
        )
        assertEquals(0, policy.consecutiveFailures)
        policy.onProbe(false, restartEnabled = false)
        policy.onProbe(false, restartEnabled = false)
        assertEquals(
            WatchdogPolicy.Decision.LOG_UNRESPONSIVE,
            policy.onProbe(false, restartEnabled = false),
        )
        assertEquals(
            WatchdogPolicy.Decision.RESTART_VM,
            policy.onProbe(false, restartEnabled = true),
        )
    }

    @Test
    fun `boot stage classification and first occurrence only`() {
        assertEquals(
            BootStages.Stage.FIRMWARE,
            BootStages.classify("UEFI firmware (version edk2)"),
        )
        assertEquals(
            BootStages.Stage.KERNEL,
            BootStages.classify("[0.0] Linux version 7.3.9-0-virt"),
        )
        assertEquals(
            BootStages.Stage.INITRAMFS,
            BootStages.classify("[24.1] Mounting root..."),
        )
        assertEquals(
            BootStages.Stage.OPENRC,
            BootStages.classify("Alpine Init 3.15.0-r0"),
        )
        assertEquals(
            BootStages.Stage.SSHD,
            BootStages.classify("Server listening on 0.0.0.0 port 22."),
        )
        assertNull(BootStages.classify("random guest line"))

        var now = 10_000L
        val tracker = BootStageTracker(startedAtMs = 0) { now }
        assertEquals(
            "[boot +10.0s] Linux kernel starting",
            tracker.onLine("Linux version 7.3.9"),
        )
        now = 20_000L
        assertNull(tracker.onLine("Linux version again"))
        assertEquals(
            "[boot +20.0s] Docker READY",
            tracker.mark(BootStages.Stage.READY),
        )
    }

    private fun evidence(
        capabilities: Int?,
        manage: Boolean = false,
        custom: Boolean = false,
        vmProp: Boolean? = null,
        protectedProp: Boolean? = null,
    ) = AvfProbe.Evidence(
        sdkInt = 37,
        featurePresent = capabilities != null,
        managerPresent = capabilities != null,
        capabilities = capabilities,
        managePermissionGranted = manage,
        customPermissionGranted = custom,
        apexVirtPresent = capabilities != null,
        hypervisorVmSupported = vmProp,
        hypervisorProtectedVmSupported = protectedProp,
        hypervisorNodes = emptyList(),
    )

    @Test
    fun `avf verdicts`() {
        assertEquals(
            AvfProbe.Verdict.READY,
            AvfProbe.decide(
                evidence(
                    AvfProbe.CAPABILITY_NON_PROTECTED_VM,
                    manage = true, custom = true,
                )
            ),
        )
        assertEquals(
            AvfProbe.Verdict.NEEDS_GRANTS,
            AvfProbe.decide(
                evidence(AvfProbe.CAPABILITY_NON_PROTECTED_VM)
            ),
        )
        assertEquals(
            AvfProbe.Verdict.PROTECTED_ONLY,
            AvfProbe.decide(
                evidence(AvfProbe.CAPABILITY_PROTECTED_VM)
            ),
        )
        assertEquals(
            AvfProbe.Verdict.ABSENT,
            AvfProbe.decide(evidence(0)),
        )
        // Capability unreadable (permission-gated): fall back
        // to hypervisor properties.
        assertEquals(
            AvfProbe.Verdict.NEEDS_GRANTS,
            AvfProbe.decide(evidence(null, vmProp = true)),
        )
        assertEquals(
            AvfProbe.Verdict.ABSENT,
            AvfProbe.decide(evidence(null)),
        )
    }

    @Test
    fun `lan suffix only when exposed`() {
        assertEquals("", PortForwardMessages.lanSuffix(false))
        assertTrue(
            PortForwardMessages.lanSuffix(true).contains("LAN-exposed")
        )
        val msg = PortForwardMessages.proxyForwarding(
            9000, 9000,
            ProxyForwardVerification.TargetListening("ok"),
            exposeLan = true,
        )
        assertTrue(msg.contains("test channel OK"))
        assertTrue(msg.contains("LAN-exposed"))
    }

    @Test
    fun `mitigations append helper`() {
        assertEquals(
            "root=/dev/vda mitigations=off",
            GuestKernelCmdline.withMitigations("root=/dev/vda", true),
        )
        assertEquals(
            "root=/dev/vda mitigations=off",
            GuestKernelCmdline.withMitigations(
                "root=/dev/vda mitigations=off", true,
            ),
        )
        assertEquals(
            "root=/dev/vda",
            GuestKernelCmdline.withMitigations("root=/dev/vda", false),
        )
    }

    /** Run the exact heal command against a fake guest FS. */
    private fun runHeal(root: File): String {
        val process = ProcessBuilder(
            "sh", "-c",
            GuestKernelCmdline.healCommand(
                root = root.absolutePath, sudo = "",
            ),
        ).redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText()
        assertEquals(out, 0, process.waitFor())
        return out
    }

    @Test
    fun `cmdline heal limine idempotent`() {
        val root = Files.createTempDirectory("dockdroid-cmdline").toFile()
        try {
            val limine = File(root, "boot/limine/limine.conf")
            limine.parentFile?.mkdirs()
            limine.writeText(
                "timeout: 1\n\n/Alpine Linux\n" +
                    "    protocol: efi\n" +
                    "    path: boot():/vmlinuz-virt\n" +
                    "    cmdline: initrd=\\\\initramfs-virt " +
                    "root=LABEL=/ console=ttyAMA0\n"
            )
            assertEquals(
                GuestKernelCmdline.Outcome.HEALED,
                GuestKernelCmdline.outcome(runHeal(root)),
            )
            val healed = limine.readText()
            assertTrue(healed.contains("console=ttyAMA0 mitigations=off"))
            assertTrue(healed.contains("timeout: 1"))
            // Idempotent: second run is OK, flag not duplicated.
            assertEquals(
                GuestKernelCmdline.Outcome.OK,
                GuestKernelCmdline.outcome(runHeal(root)),
            )
            assertEquals(
                1,
                limine.readText().split("mitigations=off").size - 1,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `cmdline heal grub and not found`() {
        val root = Files.createTempDirectory("dockdroid-cmdline").toFile()
        try {
            assertEquals(
                GuestKernelCmdline.Outcome.NOT_FOUND,
                GuestKernelCmdline.outcome(runHeal(root)),
            )
            val grub = File(root, "boot/grub/grub.cfg")
            grub.parentFile?.mkdirs()
            grub.writeText(
                "set timeout=1\nmenuentry 'Alpine' {\n" +
                    "  linux /vmlinuz root=/dev/vda3 quiet\n" +
                    "  initrd /initramfs\n}\n"
            )
            assertEquals(
                GuestKernelCmdline.Outcome.HEALED,
                GuestKernelCmdline.outcome(runHeal(root)),
            )
            assertTrue(
                grub.readText()
                    .contains("linux /vmlinuz root=/dev/vda3 quiet mitigations=off")
            )
            assertFalse(
                grub.readText().contains("initrd /initramfs mitigations")
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
