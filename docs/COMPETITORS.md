# Competitors: Podroid, Pockr, Droid-Containers

Researched 2027-01-01 for the v2.1 speed round. Question: how do
similar "Docker/Linux on Android, no root" apps get speed, and
what can DockDroid adopt?

## TL;DR

- **Podroid** is the mature reference: same Alpine-in-a-VM idea,
  three backends (QEMU TCG everywhere, AVF/pKVM near-native on
  supported Pixels/MediaTek flagships, experimental UML
  2-4x faster than QEMU on other phones), custom kernel,
  squashfs+overlay rootfs, direct kernel boot, heavy TCG tuning.
  Its QEMU boot-to-ready is 33-44 s on their test phones vs our
  ~330 s cold boot — different phones and guest, but the gap says
  our guest/boot path, not just TCG, is worth attacking.
- **Pockr** is architecturally closest to DockDroid (QEMU jniLibs
  + Alpine + Docker) but archived/merged into Linxr. Lessons:
  direct kernel boot from bundled assets, host networking,
  DNS-over-TCP. We already do equivalents or better (bridge
  networking with `-p`, DNS proxy, snapshot resume).
- **Droid-Containers** skips the VM: proot user-space containers.
  Fast start, weak isolation (no namespaces, shared ports/kernel).
  Not a route for DockDroid's "real Docker Engine" promise, but
  proof users value instant start and templates.
- **Author device update (Moto Edge 60 Pro, Dimensity 8350
  Extreme, Android 17): Developer options DOES show "Linux
  development environment — (Experimental) Run Linux
  terminal on Android" (author screenshot 2027-01-01,
  toggle off), so AVF/pKVM is present despite the 8350
  being below the reported 9400+ line.** Probe result
  2027-01-02 (toggle ON): feature=false, manager=false,
  capabilities=null, apexVirt=true, nodes=[], grants=false
  — system AVF stack present (Linux Terminal) but **not
  exposed to third-party apps** on this ROM; adb grants
  cannot declare the feature or register the manager.
  AVF backend is closed for her phone unless a grant
  experiment + re-probe surprises; UML and QEMU/guest
  tuning are the routes. See "Author device assessment".
- **Licence warning:** Podroid is GPL-2.0. Ideas and facts are
  fine to learn from; copying code, kernel config files, scripts
  or assets into DockDroid (MIT) would make the combined work
  GPL-2.0. Do not copy. See "Licensing" below.

## Podroid (ExTV/Podroid)

4,108 stars, 31 releases, created 2026-03-16, GPL-2.0 [1].
Alpine guest (3.24) with Podman + Docker + LXC pre-installed,
X11 desktop viewer, full xterm-256color terminal (Termux
terminal components), USB passthrough, SSH, TCP+UDP port
forwarding, Downloads-folder sharing [1][2].

### Architecture

- **Custom Linux 7.3 kernel** built from scratch: netfilter,
  bridge, overlayfs, veth, IPVS, VXLAN, IPsec, cgroup v2,
  binfmt_misc built in (not modules) [2][3]. Built-in drivers
  avoid module-load stalls and initramfs driver hunting.
- **Rootfs split:** read-only compressed **squashfs** base
  (`/dev/vdb`, shipped in APK, never written) + persistent
  **ext4 overlay** upper (`/dev/vda`, user-sized). A tiny
  initramfs mounts both with overlayfs and `switch_root`s into
  OpenRC [3]. Updates ship as new APK; user data survives.
  Contrast DockDroid: one 10 GiB qcow2 downloaded on first run,
  distro kernel via Limine/edk2.
- **Direct kernel boot** on QEMU: kernel + tiny initramfs +
  squashfs extracted from APK assets; no firmware/bootloader
  stage [2]. This is the single biggest structural boot
  difference vs our edk2+Limine path.
- **Host/guest channels:** five sockets — PTY to virtio-console
  `hvc0` (terminal), `hvc1` resize signals, serial `ttyAMA0`
  boot log with boot-stage detection, `hvc2` guest→Android
  bridge (notifications, port-forward requests from inside) [2].
  DockDroid uses SSH for control + serial log tail; a virtio-
  console control channel would remove SSH from the boot path.
- Foreground service + WakeLock, arm64 only, 16 KB page-aligned
  native binaries [3].

### QEMU backend tuning (all default-on)

From their performance page [4]:

| Measure | Buys |
|---|---|
| `-cpu max,pauth-impdef=on` | all host extensions; up to ~50% on PAuth-heavy code |
| `-accel tcg,thread=multi` | one host thread per vCPU (we do this) |
| `tb-size=256` (<2 GB) / `512` (≥2 GB) | fewer TB re-translations (we use 256) |
| **per-disk `iothread`** | dedicated virtio-blk I/O thread; "largest single win for image pull/extraction" |
| **`mitigations=off`** kernel cmdline | 5-15% syscall-heavy; safe under TCG (speculation can't cross emulated ISA) |
| `elevator=mq-deadline` | virtio-blk request merging |
| **ZRAM lz4 swap 1.5x RAM** | OOM headroom at near-zero I/O cost |
| ext4 `noatime,commit=60,barrier=0` | less metadata write amplification |
| overlayfs `metacopy=on` | faster image-layer application |

Note `-cpu max` vs our measured `cortex-a72` win (30.7 s vs
50 s cached hello-world): different phone/guest/workload.
Re-measure `max,pauth-impdef=on` on the author's phone before
changing; our measurement stands until contradicted on-device.

Measured (their phones, median of 3) [4][5]: Nothing Phone (1)
Android 15, 4 vCPU/2 GB: QEMU boot 33-41 s, UML 13-18 s,
`docker run` shell loop 19.7 s QEMU / 7.4 s UML, container
start only (`alpine true`) 7.6 s / 8.2 s (no UML gain).
Pixel 10 Pro XL: boot QEMU 44 s / UML 36 s / **AVF 10 s**;
warm `npm install express` 25.7 / 20.6 / **1.9 s**;
`docker run --rm alpine true` 9.1 / 8.4 / **0.85 s**.

Why is their QEMU boot ~40 s and ours ~330 s? Hypotheses, in
likely order: (1) direct kernel boot, no edk2/Limine; (2) custom
lean kernel, built-in drivers, no module probing; (3) squashfs
base + overlay vs qcow2 COW on flash; (4) leaner service set —
"ready" may not wait for dockerd the way ours does; (5) faster
test phones (Pixel 10 Pro XL, Nothing Phone 1 vs Dimensity
8350); (6) iothread + mitigations=off + tb-size=512. Worth a
phone-side stage-timing comparison before assuming TCG is all
of it.

### AVF backend (Android Virtualization Framework / pKVM)

- AVF is Android's system hypervisor: `VirtualizationService`
  manages **crosvm** instances per VM; guests boot from
  kernel+initrd or bootloader plus raw/composite disk images
  passed as file descriptors; host↔guest via **vsock** [6][7].
- Podroid: Settings → Backend Auto/AVF/QEMU/UML. Auto probes
  four conditions: (1) `android.software.virtualization_framework`
  feature, (2) `MANAGE_VIRTUAL_MACHINE` granted, (3)
  `USE_CUSTOM_VIRTUAL_MACHINE` granted, (4) **non-protected VM**
  support advertised. Any failure → QEMU fallback with the
  reason shown in UI [8].
- Permissions are development-mode, not in system UI: one-time
  `adb shell pm grant <pkg> android.permission.MANAGE_VIRTUAL_MACHINE`
  and `...USE_CUSTOM_VIRTUAL_MACHINE` (or Shizuku `rish`).
  Persist across reboots/updates, lost on uninstall [8].
  AOSP confirms: APIs are `@SystemApi` (API 34+), permission
  privileged-only on Android 14, preinstalled apps on 15,
  adb-grantable for development on both [9].
- **Non-protected is the gate.** Protected VMs only boot
  signed/measured payloads (pvmfw); a general Alpine image
  cannot run protected. Devices advertising only protected
  VMs fall back to QEMU; no app-side workaround [8].
- Device list per Podroid: Pixel 8/8a/9/9 Pro/9 Pro XL/10
  series and other pKVM devices [8]. Broader reporting:
  non-protected VM support exists on Tensor G1+, **Dimensity
  9400+ or later**, Exynos 2500; **no Snapdragon** (protected
  only, Gunyah) [10].
- AVF differences vs QEMU in Podroid: TCP+UDP forwards both,
  vCPU 1 or all-cores with automatic step-down retry (Tensor
  G3/G4 secondary-CPU bringup bug), no USB passthrough (no QMP
  channel), Downloads sharing via in-process 9p over vsock
  instead of virtio-9p [8].
- Diagnostic: Settings → About → AVF diagnostic checks feature
  flag, permissions, `/apex/com.android.virt`, AVF service,
  kernel hypervisor capabilities [8]. Model for our probe below.

### UML backend (experimental)

- User-Mode Linux: guest kernel compiled as an ordinary Android
  process; guest code runs **natively**, syscalls intercepted
  (ptrace/seccomp). No root, no permission, any arm64
  Android 8+ [8].
- Upstream Linux does **not** support UML on arm64 [11];
  Podroid builds on zalexdev's arm64 UML port (38 commits on
  Linux 7.2-rc4, `ARCH=um SUBARCH=arm64`, clang cross-build;
  dockerd overlay2/cgroup v2 verified by its author, passt
  networking, modules, bionic+glibc) [12]. That port's licence
  is the kernel's GPL-2.0 (with syscall note) — shipping a UML
  kernel binary triggers GPL source obligations like QEMU.
- Measured 2-4x vs QEMU CPU-heavy, ~2.5x boot, **no gain for
  bare container start** [4][5].
- Limitations: no USB; every guest process is an Android
  process → Android 12+ phantom-process limit can kill
  container-heavy workloads (Developer options "Disable child
  process restrictions" on 14+ lifts it); not a security
  sandbox (guest runs with app privileges); shutdown 15-30 s;
  different kernel/`vec0` interface; untested 16 KB pages and
  old kernels; first-run compatibility test + automatic
  fallback to Auto backend on crash/>120 s boot, same disk
  reused [8].

### Author device assessment: Moto Edge 60 Pro

Device: Motorola Edge 60 Pro, Dimensity 8350 Extreme
(4x Cortex-A715 + 4x A510, Mali-G615), launched Android 15,
now Android 17 (author-reported).

- Non-protected VM support is reported for **Dimensity 9400+
  or later** [10]. The 8350 is an 8-series part below that
  line. MediaTek's AVF path is GenieZone (`/dev/gzvm`), a
  separate backend under the framework from pKVM; support
  must be established per exact device/ROM, not inferred
  from "MediaTek" [13]. DroidVM (root) lists GenieZone
  devices as Dimensity 9000+ [14] — again above 8350.
- Android version is not the gate: AVF APIs exist since
  Android 14 [9], but OEM/SoC enablement decides; a phone
  updated to Android 17 does not gain a hypervisor its
  firmware/ROM didn't enable.
- **Update 2027-01-01: the "Linux development
  environment" toggle IS present** in Developer options
  (author screenshot, toggle off), so Motorola/MediaTek
  did enable AVF in the Android 17 build for the system
  Terminal app.
- **Probe result 2027-01-02 (toggle ON, sdk 37):**
  `feature=false manager=false capabilities=null
  nonProtected=false protected=false apexVirt=true
  nodes=[] grants manage=false custom=false`, no probe
  exception notes — i.e. the manager class loaded and
  `getSystemService(Class)` returned null. Probe strings
  verified against AOSP: class
  `android.system.virtualmachine.VirtualMachineManager`,
  feature `android.software.virtualization_framework`
  (`FEATURE_VIRTUALIZATION_FRAMEWORK`), capability bits
  1/2, documented lookup `getSystemService(Class)`; there
  is no public service-name constant [9]. So this is not
  a probe typo. Interpretation: Motorola/MediaTek ship
  the AVF stack (`/apex/com.android.virt`, Linux Terminal
  — a non-protected custom VM for the privileged system
  Terminal app) without declaring the feature or
  registering the manager for third-party apps.
  `feature=false` is therefore definitive for the
  Podroid-style third-party route on this ROM: Podroid's
  own step 1 says no feature line = AVF not available,
  and its Auto probe requires feature + both grants +
  non-protected [8]. The two adb grants only authorise
  an app where AVF is already exposed (AOSP: privileged
  Android 14, preinstalled 15, adb-grantable for
  development [9]); they cannot create the feature
  declaration or service registration. `nodes=[]` is
  weak evidence (SELinux can hide `/dev/gzvm` etc. from
  an app sandbox). Cheap experiment, not a plan:
  `adb shell pm list features | grep virtualization`,
  `adb shell getprop ro.boot.hypervisor.vm.supported`,
  try both `pm grant`s, re-probe; if feature stays
  false, closed. Probe v2 logs every step (service name,
  candidate names, direct-constructor diagnostic,
  raw hypervisor props, permission definitions,
  exceptions) and reports verdict `NOT_EXPOSED`.
- UML has no such gate (any arm64, no permission) and is
  therefore the realistic near-native-ish route for her
  phone, with phantom-process and sandbox caveats.
- Quick manual checks she can do today: Developer options →
  look for "Linux development environment" toggle (present
  only with AVF non-protected support); or
  `adb shell pm list features | grep virtualization` and
  `adb shell getprop ro.boot.hypervisor.vm.supported`
  (empty = no non-protected VMs [10]).

### Tiny in-app AVF capability check (design)

Goal: one Dashboard/Logs line, no VM started, no permission
needed to *detect*. Implement as `vm/AvfProbe.kt` + unit
tests for the decision logic; display in Logs header or a
small "Backend" line on Dashboard. compileSdk 35 already
covers the API 34 classes; guard with `SDK_INT >= 34` and
reflection-free direct calls inside the guard (minSdk 26).

Checks, in order, each logged with pass/fail + reason:

1. `packageManager.hasSystemFeature("android.software.virtualization_framework")`
   (works any API level, false <34 [9]).
2. API ≥34: `getSystemService(VirtualMachineManager::class.java)`
   non-null; `capabilities` bitmask →
   `CAPABILITY_NON_PROTECTED_VM` / `CAPABILITY_PROTECTED_VM`
   [9]. Note: these are `@SystemApi`; on some builds calling
   without the permission may throw `SecurityException` —
   catch and report "present but permission-gated" rather
   than crashing. (Verify on phone; AOSP sample calls it
   directly [9].)
3. Permission state: `checkSelfPermission(MANAGE_VIRTUAL_MACHINE)`
   and `USE_CUSTOM_VIRTUAL_MACHINE` (declare both in manifest
   with `tools:ignore` if lint complains; declaring is required
   for `pm grant` to stick).
4. `/apex/com.android.virt` exists (Podroid diagnostic parity [8]).
5. Properties via `SystemProperties` reflection or
   `getprop` exec fallback: `ro.boot.hypervisor.vm.supported`,
   `ro.boot.hypervisor.protected_vm.supported` [10].
6. Hypervisor nodes existence (stat only, no open):
   `/dev/kvm`, `/dev/gzvm`, `/dev/gunyah` — existence hints
   at backend family; opening needs root/AVF [14].

Output verdict enum: `AVF_READY` (feature + non-protected +
both grants), `AVF_NEEDS_GRANTS` (feature + non-protected,
grants missing → show the two `pm grant` commands with our
package name), `AVF_PROTECTED_ONLY`, `AVF_ABSENT`.
Pure decision function over the six booleans → unit-testable
without a device. This probe is also step 1 of any future
AVF backend: Auto-selection = probe verdict + fallback reason
string, exactly Podroid's model [8].

## Pockr (AI2TH/Pockr) — archived

57 stars, MIT, archived, merged into Linxr [15]. Flutter UI +
Kotlin, QEMU in jniLibs from nativeLibraryDir, Alpine guest,
Docker daemon, **FastAPI server inside guest** (:7080 via
hostfwd, bearer token injected via kernel cmdline) instead of
SSH control. Bundled assets: `base.qcow2.gz`, `vmlinuz-virt`,
`initramfs-virt` — **direct kernel boot**, claimed 30-60 s
boots after a 5-10 min first-boot Docker install. Persistent
`user.qcow2` overlay over base. Networking: SLIRP, daemon
`iptables:false, bridge:none`, containers `--network host`
only (Alpine linux-virt kernel lacked nf_tables/bridge/
overlay modules), DNS `options use-vc` TCP-forced resolv.conf.
Configurable vCPU/RAM sliders [15].

Lessons: direct-kernel + bundled image boots fast; host-only
networking is a real limitation we don't have (our guest
kernel supports bridge/`-p`); guest API server vs SSH is a
wash (SSH gives terminal free). Archived status = don't
depend on it; MIT licence would allow code reuse with notice,
but there's little we need.

## Droid-Containers (nesror/Droid-Containers)

12 stars, PolyForm Noncommercial 1.0.0, Jetpack Compose,
Google Play listing [16]. **proot** user-space containers:
pure-Kotlin OCI registry client, layer cache, tar extraction,
proot runtime via jniLibs (DT_NEEDED rename trick similar to
our QEMU packaging), compose-equivalent orchestration, 22
verified templates (Home Assistant, n8n, code-server...),
embedded Ktor remote-control web console, Docker Engine API
subset (v1.43) so `docker -H tcp://phone:port` / Portainer
work, with `Proot:true` disclosed [16].

Tradeoffs: near-instant start and native speed (no emulation,
no VM boot), but no namespaces/cgroups — ports shared with
host stack, kernel is Android's, many images break (anything
needing real root, iptables, systemd, kernel modules).
Licence is noncommercial — code reuse is not an option for a
public MIT project anyway. Lesson for DockDroid: templates/
one-tap apps and remote Docker API are user-visible wins we
could add on top of the real VM later.

## Feasibility for DockDroid

| Route | Gain | Effort | Risk/notes |
|---|---|---|---|
| QEMU tuning parity (iothread, mitigations=off, tb-size 512, mq-deadline, zram, ext4/overlay mount opts) | est. 10-30% boot/pull | days | Low; measure each on phone. iothread needs device-model change (`-object iothread`, virtio-blk-pci iothread=) — test in sandbox QEMU first |
| Direct kernel boot enable (assets already extracted/pinned) | sandbox 63 vs 79 s to SSH | days | Low-medium; phone-measure, keep edk2 fallback |
| Lean guest (service audit, Dropbear?, no dockerd-wait redefinition of READY) | unknown, maybe large | days-weeks | Medium; don't break heals. Stage-time Logs first |
| Custom kernel + squashfs/overlay rootfs (Podroid model) | boot toward tens of seconds (est.) | weeks | High: kernel build pipeline, config maintenance, image format change, update story. GPL kernel source obligations |
| AVF backend | near-native (boot ~10 s, docker run ~0.85 s on Pixel 10 [5]) | weeks | Pixel 8+/D9400+/Exynos 2500 class reported, **author phone: Linux Terminal present but AVF not exposed to third parties (probe 2027-01-02)**; adb grants; crosvm config, vsock networking, raw disk conversion (qcow2→raw), no snapshot/savevm, no QMP. Support-if-present only |
| UML backend | 2-4x CPU, ~2.5x boot [4] | weeks | Experimental arm64 port [12]; phantom-process limit; not a sandbox; GPL kernel binary; passt networking; same-disk fallback design needed |
| proot mode | instant | weeks | Breaks real-Docker promise; separate product. Skip |

AVF backend detail if pursued: VirtualMachineConfig custom
VM (kernel/initrd/disks as FDs [6][7]), guest networking via
vsock + userspace TCP/IP bridge (crosvm virtio-net needs a
tap-like backend the framework may not grant third parties —
Podroid does port forwards on AVF [8], so a path exists;
study behaviour, not code), console via virtio-console,
disk raw ext4 (convert guest image), SSH still works over
forwarded port so DockerController/Terminal reuse. Snapshot
resume does not exist on AVF — boot is fast enough not to
need it. Keep QEMU as universal fallback; backend setting
Auto/QEMU/AVF mirroring Podroid UX [8].

UML detail if pursued: build zalexdev kernel with our config
(Docker needs overlay2, cgroup v2, netfilter/bridge/veth —
verify in their tree), rootfs as ext4 image file (UML ubd) or
hostfs, passt for networking (10.0.2.15-style), SSH port
forward in app proxy. Ship kernel binary in APK (GPL source
offer required). Compatibility test + auto-fallback + phantom
process warning are must-haves, per Podroid experience [8].

## Licensing — learn, don't copy

- Podroid: **GPL-2.0** [1]. Reading docs/behaviour and
  reimplementing ideas (backend probe order, tuning flags,
  fallback UX) is fine. Copying source, kernel config,
  init scripts, or assets into MIT DockDroid would subject
  the combined work to GPL-2.0 — don't. Kernel *config
  choices* as facts (e.g. "built-in overlayfs") are ideas;
  the config file itself is expression. Write our own.
- UML arm64 kernel: GPL-2.0 kernel; distributing the binary
  requires corresponding source offer (same pattern as our
  QEMU notice, docs/LICENSING.md).
- Pockr: MIT [15] — reuse allowed with notice; little needed.
- Droid-Containers: PolyForm Noncommercial [16] — no reuse
  in a public MIT project.
- AOSP AVF APIs/docs: Apache-2.0 platform code; using the
  public-ish SystemApi via adb grants is what Podroid does.

## Concrete next steps (ranked)

1. ~~AVF probe~~ Done 2027-01-02: NOT_EXPOSED on author
   phone (see above). Optional adb grant experiment +
   re-probe with probe v2; do not build an AVF backend
   for her phone on hope.
2. **Stage-time cold boot** on phone (firmware→kernel→OpenRC
   →dockerd→READY from Logs timestamps) vs Podroid's ~40 s.
   Half day. Tells us where 330 s goes.
3. **QEMU tuning parity**: iothread, mitigations=off,
   tb-size=512 at 2 GB, mq-deadline, zram, mount opts —
   one at a time, phone-measured. Days.
4. **Enable direct kernel boot** after guest-v2 publish +
   phone measurement (already prepared). Days.
5. **Guest slimming audit**: services, module probing,
   READY definition. Days-weeks.
6. **UML prototype** (spike): build kernel, boot our guest
   rootfs in Termux/app sandbox on her phone, time docker
   run. Weeks; go/no-go on phantom-process behaviour.
7. **AVF backend** only if probe surprises on her phone or
   for Pixel users later; reuse probe + Auto fallback design.
8. Custom kernel/squashfs rootfs: revisit after 2-5 data.

Questions for author: confirm Android 17 build; does
Developer options "Linux development environment" toggle:
YES, present (author screenshot 2027-01-01; turned ON
2027-01-02). AVF probe verdict: NOT_EXPOSED (feature
undeclared, manager unregistered, APEX present).
Can she run the two adb checks (feature + hypervisor props)?
RAM variant of her Edge 60 Pro (8/12/16 GB) for tb-size/zram
sizing?

## Sources

[1] Podroid repo: https://github.com/ExTV/Podroid
[2] Podroid home/architecture: https://extv.github.io/Podroid/
[3] How it works: https://extv.github.io/Podroid/guide/how-it-works.html
[4] Performance: https://extv.github.io/Podroid/guide/performance.html
[5] Podroid v1.3.0 release notes (measurements):
https://newreleases.io/project/github/ExTV/Podroid/release/v1.3.0
[6] VirtualizationService: https://source.android.com/docs/core/virtualization/virtualization-service
[7] AOSP custom VM: https://android.googlesource.com/platform/packages/modules/Virtualization/+/03569fbd8248b40144a7f124fedca36a32527de2/docs/custom_vm.md
[8] Podroid backends: https://extv.github.io/Podroid/guide/backends.html
[9] AVF framework API README: https://android.googlesource.com/platform/packages/modules/Virtualization/+/HEAD/libs/framework-virtualization/README.md
[10] Android Authority, Snapdragon/non-protected VM chip list:
https://www.androidauthority.com/snapdragon-chips-android-linux-terminal-3608648/
[11] Upstream UML arm64 unsupported note:
https://lore.kernel.org/all/20261125-tr_arm64-v2-4-4f02989f17ba@oss.qualcomm.com/
[12] zalexdev linux-um-arm64: https://github.com/zalexdev/linux-um-arm64
[13] AVF/MediaTek GenieZone notes:
https://sparkles-docs.pages.dev/research/android-dev-env/avf
[14] DroidVM requirements: https://droid-vm.github.io/en/guide/requirements
[15] Pockr repo: https://github.com/AI2TH/Pockr
[16] Droid-Containers repo: https://github.com/nesror/Droid-Containers
