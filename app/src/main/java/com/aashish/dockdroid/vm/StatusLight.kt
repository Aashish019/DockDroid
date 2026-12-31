package com.aashish.dockdroid.vm

/**
 * Status indication light mapping (pure, unit-tested). Colour is
 * never the only signal: every state also has a text label, shown
 * next to the dot and used as its accessibility description.
 */
enum class StatusLightColour { GREEN, AMBER, RED, GREY }

data class StatusLight(val colour: StatusLightColour, val label: String)

fun statusLight(status: VmStatus): StatusLight = when (status) {
    VmStatus.READY -> StatusLight(StatusLightColour.GREEN, "Ready — Docker responding")
    VmStatus.STARTING -> StatusLight(StatusLightColour.AMBER, "Starting…")
    VmStatus.RUNNING -> StatusLight(StatusLightColour.AMBER, "Booting — Docker not ready yet")
    VmStatus.STOPPING -> StatusLight(StatusLightColour.AMBER, "Stopping…")
    VmStatus.PROVISIONING -> StatusLight(StatusLightColour.AMBER, "Setting up guest image…")
    VmStatus.ERROR -> StatusLight(StatusLightColour.RED, "Error")
    VmStatus.SETUP_MISSING -> StatusLight(StatusLightColour.RED, "Setup incomplete")
    VmStatus.STOPPED -> StatusLight(StatusLightColour.GREY, "Stopped")
}
