package com.aashish.dockdroid.vm

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App-side DNS proxy for the guest — the working DNS path when
 * slirp's own forwarder cannot work.
 *
 * Root cause (verified 2026-12-31 from the bundled binaries):
 * Termux's libslirp is patched to read its upstream resolvers from
 * /data/data/com.termux/files/usr/etc/resolv.conf (that exact string
 * is in libslirp.so, once; libgio-2.0.so has it too). Inside
 * DockDroid that path is another app's private data — unreadable —
 * so slirp's 10.0.2.3 forwarder has NO upstream and every lookup
 * times out, even though the same VM pulled fine in Termux where
 * the file exists. Direct guest UDP to 1.1.1.1 also timed out on
 * the author's network. Two fixes are layered:
 *
 *  1. scripts/fetch-termux-qemu.py patches that string in
 *     libslirp/libgio to /data/data/com.aashish.dockdroid/r.conf
 *     (shorter, NUL-padded in place) and the app writes the phone's
 *     system DNS servers there before launching QEMU, so slirp's
 *     10.0.2.3 forwarder works again. See GuestDns.resolvConfContent.
 *  2. This proxy: the app listens on 127.0.0.1:53 (UDP+TCP). The
 *     guest reaches it as 10.0.2.2 (slirp gateway = host loopback)
 *     and queries are forwarded to the phone's system DNS servers,
 *     with TCP retry on truncation/timeout. Android may refuse
 *     binding port 53 (privileged port; vendor-dependent) — bind
 *     failure is logged and the guest is healed to 10.0.2.3
 *     (patched slirp) instead. The proxy also listens on TCP 5353,
 *     reached from the guest via QEMU guestfwd
 *     (10.0.2.100:53 -> 127.0.0.1:5353) as a DNS-over-TCP fallback
 *     for resolvers that support `options use-vc` (Go/Docker
 *     daemon; musl support is doubtful — see docs/MEASUREMENTS.md).
 *
 * No external dependencies; packet handling is pure and unit-tested.
 */
object DnsPacket {
    const val HEADER_BYTES = 12
    const val MAX_UDP_BYTES = 4096

    data class Header(
        val id: Int,
        val isResponse: Boolean,
        val truncated: Boolean,
        val questionCount: Int,
    )

    fun parseHeader(packet: ByteArray, length: Int = packet.size): Header? {
        if (length < HEADER_BYTES || length > packet.size) return null
        val flags = u16(packet, 2)
        return Header(
            id = u16(packet, 0),
            isResponse = flags and 0x8000 != 0,
            truncated = flags and 0x0200 != 0,
            questionCount = u16(packet, 4),
        )
    }

    /** A forwardable query: header + at least one question, not a response. */
    fun isQuery(packet: ByteArray, length: Int = packet.size): Boolean {
        val header = parseHeader(packet, length) ?: return false
        return !header.isResponse && header.questionCount >= 1 &&
            questionEnd(packet, length) != null
    }

    /**
     * Offset just past the first question (name + qtype + qclass),
     * or null if malformed. Handles label compression pointers even
     * though queries should not contain them.
     */
    fun questionEnd(packet: ByteArray, length: Int = packet.size): Int? {
        var pos = HEADER_BYTES
        while (true) {
            if (pos >= length) return null
            val len = packet[pos].toInt() and 0xFF
            when {
                len == 0 -> {
                    pos += 1
                    break
                }
                len and 0xC0 == 0xC0 -> {
                    if (pos + 2 > length) return null
                    pos += 2
                    break
                }
                len and 0xC0 != 0 -> return null
                else -> pos += 1 + len
            }
            if (pos > length) return null
        }
        return if (pos + 4 <= length) pos + 4 else null
    }

    /** First question's dotted name, for logging; null if malformed. */
    fun questionName(packet: ByteArray, length: Int = packet.size): String? {
        if (questionEnd(packet, length) == null) return null
        val labels = mutableListOf<String>()
        var pos = HEADER_BYTES
        while (pos < length) {
            val len = packet[pos].toInt() and 0xFF
            if (len == 0) break
            if (len and 0xC0 != 0) break // pointer: stop, name is partial
            if (pos + 1 + len > length) return null
            labels += String(packet, pos + 1, len, Charsets.US_ASCII)
            pos += 1 + len
        }
        return labels.joinToString(".").ifEmpty { "." }
    }

    /**
     * SERVFAIL response echoing the query's id + question, so a
     * guest resolver fails fast instead of timing out when every
     * upstream is unreachable.
     */
    fun servfail(query: ByteArray, length: Int = query.size): ByteArray? {
        val header = parseHeader(query, length) ?: return null
        val qEnd = questionEnd(query, length) ?: return null
        val out = ByteArray(qEnd)
        query.copyInto(out, 0, 0, qEnd)
        // QR=1, opcode copied, RA=1, RCODE=2 (SERVFAIL); counts:
        // QD copied, AN/NS/AR zeroed (question-only packet).
        val flags = 0x8000 or (u16(query, 2) and 0x7900) or 0x0080 or 2
        putU16(out, 2, flags)
        putU16(out, 6, 0)
        putU16(out, 8, 0)
        putU16(out, 10, 0)
        check(header.id == u16(out, 0))
        return out
    }

    private fun u16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun putU16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v shr 8).toByte()
        b[off + 1] = v.toByte()
    }
}

/** Shared proxy state: which guest nameserver target is live. */
object DnsProxyState {
    @Volatile var udp53Bound: Boolean = false
    @Volatile var tcp53Bound: Boolean = false
    @Volatile var tcp5353Bound: Boolean = false
    @Volatile var upstreams: List<String> = emptyList()

    /**
     * Guest nameserver to heal to: the app proxy (10.0.2.2) when it
     * bound UDP 53, else patched slirp forwarder (10.0.2.3).
     */
    fun guestTarget(): String =
        if (udp53Bound) GuestDns.PROXY_DNS else GuestDns.SLIRP_DNS

    fun reset() {
        udp53Bound = false
        tcp53Bound = false
        tcp5353Bound = false
        upstreams = emptyList()
    }
}

/**
 * Blocking-socket DNS proxy. Start/stop from the VM service;
 * [log] receives human-readable lines for the Logs tab.
 */
class DnsProxyServer(
    private val upstreams: () -> List<InetAddress>,
    private val log: (String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "dockdroid-dns").apply { isDaemon = true }
    }
    private var udpSocket: DatagramSocket? = null
    private var tcp53Socket: ServerSocket? = null
    private var tcp5353Socket: ServerSocket? = null

    /**
     * Bind listeners. Returns a summary line for the log. UDP/TCP 53
     * may be refused (privileged port); TCP 5353 (guestfwd fallback)
     * is unprivileged and expected to bind — QEMU guestfwd connects
     * to it at startup and QEMU fails to start if refused, so the
     * service must start this proxy BEFORE launching QEMU.
     */
    fun start(): String {
        if (!running.compareAndSet(false, true)) return "DNS proxy already running"
        DnsProxyState.upstreams = upstreams().map { it.hostAddress ?: it.toString() }
        udpSocket = tryBindUdp(53).also { DnsProxyState.udp53Bound = it != null }
        tcp53Socket = tryBindTcp(53).also { DnsProxyState.tcp53Bound = it != null }
        tcp5353Socket = tryBindTcp(GUESTFWD_TCP_PORT)
            .also { DnsProxyState.tcp5353Bound = it != null }
        udpSocket?.let { sock -> pool.execute { udpLoop(sock) } }
        tcp53Socket?.let { sock -> pool.execute { tcpLoop(sock) } }
        tcp5353Socket?.let { sock -> pool.execute { tcpLoop(sock) } }
        return "DNS proxy: UDP53=${DnsProxyState.udp53Bound} " +
            "TCP53=${DnsProxyState.tcp53Bound} " +
            "TCP$GUESTFWD_TCP_PORT=${DnsProxyState.tcp5353Bound} " +
            "upstreams=${DnsProxyState.upstreams} " +
            "guest nameserver=${DnsProxyState.guestTarget()}"
    }

    fun stop() {
        running.set(false)
        listOf(udpSocket, tcp53Socket, tcp5353Socket).forEach {
            try {
                when (it) {
                    is DatagramSocket -> it.close()
                    is ServerSocket -> it.close()
                }
            } catch (e: Exception) {
                // Already closed.
            }
        }
        udpSocket = null
        tcp53Socket = null
        tcp5353Socket = null
        DnsProxyState.reset()
    }

    private fun tryBindUdp(port: Int): DatagramSocket? = try {
        DatagramSocket(port, InetAddress.getByName("127.0.0.1"))
    } catch (e: Exception) {
        log("DNS proxy: cannot bind UDP 127.0.0.1:$port (${e.message}); " +
            "guest will use patched slirp DNS ${GuestDns.SLIRP_DNS}")
        null
    }

    private fun tryBindTcp(port: Int): ServerSocket? = try {
        ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
    } catch (e: Exception) {
        log("DNS proxy: cannot bind TCP 127.0.0.1:$port (${e.message})")
        null
    }

    private fun udpLoop(socket: DatagramSocket) {
        val buffer = ByteArray(DnsPacket.MAX_UDP_BYTES)
        while (running.get()) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (e: Exception) {
                if (running.get()) log("DNS proxy UDP receive failed: ${e.message}")
                return
            }
            val query = packet.data.copyOf(packet.length)
            val client = packet.address
            val clientPort = packet.port
            pool.execute {
                val response = forward(query) ?: DnsPacket.servfail(query)
                if (response != null) {
                    try {
                        socket.send(
                            DatagramPacket(response, response.size, client, clientPort)
                        )
                    } catch (e: Exception) {
                        log("DNS proxy UDP reply failed: ${e.message}")
                    }
                }
            }
        }
    }

    private fun tcpLoop(server: ServerSocket) {
        while (running.get()) {
            val client = try {
                server.accept()
            } catch (e: Exception) {
                if (running.get()) log("DNS proxy TCP accept failed: ${e.message}")
                return
            }
            pool.execute { handleTcpClient(client) }
        }
    }

    private fun handleTcpClient(client: Socket) {
        client.use { sock ->
            sock.soTimeout = UPSTREAM_TIMEOUT_MS
            val input = DataInputStream(sock.getInputStream())
            val output = DataOutputStream(sock.getOutputStream())
            while (running.get()) {
                val len = try {
                    input.readUnsignedShort()
                } catch (e: Exception) {
                    return // client closed / idle timeout
                }
                if (len <= 0 || len > 65535) return
                val query = ByteArray(len)
                try {
                    input.readFully(query)
                } catch (e: Exception) {
                    return
                }
                val response = forward(query) ?: DnsPacket.servfail(query)
                    ?: return
                output.writeShort(response.size)
                output.write(response)
                output.flush()
            }
        }
    }

    /**
     * Forward one query to the phone's system DNS servers: UDP
     * first, TCP retry when the UDP answer is truncated or times
     * out. Returns null when every upstream fails.
     */
    fun forward(query: ByteArray): ByteArray? {
        if (!DnsPacket.isQuery(query)) return null
        val servers = upstreams().ifEmpty {
            listOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("8.8.8.8"))
        }
        for (server in servers) {
            val udp = forwardUdp(query, server)
            if (udp != null && DnsPacket.parseHeader(udp)?.truncated != true) {
                return udp
            }
            val tcp = forwardTcp(query, server)
            if (tcp != null) return tcp
            if (udp != null) return udp // truncated beats nothing
        }
        log(
            "DNS proxy: all upstreams failed for " +
                "${DnsPacket.questionName(query) ?: "?"}"
        )
        return null
    }

    private fun forwardUdp(query: ByteArray, server: InetAddress): ByteArray? {
        return try {
            DatagramSocket().use { sock ->
                sock.soTimeout = UPSTREAM_TIMEOUT_MS
                sock.connect(server, 53)
                sock.send(DatagramPacket(query, query.size, server, 53))
                val buffer = ByteArray(DnsPacket.MAX_UDP_BYTES)
                val reply = DatagramPacket(buffer, buffer.size)
                sock.receive(reply)
                val bytes = reply.data.copyOf(reply.length)
                // Only accept a response echoing our transaction id.
                if (DnsPacket.parseHeader(bytes)?.id ==
                    DnsPacket.parseHeader(query)?.id
                ) bytes else null
            }
        } catch (e: SocketTimeoutException) {
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun forwardTcp(query: ByteArray, server: InetAddress): ByteArray? {
        return try {
            Socket().use { sock ->
                sock.connect(
                    java.net.InetSocketAddress(server, 53), UPSTREAM_TIMEOUT_MS
                )
                sock.soTimeout = UPSTREAM_TIMEOUT_MS
                val output = DataOutputStream(sock.getOutputStream())
                output.writeShort(query.size)
                output.write(query)
                output.flush()
                val input = DataInputStream(sock.getInputStream())
                val len = input.readUnsignedShort()
                if (len <= 0) return null
                val bytes = ByteArray(len)
                input.readFully(bytes)
                bytes
            }
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        /** Host TCP port QEMU guestfwd (10.0.2.100:53) connects to. */
        const val GUESTFWD_TCP_PORT = 5353
        const val UPSTREAM_TIMEOUT_MS = 4_000
    }
}
