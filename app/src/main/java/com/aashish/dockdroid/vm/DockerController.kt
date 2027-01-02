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

    /**
     * Heal sshd AllowTcpForwarding to "local" on images built
     * before provision-alpine.sh baked it in (Alpine ships
     * "no", which refuses the app proxy's direct-tcpip
     * channels). Idempotent, once per boot; reloads sshd with
     * SIGHUP so existing sessions survive. Returns true if
     * files were rewritten. See GuestSshForwarding.
     */
    suspend fun healSshForwardingIfNeeded(): Boolean {
        if (sshForwardingHealDone.get()) return false
        val result = exec(
            GuestSshForwarding.healCommand(),
            timeoutMs = DockerTimeouts.DEFAULT_MS,
            operation = "guest SSH forwarding check/heal",
            firstCommandAllowance = false,
        )
        if (!result.ok || !GuestSshForwarding.isConfirmed(result.stdout)) {
            throw SshException(
                "guest SSH forwarding heal failed: " +
                    (result.stderr + result.stdout).trim()
            )
        }
        sshForwardingHealDone.set(true)
        return GuestSshForwarding.wasHealed(result.stdout)
    }

    /**
     * Trim GRUB menu timeout to 1 s on images built before
     * provision-alpine.sh baked it in (real-time seconds saved
     * every cold boot; 1 s not 0 keeps a recovery interrupt
     * window). Idempotent, once per boot, in-place sed only —
     * never regenerates grub.cfg. NOT_FOUND (no GRUB config,
     * e.g. direct-kernel image) is a normal outcome, not an
     * error. See GuestGrubTimeout.
     */
    suspend fun healGrubTimeoutIfNeeded(): GuestGrubTimeout.Outcome {
        if (grubTimeoutHealDone.get()) return GuestGrubTimeout.Outcome.OK
        val result = exec(
            GuestGrubTimeout.healCommand(),
            timeoutMs = DockerTimeouts.DEFAULT_MS,
            operation = "guest GRUB timeout check/heal",
            firstCommandAllowance = false,
        )
        val outcome = GuestGrubTimeout.outcome(result.stdout)
        if (!result.ok || outcome == GuestGrubTimeout.Outcome.UNKNOWN) {
            throw SshException(
                "guest GRUB timeout heal failed: " +
                    (result.stderr + result.stdout).trim()
            )
        }
        grubTimeoutHealDone.set(true)
        return outcome
    }

    /**
     * Append mitigations=off to the guest kernel cmdline
     * (Limine/GRUB) on images built before provision baked
     * it in. Idempotent, once per boot; applies from next
     * cold boot. See GuestKernelCmdline.
     */
    suspend fun healKernelCmdlineIfNeeded(
        flags: List<String> = listOf(GuestKernelCmdline.FLAG),
    ): GuestKernelCmdline.Outcome {
        if (kernelCmdlineHealDone.get()) {
            return GuestKernelCmdline.Outcome.OK
        }
        val result = exec(
            GuestKernelCmdline.healCommand(flags = flags),
            timeoutMs = DockerTimeouts.DEFAULT_MS,
            operation = "guest kernel cmdline check/heal",
            firstCommandAllowance = false,
        )
        val outcome = GuestKernelCmdline.outcome(result.stdout)
        if (!result.ok || outcome == GuestKernelCmdline.Outcome.UNKNOWN) {
            throw SshException(
                "guest kernel cmdline heal failed: " +
                    (result.stderr + result.stdout).trim()
            )
        }
        kernelCmdlineHealDone.set(true)
        return outcome
    }

    /**
     * Write tuned /etc/docker/daemon.json if absent (parallel
     * layer downloads, local log driver, live-restore).
     * Applies next boot; never restarts dockerd at READY
     * (would stop containers) and never clobbers an existing
     * file. See GuestDockerDaemon.
     */
    suspend fun healDockerDaemonIfNeeded(): GuestDockerDaemon.Outcome {
        if (dockerDaemonHealDone.get()) return GuestDockerDaemon.Outcome.EXISTS
        val result = exec(
            GuestDockerDaemon.healCommand(),
            timeoutMs = DockerTimeouts.DEFAULT_MS,
            operation = "guest Docker daemon config check/heal",
            firstCommandAllowance = false,
        )
        val outcome = GuestDockerDaemon.outcome(result.stdout)
        if (!result.ok || outcome == GuestDockerDaemon.Outcome.UNKNOWN) {
            throw SshException(
                "guest Docker daemon heal failed: " +
                    (result.stderr + result.stdout).trim()
            )
        }
        dockerDaemonHealDone.set(true)
        return outcome
    }

    /**
     * Apply guest I/O tuning (GuestTuning: mq-deadline,
     * ext4 remount, optional nobarrier/zram) once per boot.
     * Runtime-only; returns per-part summary for Logs.
     */
    suspend fun healGuestTuningIfNeeded(
        settings: ServerSettings,
    ): String {
        if (guestTuningHealDone.get()) return "already applied"
        val result = exec(
            GuestTuning.healCommand(
                ioTuning = settings.guestIoTuning,
                zramSwap = settings.zramSwap,
                ext4NoBarrier = settings.ext4NoBarrier,
            ),
            timeoutMs = DockerTimeouts.DEFAULT_MS,
            operation = "guest I/O tuning",
            firstCommandAllowance = false,
        )
        if (!result.ok ||
            GuestTuning.outcome(result.stdout) ==
            GuestTuning.Outcome.UNKNOWN
        ) {
            throw SshException(
                "guest I/O tuning failed: " +
                    (result.stderr + result.stdout).trim()
            )
        }
        guestTuningHealDone.set(true)
        return GuestTuning.summary(result.stdout)
    }

    /** OpenRC trim heal (GuestOpenRcTrim), once per boot. */
    suspend fun healOpenRcTrimIfNeeded(): GuestOpenRcTrim.Outcome {
        if (openRcTrimHealDone.get()) return GuestOpenRcTrim.Outcome.OK
        val result = exec(
            GuestOpenRcTrim.healCommand(),
            timeoutMs = DockerTimeouts.DEFAULT_MS,
            operation = "guest OpenRC trim",
            firstCommandAllowance = false,
        )
        val outcome = GuestOpenRcTrim.outcome(result.stdout)
        if (!result.ok || outcome == GuestOpenRcTrim.Outcome.UNKNOWN) {
            throw SshException(
                "guest OpenRC trim failed: " +
                    (result.stderr + result.stdout).trim()
            )
        }
        openRcTrimHealDone.set(true)
        return outcome
    }

    /** Outcome of one readiness probe (see probeDockerReady). */
    enum class ReadyProbe {
        /** SSH login worked and the Docker API answered. */
        READY,
        /** SSH login worked; dockerd socket/API not up yet. */
        SSH_OK_DOCKER_DOWN,
        /** SSH itself did not answer/authenticate yet. */
        SSH_DOWN,
    }

    /**
     * One readiness probe. Cheaper than the old
     * `docker info` every poll: the shell test fails fast
     * (no docker CLI, no daemon load) while
     * /run/docker.sock does not exist, and once it exists
     * `docker version` (one /version API call) is lighter
     * than `docker info` (full daemon state). Distinguishes
     * SSH-up/Docker-down so the service can timestamp the
     * SSH_AUTH stage inside the OpenRC->READY gap.
     */
    suspend fun probeDockerReady(
        timeoutMs: Int = DockerTimeouts.READY_PROBE_MS,
    ): ReadyProbe = try {
        val result = exec(
            READY_PROBE_COMMAND,
            timeoutMs = timeoutMs,
            operation = "Docker readiness check",
            firstCommandAllowance = false,
        )
        when {
            result.ok -> ReadyProbe.READY
            NO_DOCKER_SOCK_MARKER in result.stdout ->
                ReadyProbe.SSH_OK_DOCKER_DOWN
            // SSH exec ran and returned: login works even if
            // docker CLI/API errored (daemon still starting).
            else -> ReadyProbe.SSH_OK_DOCKER_DOWN
        }
    } catch (e: Exception) {
        ReadyProbe.SSH_DOWN
    }

    /** True when SSH answers and Docker daemon is up inside the guest. */
    suspend fun isDockerReady(
        timeoutMs: Int = DockerTimeouts.READY_PROBE_MS,
    ): Boolean = probeDockerReady(timeoutMs) == ReadyProbe.READY

    /**
     * Cheap sshd-reachability check: TCP connect to the
     * forwarded port and read the SSH banner. No auth, no
     * guest command — before sshd listens, slirp refuses
     * host-side and the guest spends nothing, unlike a full
     * SSH probe. Blocking; call off main thread.
     */
    fun sshBannerReachable(
        timeoutMs: Int = ReadyProbePolicy.BANNER_TIMEOUT_MS,
    ): Boolean = try {
        java.net.Socket().use { socket ->
            socket.connect(
                java.net.InetSocketAddress(
                    "127.0.0.1", config.sshHostPort,
                ),
                timeoutMs,
            )
            socket.soTimeout = timeoutMs
            val buf = ByteArray(64)
            val n = socket.inputStream.read(buf)
            n > 0 && String(buf, 0, n, Charsets.US_ASCII)
                .startsWith("SSH-")
        }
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
     * removed; delete it separately from the Images list
     * ([removeImage]) once no container uses it.
     */
    suspend fun removeContainer(idOrName: String): SshResult =
        exec(
            buildRemoveCommand(idOrName),
            timeoutMs = DockerTimeouts.REMOVE_MS,
            operation = "docker rm -f $idOrName",
        )

    suspend fun listImages(): List<DockerImage> {
        // Default `docker images` (no -a): tagged + dangling final
        // images, not intermediate build layers, which should not
        // be offered for deletion. One JSON object per line.
        val result = exec(
            "docker images --format '{{json .}}'",
            timeoutMs = DockerTimeouts.LIST_MS,
            operation = "docker images (list images)",
        )
        if (!result.ok) {
            throw SshException("docker images failed: ${result.stderr.trim()}")
        }
        return parseDockerImagesJsonLines(result.stdout)
    }

    /**
     * Delete an image (`docker rmi <ref>`, deliberately NO `-f`):
     * Docker refuses while any container — running or stopped —
     * uses the image, and that refusal is surfaced to the user
     * via [imageDeleteErrorMessage] instead of being forced past.
     * The UI confirms first. [ref] is a "repository:tag" for a
     * tagged image (removes that tag) or an image id for a
     * dangling one; see DockerImage.ref.
     */
    suspend fun removeImage(ref: String): SshResult =
        exec(
            buildRemoveImageCommand(ref),
            timeoutMs = DockerTimeouts.IMAGE_REMOVE_MS,
            operation = "docker rmi $ref",
        )

    /**
     * Open an SSH direct-tcpip channel to guest 127.0.0.1:[guestPort]
     * (i.e. a port published inside the guest). Used by
     * TcpForwardProxy when dynamic QMP hostfwd_add fails on the
     * phone: the app binds the phone port itself and relays each
     * connection through SSH, no QEMU reconfiguration needed.
     * Caller owns the returned tunnel and must close it (closes
     * the channel only — see shared session below).
     * Blocking; call off the main thread.
     *
     * ONE shared SSH session serves every proxy channel (author
     * review 2027-01-01): a fresh session per TCP connection is
     * slow under TCG (full handshake + auth per browser asset)
     * and a connection burst can hit sshd MaxStartups and get
     * refused. Channels multiplex over the session instead.
     * If the shared session has died (VM restart, sshd reload
     * mishap, network drop), the first channel failure drops it
     * and retries once on a fresh session. Requires guest
     * `AllowTcpForwarding local` — see GuestSshForwarding /
     * healSshForwardingIfNeeded; without it sshd refuses every
     * channel ("administratively prohibited").
     */
    fun openDirectTcpIp(guestPort: Int): SshTunnel {
        require(guestPort in 1..65535) { "guestPort out of range: $guestPort" }
        var lastError: Exception? = null
        // Two attempts: shared session, then one fresh session if
        // the shared one turned out to be dead.
        repeat(2) { attempt ->
            val session = sharedForwardSession()
            try {
                val channel =
                    session.openChannel("direct-tcpip") as ChannelDirectTCPIP
                channel.setHost("127.0.0.1")
                channel.setPort(guestPort)
                channel.setOrgIPAddress("127.0.0.1")
                channel.setOrgPort(0)
                // Streams must be grabbed before connect (JSch contract).
                val input = channel.inputStream
                val output = channel.outputStream
                channel.connect(DockerTimeouts.SSH_CONNECT_MS)
                return SshTunnel(input, output) {
                    channel.disconnect()
                }
            } catch (e: Exception) {
                lastError = e
                if (!session.isConnected) {
                    // Dead shared session: drop it so the retry
                    // (and future channels) reconnect. A live
                    // session with a refused channel (guest port
                    // closed, forwarding policy) is NOT dropped —
                    // reconnecting would not change the answer
                    // and would churn MaxStartups.
                    dropSharedForwardSession(session)
                    if (attempt == 0) return@repeat
                }
                throw e
            }
        }
        throw lastError ?: SshException("direct-tcpip to guest $guestPort failed")
    }

    /** Get-or-connect the shared proxy session. Thread-safe. */
    private fun sharedForwardSession(): Session =
        synchronized(forwardSessionLock) {
            val existing = forwardSession
            if (existing != null && existing.isConnected) {
                existing
            } else {
                existing?.disconnect()
                val fresh = connect(DockerTimeouts.SSH_CONNECT_MS, 0)
                // Keep NAT/idle state warm on a slow guest; a dead
                // session is then detected by channel failure and
                // replaced in openDirectTcpIp.
                fresh.serverAliveInterval = 30_000
                forwardSession = fresh
                fresh
            }
        }

    private fun dropSharedForwardSession(session: Session) {
        synchronized(forwardSessionLock) {
            if (forwardSession === session) forwardSession = null
        }
        try {
            session.disconnect()
        } catch (e: Exception) {
            // Already dead.
        }
    }

    /**
     * Verify the app-proxy path actually works before reporting
     * a forward as live (author review 2027-01-01: binding the
     * phone port alone is not success — with Alpine's default
     * `AllowTcpForwarding no` every relay would fail).
     *
     * Heals sshd policy first, then opens a real test
     * direct-tcpip channel. The channel to [guestPort] itself
     * is tried first; if that fails, a channel to guest sshd
     * (:22, always listening) distinguishes "forwarding works,
     * service just is not listening yet" (forward is still
     * valid — it will work when the service starts) from
     * "forwarding refused" (real failure, thrown with the heal
     * outcome). Blocking; call off the main thread.
     *
     * Returns a typed [ProxyForwardVerification]: the :22
     * fallback is [ProxyForwardVerification.TargetNotListening],
     * never reported as target test-channel success.
     */
    suspend fun verifyProxyForwarding(
        guestPort: Int,
    ): ProxyForwardVerification {
        val healed = try {
            healSshForwardingIfNeeded()
        } catch (e: Exception) {
            throw SshException(
                "SSH forwarding heal failed, app proxy cannot work: " +
                    e.message
            )
        }
        val healNote = if (healed) {
            "guest sshd AllowTcpForwarding healed to local + reloaded; "
        } else {
            "guest sshd AllowTcpForwarding local confirmed; "
        }
        return withContext(Dispatchers.IO) {
            try {
                openDirectTcpIp(guestPort).close()
                ProxyForwardVerification.TargetListening(
                    healNote +
                        "test direct-tcpip channel to guest " +
                        "$guestPort opened OK"
                )
            } catch (guestError: Exception) {
                try {
                    openDirectTcpIp(22).close()
                    ProxyForwardVerification.TargetNotListening(
                        note = healNote +
                            "forwarding verified via guest sshd " +
                            ":22; guest $guestPort not accepting " +
                            "yet (${guestError.message}) — " +
                            "nothing listening on guest port " +
                            "$guestPort yet, forward will work " +
                            "once the service starts",
                        guestPort = guestPort,
                    )
                } catch (sshdError: Exception) {
                    throw SshException(
                        healNote +
                            "but test direct-tcpip channel refused: " +
                            "guest $guestPort: ${guestError.message}; " +
                            "guest :22: ${sshdError.message}"
                    )
                }
            }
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
        const val NO_DOCKER_SOCK_MARKER = "DOCKDROID_NO_DOCKER_SOCK"

        /** Fail-fast readiness command; see probeDockerReady. */
        const val READY_PROBE_COMMAND =
            "if [ -S /run/docker.sock ]; then " +
                "docker version --format '{{.Server.Version}}'; " +
                "else echo $NO_DOCKER_SOCK_MARKER; exit 3; fi"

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

        /**
         * sshd AllowTcpForwarding heal (GuestSshForwarding),
         * once per boot, shared like the DNS heal. Reset with
         * the first-command allowance on VM start/stop — a new
         * boot may be a different (older) guest image.
         */
        private val sshForwardingHealDone =
            java.util.concurrent.atomic.AtomicBoolean(false)

        /** GRUB timeout heal (GuestGrubTimeout), once per boot. */
        private val grubTimeoutHealDone =
            java.util.concurrent.atomic.AtomicBoolean(false)

        /** daemon.json heal (GuestDockerDaemon), once per boot. */
        private val dockerDaemonHealDone =
            java.util.concurrent.atomic.AtomicBoolean(false)

        /** Kernel cmdline heal (GuestKernelCmdline), once per boot. */
        private val kernelCmdlineHealDone =
            java.util.concurrent.atomic.AtomicBoolean(false)

        /** OpenRC trim (GuestOpenRcTrim), once per boot. */
        private val openRcTrimHealDone =
            java.util.concurrent.atomic.AtomicBoolean(false)

        /** Guest I/O tuning (GuestTuning), once per boot. */
        private val guestTuningHealDone =
            java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * Shared SSH session for app-proxy direct-tcpip channels
         * (openDirectTcpIp). Shared across controller instances
         * like the trackers above: service and ViewModel must
         * not each hold a proxy session. Guarded by
         * [forwardSessionLock]; channel opens happen outside
         * the lock so connections proceed in parallel.
         */
        private val forwardSessionLock = Any()
        private var forwardSession: Session? = null

        /**
         * Drop the shared proxy session. Called when all app
         * proxies stop (VM stop / before QEMU launch) so no
         * session lingers into the next boot pointing at a dead
         * guest. Individual proxy removal keeps the session —
         * other forwards may still use it.
         */
        fun closeSharedForwardSession() {
            val session = synchronized(forwardSessionLock) {
                val current = forwardSession
                forwardSession = null
                current
            }
            try {
                session?.disconnect()
            } catch (e: Exception) {
                // Already dead.
            }
        }

        /** New boot / VM stopped: next user command is "first" again. */
        fun resetFirstCommandAllowance() {
            firstCommandTracker.reset()
            dnsHealDone.set(false)
            sshForwardingHealDone.set(false)
            grubTimeoutHealDone.set(false)
            dockerDaemonHealDone.set(false)
            kernelCmdlineHealDone.set(false)
            guestTuningHealDone.set(false)
            openRcTrimHealDone.set(false)
            closeSharedForwardSession()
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
            // Server mode: containers must come back after a
            // guest/VM restart without manual starts.
            return "docker run -d --restart unless-stopped " +
                "--name ${shellQuote(safeName)}$net " +
                shellQuote(safeImage)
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

        // Image id as printed by `docker images` (short or full,
        // optionally sha256:-prefixed), or a repository[:tag]
        // reference. Repository components may carry uppercase in
        // a local tag, so this is wider than IMAGE_REF (deploy);
        // the charset whitelist + shellQuote still rule out shell
        // injection, and the leading-alphanumeric requirement rules
        // out option injection (e.g. "-f") into `docker rmi`.
        private val IMAGE_ID_REF = Regex("^(sha256:)?[a-f0-9]{12,64}$")
        private val IMAGE_DELETE_REF = Regex(
            "^([a-zA-Z0-9.-]+(:[0-9]{1,5})?/)?" +
                "[a-zA-Z0-9]+([._/-][a-zA-Z0-9]+)*" +
                "(:[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127})?" +
                "(@sha256:[a-f0-9]{64})?$"
        )

        fun validatedImageDeleteRef(value: String): String {
            require(
                IMAGE_ID_REF.matches(value) ||
                    IMAGE_DELETE_REF.matches(value)
            ) { "Invalid image reference: $value" }
            return value
        }

        /** `docker rmi <ref>` command (no -f). Pure, unit-tested. */
        fun buildRemoveImageCommand(ref: String): String =
            "docker rmi ${shellQuote(validatedImageDeleteRef(ref))}"

        // "container abc123 is using its referenced image ..." and
        // "image is being used by [running|stopped] container abc".
        private val IN_USE_CONTAINER = Regex(
            "(?:container ([a-zA-Z0-9][a-zA-Z0-9_.-]*) is using" +
                "|being used by (?:running |stopped )?container " +
                "([a-zA-Z0-9][a-zA-Z0-9_.-]*))"
        )

        /**
         * Turn a failed `docker rmi` stderr into a clear, actionable
         * message. The common case is the image still being used by
         * a container (running or stopped): Docker's raw "conflict:
         * unable to remove repository reference ... (must force)"
         * does not say what to do, so name the blocking container
         * when Docker reports it and tell the user to delete that
         * container first. The raw Docker text is kept at the end
         * for exactness. Pure, unit-tested.
         */
        fun imageDeleteErrorMessage(ref: String, stderr: String): String {
            val raw = stderr.trim()
            val lower = raw.lowercase()
            return when {
                "no such image" in lower ->
                    "Image $ref no longer exists in the guest " +
                        "(already deleted?). Refresh the Images list.\n$raw"
                "referenced in multiple repositories" in lower ||
                    "multiple tags" in lower ->
                    "Cannot delete image $ref by id: it has multiple " +
                        "tags. Delete each tag from the Images list " +
                        "instead.\n$raw"
                "is using its referenced image" in lower ||
                    "image is being used" in lower ||
                    ("conflict" in lower && "container" in lower) -> {
                    val container = IN_USE_CONTAINER.find(raw)
                        ?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }
                        ?.takeIf { it.isNotBlank() }
                    "Cannot delete image $ref: it is in use by " +
                        (container?.let { "container $it" }
                            ?: "a container") +
                        " (a stopped container still counts). " +
                        "Delete that container first, then delete " +
                        "the image.\n$raw"
                }
                raw.isBlank() -> "Deleting image $ref failed."
                else -> "Deleting image $ref failed: $raw"
            }
        }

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

        /** Parse `docker images --format '{{json .}}'` output. Pure. */
        fun parseDockerImagesJsonLines(output: String): List<DockerImage> =
            output.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("{") }
                .map { line ->
                    val json = JSONObject(line)
                    DockerImage(
                        id = json.optString("ID"),
                        repository = json.optString("Repository"),
                        tag = json.optString("Tag"),
                        size = json.optString("Size"),
                        createdSince = json.optString("CreatedSince"),
                    )
                }
                .toList()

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
