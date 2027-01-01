package com.aashish.dockdroid.vm

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App-side TCP port forward: the app binds the forward's
 * bindAddress:[hostPort] (127.0.0.1, or 0.0.0.0 for a
 * LAN-opted-in server forward)
 * itself and relays each connection to a guest port through an
 * SSH direct-tcpip tunnel (DockerController.openDirectTcpIp).
 *
 * Why this exists (phone evidence 2027-01-01): dynamic QMP/HMP
 * `hostfwd_add net0 tcp:127.0.0.1:8081-:8081` while the VM was
 * READY failed with "socket not created", so a compose service
 * on guest 8081 was unreachable from the phone. Root cause was
 * our own QmpClient setting LocalSocket.soTimeout before
 * connect() (Android creates the fd in connect()), so the QMP
 * call threw before hostfwd_add was sent — not a Termux QEMU
 * failure. That is fixed and dynamic add is expected to work
 * natively now; this proxy remains as a fallback that needs
 * no QEMU cooperation at all: SSH already reaches the guest,
 * and direct-tcpip reaches any port published inside it.
 *
 * Lifecycle: started by the ViewModel only when dynamic
 * hostfwd_add fails while the VM runs. The forward is also
 * saved (PortForwardStore), so at next VM start QEMU's
 * boot-time hostfwd binds the port; the service stops all
 * proxies before launching QEMU and on cleanup after exit, so
 * the proxy and QEMU never fight over the same phone port.
 * Loopback only, like every other forward.
 */
class TcpForwardProxy(
    private val forward: PortForward,
    private val connectGuest: (guestPort: Int) -> SshTunnel,
    private val log: (String) -> Unit = {},
) {
    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tcp-forward-${forward.hostPort}").apply {
            isDaemon = true
        }
    }

    val hostPort: Int get() = forward.hostPort
    val isRunning: Boolean get() = running.get()

    /**
     * Bind [PortForward.bindAddress]:[PortForward.hostPort]
     * and start accepting.
     * Throws on bind failure (e.g. another app holds the port) —
     * caller then saves the forward for next VM start instead.
     */
    fun start() {
        check(running.compareAndSet(false, true)) {
            "proxy for ${forward.hostPort} already running"
        }
        try {
            val socket = ServerSocket(
                forward.hostPort,
                BACKLOG,
                InetAddress.getByName(forward.bindAddress),
            )
            server = socket
        } catch (e: Exception) {
            running.set(false)
            throw e
        }
        log(
            "TCP proxy listening on ${forward.bindAddress}:${forward.hostPort} -> " +
                "guest 127.0.0.1:${forward.guestPort} via SSH"
        )
        // Explicit thread (not the pool): the accept loop must be
        // running before start() returns success to the caller.
        Thread({ acceptLoop() }, "tcp-forward-accept-${forward.hostPort}")
            .apply { isDaemon = true }
            .start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            server?.close()
        } catch (e: Exception) {
            // Already closed; stopping must not throw.
        }
        server = null
        pool.shutdownNow()
    }

    private fun acceptLoop() {
        while (running.get()) {
            val client = try {
                server?.accept() ?: return
            } catch (e: Exception) {
                if (running.get()) {
                    log("TCP proxy ${forward.hostPort} accept failed: ${e.message}")
                }
                return
            }
            log(
                "TCP proxy ${forward.hostPort}: connection from " +
                    "${client.remoteSocketAddress}, relaying to guest " +
                    "${forward.guestPort}"
            )
            Thread({ handle(client) }, "tcp-forward-${forward.hostPort}")
                .apply { isDaemon = true }
                .start()
        }
    }

    private fun handle(client: Socket) {
        var tunnel: SshTunnel? = null
        try {
            tunnel = connectGuest(forward.guestPort)
            val guestToClient = pool.submit {
                pump(tunnel.input, client.getOutputStream())
                closeQuietly(client)
            }
            pump(client.getInputStream(), tunnel.output)
            closeQuietly(client)
            tunnel.close()
            guestToClient.cancel(true)
        } catch (e: Exception) {
            log(
                "TCP proxy ${forward.hostPort} -> guest " +
                    "${forward.guestPort} failed: ${e.message}"
            )
        } finally {
            tunnel?.close()
            closeQuietly(client)
        }
    }

    companion object {
        private const val BACKLOG = 16
        private const val BUFFER_BYTES = 16 * 1024

        /** Copy until EOF/error, flushing as we go. Pure I/O helper. */
        fun pump(input: InputStream, output: OutputStream) {
            val buffer = ByteArray(BUFFER_BYTES)
            try {
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    output.flush()
                }
            } catch (e: Exception) {
                // Peer went away mid-stream; the other direction's
                // pump/close unwinds the connection.
            }
        }

        private fun closeQuietly(socket: Socket) {
            try {
                socket.close()
            } catch (e: Exception) {
                // Already closed.
            }
        }
    }
}

/**
 * Registry of live [TcpForwardProxy] instances by host port.
 * The service stops all of them before QEMU launch (boot-time
 * hostfwd then owns the ports) and on cleanup after VM exit.
 */
object TcpForwardProxies {
    private val proxies = mutableMapOf<Int, TcpForwardProxy>()

    @Synchronized
    fun start(proxy: TcpForwardProxy) {
        proxies.remove(proxy.hostPort)?.stop()
        proxy.start()
        proxies[proxy.hostPort] = proxy
    }

    @Synchronized
    fun stop(hostPort: Int) {
        proxies.remove(hostPort)?.stop()
    }

    @Synchronized
    fun stopAll() {
        proxies.values.forEach { it.stop() }
        proxies.clear()
    }

    @Synchronized
    fun isActive(hostPort: Int): Boolean =
        proxies[hostPort]?.isRunning == true
}
