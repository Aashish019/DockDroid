# guest-v2 image: built, awaiting author publish + phone test

Built 2027-01-01 in the sandbox from the guest-v1 image
(Alpine 3.25.1 aarch64, Docker 29.10.2, Compose v5.8.1,
10 GiB virtual disk). **Not published yet** — the app still
downloads guest-v1 (`DownloadConfig.USE_GUEST_V2 = false`).

## What's in it (vs guest-v1)

- **crun 1.31** installed, `default-runtime: crun` in
  `/etc/docker/daemon.json` (+ max-concurrent-downloads 10,
  local log driver with rotation, live-restore).
- **Pre-pulled images**: `nginx:alpine` and `hello-world`
  (arm64 layers fetched from the registry on the build host,
  `docker load`ed in the guest — guest egress is blocked in
  the sandbox). First deploy skips the pull.
- `AllowTcpForwarding local` baked into sshd_config
  (app TCP proxy works without the runtime heal).
- DNS pinned `10.0.2.3` (`resolv.conf.head` + `resolv.conf`).
- **Limine timeout 1 s** — the image boots via Limine
  (ESP at `/boot`, `/boot/limine/limine.conf`), stock
  `timeout: 10`; there is no GRUB config. This is why the
  GRUB heal reported NOT_FOUND on the phone; the heal now
  handles Limine too.
- `rc_parallel="YES"` **with** the ssh-key installer fix
  (modprobe `qemu_fw_cfg` + wait for the fw_cfg sysfs entry;
  parallel boot otherwise races module loading and leaves
  `authorized_keys` absent — verified the hard way).
- No secrets: KEY-FREE-IMAGE-OK asserted at build (no host
  keys, no authorized_keys, docker `*`, root `!*`,
  PermitRootLogin/PasswordAuthentication no). Host keys
  regenerate on first boot; app key arrives via fw_cfg.

Tradeoff: download grows 171.9 MB → 278.7 MB (pre-pulled
layers). First nginx deploy then needs no registry pull.

## Assets (exact files to publish)

In `~/workspace/projects/dockdroid-qemu-packaging/guest-v2/`
on the build machine:

| File | Bytes | SHA-256 |
|---|---|---|
| `alpine-docker-aarch64.qcow2.xz` | 278,741,060 | `ae35b2b5c43007bc4df3c764728584cff094765d8a59d10394de158941609091` |
| `kernel-assets/vmlinuz` | 11,076,096 | `76c75d9e2f489ff3616ab70108891d4a5966e5dd96065a4bd17f0738c213e85a` |
| `kernel-assets/initramfs` | 11,058,609 | `1e359be3d89c5b9e7228b6e820ffc43f2b4e9b55d12bdec113bbd08dde229ed4` |

Kernel/initramfs are `vmlinuz-virt`/`initramfs-virt`
(7.3.9-0-virt) extracted from the image ESP, for direct
kernel boot. Rename to `vmlinuz` / `initramfs` on upload
(the pinned URLs expect those names).

## Author publish steps

1. GitHub repo → Releases → Draft a new release → tag
   `guest-v2` → attach the three files above (exact bytes;
   hashes pinned in `DownloadConfig.kt`) → Publish.
   Do not delete `guest-v1` (v2.0.0 app downloads it).
2. Flip `DownloadConfig.USE_GUEST_V2 = true`, push to
   `v2.1-speed`, confirm CI green.
3. Phone test: fresh setup downloads guest-v2 (278.7 MB),
   boot to READY, `docker images` shows nginx:alpine +
   hello-world already present, deploy nginx (no pull),
   Terminal `docker info --format '{{.DefaultRuntime}}'`
   shows `crun`, Logs heal lines ok (Limine timeout
   already 1).
4. Only after that: consider enabling
   `VmConfig.directKernelBoot` (assets download during
   setup once guest-v2 is on; edk2 fallback if missing).

## Verification done (sandbox, x86 host TCG — relative only)

- Boot copy via edk2: SSH + Docker ready **79 s**
  (guest-v1 first boot in same sandbox: 145 s; limine
  10→1 s + rc_parallel + warm host cache — do not quote
  as phone numbers).
- Direct kernel boot copy (`-kernel/-initrd`, cmdline
  `root=LABEL=/ modules=sd-mod,usb-storage,ext4,gpio_pl061,ena,gve,mana console=ttyAMA0,115200n8`):
  SSH **63 s**, Docker ready, crun runtime. ~16 s saving
  vs edk2 in sandbox; phone saving unmeasured.
- nginx:alpine run + HTTP 200 via hostfwd; hello-world run.
- `qemu-img check` clean; xz integrity via packaging.
- Phone verification still required (above).
