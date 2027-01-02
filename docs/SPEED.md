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

Prepared, toggle ready, not enabled by default:

- **Direct kernel boot** (`-kernel/-initrd/-append`, skipping
  edk2+Limine): Server-mode toggle *Direct kernel boot*
  (default off). Kernel/initramfs extracted from guest-v2,
  cmdline from limine.conf (`root=LABEL=/ ...`), assets
  pinned in DownloadConfig and downloaded at setup once
  guest-v2 is published/enabled. Fallbacks: toggle on but
  assets missing → edk2 with a Logs note; QEMU early exit
  with direct kernel → one retry via edk2. Sandbox
  measured: SSH 63 s direct vs 79 s edk2 (~16 s saving,
  relative only). The proven `-bios` path stays default
  until measured on phone. Enablement path: author
  publishes guest-v2 → flip `USE_GUEST_V2` → fresh setup
  downloads kernel assets → toggle on → cold-boot A/B
  stage timings → re-save snapshot after a direct boot
  (snapshot state is boot-path specific in practice).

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
| 2 | AVF/pKVM backend (Pixel 8+ / Dimensity 9400+ / Exynos 2500 class) | near-native: Podroid Pixel 10 boot 10 s, `docker run alpine true` 0.85 s [1][5] | Future, support-if-present: needs non-protected VM support + `MANAGE_VIRTUAL_MACHINE`/`USE_CUSTOM_VIRTUAL_MACHINE` adb grants. **Author phone: probe verdict NOT_EXPOSED** (Moto Edge 60 Pro, Android 17, Linux Terminal toggle on, feature/manager absent for third parties) — AVF route closed there; UML is the fast route (docs/UML.md) |
| 3 | Pre-pulled images in guest-v2 | first deploy skips pull entirely | **Built** (guest-v2, sandbox-verified); awaiting publish + phone test |
| 4 | crun instead of runc | container start ~2x on native [2][3]; under TCG seconds per start (est.) | **In guest-v2** (crun 1.31 default runtime, sandbox-verified); runtime heal cannot apk-install |
| 5 | Direct kernel boot | skips edk2+Limine: sandbox 63 s vs 79 s to SSH (measured, relative) | **Toggle ready** (default off, edk2 fallback on missing assets/early exit); needs guest-v2 publish, then phone A/B |
| 6 | daemon.json tuning | multi-layer pull overlap; bounded logs | **Implemented**: heal writes if absent (applies next boot, no dockerd restart); provision bakes full config |
| 7 | Limine timeout 10→1 s (+GRUB/ESP search) | ~9 s per cold boot | **Implemented + in guest-v2**: image boots via Limine, not GRUB (why phone heal said NOT_FOUND); heal handles both |
| 8 | Host networking deploy | 30 s vs 50 s at old CPU (measured once) | Option exists; re-measure at cortex-a72 |
| 9 | 1536 MB guest RAM | faster snapshot load/save, less paging; maybe slower Docker | Measure (protocol below) |
| 10 | `-nodefaults -no-user-config` | phone 193s, 253s vs 339s baseline (**measured**, 2027-01-02) | **Default ON**, toggle + early-exit auto-retry without; explicit toggle-off respected |
| 11 | kernel `quiet loglevel=3` | serial print cost only; small (est.) | **Toggle ready** (default off; cmdline heal + direct append + provision `GUEST_QUIET=1`); loses boot diagnostics in Logs |
| 12 | OpenRC/initramfs trim | seconds (est.) | Audit done vs guest-v2 image (below); safe items in provision, risky items listed verify-in-guest |
| 13 | Podroid tuning parity: iothread, `mitigations=off`, tb-size 512, mq-deadline, zram lz4 1.5x, ext4 `noatime,commit=60` (+nobarrier opt-in), overlay `metacopy=on` [5] | est. 10-30% boot/pull; mitigations 5-15% syscall-heavy [5] | **Implemented as toggles/heals** (see below); phone A/B one at a time. Disk cache mode selectable writeback (default) / writethrough / unsafe (corruption risk, labelled) |
| 14 | `--iptables=false`/`bridge=none`, userland-proxy off | container start seconds (est.) | Rejected for now: breaks `-p` publishing / localhost semantics the app relies on |
| 15 | Custom kernel + squashfs/overlay rootfs (Podroid model) | QEMU boot toward tens of seconds (est.; Podroid 33-44 s on their phones [5]) | Future: weeks, kernel pipeline + image format change. Stage-time our 330 s first (docs/COMPETITORS.md) |
| — | QEMU `microvm` machine | n/a | x86-only machine type [4]; no aarch64 equivalent |
| — | Firecracker / Cloud Hypervisor | n/a | Require KVM; unrooted phone has no `/dev/kvm` |
| 16 | UML (User-Mode Linux) backend | Podroid boot 13-18 s vs QEMU 33-41 s, CPU ~4x, no bare-container-start gain [1][5] | **Spike plan: conditional GO, experimental** — docs/UML.md. AVF NOT_EXPOSED on author phone, so UML is the fast route; phantom-process limit is the GO/NO-GO gate; GPL source obligations; no code/binary yet |

## Guest/QEMU tuning round (2027-01-02, toggles)

All Server-mode toggles, persisted; risky ones default off.
Gains are Podroid estimates until phone A/B — measure one
toggle at a time (cold boot stage timings in Logs, pull
time, cached hello-world).

- **Guest I/O tuning** (default on, heal at READY,
  runtime-only): mq-deadline scheduler on virtio-blk
  (module verified in guest-v2 kernel) + ext4 remount
  `noatime,commit=60` (noatime already in guest fstab;
  commit=60 also baked into fstab by provision).
  commit=60 can lose ~60 s metadata on hard kill; fs
  stays consistent via journal replay.
- **zram swap** (default off): one phone run 290s vs
  339s baseline, but single sample and nodefaults variance
  alone was 193-253s (>49s delta), so not defaulted on;
  needs repeated A/B. lz4, 1.5x guest RAM
  disksize with `mem_limit` 50% RAM (bounds real memory
  zram can eat), priority 100, heal at READY, idempotent.
  Compression costs emulated CPU — may help (OOM
  avoidance) or hurt; snapshot RAM grows with contents.
- **ext4 nobarrier** (default off): remount heal +
  provision `GUEST_NOBARRIER=1` fstab. Corruption risk
  if QEMU killed / battery dies. Snapshot first.
- **Overlay metacopy**: provision checks the actual
  driver after first dockerd start. Docker 29 fresh
  installs default to the containerd `overlayfs`
  snapshotter, where overlay2 storage-opts do not apply;
  only if driver is `overlay2` does provision add the
  documented `overlay2.mountopt=metacopy=on` and restart
  dockerd. Containerd snapshotter `mount_options` is
  unverified on Alpine wiring — skipped with a warning,
  not guessed. Heal template deliberately omits it.
  Check: `docker info --format '{{.Driver}} {{.DriverStatus}}'`.
  New layers only.
- **Disk cache mode**: writeback (default) /
  writethrough (safer, slower) / unsafe (fastest,
  corruption risk if killed — labelled in UI). Applies
  next VM start, both iothread and plain drive paths.
- **`-nodefaults -no-user-config -serial stdio`**
  (default ON since 2027-01-02 phone runs 193s/253s vs
  339s baseline; earlier near-zero-gain estimate was
  wrong on the Termux build/phone).
  `-serial stdio` is required: `-nodefaults` removes the
  serial backend `-nographic` attaches, else the guest
  boots blind (no Logs/stage timing). Early QEMU exit
  auto-retries without it. Snapshot cross-load
  (savevm with/without flags) untested; cold-boot
  fallback covers failure. Separate candidate:
  `-machine virt,virtio-mmio-transports=0` (we use
  virtio-PCI only), test independently.
- **quiet loglevel=3** (default off): cmdline heal +
  direct-kernel append + provision `GUEST_QUIET=1`.
  Serial print cost only; loses Logs boot diagnostics
  and stage-timing lines — turn off when debugging.

## Guest slimming audit (guest-v2 image, 2027-01-02)

Verified by reading the built guest-v2 rootfs directly
(runlevels, `/etc/apk/world`, fstab, module tree), not
guessed. Runlevels: sysinit devfs/dmesg/hwdrivers/mdev;
boot acpid, bootmisc, cloud-getty, dockdroid-ssh-key,
docker, hostname, hwclock, modules, networking, sshd,
swap, sysctl, syslog; default chronyd, networking, sshd.
World includes alpine-base, chrony, dhcpcd, doas, docker,
docker-cli-compose, dosfstools, e2fsprogs(+extra), crun,
findmnt, limine-efi-*, linux-virt, mount, nvme-cli,
openssh, sgdisk, sudo, tzdata, cloud-utils-growpart.
apk cache already empty; no man/doc trees.

Done in provision (next image build):

- `rc-update del swap boot` (no swap partition; zram is
  manual swapon at READY).
- `rc_tty_number=12` → 1 (one serial console).
- `apk del cloud-utils-growpart e2fsprogs-extra findmnt
  doas` after the grow step (provision-only tools; doas
  duplicates sudo; e2fsprogs stays for fsck).
- Clear apk cache/tmp, truncate build logs.

Kept deliberately: acpid (ACPI powerdown — Stop VM),
chronyd (clock after snapshot resume, default runlevel),
hwdrivers/modules (virtio), syslog,
dhcpcd (slirp DHCP/DNS), tzdata, limine-efi (bootloader
updates), mount/e2fsprogs (fsck, ESP temp-mount heals).

Verify-in-guest before removing (listed, not done):
nvme-cli, sgdisk, dosfstools, limine-efi-updater (small;
rebuild tooling may expect them); hwdrivers trim /
initramfs module trim via mkinitfs features (usb-storage,
ena/gve/mana cloud NIC modules in cmdline are dead weight
on virtio-only, but a bad initramfs = unbootable guest
with no recovery UI — only with a boot-tested image);
cloud-getty vs plain getty; dhcpcd vs udhcpc. Measure
with `rc-status`, `lsmod`, `du` in Terminal first.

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

## OpenRC->READY gap (author boot 2027-01-02)

Measured: QEMU 0s, edk2 0.3s, kernel 28.8s, initramfs
28.9s, OpenRC 40.5s, READY 339s. Firmware+kernel are only
~40s; the 298s gap is OpenRC services + sshd + dockerd/
containerd + first Docker API answer under TCG, plus
restart-unless-stopped containers coming back.

Why sshd/dockerd stages were missing: Alpine OpenRC says
"Starting OpenSSH server" / "Starting Docker Daemon",
which the old patterns did not match, and sshd's
"Server listening" goes to syslog, not serial. Patterns
fixed; guest-v2 provision also adds a serial marker
service after sshd+docker and sshd UseDNS/GSSAPI off.

Heals do NOT block READY: they launch after READY is set
(scope.launch in pollDockerReady). They are now
timestamped as their own stage (HEALS_DONE).

Probe cost hypothesis: the old poller ran a full SSH
session + `docker info` every 5-15s from QEMU launch.
Before sshd listens that is refused host-side (cheap),
but once sshd is up each probe burns emulated CPU
(handshake/auth/docker CLI) on the same 2 vCPUs dockerd
is starting on. New pacing: 2s TCP banner checks until
sshd answers (no auth), then full probes every 10s with
a fail-fast socket test + `docker version` instead of
`docker info`. New stages SSH_REACHABLE / SSH_AUTH /
DOCKER_API split the gap on the next phone boot; if
SSH_AUTH is early and DOCKER_API late, dockerd/containerd
+ container restart is the cost, not SSH.

## Shutdown (author 2027-01-02: stop time very high)

Stop path: QMP ACPI system_powerdown, wait up to 60s
grace (ShutdownPolicy), then destroy() + 3s +
destroyForcibly. So worst case is ~63s+ by design when
the guest does not finish clean shutdown in grace; exit
is polled every 250ms, so a clean guest exits as soon as
it powers off. Inside the guest OpenRC stops services
(rc_parallel=YES also parallelises shutdown): dockerd
stop waits for containers (default 10s stop grace each,
stretched under TCG; live-restore means containers are
not stopped by dockerd itself), then sshd/networking/
chronyd/syslog, filesystem sync/unmount. New daemon
templates set shutdown-timeout 5 (guest-v2/heal when
daemon.json absent; existing images keep theirs).
Stop timer on Dashboard + [stop +Xs] Logs lines show
duration and outcome (clean vs grace-expired-killed) —
that distinguishes guest-slow from grace-waiting.
Snapshot is not a shutdown shortcut: savevm writes ~RAM
to qcow2 (minutes) and resume reverts disk to save
point; powerdown remains the clean stop.


## Phone A/B 2027-01-02 + OpenRC trim

Author phone, cold boot, Boot time card: baseline READY
339s (OpenRC 40.5s); zram only 290s; nodefaults only
193s, then 253s with finer stages (edk2 0.3, kernel 26.1,
OpenRC 31.9, sshd banner 180.9, SSH login 200.0, Docker
API/READY 253.0, heals done 270.6); stop 58s clean ACPI.
Earlier manual baseline: VM 349s, SSH/Docker 410s.

Decisions: nodefaults default ON (both runs beat
baseline, fallback retry retained). zram stays default
OFF (single 49s delta inside 60s run variance; CPU +
snapshot cost; repeat A/B to revisit).

OpenRC audit of shipped guest rootfs: rc_parallel was
commented out, rc_tty_number=12, swap+cloud-getty in
boot, sshd/networking duplicated in default, Docker
init retry TERM/60/KILL/10 (matches 58s stop),
rc_timeout_stopsec default 90. Heal (GuestOpenRcTrim,
after READY, next boot/stop) + provision now:
rc_parallel=YES, rc_tty_number=1, rc_timeout_stopsec=30,
remove swap/cloud-getty, ensure networking/ssh-key/sshd/
docker in boot, drop default duplicates (chronyd kept
in default), DOCKER_RETRY=TERM/25/KILL/5, daemon.json
shutdown-timeout 5 insert/replace, sshd host keys
ed25519 only. Sandbox QEMU 8.2.2, guest-v1 copy, 2 vCPU/2048MB
(**sandbox, not phone**): baseline docker-ready 148.4s
(sshd 131.6, stop 26.0s) and 133.2s (sshd 114.9, stop
24.4s); after heal + nodefaults 128.1s (sshd 110.7,
stop 20.7s) and 131.1s (sshd 114.8, stop 19.3s).
Modest sandbox gain, within variance for boot, clearer
for stop; phone retest of the trim is still required.
