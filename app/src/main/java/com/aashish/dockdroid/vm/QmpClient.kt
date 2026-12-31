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
    suspend fun addHostForward(forward: PortForward) {
        interpretHostFwdAddReply(humanMonitor(hostFwdAddCommand(forward)))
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
        fun hostFwdAddCommand(forward: PortForward): String =
            "hostfwd_add net0 ${forward.protocol}:127.0.0.1:${forward.hostPort}-:${forward.guestPort}"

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
