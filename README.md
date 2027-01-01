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

> **Status: v2.0.0 (2027-01-01), verified on a real phone.**
> v1.0.0 (2026-12-31): VM boots (TCG, ~5 minutes), Docker
> responds, `nginx:alpine` pulls and runs with `-p 8080:80`,
> welcome page at `http://localhost:8080`. v2.0.0 adds in-app
> compose deploy, snapshot/resume (phone-verified resume under
> a minute), a Terminal tab, container delete, and working
> dynamic port forwards. The APK contains QEMU
> (Termux build, fetched at build time) and bundled edk2 firmware;
> the Alpine+Docker guest image downloads on first run (SHA-256
> pinned). Still early: boot and container actions are slow under
> emulation (docs/SPEED.md), and guest DNS needs the app's DNS
> proxy (docs/MEASUREMENTS.md). See CHANGELOG.md.

## Download

Release APKs are on the
[GitHub Releases page](https://github.com/Aashish019/DockDroid/releases)
(`DockDroid-v<version>.apk`, arm64). The guest disk image is the
separate `guest-v1` release asset, downloaded by the app itself on
first run — you only install the APK.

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
  exposed to the LAN. Guest DNS: the app runs a DNS proxy on
  host 127.0.0.1:53 (guest `10.0.2.2`) forwarding to the phone's
  system resolvers, and the QEMU fetch script patches libslirp's
  hardcoded Termux resolv.conf path to the app's `r.conf` so
  slirp's `10.0.2.3` forwarder also works — both `1.1.1.1` and
  unpatched `10.0.2.3` timed out on the author's phone
  (2026-12-31; see docs/MEASUREMENTS.md). The app heals guest
  resolv.conf to the live path at READY. Boot is slow under TCG
  (~330 s to READY on the author's phone); a Rust rewrite would
  not help — QEMU emulation dominates. The dashboard/header
  status dot is green READY, amber starting/booting/stopping,
  red error, grey stopped, always with a text label.
  and virtio PCI devices use `romfile=` so QEMU does not look for an
  `efi-virtio.rom` data file we do not ship (PXE boot is not used; edk2
  boots from disk with its native virtio drivers).
- **Clean shutdown first**: QMP `system_powerdown` (ACPI), wait, and only
  then `destroy()` / `destroyForcibly()`. Killing QEMU cold risks guest
  filesystem corruption.
- **SSH key auth only, no key in the image.** The app generates its
  Ed25519 keypair on the phone and passes the public key to the guest
  via QEMU fw_cfg on every boot; a guest service installs it as
  `authorized_keys`. No hardcoded password anywhere. See `docs/SSH.md`.
- **Guest image download on first run** (HTTPS, resumable, SHA-256
  verified, free-space checked, atomically installed). QEMU itself is
  never downloaded — it stays in jniLibs — and UEFI firmware
  (edk2-aarch64-code.fd, proven on the author's phone with `-bios`)
  is bundled in the APK and installed to `files/vm/QEMU_EFI.fd`
  SHA-256 verified.
- **Dynamic port forwards** try HMP `hostfwd_add`/`hostfwd_remove` through
  QMP's `human-monitor-command` first. (On the author's phone this
  initially failed with `socket not created` — root cause was our
  QmpClient setting `LocalSocket.soTimeout` before `connect()`, since
  Android only creates the fd in `connect()`; that also broke snapshot
  save and clean powerdown. Fixed; dynamic add is expected to work
  natively.) If dynamic add still fails, the app falls back to an
  **app-side TCP proxy**
  (binds the phone port itself, relays via SSH direct-tcpip channels
  multiplexed over one shared SSH session to the guest port) and saves
  the forward so it also applies via boot-time hostfwd at next VM
  start. Either way: no reboot needed. Direct-tcpip needs guest sshd
  `AllowTcpForwarding local` (Alpine ships `no`): new images bake it
  in, older images are healed at runtime (edit + sshd reload, existing
  sessions survive), and a real test channel must open before a proxy
  forward is reported as working. If forwarding works but nothing is
  listening on the target guest port yet, the app says exactly that
  ("Forward ready … but nothing is listening on guest port N yet")
  instead of claiming test-channel success; the forward still applies
  once the service starts.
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
│               ├── AssetProvisioner.kt# first-run download + extraction
│               ├── AssetDownloader.kt # resume + SHA-256 + space check
│               ├── DownloadConfig.kt  # pinned release URLs/hashes
│               ├── SshKeyManager.kt   # in-app Ed25519 key generation
│               ├── VmModels.kt / VmRepository.kt
├── scripts/
│   ├── build-qemu-android.sh       # cross-compile QEMU (best-effort)
│   ├── build-alpine-image.sh       # build guest image (best-effort)
│   └── provision-alpine.sh         # run inside guest: Docker + SSH setup
├── docs/SSH.md, docs/LICENSING.md, docs/MEASUREMENTS.md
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

CI runs `scripts/fetch-termux-qemu.py` before `assembleDebug`, so the
CI APK artifact contains QEMU + bundled firmware (and the GPL licence
notice in `assets/licences/`), verified by an APK-content check step.
A local build without the fetch step still builds, but shows
setup-incomplete. The Alpine guest image is never in the APK; it
downloads on first run. To build a bootable APK locally:

### 1. QEMU binaries for Android arm64

Place these in `app/src/main/jniLibs/arm64-v8a/` (see that folder's README):

```
libqemu-system-aarch64.so   libqemu-img.so   lib*.so (dependencies)
```

UEFI firmware for the aarch64 `virt` machine is bundled:
`edk2-aarch64-code.fd` from Termux's qemu-common (proven on the
author's phone: `-bios edk2-aarch64-code.fd` boots Alpine). The fetch
script places it at `app/src/main/assets/firmware/QEMU_EFI.fd`
(64 MiB, mostly padding, ~1.6 MB compressed in the APK); on first
run the app installs it to `files/vm/QEMU_EFI.fd`, SHA-256 verified
against the pin in `FirmwareConfig`, and passes `-bios`
automatically. No firmware download. QEMU itself stays in jniLibs
and is never downloaded.

Chosen route (2026-12-31): reuse Termux's build — the same QEMU the
author already runs in Termux on her phone.

```bash
python3 scripts/fetch-termux-qemu.py   # jniLibs + firmware + edk2 licences
```

It downloads `qemu-system-aarch64-headless` + `qemu-utils` and their
ELF dependency closure from packages.termux.dev (SHA-256 verified),
bundles only reachable libraries (71 files, 70.9 MB uncompressed at
QEMU 1:11.1.4), renames versioned sonames to plain `.so` so Android
extracts them, and patches RUNPATH to `$ORIGIN`. The bundle is
ELF-verified but **not yet device-tested**; legacy jniLibs packaging
stores the `.so` files uncompressed, so the APK grows by ~71 MB.
Rationale, risks and device-test steps: `docs/QEMU-PACKAGING.md`.
`scripts/build-qemu-android.sh` remains as the from-source
cross-compile alternative (dependency builds not implemented).
QEMU is GPL-2.0 — the APK ships `assets/licences/QEMU-LICENCE.txt`
with source links (a public CI artifact distributes GPL binaries);
see `docs/LICENSING.md`. Binaries and firmware are git-ignored;
never commit them.

### 2. Alpine + Docker guest image (downloaded on first run)

The guest image is **not bundled in the APK**. On first run the app
downloads `alpine-docker-aarch64.qcow2.xz` over HTTPS with resume
(HTTP Range), verifies SHA-256 against the hash pinned in
`DownloadConfig.kt`, checks free space (download + extracted 10 GB
image + headroom) before and during the download, and installs
atomically — a hash mismatch deletes the download, never boots it.
(Firmware is bundled, not downloaded — see above. A bundled
`app/src/main/assets/alpine-docker-aarch64.qcow2.xz` is still honoured
for development builds.)

**guest-v1 image (built + boot-verified 2026-12-31):**
`alpine-docker-aarch64.qcow2.xz`, 171,899,876 bytes, SHA-256
`917c816aeb6f6224daab8ee982151633316902eff1fd778458be12cc74f54c57`,
pinned in `DownloadConfig.kt` to
`https://github.com/Aashish019/DockDroid/releases/download/guest-v1/alpine-docker-aarch64.qcow2.xz`.
Alpine 3.25.1 aarch64, Docker 29.10.2, Compose v5.8.1; verified by
booting a copy with `-bios edk2-aarch64-code.fd -cpu cortex-a72
-smp 2`: SSH as `docker` via fw_cfg key, host keys generated on
first boot, `docker info` OK, container run OK. No private keys,
no host keys, no passwords in the image (docker `*` key-only, root
locked). Guest DNS/pulls could not be tested in the sandbox
(egress-restricted); the author's phone reference proved pulls.

Publishing (author, one-time — the Muse GitHub App has no
release-asset upload tool): GitHub repo → Releases → Draft a new
release → tag `guest-v1` → attach the exact
`alpine-docker-aarch64.qcow2.xz` file above (hash must match) →
Publish. Until then the pinned URL 404s and first-run download
fails loudly; it never fetches anything unverified.

**guest-v2 image (built + sandbox-verified 2027-01-01, not yet
published):** crun default runtime, daemon tuning,
AllowTcpForwarding/DNS baked in, Limine timeout 1 s,
rc_parallel, pre-pulled `nginx:alpine` + `hello-world`
(278,741,060 bytes, SHA-256
`ae35b2b5c43007bc4df3c764728584cff094765d8a59d10394de158941609091`).
App still downloads guest-v1 until the author publishes the
`guest-v2` release and flips `DownloadConfig.USE_GUEST_V2`.
See docs/GUEST-V2.md for assets, hashes and publish steps.

`scripts/build-alpine-image.sh` + `scripts/provision-alpine.sh`
describe the build: Alpine aarch64 generic image (pinned to **v3.25**,
the current stable — v3.21 is end-of-life and Docker lives in the
community repo, which is only maintained for the latest branch) →
boot once → provision **as root** (serial console, then root SSH; no
sudo-before-sudo-exists) → install Docker Engine, Compose plugin,
OpenSSH, pin guest DNS, grow the root partition to the resized disk,
create the `docker` user, install the fw_cfg SSH-key service →
**verify no SSH key is baked in** → clean shutdown → compress.
Provisioning fails if the guest is not aarch64 (`uname -m` check).
On first launch the app downloads and extracts it to
`files/vm/alpine.qcow2` with a progress bar.

Reference config, proven manually in Termux on an unrooted phone
(2026-12-31): Alpine **3.25.1** QEMU VM, **2048 MB** RAM, **10 GB**
disk, installed in **"sys" mode**, with Docker + `hello-world` +
`nginx:alpine` working. Build the guest image to that reference, but
for **aarch64** — do not reuse an x86_64 disk image (the ISO in the
folder was x86_64). The generic cloud image used by the build script
is also a disk-installed system; see the script header for the
sys-install difference. Timing commands for the phone:
`docs/MEASUREMENTS.md`.

### 3. SSH key (generated in-app, passed via fw_cfg)

Nothing to do: the app generates an Ed25519 keypair on first run,
keeps the private key in app-private storage, and passes the public
key to QEMU via `-fw_cfg name=opt/dockdroid/ssh_pubkey,...` on every
boot. The guest image contains **no SSH key**; a guest OpenRC service
installs the fw_cfg key as `~docker/.ssh/authorized_keys`. Details:
`docs/SSH.md`. Never commit a private key.

## Updating the APK

Android only installs an APK as an update if it is signed with the
**same certificate** as the installed app and has a **higher
versionCode**. GitHub runners are ephemeral: without setup, each CI
run generates a fresh debug keystore, so consecutive CI APKs have
different signatures and the phone says **"App not installed"**.
versionCode is now the CI run number (`VERSION_CODE` /
`GITHUB_RUN_NUMBER` in `app/build.gradle.kts`, versionName
`0.1.0-ci.<run>`), but signing needs a one-time setup:

1. Generate a debug keystore (once, keep the file safe — losing it
   means another uninstall/reinstall cycle):

   ```bash
   keytool -genkeypair -v -keystore dockdroid-debug.keystore \
     -alias androiddebugkey -keyalg RSA -keysize 2048 \
     -validity 10000 -storepass android -keypass android \
     -dname "CN=Android Debug,O=Android,C=US"
   ```

2. Base64-encode it (single line):

   ```bash
   base64 -w0 dockdroid-debug.keystore   # Linux
   base64 -i dockdroid-debug.keystore    # macOS
   ```

3. GitHub repo → Settings → Secrets and variables → Actions →
   New repository secret: name `DOCKDROID_DEBUG_KEYSTORE_BASE64`,
   value = the base64 text. CI decodes it to a temp file and signs
   the debug APK with it (`DOCKDROID_KEYSTORE_PATH`); if the secret
   is missing, CI still builds but prints a warning that updates
   won't install over a previous APK. Never commit the keystore
   (git-ignored: `*.keystore`, `*.jks`).

**One uninstall is unavoidable:** APKs installed before this setup
were signed with an ephemeral CI key, so the first stable-signed
APK cannot update over them. Uninstall DockDroid once, install the
new APK, and every later CI APK updates in place. Uninstalling
deletes app data: the guest image re-downloads on first run, the
SSH key regenerates (passed via fw_cfg, nothing to redo), and
containers/images inside the old guest are lost.

Troubleshooting "App not installed":

- **Signature mismatch** — APK signed with a different key than the
  installed app (ephemeral CI key, or a regenerated keystore).
  Uninstall first, then install.
- **Downgrade** — installing an older CI artifact (lower run
  number = lower versionCode) over a newer one. Use the latest
  artifact, or uninstall first.
- **Insufficient storage** — the APK is ~90 MB (QEMU in jniLibs)
  and the guest needs the ~172 MB download plus a 10 GB disk image
  with headroom. Free up space and retry.

## Using it

1. Open DockDroid and check the setup checklist is green.
2. Tap **Start VM**. Under TCG emulation, give the guest several minutes;
   the status flips to READY once Docker answers over SSH.
3. **Containers** tab: refresh, start/stop/restart, view logs, delete
   a container (**Delete**, with confirmation; `docker rm -f`, image
   kept — delete it from the Images list), deploy an
   image (default example: `docker run -d --name nginx -p 8080:80
   nginx:alpine` — guest 8080 is forwarded to phone 8080, so open
   `http://127.0.0.1:8080` in the phone browser).
4. **Ports** tab: forward a phone port to a guest port, live, no reboot.
   Built-in forwards: `2222 → guest 22` (SSH), `8080 → guest 8080` (web).
   Deploying a service on another guest port (image or compose) adds
   its forward automatically.
5. **Open :8080** on the dashboard opens the forwarded web port in your
   browser. **Terminal** is an interactive SSH shell in the guest
   (docker user, sudo available; quick chips for `docker ps`,
   `docker images`, `df -h`, `free -m`, `uptime`; Ctrl-C, Clear,
   Reconnect). ANSI escapes are stripped — no VT100 emulation, so
   full-screen programs (vim/top) look garbled. **Logs** shows
   QEMU + guest serial console output.
6. **Stop VM** (or the notification action) shuts the guest down cleanly.

### Deploying a compose file

Containers tab → **Deploy compose**:

1. Pick a project name (lowercase letters, digits, `-`, `_`). It becomes
   the guest directory `~/compose/<project>/` and the compose project
   name (`docker compose -p <project>`).
2. Paste your `docker-compose.yml`, or tap **Load .yml file from phone**
   to pick one from storage. An nginx example is prefilled:

   ```yaml
   services:
     web:
       image: nginx:alpine
       container_name: web
       ports:
         - "8080:80"
       restart: unless-stopped
   ```

3. Tap **Deploy**. The app writes the file to
   `~/compose/<project>/docker-compose.yml` in the guest (base64 over
   SSH), validates it with `docker compose config -q` (config errors are
   shown and nothing is deployed), then runs `docker compose up -d`.
   Pulls + start can take several minutes under emulation; progress and
   elapsed time are shown and buttons stay disabled meanwhile.
4. Compose containers appear in the Containers list. To stop a project,
   use **Compose down** next to it in the Compose projects list
   (`docker compose down`; the file stays in the guest for next time).

Ports in the compose file publish **inside the guest**. Phone port 8080
is already forwarded to guest 8080, so `"8080:80"` opens at
`http://127.0.0.1:8080` on the phone. Any other published guest port
(say `"8081:80"`) gets a same-number phone forward added
automatically after deploy; you can also add forwards manually in
the **Ports** tab.

## Limitations & caveats

- **Performance**: TCG emulation on unrooted phones is slow; Docker image
  pulls and builds inside the guest will be painful. KVM devices are the
  exception, not the rule. Measured on the author's phone (2048 MB,
  bridge, `docker run --rm hello-world` cached): `-cpu max` took 50s
  at 2 vCPUs (1m37s with pull) and 58–61s at 4 vCPUs (first run
  after boot 2m7s) — no speedup from 4 vCPUs, so `-smp 2` is the
  default. `-cpu cortex-a72` was much faster: 35s cached at 4 vCPUs
  (1m3s after boot) and **30.7s cached at 2 vCPUs** (1m11s after
  boot), so TCG uses `-cpu cortex-a72` (KVM keeps `-cpu host`).
  `--network=host` also measured 30s cached at `-cpu max`/2 vs 50s
  bridge (single measurement). The first command after boot is much
  slower than later
  ones, so it gets +180s on top of its normal timeout. The app treats
  container actions as slow: generous per-operation SSH timeouts
  (ps/logs 90s, start/stop 180s, restart 240s, deploy/compose 600s),
  progress with elapsed time, and buttons disabled (plus a ViewModel
  guard) so double taps cannot launch duplicate commands.
  `docs/MEASUREMENTS.md` has the baseline, the `-smp` comparison
  results, and the `--network=host` comparison protocol. Deploy offers
  bridge `-p 8080:80` (default) or `--network=host` (container must
  itself listen on guest 8080).
- **Battery/heat**: a running VM + WakeLock drains battery. The WakeLock
  is renewed for as long as the VM runs (so the guest does not freeze
  mid-session) and released on stop; stop the VM when you are done.
- **Play Store**: `specialUse` foreground services need justification and
  may be rejected; bundling QEMU also brings GPL obligations. Sideloading /
  F-Droid-style distribution is the realistic path for now.
- **Networking**: user-mode (slirp) NAT only. The guest can reach the
  internet; inbound access is only via explicit host forwards, all bound
  to `127.0.0.1` on the phone.
- **Terminal**: interactive SSH shell in the Terminal tab (ANSI
  stripped, no VT100 emulation — vim/top garble). The Logs tab is
  the read-only QEMU/serial console, ANSI stripped for display.
- **Not yet verified**: QEMU-on-Android packaging, guest boot,
  SSH/Docker round-trip, and dynamic hostfwd have not been device-tested.

## Roadmap

- [x] Compile + unit tests green; Gradle wrapper committed
- [ ] Working QEMU-for-Android build (or documented Termux-recipe port)
- [ ] Reproducible Alpine+Docker image build, published as a release asset
      (first-run download code is in; URL/SHA-256 pinning awaits a release)
- [x] In-app SSH key generation + fw_cfg key injection (guest service
      included; not yet device-tested)
- [ ] Interactive terminal tab (SSH session)
- [ ] VM settings UI (RAM/vCPUs/disk size), snapshots via qemu-img
- [x] Compose project management UI (deploy compose file, `up -d` /
      `down` per project; see "Deploying a compose file")

## Licence

DockDroid's own code is MIT-licensed (see `LICENSE`). Third-party
components keep their own licences — notably QEMU (GPL-2.0/LGPL),
Alpine Linux packages, and Docker (Apache-2.0). See `docs/LICENSING.md`.
