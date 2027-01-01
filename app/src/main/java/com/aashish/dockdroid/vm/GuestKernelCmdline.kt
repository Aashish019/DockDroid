package com.aashish.dockdroid.vm

/**
 * Guest kernel cmdline heal: append `mitigations=off`.
 *
 * Why: under TCG the guest ISA is emulated instruction by
 * instruction, so speculative-execution mitigations in the
 * guest kernel protect against a channel that does not exist
 * while costing real emulated cycles on every syscall.
 * Podroid reports 5-15% on syscall-heavy work from this flag
 * (their measurement on their guest/phones — ours is
 * unmeasured until phone A/B; docs/COMPETITORS.md). It is a
 * ServerSettings toggle, default on.
 *
 * Where: the Alpine tiny/cloud aarch64 image boots via
 * Limine (`/boot/limine/limine.conf`, `cmdline:` line —
 * verified in guest-v1/v2). GRUB layouts (`linux`/`linuxefi`
 * lines in grub.cfg) are handled too. New images get it baked
 * in by scripts/provision-alpine.sh; existing images are
 * healed at runtime over SSH once per boot at READY (same
 * pattern as GuestGrubTimeout), and it applies from the next
 * *cold* boot — a snapshot resume restores the already-booted
 * kernel, so re-save the snapshot after a cold boot to keep
 * the flag in the resumed state. Direct kernel boot appends
 * it in QemuCommand instead.
 *
 * Safety: only appends to existing cmdline/linux lines that
 * do not already carry the flag; never rewrites entries,
 * never regenerates config, no-op when no config is found.
 */
object GuestKernelCmdline {
    const val FLAG = "mitigations=off"
    const val QUIET_FLAGS = "quiet loglevel=3"

    /** Cmdline flags for the enabled toggles, in stable order. */
    fun flags(mitigationsOff: Boolean, quietBoot: Boolean): List<String> =
        buildList {
            if (mitigationsOff) add(FLAG)
            if (quietBoot) addAll(QUIET_FLAGS.split(" "))
        }

    enum class Outcome { HEALED, OK, NOT_FOUND, UNKNOWN }

    /**
     * Idempotent guest shell command. Prints exactly one of
     * CMDLINE-HEALED / -OK / -NOT-FOUND.
     *
     * [root] prefixes every path and [sudo] prefixes writes;
     * both exist so unit tests can run the exact command
     * against a fake guest filesystem. Production uses
     * root="" and sudo="sudo ".
     */
    fun healCommand(
        root: String = "",
        sudo: String = "sudo ",
        flags: List<String> = listOf(FLAG),
    ): String {
        require(flags.isNotEmpty()) { "no cmdline flags to heal" }
        require(flags.all { it.matches(Regex("[a-z0-9_.-]+(=[a-z0-9_.-]+)?")) }) {
            "unsafe cmdline flag"
        }
        val flagList = flags.joinToString(" ")
        val limineCfgs = listOf(
            "$root/boot/limine/limine.conf",
            "$root/boot/efi/limine/limine.conf",
            "$root/efi/limine/limine.conf",
        ).joinToString(" ")
        val grubCfgs = listOf(
            "$root/boot/grub/grub.cfg",
            "$root/boot/grub.cfg",
            "$root/boot/efi/EFI/*/grub.cfg",
            "$root/boot/EFI/*/grub.cfg",
            "$root/efi/EFI/*/grub.cfg",
        ).joinToString(" ")
        // ESP may be unmounted in the guest (author phone,
        // 2027-01-01): temp-mount a vfat ESP and heal there,
        // mirroring GuestGrubTimeout. Production only.
        val espMount = if (root.isEmpty()) {
            "if [ \"\$found\" = 0 ]; then " +
            "for dev in /dev/vda1 /dev/sda1; do " +
            "[ -b \"\$dev\" ] || continue; " +
            "grep -qs \"^\$dev \" /proc/mounts && continue; " +
            "blkid \"\$dev\" 2>/dev/null | grep -qi 'TYPE=\"vfat\"' || continue; " +
            "mnt=\$(mktemp -d) || continue; " +
            "if ${sudo}mount -t vfat \"\$dev\" \"\$mnt\" 2>/dev/null; then " +
            "for f in \"\$mnt\"/limine/limine.conf; do " +
            "[ -f \"\$f\" ] || continue; found=1; " +
            "if grep -qs '^[[:space:]]*cmdline:' \"\$f\"; then " +
            "for fl in $flagList; do grep -qs \"\$fl\" \"\$f\" || " +
            "{ ${sudo}sed -i \"/^[[:space:]]*cmdline:/s/\\$/ \$fl/\" \"\$f\" && changed=1; }; done; fi; done; " +
            "for f in \"\$mnt\"/EFI/*/grub.cfg \"\$mnt\"/grub/grub.cfg \"\$mnt\"/grub.cfg; do " +
            "[ -f \"\$f\" ] || continue; found=1; " +
            "if grep -qs '^[[:space:]]*linux' \"\$f\"; then " +
            "for fl in $flagList; do grep -qs \"\$fl\" \"\$f\" || " +
            "{ ${sudo}sed -i \"/^[[:space:]]*linux/s/\\$/ \$fl/\" \"\$f\" && changed=1; }; done; fi; done; " +
            "${sudo}umount \"\$mnt\" 2>/dev/null; fi; rmdir \"\$mnt\" 2>/dev/null; " +
            "[ \"\$found\" = 1 ] && break; done; fi; "
        } else ""
        return "changed=0; found=0; " +
            "for f in $limineCfgs; do " +
            "[ -f \"\$f\" ] || continue; found=1; " +
            "if grep -qs '^[[:space:]]*cmdline:' \"\$f\"; then " +
            "for fl in $flagList; do grep -qs \"\$fl\" \"\$f\" || " +
            "{ ${sudo}sed -i \"/^[[:space:]]*cmdline:/s/\\$/ \$fl/\" " +
            "\"\$f\" && changed=1; }; done; fi; done; " +
            "for f in $grubCfgs; do " +
            "[ -f \"\$f\" ] || continue; found=1; " +
            "if grep -qs '^[[:space:]]*linux' \"\$f\"; then " +
            "for fl in $flagList; do grep -qs \"\$fl\" \"\$f\" || " +
            "{ ${sudo}sed -i \"/^[[:space:]]*linux/s/\\$/ \$fl/\" " +
            "\"\$f\" && changed=1; }; done; fi; done; " + espMount +
            "if [ \"\$changed\" = 1 ]; then echo CMDLINE-HEALED; " +
            "elif [ \"\$found\" = 1 ]; then echo CMDLINE-OK; " +
            "else echo CMDLINE-NOT-FOUND; fi"
    }

    /** Parse healCommand output. */
    fun outcome(output: String): Outcome = when {
        output.lineSequence().any { it.trim() == "CMDLINE-HEALED" } ->
            Outcome.HEALED
        output.lineSequence().any { it.trim() == "CMDLINE-OK" } ->
            Outcome.OK
        output.lineSequence().any { it.trim() == "CMDLINE-NOT-FOUND" } ->
            Outcome.NOT_FOUND
        else -> Outcome.UNKNOWN
    }

    /**
     * Ensure [append] (direct-kernel `-append` string) carries
     * the flag when [enabled]. Pure.
     */
    fun withMitigations(append: String, enabled: Boolean): String =
        withFlags(append, flags(enabled, quietBoot = false))

    /** Append any missing [flags] to a direct-kernel -append. Pure. */
    fun withFlags(append: String, flags: List<String>): String {
        val present = append.split(" ").toSet()
        val missing = flags.filter { it !in present }
        return if (missing.isEmpty()) append
        else append + " " + missing.joinToString(" ")
    }
}
