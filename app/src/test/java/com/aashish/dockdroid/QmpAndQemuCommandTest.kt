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
            JSONObject().put("command-line", "hostfwd_add net0 tcp::8081-:80"),
        )
        assertEquals("human-monitor-command", msg.getString("execute"))
        assertEquals(
            "hostfwd_add net0 tcp::8081-:80",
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
        assertTrue(joined.contains("-accel tcg,thread=multi"))
        assertTrue(joined.contains("-cpu max"))
        assertTrue(joined.contains("-smp 4"))
        assertTrue(joined.contains("-m 2048"))
        assertTrue(joined.contains("hostfwd=tcp::2222-:22"))
        assertTrue(joined.contains("hostfwd=tcp::8080-:8080"))
        assertTrue(joined.contains("-device virtio-net-pci,netdev=net0"))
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
            assertTrue(cmd.contains("virtio-rng-pci"))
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
        assertTrue(cmd.joinToString(" ").contains("hostfwd=tcp::9000-:9000"))
    }
}
