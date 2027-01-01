package com.aashish.dockdroid.vm

import java.io.File

/**
 * Builds the qemu-system-aarch64 command line. Pure function so it is
 * unit-testable without Android.
 *
 * Notes:
 * - Unrooted phones almost never expose /dev/kvm, so the normal path is TCG
 *   software emulation (thread=multi). That works, but it is SLOW: booting
 *   Alpine takes minutes and Docker inside will feel like a very old PC.
 * - When /dev/kvm is readable+writable (rooted / KVM-enabled devices) we use
 *   `-accel kvm -cpu host`, the modern spelling of `-enable-kvm`. Combining
 *   `-accel tcg` with `-enable-kvm` would conflict, so it is either/or.
 * - TCG uses `-cpu cortex-a72`, NOT `-cpu max`. Measured on the author's
 *   phone (Alpine aarch64, 2048 MB, `docker run --rm hello-world` cached):
 *   max,pauth-impdef/2 vCPU 50s, max/4 58-61s, cortex-a72/4 35s,
 *   cortex-a72/2 30.7s. A simpler fixed CPU model is much cheaper for TCG
 *   to emulate than `max` with all its features (pointer auth etc.).
 *   KVM keeps `-cpu host` — there the real CPU executes the guest.
 * - User-mode networking (slirp) needs no root and gives us hostfwd, at the
 *   cost of NAT-only networking for the guest. Hostfwds bind
 *   127.0.0.1 by default; only a user forward explicitly marked
 *   exposeLan (server mode, per-forward opt-in) binds 0.0.0.0.
 *   Built-in SSH/web forwards are always loopback. An
 *   unqualified hostfwd also listens on all interfaces, so the
 *   bind address is always spelled out.
 * - Guest DNS: DHCP offers slirp's forwarder 10.0.2.3 (dns= cannot
 *   be 10.0.2.2 — QEMU rejects "DNS must be different from host",
 *   verified). Both 1.1.1.1 and unpatched 10.0.2.3 timed out on
 *   the author's phone: Termux libslirp reads upstreams from
 *   Termux's private resolv.conf. The app therefore also runs a
 *   DNS proxy on host 127.0.0.1:53 (guest 10.0.2.2, healed into
 *   resolv.conf when the bind succeeds) and the fetch script
 *   patches libslirp to read the app's r.conf so 10.0.2.3 works.
 *   guestfwd 10.0.2.100:53 -> host 127.0.0.1:5353 is the
 *   DNS-over-TCP fallback; QEMU connects to it at startup, so the
 *   proxy must listen BEFORE QEMU launches. See GuestDns/DnsProxy.
 * - Boot speed: TCG translation dominates (~330 s to READY on the
 *   author's phone). `-boot menu=off,splash-time=0` asks the
 *   firmware for no interactive boot menu / splash pause
 *   (syntax per QEMU docs; edk2 may ignore splash-time, which
 *   is documented as applying with menu=on — harmless either
 *   way, and it guarantees no firmware prompt wait). The GRUB
 *   menu countdown is trimmed separately (GuestGrubTimeout).
 *   tb-size enlarges the translation-block cache: 512 at
 *   >=2048 MB guest RAM, else 256 (Podroid parity;
 *   docs/COMPETITORS.md — RAM tradeoff: QEMU RSS was already
 *   2573 MB with a 2048 MB guest, so phone-measure).
 *   Per-disk iothread (VmConfig.useIoThread, default on):
 *   dedicated virtio-blk I/O thread, Podroid's "largest
 *   single win for image pull/extraction"; syntax verified
 *   on desktop QEMU 8.2.2, and the service retries once
 *   without it if QEMU exits early. cache=writeback already
 *   on. aio=native/
 *   io_uring are not supported in the Termux build (checked), so
 *   aio stays default threads. discard=unmap deliberately not
 *   set: space reclamation, not speed, and host-fs dependent.
 * - virtio PCI devices get romfile= (empty): without it QEMU looks for
 *   efi-virtio.rom in its data dir, which we do not ship, and fails to
 *   start. The option ROM is only needed for PXE network boot; we boot
 *   from disk via edk2, which has native virtio drivers, and the guest
 *   kernel drives the devices after that.
 * - The app's SSH public key is passed via fw_cfg
 *   (opt/dockdroid/ssh_pubkey) on every boot. The public guest image
 *   contains no key; a guest OpenRC service installs this one as
 *   ~docker/.ssh/authorized_keys. See SshKeyManager / docs/SSH.md.
 */
object QemuCommand {

    fun isKvmUsable(kvmDevice: File = File("/dev/kvm")): Boolean =
        kvmDevice.exists() && kvmDevice.canRead() && kvmDevice.canWrite()

    /** fw_cfg entry name the guest reads its SSH public key from. */
    const val FW_CFG_SSH_PUBKEY = "opt/dockdroid/ssh_pubkey"

    /**
     * Escape a value for QEMU's comma-separated option syntax: a literal
     * comma must be doubled (,,) or QEMU would split the value there.
     * The command is passed as argv (no shell), so spaces need no
     * escaping, but control characters/newlines are rejected outright —
     * a public key line never contains them.
     */
    fun escapeFwCfgValue(value: String): String {
        require(value.isNotBlank()) { "fw_cfg value must not be blank" }
        require(value.none { it.code < 0x20 || it.code == 0x7f }) {
            "fw_cfg value contains control characters"
        }
        return value.replace(",", ",,")
    }

    /** `-fw_cfg` argument pair carrying the SSH public key to the guest. */
    fun fwCfgSshPubkeyArgs(publicKeyLine: String): List<String> {
        val line = publicKeyLine.trim()
        require(SshKeyManager.isValidPublicKeyLine(line)) {
            "not a valid ssh-ed25519 public key line"
        }
        return listOf(
            "-fw_cfg",
            "name=$FW_CFG_SSH_PUBKEY,string=${escapeFwCfgValue(line)}",
        )
    }

    /**
     * True when this start will use direct kernel boot:
     * toggle on AND both guest-v2 assets present. Otherwise
     * edk2 (proven path). Service logs this and uses it for
     * the early-exit fallback to edk2.
     */
    fun usesDirectKernel(paths: VmPaths, config: VmConfig): Boolean =
        config.directKernelBoot &&
            paths.kernel.exists() && paths.initrd.exists()

    /** TCG translation-block cache size for guest RAM. Pure. */
    fun tbSizeMb(ramMb: Int): Int = if (ramMb >= 2048) 512 else 256

    fun build(
        paths: VmPaths,
        config: VmConfig = VmConfig.DEFAULT,
        kvmAvailable: Boolean,
        extraForwards: List<PortForward> = emptyList(),
        sshPublicKey: String? = null,
        loadSnapshot: Boolean = false,
    ): List<String> {
        val forwards = buildList {
            add(PortForward(config.sshHostPort, config.sshGuestPort, builtIn = true))
            add(PortForward(config.webHostPort, config.webGuestPort, builtIn = true))
            addAll(extraForwards.filter { !it.builtIn })
        }
        val netdev = buildString {
            append("user,id=net0,dns=${config.guestDns}" +
                ",guestfwd=tcp:${GuestDns.GUESTFWD_DNS}:53" +
                "-tcp:127.0.0.1:${DnsProxyServer.GUESTFWD_TCP_PORT}")
            forwards.forEach { f ->
                append(",hostfwd=${f.protocol}:${f.bindAddress}:${f.hostPort}-:${f.guestPort}")
            }
        }

        return buildList {
            add(paths.qemuBinary.absolutePath)
            if (config.qemuNoDefaults) {
                // Experimental (default off): skip default
                // devices/user config. Everything we need is
                // explicit below (virtio-blk/net/rng, serial
                // via -nographic, QMP). Unproven on Termux
                // build; service retries without on early exit.
                addAll(listOf("-nodefaults", "-no-user-config"))
                // -nodefaults removes the serial chardev
                // backend -nographic would attach; without
                // explicit -serial stdio the guest boots
                // blind (no Logs/stage timing). PL011 itself
                // is machine-created and stays. Plain stdio,
                // not mon:stdio (QMP is our control channel).
                addAll(listOf("-serial", "stdio"))
            }
            addAll(listOf("-machine", "virt"))
            // No firmware boot-menu/splash pause (see header).
            addAll(listOf("-boot", "menu=off,splash-time=0"))
            if (kvmAvailable) {
                addAll(listOf("-accel", "kvm"))
                addAll(listOf("-cpu", "host"))
            } else {
                addAll(
                    listOf(
                        "-accel",
                        "tcg,thread=multi,tb-size=${tbSizeMb(config.ramMb)}",
                    )
                )
                // cortex-a72, not max: ~40% faster cached hello-world
                // on the author's phone (30.7s vs 50s at 2 vCPUs).
                addAll(listOf("-cpu", "cortex-a72"))
            }
            addAll(listOf("-smp", config.vcpus.toString()))
            addAll(listOf("-m", config.ramMb.toString()))
            // Boot path: edk2 firmware (proven on phone) by default.
            // Direct kernel boot is opt-in (VmConfig.directKernelBoot)
            // and only when kernel+initrd assets are actually present;
            // otherwise fall back to edk2 rather than failing to boot.
            val directKernel = usesDirectKernel(paths, config)
            if (directKernel) {
                addAll(listOf("-kernel", paths.kernel.absolutePath))
                addAll(listOf("-initrd", paths.initrd.absolutePath))
                addAll(
                    listOf(
                        "-append",
                        GuestKernelCmdline.withFlags(
                            config.kernelAppend,
                            GuestKernelCmdline.flags(
                                config.mitigationsOff,
                                config.quietBoot,
                            ),
                        ),
                    )
                )
            } else if (paths.firmware.exists()) {
                // The aarch64 `virt` machine has no built-in firmware:
                // without UEFI (edk2) it cannot boot from the disk.
                addAll(listOf("-bios", paths.firmware.absolutePath))
            }
            // Resume a savevm snapshot instead of cold-booting. The
            // service only sets this when a marker exists and falls
            // back to cold boot if QEMU exits early. See Snapshot.
            if (loadSnapshot) {
                addAll(Snapshot.loadArgs())
            }
            // Entropy for the guest (SSH host keys, TLS) — without it a
            // headless guest can stall waiting for randomness.
            addAll(listOf("-device", "virtio-rng-pci,romfile="))
            if (config.useIoThread) {
                // Dedicated I/O thread for the disk (see header).
                addAll(listOf("-object", "iothread,id=iothread0"))
                addAll(
                    listOf(
                        "-drive",
                        "file=${paths.diskImage.absolutePath}," +
                            "if=none,id=drive0," +
                            "cache=${config.diskCacheMode.qemuValue}," +
                            "format=qcow2,aio=threads",
                    )
                )
                addAll(
                    listOf(
                        "-device",
                        "virtio-blk-pci,drive=drive0," +
                            "iothread=iothread0,romfile=",
                    )
                )
            } else {
                addAll(
                    listOf(
                        "-drive",
                        "file=${paths.diskImage.absolutePath}," +
                            "if=virtio," +
                            "cache=${config.diskCacheMode.qemuValue}," +
                            "format=qcow2",
                    )
                )
            }
            addAll(listOf("-netdev", netdev))
            addAll(listOf("-device", "virtio-net-pci,netdev=net0,romfile="))
            // SSH public key for the guest (image itself is key-free).
            if (sshPublicKey != null) {
                addAll(fwCfgSshPubkeyArgs(sshPublicKey))
            }
            // QMP control channel over a Unix socket in our private filesDir.
            addAll(listOf("-qmp", "unix:${paths.qmpSocket.absolutePath},server=on,wait=off"))
            addAll(listOf("-pidfile", paths.pidFile.absolutePath))
            // Headless: serial console goes to the process stdout, which the
            // service captures into vm/qemu.log for the Logs tab.
            add("-nographic")
        }
    }
}
