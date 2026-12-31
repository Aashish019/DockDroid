#!/usr/bin/env bash
# build-qemu-android.sh — cross-compile QEMU for Android arm64.
#
# STATUS: BEST-EFFORT / UNTESTED, and NOT the current route.
# The chosen route is scripts/fetch-termux-qemu.py, which packages
# Termux's qemu-system-aarch64-headless build (ELF closure, soname
# renames, $ORIGIN RUNPATH) into jniLibs — see docs/QEMU-PACKAGING.md.
# This script remains as the from-source alternative: a minimal
# cross-compile would be far smaller than the Termux bundle
# (70.9 MB, mostly audio/SPICE/GStreamer libs), but cross-compiling
# QEMU + glib/pixman/libffi/libslirp for Bionic is days of iteration
# and the dependency builds below are not implemented.
#
# Prerequisites: Android NDK r26+, meson, ninja, pkg-config, python3.
# Usage:
#   export ANDROID_NDK_HOME=/path/to/ndk
#   ./scripts/build-qemu-android.sh
set -euo pipefail

QEMU_VERSION="${QEMU_VERSION:-9.1.0}"   # pinned; bump deliberately
API_LEVEL="${API_LEVEL:-26}"
ABI="arm64-v8a"
TRIPLE="aarch64-linux-android"
WORK_DIR="${WORK_DIR:-$PWD/.qemu-build}"
OUT_DIR="$PWD/app/src/main/jniLibs/$ABI"

: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to your Android NDK path}"
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
[ -d "$TOOLCHAIN" ] || { echo "NDK toolchain not found at $TOOLCHAIN" >&2; exit 1; }

export CC="$TOOLCHAIN/bin/${TRIPLE}${API_LEVEL}-clang"
export CXX="$TOOLCHAIN/bin/${TRIPLE}${API_LEVEL}-clang++"
export AR="$TOOLCHAIN/bin/llvm-ar"
export STRIP="$TOOLCHAIN/bin/llvm-strip"
export PKG_CONFIG_PATH="$WORK_DIR/deps/lib/pkgconfig"

mkdir -p "$WORK_DIR" "$OUT_DIR"
cd "$WORK_DIR"

# --- 1. Fetch QEMU ---------------------------------------------------------
# No checksum is hard-coded here because inventing one would be worse than
# none. Set QEMU_TARBALL_SHA256 from the official release page and this
# script will verify it.
if [ ! -d "qemu-$QEMU_VERSION" ]; then
  TARBALL="qemu-$QEMU_VERSION.tar.xz"
  curl -fLO "https://download.qemu.org/$TARBALL"
  if [ -n "${QEMU_TARBALL_SHA256:-}" ]; then
    echo "$QEMU_TARBALL_SHA256  $TARBALL" | sha256sum -c -
  else
    echo "WARNING: QEMU_TARBALL_SHA256 not set — tarball is UNVERIFIED." >&2
  fi
  tar -xf "$TARBALL"
fi

# --- 2. Dependencies (glib, pixman, libffi, libslirp) ----------------------
# TODO (the hard part): cross-compile each dependency into $WORK_DIR/deps
# with meson cross-files for $TRIPLE, in dependency order:
#   libffi -> glib (needs libffi, zlib from NDK, libiconv stub on Bionic)
#   pixman (standalone)
#   libslirp (needs glib)
# Termux's termux-packages recipes for glib/qemu are the reference here.
# Until this section is implemented, the configure step below will fail
# with missing-dependency errors. That failure is honest; a fake success
# would not be.
echo "NOTE: dependency cross-builds are not implemented yet (see comments)." >&2

# --- 3. Configure + build QEMU (headless, aarch64 softmmu only) ------------
cd "qemu-$QEMU_VERSION"
./configure \
  --target-list=aarch64-softmmu \
  --cross-prefix="$TRIPLE-" \
  --cc="$CC" \
  --disable-gtk --disable-sdl --disable-vnc \
  --disable-docs --disable-guest-agent \
  --enable-slirp \
  --enable-tools \
  --prefix="$WORK_DIR/qemu-install"
make -j"$(nproc)"
make install

# --- 4. Package into jniLibs with lib*.so names ----------------------------
# Executables must be renamed so Android extracts them to nativeLibraryDir.
cp "$WORK_DIR/qemu-install/bin/qemu-system-aarch64" "$OUT_DIR/libqemu-system-aarch64.so"
cp "$WORK_DIR/qemu-install/bin/qemu-img"            "$OUT_DIR/libqemu-img.so"
# Copy every non-system shared library QEMU links against.
# (Inspect with: llvm-readelf -d libqemu-system-aarch64.so | grep NEEDED)
cp "$WORK_DIR"/deps/lib/*.so "$OUT_DIR/" 2>/dev/null || true
"$STRIP" "$OUT_DIR"/libqemu-system-aarch64.so "$OUT_DIR"/libqemu-img.so || true

echo "Done. Binaries in $OUT_DIR — now verify on a real device:"
echo "  adb shell run-as com.aashish.dockdroid ls -l /data/data/com.aashish.dockdroid/lib*"
echo "and check the app's setup checklist turns green for the QEMU binary."
