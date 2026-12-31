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
     * Alpine aarch64 + Docker guest, reference config proven in Termux
     * 2026-12-31: Alpine 3.25.1, 2048 MB RAM, 10 GB disk, "sys" install.
     * The extracted qcow2 is a 10 GB virtual disk; its on-disk size is
     * smaller (sparse/compressed), but budget for the full 10 GB in the
     * free-space check so Docker pulls inside the guest have room.
     */
    val diskImage = DownloadAsset(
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
