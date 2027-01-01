package com.aashish.dockdroid.vm

import java.util.Base64

/**
 * Pure logic for deploying a Docker Compose file into the guest.
 *
 * The YAML the user pastes (or picks from phone storage) is
 * transferred base64-encoded and decoded in the guest, so no shell
 * quoting/injection is possible whatever the file contains. The
 * project name is validated strictly because it becomes both a
 * directory under ~/compose and the `docker compose -p` project.
 *
 * Guest layout: ~/compose/<project>/docker-compose.yml
 */
object ComposeDeploy {

    /** Prefilled example in the deploy dialog (nginx on guest 8080). */
    val EXAMPLE_YAML: String = """
        services:
          web:
            image: nginx:alpine
            container_name: web
            ports:
              - "8080:80"
            restart: unless-stopped
    """.trimIndent() + "\n"

    // Lowercase alnum, '-' and '_', must start alnum. Matches what
    // `docker compose -p` accepts and is safe as a directory name.
    private val PROJECT_NAME = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")

    fun isValidProjectName(name: String): Boolean = PROJECT_NAME.matches(name)

    fun validatedProjectName(name: String): String {
        require(isValidProjectName(name)) {
            "Invalid project name '$name': use lowercase letters, " +
                "digits, '-' and '_', starting with a letter or digit."
        }
        return name
    }

    /**
     * Light pre-flight check before sending anything to the guest.
     * Returns an error message, or null if the YAML is worth sending.
     * This is deliberately shallow — `docker compose config -q` in
     * the guest is the authority and its error is shown to the user.
     */
    fun checkComposeYaml(yaml: String): String? {
        if (yaml.isBlank()) return "Compose YAML is empty."
        if (yaml.length > MAX_YAML_CHARS) {
            return "Compose YAML is too large (${yaml.length} chars, " +
                "max $MAX_YAML_CHARS)."
        }
        val lines = yaml.lines()
        if (lines.any { it.startsWith("\t") || it.contains(" \t") }) {
            return "YAML must be indented with spaces, not tabs."
        }
        val hasServices = lines.any { line ->
            val trimmed = line.trimEnd()
            trimmed == "services:" || trimmed.startsWith("services: ")
        }
        if (!hasServices) {
            return "No top-level 'services:' found — is this a compose file?"
        }
        return null
    }

    /** ~256 KiB of YAML is far beyond any sane compose file. */
    const val MAX_YAML_CHARS = 256 * 1024

    fun projectDir(sshUser: String, project: String): String =
        "/home/$sshUser/compose/${validatedProjectName(project)}"

    /** Base64 of the YAML (UTF-8), no line wrapping. Pure. */
    fun encodeYamlBase64(yaml: String): String =
        Base64.getEncoder().encodeToString(yaml.toByteArray(Charsets.UTF_8))

    /**
     * Guest command that writes the YAML to
     * ~/compose/<project>/docker-compose.yml. The payload is pure
     * base64 ([A-Za-z0-9+/=]) so it needs no quoting beyond the
     * single quotes here; it is validated anyway so a caller bug
     * cannot smuggle shell syntax through this path.
     */
    fun buildWriteComposeCommand(
        sshUser: String,
        project: String,
        yamlBase64: String,
    ): String {
        require(BASE64.matches(yamlBase64)) { "Payload is not base64" }
        val dir = projectDir(sshUser, project)
        return "mkdir -p ${DockerController.shellQuote(dir)} && " +
            "printf %s ${DockerController.shellQuote(yamlBase64)} | " +
            "base64 -d > ${DockerController.shellQuote("$dir/docker-compose.yml")}"
    }

    private val BASE64 = Regex("^[A-Za-z0-9+/=]+$")

    /** `docker compose config -q` — validate without deploying. */
    fun buildComposeConfigCommand(sshUser: String, project: String): String {
        val dir = projectDir(sshUser, project)
        val name = validatedProjectName(project)
        return "cd ${DockerController.shellQuote(dir)} && " +
            "docker compose -p ${DockerController.shellQuote(name)} config -q"
    }

    fun buildComposeUpCommand(sshUser: String, project: String): String {
        val dir = projectDir(sshUser, project)
        val name = validatedProjectName(project)
        return "cd ${DockerController.shellQuote(dir)} && " +
            "docker compose -p ${DockerController.shellQuote(name)} up -d"
    }

    fun buildComposeDownCommand(sshUser: String, project: String): String {
        val dir = projectDir(sshUser, project)
        val name = validatedProjectName(project)
        return "cd ${DockerController.shellQuote(dir)} && " +
            "docker compose -p ${DockerController.shellQuote(name)} down"
    }

    /** List deployed project dirs (one name per line, may be empty). */
    fun buildListProjectsCommand(sshUser: String): String =
        "ls -1 ${DockerController.shellQuote("/home/$sshUser/compose")} " +
            "2>/dev/null || true"

    /** Parse [buildListProjectsCommand] output; drops anything invalid. */
    fun parseProjectList(output: String): List<String> =
        output.lineSequence()
            .map { it.trim() }
            .filter { isValidProjectName(it) }
            .distinct()
            .sorted()
            .toList()

    /**
     * Guest-side published ports from a compose file's short-syntax
     * `ports:` entries, e.g. `- "8081:80"`, `- 9000:9000`,
     * `- "127.0.0.1:8081:80"`, `- "8081:80/tcp"`. Used after a
     * successful deploy to auto-add phone forwards for ports
     * other than the built-in 8080 (phone bug 2027-01-01: a
     * service on guest 8081 deployed fine but was unreachable
     * because no forward existed and dynamic hostfwd_add
     * failed). Deliberately shallow like [checkComposeYaml]:
     * long syntax (`published:`) and ranges are not parsed —
     * the Ports tab remains the manual path. Pure, unit-tested.
     */
    fun publishedGuestPorts(yaml: String): List<Int> {
        val ports = mutableListOf<Int>()
        var inPortsBlock = false
        var portsIndent = 0
        for (rawLine in yaml.lines()) {
            val line = rawLine.trimEnd()
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = line.length - line.trimStart().length
            if (trimmed == "ports:" || trimmed.startsWith("ports: ")) {
                inPortsBlock = true
                portsIndent = indent
                // Inline flow style: ports: ["8081:80"]
                PORT_ENTRY.findAll(trimmed).forEach { match ->
                    match.groupValues[1].toIntOrNull()
                        ?.takeIf { it in 1..65535 }
                        ?.let { ports += it }
                }
                continue
            }
            if (!inPortsBlock) continue
            if (indent <= portsIndent && !trimmed.startsWith("-")) {
                inPortsBlock = false
                continue
            }
            if (trimmed.startsWith("-")) {
                PORT_ENTRY.find(trimmed)?.groupValues?.get(1)
                    ?.toIntOrNull()
                    ?.takeIf { it in 1..65535 }
                    ?.let { ports += it }
            }
        }
        return ports.distinct()
    }

    // "8081:80", 127.0.0.1:8081:80, 8081:80/tcp — capture the
    // published (guest-side) port, i.e. the number before the
    // last colon that is followed by the container port.
    private val PORT_ENTRY = Regex(
        """(?:"|')?(?:\d{1,3}(?:\.\d{1,3}){3}:)?(\d{1,5}):\d{1,5}(?:/(?:tcp|udp))?(?:"|')?"""
    )
}
