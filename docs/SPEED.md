# Speed: why boot/deploy are slow, and what actually helps

Measured on the author's phone (unrooted, TCG, 2048 MB guest):
cold boot to READY ~330 s; `hello-world` pull+run 97 s, cached
30.7 s at `-cpu cortex-a72 -smp 2`. See docs/MEASUREMENTS.md.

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

- **Snapshot/resume (biggest win, estimate).** Dashboard → *Save
  snapshot* when READY (`savevm`, internal qcow2 snapshot), then
  *Resume snapshot* next start (`-loadvm`). Restores RAM+device
  state instead of booting; Docker should answer in well under a
  minute (**estimate, needs phone measurement**). Costs: saving
  pauses the VM while ~guest-RAM state (~2 GB) is written into the
  qcow2; resume restores containers and guest clock to save time
  (clock steps forward when NTP syncs); dynamic port forwards
  added at runtime are not in the snapshot (built-in 2222/8080 and
  saved forwards are re-applied from the command line). If
  `-loadvm` fails, the app falls back to one cold boot and logs it.
  Explicit button only, never automatic. Marker is deleted when a
  fresh guest image is provisioned.
- `-cpu cortex-a72 -smp 2` (measured fastest), `tb-size=256`
  translation cache, `cache=writeback`, virtio-rng (no entropy
  stall), readiness poll backoff capped at 15 s so READY is
  detected within one interval of Docker answering.
- `-boot menu=off,splash-time=0`: asks firmware for no
  interactive boot menu/splash pause (syntax per QEMU docs).
  Honest caveat: splash-time is documented as applying with
  `menu=on`, and edk2 may ignore both — this guarantees no
  firmware prompt wait if honoured, and may save nothing.
- GRUB menu timeout trimmed to 1 s (provision script for new
  images; runtime heal at READY for existing images,
  `GuestGrubTimeout` — in-place sed only, never regenerates
  grub.cfg). 1 s not 0 keeps a menu-interrupt recovery window.
  Saves the countdown's real-time seconds per cold boot.
- Guest: `rc_parallel="YES"` in provision script (guest-v2 image;
  saving unmeasured).

Stage-cost estimate (unmeasured): the edk2 firmware stage
under TCG is likely tens of seconds of the ~330 s, GRUB itself
only its menu countdown (seconds, now 1 s) plus kernel load;
the rest is kernel/OpenRC/Docker. Direct kernel boot would
skip edk2+GRUB entirely; snapshot resume skips all of it.
Measure by timestamping Logs lines (firmware banner → GRUB →
kernel → READY) on the phone before optimising further.

Prepared, not enabled:

- **Direct kernel boot** (`-kernel/-initrd/-append`, skipping
  edk2): code path behind `VmConfig.directKernelBoot` (default
  off, falls back to edk2 if assets missing). Only saves the
  firmware stage — seconds to tens of seconds of ~330 s
  (**estimate**) — and needs kernel+initramfs matching the guest
  image as separate guest-v2 Release assets plus correct `root=`.
  The proven `-bios` path stays default until measured on phone.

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
  entirely. Cost: guest image grows by the layers
  (nginx:alpine ~20 MB in qcow2, estimate). Implemented as a
  provision-script option; needs a guest-v2 image build+release.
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
