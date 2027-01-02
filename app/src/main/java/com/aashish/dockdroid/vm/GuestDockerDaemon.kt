package com.aashish.dockdroid.vm

/**
 * dockerd tuning for the guest — safe, reversible wins only.
 *
 * Written to /etc/docker/daemon.json ONLY when the file does not
 * exist (never clobbers a user's registry mirror / runtime
 * config; merging JSON in shell without python/jq in the guest
 * is too error-prone). Takes effect on next dockerd start
 * (next VM boot): restarting dockerd at READY would stop
 * running containers, so the heal deliberately does NOT
 * restart it. New images get the full config (incl. crun
 * default runtime when present) from provision-alpine.sh.
 *
 * Settings:
 * - max-concurrent-downloads 10 (default 3): layer downloads
 *   overlap network waits; unpack stays CPU-bound under TCG,
 *   so this helps multi-layer pulls, not single-layer.
 * - log-driver "local" with rotation: cheaper than json-file
 *   and bounded (10m x 3); `docker logs` still works.
 * - live-restore: containers survive a dockerd restart/crash.
 * Overlay metacopy is deliberately NOT in this template:
 * Docker 29 fresh installs default to the containerd
 * overlayfs snapshotter, where overlay2 storage-opts do
 * not apply (and the documented overlay2 spelling is
 * overlay2.mountopt=metacopy=on). Provision checks the
 * actual driver after first dockerd start and only then
 * enables metacopy for overlay2; see provision-alpine.sh
 * and docs/SPEED.md. Check yours: docker info
 * --format '{{.Driver}} {{.DriverStatus}}'.
 * Deliberately NOT set: storage-driver (overlay2 is the
 * default on modern kernels; changing it orphans existing
 * images/containers), iptables/bridge off (breaks -p
 * publishing the app relies on), userland-proxy off (changes
 * localhost/hairpin semantics; unmeasured — docs/SPEED.md).
 */
object GuestDockerDaemon {
    enum class Outcome { WRITTEN, EXISTS, UNKNOWN }

    const val DAEMON_JSON = "{\n" +
        "  \"max-concurrent-downloads\": 10,\n" +
        "  \"log-driver\": \"local\",\n" +
        "  \"log-opts\": {\"max-size\": \"10m\", \"max-file\": \"3\"},\n" +
        "  \"live-restore\": true,\n" +
        "  \"shutdown-timeout\": 5\n" +
        "}\n"

    /**
     * Idempotent guest shell command. Prints exactly one of
     * DOCKER-DAEMON-WRITTEN / -EXISTS. [root]/[sudo] exist for
     * fake-filesystem unit tests, as in GuestGrubTimeout.
     */
    fun healCommand(root: String = "", sudo: String = "sudo "): String {
        val dir = "$root/etc/docker"
        val file = "$dir/daemon.json"
        // Heredoc-free: printf with the JSON single-quoted.
        // DAEMON_JSON contains no single quotes (asserted in tests).
        return "if [ -f $file ]; then echo DOCKER-DAEMON-EXISTS; " +
            "else ${sudo}mkdir -p $dir && " +
            "printf '%s' '$DAEMON_JSON' | ${sudo}tee $file >/dev/null && " +
            "echo DOCKER-DAEMON-WRITTEN; fi"
    }

    fun outcome(output: String): Outcome = when {
        output.lineSequence().any { it.trim() == "DOCKER-DAEMON-WRITTEN" } ->
            Outcome.WRITTEN
        output.lineSequence().any { it.trim() == "DOCKER-DAEMON-EXISTS" } ->
            Outcome.EXISTS
        else -> Outcome.UNKNOWN
    }
}
