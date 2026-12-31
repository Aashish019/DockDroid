package com.aashish.dockdroid.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.aashish.dockdroid.vm.DockerContainer
import com.aashish.dockdroid.vm.DockerNetworkMode
import com.aashish.dockdroid.vm.StatusLightColour
import com.aashish.dockdroid.vm.VmStatus
import com.aashish.dockdroid.vm.statusLight
import com.aashish.dockdroid.vm.VmUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun MainScreen(vm: VmViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar by vm.snackbar.collectAsStateWithLifecycle()
    val snackbarHost = remember { SnackbarHostState() }
    var tab by remember { mutableIntStateOf(0) }

    LaunchedEffect(snackbar) {
        snackbar?.let {
            snackbarHost.showSnackbar(it)
            vm.clearSnackbar()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHost) },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0, onClick = { tab = 0 },
                    icon = { Icon(Icons.Filled.Home, contentDescription = null) },
                    label = { Text("Dashboard") },
                )
                NavigationBarItem(
                    selected = tab == 1, onClick = { tab = 1 },
                    icon = { Icon(Icons.AutoMirrored.Filled.List, contentDescription = null) },
                    label = { Text("Containers") },
                )
                NavigationBarItem(
                    selected = tab == 2, onClick = { tab = 2 },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                    label = { Text("Ports") },
                )
                NavigationBarItem(
                    selected = tab == 3, onClick = { tab = 3 },
                    icon = { Icon(Icons.Filled.PlayArrow, contentDescription = null) },
                    label = { Text("Logs") },
                )
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("DockDroid", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.size(12.dp))
                StatusDot(state.status)
                Spacer(Modifier.size(6.dp))
                Text(
                    statusLight(state.status).label,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            Spacer(Modifier.height(12.dp))
            when (tab) {
                0 -> DashboardTab(state, vm)
                1 -> ContainersTab(state, vm)
                2 -> PortsTab(state, vm)
                else -> LogsTab(state)
            }
        }
    }
}

/**
 * Coloured status dot (green READY, amber starting/booting/
 * stopping/provisioning, red error/setup-missing, grey stopped).
 * Always paired with a text label; the dot itself carries the
 * label as its accessibility description, so state is never
 * conveyed by colour alone. Fixed mid-tone colours read on both
 * light and dark themes.
 */
@Composable
private fun StatusDot(status: VmStatus) {
    val light = statusLight(status)
    val colour = when (light.colour) {
        StatusLightColour.GREEN -> Color(0xFF2E9E4F)
        StatusLightColour.AMBER -> Color(0xFFE8A100)
        StatusLightColour.RED -> Color(0xFFD64545)
        StatusLightColour.GREY -> Color(0xFF8A8A8A)
    }
    Box(
        modifier = Modifier
            .size(14.dp)
            .clip(CircleShape)
            .background(colour)
            .semantics { contentDescription = "VM status: ${light.label}" },
    )
}

@Composable
private fun DashboardTab(state: VmUiState, vm: VmViewModel) {
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(state.status)
                    Spacer(Modifier.size(8.dp))
                    Text(
                        "Status: ${state.status} — ${statusLight(state.status).label}",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                Text(state.message)
                if (state.isRunning) {
                    Text(
                        "Accelerator: ${state.stats.accelerator.uppercase()} · " +
                            "Uptime: ${state.stats.uptimeSeconds}s · " +
                            "QEMU RAM: ${state.stats.qemuRssMb?.let { "$it MB" } ?: "—"} · " +
                            "Device free RAM: ${state.stats.deviceAvailableRamMb?.let { "$it MB" } ?: "—"}"
                    )
                    if (state.stats.accelerator == "tcg") {
                        Text(
                            "TCG software emulation: booting and Docker will be slow. " +
                                "This is expected on unrooted phones without /dev/kvm.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                BusyBanner(state)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.isRunning) {
                        Button(
                            onClick = vm::stopVm,
                            enabled = state.status != VmStatus.STOPPING,
                        ) { Text("Stop VM") }
                        OutlinedButton(onClick = vm::openWebPort) { Text("Open :8080") }
                    } else {
                        Button(
                            onClick = vm::startVm,
                            enabled = state.setup.canStart &&
                                state.status != VmStatus.PROVISIONING,
                        ) { Text("Start VM") }
                        OutlinedButton(onClick = vm::refreshSetup) { Text("Re-check setup") }
                    }
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Setup checklist", style = MaterialTheme.typography.titleMedium)
                CheckRow("QEMU binary (libqemu-system-aarch64.so)", state.setup.qemuBinaryPresent)
                CheckRow("qemu-img (libqemu-img.so)", state.setup.qemuImgPresent)
                CheckRow(
                    "Alpine disk image" +
                        if (state.setup.diskImagePresent) {
                            " (${state.setup.diskImageBytes / (1024 * 1024)} MB)"
                        } else "",
                    state.setup.diskImagePresent,
                )
                CheckRow(
                    "Guest image download configured (URL + SHA-256 pinned)",
                    state.setup.imageDownloadConfigured,
                )
                CheckRow("SSH key (generated in app, passed via fw_cfg)", state.setup.sshKeyPresent)
                CheckRow("UEFI firmware (files/vm/QEMU_EFI.fd)", state.setup.firmwarePresent)
                CheckRow(
                    "Bundled UEFI firmware in APK (edk2, installed on setup)",
                    state.setup.bundledFirmwareAssetPresent,
                )
                Text(
                    "QEMU is GPL-2.0; licence notice and source links " +
                        "are in the APK at assets/licences/QEMU-LICENCE.txt.",
                    style = MaterialTheme.typography.bodySmall,
                )

                state.provisionProgress?.let { progress ->
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    Text("Downloading / extracting… ${(progress * 100).toInt()}%")
                }
                if (state.setup.canProvision &&
                    state.status != VmStatus.PROVISIONING
                ) {
                    Button(
                        onClick = vm::provisionImage,
                        enabled = "provision" !in state.busyActions,
                    ) {
                        Text("Set up guest image + firmware")
                    }
                }
                if (!state.setup.sshKeyPresent) {
                    OutlinedButton(
                        onClick = vm::generateSshKey,
                        enabled = "keygen" !in state.busyActions,
                    ) {
                        Text("Generate SSH key")
                    }
                }
                if (!state.setup.canStart) {
                    Text(
                        when {
                            !state.setup.imageDownloadConfigured &&
                                !state.setup.bundledImageAssetPresent ->
                                "Guest image download is not configured yet " +
                                    "(no release URL/SHA-256 pinned). " +
                                    "See README and DownloadConfig."
                            else ->
                                "QEMU ships in jniLibs and firmware is " +
                                    "bundled in the APK; the guest image " +
                                    "downloads on first run " +
                                    "(SHA-256 verified, resumable)."
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun CheckRow(label: String, ok: Boolean) {
    Text(if (ok) "✓  $label" else "✗  $label")
}

/**
 * Progress banner for slow in-flight actions. Container actions take
 * tens of seconds to minutes under TCG (cached hello-world: 50s), so
 * show what is running and for how long, and keep buttons disabled
 * (see call sites) to block double taps.
 */
@Composable
private fun BusyBanner(state: VmUiState) {
    if (state.busyActions.isEmpty()) return
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.busyActions.keys) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1000)
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            state.busyActions.values.sortedBy { it.startedAtMs }.forEach { busy ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator()
                    Text(busy.statusText(nowMs))
                }
            }
        }
    }
}

@Composable
private fun ContainersTab(state: VmUiState, vm: VmViewModel) {
    var showDeploy by remember { mutableStateOf(false) }
    var logsFor by remember { mutableStateOf<DockerContainer?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val mutatingBusy = state.containerActionBusy
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = vm::refreshContainers,
                enabled = state.status == VmStatus.READY &&
                    !state.containersLoading && !mutatingBusy,
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null)
                Text(" Refresh")
            }
            OutlinedButton(
                onClick = { showDeploy = true },
                enabled = state.status == VmStatus.READY && !mutatingBusy,
            ) {
                Text("Deploy image")
            }
        }
        BusyBanner(state)
        if (state.status != VmStatus.READY) {
            Text("Start the VM and wait for Docker to answer over SSH first.")
        }
        if (state.containersLoading) CircularProgressIndicator()

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.containers, key = { it.id }) { container ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(container.name, style = MaterialTheme.typography.titleMedium)
                        Text("${container.image} · ${container.state} · ${container.status}")
                        if (container.ports.isNotBlank()) Text(container.ports)
                        val thisBusy = "container:${container.id}" in state.busyActions
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (thisBusy) CircularProgressIndicator()
                            if (container.isRunning) {
                                TextButton(
                                    onClick = { vm.containerAction("stop", container.id) },
                                    enabled = !mutatingBusy,
                                ) { Text("Stop") }
                                TextButton(
                                    onClick = { vm.containerAction("restart", container.id) },
                                    enabled = !mutatingBusy,
                                ) { Text("Restart") }
                            } else {
                                TextButton(
                                    onClick = { vm.containerAction("start", container.id) },
                                    enabled = !mutatingBusy,
                                ) { Text("Start") }
                            }
                            TextButton(
                                onClick = { logsFor = container },
                                enabled = "logs:${container.id}" !in state.busyActions,
                            ) { Text("Logs") }
                        }
                    }
                }
            }
        }
    }

    if (showDeploy) {
        DeployDialog(
            onDismiss = { showDeploy = false },
            onDeploy = { image, name, hostPort, containerPort, networkMode ->
                showDeploy = false
                vm.deployImage(image, name, hostPort, containerPort, networkMode)
            },
        )
    }
    logsFor?.let { container ->
        ContainerLogsDialog(container = container, vm = vm, onDismiss = { logsFor = null })
    }
}

@Composable
private fun DeployDialog(
    onDismiss: () -> Unit,
    onDeploy: (
        image: String, name: String, hostPort: Int?, containerPort: Int?,
        networkMode: DockerNetworkMode,
    ) -> Unit,
) {
    var image by remember { mutableStateOf("nginx:alpine") }
    var name by remember { mutableStateOf("nginx") }
    var hostPort by remember { mutableStateOf("8080") }
    var containerPort by remember { mutableStateOf("80") }
    var hostNetwork by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Deploy image") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(image, { image = it }, label = { Text("Image") })
                OutlinedTextField(name, { name = it }, label = { Text("Container name") })
                OutlinedTextField(
                    hostPort, { hostPort = it },
                    label = { Text("Guest port (optional)") },
                    enabled = !hostNetwork,
                )
                OutlinedTextField(
                    containerPort, { containerPort = it },
                    label = { Text("Container port") },
                    enabled = !hostNetwork,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(checked = hostNetwork, onCheckedChange = { hostNetwork = it })
                    Text("Host networking (--network=host)")
                }
                Text(
                    if (hostNetwork) {
                        "Equivalent to: docker run -d --name nginx --network=host " +
                            "nginx:alpine. No -p publishing: the container shares " +
                            "the guest network and must itself listen on guest " +
                            "8080 (stock nginx listens on 80, so it needs " +
                            "\"listen 8080;\" config) for the phone 8080 forward."
                    } else {
                        "Equivalent to: docker run -d --name nginx -p 8080:80 nginx:alpine. " +
                            "Phone port 8080 is forwarded to guest 8080, so open " +
                            "http://127.0.0.1:8080 in the phone browser."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "Deploy can take several minutes under emulation " +
                        "(image pull + start). Progress is shown in the " +
                        "Containers tab; buttons stay disabled meanwhile.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onDeploy(
                        image.trim(), name.trim(),
                        if (hostNetwork) null else hostPort.toIntOrNull(),
                        if (hostNetwork) null else containerPort.toIntOrNull(),
                        if (hostNetwork) DockerNetworkMode.HOST
                        else DockerNetworkMode.BRIDGE,
                    )
                }
            ) { Text("Deploy") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ContainerLogsDialog(container: DockerContainer, vm: VmViewModel, onDismiss: () -> Unit) {
    var logs by remember {
        mutableStateOf("Loading… fetching logs can take a minute under emulation.")
    }
    val scope = rememberCoroutineScope()
    LaunchedEffect(container.id) {
        scope.launch { logs = vm.containerLogs(container.id) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Logs: ${container.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (logs.startsWith("Loading")) CircularProgressIndicator()
                SelectionContainer {
                    Text(
                        logs.ifBlank { "(no logs)" },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun PortsTab(state: VmUiState, vm: VmViewModel) {
    var hostPort by remember { mutableStateOf("") }
    var guestPort by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "Forwards map a phone port to a guest port. While the VM runs, " +
                "new forwards apply immediately via QMP hostfwd_add — no reboot.",
            style = MaterialTheme.typography.bodySmall,
        )
        BusyBanner(state)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.portForwards, key = { it.hostPort }) { forward ->
                Card(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.padding(12.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "127.0.0.1:${forward.hostPort} → guest:${forward.guestPort}" +
                                if (forward.builtIn) "  (built-in)" else ""
                        )
                        if (!forward.builtIn) {
                            IconButton(
                                onClick = { vm.removePortForward(forward) },
                                enabled = "port:remove:${forward.hostPort}" !in
                                    state.busyActions,
                            ) {
                                Icon(Icons.Filled.Delete, contentDescription = "Remove forward")
                            }
                        }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                hostPort, { hostPort = it.filter(Char::isDigit) },
                label = { Text("Phone port") }, modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                guestPort, { guestPort = it.filter(Char::isDigit) },
                label = { Text("Guest port") }, modifier = Modifier.weight(1f),
            )
            FloatingActionButton(
                onClick = {
                    val h = hostPort.toIntOrNull()
                    val g = guestPort.toIntOrNull()
                    if (h != null && g != null) {
                        vm.addPortForward(h, g)
                        hostPort = ""
                        guestPort = ""
                    }
                }
            ) { Icon(Icons.Filled.Add, contentDescription = "Add forward") }
        }
    }
}

@Composable
private fun LogsTab(state: VmUiState) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "QEMU + guest serial console (tail). Full log: files/vm/qemu.log. " +
                "An interactive terminal is a later step — for now SSH from a " +
                "terminal app to 127.0.0.1:2222, or use the Containers tab.",
            style = MaterialTheme.typography.bodySmall,
        )
        SelectionContainer {
            Text(
                state.logTail.ifBlank { "(no log yet — start the VM)" },
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            )
        }
    }
}
