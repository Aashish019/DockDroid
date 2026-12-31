package com.aashish.dockdroid.vm

import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class DownloadException(message: String) : Exception(message)

/**
 * First-run downloader for the guest image and firmware.
 *
 * Safety rules, in order:
 *  - Only assets pinned in [DownloadConfig] (HTTPS URL + SHA-256) are
 *    fetched. Unconfigured assets fail loudly; nothing is downloaded
 *    "best effort".
 *  - Free space is checked BEFORE downloading (download remainder +
 *    extracted size + headroom) and re-checked while downloading.
 *  - Downloads land in `<name>.part` next to the destination and support
 *    resume via HTTP Range. If the server ignores Range (200 instead of
 *    206) or answers with a mismatched Content-Range, the partial file
 *    is discarded and the download restarts cleanly — never appended to.
 *  - SHA-256 is verified on the completed .part file. A mismatch deletes
 *    the partial file and fails; a corrupt/truncated image is never
 *    installed where QEMU would try to boot it.
 *  - Only after verification is .part atomically renamed to the final
 *    name (same directory, so rename is atomic on the same filesystem).
 */
class AssetDownloader(
    private val freeSpaceBytes: (File) -> Long = { dir ->
        StatFs(dir.absolutePath).availableBytes
    },
) {

    /**
     * Download [asset] to [destFile]. [onProgress] receives
     * (downloadedBytes, totalBytesOrNull). Returns the installed file.
     */
    suspend fun download(
        asset: DownloadAsset,
        destFile: File,
        onProgress: (Long, Long?) -> Unit = { _, _ -> },
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            if (!asset.isConfigured) {
                throw DownloadException(
                    "Download for ${asset.fileName} is not configured yet " +
                        "(no pinned URL/SHA-256 in DownloadConfig). " +
                        "Publish the release asset and pin it first — see README."
                )
            }
            if (destFile.exists() && destFile.length() > 0 &&
                sha256Hex(destFile) == asset.sha256
            ) {
                onProgress(destFile.length(), destFile.length())
                return@runCatching destFile
            }
            val dir = destFile.parentFile ?: File(".")
            dir.mkdirs()
            val part = partFileFor(destFile)

            // A leftover .part larger than the expected asset cannot be a
            // prefix of it; discard rather than resume from garbage.
            if (asset.expectedBytes != null && part.exists() &&
                part.length() > asset.expectedBytes
            ) {
                part.delete()
            }

            checkFreeSpace(asset, dir, alreadyDownloaded = partLength(part))

            var attempt = 0
            while (true) {
                attempt++
                val existing = partLength(part)
                val conn = openConnection(asset.url!!, existing)
                try {
                    when (val decision = decideResume(
                        existingBytes = existing,
                        statusCode = conn.responseCode,
                        contentRange = conn.getHeaderField("Content-Range"),
                    )) {
                        ResumeDecision.APPEND -> Unit
                        ResumeDecision.RESTART -> {
                            if (existing > 0 && attempt >= MAX_ATTEMPTS) {
                                throw DownloadException(
                                    "Server will not resume ${asset.fileName} " +
                                        "(HTTP ${conn.responseCode}); giving up " +
                                        "instead of appending to a partial file."
                                )
                            }
                            // Server ignored Range or range mismatch: start
                            // over. If it sent 200 with the full body we can
                            // use this very response after truncating.
                            if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                                part.delete()
                            } else {
                                part.delete()
                                continue
                            }
                        }
                        ResumeDecision.ALREADY_COMPLETE -> {
                            // 416: range beyond end — part may already be
                            // the whole file. Verification below decides.
                            break
                        }
                        ResumeDecision.FAIL -> throw DownloadException(
                            "Download of ${asset.fileName} failed: " +
                                "HTTP ${conn.responseCode} ${conn.responseMessage ?: ""}".trim()
                        )
                    }
                    val total = totalBytes(asset, conn, partLength(part))
                    streamToPart(asset, conn, part, dir, total, onProgress)
                    break
                } finally {
                    conn.disconnect()
                }
            }

            if (asset.expectedBytes != null && part.length() != asset.expectedBytes) {
                val got = part.length()
                part.delete()
                throw DownloadException(
                    "Downloaded ${asset.fileName} has wrong size: " +
                        "$got bytes, expected ${asset.expectedBytes}. Deleted."
                )
            }
            val actualSha = sha256Hex(part)
            if (actualSha != asset.sha256) {
                part.delete()
                throw DownloadException(
                    "SHA-256 mismatch for ${asset.fileName}: got $actualSha, " +
                        "expected ${asset.sha256}. Deleted; not installed."
                )
            }
            installAtomically(part, destFile)
            onProgress(destFile.length(), destFile.length())
            destFile
        }
    }

    private fun streamToPart(
        asset: DownloadAsset,
        conn: HttpURLConnection,
        part: File,
        dir: File,
        total: Long?,
        onProgress: (Long, Long?) -> Unit,
    ) {
        val append = part.exists() && part.length() > 0 &&
            conn.responseCode == HttpURLConnection.HTTP_PARTIAL
        var downloaded = if (append) part.length() else 0L
        conn.inputStream.use { input ->
            FileOutputStream(part, append).use { out ->
                val buffer = ByteArray(64 * 1024)
                var sinceSpaceCheck = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    downloaded += read
                    sinceSpaceCheck += read
                    if (sinceSpaceCheck >= SPACE_CHECK_INTERVAL_BYTES) {
                        sinceSpaceCheck = 0
                        checkFreeSpace(asset, dir, alreadyDownloaded = downloaded)
                    }
                    onProgress(downloaded, total)
                }
                out.flush()
                out.fd.sync()
            }
        }
    }

    private fun openConnection(url: String, existingBytes: Long): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 30_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        rangeHeader(existingBytes)?.let { conn.setRequestProperty("Range", it) }
        return conn
    }

    private fun totalBytes(
        asset: DownloadAsset,
        conn: HttpURLConnection,
        existingBytes: Long,
    ): Long? {
        asset.expectedBytes?.let { return it }
        parseContentRange(conn.getHeaderField("Content-Range"))?.total?.let { return it }
        val length = conn.contentLengthLong
        return if (length >= 0) existingBytes + length else null
    }

    private fun checkFreeSpace(asset: DownloadAsset, dir: File, alreadyDownloaded: Long) {
        val required = requiredFreeBytes(asset, alreadyDownloaded)
        val available = freeSpaceBytes(dir)
        if (available < required) {
            throw DownloadException(
                "Not enough free space for ${asset.fileName}: need " +
                    "${required / (1024 * 1024)} MB free (download + extracted " +
                    "image + headroom), only ${available / (1024 * 1024)} MB available."
            )
        }
    }

    private fun partLength(part: File): Long = if (part.exists()) part.length() else 0L

    enum class ResumeDecision { APPEND, RESTART, ALREADY_COMPLETE, FAIL }

    data class ContentRange(val start: Long, val end: Long, val total: Long?)

    companion object {
        /** Extra room kept free beyond download + extracted image. */
        const val HEADROOM_BYTES: Long = 256L * 1024 * 1024
        private const val SPACE_CHECK_INTERVAL_BYTES: Long = 16L * 1024 * 1024
        private const val MAX_ATTEMPTS = 3

        fun partFileFor(destFile: File): File =
            File(destFile.parentFile, destFile.name + ".part")

        /** Range header for resuming, or null for a fresh download. */
        fun rangeHeader(existingBytes: Long): String? =
            if (existingBytes > 0) "bytes=$existingBytes-" else null

        /** Parse `Content-Range: bytes <start>-<end>/<total|*>`. */
        fun parseContentRange(header: String?): ContentRange? {
            if (header == null) return null
            val match = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""")
                .matchEntire(header.trim()) ?: return null
            return ContentRange(
                start = match.groupValues[1].toLong(),
                end = match.groupValues[2].toLong(),
                total = match.groupValues[3].toLongOrNull(),
            )
        }

        /**
         * Decide what to do with an existing .part file given the
         * server's response. The dangerous case is a server ignoring
         * Range and returning 200 with the full body: appending that to
         * the partial file would silently corrupt the image, so it is
         * always RESTART (truncate), never APPEND.
         */
        fun decideResume(
            existingBytes: Long,
            statusCode: Int,
            contentRange: String?,
        ): ResumeDecision = when {
            statusCode == HttpURLConnection.HTTP_OK -> ResumeDecision.RESTART
            statusCode == HttpURLConnection.HTTP_PARTIAL -> {
                val range = parseContentRange(contentRange)
                if (existingBytes > 0 && range != null && range.start == existingBytes) {
                    ResumeDecision.APPEND
                } else {
                    ResumeDecision.RESTART
                }
            }
            // 416 Range Not Satisfiable: we asked past the end, which
            // happens when .part already holds the complete file.
            statusCode == 416 && existingBytes > 0 -> ResumeDecision.ALREADY_COMPLETE
            else -> ResumeDecision.FAIL
        }

        /**
         * Free bytes that must be available before/while downloading:
         * the not-yet-downloaded remainder, plus the extracted size
         * (both exist on disk at once during first-run extraction),
         * plus headroom. Unknown download size counts as 0 here; the
         * during-download re-checks still guard the extracted size.
         */
        fun requiredFreeBytes(asset: DownloadAsset, alreadyDownloaded: Long): Long {
            val remaining = ((asset.expectedBytes ?: 0L) - alreadyDownloaded)
                .coerceAtLeast(0L)
            return remaining + asset.extractedBytes + HEADROOM_BYTES
        }

        fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun verifySha256(file: File, expectedHex: String): Boolean =
            file.exists() && sha256Hex(file) == expectedHex.lowercase()

        /**
         * True only when the .part file may be installed: non-empty,
         * expected size (when known) and SHA-256 all match.
         */
        fun isInstallable(part: File, asset: DownloadAsset): Boolean {
            if (!part.exists() || part.length() == 0L) return false
            if (asset.expectedBytes != null && part.length() != asset.expectedBytes) {
                return false
            }
            val sha = asset.sha256 ?: return false
            return verifySha256(part, sha)
        }

        /** Atomic same-directory rename; falls back to copy+delete. */
        fun installAtomically(part: File, destFile: File) {
            destFile.parentFile?.mkdirs()
            if (destFile.exists()) destFile.delete()
            if (!part.renameTo(destFile)) {
                part.copyTo(destFile, overwrite = true)
                part.delete()
            }
        }
    }
}
