package com.aashish.dockdroid.vm

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * First-run provisioning: extracts the bundled, compressed Alpine+Docker
 * disk image (assets/alpine-docker-aarch64.qcow2.xz) into filesDir/vm/.
 *
 * The image is NOT in this repo (hundreds of MB, built separately — see
 * scripts/build-alpine-image.sh). When the asset is absent the app must say
 * so clearly instead of pretending; that is what [SetupCheck] is for.
 */
class AssetProvisioner(private val context: Context, private val paths: VmPaths) {

    fun checkSetup(): SetupCheck {
        val assetPresent = try {
            context.assets.openFd(ASSET_NAME).close()
            true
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
        )
    }

    /**
     * Extract the bundled image if needed. [onProgress] receives 0f..1f
     * based on compressed bytes consumed. Writes to a temp file first so a
     * killed extraction never leaves a half-written qcow2 that QEMU would
     * then try to boot.
     */
    suspend fun provisionDiskImage(onProgress: (Float) -> Unit): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (paths.diskImage.exists() && paths.diskImage.length() > 0) {
                    onProgress(1f)
                    return@runCatching paths.diskImage
                }
                val totalBytes = try {
                    context.assets.openFd(ASSET_NAME).use { it.length }
                } catch (e: Exception) {
                    throw IllegalStateException(
                        "Bundled VM image asset '$ASSET_NAME' not found. " +
                            "Build it with scripts/build-alpine-image.sh and place it in " +
                            "app/src/main/assets/ before building the APK."
                    )
                }

                val tmp = File(paths.vmDir, "alpine.qcow2.tmp")
                tmp.delete() // leftovers from a previously killed extraction
                var consumed = 0L
                try {
                context.assets.open(ASSET_NAME).use { raw ->
                    val counting = CountingInputStream(BufferedInputStream(raw)) { n ->
                        consumed += n
                        if (totalBytes > 0) {
                            onProgress((consumed.toFloat() / totalBytes).coerceIn(0f, 1f))
                        }
                    }
                    XZInputStream(counting).use { xz ->
                        BufferedOutputStream(FileOutputStream(tmp)).use { out ->
                            xz.copyTo(out, bufferSize = 64 * 1024)
                        }
                    }
                }
                check(tmp.length() > 0) { "Extracted disk image is empty" }
                if (!tmp.renameTo(paths.diskImage)) {
                    tmp.copyTo(paths.diskImage, overwrite = true)
                    tmp.delete()
                }
                } catch (e: Exception) {
                    // Never leave a partial image behind to confuse setup.
                    tmp.delete()
                    throw e
                }
                onProgress(1f)
                paths.diskImage
            }
        }

    private class CountingInputStream(
        private val delegate: java.io.InputStream,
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
