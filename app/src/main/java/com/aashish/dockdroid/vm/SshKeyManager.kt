package com.aashish.dockdroid.vm

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.util.Base64

/**
 * App-side SSH identity for talking to the guest.
 *
 * The public guest image contains NO SSH key — a baked-in key would let
 * anyone who downloads the image log into everyone else's VM. Instead:
 *  - the app generates an Ed25519 keypair on first run and keeps the
 *    private key in app-private storage (files/ssh/id_ed25519, 0600),
 *  - the public key is passed to QEMU on every boot via fw_cfg
 *    (`-fw_cfg name=opt/dockdroid/ssh_pubkey,string=...`, see
 *    [QemuCommand]), and
 *  - a small OpenRC service in the guest reads it from
 *    /sys/firmware/qemu_fw_cfg/... and installs it as
 *    ~docker/.ssh/authorized_keys (scripts/provision-alpine.sh).
 *
 * Key generation uses BouncyCastle's Ed25519 generator directly:
 * JSch can load/sign with Ed25519 keys (via BC on Android) but cannot
 * WRITE an Ed25519 private key (KeyPairEdDSA.getPrivateKey throws
 * UnsupportedOperationException in jsch 0.2.21), so the OpenSSH
 * private-key file is encoded here — see [encodeOpenSshPrivateKey].
 * The private key is never logged.
 */
class SshKeyManager(private val paths: VmPaths) {

    val publicKeyFile: File get() = File(paths.sshDir, "id_ed25519.pub")

    /**
     * Ensure a keypair exists, generating one if needed, and return the
     * OpenSSH authorized_keys line for the public key. Safe to call on
     * every start: existing keys are reused so the guest keeps trusting
     * the same identity across boots.
     */
    fun ensureKeyPair(): String {
        paths.sshDir.mkdirs()
        if (paths.sshPrivateKey.exists() && paths.sshPrivateKey.length() > 0) {
            restrictPermissions(paths.sshPrivateKey)
            return publicKeyLine()
        }
        val generator = Ed25519KeyPairGenerator()
        generator.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val keyPair = generator.generateKeyPair()
        val privateSeed = (keyPair.private as Ed25519PrivateKeyParameters).encoded
        val publicRaw = (keyPair.public as Ed25519PublicKeyParameters).encoded
        // Write to a temp file first so a crash mid-write never leaves a
        // truncated private key that looks "present".
        val tmp = File(paths.sshDir, "id_ed25519.tmp")
        tmp.delete()
        tmp.writeText(
            encodeOpenSshPrivateKey(
                privateSeed, publicRaw, COMMENT, SecureRandom().nextInt(),
            )
        )
        restrictPermissions(tmp)
        if (!tmp.renameTo(paths.sshPrivateKey)) {
            tmp.copyTo(paths.sshPrivateKey, overwrite = true)
            tmp.delete()
        }
        restrictPermissions(paths.sshPrivateKey)
        val line = encodeAuthorizedKeys(ed25519Blob(publicRaw), COMMENT)
        publicKeyFile.writeText(line + "\n")
        return line
    }

    /**
     * The authorized_keys line for the existing private key, deriving
     * (and caching) the .pub file if it is missing — e.g. a key placed
     * manually during development.
     */
    fun publicKeyLine(): String {
        if (publicKeyFile.exists()) {
            val line = publicKeyFile.readText().trim()
            if (isValidPublicKeyLine(line)) return line
        }
        check(paths.sshPrivateKey.exists()) {
            "SSH private key missing at ${paths.sshPrivateKey}; call ensureKeyPair() first."
        }
        val keyPair = KeyPair.load(JSch(), paths.sshPrivateKey.absolutePath)
        try {
            val line = encodeAuthorizedKeys(keyPair.publicKeyBlob, COMMENT)
            publicKeyFile.writeText(line + "\n")
            return line
        } finally {
            keyPair.dispose()
        }
    }

    private fun restrictPermissions(file: File) {
        // Owner-only, best-effort across Android filesystems. App-private
        // storage is already per-app; this is defence in depth.
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
    }

    companion object {
        const val COMMENT = "dockdroid"

        /**
         * authorized_keys line from an SSH wire-format public key blob
         * (the blob already contains the "ssh-ed25519" type string and
         * the 32-byte key, length-prefixed — see RFC 4253 §6.6).
         */
        fun encodeAuthorizedKeys(publicKeyBlob: ByteArray, comment: String): String {
            require(publicKeyBlob.isNotEmpty()) { "empty public key blob" }
            val encoded = Base64.getEncoder().encodeToString(publicKeyBlob)
            return "ssh-ed25519 $encoded $comment"
        }

        /** Build the wire-format blob for a raw 32-byte Ed25519 key. */
        fun ed25519Blob(rawPublicKey: ByteArray): ByteArray {
            require(rawPublicKey.size == 32) {
                "Ed25519 public key must be 32 bytes, got ${rawPublicKey.size}"
            }
            return ByteArrayOutputStream().apply {
                writeSshString("ssh-ed25519".toByteArray(Charsets.US_ASCII))
                writeSshString(rawPublicKey)
            }.toByteArray()
        }

        /**
         * Encode an unencrypted OpenSSH private key file
         * (openssh-key-v1 format, as written by ssh-keygen) for an
         * Ed25519 keypair. [privateSeed] and [publicRaw] are the raw
         * 32-byte values; [checkInt] is the duplicated integrity
         * check value inside the private section.
         */
        fun encodeOpenSshPrivateKey(
            privateSeed: ByteArray,
            publicRaw: ByteArray,
            comment: String,
            checkInt: Int,
        ): String {
            require(privateSeed.size == 32) { "Ed25519 seed must be 32 bytes" }
            require(publicRaw.size == 32) { "Ed25519 public key must be 32 bytes" }
            val privateSection = ByteArrayOutputStream().apply {
                writeUint32(checkInt)
                writeUint32(checkInt)
                writeSshString("ssh-ed25519".toByteArray(Charsets.US_ASCII))
                writeSshString(publicRaw)
                // OpenSSH stores seed||public as the 64-byte private key.
                writeSshString(privateSeed + publicRaw)
                writeSshString(comment.toByteArray(Charsets.UTF_8))
                var pad = 1
                while (size() % 8 != 0) write(pad++)
            }.toByteArray()
            val body = ByteArrayOutputStream().apply {
                write("openssh-key-v1\u0000".toByteArray(Charsets.US_ASCII))
                writeSshString("none".toByteArray(Charsets.US_ASCII))
                writeSshString("none".toByteArray(Charsets.US_ASCII))
                writeSshString(ByteArray(0))
                writeUint32(1)
                writeSshString(ed25519Blob(publicRaw))
                writeSshString(privateSection)
            }.toByteArray()
            val base64 = Base64.getEncoder().encodeToString(body)
            return buildString {
                append("-----BEGIN OPENSSH PRIVATE KEY-----\n")
                base64.chunked(70).forEach { append(it).append('\n') }
                append("-----END OPENSSH PRIVATE KEY-----\n")
            }
        }

        private fun ByteArrayOutputStream.writeUint32(value: Int) {
            write(value ushr 24)
            write(value ushr 16)
            write(value ushr 8)
            write(value)
        }

        private fun ByteArrayOutputStream.writeSshString(bytes: ByteArray) {
            writeUint32(bytes.size)
            write(bytes)
        }

        private val PUBLIC_KEY_LINE =
            Regex("""ssh-ed25519 [A-Za-z0-9+/=]+( [^\s]+)?""")

        fun isValidPublicKeyLine(line: String): Boolean =
            PUBLIC_KEY_LINE.matches(line.trim())
    }
}
