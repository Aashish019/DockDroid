package com.aashish.dockdroid.vm

/**
 * Guest I/O tuning heal, applied over SSH once per boot at
 * READY (runtime-only, reversible, re-applied every boot —
 * nothing is written to disk except zram swap state, which
 * also resets on reboot). Podroid parity items
 * (docs/COMPETITORS.md); gains are their measurements on
 * their phones, unmeasured on DockDroid until phone A/B.
 *
 * - mq-deadline I/O scheduler on virtio-blk: deadline
 *   fairness beats the default (none/mq-deadline varies by
 *   kernel) for mixed pull/extract + container I/O. The
 *   Alpine linux-virt kernel ships mq-deadline as a module
 *   (verified in guest-v2: kernel/block/mq-deadline.ko), so
 *   modprobe first; skip quietly if unavailable.
 * - ext4 remount noatime,commit=60: noatime is already in
 *   the guest fstab (verified guest-v2), commit=60 batches
 *   journal commits (default 5 s) — fewer emulated fsyncs.
 *   Tradeoff: up to ~60 s of metadata can be lost on a hard
 *   kill; filesystem stays consistent (journal replay).
 * - ext4 nobarrier (separate toggle, default OFF): skips
 *   write barriers; fastest journal, but a killed QEMU /
 *   dead battery can corrupt the guest filesystem. Only
 *   with a snapshot/backup the user accepts losing.
 * - zram swap lz4 at 1.5x guest RAM (separate toggle,
 *   default OFF): compressed RAM swap instead of OOM kills
 *   during pulls/builds. Compression costs emulated CPU
 *   under TCG, so it may hurt as much as help — phone A/B.
 *   zram.ko.gz is in the guest kernel (verified guest-v2);
 *   mkswap/swapon are BusyBox applets in Alpine base.
 *
 * Overlay metacopy is NOT healed here: it is a dockerd
 * storage-opt (overlay2.metacopy=on) needing a daemon
 * restart and only affects new layers, so it is baked by
 * provision-alpine.sh for new images and by the
 * daemon.json heal template when the file is absent
 * (GuestDockerDaemon). Existing daemon.json files are
 * never merged in shell (no jq/python guarantee).
 */
object GuestTuning {
    enum class Outcome { APPLIED, PARTIAL, SKIPPED, UNKNOWN }

    /**
     * Idempotent guest shell command. Prints one
     * TUNING-<part>=<ok|skip|fail> line per enabled part,
     * then TUNING-DONE. [root] prefixes sysfs/proc paths and
     * [sudo] prefixes writes so unit tests can run the exact
     * command against a fake guest filesystem (modprobe /
     * mount / mkswap / swapon are stubbed via PATH in tests;
     * production uses root="" and sudo="sudo ").
     */
    fun healCommand(
        ioTuning: Boolean,
        zramSwap: Boolean,
        ext4NoBarrier: Boolean,
        root: String = "",
        sudo: String = "sudo ",
    ): String {
        require(ioTuning || zramSwap || ext4NoBarrier) {
            "no guest tuning enabled"
        }
        val parts = mutableListOf<String>()
        if (ioTuning) {
            // Scheduler: only write when mq-deadline is listed
            // as available and not already active ([mq-deadline]).
            parts +=
                "${sudo}modprobe mq-deadline 2>/dev/null; " +
                "sched=skip; " +
                "for q in $root/sys/block/vd*/queue/scheduler " +
                "$root/sys/block/sd*/queue/scheduler; do " +
                "[ -f \"\$q\" ] || continue; " +
                "if grep -qs '\\[mq-deadline\\]' \"\$q\"; then sched=ok; " +
                "elif grep -qs 'mq-deadline' \"\$q\"; then " +
                "if echo mq-deadline | ${sudo}tee \"\$q\" >/dev/null 2>&1; " +
                "then sched=ok; else sched=fail; fi; fi; done; " +
                "echo TUNING-scheduler=\$sched; " +
                "if ${sudo}mount -o remount,noatime,commit=60 / " +
                "2>/dev/null; then echo TUNING-ext4=ok; " +
                "else echo TUNING-ext4=fail; fi"
        }
        if (ext4NoBarrier) {
            parts +=
                "if ${sudo}mount -o remount,nobarrier / 2>/dev/null; " +
                "then echo TUNING-nobarrier=ok; " +
                "else echo TUNING-nobarrier=fail; fi"
        }
        if (zramSwap) {
            // 1.5x MemTotal, lz4, priority 100. Idempotent:
            // an active /dev/zram0 in /proc/swaps is left alone.
            parts +=
                "if grep -qs '^/dev/zram' $root/proc/swaps; then " +
                "echo TUNING-zram=ok; " +
                "elif ${sudo}modprobe zram 2>/dev/null && " +
                "[ -e $root/sys/block/zram0/comp_algorithm ]; then " +
                "mem=\$(awk '/^MemTotal:/{print \$2}' " +
                "$root/proc/meminfo); " +
                "size=\$((mem * 3 / 2)); " +
                "echo lz4 | ${sudo}tee " +
                "$root/sys/block/zram0/comp_algorithm >/dev/null 2>&1; " +
                // Bound real RAM zram can consume to 50% of
                // guest RAM: 1.5x disksize at ~2:1 lz4 could
                // otherwise eat ~75% and thrash under TCG.
                "echo \$((mem / 2))K | ${sudo}tee " +
                "$root/sys/block/zram0/mem_limit >/dev/null 2>&1; " +
                "if echo \"\${size}K\" | ${sudo}tee " +
                "$root/sys/block/zram0/disksize >/dev/null 2>&1 && " +
                "${sudo}mkswap /dev/zram0 >/dev/null 2>&1 && " +
                "${sudo}swapon -p 100 /dev/zram0 2>/dev/null; " +
                "then echo TUNING-zram=ok; " +
                "else echo TUNING-zram=fail; fi; " +
                "else echo TUNING-zram=skip; fi"
        }
        return parts.joinToString("; ") + "; echo TUNING-DONE"
    }

    /** Parse healCommand output into an overall outcome. */
    fun outcome(output: String): Outcome {
        val lines = output.lineSequence().map { it.trim() }.toList()
        if ("TUNING-DONE" !in lines) return Outcome.UNKNOWN
        val parts = lines.filter { it.startsWith("TUNING-") && "=" in it }
        if (parts.isEmpty()) return Outcome.UNKNOWN
        val ok = parts.count { it.endsWith("=ok") }
        val fail = parts.count { it.endsWith("=fail") }
        return when {
            fail == 0 && ok == parts.size -> Outcome.APPLIED
            ok > 0 -> Outcome.PARTIAL
            fail == 0 -> Outcome.SKIPPED
            else -> Outcome.PARTIAL
        }
    }

    /** Human summary of the per-part lines for Logs. */
    fun summary(output: String): String =
        output.lineSequence().map { it.trim() }
            .filter { it.startsWith("TUNING-") && "=" in it }
            .joinToString(", ") { it.removePrefix("TUNING-") }
}
