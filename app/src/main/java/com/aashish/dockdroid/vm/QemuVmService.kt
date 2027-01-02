package com.aashish.dockdroid.vm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.net.ConnectivityManager
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aashish.dockdroid.MainActivity
import com.aashish.dockdroid.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Foreground service that owns the QEMU process.
 *
 * Why a foreground service: Android will happily kill a background process
 * (and its child QEMU) when the user switches apps. A persistent
 * notification + partial WakeLock is the sanctioned way to say "the user
 * explicitly started this VM and wants it to keep running".
 *
 * Shutdown order is deliberate:
 *   1. QMP system_powerdown (ACPI) — guest shuts down cleanly.
 *   2. Wait for QEMU to exit; how long depends on the guest state and
 *      whether the powerdown was accepted (see [ShutdownPolicy] — a
 *      booted guest gets up to 60 s under TCG, an early-boot guest
 *      whose QMP socket never appeared gets a short grace).
 *   3. destroy(), wait, then destroyForcibly() as a last resort.
 * Killing QEMU without step 1 risks corrupting the qcow2 / guest filesystem.
 */
class QemuVmService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var qemuProcess: Process? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var statsJob: Job? = null
    private var startJob: Job? = null
    private var startedAtMs: Long = 0
    private var dnsProxy: DnsProxyServer? = null
    private var watchdogJob: Job? = null

    /** Cold-boot stage timing (BootStages), reset per start. */
    @Volatile
    private var bootStageTracker: BootStageTracker? = null

    /** Boot-timer start; kept across early-exit fallback retries. */
    @Volatile
    private var bootStartedAtMs: Long = 0

    /**
     * Early-exit fallbacks for experimental boot features:
     * if QEMU exits early with direct-kernel / -nodefaults /
     * iothread active, retry disabling one feature at a time
     * (in that order) instead of leaving the user at ERROR.
     * Reset on a fresh user start, kept across retries.
     */
    private val fallbackDisabled =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    @Volatile
    private var currentBootFeatures: Set<String> = emptySet()

    /**
     * Set by stopVm(), cleared by startVm(). The start coroutine checks it
     * before launching QEMU and again right after, so a Stop tapped while
     * STARTING (before qemuProcess exists) is honoured instead of being
     * silently dropped and leaving an orphan VM running.
     */
    @Volatile
    private var stopRequested: Boolean = false

    /** This start used -loadvm; early QEMU exit triggers cold fallback. */
    @Volatile
    private var resumeAttempted: Boolean = false

    @Volatile
    private var snapshotFallbackDone: Boolean = false

    private lateinit var paths: VmPaths

    /** Server-mode settings from prefs, read fresh per start. */
    private fun serverSettings(): ServerSettings {
        val prefs = getSharedPreferences("dockdroid", MODE_PRIVATE)
        return ServerSettings(
            autoStartOnLaunch = prefs.getBoolean(
                ServerSettings.PREF_AUTO_START, false,
            ),
            watchdogRestartVm = prefs.getBoolean(
                ServerSettings.PREF_WATCHDOG_RESTART, false,
            ),
            qemuIoThread = prefs.getBoolean(
                ServerSettings.PREF_QEMU_IOTHREAD, true,
            ),
            mitigationsOff = prefs.getBoolean(
                ServerSettings.PREF_MITIGATIONS_OFF, true,
            ),
            directKernelBoot = prefs.getBoolean(
                ServerSettings.PREF_DIRECT_KERNEL, false,
            ),
            guestIoTuning = prefs.getBoolean(
                ServerSettings.PREF_GUEST_IO_TUNING, true,
            ),
            zramSwap = prefs.getBoolean(
                ServerSettings.PREF_ZRAM_SWAP, false,
            ),
            ext4NoBarrier = prefs.getBoolean(
                ServerSettings.PREF_EXT4_NOBARRIER, false,
            ),
            quietBoot = prefs.getBoolean(
                ServerSettings.PREF_QUIET_BOOT, false,
            ),
            qemuNoDefaults = prefs.getBoolean(
                ServerSettings.PREF_QEMU_NODEFAULTS, true,
            ),
            diskCacheMode = DiskCacheMode.fromPref(
                prefs.getString(ServerSettings.PREF_DISK_CACHE, null),
            ),
        )
    }

    private fun effectiveConfig(): VmConfig {
        val settings = serverSettings()
        return VmConfig.DEFAULT.copy(
            useIoThread = settings.qemuIoThread &&
                FEATURE_IOTHREAD !in fallbackDisabled,
            mitigationsOff = settings.mitigationsOff,
            directKernelBoot = settings.directKernelBoot &&
                FEATURE_DIRECT_KERNEL !in fallbackDisabled,
            quietBoot = settings.quietBoot,
            qemuNoDefaults = settings.qemuNoDefaults &&
                FEATURE_NODEFAULTS !in fallbackDisabled,
            diskCacheMode = settings.diskCacheMode,
        )
    }

    override fun onCreate() {
        super.onCreate()
        paths = VmPaths(filesDir, applicationInfo.nativeLibraryDir)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startVm(
                resume = intent.getBooleanExtra(EXTRA_RESUME_SNAPSHOT, false),
            )
            ACTION_STOP -> scope.launch { stopVm() }
            ACTION_SAVE_SNAPSHOT -> scope.launch { saveSnapshot() }
            ACTION_DELETE_SNAPSHOT -> scope.launch { deleteSnapshot() }
            else -> Unit
        }
        // If Android kills us, do not auto-restart a VM the user may not want.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Best effort: ask the guest to power down. Do not cancel the scope
        // here or the shutdown coroutine would be killed immediately.
        if (qemuProcess?.isAlive == true) {
            scope.launch { stopVm() }
        }
        super.onDestroy()
    }

    private fun startVm(
        resume: Boolean = false,
        fallbackRetry: Boolean = false,
    ) {
        if (qemuProcess?.isAlive == true || startJob?.isActive == true) return
        stopRequested = false
        // Resume only with a usable marker; otherwise cold boot and
        // say so. Marker is deleted when a fresh image is provisioned.
        val marker = try {
            if (paths.snapshotMarker.exists()) {
                Snapshot.decodeMarker(paths.snapshotMarker.readText())
            } else null
        } catch (e: Exception) {
            null
        }
        resumeAttempted = resume &&
            Snapshot.isMarkerUsable(marker, paths.diskImage.length())
        if (resume && !resumeAttempted) {
            appendLog(
                "Snapshot resume requested but no usable snapshot " +
                    "marker; cold booting instead."
            )
            paths.snapshotMarker.delete()
            VmRepository.update { it.copy(snapshotAvailable = false) }
        }
        if (!resume) snapshotFallbackDone = false
        if (!fallbackRetry) fallbackDisabled.clear()
        // Boot timer: fresh start resets; a fallback retry keeps
        // the original start so the total is the user's real wait.
        if (!fallbackRetry || bootStartedAtMs == 0L) {
            bootStartedAtMs = System.currentTimeMillis()
        }
        bootStageTracker = BootStageTracker(bootStartedAtMs)
        bootStageTracker?.mark(BootStages.Stage.QEMU_LAUNCH)
            ?.let { appendLog(it) }
        publishBootTiming()
        // Fresh boot: the first user Docker command gets the extended
        // first-command-after-boot timeout budget again.
        DockerController.resetFirstCommandAllowance()

        // We were started with startForegroundService(), so we MUST call
        // startForeground() promptly even on the setup-missing path —
        // otherwise Android kills us with
        // ForegroundServiceDidNotStartInTimeException.
        startForegroundWithNotification("Starting Alpine VM…")

        val setup = AssetProvisioner(this, paths).checkSetup()
        VmRepository.update { it.copy(setup = setup) }
        if (!setup.canStart) {
            VmRepository.setStatus(
                VmStatus.SETUP_MISSING,
                buildString {
                    append("Setup incomplete: ")
                    if (!setup.qemuBinaryPresent) append("QEMU binary missing from nativeLibraryDir. ")
                    if (!setup.diskImagePresent) append("Alpine disk image not downloaded/provisioned yet. ")
                    if (!setup.firmwarePresent) append("UEFI firmware (QEMU_EFI.fd) missing. ")
                    append("See README 'Supplying QEMU + the Alpine image'.")
                }
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        acquireWakeLock()
        VmRepository.setStatus(VmStatus.STARTING, "Launching QEMU…")

        startJob = scope.launch {
            try {
                // Stale sockets/pidfiles from a previous run confuse QMP.
                paths.qmpSocket.delete()
                paths.pidFile.delete()

                // DNS first: QEMU guestfwd connects to the proxy's
                // TCP 5353 at startup and QEMU refuses to start if
                // refused; patched libslirp reads r.conf at init.
                startDnsProxyAndWriteResolvConf()
                val kvm = QemuCommand.isKvmUsable()
                // The guest image contains no SSH key. Generate our
                // keypair in-app if needed and pass the public key via
                // fw_cfg; the guest installs it as authorized_keys on
                // boot. Fail before launching QEMU if this breaks —
                // a VM we cannot SSH into is useless to the app.
                val sshPublicKey = SshKeyManager(paths).ensureKeyPair()
                VmRepository.update {
                    it.copy(setup = it.setup.copy(sshKeyPresent = true))
                }
                // App TCP proxies must release their phone ports
                // before QEMU's boot-time hostfwd binds the same
                // saved forwards (phone-proven path).
                TcpForwardProxies.stopAll()
                DockerController.closeSharedForwardSession()
                // Port forwards saved while the VM was stopped apply now.
                val extraForwards = VmRepository.state.value.portForwards
                    .filter { !it.builtIn }
                val config = effectiveConfig()
                val directKernel =
                    QemuCommand.usesDirectKernel(paths, config)
                currentBootFeatures = buildSet {
                    if (config.useIoThread) add(FEATURE_IOTHREAD)
                    if (config.qemuNoDefaults) add(FEATURE_NODEFAULTS)
                    if (directKernel) add(FEATURE_DIRECT_KERNEL)
                }
                if (config.directKernelBoot && !directKernel) {
                    appendLog(
                        "Direct kernel boot is on but kernel/" +
                            "initramfs assets are not on disk " +
                            "(guest-v2 not published/installed " +
                            "yet); booting via edk2 instead."
                    )
                } else if (directKernel) {
                    appendLog(
                        "Boot path: direct kernel " +
                            "(-kernel/-initrd, skipping edk2+Limine)."
                    )
                }
                val command = QemuCommand.build(
                    paths, config, kvmAvailable = kvm, extraForwards = extraForwards,
                    sshPublicKey = sshPublicKey,
                    loadSnapshot = resumeAttempted,
                )
                if (resumeAttempted) {
                    appendLog(
                        "Resuming snapshot ${Snapshot.NAME} (-loadvm); " +
                            "guest clock/containers restore to save time."
                    )
                }
                appendLog("Starting: ${command.joinToString(" ")}")
                appendLog(
                    if (kvm) "Accelerator: KVM (hardware virtualisation)"
                    else "Accelerator: TCG (software emulation — expect it to be slow)"
                )

                if (stopRequested) {
                    appendLog("Stop requested before QEMU launch; not starting.")
                    cleanupAfterExit()
                    return@launch
                }
                startedAtMs = System.currentTimeMillis()
                val process = ProcessBuilder(command)
                    .directory(paths.vmDir)
                    .redirectErrorStream(true)
                    .apply {
                        // QEMU's bundled .so dependencies live next to it
                        // (their RUNPATH is also patched to $ORIGIN).
                        environment()["LD_LIBRARY_PATH"] = applicationInfo.nativeLibraryDir
                        // Termux-built QEMU/glib hardcode Termux paths for
                        // HOME/tmp; point them at app-private dirs that
                        // actually exist and are writable.
                        environment()["HOME"] = filesDir.absolutePath
                        environment()["TMPDIR"] = cacheDir.absolutePath
                    }
                    .start()
                qemuProcess = process
                if (stopRequested) {
                    // Stop arrived while QEMU was launching; the stop
                    // coroutine is waiting on startJob and will shut this
                    // process down as soon as we return.
                    appendLog("Stop requested during QEMU launch; shutting down.")
                    return@launch
                }
                VmRepository.update {
                    it.copy(
                        status = VmStatus.RUNNING,
                        message = "VM running, guest is booting…",
                        stats = it.stats.copy(accelerator = if (kvm) "kvm" else "tcg"),
                    )
                }
                updateNotification("Alpine VM running (${if (kvm) "KVM" else "TCG emulation"})")

                // Launched on `scope`, not as children of startJob:
                // stopVm() joins startJob, and these run for the VM's
                // whole lifetime — as children they would block that join
                // (and therefore Stop) until QEMU exited on its own.
                scope.launch { captureOutput(process) }
                scope.launch { watchProcessExit(process) }
                scope.launch { pollDockerReady() }
                startStatsPolling()
            } catch (e: Exception) {
                appendLog("Failed to start QEMU: ${e.message}")
                VmRepository.setStatus(VmStatus.ERROR, "Failed to start QEMU: ${e.message}")
                cleanupAfterExit()
            }
        }
    }

    private suspend fun stopVm(stopSelfAfter: Boolean = true) {
        stopRequested = true
        // If QEMU is still launching, wait for the start coroutine to
        // either abort (stopRequested check) or hand us a live process.
        // Without this, Stop during STARTING found no process, cleaned
        // up, and the VM then started anyway.
        startJob?.join()
        val process = qemuProcess
        if (process == null || !process.isAlive) {
            cleanupAfterExit(stopSelfAfter)
            return
        }
        // The grace before destroy() depends on the guest state AND on
        // how the QMP powerdown attempt ends (see ShutdownPolicy).
        // RUNNING alone must not mean "early stop": a fully booted guest
        // stays RUNNING whenever SSH/Docker never answers (e.g. missing
        // SSH key), and killing it after a short grace risks corrupting
        // its filesystem. The short grace is only for STARTING, or when
        // QMP never connected at all.
        val statusBeforeStop = VmRepository.state.value.status
        val stopStartedAtMs = System.currentTimeMillis()
        VmRepository.update {
            it.copy(stopTiming = StopTiming(stopStartedAtMs))
        }
        fun stopStage(label: String) {
            val s = (System.currentTimeMillis() -
                stopStartedAtMs) / 1000.0
            appendLog("[stop +${"%.1f".format(s)}s] $label")
        }
        stopStage("stop requested (status $statusBeforeStop)")
        VmRepository.setStatus(VmStatus.STOPPING, "Shutting the guest down cleanly…")
        updateNotification("Shutting down Alpine VM…")

        // 1) Clean ACPI shutdown via QMP. If the socket does not exist
        //    yet (QEMU still starting), retry briefly until it appears
        //    or QEMU exits on its own. Once QMP has connected, its
        //    verdict (accepted/rejected) is final — no retry.
        var outcome = QmpPowerdownOutcome.NEVER_CONNECTED
        var lastQmpError: String? = null
        val qmpDeadline = System.currentTimeMillis() + QMP_CONNECT_RETRY_MS
        while (process.isAlive) {
            try {
                QmpClient(paths.qmpSocket).systemPowerdown()
                outcome = QmpPowerdownOutcome.ACCEPTED
                break
            } catch (e: QmpNotConnectedException) {
                lastQmpError = e.message
                if (System.currentTimeMillis() >= qmpDeadline) break
                delay(500)
            } catch (e: Exception) {
                // Connected, but the powerdown failed/was rejected.
                outcome = QmpPowerdownOutcome.REJECTED
                lastQmpError = e.message
                break
            }
        }
        val qmpOk = outcome == QmpPowerdownOutcome.ACCEPTED
        stopStage("ACPI powerdown outcome: $outcome")
        if (!qmpOk && process.isAlive) {
            appendLog(
                "QMP system_powerdown failed ($lastQmpError); falling back to signals."
            )
        }

        // 2) Give the guest time to power off, per ShutdownPolicy.
        val graceMs = ShutdownPolicy.graceMs(statusBeforeStop, outcome)
        appendLog(
            "Waiting up to ${graceMs / 1000} s for QEMU to exit " +
                "(status was $statusBeforeStop, QMP powerdown: $outcome)."
        )
        val exited = withContext(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + graceMs
            while (process.isAlive && System.currentTimeMillis() < deadline) delay(250)
            !process.isAlive
        }

        // 3) Escalate only if we must.
        if (!exited) {
            appendLog(
                if (qmpOk) "Guest did not power off in time; terminating QEMU."
                else "Terminating QEMU (unclean shutdown — guest filesystem may need fsck)."
            )
            process.destroy()
            delay(3_000)
            if (process.isAlive) process.destroyForcibly()
        }
        val stopOutcome = when {
            exited && qmpOk -> "clean ACPI shutdown"
            exited -> "QEMU exited"
            qmpOk -> "grace expired, QEMU killed"
            outcome == QmpPowerdownOutcome.REJECTED ->
                "powerdown rejected, QEMU killed"
            else -> "short grace, QEMU killed"
        }
        stopStage("QEMU exited: $stopOutcome")
        val stopTiming = StopTiming(
            startedAtMs = stopStartedAtMs,
            durationMs = System.currentTimeMillis() -
                stopStartedAtMs,
            outcome = stopOutcome,
        )
        VmRepository.update { it.copy(stopTiming = stopTiming) }
        getSharedPreferences("dockdroid", MODE_PRIVATE)
            .edit()
            .putString(
                StopTiming.PREF_LAST_STOP,
                stopTiming.encode(),
            )
            .apply()
        appendLog(
            "Stop time: " +
                stopTiming.headline(System.currentTimeMillis())
        )
        cleanupAfterExit(stopSelfAfter)
    }

    private fun cleanupAfterExit(stopSelfAfter: Boolean = true) {
        dnsProxy?.stop()
        dnsProxy = null
        // App TCP proxies relay to the guest; with the VM gone
        // they would only accept-and-fail. Saved forwards apply
        // via boot-time hostfwd on next start.
        TcpForwardProxies.stopAll()
        VmRepository.update { current ->
            current.copy(
                portForwards = current.portForwards.map {
                    if (it.viaProxy) it.copy(viaProxy = false) else it
                }
            )
        }
        // VM gone: next boot's first command is cold again.
        DockerController.resetFirstCommandAllowance()
        statsJob?.cancel()
        // Watchdog-initiated restart calls cleanup with
        // stopSelfAfter=false from the watchdog coroutine
        // itself; cancelling it here would abort the restart.
        // The next READY replaces the watchdog job.
        if (stopSelfAfter) {
            watchdogJob?.cancel()
            watchdogJob = null
        }
        startJob = null
        qemuProcess = null
        releaseWakeLock()
        VmRepository.update { current ->
            // Preserve an ERROR status/message set by the exit watcher or a
            // failed start; only a clean stop becomes STOPPED here.
            val keepError = current.status == VmStatus.ERROR
            current.copy(
                status = if (keepError) VmStatus.ERROR else VmStatus.STOPPED,
                message = if (keepError) current.message else "VM is stopped.",
                containers = emptyList(),
                stats = VmStats(),
            )
        }
        if (stopSelfAfter) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** Phone's current system DNS servers (empty if unknown). */
    private fun systemDnsServers(): List<java.net.InetAddress> = try {
        val cm = getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork
        val props = network?.let { cm.getLinkProperties(it) }
        props?.dnsServers ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * Write r.conf for patched libslirp/libgio (their hardcoded
     * Termux resolv.conf path is patched to
     * /data/data/com.aashish.dockdroid/r.conf by the fetch script)
     * and start the app DNS proxy. Must run before QEMU launches.
     */
    private fun startDnsProxyAndWriteResolvConf() {
        val upstreams = systemDnsServers()
        try {
            val rConf = java.io.File(dataDir, "r.conf")
            rConf.writeText(
                GuestDns.resolvConfContent(
                    upstreams.map { it.hostAddress ?: it.toString() }
                )
            )
            appendLog(
                "Wrote ${rConf.absolutePath} for patched libslirp " +
                    "(upstreams: ${upstreams.map { it.hostAddress }})"
            )
        } catch (e: Exception) {
            appendLog("Could not write r.conf for libslirp: ${e.message}")
        }
        val proxy = DnsProxyServer(
            upstreams = { systemDnsServers() },
            log = { appendLog(it) },
        )
        dnsProxy = proxy
        appendLog(proxy.start())
        if (!DnsProxyState.tcp5353Bound) {
            appendLog(
                "WARNING: DNS proxy TCP ${DnsProxyServer.GUESTFWD_TCP_PORT} " +
                    "not bound — QEMU guestfwd will refuse to start."
            )
        }
    }

    /** Copy QEMU stdout/stderr (incl. guest serial console) to vm/qemu.log. */
    private suspend fun captureOutput(process: Process) = withContext(Dispatchers.IO) {
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    appendLog(line)
                    bootStageTracker?.onLine(line)?.let {
                        appendLog(it)
                        publishBootTiming()
                    }
                }
            }
        } catch (e: Exception) {
            // Stream closes when QEMU exits; that is expected.
        }
    }

    /**
     * Save an internal qcow2 snapshot of the READY VM. Pauses the
     * guest while ~RAM state is written; progress via busyActions.
     * Marker is written only after QEMU confirms success.
     */
    private suspend fun saveSnapshot() {
        if (qemuProcess?.isAlive != true) {
            appendLog("Save snapshot ignored: VM is not running.")
            return
        }
        if (VmRepository.state.value.status != VmStatus.READY) {
            appendLog("Save snapshot ignored: wait until READY (Docker responding).")
            VmRepository.update {
                it.copy(message = "Wait for READY before saving a snapshot.")
            }
            return
        }
        VmRepository.update {
            it.copy(
                busyActions = it.busyActions + ("snapshot" to BusyAction(
                    "snapshot",
                    "Saving snapshot (VM pauses, writing RAM state)",
                    System.currentTimeMillis(),
                ))
            )
        }
        try {
            appendLog("Saving snapshot ${Snapshot.NAME} (savevm)…")
            QmpClient(paths.qmpSocket).saveSnapshot()
            paths.snapshotMarker.writeText(
                Snapshot.encodeMarker(
                    System.currentTimeMillis(),
                    paths.diskImage.length(),
                    paths.diskImage.lastModified(),
                )
            )
            VmRepository.update {
                it.copy(
                    snapshotAvailable = true,
                    message = "Snapshot saved. Next start can Resume snapshot.",
                )
            }
            appendLog("Snapshot saved; marker written.")
        } catch (e: Exception) {
            appendLog("Save snapshot failed: ${e.message}")
            VmRepository.update {
                it.copy(message = "Save snapshot failed: ${e.message}")
            }
        } finally {
            VmRepository.update { it.copy(busyActions = it.busyActions - "snapshot") }
        }
    }

    private suspend fun deleteSnapshot() {
        try {
            if (qemuProcess?.isAlive == true) {
                QmpClient(paths.qmpSocket).deleteSnapshot()
            } else if (paths.qemuImgBinary.exists() && paths.diskImage.exists()) {
                // Offline: qemu-img snapshot -d <image> <name>
                val proc = ProcessBuilder(
                    paths.qemuImgBinary.absolutePath,
                    "snapshot", "-d", paths.diskImage.absolutePath, Snapshot.NAME,
                ).redirectErrorStream(true).apply {
                    environment()["LD_LIBRARY_PATH"] =
                        applicationInfo.nativeLibraryDir
                }.start()
                val out = proc.inputStream.bufferedReader().readText()
                val code = proc.waitFor()
                appendLog("qemu-img snapshot -d exit $code: ${out.trim()}")
            }
        } catch (e: Exception) {
            appendLog("Delete snapshot failed: ${e.message}")
        } finally {
            paths.snapshotMarker.delete()
            VmRepository.update { it.copy(snapshotAvailable = false) }
            // Started only to delete while stopped: don't linger.
            if (qemuProcess?.isAlive != true) stopSelf()
        }
    }

    private suspend fun watchProcessExit(process: Process) = withContext(Dispatchers.IO) {
        val exitCode = process.waitFor()
        appendLog("QEMU exited with code $exitCode")
        // -loadvm failure: QEMU exits early with an error. Fall back
        // to one cold boot instead of leaving the user at ERROR.
        val uptimeMs = if (startedAtMs > 0) {
            System.currentTimeMillis() - startedAtMs
        } else Long.MAX_VALUE
        // Experimental-feature fallback: QEMU exited early
        // with direct-kernel / -nodefaults / iothread active.
        // Retry disabling one feature at a time (direct
        // kernel first: a bad kernel asset must fall back to
        // the proven edk2 path) rather than ERROR.
        val featureToDisable = listOf(
            FEATURE_DIRECT_KERNEL,
            FEATURE_NODEFAULTS,
            FEATURE_IOTHREAD,
        ).firstOrNull {
            it in currentBootFeatures && it !in fallbackDisabled
        }
        if (featureToDisable != null && !stopRequested &&
            exitCode != 0 &&
            uptimeMs < FEATURE_FALLBACK_WINDOW_MS
        ) {
            fallbackDisabled.add(featureToDisable)
            appendLog(
                "QEMU exited early with $featureToDisable " +
                    "enabled; retrying once without it" +
                    if (featureToDisable == FEATURE_DIRECT_KERNEL) {
                        " (edk2 firmware boot)."
                    } else {
                        "."
                    } +
                    " See Logs above for the QEMU error."
            )
            dnsProxy?.stop()
            dnsProxy = null
            qemuProcess = null
            statsJob?.cancel()
            watchdogJob?.cancel()
            startJob = null
            withContext(Dispatchers.Main) {
                startVm(resume = resumeAttempted, fallbackRetry = true)
            }
            return@withContext
        }
        if (resumeAttempted && !snapshotFallbackDone && !stopRequested &&
            exitCode != 0 && uptimeMs < SNAPSHOT_FALLBACK_WINDOW_MS
        ) {
            snapshotFallbackDone = true
            resumeAttempted = false
            appendLog(
                "Snapshot resume failed (QEMU exited early); " +
                    "falling back to cold boot. Snapshot marker kept; " +
                    "delete it from the dashboard if it keeps failing."
            )
            dnsProxy?.stop()
            dnsProxy = null
            qemuProcess = null
            statsJob?.cancel()
            startJob = null
            withContext(Dispatchers.Main) { startVm(resume = false) }
            return@withContext
        }
        if (VmRepository.state.value.status != VmStatus.STOPPING) {
            VmRepository.setStatus(
                if (exitCode == 0) VmStatus.STOPPED else VmStatus.ERROR,
                if (exitCode == 0) "VM powered off."
                else "QEMU exited unexpectedly (code $exitCode). See Logs tab.",
            )
        }
        cleanupAfterExit()
    }

    /**
     * Poll SSH until Docker answers, then flip RUNNING -> READY.
     *
     * Polls for as long as QEMU is alive: under TCG a boot can take far
     * longer than any fixed attempt budget, and giving up meant a slow
     * boot never reached READY even though Docker eventually came up.
     * One probe timing out never declares failure — it just retries —
     * and a single probe gets 120 s (DockerTimeouts.READY_PROBE_MS) so
     * a ~2-minute first Docker response after boot can succeed in one
     * attempt; a not-yet-booted guest still fails fast via the capped
     * SSH connect. Interval backs off to a cap so a long boot is not
     * hammered with SSH attempts every few seconds forever. The probe
     * does not consume the first-command timeout allowance (see
     * FirstCommandTracker).
     */
    /** Mark a boot stage once, log + publish it. */
    private fun markBootStage(stage: BootStages.Stage) {
        bootStageTracker?.mark(stage)?.let {
            appendLog(it)
            publishBootTiming()
        }
    }

    /** Persist current boot timing for the Dashboard card. */
    private fun persistBootTiming() {
        VmRepository.state.value.bootTiming?.let { timing ->
            getSharedPreferences("dockdroid", MODE_PRIVATE)
                .edit()
                .putString(
                    BootTiming.PREF_LAST_BOOT,
                    timing.encode(),
                )
                .apply()
        }
    }

    private suspend fun pollDockerReady() {
        val docker = DockerController(paths, effectiveConfig())
        var slowBootNoted = false
        var sshdReachable = false
        var probeAttempts = 0
        val deadlineForNote = System.currentTimeMillis() + SLOW_BOOT_NOTE_MS
        while (qemuProcess?.isAlive == true && !stopRequested) {
            // Cheap banner check first: no SSH auth/docker
            // load on the guest until sshd actually answers
            // (ReadyProbePolicy). Snapshot resume: sshd is
            // already up, banner succeeds immediately.
            if (!sshdReachable) {
                sshdReachable = withContext(Dispatchers.IO) {
                    docker.sshBannerReachable()
                }
                if (sshdReachable) {
                    markBootStage(BootStages.Stage.SSH_REACHABLE)
                } else {
                    delay(ReadyProbePolicy.BANNER_INTERVAL_MS)
                    continue
                }
            }
            probeAttempts++
            val probe = docker.probeDockerReady()
            if (probe != DockerController.ReadyProbe.SSH_DOWN) {
                markBootStage(BootStages.Stage.SSH_AUTH)
            }
            if (probe == DockerController.ReadyProbe.READY) {
                markBootStage(BootStages.Stage.DOCKER_API)
                markBootStage(BootStages.Stage.READY)
                appendLog(
                    "Readiness: $probeAttempts full probe(s) " +
                        "after sshd banner."
                )
                // Persist last finished boot for the Dashboard
                // card after app restarts + log the headline.
                VmRepository.state.value.bootTiming?.let { timing ->
                    appendLog(
                        "Boot time: " +
                            timing.headline(System.currentTimeMillis())
                    )
                }
                persistBootTiming()
                VmRepository.setStatus(VmStatus.READY, "VM ready — Docker is responding.")
                startWatchdog(docker)
                updateNotification("Alpine VM ready — Docker is up")
                // Heal legacy guest DNS (1.1.1.1 pin baked into the
                // guest-v1 image; timed out on the author's phone) to
                // slirp 10.0.2.3, without blocking READY. Deploy also
                // retries the heal if this has not succeeded. See
                // GuestDns.
                scope.launch {
                    try {
                        val healed = docker.healGuestDnsIfNeeded()
                        appendLog(
                            if (healed) {
                                "Guest DNS healed: resolv.conf now " +
                                    "nameserver ${DnsProxyState.guestTarget()}."
                            } else {
                                "Guest DNS ok (nameserver " +
                                    "${DnsProxyState.guestTarget()})."
                            }
                        )
                    } catch (e: Exception) {
                        appendLog(
                            "Guest DNS heal failed (will retry on " +
                                "deploy): ${e.message}"
                        )
                    }
                    // Heal sshd AllowTcpForwarding on pre-fix guest
                    // images (Alpine ships "no"; the app TCP proxy's
                    // direct-tcpip channels would all be refused).
                    // Reload is SIGHUP — existing sessions survive.
                    // Proxy start retries/verifies before reporting
                    // a forward live. See GuestSshForwarding.
                    try {
                        val healed = docker.healSshForwardingIfNeeded()
                        appendLog(
                            if (healed) {
                                "Guest SSH forwarding healed: " +
                                    "AllowTcpForwarding local, sshd reloaded."
                            } else {
                                "Guest SSH forwarding ok " +
                                    "(AllowTcpForwarding local)."
                            }
                        )
                    } catch (e: Exception) {
                        appendLog(
                            "Guest SSH forwarding heal failed (will " +
                                "retry before app proxy use): ${e.message}"
                        )
                    }
                    // Trim GRUB menu timeout to 1 s on pre-fix
                    // images (real-time seconds per cold boot;
                    // in-place sed, never regenerates grub.cfg).
                    // See GuestGrubTimeout.
                    try {
                        when (docker.healGrubTimeoutIfNeeded()) {
                            GuestGrubTimeout.Outcome.HEALED -> appendLog(
                                "Guest GRUB timeout healed: menu " +
                                    "timeout now 1s (next boot)."
                            )
                            GuestGrubTimeout.Outcome.OK -> appendLog(
                                "Guest GRUB timeout ok (1s)."
                            )
                            GuestGrubTimeout.Outcome.NOT_FOUND ->
                                appendLog(
                                    "Guest GRUB config not found; " +
                                        "timeout heal skipped."
                                )
                            GuestGrubTimeout.Outcome.UNKNOWN -> Unit
                        }
                    } catch (e: Exception) {
                        appendLog(
                            "Guest GRUB timeout heal failed: ${e.message}"
                        )
                    }
                    // mitigations=off on the kernel cmdline
                    // (next cold boot; ServerSettings toggle).
                    val cmdlineFlags = GuestKernelCmdline.flags(
                        serverSettings().mitigationsOff,
                        serverSettings().quietBoot,
                    )
                    if (cmdlineFlags.isNotEmpty()) {
                        try {
                            when (docker.healKernelCmdlineIfNeeded(
                                cmdlineFlags,
                            )) {
                                GuestKernelCmdline.Outcome.HEALED ->
                                    appendLog(
                                        "Guest kernel cmdline healed: " +
                                            cmdlineFlags.joinToString(" ") +
                                            " added " +
                                            "(applies next cold boot; " +
                                            "re-save snapshot after it)."
                                    )
                                GuestKernelCmdline.Outcome.OK ->
                                    appendLog(
                                        "Guest kernel cmdline ok (" +
                                            cmdlineFlags.joinToString(" ") +
                                            " present)."
                                    )
                                GuestKernelCmdline.Outcome.NOT_FOUND ->
                                    appendLog(
                                        "Guest bootloader config not " +
                                            "found; cmdline heal " +
                                            "skipped."
                                    )
                                GuestKernelCmdline.Outcome.UNKNOWN -> Unit
                            }
                        } catch (e: Exception) {
                            appendLog(
                                "Guest kernel cmdline heal " +
                                    "failed: ${e.message}"
                            )
                        }
                    }
                    // Tuned daemon.json if absent (parallel pulls,
                    // local logs, live-restore); applies next
                    // boot, dockerd is not restarted here.
                    try {
                        when (docker.healDockerDaemonIfNeeded()) {
                            GuestDockerDaemon.Outcome.WRITTEN -> appendLog(
                                "Guest Docker daemon tuning written " +
                                    "(daemon.json; applies next boot)."
                            )
                            GuestDockerDaemon.Outcome.EXISTS -> appendLog(
                                "Guest Docker daemon config exists; " +
                                    "left unchanged."
                            )
                            GuestDockerDaemon.Outcome.UNKNOWN -> Unit
                        }
                    } catch (e: Exception) {
                        appendLog(
                            "Guest Docker daemon heal failed: ${e.message}"
                        )
                    }
                    // Guest I/O tuning (mq-deadline, ext4
                    // remount, optional nobarrier/zram):
                    // runtime-only, once per boot.
                    val tuning = serverSettings()
                    if (tuning.guestIoTuning || tuning.zramSwap ||
                        tuning.ext4NoBarrier
                    ) {
                        try {
                            appendLog(
                                "Guest I/O tuning: " +
                                    docker.healGuestTuningIfNeeded(
                                        tuning,
                                    ) + "."
                            )
                        } catch (e: Exception) {
                            appendLog(
                                "Guest I/O tuning failed: " +
                                    "${e.message}"
                            )
                        }
                    }
                    // OpenRC trim for next boot/stop:
                    // rc_parallel, drop swap/cloud-getty,
                    // Docker stop retry TERM/25 (was 60).
                    try {
                        docker.healOpenRcTrimIfNeeded()
                        appendLog(
                            "Guest OpenRC trim ok (parallel " +
                                "services, faster stop; " +
                                "applies next boot)."
                        )
                    } catch (e: Exception) {
                        appendLog(
                            "Guest OpenRC trim failed: ${e.message}"
                        )
                    }
                    // Heals run after READY (never block it);
                    // timestamp separately so their cost is
                    // visible and not blamed on boot.
                    markBootStage(BootStages.Stage.HEALS_DONE)
                    persistBootTiming()
                }
                return
            }
            if (!slowBootNoted && System.currentTimeMillis() > deadlineForNote) {
                slowBootNoted = true
                VmRepository.update {
                    it.copy(
                        message = "VM running, but Docker has not answered over SSH yet. " +
                            "Under TCG this can take a long time; still checking. " +
                            "See the Logs tab."
                    )
                }
            }
            // Space full probes so they do not compete
            // with dockerd startup (ReadyProbePolicy).
            delay(ReadyProbePolicy.intervalMs(sshdReachable))
        }
    }

    /**
     * Server-mode Docker watchdog: probe dockerd every
     * [WatchdogPolicy.PROBE_INTERVAL_MS] after READY. Failures
     * are logged; only repeated consecutive failures count as
     * unresponsive, and a whole-VM restart happens only when
     * the user enabled it (default off). Restart resumes the
     * snapshot when a usable marker exists, else cold-boots;
     * containers with restart policies come back either way.
     */
    private fun startWatchdog(docker: DockerController) {
        watchdogJob?.cancel()
        val policy = WatchdogPolicy()
        watchdogJob = scope.launch {
            while (isActive && qemuProcess?.isAlive == true &&
                !stopRequested
            ) {
                delay(WatchdogPolicy.PROBE_INTERVAL_MS)
                if (qemuProcess?.isAlive != true || stopRequested) break
                if (VmRepository.state.value.status != VmStatus.READY) {
                    continue
                }
                val ok = docker.isDockerReady(
                    WatchdogPolicy.PROBE_TIMEOUT_MS,
                )
                val restartEnabled =
                    serverSettings().watchdogRestartVm
                when (policy.onProbe(ok, restartEnabled)) {
                    WatchdogPolicy.Decision.OK -> Unit
                    WatchdogPolicy.Decision.LOG_FAILURE ->
                        appendLog(
                            "Watchdog: Docker probe failed " +
                                "(${policy.consecutiveFailures}/" +
                                "${WatchdogPolicy.FAILURE_THRESHOLD}); " +
                                "still watching."
                        )
                    WatchdogPolicy.Decision.LOG_UNRESPONSIVE ->
                        appendLog(
                            "Watchdog: Docker unresponsive " +
                                "(${policy.consecutiveFailures} " +
                                "consecutive probe failures). " +
                                "VM restart is off in Server " +
                                "mode; not restarting."
                        )
                    WatchdogPolicy.Decision.RESTART_VM -> {
                        appendLog(
                            "Watchdog: Docker unresponsive " +
                                "(${policy.consecutiveFailures} " +
                                "consecutive probe failures); " +
                                "restarting VM (Server mode " +
                                "watchdog restart is on)."
                        )
                        policy.reset()
                        val marker = try {
                            if (paths.snapshotMarker.exists()) {
                                Snapshot.decodeMarker(
                                    paths.snapshotMarker.readText()
                                )
                            } else null
                        } catch (e: Exception) {
                            null
                        }
                        val resume = Snapshot.isMarkerUsable(
                            marker, paths.diskImage.length(),
                        )
                        stopVm(stopSelfAfter = false)
                        stopRequested = false
                        withContext(Dispatchers.Main) {
                            startVm(resume = resume)
                        }
                        return@launch
                    }
                }
            }
        }
    }

    private fun startStatsPolling() {
        statsJob?.cancel()
        statsJob = scope.launch {
            while (isActive && qemuProcess?.isAlive == true) {
                // The WakeLock is acquired with a timeout as a safety net;
                // renew it here so it cannot expire under a VM that is
                // still running (which would let the CPU sleep and freeze
                // the guest). Released in cleanupAfterExit().
                if (wakeLock?.isHeld != true) acquireWakeLock()
                VmRepository.update { state ->
                    state.copy(stats = readStats(state.stats.accelerator))
                }
                delay(2_000)
            }
        }
    }

    private fun readStats(accelerator: String): VmStats {
        val pid = try {
            paths.pidFile.readText().trim().toIntOrNull()
        } catch (e: Exception) {
            null
        }
        val rssMb = pid?.let { p ->
            try {
                File("/proc/$p/status").readLines()
                    .firstOrNull { it.startsWith("VmRSS:") }
                    ?.filter { it.isDigit() }?.toLongOrNull()?.div(1024)
            } catch (e: Exception) {
                null
            }
        }
        val memInfo = android.app.ActivityManager.MemoryInfo()
        (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager)
            .getMemoryInfo(memInfo)
        return VmStats(
            qemuPid = pid,
            qemuRssMb = rssMb,
            deviceAvailableRamMb = memInfo.availMem / (1024 * 1024),
            uptimeSeconds = if (startedAtMs > 0) {
                (System.currentTimeMillis() - startedAtMs) / 1000
            } else 0,
            accelerator = accelerator,
        )
    }

    /** Publish the boot-timer snapshot for the Dashboard card. */
    private fun publishBootTiming() {
        val timing = bootStageTracker
            ?.snapshot(resumeSnapshot = resumeAttempted) ?: return
        VmRepository.update { it.copy(bootTiming = timing) }
    }

    @Synchronized
    private fun appendLog(line: String) {
        try {
            paths.qemuLog.appendText(line + "\n")
        } catch (e: Exception) {
            // Logging must never crash the service.
        }
        VmRepository.update { state ->
            val tail = (state.logTail + line + "\n").takeLast(MAX_LOG_TAIL_CHARS)
            state.copy(logTail = tail)
        }
    }

    // --- Notification / WakeLock plumbing ---------------------------------

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Alpine VM",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Shows while the Alpine Linux VM is running" }
        )
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopVm = PendingIntent.getService(
            this, 1,
            Intent(this, QemuVmService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_media_pause, "Stop VM", stopVm)
            .build()
    }

    private fun startForegroundWithNotification(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun acquireWakeLock() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "DockDroid:qemu",
        ).apply {
            setReferenceCounted(false)
            // Bounded acquire as a safety net against a leaked lock; the
            // stats loop renews it while QEMU is alive, and
            // cleanupAfterExit() releases it on stop/exit. A running VM
            // still drains battery — that is inherent to the feature and
            // the persistent notification makes it visible.
            acquire(WAKELOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
            // Already released / timed out.
        }
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "com.aashish.dockdroid.START_VM"
        const val ACTION_STOP = "com.aashish.dockdroid.STOP_VM"
        const val ACTION_SAVE_SNAPSHOT = "com.aashish.dockdroid.SAVE_SNAPSHOT"
        const val ACTION_DELETE_SNAPSHOT = "com.aashish.dockdroid.DELETE_SNAPSHOT"
        const val EXTRA_RESUME_SNAPSHOT = "resume_snapshot"
        private const val CHANNEL_ID = "alpine_vm"
        private const val NOTIFICATION_ID = 1001
        // How long to retry QMP while its socket does not exist yet.
        // Grace periods before destroy() live in ShutdownPolicy.
        private const val QMP_CONNECT_RETRY_MS = 5_000L
        private const val WAKELOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L // 4 hours
        // Readiness pacing lives in ReadyProbePolicy.
        // -loadvm failure exits within seconds; a guest that ran
        // longer than this died for another reason, no fallback.
        private const val SNAPSHOT_FALLBACK_WINDOW_MS = 180_000L
        // iothread device-model failure exits at startup.
        private const val FEATURE_FALLBACK_WINDOW_MS = 60_000L
        private const val FEATURE_IOTHREAD = "iothread"
        private const val FEATURE_NODEFAULTS = "-nodefaults"
        private const val FEATURE_DIRECT_KERNEL = "direct kernel boot"
        private const val SLOW_BOOT_NOTE_MS = 5 * 60 * 1000L
        private const val MAX_LOG_TAIL_CHARS = 32_000

        fun start(context: Context, resumeSnapshot: Boolean = false) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, QemuVmService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_RESUME_SNAPSHOT, resumeSnapshot),
            )
        }

        fun saveSnapshot(context: Context) {
            try {
                context.startService(
                    Intent(context, QemuVmService::class.java)
                        .setAction(ACTION_SAVE_SNAPSHOT)
                )
            } catch (e: IllegalStateException) {
                // Service not running; nothing to snapshot.
            }
        }

        fun deleteSnapshot(context: Context) {
            // Works running (QMP delvm) or stopped (qemu-img); the
            // stopped path needs the service, so start it foreground
            // only if needed is overkill — marker removal is handled
            // by the ViewModel when the service is not running.
            try {
                context.startService(
                    Intent(context, QemuVmService::class.java)
                        .setAction(ACTION_DELETE_SNAPSHOT)
                )
            } catch (e: IllegalStateException) {
                // Background-start restriction; ViewModel fallback.
            }
        }

        fun stop(context: Context) {
            try {
                context.startService(
                    Intent(context, QemuVmService::class.java).setAction(ACTION_STOP)
                )
            } catch (e: IllegalStateException) {
                // Background-start restriction: the service is not running
                // (or Android refused the start). Nothing to stop.
                VmRepository.setStatus(VmStatus.STOPPED, "VM is stopped.")
            }
        }
    }
}
