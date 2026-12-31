# jniLibs — QEMU binaries go here (not committed)

Place Android ARM64 builds of QEMU in `arm64-v8a/`, named exactly:

```
app/src/main/jniLibs/arm64-v8a/libqemu-system-aarch64.so   (the qemu-system-aarch64 executable)
app/src/main/jniLibs/arm64-v8a/libqemu-img.so              (the qemu-img executable)
app/src/main/jniLibs/arm64-v8a/lib*.so                     (their shared-library dependencies)
```

Why the funny names? Android only extracts files matching `lib*.so` from
`jniLibs/<abi>/` into `applicationInfo.nativeLibraryDir`, and that directory
is one of the few places SELinux allows an unrooted app to `execve()` from.
A file literally named `qemu-system-aarch64` would either not be extracted
or not be executable. This is the same trick Termux-style apps rely on in
spirit, adapted to the app sandbox.

Requirements for the binaries:

- Built for Android (Bionic libc), `aarch64`, PIE executables.
- Linked only against libraries that are either in this folder or provided
  by Android itself. The service sets `LD_LIBRARY_PATH=nativeLibraryDir`.
- Must include user-mode networking (slirp) for `-netdev user,hostfwd=...`,
  virtio block/net devices, and the `virt` machine. A headless build
  (no GTK/SDL) is what we want.
- QEMU data files (option ROMs such as `efi-virtio.rom`, keymaps) are
  **not** required: the app passes `romfile=` on its virtio PCI devices
  to disable the PXE ROM lookup, and boots from disk via edk2 firmware
  (`files/vm/QEMU_EFI.fd`). If PXE/network boot is ever wanted, ship the
  ROMs and pass `-L <dir>` instead.
- QEMU is GPL-2.0 (with LGPL parts). If you distribute an APK containing
  QEMU, you must comply with those licences, including source availability.
  See `docs/LICENSING.md`.

These files are git-ignored on purpose: they are large, architecture
specific, and built separately. **Never commit them.**

How to populate this folder (chosen route, 2026-12-31):

```bash
python3 scripts/fetch-termux-qemu.py
```

That packages Termux's `qemu-system-aarch64-headless` build: ELF
`DT_NEEDED` closure only (71 files, 70.9 MB uncompressed at QEMU
1:11.1.4), versioned sonames renamed to plain `.so`
(`libglib-2.0.so.0` → `libglib-2.0.so`, because Android only
extracts `lib*.so`), `DT_RUNPATH` patched to `$ORIGIN`, closure
verified. Full rationale, risks and device-test steps:
`docs/QEMU-PACKAGING.md`. The bundle is ELF-verified but **not yet
device-tested**. `scripts/build-qemu-android.sh` remains as the
from-source cross-compile alternative (dependency builds not
implemented).
