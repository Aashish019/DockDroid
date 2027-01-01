package com.aashish.dockdroid.vm

/**
 * GRUB menu timeout in the guest — a small, safe boot win.
 *
 * Alpine's sys install boots via GRUB, whose menu waits out
 * `set timeout=` in grub.cfg before booting the default entry
 * (the countdown visible in the Logs tab). That wait is
 * real-time seconds even under TCG, so trimming it saves its
 * full value on every cold boot. It is NOT the main cost
 * (edk2 + kernel + OpenRC + Docker under TCG is ~330 s to
 * READY; snapshot resume and direct kernel boot are the big
 * wins — docs/SPEED.md), just free seconds.
 *
 * Target is 1 s, not 0: timeout=0 boots instantly with no
 * chance to interrupt the menu for recovery (different kernel
 * entry / edit boot args). 1 s keeps a brief interrupt window
 * while removing most of the wait.
 *
 * New guest images get this baked in by
 * scripts/provision-alpine.sh. Images already on phones are
 * healed at runtime over SSH with passwordless sudo, once per
 * boot at READY (same pattern as GuestDns/GuestSshForwarding).
 * The heal only seds existing `set timeout=` / `GRUB_TIMEOUT=`
 * lines in place — it never regenerates grub.cfg
 * (grub-mkconfig could rewrite entries), never touches menu
 * entries, and is a no-op when no GRUB config is found (e.g.
 * a future direct-kernel image).
 */
object GuestGrubTimeout {
    const val TIMEOUT_SECONDS = 1

    enum class Outcome { HEALED, OK, NOT_FOUND, UNKNOWN }

    /**
     * Idempotent guest shell command. Prints exactly one of
     * GRUB-TIMEOUT-HEALED / -OK / -NOT-FOUND.
     *
     * [root] prefixes every path and [sudo] prefixes writes;
     * both exist so unit tests can run the exact command
     * against a fake guest filesystem in the sandbox.
     * Production uses root="" and sudo="sudo ".
     */
    fun healCommand(root: String = "", sudo: String = "sudo "): String {
        // Alpine cloud/tiny images: kernels under /boot on the
        // rootfs, a small ESP at /boot/efi (often NOT mounted in
        // the guest — author phone heal reported NOT_FOUND
        // 2027-01-01), GRUB binary at EFI/alpine/grubaa64.efi.
        // Search every plausible location, then (production
        // only, root="") temp-mount an unmounted vfat ESP.
        val cfgs = listOf(
            "$root/boot/grub/grub.cfg",
            "$root/boot/grub.cfg",
            "$root/boot/efi/EFI/*/grub.cfg",
            "$root/boot/efi/grub/grub.cfg",
            "$root/boot/EFI/*/grub.cfg",
            "$root/efi/EFI/*/grub.cfg",
            "$root/efi/grub/grub.cfg",
        ).joinToString(" ")
        val defaults = "$root/etc/default/grub"
        // The Alpine tiny/cloud aarch64 image actually boots via
        // Limine, not GRUB: ESP mounted at /boot with
        // /boot/limine/limine.conf `timeout: 10` stock (verified
        // in guest-v1 2027-01-01 — this is why the phone heal
        // reported NOT_FOUND). Heal that too, same 1 s target.
        val limineCfgs = listOf(
            "$root/boot/limine/limine.conf",
            "$root/boot/efi/limine/limine.conf",
            "$root/efi/limine/limine.conf",
        ).joinToString(" ")
        val espMount = if (root.isEmpty()) {
            "if [ \"\$found\" = 0 ]; then " +
            "for dev in /dev/vda1 /dev/sda1; do " +
            "[ -b \"\$dev\" ] || continue; " +
            "grep -qs \"^\$dev \" /proc/mounts && continue; " +
            "blkid \"\$dev\" 2>/dev/null | grep -qi 'TYPE=\"vfat\"' || continue; " +
            "mnt=\$(mktemp -d) || continue; " +
            "if ${sudo}mount -t vfat \"\$dev\" \"\$mnt\" 2>/dev/null; then " +
            "for f in \"\$mnt\"/EFI/*/grub.cfg \"\$mnt\"/grub/grub.cfg \"\$mnt\"/grub.cfg; do " +
            "[ -f \"\$f\" ] || continue; found=1; " +
            "if grep -qs '^set timeout=' \"\$f\" && " +
            "grep -s '^set timeout=' \"\$f\" | grep -qvs '^set timeout=$TIMEOUT_SECONDS\$'; then " +
            "${sudo}sed -i 's/^set timeout=.*/set timeout=$TIMEOUT_SECONDS/' \"\$f\" && changed=1; fi; done; " +
            "for f in \"\$mnt\"/limine/limine.conf; do " +
            "[ -f \"\$f\" ] || continue; found=1; " +
            "if grep -qs '^timeout:' \"\$f\" && " +
            "grep -s '^timeout:' \"\$f\" | grep -qvs '^timeout: $TIMEOUT_SECONDS\$'; then " +
            "${sudo}sed -i 's/^timeout:.*/timeout: $TIMEOUT_SECONDS/' \"\$f\" && changed=1; fi; done; " +
            "${sudo}umount \"\$mnt\" 2>/dev/null; fi; rmdir \"\$mnt\" 2>/dev/null; " +
            "[ \"\$found\" = 1 ] && break; done; fi; "
        } else ""
        return "changed=0; found=0; " +
            "for f in $cfgs; do " +
            "[ -f \"\$f\" ] || continue; found=1; " +
            "if grep -qs '^set timeout=' \"\$f\" && " +
            "grep -s '^set timeout=' \"\$f\" | " +
            "grep -qvs '^set timeout=$TIMEOUT_SECONDS\$'; then " +
            "${sudo}sed -i 's/^set timeout=.*/set timeout=$TIMEOUT_SECONDS/' " +
            "\"\$f\" && changed=1; fi; done; " +
            "if [ -f $defaults ]; then found=1; " +
            "if grep -qs '^#\\?GRUB_TIMEOUT=' $defaults && " +
            "grep -s '^#\\?GRUB_TIMEOUT=' $defaults | " +
            "grep -qvs '^GRUB_TIMEOUT=$TIMEOUT_SECONDS\$'; then " +
            "${sudo}sed -i 's/^#\\?GRUB_TIMEOUT=.*/GRUB_TIMEOUT=$TIMEOUT_SECONDS/' " +
            "$defaults && changed=1; fi; fi; " +
            "for f in $limineCfgs; do " +
            "[ -f \"\$f\" ] || continue; found=1; " +
            "if grep -qs '^timeout:' \"\$f\" && " +
            "grep -s '^timeout:' \"\$f\" | " +
            "grep -qvs '^timeout: $TIMEOUT_SECONDS\$'; then " +
            "${sudo}sed -i 's/^timeout:.*/timeout: $TIMEOUT_SECONDS/' " +
            "\"\$f\" && changed=1; fi; done; " + espMount +
            "if [ \"\$changed\" = 1 ]; then echo GRUB-TIMEOUT-HEALED; " +
            "elif [ \"\$found\" = 1 ]; then echo GRUB-TIMEOUT-OK; " +
            "else echo GRUB-TIMEOUT-NOT-FOUND; fi"
    }

    /** Parse healCommand output. */
    fun outcome(output: String): Outcome = when {
        output.lineSequence().any { it.trim() == "GRUB-TIMEOUT-HEALED" } ->
            Outcome.HEALED
        output.lineSequence().any { it.trim() == "GRUB-TIMEOUT-OK" } ->
            Outcome.OK
        output.lineSequence().any { it.trim() == "GRUB-TIMEOUT-NOT-FOUND" } ->
            Outcome.NOT_FOUND
        else -> Outcome.UNKNOWN
    }
}
