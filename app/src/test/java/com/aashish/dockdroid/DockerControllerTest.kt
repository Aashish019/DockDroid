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
    fun `parses docker images json lines`() {
        val output = """
            {"ID":"a1b2c3d4e5f6","Repository":"nginx","Tag":"alpine","Digest":"<none>","CreatedSince":"2 weeks ago","CreatedAt":"2026-12-18 10:00:00 +0000 UTC","Size":"48.2MB"}
            {"ID":"0123456789ab","Repository":"<none>","Tag":"<none>","Digest":"<none>","CreatedSince":"3 days ago","Size":"12.1MB"}
            {"ID":"fedcba987654","Repository":"ghcr.io/aashish019/my-app","Tag":"latest","CreatedSince":"1 hour ago","Size":"210MB"}
        """.trimIndent()

        val images = DockerController.parseDockerImagesJsonLines(output)

        assertEquals(3, images.size)
        assertEquals("nginx:alpine", images[0].displayName)
        assertEquals("nginx:alpine", images[0].ref)
        assertFalse(images[0].isDangling)
        assertEquals("48.2MB", images[0].size)
        assertEquals("2 weeks ago", images[0].createdSince)
        // Dangling: deleted/displayed by id, never "<none>:<none>".
        assertTrue(images[1].isDangling)
        assertEquals("0123456789ab", images[1].ref)
        assertEquals("untagged image 0123456789ab", images[1].displayName)
        assertEquals(
            "ghcr.io/aashish019/my-app:latest", images[2].ref,
        )
        // Same id under two tags must still key rows distinctly.
        assertTrue(images[0].key != images[1].key)
    }

    @Test
    fun `empty docker images output parses to empty list`() {
        assertTrue(DockerController.parseDockerImagesJsonLines("").isEmpty())
        assertTrue(
            DockerController.parseDockerImagesJsonLines("\n\n").isEmpty()
        )
    }

    @Test
    fun `remove image command is rmi without force`() {
        assertEquals(
            "docker rmi 'nginx:alpine'",
            DockerController.buildRemoveImageCommand("nginx:alpine"),
        )
        assertEquals(
            "docker rmi 'a1b2c3d4e5f6'",
            DockerController.buildRemoveImageCommand("a1b2c3d4e5f6"),
        )
        assertEquals(
            "docker rmi 'localhost:5000/my-app:v1.2'",
            DockerController.buildRemoveImageCommand(
                "localhost:5000/my-app:v1.2",
            ),
        )
        val digest = "sha256:" + "a".repeat(64)
        assertEquals(
            "docker rmi '$digest'",
            DockerController.buildRemoveImageCommand(digest),
        )
        assertFalse(
            DockerController.buildRemoveImageCommand("nginx:alpine")
                .contains(" -f")
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `remove image command rejects shell injection`() {
        DockerController.buildRemoveImageCommand("nginx; rm -rf /")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `remove image command rejects option injection`() {
        DockerController.buildRemoveImageCommand("-f")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `remove image command rejects dangling placeholder`() {
        DockerController.buildRemoveImageCommand("<none>:<none>")
    }

    @Test
    fun `in-use image error names container and next step`() {
        val msg = DockerController.imageDeleteErrorMessage(
            "nginx:alpine",
            "Error response from daemon: conflict: unable to remove " +
                "repository reference \"nginx:alpine\" (must force) - " +
                "container abc123def456 is using its referenced image " +
                "a1b2c3d4e5f6",
        )
        assertTrue(msg.contains("Cannot delete image nginx:alpine"))
        assertTrue(msg.contains("in use by container abc123def456"))
        assertTrue(msg.contains("Delete that container first"))
        // Raw Docker text kept for exactness.
        assertTrue(msg.contains("must force"))
    }

    @Test
    fun `stopped container in-use error is surfaced`() {
        val msg = DockerController.imageDeleteErrorMessage(
            "untagged image 0123456789ab",
            "Error response from daemon: conflict: unable to delete " +
                "0123456789ab (must be forced) - image is being used " +
                "by stopped container web",
        )
        assertTrue(msg.contains("in use by container web"))
        assertTrue(msg.contains("stopped container still counts"))
    }

    @Test
    fun `missing and multi-tag image errors are clear`() {
        val missing = DockerController.imageDeleteErrorMessage(
            "nginx:alpine", "Error: No such image: nginx:alpine",
        )
        assertTrue(missing.contains("no longer exists"))
        assertTrue(missing.contains("Refresh the Images list"))

        val multi = DockerController.imageDeleteErrorMessage(
            "a1b2c3d4e5f6",
            "Error response from daemon: conflict: unable to delete " +
                "a1b2c3d4e5f6 (must be forced) - image is referenced " +
                "in multiple repositories",
        )
        assertTrue(multi.contains("multiple tags"))
        assertTrue(multi.contains("Delete each tag"))
    }

    @Test
    fun `unknown image delete error keeps raw docker text`() {
        val msg = DockerController.imageDeleteErrorMessage(
            "nginx:alpine", "Error response from daemon: something odd",
        )
        assertTrue(msg.contains("Deleting image nginx:alpine failed"))
        assertTrue(msg.contains("something odd"))
        assertEquals(
            "Deleting image nginx:alpine failed.",
            DockerController.imageDeleteErrorMessage("nginx:alpine", "  "),
        )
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
