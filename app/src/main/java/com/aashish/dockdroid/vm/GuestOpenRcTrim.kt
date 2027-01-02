package com.aashish.dockdroid.vm

/**
 * OpenRC boot/shutdown trim heal for existing guest images.
 *
 * Author phone 2027-01-02: OpenRC 31.9s -> sshd 180.9s ->
 * Docker 253s; stop 58s clean ACPI. Audit of shipped guest
 * rootfs found rc_parallel commented out (serial service
 * start), rc_tty_number=12, swap+cloud-getty in boot,
 * sshd/networking duplicated in default, Docker init retry
 * TERM/60/KILL/10 (matches 58s stop), rc_timeout_stopsec
 * default 90.
 *
 * Heal (next boot/stop, idempotent, after READY):
 * - rc_parallel="YES" (ssh-key service already waits for
 *   fw_cfg module), rc_tty_number=1, rc_timeout_stopsec=30.
 * - Remove swap (no partition; zram manual) and cloud-getty
 *   (serial login unusable: no passwords in image; Logs is
 *   read-only console) from boot/default.
 * - Ensure networking/dockdroid-ssh-key/sshd/docker in boot
 *   (earliest useful runlevel; deps still order them), drop
 *   sshd/networking duplicates from default. chronyd stays
 *   in default (clock/snapshot), acpid/syslog/hwdrivers/
 *   modules/bootmisc/sysctl/hostname/hwclock kept.
 * - DOCKER_RETRY="TERM/25/KILL/5" in conf.d/docker and
 *   daemon.json shutdown-timeout 5 (insert/replace only;
 *   other daemon.json content untouched). Applies next
 *   dockerd start; dockerd not restarted at READY.
 * - sshd host-key generation ed25519 only (first boot).
 */
object GuestOpenRcTrim {
    enum class Outcome { OK, UNKNOWN }

    fun healCommand(root: String = "", sudo: String = "sudo "): String {
        val rc = "$root/etc/rc.conf"
        val runlevels = "$root/etc/runlevels"
        val initd = "$root/etc/init.d"
        val confd = "$root/etc/conf.d"
        val daemon = "$root/etc/docker/daemon.json"
        fun setKey(file: String, key: String, value: String) =
            "if grep -qs '^#\\?$key=' $file; then " +
                "${sudo}sed -i 's|^#\\?$key=.*|$key=$value|' $file; " +
                "else echo '$key=$value' | ${sudo}tee -a $file >/dev/null; fi; "
        return "${sudo}mkdir -p $root/etc $confd $runlevels/boot " +
            "$runlevels/default; " +
            "${sudo}touch $rc; " +
            setKey(rc, "rc_parallel", "\"YES\"") +
            setKey(rc, "rc_tty_number", "1") +
            setKey(rc, "rc_timeout_stopsec", "\"30\"") +
            "${sudo}rm -f $runlevels/boot/swap " +
            "$runlevels/default/swap $runlevels/boot/cloud-getty " +
            "$runlevels/default/cloud-getty " +
            "$runlevels/default/sshd $runlevels/default/networking; " +
            "for svc in networking dockdroid-ssh-key sshd docker; do " +
            "if [ -e $initd/\$svc ]; then " +
            "${sudo}ln -sf $initd/\$svc $runlevels/boot/\$svc; fi; done; " +
            "${sudo}touch $confd/docker $confd/sshd; " +
            setKey(confd + "/docker", "DOCKER_RETRY", "\"TERM/25/KILL/5\"") +
            setKey(confd + "/sshd", "key_types_to_generate", "\"ed25519\"") +
            "if [ -f $daemon ]; then " +
            "if grep -qs '\"shutdown-timeout\"' $daemon; then " +
            "${sudo}sed -i 's/\"shutdown-timeout\"[[:space:]]*:[[:space:]]*[0-9]*/\"shutdown-timeout\": 5/' $daemon; " +
            "elif grep -qs ':' $daemon; then " +
            "${sudo}sed -i '\$s/}[[:space:]]*\$/, \"shutdown-timeout\": 5}/' $daemon; " +
            "fi; fi; " +
            "echo OPENRC-TRIM-OK"
    }

    fun outcome(output: String): Outcome =
        if (output.lineSequence().any { it.trim() == "OPENRC-TRIM-OK" }) {
            Outcome.OK
        } else {
            Outcome.UNKNOWN
        }
}
