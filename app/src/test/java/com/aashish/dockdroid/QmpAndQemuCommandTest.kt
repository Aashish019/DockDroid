package com.aashish.dockdroid

import com.aashish.dockdroid.vm.PortForward
import com.aashish.dockdroid.vm.QemuCommand
import com.aashish.dockdroid.vm.QmpClient
import com.aashish.dockdroid.vm.VmPaths
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class QmpAndQemuCommandTest {

    @Test
    fun `qmp execute message shape`() {
        val msg = QmpClient.buildExecute(
            "human-monitor-command",
            JSONObject().put("command-line", "hostfwd_add net0 tcp:127.0.0.1:8081-:80"),
        )
        assertEquals("human-monitor-command", msg.getString("execute"))
        assertEquals(
            "hostfwd_add net0 tcp:127.0.0.1:8081-:80",
            msg.getJSONObject("arguments").getString("command-line"),
        )
    }

    @Test
    fun `qmp execute without arguments omits the field`() {
        val msg = QmpClient.buildExecute("system_powerdown")
        assertEquals("system_powerdown", msg.getString("execute"))
        assertFalse(msg.has("arguments"))
    }

    private fun fakePaths(): VmPaths {
        val tmp = File(System.getProperty("java.io.tmpdir"), "dockdroid-test")
        return VmPaths(tmp, "/data/app/lib/arm64")
    }

    @Test
    fun `tcg command line when kvm unavailable`() {
        val cmd = QemuCommand.build(fakePaths(), kvmAvailable = false)
        val joined = cmd.joinToString(" ")
        assertTrue(joined.contains("-machine virt"))
        // No firmware boot-menu/splash pause.
        assertTrue(joined.contains("-boot menu=off,splash-time=0"))
        assertTrue(joined.contains("-accel tcg,thread=multi,tb-size=512")) // 2048MB guest
        // cortex-a72, not max: measured cached hello-world 30.7s vs 50s
        // at 2 vCPUs on the author's phone.
        assertTrue(joined.contains("-cpu cortex-a72"))
        assertFalse(joined.contains("-cpu max"))
        assertFalse(joined.contains("-cpu host"))
        assertTrue(joined.contains("-smp 2")) // measured: 4 vCPUs gave no speedup
        assertTrue(joined.contains("-m 2048"))
        // Host forwards bind loopback ONLY — never all interfaces, or
        // guest SSH/Docker ports would be exposed to the LAN.
        assertTrue(joined.contains("hostfwd=tcp:127.0.0.1:2222-:22"))
        assertTrue(joined.contains("hostfwd=tcp:127.0.0.1:8080-:8080"))
        assertFalse(joined.contains("hostfwd=tcp::"))
        // Guest DNS is slirp's forwarder. A 1.1.1.1 pin timed out on
        // the author's phone (nginx pull, 2026-12-31); 10.0.2.3 worked.
        assertTrue(joined.contains("dns=10.0.2.3"))
        assertTrue(joined.contains("guestfwd=tcp:10.0.2.100:53-tcp:127.0.0.1:5353"))
        assertTrue(!joined.contains("restrict=on"))
        assertFalse(joined.contains("1.1.1.1"))
        // romfile= disables the PXE option ROM we do not ship.
        assertTrue(joined.contains("-device virtio-net-pci,netdev=net0,romfile="))
        assertTrue(joined.contains("-device virtio-rng-pci,romfile="))
        // Per-disk iothread (server/speed round).
        assertTrue(joined.contains("-object iothread,id=iothread0"))
        assertTrue(joined.contains("if=none,id=drive0"))
        assertTrue(
            joined.contains(
                "-device virtio-blk-pci,drive=drive0," +
                    "iothread=iothread0,romfile="
            )
        )
        assertTrue(joined.contains("-qmp unix:"))
        assertTrue(cmd.contains("-nographic"))
        assertFalse(joined.contains("kvm"))
    }

    @Test
    fun `kvm command line when kvm available`() {
        val cmd = QemuCommand.build(fakePaths(), kvmAvailable = true)
        val joined = cmd.joinToString(" ")
        assertTrue(joined.contains("-accel kvm"))
        assertTrue(joined.contains("-cpu host"))
        assertFalse(joined.contains("cortex-a72"))
        assertTrue(joined.contains("-smp 2"))
        assertFalse(joined.contains("tcg"))
    }

    @Test
    fun `firmware bios flag added when firmware file exists`() {
        val paths = fakePaths()
        paths.firmware.parentFile?.mkdirs()
        paths.firmware.writeBytes(byteArrayOf(1, 2, 3))
        try {
            val cmd = QemuCommand.build(paths, kvmAvailable = false)
            assertTrue(cmd.joinToString(" ").contains("-bios"))
            assertTrue(cmd.joinToString(" ").contains("QEMU_EFI.fd"))
            assertTrue(cmd.contains("virtio-rng-pci,romfile="))
        } finally {
            paths.firmware.delete()
        }
        val without = QemuCommand.build(paths, kvmAvailable = false)
        assertFalse(without.contains("-bios"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `port forward rejects bad protocol`() {
        PortForward(8080, 80, protocol = "tcp;id")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `port forward rejects out of range port`() {
        PortForward(70000, 80)
    }

    @Test
    fun `extra forwards are added to netdev`() {
        val cmd = QemuCommand.build(
            fakePaths(),
            kvmAvailable = false,
            extraForwards = listOf(PortForward(9000, 9000)),
        )
        assertTrue(cmd.joinToString(" ").contains("hostfwd=tcp:127.0.0.1:9000-:9000"))
    }

    @Test
    fun `dynamic hostfwd commands bind loopback`() {
        val forward = PortForward(8081, 80)
        assertEquals(
            "hostfwd_add net0 tcp:127.0.0.1:8081-:80",
            QmpClient.hostFwdAddCommand(forward),
        )
        assertEquals(
            "hostfwd_remove net0 tcp:127.0.0.1:8081",
            QmpClient.hostFwdRemoveCommand(forward),
        )
    }

    @Test
    fun `dynamic hostfwd add variants implicit then explicit guest`() {
        // Phone 2027-01-01: dynamic add failed "socket not
        // created" (our QmpClient soTimeout-before-connect bug,
        // not QEMU); both spellings verified on
        // desktop QEMU 8.2.2. Never a no-host-address variant
        // (would bind all interfaces).
        val commands = QmpClient.hostFwdAddCommands(PortForward(8081, 8081))
        assertEquals(
            listOf(
                "hostfwd_add net0 tcp:127.0.0.1:8081-:8081",
                "hostfwd_add net0 tcp:127.0.0.1:8081-10.0.2.15:8081",
            ),
            commands,
        )
        assertTrue(commands.all { it.contains("tcp:127.0.0.1:") })
    }

    @Test
    fun `port forward store round trip drops builtins and junk`() {
        val encoded = com.aashish.dockdroid.vm.PortForwardStore.encode(
            listOf(
                PortForward(2222, 22, builtIn = true),
                PortForward(8081, 8081, viaProxy = true),
                PortForward(9000, 9000, protocol = "udp", exposeLan = true),
            )
        )
        assertEquals("8081:8081:tcp,9000:9000:udp:lan", encoded)
        assertEquals(
            listOf(
                PortForward(8081, 8081),
                PortForward(9000, 9000, protocol = "udp", exposeLan = true),
            ),
            com.aashish.dockdroid.vm.PortForwardStore.decode(encoded),
        )
        assertEquals(
            emptyList<PortForward>(),
            com.aashish.dockdroid.vm.PortForwardStore.decode(null),
        )
        assertEquals(
            listOf(PortForward(8081, 8081)),
            com.aashish.dockdroid.vm.PortForwardStore.decode(
                "junk,80:80:tcp,8081:8081:tcp,8081:9999:tcp,70000:1:tcp"
            ),
        )
    }

    @Test
    fun `empty hmp hostfwd add reply is success`() {
        QmpClient.interpretHostFwdAddReply("")
        QmpClient.interpretHostFwdAddReply("  \r\n")
    }

    @Test(expected = com.aashish.dockdroid.vm.QmpException::class)
    fun `non-empty hmp hostfwd add reply is failure`() {
        // HMP reports hostfwd errors as output text, not QMP errors;
        // treating this as success saved forwards QEMU had rejected.
        QmpClient.interpretHostFwdAddReply("Could not set up host forwarding rule")
    }

    @Test
    fun `hmp hostfwd remove removed reply is success`() {
        // Real QEMU 8.2.2 success output. Treating this as an error made
        // every removal fail in the UI even though the rule was removed.
        QmpClient.interpretHostFwdRemoveReply(
            "host forwarding rule for tcp:127.0.0.1:9000 removed"
        )
        QmpClient.interpretHostFwdRemoveReply(
            "host forwarding rule for tcp:127.0.0.1:9000 removed\r\n"
        )
    }

    @Test(expected = com.aashish.dockdroid.vm.QmpException::class)
    fun `hmp hostfwd remove not found reply is failure`() {
        QmpClient.interpretHostFwdRemoveReply(
            "host forwarding rule for tcp:127.0.0.1:9000 not found"
        )
    }

    @Test(expected = com.aashish.dockdroid.vm.QmpException::class)
    fun `empty hmp hostfwd remove reply is failure`() {
        // Remove always confirms with "... removed"; silence is not success.
        QmpClient.interpretHostFwdRemoveReply("")
    }

    @Test(expected = com.aashish.dockdroid.vm.QmpException::class)
    fun `unexpected hmp hostfwd remove reply is failure`() {
        QmpClient.interpretHostFwdRemoveReply("invalid command")
    }

    @Test
    fun `tb size and iothread toggle`() {
        assertEquals(512, QemuCommand.tbSizeMb(2048))
        assertEquals(512, QemuCommand.tbSizeMb(4096))
        assertEquals(256, QemuCommand.tbSizeMb(1024))
        val noIo = QemuCommand.build(
            fakePaths(),
            config = com.aashish.dockdroid.vm.VmConfig(
                useIoThread = false, ramMb = 1024,
            ),
            kvmAvailable = false,
        ).joinToString(" ")
        assertTrue(noIo.contains("tb-size=256"))
        assertFalse(noIo.contains("iothread"))
        assertTrue(noIo.contains("if=virtio,cache=writeback"))
    }

    @Test
    fun `lan forward binds all interfaces, builtins stay loopback`() {
        val cmd = QemuCommand.build(
            fakePaths(), kvmAvailable = false,
            extraForwards = listOf(
                PortForward(9000, 9000, exposeLan = true),
                PortForward(9001, 9001),
            ),
        ).joinToString(" ")
        assertTrue(cmd.contains("hostfwd=tcp:0.0.0.0:9000-:9000"))
        assertTrue(cmd.contains("hostfwd=tcp:127.0.0.1:9001-:9001"))
        assertTrue(cmd.contains("hostfwd=tcp:127.0.0.1:2222-:22"))
        assertEquals(
            "hostfwd_add net0 tcp:0.0.0.0:9000-:9000",
            QmpClient.hostFwdAddCommand(
                PortForward(9000, 9000, exposeLan = true)
            ),
        )
        assertEquals(
            "hostfwd_remove net0 tcp:0.0.0.0:9000",
            QmpClient.hostFwdRemoveCommand(
                PortForward(9000, 9000, exposeLan = true)
            ),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `builtin forward cannot be lan exposed`() {
        PortForward(2222, 22, builtIn = true, exposeLan = true)
    }

    @Test
    fun `loadvm only when resuming snapshot`() {
        val cold = QemuCommand.build(fakePaths(), kvmAvailable = false)
        assertFalse(cold.contains("-loadvm"))
        val resumed = QemuCommand.build(
            fakePaths(), kvmAvailable = false, loadSnapshot = true,
        )
        val idx = resumed.indexOf("-loadvm")
        assertTrue(idx >= 0)
        assertEquals("dockdroid-ready", resumed[idx + 1])
    }

    @Test
    fun `direct kernel boot only when enabled and assets present`() {
        val paths = fakePaths()
        paths.kernel.parentFile?.mkdirs()
        paths.kernel.writeBytes(byteArrayOf(1))
        paths.initrd.writeBytes(byteArrayOf(2))
        try {
            // Flag off (default): proven -bios path, no -kernel.
            val off = QemuCommand.build(paths, kvmAvailable = false)
            assertFalse(off.contains("-kernel"))
            // Flag on + assets present: direct kernel, no -bios.
            val on = QemuCommand.build(
                paths,
                config = com.aashish.dockdroid.vm.VmConfig(
                    directKernelBoot = true,
                    kernelAppend = "console=ttyAMA0 root=/dev/vda3",
                ),
                kvmAvailable = false,
            )
            assertTrue(on.contains("-kernel"))
            assertTrue(on.contains("-initrd"))
            assertTrue(on.joinToString(" ").contains("root=/dev/vda3"))
            assertFalse(on.contains("-bios"))
        } finally {
            paths.kernel.delete()
            paths.initrd.delete()
        }
        // Flag on but assets missing: fall back, never fail to boot.
        val fallback = QemuCommand.build(
            paths,
            config = com.aashish.dockdroid.vm.VmConfig(directKernelBoot = true),
            kvmAvailable = false,
        )
        assertFalse(fallback.contains("-kernel"))
    }
}
