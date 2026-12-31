package com.aashish.dockdroid

import com.aashish.dockdroid.vm.QemuCommand
import com.aashish.dockdroid.vm.SshKeyManager
import com.aashish.dockdroid.vm.VmPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class SshKeyAndFwCfgTest {

    // RFC 8032 test vector 1 public key (32 bytes).
    private val rawKey = byteArrayOf(
        0xd7.toByte(), 0x5a, 0x98.toByte(), 0x01, 0x82.toByte(), 0xb1.toByte(),
        0x0a, 0xb7.toByte(), 0xd5.toByte(), 0x4b, 0xfe.toByte(), 0xd3.toByte(),
        0xc9.toByte(), 0x64, 0x07, 0x3a, 0x0e, 0xe1.toByte(), 0x72, 0xf3.toByte(),
        0xda.toByte(), 0xa6.toByte(), 0x23, 0x25, 0xaf.toByte(), 0x02, 0x1a,
        0x68, 0xf7.toByte(), 0x07, 0x51, 0x1a,
    )

    @Test
    fun `ed25519 blob is ssh wire format`() {
        val blob = SshKeyManager.ed25519Blob(rawKey)
        // uint32 len + "ssh-ed25519" + uint32 len + 32 key bytes.
        assertEquals(4 + 11 + 4 + 32, blob.size)
        assertEquals("ssh-ed25519", String(blob.copyOfRange(4, 15), Charsets.US_ASCII))
        assertTrue(blob.copyOfRange(19, 51).contentEquals(rawKey))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `ed25519 blob rejects wrong key length`() {
        SshKeyManager.ed25519Blob(ByteArray(31))
    }

    @Test
    fun `authorized keys encoding round trips`() {
        val blob = SshKeyManager.ed25519Blob(rawKey)
        val line = SshKeyManager.encodeAuthorizedKeys(blob, "dockdroid")
        assertTrue(line.startsWith("ssh-ed25519 "))
        assertTrue(line.endsWith(" dockdroid"))
        val decoded = Base64.getDecoder().decode(line.split(" ")[1])
        assertTrue(decoded.contentEquals(blob))
        assertTrue(SshKeyManager.isValidPublicKeyLine(line))
    }

    @Test
    fun `openssh private key encoding structure`() {
        // JSch cannot write Ed25519 private keys, so the app encodes
        // openssh-key-v1 itself. Verify the wire structure: magic,
        // none/none cipher+kdf, one key, pubkey blob, private section
        // with duplicated checkint and seed||pubkey.
        val seed = ByteArray(32) { it.toByte() }
        val pem = SshKeyManager.encodeOpenSshPrivateKey(
            seed, rawKey, "dockdroid", checkInt = 0x12345678,
        )
        assertTrue(pem.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----\n"))
        assertTrue(pem.endsWith("-----END OPENSSH PRIVATE KEY-----\n"))
        val body = Base64.getDecoder().decode(
            pem.lines().filter { it.isNotBlank() && !it.startsWith("-----") }
                .joinToString(""),
        )
        var offset = 0
        fun readUint32(): Int {
            val v = ((body[offset].toInt() and 0xff) shl 24) or
                ((body[offset + 1].toInt() and 0xff) shl 16) or
                ((body[offset + 2].toInt() and 0xff) shl 8) or
                (body[offset + 3].toInt() and 0xff)
            offset += 4
            return v
        }
        fun readString(): ByteArray {
            val len = readUint32()
            val bytes = body.copyOfRange(offset, offset + len)
            offset += len
            return bytes
        }
        assertEquals(
            "openssh-key-v1\u0000",
            String(body.copyOfRange(0, 15), Charsets.US_ASCII),
        )
        offset = 15
        assertEquals("none", String(readString(), Charsets.US_ASCII))
        assertEquals("none", String(readString(), Charsets.US_ASCII))
        assertEquals(0, readString().size)
        assertEquals(1, readUint32())
        assertTrue(readString().contentEquals(SshKeyManager.ed25519Blob(rawKey)))
        val privateSection = readString()
        assertEquals(body.size, offset)
        assertEquals(0, privateSection.size % 8)
        // checkint duplicated at the start of the private section.
        assertTrue(
            privateSection.copyOfRange(0, 4)
                .contentEquals(privateSection.copyOfRange(4, 8))
        )
        assertTrue(
            privateSection.copyOfRange(0, 4)
                .contentEquals(byteArrayOf(0x12, 0x34, 0x56, 0x78))
        )
    }

    @Test
    fun `public key line validation`() {
        assertFalse(SshKeyManager.isValidPublicKeyLine(""))
        assertFalse(SshKeyManager.isValidPublicKeyLine("ssh-rsa AAAA dockdroid"))
        assertFalse(SshKeyManager.isValidPublicKeyLine("ssh-ed25519 not!!base64"))
        assertFalse(
            SshKeyManager.isValidPublicKeyLine("ssh-ed25519 AAAA\nrm -rf /")
        )
    }

    @Test
    fun `fw cfg value escapes commas by doubling`() {
        assertEquals("a,,b,,c", QemuCommand.escapeFwCfgValue("a,b,c"))
        assertEquals("no commas", QemuCommand.escapeFwCfgValue("no commas"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `fw cfg value rejects newlines`() {
        QemuCommand.escapeFwCfgValue("ssh-ed25519 AAAA\ninjected")
    }

    @Test
    fun `fw cfg args carry pubkey under dockdroid name`() {
        val line = SshKeyManager.encodeAuthorizedKeys(
            SshKeyManager.ed25519Blob(rawKey), "dockdroid",
        )
        val args = QemuCommand.fwCfgSshPubkeyArgs(line)
        assertEquals("-fw_cfg", args[0])
        assertEquals(
            "name=opt/dockdroid/ssh_pubkey,string=$line",
            args[1],
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `fw cfg args reject invalid pubkey`() {
        QemuCommand.fwCfgSshPubkeyArgs("not a key")
    }

    @Test
    fun `command includes fw cfg and loopback 8080 forward`() {
        val tmp = File(System.getProperty("java.io.tmpdir"), "dockdroid-test")
        val paths = VmPaths(tmp, "/data/app/lib/arm64")
        val line = SshKeyManager.encodeAuthorizedKeys(
            SshKeyManager.ed25519Blob(rawKey), "dockdroid",
        )
        val cmd = QemuCommand.build(
            paths, kvmAvailable = false, sshPublicKey = line,
        )
        val joined = cmd.joinToString(" ")
        assertTrue(joined.contains("-fw_cfg name=opt/dockdroid/ssh_pubkey,string=ssh-ed25519 "))
        // Phone 8080 -> guest 8080 (nginx published with -p 8080:80),
        // loopback only; SSH 2222 -> guest 22 likewise.
        assertTrue(joined.contains("hostfwd=tcp:127.0.0.1:8080-:8080"))
        assertTrue(joined.contains("hostfwd=tcp:127.0.0.1:2222-:22"))
        // Without a key, no fw_cfg entry is emitted.
        val without = QemuCommand.build(paths, kvmAvailable = false)
        assertFalse(without.contains("-fw_cfg"))
    }
}
