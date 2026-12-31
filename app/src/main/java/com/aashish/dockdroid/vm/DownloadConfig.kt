package com.aashish.dockdroid.vm

/**
 * Where first-run downloads come from.
 *
 * The guest image (qcow2.xz) and UEFI firmware are NOT bundled in the APK
 * and NOT in this repo; the app downloads them on first run, verifies
 * SHA-256, and only then installs them. QEMU itself is never downloaded:
 * it ships in jniLibs/arm64-v8a as libqemu-*.so so Android extracts it to
 * nativeLibraryDir, an SELinux-executable location (see README).
 *
 * TODO(release): publish the assets (e.g. as GitHub Release assets on
 * Aashish019/DockDroid), then pin the real HTTPS URLs, SHA-256 hashes and
 * sizes below. Until then url/sha256 stay null on purpose: the setup
 * checklist shows "download not configured" instead of the app fetching
 * something unverified. Do not invent a URL or hash here.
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
     * Size after extraction in bytes (0 for files used as-is, e.g.
     * firmware). Used for the free-space check: first run needs room for
     * the download AND the extracted image at the same time.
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
        url = null, // TODO(release): pin GitHub Release asset URL
        sha256 = null, // TODO(release): pin SHA-256 of the .qcow2.xz
        expectedBytes = null, // TODO(release): pin download size
        extractedBytes = 10L * 1024 * 1024 * 1024,
    )

    /** edk2 UEFI firmware for the aarch64 virt machine. */
    val firmware = DownloadAsset(
        fileName = "QEMU_EFI.fd",
        url = null, // TODO(release): pin GitHub Release asset URL
        sha256 = null, // TODO(release): pin SHA-256 of QEMU_EFI.fd
        expectedBytes = null, // TODO(release): pin download size
        extractedBytes = 0,
    )
}
