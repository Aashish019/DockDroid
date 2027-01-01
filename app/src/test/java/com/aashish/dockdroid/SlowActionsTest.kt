package com.aashish.dockdroid

import com.aashish.dockdroid.vm.BusyAction
import com.aashish.dockdroid.vm.DockerController
import com.aashish.dockdroid.vm.DockerNetworkMode
import com.aashish.dockdroid.vm.DockerTimeouts
import com.aashish.dockdroid.vm.FirstCommandTracker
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
        // docker rmi layer deletion gets the same slow-guest
        // headroom as docker rm -f.
        assertTrue(DockerTimeouts.IMAGE_REMOVE_MS >= 120_000)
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
    fun `first command after boot gets extended budget`() {
        // Measured first-after-boot hello-world: 127s vs ~59s cached.
        // Base ps/logs budgets (90s) are below 127s, so the first
        // command must clear it with headroom; later commands use base.
        assertTrue(DockerTimeouts.FIRST_COMMAND_EXTRA_MS >= 120_000)
        assertEquals(
            DockerTimeouts.LIST_MS + DockerTimeouts.FIRST_COMMAND_EXTRA_MS,
            DockerTimeouts.budgetMs(DockerTimeouts.LIST_MS, firstCommand = true),
        )
        assertEquals(
            DockerTimeouts.LIST_MS,
            DockerTimeouts.budgetMs(DockerTimeouts.LIST_MS, firstCommand = false),
        )
        assertTrue(
            DockerTimeouts.budgetMs(DockerTimeouts.LIST_MS, true) > 127_000
        )
        assertTrue(
            DockerTimeouts.budgetMs(DockerTimeouts.START_MS, true) >
                DockerTimeouts.budgetMs(DockerTimeouts.START_MS, false)
        )
        assertEquals(
            DockerTimeouts.DEPLOY_MS + DockerTimeouts.FIRST_COMMAND_EXTRA_MS,
            DockerTimeouts.budgetMs(DockerTimeouts.DEPLOY_MS, firstCommand = true),
        )
        // One readiness probe tolerates a ~2-minute first response.
        assertTrue(DockerTimeouts.READY_PROBE_MS >= 120_000)
    }

    @Test
    fun `first command tracker lifecycle`() {
        val tracker = FirstCommandTracker()
        assertTrue(tracker.isFirstCommand())
        // Still first until a command actually succeeds (failure and
        // timeout paths simply never call markSucceeded).
        assertTrue(tracker.isFirstCommand())
        tracker.markSucceeded()
        assertFalse(tracker.isFirstCommand())
        tracker.markSucceeded()
        assertFalse(tracker.isFirstCommand())
        // VM stop/start resets: next boot is cold again.
        tracker.reset()
        assertTrue(tracker.isFirstCommand())
    }

    @Test
    fun `first command timeout message mentions cold boot`() {
        val first = DockerTimeouts.timeoutMessage(
            "docker ps (list containers)",
            DockerTimeouts.budgetMs(DockerTimeouts.LIST_MS, true),
            firstCommand = true,
        )
        assertTrue(first.contains("first Docker command after boot"))
        assertTrue(first.contains("270s"))
        val later = DockerTimeouts.timeoutMessage(
            "docker ps (list containers)", DockerTimeouts.LIST_MS,
        )
        assertFalse(later.contains("first Docker command"))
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
            "docker run -d --restart unless-stopped --name 'nginx' -p 8080:80 'nginx:alpine'",
            DockerController.buildDeployCommand(
                "nginx:alpine", "nginx", 8080, 80, DockerNetworkMode.BRIDGE,
            ),
        )
        assertEquals(
            "docker run -d --restart unless-stopped --name 'job' 'hello-world'",
            DockerController.buildDeployCommand("hello-world", "job"),
        )
    }

    @Test
    fun `deploy command host network has no port publishing`() {
        val cmd = DockerController.buildDeployCommand(
            "nginx:alpine", "nginx", 8080, 80, DockerNetworkMode.HOST,
        )
        assertEquals(
            "docker run -d --restart unless-stopped --name 'nginx' --network=host 'nginx:alpine'",
            cmd,
        )
        assertFalse(cmd.contains("-p "))
    }
}
