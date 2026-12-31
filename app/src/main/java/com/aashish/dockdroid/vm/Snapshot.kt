package com.aashish.dockdroid.vm

/**
 * VM snapshot/resume — the biggest available boot-speed win.
 *
 * Cold boot to READY measured ~330 s on the author's phone (TCG).
 * A qcow2 internal snapshot (`savevm`) stores RAM + device state
 * inside the disk image; starting with `-loadvm` restores that
 * state instead of booting, so Docker should answer in well under
 * a minute (estimate — needs phone measurement, see
 * docs/SPEED.md).
 *
 * Deliberately explicit, never automatic:
 * - Saving writes roughly the guest RAM size (~2 GB) into the
 *   qcow2 and pauses the VM while it writes. On phone storage
 *   that can take minutes; the UI warns and shows progress.
 * - Resuming restores the exact moment saved: container state,
 *   guest clock (stale until NTP/chrony steps it), and network
 *   state. The app DNS proxy restarts with the VM and guest
 *   resolv.conf already points at it, so DNS should keep working.
 * - A snapshot is only valid for the exact disk image it was
 *   saved from. The marker file records when it was saved; the
 *   app deletes the marker whenever it provisions/downloads a
 *   fresh guest image, so a replaced image never resumes a stale
 *   snapshot. (Disk size/mtime cannot be the validity check:
 *   qcow2 size and mtime change on ordinary guest writes,
 *   including the save itself and every run after it.)
 * - If `-loadvm` fails, QEMU exits early and the service falls
 *   back to a normal cold boot once, logging why.
 *
 * Pure logic here; QMP/HMP transport lives in QmpClient and the
 * lifecycle in QemuVmService.
 */
object Snapshot {
    /** Internal qcow2 snapshot name. */
    const val NAME = "dockdroid-ready"

    /** HMP commands (via QMP human-monitor-command). */
    fun saveCommand(): String = "savevm $NAME"
    fun deleteCommand(): String = "delvm $NAME"

    /** QEMU command-line args to resume at startup. */
    fun loadArgs(): List<String> = listOf("-loadvm", NAME)

    /**
     * Interpret an HMP savevm/delvm reply. Success prints nothing
     * or progress lines; failure contains "Error". Anything with
     * an error marker throws so the UI never claims a snapshot
     * exists when QEMU refused to save one.
     */
    fun interpretReply(reply: String, action: String) {
        val text = reply.trim()
        if (text.contains("error", ignoreCase = true) ||
            text.contains("failed", ignoreCase = true)
        ) {
            throw QmpException("$action failed: $text")
        }
    }

    /** Marker file content: savedAtMs, diskBytes, diskModifiedMs. */
    fun encodeMarker(savedAtMs: Long, diskBytes: Long, diskModifiedMs: Long): String =
        "$savedAtMs\n$diskBytes\n$diskModifiedMs\n"

    data class Marker(
        val savedAtMs: Long,
        val diskBytes: Long,
        val diskModifiedMs: Long,
    )

    fun decodeMarker(content: String): Marker? {
        val parts = content.trim().lines().map { it.trim().toLongOrNull() }
        if (parts.size != 3 || parts.any { it == null }) return null
        return Marker(parts[0]!!, parts[1]!!, parts[2]!!)
    }

    /**
     * A marker is usable if it exists and parses. Image replacement
     * is handled by deleting the marker at provision time, not by
     * comparing disk size/mtime (both change on normal guest
     * writes). [currentDiskBytes] only guards the disk being gone.
     */
    fun isMarkerUsable(marker: Marker?, currentDiskBytes: Long): Boolean =
        marker != null && currentDiskBytes > 0
}
