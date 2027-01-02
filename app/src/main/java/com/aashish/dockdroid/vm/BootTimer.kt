package com.aashish.dockdroid.vm

/**
 * Boot timer shown on the Dashboard (author request
 * 2027-01-02: "set a timestamp for booting and docker/ssh
 * fully open so that I can ss you" — screenshot).
 *
 * Definitions, kept explicit so screenshots are comparable
 * across A/B toggle tests:
 * - "VM booted" = guest sshd listening (serial stage
 *   [BootStages.Stage.SSHD]); if that line is missed (quiet
 *   boot, snapshot resume) the first of dockerd/OpenRC seen
 *   is used instead.
 * - "SSH/Docker fully open" = READY: SSH answered and
 *   `docker info` succeeded. This is also the headline
 *   "READY in Xs" total.
 *
 * Pure data + formatting/encoding; the service publishes
 * snapshots into VmUiState as stages occur and persists the
 * finished timing so the last boot survives app restarts.
 */
data class BootStageTime(
    val stage: BootStages.Stage,
    val elapsedMs: Long,
)

data class BootTiming(
    /** Wall-clock start (tap Start / service start), for live ticking. */
    val startedAtMs: Long,
    val stages: List<BootStageTime> = emptyList(),
    /** True once READY was reached. */
    val finished: Boolean = false,
    /** This start resumed a snapshot instead of cold booting. */
    val resumeSnapshot: Boolean = false,
) {
    fun elapsedOf(stage: BootStages.Stage): Long? =
        stages.firstOrNull { it.stage == stage }?.elapsedMs

    /** VM booted: sshd listening, else dockerd/OpenRC fallback. */
    val vmElapsedMs: Long?
        get() = elapsedOf(BootStages.Stage.SSH_REACHABLE)
            ?: elapsedOf(BootStages.Stage.SSHD)
            ?: elapsedOf(BootStages.Stage.DOCKERD)
            ?: elapsedOf(BootStages.Stage.OPENRC)

    /** SSH/Docker fully open (READY). */
    val readyElapsedMs: Long?
        get() = elapsedOf(BootStages.Stage.READY)

    /** Live elapsed while booting; final total once READY. */
    fun elapsedMs(nowMs: Long): Long =
        readyElapsedMs ?: (nowMs - startedAtMs).coerceAtLeast(0)

    /**
     * Headline for the card, e.g.
     * "READY in 410s (VM 349s, SSH/Docker 410s)".
     * While booting: "Booting… 123s".
     */
    fun headline(nowMs: Long): String {
        val ready = readyElapsedMs
        if (ready == null) {
            return "Booting… ${formatSeconds(elapsedMs(nowMs))}"
        }
        val vm = vmElapsedMs?.let { formatSeconds(it) } ?: "—"
        return "READY in ${formatSeconds(ready)} " +
            "(VM $vm, SSH/Docker ${formatSeconds(ready)})"
    }

    /** Plain text for copy/share: headline + every stage line. */
    fun shareText(nowMs: Long): String = buildString {
        append("DockDroid boot time")
        if (resumeSnapshot) append(" (snapshot resume)")
        append('\n')
        append(headline(nowMs))
        append('\n')
        append(
            "VM = guest booted (sshd listening); " +
                "SSH/Docker = Docker fully open (READY)."
        )
        stages.forEach { stageTime ->
            append('\n')
            append(
                BootStages.format(
                    stageTime.stage, stageTime.elapsedMs,
                )
            )
        }
    }

    /**
     * SharedPreferences encoding (single string, no JSON dep):
     * "v1|startedAtMs|finished|resume|STAGE:elapsedMs,..."
     */
    fun encode(): String = buildString {
        append("v1|")
        append(startedAtMs)
        append('|')
        append(if (finished) 1 else 0)
        append('|')
        append(if (resumeSnapshot) 1 else 0)
        append('|')
        append(
            stages.joinToString(",") {
                "${it.stage.name}:${it.elapsedMs}"
            }
        )
    }

    companion object {
        const val PREF_LAST_BOOT = "last_boot_timing"

        fun formatSeconds(elapsedMs: Long): String =
            "${(elapsedMs.coerceAtLeast(0) + 500) / 1000}s"

        fun decode(encoded: String?): BootTiming? {
            if (encoded.isNullOrBlank()) return null
            val parts = encoded.split("|")
            if (parts.size != 5 || parts[0] != "v1") return null
            val startedAtMs = parts[1].toLongOrNull() ?: return null
            val stages = if (parts[4].isBlank()) {
                emptyList()
            } else {
                parts[4].split(",").mapNotNull { entry ->
                    val kv = entry.split(":")
                    if (kv.size != 2) return@mapNotNull null
                    val stage = BootStages.Stage.entries
                        .firstOrNull { it.name == kv[0] }
                        ?: return@mapNotNull null
                    val elapsed = kv[1].toLongOrNull()
                        ?: return@mapNotNull null
                    BootStageTime(stage, elapsed)
                }
            }
            return BootTiming(
                startedAtMs = startedAtMs,
                stages = stages,
                finished = parts[2] == "1",
                resumeSnapshot = parts[3] == "1",
            )
        }
    }
}


/**
 * Stop timer (author 2027-01-02: "stop time also very
 * high"). Same idea as boot timer: live elapsed while
 * STOPPING, final duration + how it ended, persisted.
 * Outcome tells whether the 60s ACPI grace was the cost
 * (grace-expired) or the guest shut down cleanly sooner.
 */
data class StopTiming(
    val startedAtMs: Long,
    /** Null while still stopping. */
    val durationMs: Long? = null,
    /** clean / grace-expired-killed / rejected-killed / short-grace */
    val outcome: String? = null,
) {
    fun headline(nowMs: Long): String {
        val d = durationMs
        return if (d == null) {
            "Stopping… " +
                BootTiming.formatSeconds(nowMs - startedAtMs)
        } else {
            "Stopped in ${BootTiming.formatSeconds(d)}" +
                (outcome?.let { " ($it)" } ?: "")
        }
    }

    fun encode(): String =
        "v1|$startedAtMs|${durationMs ?: -1}|${outcome ?: ""}"

    companion object {
        const val PREF_LAST_STOP = "last_stop_timing"

        fun decode(encoded: String?): StopTiming? {
            if (encoded.isNullOrBlank()) return null
            val parts = encoded.split("|")
            if (parts.size != 4 || parts[0] != "v1") return null
            val started = parts[1].toLongOrNull() ?: return null
            val duration = parts[2].toLongOrNull() ?: return null
            return StopTiming(
                startedAtMs = started,
                durationMs = duration.takeIf { it >= 0 },
                outcome = parts[3].ifBlank { null },
            )
        }
    }
}
