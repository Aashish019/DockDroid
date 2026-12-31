package com.aashish.dockdroid.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aashish.dockdroid.vm.AssetProvisioner
import com.aashish.dockdroid.vm.DockerController
import com.aashish.dockdroid.vm.PortForward
import com.aashish.dockdroid.vm.QemuVmService
import com.aashish.dockdroid.vm.QmpClient
import com.aashish.dockdroid.vm.SshKeyManager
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

    init {
        refreshSetup()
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
                status = status,
                message = if (status == VmStatus.SETUP_MISSING) {
                    "Setup incomplete — see the checklist below."
                } else current.message,
            )
        }
    }

    /**
     * First-run setup: generate the SSH keypair in-app, download the
     * firmware and guest image (resumable, SHA-256 verified — see
     * AssetDownloader), extract the image. Each step is a no-op when
     * already done, so this is safe to tap again after an interruption.
     */
    fun provisionImage() {
        viewModelScope.launch {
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
        }
    }

    fun generateSshKey() {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { SshKeyManager(paths).ensureKeyPair() }
                _snackbar.value = "SSH key generated in app."
                refreshSetup()
            } catch (e: Exception) {
                _snackbar.value = "Could not generate SSH key: ${e.message}"
            }
        }
    }

    fun startVm() = QemuVmService.start(getApplication())
    fun stopVm() = QemuVmService.stop(getApplication())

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
        viewModelScope.launch {
            VmRepository.update { it.copy(containersLoading = true) }
            try {
                val containers = docker.listContainers()
                VmRepository.update { it.copy(containers = containers, containersLoading = false) }
            } catch (e: Exception) {
                VmRepository.update { it.copy(containersLoading = false) }
                _snackbar.value = "Could not list containers: ${e.message}"
            }
        }
    }

    fun containerAction(action: String, idOrName: String) {
        viewModelScope.launch {
            try {
                val result = when (action) {
                    "start" -> docker.startContainer(idOrName)
                    "stop" -> docker.stopContainer(idOrName)
                    "restart" -> docker.restartContainer(idOrName)
                    else -> error("Unknown action $action")
                }
                _snackbar.value = if (result.ok) "$action: $idOrName done"
                else "$action failed: ${result.stderr.trim()}"
                refreshContainers()
            } catch (e: Exception) {
                _snackbar.value = "$action failed: ${e.message}"
            }
        }
    }

    suspend fun containerLogs(idOrName: String): String =
        try {
            docker.containerLogs(idOrName)
        } catch (e: Exception) {
            "Could not fetch logs: ${e.message}"
        }

    fun deployImage(image: String, name: String, hostPort: Int?, containerPort: Int?) {
        viewModelScope.launch {
            _snackbar.value = "Deploying $image… (first pull can be very slow under emulation)"
            try {
                val result = docker.deployImage(image, name, hostPort, containerPort)
                _snackbar.value = if (result.ok) "Deployed $name"
                else "Deploy failed: ${result.stderr.trim()}"
                refreshContainers()
            } catch (e: Exception) {
                _snackbar.value = "Deploy failed: ${e.message}"
            }
        }
    }

    // --- Port forwarding ---------------------------------------------------

    fun addPortForward(hostPort: Int, guestPort: Int) {
        if (hostPort !in 1024..65535 || guestPort !in 1..65535) {
            _snackbar.value = "Host port must be 1024–65535, guest port 1–65535."
            return
        }
        if (state.value.portForwards.any { it.hostPort == hostPort }) {
            _snackbar.value = "Host port $hostPort is already forwarded."
            return
        }
        val forward = PortForward(hostPort, guestPort)
        viewModelScope.launch {
            try {
                if (state.value.isRunning) {
                    // Throws if QEMU rejects the forward; only persist
                    // after QMP/HMP success so the saved list never
                    // claims a forward that does not exist.
                    qmp.addHostForward(forward)
                }
                VmRepository.update {
                    it.copy(portForwards = it.portForwards + forward)
                }
                _snackbar.value =
                    if (state.value.isRunning) "Forwarding $hostPort → guest $guestPort"
                    else "Saved. It will apply next time the VM starts."
            } catch (e: Exception) {
                _snackbar.value = "Could not add forward: ${e.message}"
            }
        }
    }

    fun removePortForward(forward: PortForward) {
        if (forward.builtIn) {
            _snackbar.value = "Built-in forwards (SSH/web) cannot be removed while running."
            return
        }
        viewModelScope.launch {
            try {
                if (state.value.isRunning) qmp.removeHostForward(forward)
                VmRepository.update {
                    it.copy(portForwards = it.portForwards - forward)
                }
            } catch (e: Exception) {
                _snackbar.value = "Could not remove forward: ${e.message}"
            }
        }
    }

    fun clearSnackbar() {
        _snackbar.value = null
    }
}
