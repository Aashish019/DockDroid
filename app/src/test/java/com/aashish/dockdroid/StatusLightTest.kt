package com.aashish.dockdroid

import com.aashish.dockdroid.vm.StatusLightColour
import com.aashish.dockdroid.vm.VmStatus
import com.aashish.dockdroid.vm.statusLight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusLightTest {

    @Test
    fun `every status maps to colour and non-blank label`() {
        for (status in VmStatus.values()) {
            assertTrue(statusLight(status).label.isNotBlank())
        }
    }

    @Test
    fun `ready green, transitional amber, error red, stopped grey`() {
        assertEquals(StatusLightColour.GREEN, statusLight(VmStatus.READY).colour)
        for (s in listOf(
            VmStatus.STARTING, VmStatus.RUNNING,
            VmStatus.STOPPING, VmStatus.PROVISIONING,
        )) {
            assertEquals("$s", StatusLightColour.AMBER, statusLight(s).colour)
        }
        assertEquals(StatusLightColour.RED, statusLight(VmStatus.ERROR).colour)
        assertEquals(
            StatusLightColour.RED, statusLight(VmStatus.SETUP_MISSING).colour
        )
        assertEquals(StatusLightColour.GREY, statusLight(VmStatus.STOPPED).colour)
    }
}
