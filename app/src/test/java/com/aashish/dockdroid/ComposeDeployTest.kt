package com.aashish.dockdroid

import com.aashish.dockdroid.vm.ComposeDeploy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ComposeDeployTest {

    @Test
    fun `valid project names pass`() {
        assertTrue(ComposeDeploy.isValidProjectName("web"))
        assertTrue(ComposeDeploy.isValidProjectName("my-app_2"))
        assertTrue(ComposeDeploy.isValidProjectName("a"))
        assertEquals("web", ComposeDeploy.validatedProjectName("web"))
    }

    @Test
    fun `invalid project names are rejected`() {
        assertFalse(ComposeDeploy.isValidProjectName(""))
        assertFalse(ComposeDeploy.isValidProjectName("Web"))
        assertFalse(ComposeDeploy.isValidProjectName("-web"))
        assertFalse(ComposeDeploy.isValidProjectName("_web"))
        assertFalse(ComposeDeploy.isValidProjectName("web app"))
        assertFalse(ComposeDeploy.isValidProjectName("../etc"))
        assertFalse(ComposeDeploy.isValidProjectName("web;rm -rf /"))
        assertFalse(ComposeDeploy.isValidProjectName("a".repeat(65)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `validated project name throws on injection`() {
        ComposeDeploy.validatedProjectName("web; rm -rf /")
    }

    @Test
    fun `example yaml passes basic check`() {
        assertNull(ComposeDeploy.checkComposeYaml(ComposeDeploy.EXAMPLE_YAML))
        assertTrue(ComposeDeploy.EXAMPLE_YAML.contains("\"8080:80\""))
    }

    @Test
    fun `basic yaml check catches empty tabs and missing services`() {
        assertNotNull(ComposeDeploy.checkComposeYaml(""))
        assertNotNull(ComposeDeploy.checkComposeYaml("   \n  "))
        assertNotNull(
            ComposeDeploy.checkComposeYaml("services:\n\tweb:\n\t\timage: nginx\n")
        )
        assertNotNull(ComposeDeploy.checkComposeYaml("image: nginx:alpine\n"))
        assertNull(
            ComposeDeploy.checkComposeYaml(
                "services:\n  web:\n    image: nginx:alpine\n"
            )
        )
    }

    @Test
    fun `base64 transfer round trips and command is injection safe`() {
        val yaml = "services:\n  web:\n    image: nginx:alpine # 'quoted' \$(evil)\n"
        val encoded = ComposeDeploy.encodeYamlBase64(yaml)
        assertEquals(
            yaml,
            String(Base64.getDecoder().decode(encoded), Charsets.UTF_8),
        )
        val command = ComposeDeploy.buildWriteComposeCommand("docker", "web", encoded)
        assertEquals(
            "mkdir -p '/home/docker/compose/web' && " +
                "printf %s '$encoded' | base64 -d > " +
                "'/home/docker/compose/web/docker-compose.yml'",
            command,
        )
        // The raw YAML (with shell metacharacters) never appears.
        assertFalse(command.contains("evil"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `write command rejects non-base64 payload`() {
        ComposeDeploy.buildWriteComposeCommand(
            "docker", "web", "'; rm -rf /; echo '",
        )
    }

    @Test
    fun `compose commands use project dir and name`() {
        assertEquals(
            "cd '/home/docker/compose/web' && docker compose -p 'web' config -q",
            ComposeDeploy.buildComposeConfigCommand("docker", "web"),
        )
        assertEquals(
            "cd '/home/docker/compose/web' && docker compose -p 'web' up -d",
            ComposeDeploy.buildComposeUpCommand("docker", "web"),
        )
        assertEquals(
            "cd '/home/docker/compose/web' && docker compose -p 'web' down",
            ComposeDeploy.buildComposeDownCommand("docker", "web"),
        )
        assertEquals(
            "/home/docker/compose/my-app",
            ComposeDeploy.projectDir("docker", "my-app"),
        )
    }

    @Test
    fun `published guest ports parsed for auto forward`() {
        val yaml = """
            services:
              web:
                image: nginx:alpine
                ports:
                  - "8081:80"
                  - 9000:9000
              api:
                image: example/api
                ports:
                  - "127.0.0.1:8082:8080/tcp"
                  - "8081:80"
                environment:
                  - "NOT_A_PORT=1234:56"
            """.trimIndent()
        assertEquals(
            listOf(8081, 9000, 8082),
            ComposeDeploy.publishedGuestPorts(yaml),
        )
        assertEquals(
            listOf(8080),
            ComposeDeploy.publishedGuestPorts(ComposeDeploy.EXAMPLE_YAML),
        )
        assertEquals(
            emptyList<Int>(),
            ComposeDeploy.publishedGuestPorts("services:\n  web:\n    image: x\n"),
        )
    }

    @Test
    fun `project list parsing filters invalid names`() {
        assertEquals(
            listOf("db", "web"),
            ComposeDeploy.parseProjectList("web\n../etc\ndb\nweb\n\nNot Valid\n"),
        )
        assertEquals(emptyList<String>(), ComposeDeploy.parseProjectList(""))
    }
}
