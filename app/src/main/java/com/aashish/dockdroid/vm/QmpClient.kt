package com.aashish.dockdroid.vm

import android.net.LocalSocket
import android.net.LocalSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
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
class QmpClient(private val socketFile: File) {

    suspend fun execute(
        command: String,
        arguments: JSONObject? = null,
        timeoutMs: Long = TIMEOUT_MS,
    ): JSONObject =
        withContext(Dispatchers.IO) {
            withTimeout(timeoutMs) {
                LocalSocket().use { socket ->
                    // Blocking reads ignore coroutine timeouts, so the
                    // socket itself needs a read timeout too.
                    socket.soTimeout = timeoutMs.toInt()
                    try {
                        socket.connect(
                            LocalSocketAddress(
                                socketFile.absolutePath,
                                LocalSocketAddress.Namespace.FILESYSTEM,
                            )
                        )
                    } catch (e: IOException) {
                        // Distinguish "QMP socket not there (yet)" from
                        // errors after connecting: stopVm() retries the
                        // former briefly and uses a short shutdown grace
                        // only if QMP never connected at all.
                        throw QmpNotConnectedException(
                            "Could not connect to QMP socket ${socketFile.absolutePath}: ${e.message}",
                            e,
                        )
                    }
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
     * 8081 -> guest 8081 while READY failed with HMP reply
     * "socket not created", while boot-time hostfwd for
     * 2222/8080 binds fine and the same dynamic syntax succeeds
     * on desktop QEMU 8.2.2 (verified in sandbox, incl. explicit
     * guest address and remove). So the syntax is not obviously
     * wrong; the Termux QEMU 11.1.4 / Android runtime rejects
     * the dynamic socket creation for a reason we cannot see
     * from here. Trying the explicit-guest-address spelling is
     * cheap; if both fail the caller falls back to the app-side
     * TCP proxy (TcpForwardProxy) and the saved forward applies
     * at next VM start via boot-time hostfwd. Every attempt and
     * its exact reply go to [log] (Logs tab).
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

        /** savevm writes ~2 GB of RAM state; allow 10 minutes. */
        private const val SNAPSHOT_TIMEOUT_MS = 600_000L

        /**
         * HMP commands for dynamic forwards. Pure helpers, unit-tested.
         * The host side binds 127.0.0.1 explicitly — an unqualified
         * hostfwd listens on ALL interfaces and would expose the guest
         * port to the LAN. Must match the boot-time forwards in
         * [QemuCommand], or hostfwd_remove will not find the rule.
         */
        /** Guest DHCP address on the slirp network (10.0.2.15). */
        const val GUEST_ADDRESS = "10.0.2.15"

        fun hostFwdAddCommand(forward: PortForward): String =
            "hostfwd_add net0 ${forward.protocol}:127.0.0.1:${forward.hostPort}-:${forward.guestPort}"

        /**
         * Spellings tried for a dynamic add, in order: implicit
         * guest address (same as boot-time hostfwd), then explicit
         * guest 10.0.2.15. Both bind 127.0.0.1 only — a no-host-
         * address variant would listen on all interfaces and
         * expose the guest to the LAN, so it is never tried.
         * Both spellings verified against desktop QEMU 8.2.2.
         */
        fun hostFwdAddCommands(forward: PortForward): List<String> = listOf(
            hostFwdAddCommand(forward),
            "hostfwd_add net0 ${forward.protocol}:127.0.0.1:${forward.hostPort}" +
                "-$GUEST_ADDRESS:${forward.guestPort}",
        )

        fun hostFwdRemoveCommand(forward: PortForward): String =
            "hostfwd_remove net0 ${forward.protocol}:127.0.0.1:${forward.hostPort}"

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

class QmpException(message: String) : Exception(message)

/** The QMP socket could not be connected to at all (missing/refused). */
class QmpNotConnectedException(message: String, cause: Throwable? = null) :
    Exception(message, cause)
