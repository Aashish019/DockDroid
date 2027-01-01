# UML backend spike: conditional GO (experimental)

Status 2027-01-02: **research + prototype plan only. No UML
code or binary in the repo/APK yet.** AVF is `NOT_EXPOSED`
on the author's Moto Edge 60 Pro (system Linux Terminal
only; see docs/COMPETITORS.md), so User-Mode Linux is the
most credible route to substantially faster Docker on that
phone without root/KVM. It is **not** a QEMU replacement:
uniprocessor, a young unmaintained arm64 port, and
Android's phantom-process limit can kill Docker workloads.
QEMU stays the fallback and the snapshot-resume path.

No GPL code was copied for this document. Podroid is
GPL-2.0 — learn from documented behaviour only, never copy
its launcher/backend code into this MIT app.

## What exists upstream

- **zalexdev/linux-um-arm64** (created 2026-08-15, branch
  `um-arm64`, Linux 7.2-rc4 base, ~38 commits; checked
  2027-01-02): boots Alpine and Debian 12, 4 KiB/16 KiB
  guest pages, loadable modules, glibc + Bionic host
  builds, SECCOMP and ptrace modes, and reports dockerd
  with overlay2/cgroup v2 pulling and running hello-world
  [1]. The author explicitly does **not** maintain it or
  shepherd it upstream; an RFC went to the kernel lists
  [1][2]. DockDroid would own rebasing, security updates
  and Android-specific fixes.
- **Podroid** ships UML as an opt-in experimental backend
  and measured (Nothing Phone 1, no AVF): boot 13–18 s vs
  QEMU 33–41 s, npm install ~2x, Node CPU loop ~4x,
  Docker shell-loop ~2.7x; bare container start did not
  improve. On Pixel 10 Pro XL UML stayed far slower than
  AVF [3][4][5]. Adding UML grew Podroid's APK ~13 MB —
  our size budget until we measure our own build [4].

## Alpine + Docker inside UML

Demonstrated upstream, not theoretical:

- Alpine rootfs as ext4 image on `ubd0`, root `/dev/ubda`
  [1]. Podroid runs the same Alpine guest across QEMU /
  AVF / UML with Docker working [3][5].
- Namespaces, cgroup v2, overlayfs, bridge, veth,
  iptables/nftables and Docker NAT are implemented by the
  **guest UML kernel** — Android need not provide them.
  They depend on kernel config: enable the port's Docker
  config fragment plus bridge/netfilter/overlay/cgroup
  options, run Docker's kernel-config checker, and test
  bridge networking, published ports, volumes, Compose
  DNS and container-to-container traffic.
- Hard limits: **uniprocessor only**, no cpuset
  controller, no 32-bit compat [1]. One native-speed core
  should beat multi-vCPU TCG for many services, but
  parallel builds / multi-container CPU throughput cap
  at one core. For a phone server that is usually fine;
  for builds it is not.

## Networking: vector fd + userspace NAT

Preferred: UML vector `fd` transport (`vec0`) connected
to a userspace NAT/socket translator. The port reports
DHCP/DNS/TCP over passt through vector fd; Podroid keeps
its guest address/port-forward behaviour with no root or
adb grant [1][5].

- **passt**: best fit — layer-2 guest traffic to ordinary
  host sockets, no TUN/root, supports port forwarding
  [7]. GPL-2.0-or-later: shipping it brings its own
  corresponding-source obligations (see Licensing).
  Alternative is a clean-room MIT NAT helper — substantial
  protocol work, decide after the spike proves value.
- **slirp4netns**: poor fit (host netns + TAP model;
  Android restrictions; guest is not a host netns).
- **Legacy slirp/libslirp-style NAT**: conceptually fits
  vector fd; licensing/maintenance to check. Note our
  QEMU path already fights libslirp DNS quirks — do not
  assume reuse.
- **UML daemon/switch transport**: UML-to-UML only; no
  Internet without a gateway guest [8].
- **TUN/TAP/raw**: need root/CAP_NET_ADMIN/CAP_NET_RAW —
  not a dependable unrooted route [8]. Android VpnService
  is a user-consented VPN, not a socket NAT substitute.

Validate: UDP, IPv6, DNS across Wi-Fi/mobile transitions,
inbound LAN via explicit forwards, Docker published
ports, MTU, long-lived TCP. Passt-style translation is
not a real LAN Ethernet interface.

## Storage

- **UBD ext4 image** for root + Docker data: real ext4
  semantics, xattrs, overlay upper, discard/TRIM.
  Squashfs lower + ext4 overlay upper is also viable
  (Podroid model; future).
- **hostfs** only for a restricted shared folder
  (Downloads-style). Never expose the app's private dir:
  guest root can read/modify whatever hostfs exposes
  [3][8].
- Never put Docker's overlay upper on hostfs/shared
  storage (xattr/locking/case semantics).
- Test abrupt kill, fsync, image growth, discard,
  recovery. Podroid UML shutdown takes ~15–30 s [5] —
  DockDroid needs a stop/timeout path that does not
  corrupt the UBD image. No snapshot/resume equivalent
  is assumed; cold boot must be fast enough alone.

## Android constraints (the real risks)

- **Phantom processes — largest product risk.** Every
  guest process is a real Android child process. Android
  12+ default limit is ~32 phantom processes system-wide
  plus excessive-CPU killing; dockerd + containerd +
  shims + containers can exceed it quickly. Android 14+
  Developer options → *Disable child process
  restrictions* exists, but requiring it is a real
  usability limitation [5][9]. This gate decides GO/NO-GO
  on the author's phone under default settings.
- **Seccomp mode** is ~5x faster per syscall than ptrace
  and handles Android seccomp rejecting cancelled
  syscalls [1][2] — sophisticated, fragile across OEM
  kernels/Android releases. Phone-discovered PAC,
  FP/SIMD/SIGURG and 16 KiB page bugs upstream show CPU
  features matter. UML is **not** a VM-grade sandbox:
  the guest kernel runs with the app's privileges [5].
  Never market it as isolation.
- **`/dev/shm`/tmpfs**: Android lacks the usual writable
  `/dev/shm`; use memfd or app-private files for UML
  memory/stub, test cleanup and low-memory killing. The
  port's `stub_exe` option lets the stub ship in
  `nativeLibraryDir` — safer Android design.
- **Exec location**: ship kernel/passt as extracted
  `lib*.so` in `nativeLibraryDir` (legacy JNI packaging)
  like QEMU; Android 10+ blocks exec from writable
  app-data for modern target SDKs [6]. Bionic build,
  statically linked (no glibc loader on Android) [1].
- **Diagnostics to record**: host page size, kernel
  version, PAC/SVE features, Android build. Podroid had
  not tested 16 KiB-page phones [5].
- **Always-on server**: foreground service, wakelock,
  battery optimisation, thermals, low-memory killer —
  multi-hour soak required; a fast foreground demo is
  not a dependable server.

## Licensing (GPL-2.0 in an MIT app)

Not legal advice; practical model:

- Linux kernel is GPL-2.0-only with the syscall note for
  normal userspace [10]. Shipping the UML kernel binary
  is distribution: provide **complete corresponding
  source for the exact binary** — pinned kernel source,
  DockDroid patches, config, build/install scripts — plus
  GPL text and notices. Podroid attaching a
  `uml-source-<commit>.tar.zst` to its release is the
  compliance pattern to mirror [4].
- A separate kernel executable talking to the MIT app via
  exec/argv/sockets/FDs is much more likely mere
  aggregation than linking GPL code into the app. Source
  obligations for kernel (and passt, if shipped) remain.
- Do not copy Podroid GPL launcher/backend or passt code
  into MIT DockDroid source. Keep component licences and
  notices separated in repo and APK (extend
  docs/LICENSING.md + assets/licences when this ships).
- Build from a pinned zalexdev commit ourselves; never
  fetch Podroid's binary as our supply chain.

## Prototype feasibility in this sandbox

x86_64 sandbox: **cross-build feasible**
(`ARCH=um SUBARCH=arm64`, Clang; NDK/Bionic for Android).
**Running the arm64 UML binary under qemu-aarch64
user-mode is not a meaningful prototype**: QEMU-user
translates syscalls to the x86 host and does not
reproduce the ptrace/seccomp/signal-frame behaviour UML
depends on. Failure would prove little; success would
not validate Android. No such run was attempted.

Validation ladder:

1. x86_64 sandbox: cross-build, inspect ELF/config,
   build Alpine UBD image. (Needs NDK + kernel source
   download — not done in this round.)
2. Real arm64 Linux host/CI: boot glibc UML, Docker/
   Compose acceptance tests.
3. Or qemu-system-aarch64 full-system TCG with an arm64
   Linux host inside: slow, far more faithful than
   qemu-user.
4. Moto Edge 60 Pro: Bionic build in a minimal DockDroid
   branch — the decisive test.

## GO / NO-GO gates (author phone)

GO (experimental opt-in, QEMU fallback kept) only if:

- Cold boot to Docker-ready materially beats QEMU cold
  boot (~330 s) and is acceptable without snapshot.
- Alpine, dockerd, overlay2, cgroup v2, bridge/veth/
  iptables, published ports, volumes, representative
  Compose stack pass repeatedly.
- Target server workload survives backgrounding +
  multi-hour soak without phantom/low-memory kills;
  document whether disabling child-process restrictions
  is required. If required under default settings,
  that is a documented limitation, not a silent default.
- Networking survives Wi-Fi/mobile transitions; inbound
  LAN works through explicit forwards.
- Clean shutdown and abrupt-kill recovery do not corrupt
  the UBD image.
- Corresponding-source release process for kernel/passt
  automated **before** any public APK containing UML.

NO-GO / stay experimental if: Docker processes killed
under default Android settings, Compose networking
unreliable, seccomp/PAC/page-size crashes on the Moto,
single-core loses to the intended workload, or we cannot
maintain/rebase the kernel fork.

## Step plan

1. Pin kernel commit; reproducible Bionic build +
   corresponding-source archive; record binary size.
2. Hidden UML backend beside QEMU (Server-mode toggle,
   default off, QEMU fallback): boot Alpine ext4 via UBD,
   console + diagnostics (page size, features, mode).
3. Vector-fd networking via passt for the spike; decide
   GPL acceptance vs clean-room MIT NAT helper after.
4. Docker/Compose acceptance + A/B vs QEMU: boot,
   container start, CPU, package install, server
   throughput, pull time.
5. Soak: phantom limits, backgrounding, thermals,
   shutdown, filesystem recovery.
6. Compatibility probe + automatic QEMU fallback before
   exposing UML as a user option; licensing notices.

Sources:
[1] https://github.com/zalexdev/linux-um-arm64
[2] https://lore.kernel.org/lkml/afe5075686534c5c781e93c19fe77d28@zalexdev.com/T/
[3] https://github.com/ExTV/Podroid
[4] Podroid v1.3.0 release notes (UML measurements, APK
    size, source archive):
    https://newreleases.io/project/github/ExTV/Podroid/release/v1.3.0
[5] https://extv.github.io/Podroid/guide/backends.html
[6] Android exec restrictions:
    https://github.com/agnostic-apollo/Android-Docs/blob/master/site/pages/en/projects/docs/apps/processes/app-data-file-execute-restrictions.md
[7] https://passt.top/passt/about/
[8] https://docs.kernel.org/6.1/virt/uml/user_mode_linux_howto_v2.html
[9] Phantom processes:
    https://github.com/agnostic-apollo/Android-Docs/blob/master/en/docs/apps/processes/phantom-cached-and-empty-processes.md
[10] Kernel GPL/syscall note:
    https://safeguard.sh/resources/blog/does-the-linux-kernel-gpl-apply-to-programs-running-on-linux
