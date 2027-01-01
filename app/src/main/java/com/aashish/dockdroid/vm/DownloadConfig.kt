package com.aashish.dockdroid.vm

/**
 * Where first-run downloads come from.
 *
 * The guest image (qcow2.xz) is NOT bundled in the APK and NOT in this
 * repo; the app downloads it on first run, verifies SHA-256, and only
 * then installs it. QEMU itself is never downloaded: it ships in
 * jniLibs/arm64-v8a as libqemu-*.so so Android extracts it to
 * nativeLibraryDir, an SELinux-executable location (see README).
 * UEFI firmware is bundled as an APK asset (see [FirmwareConfig]) —
 * proven on the author's phone: `-bios edk2-aarch64-code.fd` boots
 * Alpine — so it needs no download.
 *
 * The guest image below is pinned to the GitHub Release asset
 * guest-v1/alpine-docker-aarch64.qcow2.xz with its real SHA-256 and
 * size (image built + boot-verified 2026-12-31; see README for the
 * release upload steps — the Muse GitHub App cannot upload release
 * assets, so the author publishes that exact file under that tag).
 * Do not change the hash/size without rebuilding and re-verifying
 * the image.
 */
data class DownloadAsset(
    /** File name as published, e.g. alpine-docker-aarch64.qcow2.xz. */
    val fileName: String,
    /** HTTPS URL, or null while no release asset is published. */
    val url: String?,
    /** Expected SHA-256 (64 lowercase hex chars), pinned at release. */
    val sha256: String?,
    /** Compressed/download size in bytes, if known (progress + space). */
    val expectedBytes: Long?,
    /**
     * Size after extraction in bytes. Used for the free-space check:
     * first run needs room for the download AND the extracted image at
     * the same time.
     */
    val extractedBytes: Long = 0,
) {
    val isConfigured: Boolean
        get() = url != null && url.startsWith("https://") &&
            sha256 != null && SHA256_HEX.matches(sha256)

    companion object {
        val SHA256_HEX = Regex("[0-9a-f]{64}")
    }
}

object DownloadConfig {
    /**
     * FLIP THIS to true only AFTER the author publishes the
     * guest-v2 GitHub Release with the exact assets pinned below
     * (docs/GUEST-V2.md). Until then the pinned guest-v2 URLs
     * 404, so the app must keep downloading guest-v1. Built +
     * boot-verified in sandbox 2027-01-01; phone test pending.
     */
    const val USE_GUEST_V2 = false

    val diskImage: DownloadAsset
        get() = if (USE_GUEST_V2) diskImageV2 else diskImageV1

    /**
     * guest-v2 (2027-01-01): guest-v1 + crun default runtime,
     * daemon.json tuning, AllowTcpForwarding local baked in,
     * DNS 10.0.2.3, Limine timeout 1 s, rc_parallel (with the
     * fw_cfg wait fix), pre-pulled nginx:alpine + hello-world.
     * Larger download (278.7 MB vs 171.9 MB) trades against
     * first-deploy pull time. No private keys, no host keys,
     * no passwords (KEY-FREE-IMAGE-OK asserted at build).
     */
    val diskImageV2 = DownloadAsset(
        fileName = "alpine-docker-aarch64.qcow2.xz",
        url = "https://github.com/Aashish019/DockDroid/releases/" +
            "download/guest-v2/alpine-docker-aarch64.qcow2.xz",
        sha256 = "ae35b2b5c43007bc4df3c764728584cff094765d8a59d10394" +
            "de158941609091",
        expectedBytes = 278_741_060L,
        extractedBytes = 10L * 1024 * 1024 * 1024,
    )

    /**
     * Direct-kernel-boot assets extracted from the guest-v2
     * image ESP (/boot/vmlinuz-virt, /boot/initramfs-virt,
     * kernel 7.3.9-0-virt). Published alongside the image in
     * the guest-v2 release; downloaded only when
     * [USE_GUEST_V2] (AssetProvisioner.provisionKernelAssets).
     * Boot still defaults to edk2 until VmConfig.directKernelBoot
     * is enabled after phone measurement (docs/SPEED.md:
     * sandbox 63 s direct vs 79 s edk2 to SSH).
     */
    val kernelImage = DownloadAsset(
        fileName = "vmlinuz",
        url = "https://github.com/Aashish019/DockDroid/releases/" +
            "download/guest-v2/vmlinuz",
        sha256 = "76c75d9e2f489ff3616ab70108891d4a5966e5dd96065a4" +
            "bd17f0738c213e85a",
        expectedBytes = 11_076_096L,
    )
    val initramfsImage = DownloadAsset(
        fileName = "initramfs",
        url = "https://github.com/Aashish019/DockDroid/releases/" +
            "download/guest-v2/initramfs",
        sha256 = "1e359be3d89c5b9e7228b6e820ffc43f2b4e9b55d12bdec1" +
            "13bbd08dde229ed4",
        expectedBytes = 11_058_609L,
    )

    /**
     * Alpine aarch64 + Docker guest, reference config proven in Termux
     * 2026-12-31: Alpine 3.25.1, 2048 MB RAM, 10 GB disk, "sys" install.
     * The extracted qcow2 is a 10 GB virtual disk; its on-disk size is
     * smaller (sparse/compressed), but budget for the full 10 GB in the
     * free-space check so Docker pulls inside the guest have room.
     */
    val diskImageV1 = DownloadAsset(
        fileName = "alpine-docker-aarch64.qcow2.xz",
        // GitHub Release asset (tag guest-v1). Built 2026-12-31 from
        // Alpine 3.25.1 aarch64, provisioned per
        // scripts/provision-alpine.sh, boot-verified (SSH via fw_cfg,
        // Docker 29.10.2, container run OK). No private keys, no
        // host keys, no passwords in the image.
        url = "https://github.com/Aashish019/DockDroid/releases/" +
            "download/guest-v1/alpine-docker-aarch64.qcow2.xz",
        sha256 = "917c816aeb6f6224daab8ee982151633316902eff1fd778458" +
            "be12cc74f54c57",
        expectedBytes = 171_899_876L,
        extractedBytes = 10L * 1024 * 1024 * 1024,
    )

}

/**
 * Bundled edk2 UEFI firmware for the aarch64 virt machine.
 *
 * `edk2-aarch64-code.fd` from Termux's qemu-common package (the same
 * QEMU build bundled in jniLibs), proven on the author's phone:
 * `-bios edk2-aarch64-code.fd` boots Alpine. scripts/fetch-termux-qemu.py
 * places it at [ASSET_PATH] before assembleDebug (CI does this too);
 * the 64 MiB file is mostly padding and compresses to ~1.6 MB in the
 * APK. On first run the app installs it to files/vm/QEMU_EFI.fd,
 * verifying [SHA256] — no download needed. The binary itself is
 * git-ignored and must never be committed via snapshot push.
 */
object FirmwareConfig {
    const val ASSET_PATH = "firmware/QEMU_EFI.fd"
    const val FILE_NAME = "QEMU_EFI.fd"

    /** SHA-256 of edk2-aarch64-code.fd as fetched 2026-12-31. */
    const val SHA256 =
        "47765fe344818cbc464b1c14ae658fb4b854f5c2ceffa982411731eb4865594d"

    /** Exact size in bytes (64 MiB pflash image, mostly padding). */
    const val SIZE_BYTES = 67_108_864L
}
