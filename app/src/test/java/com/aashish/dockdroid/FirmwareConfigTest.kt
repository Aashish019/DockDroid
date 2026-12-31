package com.aashish.dockdroid

import com.aashish.dockdroid.vm.DownloadAsset
import com.aashish.dockdroid.vm.FirmwareConfig
import com.aashish.dockdroid.vm.SetupCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirmwareConfigTest {

    @Test
    fun `firmware is bundled asset with pinned hash and size`() {
        // edk2-aarch64-code.fd from Termux qemu-common, proven on the
        // author's phone: -bios boots Alpine. Fetch script enforces
        // the same pin; update both together if upstream changes.
        assertEquals("firmware/QEMU_EFI.fd", FirmwareConfig.ASSET_PATH)
        assertEquals("QEMU_EFI.fd", FirmwareConfig.FILE_NAME)
        assertEquals(
            "47765fe344818cbc464b1c14ae658fb4b854f5c2ceffa982" +
                "411731eb4865594d",
            FirmwareConfig.SHA256,
        )
        assertTrue(DownloadAsset.SHA256_HEX.matches(FirmwareConfig.SHA256))
        assertEquals(67_108_864L, FirmwareConfig.SIZE_BYTES)
    }

    @Test
    fun `canProvision when firmware missing but bundled`() {
        val setup = SetupCheck(
            diskImagePresent = true,
            firmwarePresent = false,
            bundledFirmwareAssetPresent = true,
        )
        assertTrue(setup.canProvision)
        assertFalse(setup.canStart)
    }

    @Test
    fun `cannot provision firmware when asset not bundled`() {
        val setup = SetupCheck(
            diskImagePresent = true,
            firmwarePresent = false,
            bundledFirmwareAssetPresent = false,
        )
        assertFalse(setup.canProvision)
    }

    @Test
    fun `canStart needs qemu disk and firmware`() {
        assertTrue(
            SetupCheck(
                qemuBinaryPresent = true,
                diskImagePresent = true,
                firmwarePresent = true,
            ).canStart
        )
        assertFalse(
            SetupCheck(
                qemuBinaryPresent = true,
                diskImagePresent = true,
                firmwarePresent = false,
                bundledFirmwareAssetPresent = true,
            ).canStart
        )
    }
}
