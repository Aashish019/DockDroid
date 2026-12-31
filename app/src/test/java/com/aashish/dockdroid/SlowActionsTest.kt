package com.aashish.dockdroid

import com.aashish.dockdroid.vm.BusyAction
import com.aashish.dockdroid.vm.DockerController
import com.aashish.dockdroid.vm.DockerNetworkMode
import com.aashish.dockdroid.vm.DockerTimeouts
import com.aashish.dockdroid.vm.InFlightActions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SlowActionsTest {

    @Test
    fun `timeouts are sized for slow emulated guest`() {
        // Phone baseline: cached hello-world 50s, pull+run 97s.
        assertTrue(DockerTimeouts.LIST_MS >= 60_000)
        assertTrue(DockerTimeouts.LOGS_MS >= 60_000)
        assertTrue(DockerTimeouts.START_MS > 97_000)
        assertTrue(DockerTimeouts.STOP_MS > 97_000)
        assertTrue(DockerTimeouts.RESTART_MS > DockerTimeouts.START_MS)
        assertTrue(DockerTimeouts.DEPLOY_MS >= 300_000)
        assertTrue(DockerTimeouts.COMPOSE_UP_MS >= 300_000)
        assertTrue(DockerTimeouts.SSH_CONNECT_MS < DockerTimeouts.LIST_MS)
        assertTrue(DockerTimeouts.DEFAULT_MS > 30_000)
    }

    @Test
    fun `timeout message names operation and seconds`() {
        val msg = DockerTimeouts.timeoutMessage("docker start nginx", 180_000)
        assertTrue(msg.contains("180s"))
        assertTrue(msg.contains("docker start nginx"))
        assertTrue(msg.contains("emulation"))
    }

    @Test
    fun `in-flight guard rejects duplicates until released`() {
        val guard = InFlightActions()
        assertTrue(guard.tryAcquire("container:abc"))
        assertFalse(guard.tryAcquire("container:abc"))
        assertTrue(guard.isBusy("container:abc"))
        assertTrue(guard.anyBusyWithPrefix("container:"))
        guard.release("container:abc")
        assertFalse(guard.isBusy("container:abc"))
        assertTrue(guard.tryAcquire("container:abc"))
    }

    @Test
    fun `busy action elapsed and status text`() {
        val busy = BusyAction("container:abc", "Starting abc", startedAtMs = 1_000)
        assertEquals(42, busy.elapsedSeconds(43_000))
        assertEquals(0, busy.elapsedSeconds(500))
        assertTrue(busy.statusText(43_000).contains("42s"))
        assertTrue(busy.statusText(43_000).contains("Starting abc"))
    }

    @Test
    fun `deploy command bridge publishes ports`() {
        assertEquals(
            "docker run -d --name 'nginx' -p 8080:80 'nginx:alpine'",
            DockerController.buildDeployCommand(
                "nginx:alpine", "nginx", 8080, 80, DockerNetworkMode.BRIDGE,
            ),
        )
        assertEquals(
            "docker run -d --name 'job' 'hello-world'",
            DockerController.buildDeployCommand("hello-world", "job"),
        )
    }

    @Test
    fun `deploy command host network has no port publishing`() {
        val cmd = DockerController.buildDeployCommand(
            "nginx:alpine", "nginx", 8080, 80, DockerNetworkMode.HOST,
        )
        assertEquals(
            "docker run -d --name 'nginx' --network=host 'nginx:alpine'",
            cmd,
        )
        assertFalse(cmd.contains("-p "))
    }
}
