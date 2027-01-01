package com.aashish.dockdroid.vm

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream

/**
 * First-run provisioning of the guest disk image and UEFI firmware.
 *
 * The disk image is a first-run download (see [AssetDownloader] /
 * [DownloadConfig]): HTTPS, resume, SHA-256 verification, free-space
 * check, atomic install. A bundled assets/alpine-docker-aarch64.qcow2.xz
 * is still supported for development builds. Firmware is bundled in
 * the APK as assets/firmware/QEMU_EFI.fd (edk2-aarch64-code.fd, proven
 * on the author's phone with `-bios`) and installed to
 * files/vm/QEMU_EFI.fd with SHA-256 verification — no download.
 * QEMU itself is never downloaded — it ships in jniLibs (see README).
 *
 * When nothing is configured the app says so clearly instead of
 * pretending; that is what [SetupCheck] is for.
 */
class AssetProvisioner(
    private val context: Context,
    private val paths: VmPaths,
    private val downloader: AssetDownloader = AssetDownloader(),
) {

    fun checkSetup(): SetupCheck {
        val assetPresent = try {
            context.assets.openFd(ASSET_NAME).close()
            true
        } catch (e: Exception) {
            false
        }
        // Firmware asset is compressed in the APK, so openFd() would
        // throw; list the assets/firmware directory instead.
        val firmwareAssetPresent = try {
            context.assets.list("firmware")
                ?.contains(FirmwareConfig.FILE_NAME) == true
        } catch (e: Exception) {
            false
        }
        return SetupCheck(
            qemuBinaryPresent = paths.qemuBinary.exists(),
            qemuImgPresent = paths.qemuImgBinary.exists(),
            diskImagePresent = paths.diskImage.exists() && paths.diskImage.length() > 0,
            diskImageBytes = if (paths.diskImage.exists()) paths.diskImage.length() else 0,
            bundledImageAssetPresent = assetPresent,
            sshKeyPresent = paths.sshPrivateKey.exists(),
            firmwarePresent = paths.firmware.exists() && paths.firmware.length() > 0,
            imageDownloadConfigured = DownloadConfig.diskImage.isConfigured,
            bundledFirmwareAssetPresent = firmwareAssetPresent,
        )
    }

    /**
     * Make the disk image ready: already-present wins, then a bundled
     * asset (dev builds), then the pinned first-run download.
     * [onProgress] receives 0f..1f across download + extraction.
     * [onStage] receives a short human-readable stage label.
     */
    suspend fun provisionDiskImage(
        onProgress: (Float) -> Unit,
        onStage: (String) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            if (paths.diskImage.exists() && paths.diskImage.length() > 0) {
                onProgress(1f)
                return@runCatching paths.diskImage
            }
            val bundledBytes = try {
                context.assets.openFd(ASSET_NAME).use { it.length }
            } catch (e: Exception) {
                -1L
            }
            if (bundledBytes >= 0) {
                onStage("Extracting bundled disk image…")
                checkExtractionSpace()
                context.assets.open(ASSET_NAME).use { raw ->
                    extractXz(raw, bundledBytes, onProgress)
                }
            } else if (DownloadConfig.diskImage.isConfigured) {
                val xzFile = File(paths.vmDir, DownloadConfig.diskImage.fileName)
                onStage("Downloading disk image…")
                downloader.download(DownloadConfig.diskImage, xzFile) { done, total ->
                    // Download is the first half of the progress bar,
                    // extraction the second half.
                    if (total != null && total > 0) {
                        onProgress(0.5f * (done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }.getOrThrow()
                onStage("Extracting disk image…")
                try {
                    FileInputStream(xzFile).use { raw ->
                        extractXz(raw, xzFile.length()) { p ->
                            onProgress(0.5f + 0.5f * p)
                        }
                    }
                } finally {
                    // Reclaim the compressed copy; re-provisioning can
                    // re-download (resumable, hash-verified) if needed.
                    xzFile.delete()
                }
            } else {
                throw IllegalStateException(
                    "No guest image available: no bundled asset '$ASSET_NAME' " +
                        "and the first-run download is not configured yet " +
                        "(DownloadConfig has no pinned URL/SHA-256). " +
                        "See README 'Supplying QEMU + the Alpine image'."
                )
            }
            onProgress(1f)
            // Fresh image: any snapshot in the old image is gone, so
            // its marker must not offer a resume that cannot work.
            paths.snapshotMarker.delete()
            paths.diskImage
        }
    }

    /**
     * Install the bundled UEFI firmware to files/vm/QEMU_EFI.fd.
     * The asset is edk2-aarch64-code.fd (proven on the author's phone:
     * `-bios` boots Alpine), placed in the APK by
     * scripts/fetch-termux-qemu.py. Copied to a temp file, SHA-256
     * verified against [FirmwareConfig.SHA256], then atomically
     * installed. An already-installed file is kept only if its hash
     * matches; a wrong/corrupt file is replaced, never booted.
     */
    suspend fun provisionFirmware(
        onProgress: (Float) -> Unit = {},
        onStage: (String) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            if (paths.firmware.exists() &&
                paths.firmware.length() == FirmwareConfig.SIZE_BYTES &&
                AssetDownloader.verifySha256(paths.firmware, FirmwareConfig.SHA256)
            ) {
                onProgress(1f)
                return@runCatching paths.firmware
            }
            onStage("Installing UEFI firmware…")
            val tmp = File(paths.vmDir, "QEMU_EFI.fd.tmp")
            tmp.delete()
            try {
                var copied = 0L
                context.assets.open(FirmwareConfig.ASSET_PATH).use { raw ->
                    BufferedInputStream(raw).use { input ->
                        BufferedOutputStream(FileOutputStream(tmp)).use { out ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                copied += read
                                onProgress(
                                    (copied.toFloat() / FirmwareConfig.SIZE_BYTES)
                                        .coerceIn(0f, 1f)
                                )
                            }
                        }
                    }
                }
                check(tmp.length() == FirmwareConfig.SIZE_BYTES) {
                    "Bundled firmware has wrong size: ${tmp.length()} bytes, " +
                        "expected ${FirmwareConfig.SIZE_BYTES}."
                }
                check(AssetDownloader.verifySha256(tmp, FirmwareConfig.SHA256)) {
                    "Bundled firmware SHA-256 mismatch — refusing to install " +
                        "unverified firmware. Rebuild with " +
                        "scripts/fetch-termux-qemu.py."
                }
                AssetDownloader.installAtomically(tmp, paths.firmware)
            } catch (e: Exception) {
                tmp.delete()
                if (e is java.io.FileNotFoundException) {
                    throw IllegalStateException(
                        "Bundled UEFI firmware asset " +
                            "'${FirmwareConfig.ASSET_PATH}' is missing from " +
                            "this APK. Build with " +
                            "scripts/fetch-termux-qemu.py before " +
                            "assembleDebug (CI does this). The aarch64 virt " +
                            "machine cannot boot a disk without firmware."
                    )
                }
                throw e
            }
            onProgress(1f)
            paths.firmware
        }
    }

    /**
     * Download direct-kernel-boot assets (vmlinuz + initramfs)
     * from the guest-v2 release, SHA-256 verified, to
     * VmPaths.kernel / initrd. No-op until
     * [DownloadConfig.USE_GUEST_V2] (assets not published yet).
     * Best-effort: edk2 boot works without them, so callers
     * should not fail setup if this fails.
     */
    suspend fun provisionKernelAssets(
        onStage: (String) -> Unit = {},
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (!DownloadConfig.USE_GUEST_V2) return@runCatching
            for ((asset, dest) in listOf(
                DownloadConfig.kernelImage to paths.kernel,
                DownloadConfig.initramfsImage to paths.initrd,
            )) {
                if (dest.exists() && asset.sha256 != null &&
                    AssetDownloader.verifySha256(dest, asset.sha256)
                ) continue
                onStage("Downloading ${asset.fileName}…")
                val tmp = File(paths.vmDir, asset.fileName + ".tmp")
                downloader.download(asset, tmp) { _, _ -> }.getOrThrow()
                AssetDownloader.installAtomically(tmp, dest)
            }
        }
    }

    /**
     * Extract an .qcow2.xz stream to the disk image path. Writes to a
     * temp file first so a killed extraction never leaves a half-written
     * qcow2 that QEMU would then try to boot.
     */
    private fun extractXz(
        raw: InputStream,
        totalCompressedBytes: Long,
        onProgress: (Float) -> Unit,
    ) {
        val tmp = File(paths.vmDir, "alpine.qcow2.tmp")
        tmp.delete() // leftovers from a previously killed extraction
        var consumed = 0L
        try {
            val counting = CountingInputStream(BufferedInputStream(raw)) { n ->
                consumed += n
                if (totalCompressedBytes > 0) {
                    onProgress((consumed.toFloat() / totalCompressedBytes).coerceIn(0f, 1f))
                }
            }
            XZInputStream(counting).use { xz ->
                BufferedOutputStream(FileOutputStream(tmp)).use { out ->
                    xz.copyTo(out, bufferSize = 64 * 1024)
                }
            }
            check(tmp.length() > 0) { "Extracted disk image is empty" }
            AssetDownloader.installAtomically(tmp, paths.diskImage)
        } catch (e: Exception) {
            // Never leave a partial image behind to confuse setup.
            tmp.delete()
            throw e
        }
    }

    private fun checkExtractionSpace() {
        val required = DownloadConfig.diskImage.extractedBytes +
            AssetDownloader.HEADROOM_BYTES
        val available = StatFs(paths.vmDir.absolutePath).availableBytes
        if (available < required) {
            throw IllegalStateException(
                "Not enough free space to extract the disk image: need " +
                    "${required / (1024 * 1024)} MB free, only " +
                    "${available / (1024 * 1024)} MB available."
            )
        }
    }

    private class CountingInputStream(
        private val delegate: InputStream,
        private val onRead: (Int) -> Unit,
    ) : java.io.FilterInputStream(delegate) {
        override fun read(): Int = super.read().also { if (it >= 0) onRead(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) onRead(it) }
    }

    companion object {
        const val ASSET_NAME = "alpine-docker-aarch64.qcow2.xz"
    }
}
