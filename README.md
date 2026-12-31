# DockDroid

**Docker on Android, via an Alpine Linux VM in QEMU.**

> Not affiliated with [sickcodes/dock-droid](https://github.com/sickcodes/dock-droid),
> which does the reverse: it runs Android inside Docker on a PC/server.
> DockDroid runs Docker inside Android, on your phone.

DockDroid is a native Android app (Kotlin + Jetpack Compose) that runs a
headless Alpine Linux (aarch64) virtual machine under `qemu-system-aarch64`,
with Docker Engine and Docker Compose pre-installed inside the guest. The
app gives you a dashboard, a container manager, dynamic port forwarding,
and a log view — no root required.

> **Honest status: early MVP skeleton, not a finished product.**
> The Android app code (foreground service, QMP client, SSH/Docker bridge,
> Compose UI, first-run provisioning) is written and structured to compile,
> and it compiles with unit tests passing (verified 2026-12-31), but it
> has **not yet been device-tested** by the author, and
> the two big runtime pieces — QEMU binaries built for Android and the
> Alpine+Docker disk image — are **not in this repo** and must be built/
> supplied separately (see below). An APK built without them installs fine
> and shows a clear "setup incomplete" checklist instead of pretending.

## Why a VM at all?

Android's kernel and SELinux policy do not let a normal app run Docker
directly (no cgroup/namespace control for unprivileged apps). Running a
small Linux VM is the unrooted workaround: Docker runs inside Alpine,
exactly as it would on a tiny ARM server.

The catch: without `/dev/kvm` (almost all unrooted phones), QEMU uses TCG
software emulation. It works, but it is **slow** — expect minutes to boot
and a Docker experience like a very old PC. On rooted/KVM-enabled devices
DockDroid detects `/dev/kvm` and uses hardware virtualisation instead.

## Architecture

```
┌──────────────────────────── Android app (Kotlin/Compose) ───────────────────────────┐
│  Dashboard │ Containers │ Ports │ Logs        (ui/MainScreen.kt)                    │
│       │              │            │                                                 │
│  VmViewModel ── VmRepository (StateFlow)                                            │
│       │                                                                             │
│  QemuVmService (foreground service + WakeLock + notification)                       │
│       │  launches Process, captures serial console to files/vm/qemu.log             │
│       ├── QmpClient ────── Unix socket (files/vm/qmp.sock) ──► QMP                  │
│       └── DockerController ─ SSH 127.0.0.1:2222 ────────────► guest sshd           │
└──────────────────────────────────┬──────────────────────────────────────────────────┘
                                   │  qemu-system-aarch64
                                   │  (libqemu-system-aarch64.so in nativeLibraryDir)
                          ┌────────▼─────────────────────────────────┐
                          │  Alpine Linux aarch64 guest              │
                          │  OpenRC · OpenSSH · Docker Engine        │
                          │  Docker Compose plugin · user "docker"   │
                          │  net: user/slirp, hostfwd 2222→22,       │
                          │       8080→8080, + dynamic forwards      │
                          └──────────────────────────────────────────┘
```

Key design decisions:

- **QEMU ships as `libqemu-system-aarch64.so`** in `jniLibs/arm64-v8a/`.
  Android extracts `lib*.so` files to `nativeLibraryDir`, one of the few
  places SELinux lets an unrooted app execute binaries from. Legacy JNI
  packaging is enabled so extraction actually happens.
- **Foreground service** (`specialUse` type) + persistent notification +
  WakeLock (renewed while the VM runs) keeps the VM alive across app
  switches.
- **Loopback-only forwards**: every hostfwd (built-in and dynamic) binds
  `127.0.0.1`, never all interfaces, so guest SSH/Docker ports are not
  exposed to the LAN. Guest DNS is pinned to `1.1.1.1` via slirp's `dns=`
  option (the default host-resolver forwarding is unreliable on Android),
  and virtio PCI devices use `romfile=` so QEMU does not look for an
  `efi-virtio.rom` data file we do not ship (PXE boot is not used; edk2
  boots from disk with its native virtio drivers).
- **Clean shutdown first**: QMP `system_powerdown` (ACPI), wait, and only
  then `destroy()` / `destroyForcibly()`. Killing QEMU cold risks guest
  filesystem corruption.
- **SSH key auth only.** No hardcoded password anywhere. See `docs/SSH.md`.
- **Dynamic port forwards** use HMP `hostfwd_add`/`hostfwd_remove` through
  QMP's `human-monitor-command`, so they apply without rebooting the VM.
- **Nothing fake is committed**: no placeholder binaries, no dummy qcow2,
  no invented checksums. Missing pieces surface in the setup checklist.

## Project structure

```
.
├── app/
│   ├── build.gradle.kts            # Compose, JSch, XZ deps; jniLibs packaging
│   └── src/main/
│       ├── AndroidManifest.xml     # FGS permissions + specialUse service
│       ├── assets/                 # alpine-docker-aarch64.qcow2.xz goes here
│       ├── jniLibs/arm64-v8a/      # libqemu-*.so binaries go here
│       └── java/com/aashish/dockdroid/
│           ├── MainActivity.kt
│           ├── ui/MainScreen.kt    # Dashboard / Containers / Ports / Logs
│           ├── ui/VmViewModel.kt
│           └── vm/
│               ├── QemuVmService.kt   # foreground service owning QEMU
│               ├── QemuCommand.kt     # command-line builder (unit-tested)
│               ├── QmpClient.kt       # QMP over Unix socket
│               ├── DockerController.kt# SSH bridge + docker ps parsing
│               ├── AssetProvisioner.kt# first-run .qcow2.xz extraction
│               ├── VmModels.kt / VmRepository.kt
├── scripts/
│   ├── build-qemu-android.sh       # cross-compile QEMU (best-effort)
│   ├── build-alpine-image.sh       # build guest image (best-effort)
│   └── provision-alpine.sh         # run inside guest: Docker + SSH setup
├── docs/SSH.md, docs/LICENSING.md
└── .github/workflows/android.yml   # unit tests + debug APK on push
```

## Building the app

Requirements: JDK 17, Android SDK (compileSdk 35), Gradle 8.9.

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

The Gradle wrapper (8.9) is committed. Opening the project in Android
Studio also works.

This builds an APK **without** QEMU or the Alpine image. To get a VM that
actually boots, supply both runtime pieces:

### 1. QEMU binaries for Android arm64

Place these in `app/src/main/jniLibs/arm64-v8a/` (see that folder's README):

```
libqemu-system-aarch64.so   libqemu-img.so   lib*.so (dependencies)
```

You also need UEFI firmware for the aarch64 `virt` machine — without it
QEMU cannot boot from the disk image. Put an edk2 `QEMU_EFI.fd` at
`files/vm/QEMU_EFI.fd` inside the app's private storage (the setup
checklist shows whether it is present); when present, the app passes
`-bios` automatically.

`scripts/build-qemu-android.sh` is a best-effort cross-compile recipe and
is honest about the hard part (glib/pixman/libslirp for Bionic). Studying
Termux's `qemu-system-aarch64-headless` build recipes is strongly
recommended. QEMU is GPL-2.0 — see `docs/LICENSING.md` before distributing
an APK that contains it.

### 2. Alpine + Docker guest image

Place `alpine-docker-aarch64.qcow2.xz` in `app/src/main/assets/`
(see that folder's README). `scripts/build-alpine-image.sh` +
`scripts/provision-alpine.sh` describe the flow: Alpine aarch64 generic
image (pinned to **v3.25**, the current stable — v3.21 is end-of-life and
Docker lives in the community repo, which is only maintained for the
latest branch) → boot once → provision **as root** (serial console, then
root SSH; no sudo-before-sudo-exists) → install Docker Engine, Compose
plugin, OpenSSH, pin guest DNS, grow the root partition to the resized
disk →
create the `docker` user with your SSH public key → clean shutdown →
compress. On first launch the app extracts it to `files/vm/alpine.qcow2`
with a progress bar.

Reference config, proven manually in Termux on a phone (2026-12-31):
Alpine **3.25.1** QEMU VM, **2048 MB** RAM, **10 GB** disk, installed in
**"sys" mode**, with Docker + `nginx:alpine` working. Build the guest
image to that reference, but for **aarch64** — do not reuse an x86_64
disk image.

### 3. SSH key

Generate a dedicated keypair for the VM, bake the **public** key into the
guest image, and put the **private** key at `files/ssh/id_ed25519` inside
the app's private storage. Full details and the current provisioning gap:
`docs/SSH.md`. Never commit a private key.

## Using it

1. Open DockDroid and check the setup checklist is green.
2. Tap **Start VM**. Under TCG emulation, give the guest several minutes;
   the status flips to READY once Docker answers over SSH.
3. **Containers** tab: refresh, start/stop/restart, view logs, deploy an
   image (e.g. `nginx:alpine` publishing guest port 8080).
4. **Ports** tab: forward a phone port to a guest port, live, no reboot.
   Built-in forwards: `2222 → guest 22` (SSH), `8080 → guest 8080` (web).
5. **Open :8080** on the dashboard opens the forwarded web port in your
   browser. **Logs** shows QEMU + guest serial console output.
6. **Stop VM** (or the notification action) shuts the guest down cleanly.

## Limitations & caveats

- **Performance**: TCG emulation on unrooted phones is slow; Docker image
  pulls and builds inside the guest will be painful. KVM devices are the
  exception, not the rule.
- **Battery/heat**: a running VM + WakeLock drains battery. The WakeLock
  is renewed for as long as the VM runs (so the guest does not freeze
  mid-session) and released on stop; stop the VM when you are done.
- **Play Store**: `specialUse` foreground services need justification and
  may be rejected; bundling QEMU also brings GPL obligations. Sideloading /
  F-Droid-style distribution is the realistic path for now.
- **Networking**: user-mode (slirp) NAT only. The guest can reach the
  internet; inbound access is only via explicit host forwards, all bound
  to `127.0.0.1` on the phone.
- **Terminal**: the Logs tab is a read-only console view for now. An
  interactive terminal (serial or SSH) is a planned next step; meanwhile
  SSH to `127.0.0.1:2222` from any terminal app.
- **Not yet verified**: QEMU-on-Android packaging, guest boot,
  SSH/Docker round-trip, and dynamic hostfwd have not been device-tested.

## Roadmap

- [x] Compile + unit tests green; Gradle wrapper committed
- [ ] Working QEMU-for-Android build (or documented Termux-recipe port)
- [ ] Reproducible Alpine+Docker image build, published as a release asset
- [ ] In-app SSH key generation + first-boot key injection
- [ ] Interactive terminal tab (SSH session)
- [ ] VM settings UI (RAM/vCPUs/disk size), snapshots via qemu-img
- [ ] Compose project management UI (`docker compose up -d` per project)

## Licence

DockDroid's own code is MIT-licensed (see `LICENSE`). Third-party
components keep their own licences — notably QEMU (GPL-2.0/LGPL),
Alpine Linux packages, and Docker (Apache-2.0). See `docs/LICENSING.md`.
