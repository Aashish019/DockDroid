package com.aashish.dockdroid.vm

import android.util.Log
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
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

    /**
     * Run [command] over SSH with an overall [timeoutMs] budget covering
     * connect + channel + execution. Connect attempts are capped at
     * [DockerTimeouts.SSH_CONNECT_MS] inside that budget so a dead guest
     * fails fast while a slow-but-alive command gets the full budget.
     * [operation] is the human label used in the timeout message.
     *
     * If [firstCommandAllowance] is set and no user Docker command has
     * succeeded yet this boot, the budget is extended by
     * [DockerTimeouts.FIRST_COMMAND_EXTRA_MS] (first command after boot
     * measured at 127s vs ~59s cached). The allowance is consumed only
     * by a successful (exit 0) command. The readiness probe and
     * poweroff opt out: the probe must not consume it (READY requires
     * a successful probe, so counting it would disable the allowance
     * for every real command), and poweroff is not a Docker command.
     */
    suspend fun exec(
        command: String,
        timeoutMs: Int = DockerTimeouts.DEFAULT_MS,
        operation: String = "the Docker command",
        firstCommandAllowance: Boolean = true,
    ): SshResult =
        withContext(Dispatchers.IO) {
            val firstCommand =
                firstCommandAllowance && firstCommandTracker.isFirstCommand()
            val budgetMs = DockerTimeouts.budgetMs(timeoutMs, firstCommand)
            val deadline = System.currentTimeMillis() + budgetMs
            fun remainingMs(): Int =
                (deadline - System.currentTimeMillis()).coerceAtLeast(1).toInt()
            fun connectBudgetMs(): Int =
                minOf(DockerTimeouts.SSH_CONNECT_MS, remainingMs())
            val session = try {
                connect(connectBudgetMs(), budgetMs)
            } catch (e: Exception) {
                if (System.currentTimeMillis() > deadline) {
                    throw SshTimeoutException(
                        DockerTimeouts.timeoutMessage(operation, budgetMs, firstCommand)
                    )
                }
                throw e
            }
            try {
                val channel = session.openChannel("exec") as ChannelExec
                channel.setCommand(command)
                val stdout = ByteArrayOutputStream()
                val stderr = ByteArrayOutputStream()
                channel.outputStream = stdout
                channel.setErrStream(stderr)
                channel.connect(connectBudgetMs())
                while (!channel.isClosed) {
                    if (System.currentTimeMillis() > deadline) {
                        channel.disconnect()
                        throw SshTimeoutException(
                            DockerTimeouts.timeoutMessage(operation, budgetMs, firstCommand)
                        )
                    }
                    Thread.sleep(50)
                }
                val exit = channel.exitStatus
                channel.disconnect()
                val result =
                    SshResult(exit, stdout.toString("UTF-8"), stderr.toString("UTF-8"))
                // Only a successful user Docker command consumes the
                // first-command allowance; failure/timeout leaves the
                // guest cold, so the next attempt keeps the extra.
                if (firstCommandAllowance && result.ok) {
                    firstCommandTracker.markSucceeded()
                }
                result
            } finally {
                session.disconnect()
            }
        }

    private fun connect(connectTimeoutMs: Int, overallTimeoutMs: Int): Session {
        if (!paths.sshPrivateKey.exists()) {
            throw SshException(
                "SSH private key missing at ${paths.sshPrivateKey}. " +
                    "Provision a keypair first (docs/SSH.md)."
            )
        }
        val jsch = JSch()
        jsch.addIdentity(paths.sshPrivateKey.absolutePath)
        // Host keys are generated in the guest on first boot (none are
        // baked into the public image), so they change per install /
        // new image. known_hosts is therefore accept-new/update for
        // the loopback VM endpoint only — see HostKeyPolicy. JSch
        // prompts via UserInfo on new/changed keys with "ask" and
        // writes the accepted key back to the known_hosts file.
        paths.sshKnownHosts.parentFile?.mkdirs()
        jsch.setKnownHosts(paths.sshKnownHosts.absolutePath)
        val session = jsch.getSession(config.sshUser, "127.0.0.1", config.sshHostPort)
        session.userInfo = object : UserInfo {
            override fun getPassphrase(): String? = null
            override fun getPassword(): String? = null
            override fun promptPassword(message: String?): Boolean = false
            override fun promptPassphrase(message: String?): Boolean = false
            override fun promptYesNo(message: String?): Boolean {
                val decision = HostKeyPolicy.decide(
                    host = session.host,
                    port = session.port,
                    expectedSshHostPort = config.sshHostPort,
                )
                Log.w(
                    "DockDroid",
                    HostKeyPolicy.logMessage(session.host, session.port, decision),
                )
                return decision ==
                    HostKeyPolicy.Decision.ACCEPT_AND_UPDATE_KNOWN_HOSTS
            }
            override fun showMessage(message: String?) {
                Log.w("DockDroid", "SSH: $message")
            }
        }
        val props = Properties()
        props["StrictHostKeyChecking"] = "ask"
        props["PreferredAuthentications"] = "publickey"
        session.setConfig(props)
        // JSch read timeout must cover the whole slow command, not just
        // the connect attempt, or it would abort a healthy long pull.
        session.timeout = overallTimeoutMs
        session.connect(connectTimeoutMs)
        return session
    }

    /**
     * Open an interactive SSH shell channel (pty) in the guest
     * as the docker user, for the in-app Terminal tab. Same key
     * and host-key policy as every other SSH path, loopback
     * only (127.0.0.1:2222 hostfwd). Caller owns the tunnel:
     * write commands (+ "\n", or Ctrl-C byte 0x03) to
     * [SshTunnel.output], read shell output from
     * [SshTunnel.input] on a background thread, close on
     * tab dispose / VM stop. Blocking; call off main thread.
     */
    fun openShell(): SshTunnel {
        val session = connect(DockerTimeouts.SSH_CONNECT_MS, 0)
        try {
            val channel = session.openChannel("shell") as ChannelShell
            channel.setPty(true)
            channel.setPtyType("xterm")
            channel.setPtySize(120, 40, 0, 0)
            // Streams must be grabbed before connect (JSch contract).
            val input = channel.inputStream
            val output = channel.outputStream
            channel.connect(DockerTimeouts.SSH_CONNECT_MS)
            return SshTunnel(input, output) {
                try {
                    channel.disconnect()
                } finally {
                    session.disconnect()
                }
            }
        } catch (e: Exception) {
            session.disconnect()
            throw e
        }
    }

    /**
     * Heal guest DNS to the live target (app proxy 10.0.2.2 when
     * bound, else patched slirp 10.0.2.3; replaces the legacy
     * 1.1.1.1 pin and the other path), idempotently, once per boot. Returns true if
     * files were rewritten. Does not consume the first-command
     * allowance. Throws on SSH failure — callers log and continue
     * (deploy retries the heal if it has not succeeded this boot).
     * See GuestDns for the phone evidence.
     */
    suspend fun healGuestDnsIfNeeded(): Boolean {
        if (dnsHealDone.get()) return false
        val result = exec(
            GuestDns.healCommand(DnsProxyState.guestTarget()),
            timeoutMs = DockerTimeouts.DEFAULT_MS,
            operation = "guest DNS check/heal",
            firstCommandAllowance = false,
        )
        if (!result.ok) {
            throw SshException(
                "guest DNS heal failed: ${result.stderr.trim()}"
            )
        }
        dnsHealDone.set(true)
        return GuestDns.wasHealed(result.stdout)
    }

    /** True when SSH answers and Docker daemon is up inside the guest. */
    suspend fun isDockerReady(): Boolean = try {
        exec(
            "docker info --format '{{.ServerVersion}}'",
            timeoutMs = DockerTimeouts.READY_PROBE_MS,
            operation = "Docker readiness check",
            // Must not consume the first-command allowance: READY is
            // only reached after this succeeds.
            firstCommandAllowance = false,
        ).ok
    } catch (e: Exception) {
        false
    }

    suspend fun listContainers(): List<DockerContainer> {
        // One JSON object per line: {{json .}} is Docker's own format verb.
        val result = exec(
            "docker ps -a --format '{{json .}}'",
            timeoutMs = DockerTimeouts.LIST_MS,
            operation = "docker ps (list containers)",
        )
        if (!result.ok) throw SshException("docker ps failed: ${result.stderr.trim()}")
        return parseDockerPsJsonLines(result.stdout)
    }

    suspend fun startContainer(idOrName: String): SshResult =
        exec(
            "docker start ${shellQuote(validatedContainerRef(idOrName))}",
            timeoutMs = DockerTimeouts.START_MS,
            operation = "docker start $idOrName",
        )

    suspend fun stopContainer(idOrName: String): SshResult =
        exec(
            "docker stop ${shellQuote(validatedContainerRef(idOrName))}",
            timeoutMs = DockerTimeouts.STOP_MS,
            operation = "docker stop $idOrName",
        )

    suspend fun restartContainer(idOrName: String): SshResult =
        exec(
            "docker restart ${shellQuote(validatedContainerRef(idOrName))}",
            timeoutMs = DockerTimeouts.RESTART_MS,
            operation = "docker restart $idOrName",
        )

    /**
     * Delete a container (`docker rm -f`): force-removes even a
     * running container. The UI confirms first, naming the
     * container and warning when it is running. The image is NOT
     * removed (image delete is deferred — see README).
     */
    suspend fun removeContainer(idOrName: String): SshResult =
        exec(
            buildRemoveCommand(idOrName),
            timeoutMs = DockerTimeouts.REMOVE_MS,
            operation = "docker rm -f $idOrName",
        )

    /**
     * Open an SSH direct-tcpip channel to guest 127.0.0.1:[guestPort]
     * (i.e. a port published inside the guest). Used by
     * TcpForwardProxy when dynamic QMP hostfwd_add fails on the
     * phone: the app binds the phone port itself and relays each
     * connection through SSH, no QEMU reconfiguration needed.
     * Caller owns the returned tunnel and must close it.
     * Blocking; call off the main thread.
     */
    fun openDirectTcpIp(guestPort: Int): SshTunnel {
        require(guestPort in 1..65535) { "guestPort out of range: $guestPort" }
        val session = connect(DockerTimeouts.SSH_CONNECT_MS, 0)
        try {
            val channel = session.openChannel("direct-tcpip") as ChannelDirectTCPIP
            channel.setHost("127.0.0.1")
            channel.setPort(guestPort)
            channel.setOrgIPAddress("127.0.0.1")
            channel.setOrgPort(0)
            // Streams must be grabbed before connect (JSch contract).
            val input = channel.inputStream
            val output = channel.outputStream
            channel.connect(DockerTimeouts.SSH_CONNECT_MS)
            return SshTunnel(input, output) {
                try {
                    channel.disconnect()
                } finally {
                    session.disconnect()
                }
            }
        } catch (e: Exception) {
            session.disconnect()
            throw e
        }
    }

    suspend fun containerLogs(idOrName: String, tail: Int = 200): String {
        val result = exec(
            "docker logs --tail ${tail.coerceIn(1, 2000)} " +
                shellQuote(validatedContainerRef(idOrName)),
            timeoutMs = DockerTimeouts.LOGS_MS,
            operation = "docker logs $idOrName",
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
        networkMode: DockerNetworkMode = DockerNetworkMode.BRIDGE,
    ): SshResult {
        // Pulls need working DNS. The service heals on READY; if that
        // has not succeeded this boot, try again here (best-effort —
        // a heal failure must not mask the real deploy error).
        try {
            healGuestDnsIfNeeded()
        } catch (e: Exception) {
            Log.w("DockDroid", "guest DNS heal before deploy failed: ${e.message}")
        }
        return exec(
            buildDeployCommand(image, containerName, hostPort, containerPort, networkMode),
            // First pull + run of even hello-world took 97s on the
            // author's phone; bigger images need several minutes.
            timeoutMs = DockerTimeouts.DEPLOY_MS,
            operation = "deploy $image (pull + start)",
        )
    }

    /**
     * Deploy a compose file end-to-end: write the YAML to
     * ~/compose/<project>/docker-compose.yml (base64 transfer, see
     * ComposeDeploy), validate with `docker compose config -q`
     * (config errors are returned without deploying), then
     * `docker compose -p <project> up -d`. The returned result is
     * the failing step's, with stderr prefixed by the stage so the
     * UI can show exactly what went wrong.
     */
    suspend fun deployCompose(project: String, yaml: String): SshResult {
        val name = ComposeDeploy.validatedProjectName(project)
        ComposeDeploy.checkComposeYaml(yaml)?.let {
            return SshResult(1, "", it)
        }
        // Pulls need working DNS, same as deployImage.
        try {
            healGuestDnsIfNeeded()
        } catch (e: Exception) {
            Log.w("DockDroid", "guest DNS heal before compose deploy failed: ${e.message}")
        }
        val write = exec(
            ComposeDeploy.buildWriteComposeCommand(
                config.sshUser, name, ComposeDeploy.encodeYamlBase64(yaml),
            ),
            timeoutMs = DockerTimeouts.DEFAULT_MS,
            operation = "write compose file for $name",
            // A file write does not warm the container paths; keep
            // the first-command allowance for the compose up itself.
            firstCommandAllowance = false,
        )
        if (!write.ok) {
            return write.copy(
                stderr = "Could not write compose file in guest: " +
                    write.stderr.trim(),
            )
        }
        val check = exec(
            ComposeDeploy.buildComposeConfigCommand(config.sshUser, name),
            timeoutMs = DockerTimeouts.COMPOSE_CONFIG_MS,
            operation = "docker compose config ($name)",
            firstCommandAllowance = false,
        )
        if (!check.ok) {
            return check.copy(
                stderr = "Compose file is invalid (docker compose config):\n" +
                    (check.stderr + check.stdout).trim(),
            )
        }
        return exec(
            ComposeDeploy.buildComposeUpCommand(config.sshUser, name),
            timeoutMs = DockerTimeouts.COMPOSE_UP_MS,
            operation = "docker compose up $name (pull + start)",
        )
    }

    /** `docker compose -p <project> down` in ~/compose/<project>. */
    suspend fun composeDown(project: String): SshResult {
        val name = ComposeDeploy.validatedProjectName(project)
        return exec(
            ComposeDeploy.buildComposeDownCommand(config.sshUser, name),
            timeoutMs = DockerTimeouts.COMPOSE_DOWN_MS,
            operation = "docker compose down $name",
        )
    }

    /** Names of compose projects present under ~/compose in the guest. */
    suspend fun listComposeProjects(): List<String> {
        val result = exec(
            ComposeDeploy.buildListProjectsCommand(config.sshUser),
            timeoutMs = DockerTimeouts.LIST_MS,
            operation = "list compose projects",
            firstCommandAllowance = false,
        )
        if (!result.ok) {
            throw SshException(
                "Could not list compose projects: ${result.stderr.trim()}"
            )
        }
        return ComposeDeploy.parseProjectList(result.stdout)
    }

    /** Clean guest shutdown. QMP system_powerdown is tried first by the service. */
    suspend fun poweroff(): SshResult = exec(
        "sudo poweroff",
        timeoutMs = DockerTimeouts.POWEROFF_MS,
        operation = "guest poweroff",
        firstCommandAllowance = false,
    )

    companion object {
        /**
         * Shared across instances: the service (readiness polling) and
         * the ViewModel (user actions) each own a DockerController,
         * but "first command this boot" is a property of the guest,
         * not of either controller. The service resets it on VM start
         * and on cleanup after exit.
         */
        private val firstCommandTracker = FirstCommandTracker()

        /**
         * Guest DNS heal (GuestDns) runs at most once per boot,
         * shared across controller instances like the tracker above.
         * Reset with the first-command allowance on VM start/stop.
         */
        private val dnsHealDone = java.util.concurrent.atomic.AtomicBoolean(false)

        /** New boot / VM stopped: next user command is "first" again. */
        fun resetFirstCommandAllowance() {
            firstCommandTracker.reset()
            dnsHealDone.set(false)
        }

        /**
         * Build the `docker run -d` deploy command. Pure, unit-tested.
         *
         * BRIDGE (default): publish [hostPort]:[containerPort] inside the
         * guest, e.g. nginx `-p 8080:80`, reached from the phone via the
         * QEMU 8080 -> guest 8080 forward.
         * HOST: `--network=host`, no `-p` (Docker ignores/rejects port
         * publishing with host networking). The container shares the
         * guest network namespace, so it must itself listen on the guest
         * port the phone forwards to (8080) — stock nginx listens on 80,
         * so it needs a config change to `listen 8080;` in host mode.
         */
        fun buildDeployCommand(
            image: String,
            containerName: String,
            hostPort: Int? = null,
            containerPort: Int? = null,
            networkMode: DockerNetworkMode = DockerNetworkMode.BRIDGE,
        ): String {
            val safeImage = validatedImageRef(image)
            val safeName = validatedContainerRef(containerName)
            val net = when (networkMode) {
                DockerNetworkMode.BRIDGE -> {
                    if (hostPort != null && containerPort != null) {
                        require(hostPort in 1..65535 && containerPort in 1..65535) {
                            "Port out of range"
                        }
                        " -p $hostPort:$containerPort"
                    } else ""
                }
                DockerNetworkMode.HOST -> " --network=host"
            }
            return "docker run -d --name ${shellQuote(safeName)}$net ${shellQuote(safeImage)}"
        }

        private val CONTAINER_REF = Regex("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}$")
        // [registry[:port]/]repository[:tag][@sha256:digest]
        private val IMAGE_REF = Regex(
            "^([a-z0-9.-]+(:[0-9]{1,5})?/)?" +
                "[a-z0-9]+([._/-][a-z0-9]+)*" +
                "(:[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127})?" +
                "(@sha256:[a-f0-9]{64})?$"
        )

        /** `docker rm -f <ref>` command. Pure, unit-tested. */
        fun buildRemoveCommand(idOrName: String): String =
            "docker rm -f ${shellQuote(validatedContainerRef(idOrName))}"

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

/**
 * One SSH direct-tcpip tunnel to a guest port. Streams are the
 * channel's; [close] disconnects channel + session. See
 * DockerController.openDirectTcpIp / TcpForwardProxy.
 */
class SshTunnel(
    val input: java.io.InputStream,
    val output: java.io.OutputStream,
    private val onClose: () -> Unit,
) : java.io.Closeable {
    override fun close() {
        try {
            onClose()
        } catch (e: Exception) {
            // Closing a dead tunnel must never throw into the proxy.
        }
    }
}

class SshException(message: String) : Exception(message)

/** SSH/Docker command exceeded its (generous) slow-guest budget. */
class SshTimeoutException(message: String) : Exception(message)

/** Docker networking for deployed containers. See buildDeployCommand. */
enum class DockerNetworkMode { BRIDGE, HOST }
