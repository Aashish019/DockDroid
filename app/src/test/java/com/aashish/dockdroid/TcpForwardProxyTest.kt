package com.aashish.dockdroid

import com.aashish.dockdroid.vm.PortForward
import com.aashish.dockdroid.vm.SshTunnel
import com.aashish.dockdroid.vm.TcpForwardProxies
import com.aashish.dockdroid.vm.TcpForwardProxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * App-side TCP proxy fallback (dynamic hostfwd_add failed on the
 * phone 2027-01-01 due to our QmpClient soTimeout-before-connect
 * bug, since fixed; proxy remains the fallback). The guest side is
 * faked with an echo "tunnel" so the relay logic is tested on the
 * JVM without SSH/QEMU. NOTE: this cannot catch guest sshd
 * policy — Alpine ships `AllowTcpForwarding no`, which refuses
 * real direct-tcpip channels (author review 2027-01-01). That
 * path is covered by GuestSshForwardingTest (heal command) and
 * the live test channel in DockerController.verifyProxyForwarding
 * before a forward is reported as working.
 */
class TcpForwardProxyTest {

    private fun freePort(): Int =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use {
            it.localPort
        }

    /** Echo tunnel: whatever the proxy writes comes back. */
    private fun echoTunnel(): SshTunnel {
        val toGuest = PipedOutputStream()
        val fromGuest = PipedInputStream(toGuest, 64 * 1024)
        return SshTunnel(fromGuest, toGuest) {
            toGuest.close()
            fromGuest.close()
        }
    }

    @Test
    fun `proxy relays bytes both ways on loopback`() {
        val port = freePort()
        val proxy = TcpForwardProxy(
            PortForward(port, 8081),
            connectGuest = { guestPort ->
                assertEquals(8081, guestPort)
                echoTunnel()
            },
        )
        TcpForwardProxies.start(proxy)
        try {
            assertTrue(TcpForwardProxies.isActive(port))
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 5_000
                val payload = "GET / HTTP/1.0\r\n\r\n".toByteArray()
                client.getOutputStream().write(payload)
                client.getOutputStream().flush()
                val reply = ByteArray(payload.size)
                var read = 0
                while (read < reply.size) {
                    val n = client.getInputStream()
                        .read(reply, read, reply.size - read)
                    assertTrue("echo stream closed early", n > 0)
                    read += n
                }
                assertEquals(String(payload), String(reply))
            }
        } finally {
            TcpForwardProxies.stop(port)
        }
        assertFalse(TcpForwardProxies.isActive(port))
    }

    @Test(expected = Exception::class)
    fun `proxy bind failure throws so caller can save for next start`() {
        val port = freePort()
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use {
            TcpForwardProxy(
                PortForward(port, 8081),
                connectGuest = { echoTunnel() },
            ).start()
        }
    }
}
