package com.aashish.dockdroid.vm

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Properties

data class SshResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val ok: Boolean get() = exitCode == 0
}

/**
 * Talks to the Alpine guest over SSH (127.0.0.1:2222, forwarded to guest :22)
 * and runs Docker commands there. The UI never builds raw shell strings from
 * user input: container ids / image names are validated, then shell-quoted.
 *
 * Auth is key-based only. There is deliberately NO hardcoded password.
 * See docs/SSH.md for how the keypair is provisioned into the guest image.
 */
class DockerController(
    private val paths: VmPaths,
    private val config: VmConfig = VmConfig.DEFAULT,
) {

    suspend fun exec(command: String, timeoutMs: Int = DEFAULT_TIMEOUT_MS): SshResult =
        withContext(Dispatchers.IO) {
            val session = connect(timeoutMs)
            try {
                val channel = session.openChannel("exec") as ChannelExec
                channel.setCommand(command)
                val stdout = ByteArrayOutputStream()
                val stderr = ByteArrayOutputStream()
                channel.outputStream = stdout
                channel.setErrStream(stderr)
                channel.connect(timeoutMs)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (!channel.isClosed) {
                    if (System.currentTimeMillis() > deadline) {
                        channel.disconnect()
                        throw SshException("Timed out after ${timeoutMs}ms: $command")
                    }
                    Thread.sleep(50)
                }
                val exit = channel.exitStatus
                channel.disconnect()
                SshResult(exit, stdout.toString("UTF-8"), stderr.toString("UTF-8"))
            } finally {
                session.disconnect()
            }
        }

    private fun connect(timeoutMs: Int): Session {
        if (!paths.sshPrivateKey.exists()) {
            throw SshException(
                "SSH private key missing at ${paths.sshPrivateKey}. " +
                    "Provision a keypair first (docs/SSH.md)."
            )
        }
        val jsch = JSch()
        jsch.addIdentity(paths.sshPrivateKey.absolutePath)
        val session = jsch.getSession(config.sshUser, "127.0.0.1", config.sshHostPort)
        val props = Properties()
        if (paths.sshKnownHosts.exists()) {
            // Pinned host key from first boot: verify strictly.
            jsch.setKnownHosts(paths.sshKnownHosts.absolutePath)
            props["StrictHostKeyChecking"] = "yes"
        } else {
            // Trust-on-first-use. Acceptable only because this is a loopback
            // connection to our own VM; the guest host key should be baked
            // into the image and pinned here. See docs/SSH.md.
            props["StrictHostKeyChecking"] = "no"
        }
        props["PreferredAuthentications"] = "publickey"
        session.setConfig(props)
        session.connect(timeoutMs)
        return session
    }

    /** True when SSH answers and Docker daemon is up inside the guest. */
    suspend fun isDockerReady(): Boolean = try {
        exec("docker info --format '{{.ServerVersion}}'", timeoutMs = 15_000).ok
    } catch (e: Exception) {
        false
    }

    suspend fun listContainers(): List<DockerContainer> {
        // One JSON object per line: {{json .}} is Docker's own format verb.
        val result = exec("docker ps -a --format '{{json .}}'")
        if (!result.ok) throw SshException("docker ps failed: ${result.stderr.trim()}")
        return parseDockerPsJsonLines(result.stdout)
    }

    suspend fun startContainer(idOrName: String): SshResult =
        exec("docker start ${shellQuote(validatedContainerRef(idOrName))}")

    suspend fun stopContainer(idOrName: String): SshResult =
        exec("docker stop ${shellQuote(validatedContainerRef(idOrName))}", timeoutMs = 60_000)

    suspend fun restartContainer(idOrName: String): SshResult =
        exec("docker restart ${shellQuote(validatedContainerRef(idOrName))}", timeoutMs = 60_000)

    suspend fun containerLogs(idOrName: String, tail: Int = 200): String {
        val result = exec(
            "docker logs --tail ${tail.coerceIn(1, 2000)} " +
                shellQuote(validatedContainerRef(idOrName))
        )
        // docker logs writes container stderr to our stderr; show both.
        return (result.stdout + result.stderr).trim()
    }

    /**
     * Deploy an image as a detached container. [hostPort]:[containerPort]
     * is published inside the guest; use the Ports tab to forward that guest
     * port to the phone if you want to open it in a browser.
     */
    suspend fun deployImage(
        image: String,
        containerName: String,
        hostPort: Int? = null,
        containerPort: Int? = null,
    ): SshResult {
        val safeImage = validatedImageRef(image)
        val safeName = validatedContainerRef(containerName)
        val publish = if (hostPort != null && containerPort != null) {
            require(hostPort in 1..65535 && containerPort in 1..65535) { "Port out of range" }
            " -p $hostPort:$containerPort"
        } else ""
        return exec(
            "docker run -d --name ${shellQuote(safeName)}$publish ${shellQuote(safeImage)}",
            timeoutMs = 300_000, // first pull over emulated networking is slow
        )
    }

    suspend fun composeUp(projectDir: String = "/home/${config.sshUser}/compose"): SshResult =
        exec(
            "cd ${shellQuote(projectDir)} && docker compose up -d",
            timeoutMs = 300_000,
        )

    /** Clean guest shutdown. QMP system_powerdown is tried first by the service. */
    suspend fun poweroff(): SshResult = exec("sudo poweroff", timeoutMs = 15_000)

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 30_000

        private val CONTAINER_REF = Regex("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}$")
        // [registry[:port]/]repository[:tag][@sha256:digest]
        private val IMAGE_REF = Regex(
            "^([a-z0-9.-]+(:[0-9]{1,5})?/)?" +
                "[a-z0-9]+([._/-][a-z0-9]+)*" +
                "(:[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127})?" +
                "(@sha256:[a-f0-9]{64})?$"
        )

        fun validatedContainerRef(value: String): String {
            require(CONTAINER_REF.matches(value)) { "Invalid container name/id: $value" }
            return value
        }

        fun validatedImageRef(value: String): String {
            require(IMAGE_REF.matches(value)) { "Invalid image reference: $value" }
            return value
        }

        /** POSIX single-quote escaping. Pure, unit-tested. */
        fun shellQuote(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"

        /** Parse `docker ps --format '{{json .}}'` output. Pure, unit-tested. */
        fun parseDockerPsJsonLines(output: String): List<DockerContainer> =
            output.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("{") }
                .map { line ->
                    val json = JSONObject(line)
                    DockerContainer(
                        id = json.optString("ID"),
                        name = json.optString("Names").removePrefix("/"),
                        image = json.optString("Image"),
                        state = json.optString("State"),
                        status = json.optString("Status"),
                        ports = json.optString("Ports"),
                    )
                }
                .toList()
    }
}

class SshException(message: String) : Exception(message)
