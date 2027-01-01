# Speed: why boot/deploy are slow, and what actually helps

Measured on the author's phone (unrooted, TCG, 2048 MB guest):
cold boot to READY ~330 s; `hello-world` pull+run 97 s, cached
30.7 s at `-cpu cortex-a72 -smp 2`; **snapshot resume to
READY under a minute (phone-verified 2027-01-01)**.
See docs/MEASUREMENTS.md.

## The ceiling

Without `/dev/kvm` (unrooted phones), QEMU TCG translates every
guest instruction in software. That dominates everything: firmware,
kernel, OpenRC, Docker daemon, image pulls. **Rewriting the app in
Rust would not help** — the Kotlin app only launches QEMU and talks
SSH; QEMU itself is already native C. The only order-of-magnitude
boot fix is hardware virtualisation (KVM/AVF), which needs root or
specific devices, or avoiding boot altogether (snapshot resume).

## Boot

### The edk2 "errors" in Logs are harmless

Early Logs lines like these (author screenshot 2027-01-01) are
expected firmware noise, not failures — boot proceeds past all
of them:

- `ArmTrngLib could not be correctly initialized` — edk2's ARM
  true-random library found no hardware TRNG. The guest still
  gets entropy from virtio-rng.
- `Error: Image at ... start failed: Not Found / Unsupported /
  Aborted` — optional UEFI drivers/applications in the firmware
  image probing for hardware/features this VM does not have.
- `Tpm2SubmitCommand - Tcg2 - Not Found`,
  `Tpm2GetCapabilityPcrs fail!` — no TPM device is attached
  (deliberately; nothing here needs measured boot).
- `ConvertPages: Incompatible memory types...` — edk2 memory-map
  warning while handing over to the bootloader.

The ANSI bracket garbage after them was GRUB's menu rendering
(cursor addressing/colours) shown raw; the Logs tab now strips
ANSI for display (raw bytes remain in `files/vm/qemu.log`).

Implemented:

- **Snapshot/resume (biggest win, phone-verified <60 s).** Dashboard → *Save
  snapshot* when READY (`savevm`, internal qcow2 snapshot), then
  *Resume snapshot* next start (`-loadvm`). Restores RAM+device
  state instead of booting; Docker should answer in well under a
  minute (**measured: under a minute, 2027-01-01**). Costs: saving
  pauses the VM while ~guest-RAM state (~2 GB) is written into the
  qcow2; resume restores containers and guest clock to save time
  (clock steps forward when NTP syncs); dynamic port forwards
  added at runtime are not in the snapshot (built-in 2222/8080 and
  saved forwards are re-applied from the command line). If
  `-loadvm` fails, the app falls back to one cold boot and logs it.
  Explicit button only, never automatic. Marker is deleted when a
  fresh guest image is provisioned.
- `-cpu cortex-a72 -smp 2` (measured fastest), `tb-size=512`
  at >=2048 MB guest RAM (256 below; Podroid parity, RAM
  tradeoff — phone-measure), per-disk QEMU **iothread**
  (Server-mode toggle, default on, early-exit fallback to
  no-iothread), guest **`mitigations=off`** (toggle, heal +
  provision + direct-kernel append; Podroid reports 5-15%
  syscall-heavy, unmeasured here), `cache=writeback`,
  virtio-rng (no entropy stall), readiness poll backoff
  capped at 15 s so READY is detected within one interval
  of Docker answering.
- Boot stage timing in Logs (`[boot +12.3s] …` firmware /
  bootloader / kernel / initramfs / OpenRC / sshd / dockerd
  / READY) so the ~330 s cold boot can be split by stage
  on the phone before further tuning. See docs/SERVER.md
  for server-mode features built on this.
- `-boot menu=off,splash-time=0`: asks firmware for no
  interactive boot menu/splash pause (syntax per QEMU docs).
  Honest caveat: splash-time is documented as applying with
  `menu=on`, and edk2 may ignore both — this guarantees no
  firmware prompt wait if honoured, and may save nothing.
- Bootloader menu timeout trimmed to 1 s. The guest image
  actually boots via **Limine** (ESP at `/boot`,
  `/boot/limine/limine.conf`, stock `timeout: 10` — verified
  2027-01-01; there is no GRUB config, which is why the heal
  reported NOT_FOUND on the phone). Provision script and the
  runtime heal (`GuestGrubTimeout`, in-place sed only) now
  handle Limine and GRUB. 1 s not 0 keeps a menu-interrupt
  recovery window. Saves ~9 real-time seconds per cold boot.
- Guest: `rc_parallel="YES"` in guest-v2, with the ssh-key
  installer fixed to modprobe/wait for fw_cfg (parallel boot
  otherwise races module loading and SSH key install fails —
  verified). Sandbox boot to SSH+Docker 79 s vs 145 s for
  guest-v1 first boot (host cache differs; relative only).

Stage-cost estimate (unmeasured): the edk2 firmware stage
under TCG is likely tens of seconds of the ~330 s, GRUB itself
only its menu countdown (seconds, now 1 s) plus kernel load;
the rest is kernel/OpenRC/Docker. Direct kernel boot would
skip edk2+GRUB entirely; snapshot resume skips all of it.
Measure by timestamping Logs lines (firmware banner → GRUB →
kernel → READY) on the phone before optimising further.

Prepared, not enabled:

- **Direct kernel boot** (`-kernel/-initrd/-append`, skipping
  edk2+Limine): code path behind `VmConfig.directKernelBoot`
  (default off, falls back to edk2 if assets missing).
  Kernel/initramfs extracted from guest-v2, cmdline from
  limine.conf (`root=LABEL=/ ...`), assets pinned in
  DownloadConfig and downloaded at setup once guest-v2 is
  published/enabled. Sandbox measured: SSH 63 s direct vs
  79 s edk2 (~16 s saving, relative only). The proven
  `-bios` path stays default until measured on phone.

Evaluated, not done:

- edk2 boot timeout / BootOrder via fw_cfg or NVRAM vars: the
  bundled firmware is used via `-bios` (read-only, no persistent
  NVRAM varstore), so BootOrder/timeout variables cannot be set
  without switching to pflash code+vars images and shipping a
  pre-seeded vars file — unproven on phone and risky (a bad
  BootOrder can make the guest unbootable with no UI to fix it).
  Deferred; direct kernel boot bypasses the stage entirely.
- `-machine virt,gic-version=3`: unmeasured, guest-compat risk.
- `mem-prealloc`: touches all guest RAM at start, likely slower
  start + more memory pressure (QEMU RSS already 2573 MB).
- Balloon device: reclaims RAM, not a speed feature.
- `aio=native/io_uring`: not in the Termux QEMU build (checked).
- Skipping fsck: rejected; unclean shutdowns should check.

## Deploy

Image pull is the main cost; layer cache already persists in the
guest disk, so redeploying the same image is the cached time.

- **Pre-pulled images in guest-v2 (biggest deploy win).**
  `PREPULL_IMAGES="nginx:alpine hello-world"` at provision time
  bakes layers into the image; first deploy then skips the pull
  entirely. Cost: guest download grows 171.9 MB → 278.7 MB.
  **Built into guest-v2** (2027-01-01, sandbox-verified);
  awaiting author publish + phone test — docs/GUEST-V2.md.
- Compose pulls run in parallel by default in Docker Compose.
- Prefer alpine/small variants (`nginx:alpine`, not `nginx`):
  fewer bytes to pull and unpack under emulation.
- `--network=host` deploy measured 30 s cached vs 50 s bridge at
  `-cpu max` (single measurement, old CPU model); bridge
  `-p 8080:80` stays default. Re-measure at cortex-a72 before
  changing defaults.
- Registry mirror: `REGISTRY_MIRROR` provision option writes
  daemon.json. Only helps if a mirror is genuinely faster from
  the phone network; unmeasured, off by default. An in-app
  setting was not added (needs daemon restart + validation;
  revisit if a mirror proves useful).


## Ranked options (researched 2027-01-01)

Expected gains are **estimates** unless marked measured.
TCG instruction translation dominates, so anything that
avoids executing guest code (snapshot, pre-pull, fewer
daemons) beats tuning how guest code executes.

| # | Option | Expected gain (est.) | Status |
|---|--------|----------------------|--------|
| 1 | Snapshot resume | ~330 s → <60 s (**measured**) | Done, phone-verified |
| 2 | AVF/pKVM backend (Pixel 8+ / Dimensity 9400+ / Exynos 2500 class) | near-native: Podroid Pixel 10 boot 10 s, `docker run alpine true` 0.85 s [1][5] | Future, support-if-present: needs non-protected VM support + `MANAGE_VIRTUAL_MACHINE`/`USE_CUSTOM_VIRTUAL_MACHINE` adb grants. **Author phone (Moto Edge 60 Pro, Dimensity 8350 Extreme, Android 17) unlikely** — below the reported D9400+ line; run AVF probe first (docs/COMPETITORS.md) |
| 3 | Pre-pulled images in guest-v2 | first deploy skips pull entirely | **Built** (guest-v2, sandbox-verified); awaiting publish + phone test |
| 4 | crun instead of runc | container start ~2x on native [2][3]; under TCG seconds per start (est.) | **In guest-v2** (crun 1.31 default runtime, sandbox-verified); runtime heal cannot apk-install |
| 5 | Direct kernel boot | skips edk2+Limine: sandbox 63 s vs 79 s to SSH (measured, relative) | Assets extracted + pinned, off by default; enable after phone measurement |
| 6 | daemon.json tuning | multi-layer pull overlap; bounded logs | **Implemented**: heal writes if absent (applies next boot, no dockerd restart); provision bakes full config |
| 7 | Limine timeout 10→1 s (+GRUB/ESP search) | ~9 s per cold boot | **Implemented + in guest-v2**: image boots via Limine, not GRUB (why phone heal said NOT_FOUND); heal handles both |
| 8 | Host networking deploy | 30 s vs 50 s at old CPU (measured once) | Option exists; re-measure at cortex-a72 |
| 9 | 1536 MB guest RAM | faster snapshot load/save, less paging; maybe slower Docker | Measure (protocol below) |
| 10 | `-nodefaults -no-user-config` | removes default VGA/USB/etc probing; seconds (est.) | Not implemented: unproven on arm `virt` + `-nographic` serial; a missing default device could break console/boot. Test in sandbox QEMU first |
| 11 | kernel `quiet loglevel=3` | serial print cost only; small (est.) | Not implemented: loses boot diagnostics in Logs; revisit if direct-kernel |
| 12 | OpenRC/initramfs trim (hwdrivers, usb modules) | seconds (est.) | Guest-v2 audit: `rc-status`, `lsmod`; do not blindly disable — networking/docker deps already bit once |
| 13 | Podroid QEMU tuning parity: per-disk `iothread`, `mitigations=off`, tb-size 512 at ≥2 GB, `elevator=mq-deadline`, zram lz4 1.5x RAM, ext4 `noatime,commit=60,barrier=0`, overlay `metacopy=on` [5] | est. 10-30% boot/pull; mitigations alone 5-15% syscall-heavy [5] | Not implemented: adopt one at a time, phone-measured. iothread = device-model change, sandbox-test first. `cache=unsafe` still rejected (corruption on kill) |
| 14 | `--iptables=false`/`bridge=none`, userland-proxy off | container start seconds (est.) | Rejected for now: breaks `-p` publishing / localhost semantics the app relies on |
| 15 | Custom kernel + squashfs/overlay rootfs (Podroid model) | QEMU boot toward tens of seconds (est.; Podroid 33-44 s on their phones [5]) | Future: weeks, kernel pipeline + image format change. Stage-time our 330 s first (docs/COMPETITORS.md) |
| — | QEMU `microvm` machine | n/a | x86-only machine type [4]; no aarch64 equivalent |
| — | Firecracker / Cloud Hypervisor | n/a | Require KVM; unrooted phone has no `/dev/kvm` |
| 16 | UML (User-Mode Linux) backend | Podroid measured ~2.5x boot, 2-4x CPU, no bare-container-start gain [1][5] | Spike candidate: arm64 UML is an out-of-tree port (zalexdev), experimental; phantom-process limit, not a sandbox, GPL kernel binary. Realistic route on author phone if AVF probe fails |

Docker notes: overlay2 is the default storage driver on
modern kernels — confirm with `docker info --format
'{{.Driver}}'` in Terminal; do not pin/change it in
daemon.json (changing orphans existing images). Containerd
is already dockerd's runtime layer; bypassing dockerd
(containerd/nerdctl only) would lose the Docker API/Compose
the app uses. Build cache already persists in the guest
disk; small alpine-based images remain the cheapest deploy.

Sources:
[1] Podroid backends (AVF/pKVM device list, permission
grants, UML): https://extv.github.io/Podroid/guide/backends.html
[2] crun vs runc homelab benchmark (~52 ms vs ~98 ms start):
https://blog.gntech.me/posts/2026-06-16-container-runtimes-runc-vs-crun-docker/
[3] Mirantis crun support/performance:
https://www.mirantis.com/blog/mirantis-container-runtime-boosts-performance-with-support-for-crun/
[4] QEMU microvm docs (i386 machine):
https://github.com/qemu/qemu/blob/master/docs/system/i386/microvm.rst
[5] Podroid performance/tuning + measurements; full competitor
study incl. AVF probe design and author-device assessment:
docs/COMPETITORS.md, https://extv.github.io/Podroid/guide/performance.html
Alpine cloud image layout (kernels in /boot on rootfs, small
ESP at /boot/efi): https://repos.pyro1121.com/p/alpine/alpine/cloud/alpine-cloud-images/blob/8cf9ac20a67bd17672e82adb09f45655f7c09233/CONFIGURATION.md

## Phone measurement steps (please report back)

1. Cold boot: Start VM → time to green READY. (Baseline ~330 s.)
2. Snapshot: at READY tap *Save snapshot*, note time + any error
   in Logs; Stop VM; *Resume snapshot* → time to green READY;
   deploy nginx again and open :8080; check guest clock
   (`date` via SSH/terminal) after a few minutes.
3. Compose: deploy the example, note pull+start time; Compose
   down; deploy again (cached) and note time.
4. Optional: 1536 MB vs 2048 MB guest RAM boot/deploy comparison
   (needs config change; only if memory pressure is suspected).
