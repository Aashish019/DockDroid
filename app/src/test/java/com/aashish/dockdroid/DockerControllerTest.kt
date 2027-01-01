package com.aashish.dockdroid

import com.aashish.dockdroid.vm.DockerController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DockerControllerTest {

    @Test
    fun `parses docker ps json lines`() {
        val output = """
            {"ID":"abc123","Names":"web","Image":"nginx:alpine","State":"running","Status":"Up 2 minutes","Ports":"0.0.0.0:8080->80/tcp"}
            {"ID":"def456","Names":"db","Image":"postgres:16-alpine","State":"exited","Status":"Exited (0) 1 hour ago","Ports":""}
        """.trimIndent()

        val containers = DockerController.parseDockerPsJsonLines(output)

        assertEquals(2, containers.size)
        assertEquals("web", containers[0].name)
        assertTrue(containers[0].isRunning)
        assertEquals("nginx:alpine", containers[0].image)
        assertFalse(containers[1].isRunning)
    }

    @Test
    fun `empty docker ps output parses to empty list`() {
        assertTrue(DockerController.parseDockerPsJsonLines("").isEmpty())
        assertTrue(DockerController.parseDockerPsJsonLines("\n\n").isEmpty())
    }

    @Test
    fun `shell quoting escapes single quotes`() {
        assertEquals("'web'", DockerController.shellQuote("web"))
        assertEquals("'a'\\''b'", DockerController.shellQuote("a'b"))
        assertEquals("'$(rm -rf /)'", DockerController.shellQuote("$(rm -rf /)"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `container ref validation rejects shell injection`() {
        DockerController.validatedContainerRef("web; rm -rf /")
    }

    @Test
    fun `remove command force removes quoted ref`() {
        assertEquals(
            "docker rm -f 'nginx81'",
            DockerController.buildRemoveCommand("nginx81"),
        )
        assertEquals(
            "docker rm -f 'abc123def456'",
            DockerController.buildRemoveCommand("abc123def456"),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `remove command rejects shell injection`() {
        DockerController.buildRemoveCommand("web; rm -rf /")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `image ref validation rejects shell injection`() {
        DockerController.validatedImageRef("nginx;id")
    }

    @Test
    fun `valid refs pass validation`() {
        assertEquals("my-web_1.2", DockerController.validatedContainerRef("my-web_1.2"))
        assertEquals(
            "ghcr.io/aashish019/my-app:latest",
            DockerController.validatedImageRef("ghcr.io/aashish019/my-app:latest"),
        )
        assertEquals(
            "localhost:5000/my-app:v1.2",
            DockerController.validatedImageRef("localhost:5000/my-app:v1.2"),
        )
        assertEquals(
            "nginx:alpine",
            DockerController.validatedImageRef("nginx:alpine"),
        )
    }
}
