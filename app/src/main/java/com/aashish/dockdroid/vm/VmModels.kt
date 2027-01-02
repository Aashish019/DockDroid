package com.aashish.dockdroid.vm

import java.io.File

/** Static configuration for the guest. Kept in one place on purpose. */
/** QEMU drive cache mode (ServerSettings, default writeback). */
enum class DiskCacheMode(val qemuValue: String, val label: String) {
    WRITEBACK("writeback", "writeback (default)"),
    WRITETHROUGH("writethrough", "writethrough (safer, slower)"),
    UNSAFE("unsafe", "unsafe (fastest, corruption risk)"),
    ;

    fun next(): DiskCacheMode =
        entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromPref(value: String?): DiskCacheMode =
            entries.firstOrNull { it.name == value } ?: WRITEBACK
    }
}

data class VmConfig(
    /**
     * QEMU `-smp` value. Default 2, measured on the author's phone
     * (2026-12-31, 2048 MB, bridge): at 2 vCPUs hello-world took
     * 1m37s with pull and 50s cached (single sample); at 4 vCPUs the
     * first run after boot took 2m7s, then 60.6s / 58.1s / 58.7s
     * cached. 4 vCPUs gave no speedup — under TCG the extra vCPU
     * threads just contend for the phone's real cores — so the
     * default is 2. With `-cpu cortex-a72` (the TCG model, see
     * QemuCommand) 2 vCPUs was also fastest cached: 30.7s vs 35s
     * at 4. See docs/MEASUREMENTS.md.
     */
    val vcpus: Int = 2,
    val ramMb: Int = 2048,
    val sshHostPort: Int = 2222,
    val sshGuestPort: Int = 22,
    val webHostPort: Int = 8080,
    val webGuestPort: Int = 8080,
    /** User inside the Alpine guest. Key auth only — see docs/SSH.md. */
    val sshUser: String = "docker",
    /**
     * Resolver handed to the guest via slirp DHCP (dns= option):
     * slirp's forwarder 10.0.2.3. It cannot be the app proxy
     * 10.0.2.2 (QEMU: "DNS must be different from host"). The
     * fetch script patches libslirp to read upstreams from the
     * app's r.conf, so 10.0.2.3 works; when the app DNS proxy
     * binds host 127.0.0.1:53 the heal instead points guest
     * resolv.conf at 10.0.2.2. See GuestDns/DnsProxy for the
     * phone evidence (1.1.1.1 and unpatched 10.0.2.3 both timed
     * out; Termux libslirp reads Termux's private resolv.conf).
     */
    val guestDns: String = GuestDns.SLIRP_DNS,
    /**
     * Direct kernel boot (-kernel/-initrd, skipping edk2) — OFF by
     * default. The proven path is `-bios` edk2 (phone-verified).
     * Direct boot only saves the firmware stage (seconds to tens of
     * seconds of a ~330 s TCG boot, estimate) and needs kernel +
     * initramfs matching the guest image, shipped as separate
     * guest-v2 Release assets and downloaded to VmPaths.kernel /
     * initrd, plus a correct root= in [kernelAppend] for the
     * image layout. Enable only with those assets in place; if the
     * files are missing the app falls back to edk2. See
     * docs/SPEED.md.
     */
    val directKernelBoot: Boolean = false,
    /** Dedicated QEMU iothread for virtio-blk (ServerSettings). */
    val useIoThread: Boolean = true,
    /** Append mitigations=off to guest kernel cmdline. */
    val mitigationsOff: Boolean = true,
    /** Append quiet loglevel=3 (less serial output; fewer Logs). */
    val quietBoot: Boolean = false,
    /**
     * QEMU -nodefaults -no-user-config: skip default devices
     * (VGA/USB/etc probing). Experimental, default off; the
     * service retries once without it on early QEMU exit.
     * Serial console is explicit (-nographic), virtio devices
     * are explicit, so in theory nothing needed is removed —
     * unproven on the Termux build/phone. docs/SPEED.md.
     */
    val qemuNoDefaults: Boolean = false,
    /** Drive cache mode; unsafe risks corruption if killed. */
    val diskCacheMode: DiskCacheMode = DiskCacheMode.WRITEBACK,
    // Cmdline from the guest image's limine.conf (verified
    // 2027-01-01), minus initrd= (QEMU -initrd supplies it)
    // and the cloud serial autodetect. root=LABEL=/ matches
    // the Alpine tiny image rootfs label.
    val kernelAppend: String =
        "root=LABEL=/ modules=sd-mod,usb-storage,ext4," +
            "gpio_pl061,ena,gve,mana console=ttyAMA0,115200n8",
) {
    companion object {
        val DEFAULT = VmConfig()
    }
}

/** Well-known file locations. Everything mutable lives under filesDir/vm. */
class VmPaths(filesDir: File, nativeLibraryDir: String) {
    val vmDir: File = File(filesDir, "vm").apply { mkdirs() }
    val diskImage: File = File(vmDir, "alpine.qcow2")
    val qmpSocket: File = File(vmDir, "qmp.sock")
    val pidFile: File = File(vmDir, "qemu.pid")
    val qemuLog: File = File(vmDir, "qemu.log")
    val sshDir: File = File(filesDir, "ssh").apply { mkdirs() }
    val sshPrivateKey: File = File(sshDir, "id_ed25519")
    val sshKnownHosts: File = File(sshDir, "known_hosts")

    /**
     * UEFI firmware (edk2 / QEMU_EFI.fd) for the aarch64 `virt` machine.
     * Without firmware (or a direct -kernel boot) QEMU cannot boot a
     * disk image at all — the guest would sit at a blank console. The
     * firmware file is supplied alongside QEMU; see README.
     */
    val firmware: File = File(vmDir, "QEMU_EFI.fd")

    /** Marker written after a successful savevm (see Snapshot). */
    val snapshotMarker: File = File(vmDir, "snapshot.marker")

    /** Direct-kernel-boot assets (guest-v2, opt-in; see VmConfig). */
    val kernel: File = File(vmDir, "vmlinuz")
    val initrd: File = File(vmDir, "initramfs")

    // QEMU ships as "libraries" so Android extracts them to nativeLibraryDir,
    // one of the few places SELinux allows executing binaries from.
    val qemuBinary: File = File(nativeLibraryDir, "libqemu-system-aarch64.so")
    val qemuImgBinary: File = File(nativeLibraryDir, "libqemu-img.so")
}

enum class VmStatus {
    STOPPED,
    /** QEMU binary and/or disk image missing — app cannot start the VM yet. */
    SETUP_MISSING,
    PROVISIONING,
    STARTING,
    /** QEMU process is up; guest may still be booting. */
    RUNNING,
    /** SSH answered and `docker info` worked. */
    READY,
    STOPPING,
    ERROR,
}

data class SetupCheck(
    val qemuBinaryPresent: Boolean = false,
    val qemuImgPresent: Boolean = false,
    val diskImagePresent: Boolean = false,
    val diskImageBytes: Long = 0,
    val bundledImageAssetPresent: Boolean = false,
    val sshKeyPresent: Boolean = false,
    val firmwarePresent: Boolean = false,
    /** True once a release URL+SHA-256 is pinned in DownloadConfig. */
    val imageDownloadConfigured: Boolean = false,
    /**
     * True when the APK bundles firmware/QEMU_EFI.fd (placed by
     * scripts/fetch-termux-qemu.py before assembleDebug). Firmware is
     * bundled, not downloaded — see FirmwareConfig.
     */
    val bundledFirmwareAssetPresent: Boolean = false,
) {
    /**
     * Everything QEMU needs to boot: binary, disk, and UEFI firmware
     * (the aarch64 virt machine cannot boot a disk without it). The SSH
     * key is generated in-app at start time, so it does not gate this.
     */
    val canStart: Boolean
        get() = qemuBinaryPresent && diskImagePresent && firmwarePresent

    /** First-run provisioning can supply the missing pieces. */
    val canProvision: Boolean
        get() = (!diskImagePresent &&
            (bundledImageAssetPresent || imageDownloadConfigured)) ||
            (!firmwarePresent && bundledFirmwareAssetPresent)
}

data class VmStats(
    val qemuPid: Int? = null,
    val qemuRssMb: Long? = null,
    val deviceAvailableRamMb: Long? = null,
    val uptimeSeconds: Long = 0,
    val accelerator: String = "tcg",
)

data class PortForward(
    val hostPort: Int,
    val guestPort: Int,
    val protocol: String = "tcp",
    /** true for the two forwards baked into the QEMU command line at boot. */
    val builtIn: Boolean = false,
    /**
     * true when this forward is currently served by the app-side TCP
     * proxy (SSH direct-tcpip) because dynamic QMP hostfwd_add
     * failed (on the phone 2027-01-01 that was our QmpClient
     * soTimeout-before-connect bug, since fixed). The
     * forward is still saved, so at next VM start QEMU's boot-time
     * hostfwd binds it and the proxy is not needed. Runtime-only:
     * never persisted.
     */
    val viaProxy: Boolean = false,
    /**
     * Server mode: bind 0.0.0.0 instead of 127.0.0.1 so other
     * LAN devices can reach this guest port via the phone IP.
     * Explicit per-forward opt-in, default off; built-in
     * SSH/web forwards can never be LAN-exposed. Anyone on the
     * LAN can then reach the service — see docs/SERVER.md.
     */
    val exposeLan: Boolean = false,
) {
    /** Host bind address for hostfwd/proxy. */
    val bindAddress: String get() = if (exposeLan) "0.0.0.0" else "127.0.0.1"

    init {
        // These values end up in QEMU/HMP command strings; keep them sane
        // at construction so no caller can smuggle in extra syntax.
        require(hostPort in 1..65535) { "hostPort out of range: $hostPort" }
        require(guestPort in 1..65535) { "guestPort out of range: $guestPort" }
        require(protocol == "tcp" || protocol == "udp") { "protocol must be tcp or udp" }
        require(!builtIn || !exposeLan) {
            "built-in forwards stay loopback-only"
        }
    }
}

/**
 * Persistence encoding for user port forwards (SharedPreferences
 * string). Saved forwards apply at VM start via boot-time hostfwd
 * (QemuVmService passes them as extraForwards), which is the path
 * proven on the phone (dynamic hostfwd_add was blocked by our
 * QmpClient soTimeout bug until 2027-01-01; see
 * PortForward.viaProxy). Pure, unit-tested. Format:
 * "hostPort:guestPort:protocol[:lan]" entries joined by
 * commas (":lan" = LAN-exposed; old 3-field entries decode as
 * loopback-only).
 * Built-ins and the runtime viaProxy flag are never stored.
 */
object PortForwardStore {
    fun encode(forwards: List<PortForward>): String =
        forwards.filter { !it.builtIn }
            .joinToString(",") {
                "${it.hostPort}:${it.guestPort}:${it.protocol}" +
                    if (it.exposeLan) ":lan" else ""
            }

    fun decode(encoded: String?): List<PortForward> {
        if (encoded.isNullOrBlank()) return emptyList()
        val seen = mutableSetOf<Int>()
        return encoded.split(",").mapNotNull { entry ->
            val parts = entry.trim().split(":")
            if (parts.size !in 3..4) return@mapNotNull null
            val host = parts[0].toIntOrNull() ?: return@mapNotNull null
            val guest = parts[1].toIntOrNull() ?: return@mapNotNull null
            val protocol = parts[2]
            if (host !in 1024..65535 || guest !in 1..65535) {
                return@mapNotNull null
            }
            if (protocol != "tcp" && protocol != "udp") {
                return@mapNotNull null
            }
            val exposeLan = when {
                parts.size == 3 -> false
                parts[3] == "lan" -> true
                else -> return@mapNotNull null
            }
            if (!seen.add(host)) return@mapNotNull null
            PortForward(host, guest, protocol, exposeLan = exposeLan)
        }
    }
}

data class DockerContainer(
    val id: String,
    val name: String,
    val image: String,
    val state: String,
    val status: String,
    val ports: String,
) {
    val isRunning: Boolean get() = state.equals("running", ignoreCase = true)
}

/**
 * One row of `docker images`. [repository]/[tag] are "<none>" for
 * a dangling (untagged) image; such an image can only be deleted
 * by [id]. A tagged image is deleted by "repository:tag", which
 * removes that tag — layers are freed once no tag and no
 * container references them (Docker's own semantics).
 */
data class DockerImage(
    val id: String,
    val repository: String,
    val tag: String,
    val size: String,
    val createdSince: String,
) {
    val isDangling: Boolean
        get() = repository.isBlank() || tag.isBlank() ||
            repository == "<none>" || tag == "<none>"

    /** Reference passed to `docker rmi` (validated in DockerController). */
    val ref: String get() = if (isDangling) id else "$repository:$tag"

    /** Human label for cards/dialogs; dangling images have no name. */
    val displayName: String
        get() = if (isDangling) {
            "untagged image ${id.removePrefix("sha256:").take(12)}"
        } else {
            "$repository:$tag"
        }

    /** Unique per row: one image id can carry several tags. */
    val key: String get() = "$id|$repository|$tag"
}

data class VmUiState(
    val status: VmStatus = VmStatus.STOPPED,
    val message: String = "VM is stopped.",
    val setup: SetupCheck = SetupCheck(),
    val stats: VmStats = VmStats(),
    val containers: List<DockerContainer> = emptyList(),
    val containersLoading: Boolean = false,
    /** Images in the guest (`docker images`), for image delete. */
    val images: List<DockerImage> = emptyList(),
    val imagesLoading: Boolean = false,
    /** Compose projects under ~/compose in the guest (for compose down). */
    val composeProjects: List<String> = emptyList(),
    /** A savevm snapshot marker exists (resume offered when stopped). */
    val snapshotAvailable: Boolean = false,
    val portForwards: List<PortForward> = listOf(
        PortForward(VmConfig.DEFAULT.sshHostPort, VmConfig.DEFAULT.sshGuestPort, builtIn = true),
        PortForward(VmConfig.DEFAULT.webHostPort, VmConfig.DEFAULT.webGuestPort, builtIn = true),
    ),
    val provisionProgress: Float? = null,
    val logTail: String = "",
    /**
     * In-flight slow actions by key (e.g. "container:<id>",
     * "image:<key>", "deploy", "refresh", "logs:<id>", "port:add").
     * Container actions take tens of seconds to minutes under TCG
     * (cached hello-world: 50s on the author's phone), so the UI
     * shows progress + elapsed time and disables buttons to block
     * double taps.
     */
    val busyActions: Map<String, BusyAction> = emptyMap(),
    /** Server-mode toggles (persisted; see ServerSettings). */
    val serverSettings: ServerSettings = ServerSettings.DEFAULT,
    /** AVF probe one-liner for Dashboard (null until probed). */
    val avfSummary: String? = null,
    /**
     * Boot timer for the Dashboard card: live while booting,
     * final "READY in Xs (VM Xs, SSH/Docker Xs)" after, and
     * restored from prefs on launch as the last finished boot.
     */
    val bootTiming: BootTiming? = null,
    /** Stop timer, same card as boot timer. */
    val stopTiming: StopTiming? = null,
) {
    /** Any mutating container/image action or deploy running. */
    val containerActionBusy: Boolean
        get() = busyActions.keys.any {
            it.startsWith("container:") || it.startsWith("image:") ||
                it == "deploy"
        }
    val isRunning: Boolean
        get() = status == VmStatus.RUNNING || status == VmStatus.READY ||
            status == VmStatus.STARTING
}
