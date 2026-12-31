# Packaging QEMU into the app

Status 2026-12-31: **bundle assembled and ELF-verified in the sandbox;
NOT yet device-tested.** The remaining unknowns (Android linker
namespace, SELinux exec from `nativeLibraryDir`, QEMU's hardcoded
Termux paths) can only be proven on a phone — test steps below.

## Chosen route: reuse Termux's QEMU build

Two routes were evaluated:

**(a) Termux packages (chosen).** Termux builds
`qemu-system-aarch64-headless` for Android: Bionic libc, interpreter
`/system/bin/linker64`, NDK r30, API 24+ (app minSdk is 26). The
author already runs this exact build in Termux on her phone
(Alpine 3.25.1 + Docker working), so the binary itself is proven on
the target device — only the packaging into another app is new.

**(b) Cross-compile with the NDK (deferred).**
`scripts/build-qemu-android.sh` sketches it, but the dependency
cross-builds (glib, pixman, libffi, libslirp, … for Bionic) are not
implemented and are days of iteration. A minimal build would be far
smaller (no audio/SPICE/GStreamer), so this remains the long-term
route if APK size or licence hygiene demands it.

## What the fetch script does

```bash
python3 scripts/fetch-termux-qemu.py
# -> app/src/main/jniLibs/arm64-v8a/libqemu-system-aarch64.so etc.
#    (git-ignored; NEVER commit the binaries)
```

1. Downloads the Termux apt index (`Packages` + `Contents`,
   aarch64) from packages.termux.dev.
2. Downloads `qemu-system-aarch64-headless` + `qemu-utils` and every
   package providing a library in their ELF `DT_NEEDED` closure,
   verifying each `.deb` against the index SHA-256.
3. Bundles **only reachable libraries** (packages contain extra
   `.so` files — X11, GStreamer plugins — that must not be bundled).
4. Renames executables to `libqemu-system-aarch64.so` /
   `libqemu-img.so` and versioned sonames to plain `.so`
   (`libglib-2.0.so.0` → `libglib-2.0.so`), patching
   `DT_NEEDED`/`DT_SONAME` in place. This matters: Android only
   extracts `lib*.so` from `jniLibs/<abi>/` into
   `nativeLibraryDir`; a `libfoo.so.0` would silently not extract.
5. Patches `DT_RUNPATH` from `/data/data/com.termux/files/usr/lib`
   to `$ORIGIN`, so the loader finds bundled libs next to the
   executable (the service also sets `LD_LIBRARY_PATH`, plus
   `HOME`/`TMPDIR` to app-private dirs, since Termux-built
   QEMU/glib hardcode Termux paths for those).
6. Verifies the closure: every `DT_NEEDED` bundled or Android
   system (`libc/libm/libdl/liblog`), all AArch64, no Termux
   prefix left in dynamic entries.
7. Downloads `qemu-common` (21 MB .deb, SHA-256 verified) and
   extracts **only** `edk2-aarch64-code.fd` →
   `app/src/main/assets/firmware/QEMU_EFI.fd` and
   `edk2-licenses.txt` → `app/src/main/assets/licences/` (the other
   ~350 MB of qemu-common data is not extracted). Firmware SHA-256
   must match the pin in the script and `FirmwareConfig`; a changed
   upstream file fails the fetch loudly.
8. CI runs this script before `assembleDebug` (with a `.deb` cache)
   and then verifies the APK contains
   `lib/arm64-v8a/libqemu-system-aarch64.so`, key deps,
   `assets/firmware/QEMU_EFI.fd` and the licence notices.

## Measured numbers (2026-12-31, QEMU 1:11.1.4)

- Full apt dependency closure would be **96 packages / 64.7 MB** of
  `.deb`s, and `qemu-common` alone installs **350 MB** (firmware and
  data for every architecture) — we download its 21 MB .deb but
  extract only the aarch64 edk2 firmware + licence texts.
- ELF-closure route: **72 packages / 33.7 MB** of `.deb`s
  downloaded, **71 files / 70.9 MB** uncompressed in `jniLibs`
  (~23 MB zipped). QEMU itself is 31 MB; the rest is mostly
  audio/SPICE/GStreamer/OpenSSL libraries Termux links in.
- Legacy `jniLibs` packaging (`useLegacyPackaging = true`,
  `extractNativeLibs="true"`) stores `.so` files **uncompressed**
  in the APK so they extract to `nativeLibraryDir` — the APK grows
  by roughly the uncompressed 71 MB. That is the price of exec-ing
  QEMU from an SELinux-allowed location; downloading QEMU to
  `filesDir` instead would not be executable (W^X/SELinux).
- 17 versioned sonames renamed; interpreter `/system/bin/linker64`;
  no loadable QEMU modules needed (statically linked devices).

## Known risks / unverified

- **Linker namespace**: whether the app process may `execve()` the
  binary and load 70 bundled libs from `nativeLibraryDir` on
  targetSdk 35. `$ORIGIN` RUNPATH + `LD_LIBRARY_PATH` are both set;
  device test decides.
- **Hardcoded Termux paths** in QEMU/glib strings:
  `share/qemu` data dir, `etc/qemu/qemu.conf`, `usr/tmp`, `bin/sh`.
  We pass `-bios` (firmware), `romfile=` (no option ROMs) and
  `-nographic`, so the data dir should not be needed; if QEMU
  complains, ship a minimal data dir and pass `-L <dir>`.
  `HOME`/`TMPDIR` are redirected by the service.
- **Firmware**: resolved — the author proved on her phone that
  `-bios edk2-aarch64-code.fd` boots Alpine. That exact file
  (64 MiB, sha256
  `47765fe344818cbc464b1c14ae658fb4b854f5c2ceffa982411731eb4865594d`,
  ~1.6 MB gzip-compressed in the APK) is bundled as
  `assets/firmware/QEMU_EFI.fd`, installed to
  `files/vm/QEMU_EFI.fd` SHA-256-verified on first run, and passed
  via `-bios`. No firmware download, no pflash vars file.
- **Licences**: QEMU is GPL-2.0 (parts LGPL-2.1+); glib LGPL;
  pixman/libffi MIT; libslirp BSD-3; OpenSSL/GnuTLS etc. their own.
  Distributing an APK with these binaries triggers
  source-availability obligations — see `docs/LICENSING.md`.
  Termux's build recipes (termux-packages) are the corresponding
  source reference; keep notices and offer source before any
  public distribution.

## Device test steps (author's phone)

```bash
# 1. Fetch + build (binaries stay out of git):
python3 scripts/fetch-termux-qemu.py
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# 2. Confirm extraction (71 lib*.so files, executable):
adb shell run-as com.aashish.dockdroid ls -l ../lib/arm64  # path varies
adb shell dumpsys package com.aashish.dockdroid | grep -i native

# 3. Smoke-test the binary directly if run-as allows exec:
adb shell run-as com.aashish.dockdroid \
  /data/data/com.aashish.dockdroid/lib/libqemu-system-aarch64.so --version
# (adjust lib path to the real nativeLibraryDir from step 2;
#  expect "QEMU emulator version 11.1.4" or a linker error to report)

# 4. In the app: setup checklist should show QEMU present and
#    bundled firmware present. Tap setup (installs firmware,
#    downloads guest image), then Start VM and watch Logs:
#    serial console should reach the Alpine login prompt, status
#    READY once Docker answers. Report any linker/SELinux error
#    verbatim from Logs / logcat:
adb logcat | grep -iE "dockdroid|linker|avc.*denied"
```

Report back: `--version` output or exact error, whether the VM
reached READY, and boot/hello-world timings at `-cpu cortex-a72`
`-smp 2` for comparison with the Termux baseline (30.7 s cached).
