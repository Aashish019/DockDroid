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
 * - User-mode networking (slirp) needs no root and gives us hostfwd, at the
 *   cost of NAT-only networking for the guest. Every hostfwd binds
 *   127.0.0.1 ONLY: an unqualified hostfwd listens on all interfaces, which
 *   would expose guest SSH/Docker ports to the whole LAN.
 * - Guest DNS is pinned via slirp's dns= option. The default (10.0.2.3,
 *   forwarded to the host resolver) is unreliable on Android, where the
 *   app process may have no usable /etc/resolv.conf to forward to.
 * - virtio PCI devices get romfile= (empty): without it QEMU looks for
 *   efi-virtio.rom in its data dir, which we do not ship, and fails to
 *   start. The option ROM is only needed for PXE network boot; we boot
 *   from disk via edk2, which has native virtio drivers, and the guest
 *   kernel drives the devices after that.
 */
object QemuCommand {

    fun isKvmUsable(kvmDevice: File = File("/dev/kvm")): Boolean =
        kvmDevice.exists() && kvmDevice.canRead() && kvmDevice.canWrite()

    fun build(
        paths: VmPaths,
        config: VmConfig = VmConfig.DEFAULT,
        kvmAvailable: Boolean,
        extraForwards: List<PortForward> = emptyList(),
    ): List<String> {
        val forwards = buildList {
            add(PortForward(config.sshHostPort, config.sshGuestPort, builtIn = true))
            add(PortForward(config.webHostPort, config.webGuestPort, builtIn = true))
            addAll(extraForwards.filter { !it.builtIn })
        }
        val netdev = buildString {
            append("user,id=net0,dns=${config.guestDns}")
            forwards.forEach { f ->
                append(",hostfwd=${f.protocol}:127.0.0.1:${f.hostPort}-:${f.guestPort}")
            }
        }

        return buildList {
            add(paths.qemuBinary.absolutePath)
            addAll(listOf("-machine", "virt"))
            if (kvmAvailable) {
                addAll(listOf("-accel", "kvm"))
                addAll(listOf("-cpu", "host"))
            } else {
                addAll(listOf("-accel", "tcg,thread=multi"))
                addAll(listOf("-cpu", "max"))
            }
            addAll(listOf("-smp", config.vcpus.toString()))
            addAll(listOf("-m", config.ramMb.toString()))
            // The aarch64 `virt` machine has no built-in firmware: without
            // UEFI (edk2) it cannot boot from the disk image. Use the
            // firmware file when supplied (see VmPaths.firmware / README).
            if (paths.firmware.exists()) {
                addAll(listOf("-bios", paths.firmware.absolutePath))
            }
            // Entropy for the guest (SSH host keys, TLS) — without it a
            // headless guest can stall waiting for randomness.
            addAll(listOf("-device", "virtio-rng-pci,romfile="))
            addAll(
                listOf(
                    "-drive",
                    "file=${paths.diskImage.absolutePath},if=virtio,cache=writeback,format=qcow2",
                )
            )
            addAll(listOf("-netdev", netdev))
            addAll(listOf("-device", "virtio-net-pci,netdev=net0,romfile="))
            // QMP control channel over a Unix socket in our private filesDir.
            addAll(listOf("-qmp", "unix:${paths.qmpSocket.absolutePath},server=on,wait=off"))
            addAll(listOf("-pidfile", paths.pidFile.absolutePath))
            // Headless: serial console goes to the process stdout, which the
            // service captures into vm/qemu.log for the Logs tab.
            add("-nographic")
        }
    }
}
