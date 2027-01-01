package com.aashish.dockdroid.vm

import android.net.LocalSocket
import android.net.LocalSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter

/**
 * Minimal QMP (QEMU Machine Protocol) client over a Unix socket.
 *
 * Protocol recap: QEMU greets with {"QMP": {...}}, the client must send
 * {"execute":"qmp_capabilities"} before anything else, then each command
 * gets a {"return": ...} or {"error": ...} reply. Asynchronous
 * {"event": ...} messages can arrive at any time and are skipped here.
 *
 * One short-lived connection per command keeps this simple and avoids
 * half-open socket state after the VM dies. QMP is not a hot path.
 */
class QmpClient(
    private val socketFile: File,
    private val channelFactory: () -> QmpChannel = { LocalSocketQmpChannel(socketFile) },
) {

    suspend fun execute(
        command: String,
        arguments: JSONObject? = null,
        timeoutMs: Long = TIMEOUT_MS,
    ): JSONObject =
        withContext(Dispatchers.IO) {
            withTimeout(timeoutMs) {
                channelFactory().use { socket ->
                    openChannel(socket, timeoutMs.toInt(), socketFile.absolutePath)
                    val reader = BufferedReader(InputStreamReader(socket.inputStream))
                    val writer = OutputStreamWriter(socket.outputStream)

                    readMessage(reader) // greeting: {"QMP": {...}}
                    send(writer, buildExecute("qmp_capabilities"))
                    readReply(reader)

                    send(writer, buildExecute(command, arguments))
                    readReply(reader)
                }
            }
        }

    /** Ask the guest to shut down cleanly via ACPI. */
    suspend fun systemPowerdown(): JSONObject = execute("system_powerdown")

    suspend fun queryStatus(): JSONObject = execute("query-status")

    /**
     * Dynamic port forwarding without rebooting. hostfwd_add/remove are HMP
     * (human monitor) commands, reached through QMP's human-monitor-command.
     */
    /**
     * Try each hostfwd_add spelling in [hostFwdAddCommands] until
     * one succeeds. Phone evidence (2027-01-01): adding
     * 8081 -> guest 8081 while READY failed with
     * "socket not created" — but that was our bug, not QEMU's:
     * execute() set LocalSocket.soTimeout before connect(), and
     * Android only creates the fd in connect(), so the QMP call
     * itself threw before hostfwd_add was ever sent (same cause
     * broke savevm and system_powerdown). With that fixed,
     * dynamic add is expected to work natively (the syntax is
     * verified on desktop QEMU 8.2.2, incl. explicit guest
     * address and remove). Trying the explicit-guest-address
     * spelling is cheap insurance; if both fail the caller
     * falls back to the app-side TCP proxy (TcpForwardProxy)
     * and the saved forward applies at next VM start via
     * boot-time hostfwd. Every attempt and its exact reply go
     * to [log] (Logs tab).
     */
    suspend fun addHostForward(
        forward: PortForward,
        log: (String) -> Unit = {},
    ) {
        val errors = mutableListOf<String>()
        for (command in hostFwdAddCommands(forward)) {
            val reply = humanMonitor(command)
            log("QMP $command -> ${reply.trim().ifEmpty { "(empty: success)" }}")
            try {
                interpretHostFwdAddReply(reply)
                return
            } catch (e: QmpException) {
                errors += "$command: ${e.message}"
            }
        }
        throw QmpException(errors.joinToString("; "))
    }

    suspend fun removeHostForward(forward: PortForward) {
        interpretHostFwdRemoveReply(humanMonitor(hostFwdRemoveCommand(forward)))
    }

    private suspend fun humanMonitor(
        commandLine: String,
        timeoutMs: Long = TIMEOUT_MS,
    ): String {
        val reply = execute(
            "human-monitor-command",
            JSONObject().put("command-line", commandLine),
            timeoutMs = timeoutMs,
        )
        return reply.optString("return", "")
    }

    /**
     * Save an internal qcow2 snapshot (RAM + device state) of the
     * running VM. Writing ~guest-RAM state to phone storage pauses
     * the VM and can take minutes — hence the long timeout. See
     * Snapshot for risks; resume is `-loadvm` at next start.
     */
    suspend fun saveSnapshot() {
        Snapshot.interpretReply(
            humanMonitor(Snapshot.saveCommand(), SNAPSHOT_TIMEOUT_MS),
            "savevm ${Snapshot.NAME}",
        )
    }

    suspend fun deleteSnapshot() {
        Snapshot.interpretReply(
            humanMonitor(Snapshot.deleteCommand(), SNAPSHOT_TIMEOUT_MS),
            "delvm ${Snapshot.NAME}",
        )
    }

    private fun send(writer: OutputStreamWriter, message: JSONObject) {
        writer.write(message.toString())
        writer.write("\n")
        writer.flush()
    }

    private fun readMessage(reader: BufferedReader): JSONObject {
        val line = reader.readLine() ?: throw QmpException("QMP socket closed by QEMU")
        return JSONObject(line)
    }

    /** Read until a return/error reply, skipping async events. */
    private fun readReply(reader: BufferedReader): JSONObject {
        while (true) {
            val msg = readMessage(reader)
            when {
                msg.has("return") -> return msg
                msg.has("error") -> throw QmpException(
                    msg.getJSONObject("error").optString("desc", "unknown QMP error")
                )
                msg.has("event") -> continue
                else -> continue
            }
        }
    }

    companion object {
        private const val TIMEOUT_MS = 10_000L

        /**
         * Connect, THEN set the read timeout — never the reverse.
         * Android's [LocalSocket] only creates its fd inside
         * connect(); touching soTimeout (or the streams) before
         * that throws IOException("socket not created"). That bug
         * (found on the phone 2027-01-01) made every QMP call
         * fail: savevm, hostfwd_add, and system_powerdown, so
         * Stop VM killed QEMU uncleanly. Blocking reads ignore
         * coroutine timeouts, so the socket still needs its own
         * read timeout once connected.
         *
         * Any IOException during this setup (connect or timeout)
         * is wrapped in [QmpNotConnectedException]: no QMP command
         * was delivered, so stopVm() must see the never-connected
         * outcome (brief retry, short shutdown grace — see
         * ShutdownPolicy), never accepted/rejected. Errors after
         * setup keep their own type. Pure seam, unit-tested with
         * a fake channel (LocalSocket cannot run on the JVM).
         */
        fun openChannel(channel: QmpChannel, timeoutMs: Int, socketPath: String) {
            try {
                channel.connect()
                channel.setSoTimeout(timeoutMs)
            } catch (e: IOException) {
                throw QmpNotConnectedException(
                    "Could not connect to QMP socket $socketPath: ${e.message}",
                    e,
                )
            }
        }

        /** savevm writes ~2 GB of RAM state; allow 10 minutes. */
        private const val SNAPSHOT_TIMEOUT_MS = 600_000L

        /**
         * HMP commands for dynamic forwards. Pure helpers, unit-tested.
         * The host side binds the forward's explicit bindAddress
         * (127.0.0.1, or 0.0.0.0 only for a LAN-opted-in server
         * forward) — an unqualified hostfwd would also listen on
         * ALL interfaces, silently. Must match the boot-time
         * forwards in [QemuCommand], or hostfwd_remove will not
         * find the rule.
         */
        /** Guest DHCP address on the slirp network (10.0.2.15). */
        const val GUEST_ADDRESS = "10.0.2.15"

        fun hostFwdAddCommand(forward: PortForward): String =
            "hostfwd_add net0 ${forward.protocol}:${forward.bindAddress}:${forward.hostPort}-:${forward.guestPort}"

        /**
         * Spellings tried for a dynamic add, in order: implicit
         * guest address (same as boot-time hostfwd), then explicit
         * guest 10.0.2.15. Both carry the explicit bindAddress —
         * a no-host-address variant would listen on all
         * interfaces silently, so it is never tried.
         * Both spellings verified against desktop QEMU 8.2.2.
         */
        fun hostFwdAddCommands(forward: PortForward): List<String> = listOf(
            hostFwdAddCommand(forward),
            "hostfwd_add net0 ${forward.protocol}:${forward.bindAddress}:${forward.hostPort}" +
                "-$GUEST_ADDRESS:${forward.guestPort}",
        )

        fun hostFwdRemoveCommand(forward: PortForward): String =
            "hostfwd_remove net0 ${forward.protocol}:${forward.bindAddress}:${forward.hostPort}"

        /**
         * HMP has no structured errors, and add/remove report success
         * differently (verified on QEMU 8.2.2):
         *  - hostfwd_add prints NOTHING on success; any output is an error.
         *  - hostfwd_remove prints e.g.
         *    "host forwarding rule for tcp:127.0.0.1:9000 removed" on
         *    success, and an error containing "not found" when the rule
         *    does not exist.
         * Treating remove's success line as an error made every removal
         * "fail" in the UI even though QEMU had removed the rule.
         * Pure helpers, unit-tested with the real reply strings.
         */
        fun interpretHostFwdAddReply(reply: String) {
            val text = reply.trim()
            if (text.isNotEmpty()) throw QmpException(text)
        }

        fun interpretHostFwdRemoveReply(reply: String) {
            val text = reply.trim()
            // Success is exactly the "... removed" confirmation. Anything
            // else — "not found", empty, or unexpected output — is a
            // failure, so callers do not drop a forward QEMU still has.
            if (!text.endsWith("removed")) {
                throw QmpException(
                    text.ifEmpty { "hostfwd_remove returned no confirmation" }
                )
            }
        }

        /** Pure helper, unit-tested. */
        fun buildExecute(command: String, arguments: JSONObject? = null): JSONObject =
            JSONObject().apply {
                put("execute", command)
                if (arguments != null) put("arguments", arguments)
            }
    }
}

/**
 * Seam over the QMP transport so the connect-before-soTimeout
 * ordering is unit-testable on the JVM. Implementations must not
 * touch fd-backed state before [connect] returns.
 */
interface QmpChannel : Closeable {
    fun connect()
    fun setSoTimeout(timeoutMs: Int)
    val inputStream: InputStream
    val outputStream: OutputStream
}

/** [QmpChannel] over Android's Unix-domain [LocalSocket]. */
class LocalSocketQmpChannel(private val socketFile: File) : QmpChannel {
    private val socket = LocalSocket()

    override fun connect() {
        socket.connect(
            LocalSocketAddress(
                socketFile.absolutePath,
                LocalSocketAddress.Namespace.FILESYSTEM,
            )
        )
    }

    override fun setSoTimeout(timeoutMs: Int) {
        socket.soTimeout = timeoutMs
    }

    override val inputStream: InputStream get() = socket.inputStream
    override val outputStream: OutputStream get() = socket.outputStream

    override fun close() = socket.close()
}

class QmpException(message: String) : Exception(message)

/** The QMP socket could not be connected to at all (missing/refused). */
class QmpNotConnectedException(message: String, cause: Throwable? = null) :
    Exception(message, cause)
