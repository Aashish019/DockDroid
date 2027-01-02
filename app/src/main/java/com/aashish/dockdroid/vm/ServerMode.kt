package com.aashish.dockdroid.vm

/**
 * Server-mode settings: DockDroid's main goal is a fast phone
 * server (real Docker, which Termux cannot provide), so the
 * always-on behaviours are explicit, persisted toggles rather
 * than hidden defaults.
 *
 * Defaults are deliberately conservative:
 * - LAN exposure is per-forward opt-in (see [PortForward.exposeLan]),
 *   never a global switch, and built-in SSH/web forwards stay
 *   loopback-only.
 * - Auto-start and watchdog VM restart are OFF until the user
 *   asks for an unattended server.
 * - QEMU iothread and guest `mitigations=off` are ON (speed
 *   measures from docs/COMPETITORS.md) but toggleable for
 *   phone A/B measurement and as an escape hatch.
 */
data class ServerSettings(
    /** Start (or snapshot-resume) the VM when the app launches. */
    val autoStartOnLaunch: Boolean = false,
    /**
     * Restart the whole VM after repeated Docker watchdog probe
     * failures. Default off: a restart is disruptive (containers
     * restore from snapshot/boot state), so logging-only is the
     * safe default.
     */
    val watchdogRestartVm: Boolean = false,
    /** Dedicated QEMU iothread for virtio-blk (pull/extraction). */
    val qemuIoThread: Boolean = true,
    /**
     * Append `mitigations=off` to the guest kernel cmdline.
     * Under TCG the guest ISA is emulated, so speculative-
     * execution mitigations buy nothing; Podroid reports
     * 5-15% on syscall-heavy work (their measurement, not ours).
     */
    val mitigationsOff: Boolean = true,
    /**
     * Direct kernel boot (-kernel/-initrd, skip edk2+Limine).
     * Default off; needs guest-v2 kernel assets on disk,
     * otherwise the app falls back to edk2, and an early QEMU
     * exit retries once via edk2. docs/SPEED.md.
     */
    val directKernelBoot: Boolean = false,
    /**
     * Guest I/O tuning heal at READY: mq-deadline scheduler +
     * ext4 remount noatime,commit=60. Default on (reversible,
     * runtime-only; re-applied each boot).
     */
    val guestIoTuning: Boolean = true,
    /**
     * zram swap (lz4, 1.5x guest RAM) heal at READY. Default
     * OFF despite one phone run 290s vs 339s baseline
     * (2027-01-02): single sample, and nodefaults variance
     * alone was 193-253s, larger than the 49s zram delta.
     * Compression costs emulated CPU and snapshot RAM.
     * Needs repeated A/B before defaulting on.
     */
    val zramSwap: Boolean = false,
    /**
     * ext4 nobarrier remount. Default off: faster journal
     * commits, but a killed QEMU / dead battery can corrupt
     * the guest filesystem.
     */
    val ext4NoBarrier: Boolean = false,
    /** quiet loglevel=3 cmdline (next cold boot). Default off. */
    val quietBoot: Boolean = false,
    /**
     * QEMU -nodefaults. Default ON: phone 193s and 253s vs
     * 339s baseline (2027-01-02, both runs faster despite
     * variance); early-exit fallback retries without it.
     * Explicit user toggle-off in prefs is still respected.
     */
    val qemuNoDefaults: Boolean = true,
    /** Drive cache mode; unsafe = corruption risk if killed. */
    val diskCacheMode: DiskCacheMode = DiskCacheMode.WRITEBACK,
) {
    companion object {
        val DEFAULT = ServerSettings()

        // SharedPreferences keys (same "dockdroid" prefs file the
        // ViewModel already uses for saved port forwards; the
        // service reads them directly at VM start).
        const val PREF_AUTO_START = "server_auto_start"
        const val PREF_WATCHDOG_RESTART = "server_watchdog_restart"
        const val PREF_QEMU_IOTHREAD = "server_qemu_iothread"
        const val PREF_MITIGATIONS_OFF = "server_mitigations_off"
        const val PREF_DIRECT_KERNEL = "server_direct_kernel"
        const val PREF_GUEST_IO_TUNING = "server_guest_io_tuning"
        const val PREF_ZRAM_SWAP = "server_zram_swap"
        const val PREF_EXT4_NOBARRIER = "server_ext4_nobarrier"
        const val PREF_QUIET_BOOT = "server_quiet_boot"
        const val PREF_QEMU_NODEFAULTS = "server_qemu_nodefaults"
        const val PREF_DISK_CACHE = "server_disk_cache"
    }
}

/**
 * Docker watchdog decision logic. Pure so the threshold /
 * reset / restart behaviour is unit-testable without a guest.
 *
 * The service probes `docker info` periodically after READY.
 * One failure proves nothing under TCG (a heavy pull can starve
 * dockerd for a while), so only [FAILURE_THRESHOLD] consecutive
 * failures count as "Docker unresponsive". A single success
 * resets the counter.
 */
class WatchdogPolicy(
    private val failureThreshold: Int = FAILURE_THRESHOLD,
) {
    enum class Decision {
        /** Probe succeeded (or counter reset); nothing to do. */
        OK,

        /** Failed, but below threshold; log and keep watching. */
        LOG_FAILURE,

        /** Threshold reached; log loudly, do not restart. */
        LOG_UNRESPONSIVE,

        /** Threshold reached and restart toggle is on. */
        RESTART_VM,
    }

    var consecutiveFailures: Int = 0
        private set

    fun onProbe(success: Boolean, restartEnabled: Boolean): Decision {
        if (success) {
            consecutiveFailures = 0
            return Decision.OK
        }
        consecutiveFailures++
        return when {
            consecutiveFailures < failureThreshold -> Decision.LOG_FAILURE
            restartEnabled -> Decision.RESTART_VM
            else -> Decision.LOG_UNRESPONSIVE
        }
    }

    fun reset() {
        consecutiveFailures = 0
    }

    companion object {
        /** 3 probes at the service interval (~60 s) ≈ 3 minutes. */
        const val FAILURE_THRESHOLD = 3
        const val PROBE_INTERVAL_MS = 60_000L

        /**
         * Per-probe budget. Generous because dockerd under TCG
         * can be slow while busy; still bounded so a wedged
         * guest is detected in minutes, not tens of minutes.
         */
        const val PROBE_TIMEOUT_MS = 90_000
    }
}

/**
 * Cold-boot stage timing for the Logs tab.
 *
 * Podroid's QEMU boot-to-ready is 33-44 s vs our ~330 s
 * (docs/COMPETITORS.md); before optimising blindly we need to
 * know where our time goes. The service feeds every serial
 * console line through [classify]; the first line matching a
 * stage emits one `[boot +12.3s] stage` log line. Stages are
 * deliberately coarse (firmware / bootloader / kernel /
 * initramfs / OpenRC / sshd / dockerd / READY) and matching is
 * substring-based on text the guest already prints, so this
 * works on existing images with no guest changes.
 */
object BootStages {
    enum class Stage(val label: String) {
        QEMU_LAUNCH("QEMU launched"),
        FIRMWARE("edk2 firmware"),
        BOOTLOADER("bootloader (Limine/GRUB)"),
        KERNEL("Linux kernel starting"),
        INITRAMFS("initramfs / mounting root"),
        OPENRC("OpenRC init"),
        NETWORKING("networking starting"),
        SSH_KEY("SSH key installed"),
        SSHD("sshd starting (serial)"),
        SSH_REACHABLE("sshd reachable (SSH banner)"),
        SSH_AUTH("SSH login works"),
        CONTAINERD("containerd starting"),
        DOCKERD("dockerd starting"),
        DOCKER_API("Docker API answering"),
        READY("Docker READY"),
        HEALS_DONE("post-READY heals done"),
    }

    /** Stage a serial line belongs to, or null. Pure. */
    fun classify(line: String): Stage? {
        val l = line.lowercase()
        return when {
            "uefi firmware" in l || "bdsdxe" in l ||
                "armtrnglib" in l || "tpm2" in l -> Stage.FIRMWARE
            "limine" in l || "grub" in l ||
                "loading boot" in l && "uefi" in l -> Stage.BOOTLOADER
            "linux version" in l || "booting linux" in l ||
                "kernel command line" in l -> Stage.KERNEL
            "mounting root" in l || "switch_root" in l ||
                "freeing initrd" in l || "run /init" in l -> Stage.INITRAMFS
            "openrc" in l || "alpine init" in l ||
                "loading boot drivers" in l -> Stage.OPENRC
            // Alpine OpenRC ebegin lines (author boot
            // 2027-01-02: sshd/dockerd stages missing —
            // Alpine says "Starting OpenSSH server" and
            // "Starting Docker Daemon"/"Starting docker",
            // neither matched the old patterns; sshd's
            // "Server listening" goes to syslog, not serial).
            "starting networking" in l || "udhcpc" in l ||
                "dhcp" in l && "lease" in l -> Stage.NETWORKING
            "dockdroid-ssh-key: installed" in l ||
                "installing dockdroid ssh key" in l ->
                Stage.SSH_KEY
            "server listening on" in l && "22" in l ||
                "starting sshd" in l ||
                "starting openssh" in l ||
                "openssh server" in l -> Stage.SSHD
            "starting containerd" in l ||
                "containerd" in l && "starting" in l ->
                Stage.CONTAINERD
            "dockdroid-marker:" in l ||
                "starting docker" in l || "dockerd" in l ||
                "docker daemon" in l ||
                "api listen" in l -> Stage.DOCKERD
            else -> null
        }
    }

    /** `[boot +123.4s] Docker READY` — one decimal, monotonic. */
    fun format(stage: Stage, elapsedMs: Long): String {
        val seconds = elapsedMs.coerceAtLeast(0) / 1000.0
        return "[boot +${"%.1f".format(seconds)}s] ${stage.label}"
    }
}

/**
 * Stateful first-occurrence tracker for [BootStages]. The
 * service owns one per VM start; [onLine] returns the log line
 * to append when a stage is seen for the first time.
 */
class BootStageTracker(
    private val startedAtMs: Long,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val times = mutableListOf<BootStageTime>()

    @Synchronized
    fun mark(stage: BootStages.Stage): String? {
        if (times.any { it.stage == stage }) return null
        val elapsedMs = (nowMs() - startedAtMs).coerceAtLeast(0)
        times += BootStageTime(stage, elapsedMs)
        return BootStages.format(stage, elapsedMs)
    }

    fun onLine(line: String): String? =
        BootStages.classify(line)?.let { mark(it) }

    /** Dashboard boot-timer snapshot (see BootTimer.kt). */
    @Synchronized
    fun snapshot(resumeSnapshot: Boolean = false): BootTiming =
        BootTiming(
            startedAtMs = startedAtMs,
            stages = times.toList(),
            finished = times.any {
                it.stage == BootStages.Stage.READY
            },
            resumeSnapshot = resumeSnapshot,
        )
}


/**
 * Readiness-probe pacing (author boot 2027-01-02: OpenRC at
 * 40.5s, READY at 339s — a 298s gap with no sshd/dockerd
 * stage lines). Until sshd answers, probing is a cheap TCP
 * banner check host-side (slirp refuses fast, guest spends
 * nothing), so poll often. Once sshd is up, every full
 * SSH+Docker probe costs the emulated guest a handshake,
 * auth and a docker CLI run on the same 2 vCPUs dockerd is
 * starting on — polling that every 5-15s competes with the
 * startup it is waiting for. So full probes are spaced
 * wider, and the probe command fails fast when the docker
 * socket does not exist yet (see DockerController).
 */
object ReadyProbePolicy {
    /** TCP banner checks before sshd is reachable. */
    const val BANNER_INTERVAL_MS = 2_000L

    /** Full SSH+Docker probes once sshd answers. */
    const val DOCKER_INTERVAL_MS = 10_000L

    /** Banner read/connect budget per check. */
    const val BANNER_TIMEOUT_MS = 2_000

    fun intervalMs(sshdReachable: Boolean): Long =
        if (sshdReachable) DOCKER_INTERVAL_MS
        else BANNER_INTERVAL_MS
}
