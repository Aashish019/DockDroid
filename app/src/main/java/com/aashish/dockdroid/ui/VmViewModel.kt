package com.aashish.dockdroid.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aashish.dockdroid.vm.AssetProvisioner
import com.aashish.dockdroid.vm.BusyAction
import com.aashish.dockdroid.vm.ComposeDeploy
import com.aashish.dockdroid.vm.DockerController
import com.aashish.dockdroid.vm.DockerImage
import com.aashish.dockdroid.vm.DockerNetworkMode
import com.aashish.dockdroid.vm.GuestDns
import com.aashish.dockdroid.vm.InFlightActions
import com.aashish.dockdroid.vm.PortForward
import com.aashish.dockdroid.vm.PortForwardMessages
import com.aashish.dockdroid.vm.AvfProbe
import com.aashish.dockdroid.vm.PortForwardStore
import com.aashish.dockdroid.vm.ServerSettings
import com.aashish.dockdroid.vm.QemuVmService
import com.aashish.dockdroid.vm.QmpClient
import com.aashish.dockdroid.vm.SshKeyManager
import com.aashish.dockdroid.vm.SshTunnel
import com.aashish.dockdroid.vm.TcpForwardProxies
import com.aashish.dockdroid.vm.TerminalBuffer
import com.aashish.dockdroid.vm.TerminalCommands
import com.aashish.dockdroid.vm.TcpForwardProxy
import com.aashish.dockdroid.vm.VmPaths
import com.aashish.dockdroid.vm.VmRepository
import com.aashish.dockdroid.vm.VmStatus
import com.aashish.dockdroid.vm.VmUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VmViewModel(application: Application) : AndroidViewModel(application) {

    val state: StateFlow<VmUiState> = VmRepository.state

    private val _snackbar = MutableStateFlow<String?>(null)
    val snackbar: StateFlow<String?> = _snackbar.asStateFlow()

    private val paths = VmPaths(application.filesDir, application.applicationInfo.nativeLibraryDir)
    private val provisioner = AssetProvisioner(application, paths)
    private val docker = DockerController(paths)
    private val qmp = QmpClient(paths.qmpSocket)

    /**
     * Duplicate-action guard, independent of button enabled state: a
     * double tap (or a tap racing recomposition) must never launch a
     * second SSH command against the slow guest. Mutating container
     * actions and deploy share the "container:"/"deploy" space and are
     * serialised — parallel Docker commands would only contend for the
     * emulated CPU. Every acquire is released in a finally block.
     */
    private val inFlight = InFlightActions()

    private fun tryBegin(key: String, label: String): Boolean {
        if (!inFlight.tryAcquire(key)) {
            _snackbar.value = "Already in progress — please wait for it to finish."
            return false
        }
        VmRepository.update {
            it.copy(
                busyActions = it.busyActions +
                    (key to BusyAction(key, label, System.currentTimeMillis()))
            )
        }
        return true
    }

    private fun endAction(key: String) {
        inFlight.release(key)
        VmRepository.update { it.copy(busyActions = it.busyActions - key) }
    }

    /** True if a mutating container/image action/deploy is running. */
    private fun mutatingBusy(): Boolean =
        inFlight.anyBusyWithPrefix("container:") ||
            inFlight.anyBusyWithPrefix("image:") ||
            inFlight.isBusy("deploy")

    private val prefs =
        application.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)

    init {
        // Server-mode settings (persisted toggles) + last
        // finished boot timing for the Dashboard timer card.
        VmRepository.update {
            it.copy(
                serverSettings = loadServerSettings(),
                bootTiming = it.bootTiming
                    ?: com.aashish.dockdroid.vm.BootTiming.decode(
                        prefs.getString(
                            com.aashish.dockdroid.vm.BootTiming
                                .PREF_LAST_BOOT,
                            null,
                        )
                    ),
                stopTiming = it.stopTiming
                    ?: com.aashish.dockdroid.vm.StopTiming.decode(
                        prefs.getString(
                            com.aashish.dockdroid.vm.StopTiming
                                .PREF_LAST_STOP,
                            null,
                        )
                    ),
            )
        }
        // Restore saved user forwards: they apply at VM start via
        // boot-time hostfwd (the phone-proven path), so a forward
        // added while running — possibly served by the app TCP
        // proxy fallback — survives app/VM restarts.
        val saved = PortForwardStore.decode(prefs.getString(PREF_FORWARDS, null))
            .filter { savedForward ->
                state.value.portForwards.none { it.hostPort == savedForward.hostPort }
            }
        if (saved.isNotEmpty()) {
            VmRepository.update {
                it.copy(portForwards = it.portForwards + saved)
            }
        }
        refreshSetup()
        probeAvf()
        maybeAutoStart()
    }

    private fun loadServerSettings(): ServerSettings = ServerSettings(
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
            ServerSettings.PREF_QEMU_NODEFAULTS, false,
        ),
        diskCacheMode = com.aashish.dockdroid.vm.DiskCacheMode
            .fromPref(prefs.getString(ServerSettings.PREF_DISK_CACHE, null)),
    )

    /** Persist + publish a Server-mode toggle change. */
    fun updateServerSettings(settings: ServerSettings) {
        prefs.edit()
            .putBoolean(
                ServerSettings.PREF_AUTO_START,
                settings.autoStartOnLaunch,
            )
            .putBoolean(
                ServerSettings.PREF_WATCHDOG_RESTART,
                settings.watchdogRestartVm,
            )
            .putBoolean(
                ServerSettings.PREF_QEMU_IOTHREAD,
                settings.qemuIoThread,
            )
            .putBoolean(
                ServerSettings.PREF_MITIGATIONS_OFF,
                settings.mitigationsOff,
            )
            .putBoolean(
                ServerSettings.PREF_DIRECT_KERNEL,
                settings.directKernelBoot,
            )
            .putBoolean(
                ServerSettings.PREF_GUEST_IO_TUNING,
                settings.guestIoTuning,
            )
            .putBoolean(
                ServerSettings.PREF_ZRAM_SWAP,
                settings.zramSwap,
            )
            .putBoolean(
                ServerSettings.PREF_EXT4_NOBARRIER,
                settings.ext4NoBarrier,
            )
            .putBoolean(
                ServerSettings.PREF_QUIET_BOOT,
                settings.quietBoot,
            )
            .putBoolean(
                ServerSettings.PREF_QEMU_NODEFAULTS,
                settings.qemuNoDefaults,
            )
            .putString(
                ServerSettings.PREF_DISK_CACHE,
                settings.diskCacheMode.name,
            )
            .apply()
        VmRepository.update { it.copy(serverSettings = settings) }
    }

    /**
     * AVF capability probe (detection only): Dashboard line +
     * Logs detail with grant commands when applicable. Runs
     * off the main thread; getCapabilities may block.
     */
    private fun probeAvf() {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                AvfProbe.probe(getApplication())
            }
            VmRepository.update { it.copy(avfSummary = result.summary) }
            result.detailLines(
                getApplication<Application>().packageName,
            ).forEach { VmRepository.appendLog(it) }
        }
    }

    /**
     * Server mode: start the VM on app launch when enabled.
     * Once per process, only when setup is complete and the
     * VM is stopped; resumes the snapshot when one exists so
     * the server is back in under a minute.
     */
    private fun maybeAutoStart() {
        if (!state.value.serverSettings.autoStartOnLaunch) return
        if (!autoStartAttempted.compareAndSet(false, true)) return
        if (state.value.isRunning || !state.value.setup.canStart) return
        VmRepository.appendLog(
            "Server mode: auto-starting VM on app launch" +
                if (state.value.snapshotAvailable) {
                    " (resuming snapshot)."
                } else " (cold boot)."
        )
        if (state.value.snapshotAvailable) resumeSnapshot() else startVm()
    }

    private fun persistForwards() {
        prefs.edit()
            .putString(PREF_FORWARDS, PortForwardStore.encode(state.value.portForwards))
            .apply()
    }

    fun refreshSetup() {
        val setup = provisioner.checkSetup()
        VmRepository.update { current ->
            val status = when {
                current.isRunning -> current.status
                !setup.canStart -> VmStatus.SETUP_MISSING
                current.status == VmStatus.SETUP_MISSING -> VmStatus.STOPPED
                else -> current.status
            }
            current.copy(
                setup = setup,
                snapshotAvailable = paths.snapshotMarker.exists(),
                status = status,
                message = if (status == VmStatus.SETUP_MISSING) {
                    "Setup incomplete — see the checklist below."
                } else current.message,
            )
        }
    }

    /**
     * First-run setup: generate the SSH keypair in-app, install the
     * bundled firmware, download the guest image (resumable, SHA-256
     * verified — see AssetDownloader), extract the image. Each step
     * is a no-op when
     * already done, so this is safe to tap again after an interruption.
     */
    fun provisionImage() {
        if (!tryBegin("provision", "Setting up guest image + firmware")) return
        viewModelScope.launch {
            try {
            VmRepository.update {
                it.copy(status = VmStatus.PROVISIONING, provisionProgress = 0f)
            }
            val result = runCatching {
                withContext(Dispatchers.IO) { SshKeyManager(paths).ensureKeyPair() }
                provisioner.provisionFirmware(
                    onStage = { stage ->
                        VmRepository.setStatus(VmStatus.PROVISIONING, stage)
                    },
                ).getOrThrow()
                provisioner.provisionDiskImage(
                    onProgress = { progress ->
                        VmRepository.update { it.copy(provisionProgress = progress) }
                    },
                    onStage = { stage ->
                        VmRepository.setStatus(VmStatus.PROVISIONING, stage)
                    },
                ).getOrThrow()
                // Direct-kernel assets (guest-v2 only, best-effort:
                // edk2 boot does not need them).
                provisioner.provisionKernelAssets(
                    onStage = { stage ->
                        VmRepository.setStatus(VmStatus.PROVISIONING, stage)
                    },
                )
            }
            VmRepository.update { it.copy(provisionProgress = null) }
            result.fold(
                onSuccess = {
                    _snackbar.value = "Setup ready."
                    refreshSetup()
                    VmRepository.setStatus(VmStatus.STOPPED, "Setup complete. VM is stopped.")
                },
                onFailure = { e ->
                    refreshSetup()
                    VmRepository.setStatus(VmStatus.ERROR, e.message ?: "Provisioning failed")
                },
            )
            } finally {
                endAction("provision")
            }
        }
    }

    fun generateSshKey() {
        if (!tryBegin("keygen", "Generating SSH key")) return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { SshKeyManager(paths).ensureKeyPair() }
                _snackbar.value = "SSH key generated in app."
                refreshSetup()
            } catch (e: Exception) {
                _snackbar.value = "Could not generate SSH key: ${e.message}"
            } finally {
                endAction("keygen")
            }
        }
    }

    fun startVm() = QemuVmService.start(getApplication())
    fun stopVm() = QemuVmService.stop(getApplication())

    /** Start with -loadvm (snapshot resume, cold-boot fallback). */
    fun resumeSnapshot() =
        QemuVmService.start(getApplication(), resumeSnapshot = true)

    fun saveSnapshot() = QemuVmService.saveSnapshot(getApplication())

    fun deleteSnapshot() {
        QemuVmService.deleteSnapshot(getApplication())
        // If the service was not running, the marker may survive the
        // background-start restriction; remove it here too. The
        // internal snapshot itself is deleted by the service when
        // it runs; an orphaned internal snapshot is harmless space.
        paths.snapshotMarker.delete()
        VmRepository.update { it.copy(snapshotAvailable = false) }
    }

    fun openWebPort() {
        val port = state.value.portForwards.firstOrNull { it.builtIn && it.guestPort == 8080 }
            ?.hostPort ?: 8080
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:$port"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            getApplication<Application>().startActivity(intent)
        } catch (e: Exception) {
            _snackbar.value = "No browser found to open http://127.0.0.1:$port"
        }
    }

    // --- Containers --------------------------------------------------------

    fun refreshContainers() {
        if (!tryBegin("refresh", "Listing containers")) return
        viewModelScope.launch {
            VmRepository.update { it.copy(containersLoading = true) }
            try {
                val containers = docker.listContainers()
                VmRepository.update { it.copy(containers = containers) }
            } catch (e: Exception) {
                _snackbar.value = "Could not list containers: ${e.message}"
            } finally {
                VmRepository.update { it.copy(containersLoading = false) }
                endAction("refresh")
            }
        }
    }

    fun containerAction(action: String, idOrName: String) {
        if (mutatingBusy()) {
            _snackbar.value =
                "Another container action is still running — " +
                    "actions are slow under emulation, please wait."
            return
        }
        val label = when (action) {
            "start" -> "Starting $idOrName"
            "stop" -> "Stopping $idOrName"
            "restart" -> "Restarting $idOrName"
            "delete" -> "Deleting $idOrName"
            else -> error("Unknown action $action")
        }
        val key = "container:$idOrName"
        if (!tryBegin(key, label)) return
        viewModelScope.launch {
            var done = false
            try {
                val result = when (action) {
                    "start" -> docker.startContainer(idOrName)
                    "stop" -> docker.stopContainer(idOrName)
                    "delete" -> docker.removeContainer(idOrName)
                    else -> docker.restartContainer(idOrName)
                }
                _snackbar.value = if (result.ok) {
                    if (action == "delete") "Deleted $idOrName"
                    else "$action: $idOrName done"
                } else "$action failed: ${result.stderr.trim()}"
                done = result.ok
            } catch (e: Exception) {
                _snackbar.value = "$action failed: ${e.message}"
            } finally {
                endAction(key)
            }
            if (done) refreshContainers()
        }
    }

    suspend fun containerLogs(idOrName: String): String {
        val key = "logs:$idOrName"
        if (!tryBegin(key, "Fetching logs for $idOrName")) {
            return "Logs are already being fetched — please wait."
        }
        return try {
            docker.containerLogs(idOrName)
        } catch (e: Exception) {
            "Could not fetch logs: ${e.message}"
        } finally {
            endAction(key)
        }
    }

    /** Refresh the Images list (`docker images`) in the guest. */
    fun refreshImages() {
        // Key deliberately not "image:...": listing is read-only
        // and must not count as a mutating image action.
        if (!tryBegin("images-refresh", "Listing images")) return
        viewModelScope.launch {
            VmRepository.update { it.copy(imagesLoading = true) }
            try {
                val images = docker.listImages()
                VmRepository.update { it.copy(images = images) }
            } catch (e: Exception) {
                _snackbar.value = "Could not list images: ${e.message}"
            } finally {
                VmRepository.update { it.copy(imagesLoading = false) }
                endAction("images-refresh")
            }
        }
    }

    /**
     * Delete [image] (`docker rmi`, no force). Serialised with
     * container actions/deploy via [mutatingBusy] + the
     * "image:<key>" in-flight guard, so double taps and parallel
     * Docker work against the slow guest are rejected the same
     * way as container delete. If a container still uses the
     * image, Docker refuses and the in-use reason (and the
     * blocking container) is surfaced, not forced past.
     */
    fun deleteImage(image: DockerImage) {
        if (mutatingBusy()) {
            _snackbar.value =
                "Another container action is still running — " +
                    "actions are slow under emulation, please wait."
            return
        }
        val key = "image:${image.key}"
        if (!tryBegin(key, "Deleting image ${image.displayName}")) return
        viewModelScope.launch {
            var done = false
            try {
                val result = docker.removeImage(image.ref)
                _snackbar.value = if (result.ok) {
                    "Deleted image ${image.displayName}"
                } else {
                    // Snackbar is transient and this message is
                    // long (in-use reason + raw Docker text), so
                    // also keep it in the Logs tab.
                    DockerController.imageDeleteErrorMessage(
                        image.displayName, result.stderr,
                    ).also { VmRepository.appendLog(it) }
                }
                done = result.ok
            } catch (e: Exception) {
                _snackbar.value =
                    "Deleting image ${image.displayName} failed: ${e.message}"
            } finally {
                endAction(key)
            }
            if (done) refreshImages()
        }
    }

    fun deployImage(
        image: String,
        name: String,
        hostPort: Int?,
        containerPort: Int?,
        networkMode: DockerNetworkMode = DockerNetworkMode.BRIDGE,
    ) {
        if (mutatingBusy()) {
            _snackbar.value =
                "Another container action is still running — " +
                    "actions are slow under emulation, please wait."
            return
        }
        if (!tryBegin("deploy", "Deploying $image (pull + start)")) return
        viewModelScope.launch {
            var done = false
            try {
                val result = docker.deployImage(
                    image, name, hostPort, containerPort, networkMode,
                )
                _snackbar.value = if (result.ok) "Deployed $name"
                else "Deploy failed: ${result.stderr.trim()}" +
                    (GuestDns.deployErrorHint(result.stderr)
                        ?.let { "\n$it" } ?: "")
                done = result.ok
            } catch (e: Exception) {
                _snackbar.value = "Deploy failed: ${e.message}"
            } finally {
                endAction("deploy")
            }
            if (done) {
                refreshContainers()
                // hostPort here is the guest-side published port.
                if (networkMode == DockerNetworkMode.BRIDGE && hostPort != null) {
                    autoForwardGuestPort(hostPort)
                }
            }
        }
    }

    /**
     * Deploy a compose file: YAML is written to
     * ~/compose/<project>/docker-compose.yml in the guest, validated
     * with `docker compose config -q`, then `up -d`. Shares the
     * "deploy" busy key so it serialises with image deploy and
     * container actions (parallel Docker work only contends for the
     * emulated CPU) and double taps are rejected.
     */
    fun deployCompose(project: String, yaml: String) {
        val name = project.trim()
        if (!ComposeDeploy.isValidProjectName(name)) {
            _snackbar.value =
                "Invalid project name: lowercase letters, digits, '-' " +
                    "and '_', starting with a letter or digit."
            return
        }
        ComposeDeploy.checkComposeYaml(yaml)?.let {
            _snackbar.value = it
            return
        }
        if (mutatingBusy()) {
            _snackbar.value =
                "Another container action is still running — " +
                    "actions are slow under emulation, please wait."
            return
        }
        if (!tryBegin("deploy", "Deploying compose project $name (pull + start)")) return
        viewModelScope.launch {
            var done = false
            try {
                val result = docker.deployCompose(name, yaml)
                _snackbar.value = if (result.ok) {
                    "Compose project $name deployed"
                } else {
                    "Compose deploy failed: ${result.stderr.trim()}" +
                        (GuestDns.deployErrorHint(result.stderr)
                            ?.let { "\n$it" } ?: "")
                }
                done = result.ok
            } catch (e: Exception) {
                _snackbar.value = "Compose deploy failed: ${e.message}"
            } finally {
                endAction("deploy")
            }
            refreshComposeProjects()
            if (done) {
                refreshContainers()
                ComposeDeploy.publishedGuestPorts(yaml)
                    .forEach { autoForwardGuestPort(it) }
            }
        }
    }

    /** Refresh the list of compose projects in the guest (for down). */
    fun refreshComposeProjects() {
        if (!tryBegin("compose:list", "Listing compose projects")) return
        viewModelScope.launch {
            try {
                val projects = docker.listComposeProjects()
                VmRepository.update { it.copy(composeProjects = projects) }
            } catch (e: Exception) {
                _snackbar.value = "Could not list compose projects: ${e.message}"
            } finally {
                endAction("compose:list")
            }
        }
    }

    /** `docker compose down` for [project]; serialised like deploy. */
    fun composeDown(project: String) {
        if (mutatingBusy()) {
            _snackbar.value =
                "Another container action is still running — " +
                    "actions are slow under emulation, please wait."
            return
        }
        if (!tryBegin("deploy", "Stopping compose project $project (down)")) return
        viewModelScope.launch {
            var done = false
            try {
                val result = docker.composeDown(project)
                _snackbar.value = if (result.ok) {
                    "Compose project $project stopped (down)"
                } else {
                    "Compose down failed: ${result.stderr.trim()}"
                }
                done = result.ok
            } catch (e: Exception) {
                _snackbar.value = "Compose down failed: ${e.message}"
            } finally {
                endAction("deploy")
            }
            if (done) refreshContainers()
        }
    }

    // --- Port forwarding ---------------------------------------------------

    /**
     * After a successful deploy publishing guest [guestPort],
     * make sure the phone can reach it: built-in 8080 already
     * forwards; any other guest port gets a same-number phone
     * forward added automatically (QMP, else app TCP proxy,
     * else saved for next start). Phone bug 2027-01-01: nginx
     * on guest 8081 deployed but was unreachable. No-op when a
     * forward for that phone port already exists.
     */
    private fun autoForwardGuestPort(guestPort: Int) {
        if (guestPort == 8080) return
        if (guestPort !in 1024..65535) {
            _snackbar.value =
                "Guest port $guestPort published; add a forward for " +
                    "it in the Ports tab to open it on the phone."
            return
        }
        if (state.value.portForwards.any { it.hostPort == guestPort }) return
        VmRepository.appendLog(
            "Auto-adding forward $guestPort -> guest $guestPort " +
                "for deployed service"
        )
        addPortForward(guestPort, guestPort)
    }

    fun addPortForward(
        hostPort: Int,
        guestPort: Int,
        exposeLan: Boolean = false,
    ) {
        if (hostPort !in 1024..65535 || guestPort !in 1..65535) {
            _snackbar.value = "Host port must be 1024–65535, guest port 1–65535."
            return
        }
        if (state.value.portForwards.any { it.hostPort == hostPort }) {
            _snackbar.value = "Host port $hostPort is already forwarded."
            return
        }
        val forward = PortForward(
            hostPort, guestPort, exposeLan = exposeLan,
        )
        if (!tryBegin("port:add:$hostPort", "Adding forward $hostPort")) return
        viewModelScope.launch {
            try {
                var applied = forward
                var message: String
                if (!state.value.isRunning) {
                    message = "Saved. It will apply next time " +
                        "the VM starts." +
                        PortForwardMessages.lanSuffix(exposeLan)
                } else {
                    // 1) Dynamic QMP hostfwd_add (both spellings).
                    // This failed on the phone 2027-01-01 with
                    // "socket not created", but that was our
                    // QmpClient setting soTimeout before
                    // LocalSocket.connect() — now fixed, so this
                    // is expected to succeed; failure falls
                    // through to (2).
                    val qmpError = try {
                        qmp.addHostForward(forward) { line ->
                            VmRepository.appendLog(line)
                        }
                        null
                    } catch (e: Exception) {
                        VmRepository.appendLog(
                            "Dynamic hostfwd_add failed for " +
                                "$hostPort -> guest $guestPort: ${e.message}"
                        )
                        e
                    }
                    message = if (qmpError == null) {
                        "Forwarding $hostPort → guest $guestPort" +
                            PortForwardMessages.lanSuffix(exposeLan)
                    } else {
                        // 2) App-side TCP proxy via SSH direct-tcpip:
                        // works now, no reboot, no QEMU cooperation.
                        // Verify BEFORE claiming success (author
                        // review 2027-01-01): heal guest sshd
                        // AllowTcpForwarding (Alpine ships "no" —
                        // every relay would be refused) and open a
                        // real test channel. Binding the phone port
                        // alone is not success.
                        try {
                            val verified =
                                docker.verifyProxyForwarding(guestPort)
                            VmRepository.appendLog(
                                "App proxy $hostPort -> guest " +
                                    "$guestPort verified: " +
                                    verified.note
                            )
                            withContext(Dispatchers.IO) {
                                TcpForwardProxies.start(
                                    TcpForwardProxy(
                                        forward,
                                        connectGuest = { port ->
                                            docker.openDirectTcpIp(port)
                                        },
                                        log = { VmRepository.appendLog(it) },
                                    )
                                )
                            }
                            applied = forward.copy(viaProxy = true)
                            // Typed outcome: :22 fallback must not
                            // read as target test-channel success.
                            PortForwardMessages.proxyForwarding(
                                hostPort, guestPort, verified,
                                exposeLan,
                            )
                        } catch (e: Exception) {
                            // 3) Save for next VM start: boot-time
                            // hostfwd is the phone-proven path.
                            // Surface the real proxy/heal error, not
                            // just the QMP one.
                            VmRepository.appendLog(
                                "TCP proxy $hostPort failed: " +
                                    "${e.message}; forward saved for " +
                                    "next VM start"
                            )
                            PortForwardMessages.savedForNextStart(
                                hostPort, guestPort, e.message,
                                exposeLan,
                            )
                        }
                    }
                }
                VmRepository.update {
                    it.copy(portForwards = it.portForwards + applied)
                }
                persistForwards()
                _snackbar.value = message
            } catch (e: Exception) {
                _snackbar.value = "Could not add forward: ${e.message}"
            } finally {
                endAction("port:add:$hostPort")
            }
        }
    }

    fun removePortForward(forward: PortForward) {
        if (forward.builtIn) {
            _snackbar.value = "Built-in forwards (SSH/web) cannot be removed while running."
            return
        }
        if (!tryBegin(
                "port:remove:${forward.hostPort}",
                "Removing forward ${forward.hostPort}",
            )
        ) return
        viewModelScope.launch {
            try {
                // Stop the app proxy if it serves this forward.
                TcpForwardProxies.stop(forward.hostPort)
                if (state.value.isRunning && !forward.viaProxy) {
                    // Best-effort: a forward saved for next start
                    // (or added at boot) may not be removable
                    // dynamically; removing it from the saved list
                    // still stops it applying on future boots.
                    try {
                        qmp.removeHostForward(forward)
                    } catch (e: Exception) {
                        VmRepository.appendLog(
                            "hostfwd_remove ${forward.hostPort} failed " +
                                "(${e.message}); removed from saved " +
                                "forwards, applies from next VM start"
                        )
                    }
                }
                VmRepository.update {
                    it.copy(
                        portForwards = it.portForwards.filter {
                            it.hostPort != forward.hostPort || it.builtIn
                        }
                    )
                }
                persistForwards()
                _snackbar.value = "Removed forward ${forward.hostPort}"
            } catch (e: Exception) {
                _snackbar.value = "Could not remove forward: ${e.message}"
            } finally {
                endAction("port:remove:${forward.hostPort}")
            }
        }
    }

    // --- Terminal ----------------------------------------------------------
    //
    // Interactive SSH shell (pty) in the guest as the docker user
    // (sudo available). Session persists while the Terminal tab
    // is open; the tab closes it on dispose, and it is closed
    // here if the VM leaves READY. Output is ANSI-stripped and
    // capped (TerminalBuffer) — no VT100 emulation.

    private val _terminalOutput = MutableStateFlow("")
    val terminalOutput: StateFlow<String> = _terminalOutput.asStateFlow()

    private val _terminalConnected = MutableStateFlow(false)
    val terminalConnected: StateFlow<Boolean> =
        _terminalConnected.asStateFlow()

    private val terminalBuffer = TerminalBuffer()
    private var terminalTunnel: SshTunnel? = null
    private var terminalReader: Thread? = null

    /**
     * Terminal session generation (author review 2027-01-01):
     * after Reconnect, the OLD reader thread's finally block
     * could run after the new session connected and set
     * connected=false on it. Every connect/disconnect bumps
     * the generation; reader/send callbacks capture theirs and
     * ignore themselves once stale.
     */
    private val terminalGeneration =
        java.util.concurrent.atomic.AtomicInteger(0)

    fun connectTerminal() {
        if (_terminalConnected.value) return
        if (state.value.status != VmStatus.READY) {
            _snackbar.value = "Start the VM and wait for READY first."
            return
        }
        if (!tryBegin("terminal:connect", "Connecting terminal")) return
        val generation = terminalGeneration.incrementAndGet()
        viewModelScope.launch {
            try {
                val tunnel = withContext(Dispatchers.IO) { docker.openShell() }
                if (terminalGeneration.get() != generation) {
                    // Disconnected/reconnected while connecting:
                    // this tunnel is already stale, do not adopt it.
                    tunnel.close()
                    return@launch
                }
                terminalTunnel = tunnel
                _terminalConnected.value = true
                terminalBuffer.append(
                    "[connected to guest as docker user; " +
                        "sudo is available]\n"
                )
                _terminalOutput.value = terminalBuffer.snapshot()
                terminalReader = Thread({
                    val buffer = ByteArray(4096)
                    try {
                        while (terminalGeneration.get() == generation) {
                            val read = tunnel.input.read(buffer)
                            if (read < 0) break
                            if (terminalGeneration.get() != generation) break
                            terminalBuffer.append(
                                String(buffer, 0, read, Charsets.UTF_8)
                            )
                            _terminalOutput.value =
                                terminalBuffer.snapshot()
                        }
                    } catch (e: Exception) {
                        // Channel closed (VM stop / disconnect).
                    } finally {
                        // Only the CURRENT session's reader may
                        // flip connected off; a stale reader from
                        // before a reconnect must not touch it.
                        if (terminalGeneration.get() == generation) {
                            _terminalConnected.value = false
                        }
                    }
                }, "dockdroid-terminal-reader").apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                if (terminalGeneration.get() == generation) {
                    _snackbar.value = "Terminal connect failed: ${e.message}"
                    _terminalConnected.value = false
                }
            } finally {
                endAction("terminal:connect")
            }
        }
    }

    fun sendTerminalCommand(command: String) {
        val tunnel = terminalTunnel
        if (tunnel == null || !_terminalConnected.value) {
            _snackbar.value = "Terminal is not connected."
            return
        }
        val generation = terminalGeneration.get()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                tunnel.output.write((command + "\n").toByteArray(Charsets.UTF_8))
                tunnel.output.flush()
            } catch (e: Exception) {
                if (terminalGeneration.get() == generation) {
                    _terminalConnected.value = false
                }
            }
        }
    }

    fun sendTerminalCtrlC() {
        val tunnel = terminalTunnel ?: return
        val generation = terminalGeneration.get()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                tunnel.output.write(byteArrayOf(TerminalCommands.CTRL_C))
                tunnel.output.flush()
            } catch (e: Exception) {
                if (terminalGeneration.get() == generation) {
                    _terminalConnected.value = false
                }
            }
        }
    }

    fun clearTerminal() {
        terminalBuffer.clear()
        _terminalOutput.value = terminalBuffer.snapshot()
    }

    fun disconnectTerminal() {
        // Bump first: the old reader's finally and any in-flight
        // send/connect callbacks become stale immediately.
        terminalGeneration.incrementAndGet()
        terminalTunnel?.close()
        terminalTunnel = null
        terminalReader = null
        _terminalConnected.value = false
    }

    fun reconnectTerminal() {
        disconnectTerminal()
        connectTerminal()
    }

    fun clearSnackbar() {
        _snackbar.value = null
    }

    companion object {
        /** Auto-start fires once per app process. */
        private val autoStartAttempted =
            java.util.concurrent.atomic.AtomicBoolean(false)

        private const val PREFS_NAME = "dockdroid"
        private const val PREF_FORWARDS = "port_forwards"
    }
}
