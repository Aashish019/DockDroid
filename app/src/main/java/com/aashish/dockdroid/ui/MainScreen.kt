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
import androidx.compose.foundation.layout.heightIn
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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import com.aashish.dockdroid.vm.ComposeDeploy
import com.aashish.dockdroid.vm.DockerContainer
import com.aashish.dockdroid.vm.DockerImage
import com.aashish.dockdroid.vm.DockerNetworkMode
import com.aashish.dockdroid.vm.LogText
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
                    label = { Text("Terminal") },
                )
                NavigationBarItem(
                    selected = tab == 4, onClick = { tab = 4 },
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
                3 -> TerminalTab(state, vm)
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
                // Snapshot/resume: biggest boot-speed win, explicit
                // only. Saving pauses the VM while ~RAM state is
                // written into the qcow2 (can take minutes, ~2 GB);
                // resuming restores containers/clock to save time.
                if (state.status == VmStatus.READY) {
                    OutlinedButton(
                        onClick = vm::saveSnapshot,
                        enabled = "snapshot" !in state.busyActions,
                    ) { Text("Save snapshot for fast resume") }
                    Text(
                        "Snapshot pauses the VM and writes about the " +
                            "guest RAM size (~2 GB) into the disk image. " +
                            "Resume restores this exact moment " +
                            "(containers and clock included).",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (!state.isRunning && state.snapshotAvailable) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = vm::resumeSnapshot,
                            enabled = state.setup.canStart,
                        ) { Text("Resume snapshot") }
                        OutlinedButton(onClick = vm::deleteSnapshot) {
                            Text("Delete snapshot")
                        }
                    }
                    Text(
                        "Resume skips cold boot. If it fails, the app " +
                            "falls back to a normal cold boot once.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        BootTimerCard(state)

        ServerModeCard(state, vm)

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

/**
 * Boot timer card: live elapsed while booting, then
 * "READY in Xs (VM Xs, SSH/Docker Xs)" with every stage
 * timestamp — made to screenshot for A/B toggle tests.
 * VM = guest booted (sshd listening); SSH/Docker = Docker
 * fully open (READY). Last finished boot is persisted.
 */
@Composable
private fun BootTimerCard(state: VmUiState) {
    val timing = state.bootTiming
    val context = LocalContext.current
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    val booting = state.status == VmStatus.STARTING ||
        state.status == VmStatus.RUNNING ||
        state.status == VmStatus.STOPPING
    LaunchedEffect(booting, timing?.startedAtMs) {
        while (booting) {
            nowMs = System.currentTimeMillis()
            delay(1000)
        }
        nowMs = System.currentTimeMillis()
    }
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Boot / stop time",
                style = MaterialTheme.typography.titleMedium,
            )
            if (timing == null) {
                Text(
                    "No boot timed yet. Tap Start VM — the timer " +
                        "runs here until Docker is fully open.",
                )
            } else {
                if (!timing.finished && !booting) {
                    Text(
                        "Last boot did not finish (VM stopped " +
                            "before Docker opened).",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    timing.headline(nowMs),
                    style = MaterialTheme.typography.headlineSmall,
                )
                state.stopTiming?.let { stop ->
                    Text(
                        stop.headline(nowMs),
                        style = MaterialTheme.typography
                            .headlineSmall,
                    )
                }
                Text(
                    "VM = guest booted (sshd listening). " +
                        "SSH/Docker = Docker fully open (READY)." +
                        if (timing.resumeSnapshot) {
                            " This start resumed a snapshot."
                        } else {
                            " Cold boot."
                        },
                    style = MaterialTheme.typography.bodySmall,
                )
                timing.stages.forEach { stageTime ->
                    Text(
                        com.aashish.dockdroid.vm.BootStages.format(
                            stageTime.stage,
                            stageTime.elapsedMs,
                        ),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val clipboard = context.getSystemService(
                            android.content.ClipboardManager::class.java,
                        )
                        clipboard?.setPrimaryClip(
                            android.content.ClipData.newPlainText(
                                "DockDroid boot time",
                                timing.shareText(
                                    System.currentTimeMillis(),
                                ),
                            )
                        )
                    }) { Text("Copy boot time") }
                    OutlinedButton(onClick = {
                        val send = android.content.Intent(
                            android.content.Intent.ACTION_SEND,
                        ).apply {
                            type = "text/plain"
                            putExtra(
                                android.content.Intent.EXTRA_TEXT,
                                timing.shareText(
                                    System.currentTimeMillis(),
                                ),
                            )
                        }
                        context.startActivity(
                            android.content.Intent.createChooser(
                                send, "Share boot time",
                            )
                        )
                    }) { Text("Share boot time") }
                }
            }
        }
    }
}

/**
 * Server mode: phone-as-server toggles. LAN exposure is
 * per-forward in the Ports tab (never global, built-ins stay
 * loopback); here are auto-start, watchdog restart, and the
 * speed toggles, plus the AVF probe verdict.
 */
@Composable
private fun ServerModeCard(state: VmUiState, vm: VmViewModel) {
    val settings = state.serverSettings
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Server mode",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                "Run services on the phone and reach them from " +
                    "your LAN: add a forward in Ports with " +
                    "\"Expose on LAN\" on, then open " +
                    "http://<phone-IP>:<port> from another " +
                    "device. Forwards are loopback-only by " +
                    "default; SSH is never LAN-exposed.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = settings.autoStartOnLaunch,
                    onCheckedChange = {
                        vm.updateServerSettings(
                            settings.copy(autoStartOnLaunch = it)
                        )
                    },
                )
                Text("Auto-start VM on app launch")
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = settings.watchdogRestartVm,
                    onCheckedChange = {
                        vm.updateServerSettings(
                            settings.copy(watchdogRestartVm = it)
                        )
                    },
                )
                Text(
                    "Watchdog: restart VM if Docker stays " +
                        "unresponsive"
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = settings.qemuIoThread,
                    onCheckedChange = {
                        vm.updateServerSettings(
                            settings.copy(qemuIoThread = it)
                        )
                    },
                )
                Text("QEMU disk iothread (faster pull/extract)")
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = settings.mitigationsOff,
                    onCheckedChange = {
                        vm.updateServerSettings(
                            settings.copy(mitigationsOff = it)
                        )
                    },
                )
                Text(
                    "Guest mitigations=off (faster under " +
                        "emulation; next cold boot)"
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = settings.directKernelBoot,
                    onCheckedChange = {
                        vm.updateServerSettings(
                            settings.copy(directKernelBoot = it)
                        )
                    },
                )
                Text(
                    "Direct kernel boot (skip edk2; needs guest-v2 assets, falls back to edk2)"
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = settings.guestIoTuning,
                    onCheckedChange = {
                        vm.updateServerSettings(
                            settings.copy(guestIoTuning = it)
                        )
                    },
                )
                Text(
                    "Guest I/O tuning: mq-deadline + ext4 commit=60 (at READY)"
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = settings.zramSwap,
                    onCheckedChange = {
                        vm.updateServerSettings(
                            settings.copy(zramSwap = it)
                        )
                    },
                )
                Text(
                    "Guest zram swap lz4 1.5x RAM (experimental; may cost CPU)"
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = settings.ext4NoBarrier,
                    onCheckedChange = {
                        vm.updateServerSettings(
                            settings.copy(ext4NoBarrier = it)
                        )
                    },
                )
                Text(
                    "Guest ext4 nobarrier (faster; corruption risk if killed)"
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = settings.quietBoot,
                    onCheckedChange = {
                        vm.updateServerSettings(
                            settings.copy(quietBoot = it)
                        )
                    },
                )
                Text(
                    "Quiet boot loglevel=3 (next cold boot; fewer Logs)"
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = settings.qemuNoDefaults,
                    onCheckedChange = {
                        vm.updateServerSettings(
                            settings.copy(qemuNoDefaults = it)
                        )
                    },
                )
                Text(
                    "QEMU -nodefaults (experimental; auto-retry without)"
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = {
                        vm.updateServerSettings(
                            settings.copy(
                                diskCacheMode =
                                    settings.diskCacheMode.next(),
                            )
                        )
                    },
                ) {
                    Text("Disk cache: ${settings.diskCacheMode.label}")
                }
            }
            Text(
                state.avfSummary ?: "AVF: probing…",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "Always-on costs battery and heat: keep the " +
                    "phone plugged in, ventilated, and exempt " +
                    "DockDroid from battery optimisation. " +
                    "See docs/SERVER.md.",
                style = MaterialTheme.typography.bodySmall,
            )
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
    var showCompose by remember { mutableStateOf(false) }
    var logsFor by remember { mutableStateOf<DockerContainer?>(null) }
    var deleteFor by remember { mutableStateOf<DockerContainer?>(null) }
    var deleteImageFor by remember { mutableStateOf<DockerImage?>(null) }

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
            OutlinedButton(
                onClick = { showCompose = true },
                enabled = state.status == VmStatus.READY && !mutatingBusy,
            ) {
                Text("Deploy compose")
            }
        }
        BusyBanner(state)
        if (state.status != VmStatus.READY) {
            Text("Start the VM and wait for Docker to answer over SSH first.")
        }
        if (state.containersLoading) CircularProgressIndicator()

        if (state.status == VmStatus.READY) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Compose projects",
                    style = MaterialTheme.typography.titleMedium,
                )
                TextButton(
                    onClick = vm::refreshComposeProjects,
                    enabled = "compose:list" !in state.busyActions,
                ) { Text("Refresh list") }
            }
            if (state.composeProjects.isEmpty()) {
                Text(
                    "None yet — tap Deploy compose, paste a compose " +
                        "file, and it is written to ~/compose/<project>/ " +
                        "in the guest and started with docker compose up -d.",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                state.composeProjects.forEach { project ->
                    Card(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.padding(12.dp).fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(project)
                            TextButton(
                                onClick = { vm.composeDown(project) },
                                enabled = !mutatingBusy,
                            ) { Text("Compose down") }
                        }
                    }
                }
            }
        }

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
                            TextButton(
                                onClick = { deleteFor = container },
                                enabled = !mutatingBusy,
                            ) { Text("Delete") }
                        }
                    }
                }
            }

            // Images (docker images) with delete (docker rmi).
            // Inside the same LazyColumn so long container/image
            // lists scroll together instead of pushing each other
            // off screen.
            item {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Images",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    TextButton(
                        onClick = vm::refreshImages,
                        enabled = state.status == VmStatus.READY &&
                            !state.imagesLoading && !mutatingBusy,
                    ) { Text("Refresh list") }
                    if (state.imagesLoading) CircularProgressIndicator()
                }
            }
            if (state.images.isEmpty()) {
                item {
                    Text(
                        "No images listed yet — tap Refresh list. " +
                            "Deleting an image frees guest disk; an " +
                            "image still used by a container (even " +
                            "stopped) cannot be deleted until that " +
                            "container is deleted.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            } else {
                items(state.images, key = { "image:${it.key}" }) { image ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(
                            Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                image.displayName,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                listOf(
                                    image.size,
                                    image.createdSince,
                                    "id ${image.id.removePrefix("sha256:").take(12)}",
                                ).filter { it.isNotBlank() }
                                    .joinToString(" · ")
                            )
                            val thisBusy =
                                "image:${image.key}" in state.busyActions
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (thisBusy) CircularProgressIndicator()
                                TextButton(
                                    onClick = { deleteImageFor = image },
                                    enabled = !mutatingBusy,
                                ) { Text("Delete image") }
                            }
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
    if (showCompose) {
        DeployComposeDialog(
            onDismiss = { showCompose = false },
            onDeploy = { project, yaml ->
                showCompose = false
                vm.deployCompose(project, yaml)
            },
        )
    }
    logsFor?.let { container ->
        ContainerLogsDialog(container = container, vm = vm, onDismiss = { logsFor = null })
    }
    deleteFor?.let { container ->
        AlertDialog(
            onDismissRequest = { deleteFor = null },
            title = { Text("Delete container ${container.name}?") },
            text = {
                Text(
                    (if (container.isRunning) {
                        "This container is RUNNING. Deleting force-" +
                            "removes it (docker rm -f) and stops it " +
                            "immediately. "
                    } else {
                        "This removes the container (docker rm -f). "
                    }) +
                        "Its writable layer is lost; the image " +
                        "(${container.image}) is kept — delete it " +
                        "from the Images list below if you want the " +
                        "disk back. A compose container comes back " +
                        "on the next compose up."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteFor = null
                        vm.containerAction("delete", container.id)
                    },
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deleteFor = null }) { Text("Cancel") }
            },
        )
    }
    deleteImageFor?.let { image ->
        AlertDialog(
            onDismissRequest = { deleteImageFor = null },
            title = { Text("Delete image ${image.displayName}?") },
            text = {
                Text(
                    "This runs docker rmi ${image.ref} in the guest" +
                        (if (image.size.isNotBlank()) {
                            " and frees about ${image.size} of guest disk"
                        } else "") +
                        ". It is not forced: if any container — " +
                        "running or stopped — still uses this image, " +
                        "Docker refuses and nothing is deleted; " +
                        "delete that container first. " +
                        (if (image.isDangling) {
                            "This image is untagged, so it is deleted by id. "
                        } else {
                            "If the image has other tags, this removes " +
                                "this tag; the layers are freed when the " +
                                "last tag and container are gone. "
                        }) +
                        "Using it again means pulling it again, which " +
                        "is slow under emulation."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteImageFor = null
                        vm.deleteImage(image)
                    },
                ) { Text("Delete image") }
            },
            dismissButton = {
                TextButton(onClick = { deleteImageFor = null }) {
                    Text("Cancel")
                }
            },
        )
    }
}

/**
 * Deploy a compose file: paste YAML or pick a .yml/.yaml file from
 * phone storage. The file is written to ~/compose/<project>/
 * docker-compose.yml in the guest, validated with
 * `docker compose config -q`, then started with `up -d`.
 */
@Composable
private fun DeployComposeDialog(
    onDismiss: () -> Unit,
    onDeploy: (project: String, yaml: String) -> Unit,
) {
    var project by remember { mutableStateOf("web") }
    var yaml by remember { mutableStateOf(ComposeDeploy.EXAMPLE_YAML) }
    var fileError by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val text = kotlinx.coroutines.withContext(
                        kotlinx.coroutines.Dispatchers.IO,
                    ) {
                        context.contentResolver.openInputStream(uri)
                            ?.bufferedReader()?.use { it.readText() }
                            ?: error("Could not open the selected file")
                    }
                    yaml = text
                    fileError = null
                } catch (e: Exception) {
                    fileError = "Could not read file: ${e.message}"
                }
            }
        }
    }
    val projectValid = ComposeDeploy.isValidProjectName(project.trim())
    val yamlError = ComposeDeploy.checkComposeYaml(yaml)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Deploy compose") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    project, { project = it },
                    label = { Text("Project name") },
                    supportingText = {
                        Text(
                            if (projectValid) {
                                "Guest dir ~/compose/${project.trim()}/, " +
                                    "docker compose -p ${project.trim()}"
                            } else {
                                "Lowercase letters, digits, '-' and '_', " +
                                    "starting with a letter or digit."
                            }
                        )
                    },
                    isError = !projectValid,
                    singleLine = true,
                )
                OutlinedButton(
                    onClick = {
                        picker.launch(
                            arrayOf(
                                "application/x-yaml", "text/yaml",
                                "text/plain", "*/*",
                            )
                        )
                    },
                ) { Text("Load .yml file from phone") }
                fileError?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
                OutlinedTextField(
                    yaml, { yaml = it },
                    label = { Text("docker-compose.yml") },
                    supportingText = {
                        Text(
                            yamlError ?: "Looks like a compose file. " +
                                "It is validated in the guest with " +
                                "docker compose config before deploying."
                        )
                    },
                    isError = yamlError != null,
                    textStyle = MaterialTheme.typography.bodySmall
                        .copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 320.dp),
                )
                Text(
                    "Ports in the compose file publish inside the guest. " +
                        "Phone port 8080 is already forwarded to guest " +
                        "8080, so a service with \"8080:80\" opens at " +
                        "http://127.0.0.1:8080. For any other guest " +
                        "port, add a forward in the Ports tab.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "Deploy can take several minutes under emulation " +
                        "(image pulls + start). Progress is shown in " +
                        "the Containers tab; buttons stay disabled " +
                        "meanwhile. Stop it later with Compose down.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onDeploy(project.trim(), yaml) },
                enabled = projectValid && yamlError == null,
            ) { Text("Deploy") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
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
                        "Equivalent to: docker run -d --restart unless-stopped " +
                            "--name nginx --network=host " +
                            "nginx:alpine. No -p publishing: the container shares " +
                            "the guest network and must itself listen on guest " +
                            "8080 (stock nginx listens on 80, so it needs " +
                            "\"listen 8080;\" config) for the phone 8080 forward."
                    } else {
                        "Equivalent to: docker run -d --restart unless-stopped " +
                            "--name nginx -p 8080:80 nginx:alpine. " +
                            "Restart policy brings it back after VM restarts. " +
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
                        LogText.cleanForDisplay(logs)
                            .ifBlank { "(no logs)" },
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
    var exposeLan by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "Forwards map a phone port to a guest port. While the VM " +
                "runs, new forwards apply immediately (QEMU dynamic " +
                "forward, or the app proxy if QEMU refuses) — no " +
                "reboot. Saved forwards also apply at VM start. " +
                "Deploying a service on a guest port other than 8080 " +
                "adds its forward automatically.",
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
                            "${forward.bindAddress}:${forward.hostPort} → guest:${forward.guestPort}" +
                                when {
                                    forward.builtIn -> "  (built-in)"
                                    forward.exposeLan && forward.viaProxy ->
                                        "  (LAN, app proxy)"
                                    forward.exposeLan -> "  (LAN)"
                                    forward.viaProxy -> "  (app proxy)"
                                    else -> ""
                                }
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
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Switch(
                checked = exposeLan,
                onCheckedChange = { exposeLan = it },
            )
            Text("Expose on LAN (server mode)")
        }
        if (exposeLan) {
            Text(
                "Warning: anyone on your Wi-Fi/LAN will be " +
                    "able to reach this guest port via the " +
                    "phone IP. Only expose services with " +
                    "their own login, and never on untrusted " +
                    "networks.",
                style = MaterialTheme.typography.bodySmall,
            )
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
                        vm.addPortForward(h, g, exposeLan)
                        hostPort = ""
                        guestPort = ""
                    }
                }
            ) { Icon(Icons.Filled.Add, contentDescription = "Add forward") }
        }
    }
}

/**
 * Interactive terminal: SSH shell (pty) in the guest as the
 * docker user. Session persists while this tab is open and is
 * closed on dispose / VM leaving READY. ANSI escapes are
 * stripped (no VT100 emulation — full-screen programs like
 * vim/top will look garbled; line commands read fine).
 */
@Composable
private fun TerminalTab(state: VmUiState, vm: VmViewModel) {
    val output by vm.terminalOutput.collectAsStateWithLifecycle()
    val connected by vm.terminalConnected.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf("") }
    val scroll = rememberScrollState()

    LaunchedEffect(state.status) {
        if (state.status == VmStatus.READY && !connected) {
            vm.connectTerminal()
        }
        if (state.status != VmStatus.READY && connected) {
            vm.disconnectTerminal()
        }
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { vm.disconnectTerminal() }
    }
    LaunchedEffect(output) {
        scroll.animateScrollTo(scroll.maxValue)
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Guest shell as docker user (sudo available). Commands " +
                "run inside the Alpine VM, not on the phone. " +
                if (connected) "Connected." else "Not connected.",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            com.aashish.dockdroid.vm.TerminalCommands.QUICK.forEach { cmd ->
                TextButton(
                    onClick = { vm.sendTerminalCommand(cmd) },
                    enabled = connected,
                ) { Text(cmd) }
            }
        }
        Card(Modifier.fillMaxWidth().weight(1f)) {
            SelectionContainer {
                Text(
                    output.ifBlank { "(no output yet)" },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(scroll)
                        .padding(12.dp),
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                input, { input = it },
                label = { Text("Command") },
                singleLine = true,
                enabled = connected,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    vm.sendTerminalCommand(input)
                    input = ""
                },
                enabled = connected,
            ) { Text("Send") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(
                onClick = vm::sendTerminalCtrlC,
                enabled = connected,
            ) { Text("Ctrl-C") }
            TextButton(onClick = vm::clearTerminal) { Text("Clear") }
            TextButton(
                onClick = vm::reconnectTerminal,
                enabled = state.status == VmStatus.READY,
            ) { Text("Reconnect") }
            if ("terminal:connect" in state.busyActions) {
                CircularProgressIndicator()
            }
        }
    }
}

@Composable
private fun LogsTab(state: VmUiState) {
    // Raw serial output is full of ANSI escapes (edk2/GRUB
    // menu redraws) that render as bracket garbage; clean for
    // display only — raw bytes stay in files/vm/qemu.log.
    val cleaned = remember(state.logTail) {
        LogText.cleanForDisplay(state.logTail)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "QEMU + guest serial console (tail, ANSI stripped for " +
                "display; raw log: files/vm/qemu.log). Use the " +
                "Terminal tab for an interactive guest shell. " +
                "Firmware warnings at boot (TPM/TRNG \"Not Found\") " +
                "are expected and harmless — see docs/SPEED.md.",
            style = MaterialTheme.typography.bodySmall,
        )
        SelectionContainer {
            Text(
                cleaned.ifBlank { "(no log yet — start the VM)" },
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            )
        }
    }
}
