package com.aashish.dockdroid.vm

import android.net.LocalSocket
import android.net.LocalSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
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

    suspend fun execute(command: String, arguments: JSONObject? = null): JSONObject =
        withContext(Dispatchers.IO) {
            withTimeout(TIMEOUT_MS) {
                LocalSocket().use { socket ->
                    // Blocking reads ignore coroutine timeouts, so the
                    // socket itself needs a read timeout too.
                    socket.soTimeout = TIMEOUT_MS.toInt()
                    socket.connect(
                        LocalSocketAddress(
                            socketFile.absolutePath,
                            LocalSocketAddress.Namespace.FILESYSTEM,
                        )
                    )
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
    suspend fun addHostForward(forward: PortForward): String {
        val hmp = "hostfwd_add net0 ${forward.protocol}::${forward.hostPort}-:${forward.guestPort}"
        return humanMonitor(hmp)
    }

    suspend fun removeHostForward(forward: PortForward): String {
        val hmp = "hostfwd_remove net0 ${forward.protocol}::${forward.hostPort}"
        return humanMonitor(hmp)
    }

    private suspend fun humanMonitor(commandLine: String): String {
        val reply = execute(
            "human-monitor-command",
            JSONObject().put("command-line", commandLine),
        )
        return reply.optString("return", "")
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

        /** Pure helper, unit-tested. */
        fun buildExecute(command: String, arguments: JSONObject? = null): JSONObject =
            JSONObject().apply {
                put("execute", command)
                if (arguments != null) put("arguments", arguments)
            }
    }
}

class QmpException(message: String) : Exception(message)
