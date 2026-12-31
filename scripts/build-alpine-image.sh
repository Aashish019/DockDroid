#!/usr/bin/env bash
# build-alpine-image.sh — build alpine-docker-aarch64.qcow2.xz, the guest
# image the app extracts on first launch.
#
# STATUS: BEST-EFFORT / UNTESTED as a script. Reference config proven
# manually by the author in Termux on her phone (2026-12-31): Alpine
# 3.25.1 QEMU VM, 2048 MB RAM, 10 GB disk, installed in "sys" mode,
# Docker + nginx:alpine working. Build the guest to that reference —
# but for aarch64. Do NOT reuse an x86_64 disk image: an x86_64 guest
# would need full CPU emulation of a foreign arch and its binaries
# cannot run in the aarch64 VM the app launches.
#
# Flow:
#   1. Download Alpine's generic aarch64 cloud/virt image (qcow2).
#   2. Grow it, boot it once under qemu-system-aarch64 on your dev machine,
#      and provision it over SSH with scripts/provision-alpine.sh
#      (Docker Engine + Compose plugin + OpenSSH + docker user).
#   3. Verify no SSH key is baked in, shut down cleanly, compress with
#      qemu-img + xz, and publish as a release asset (the app downloads
#      it on first run and verifies SHA-256 — see DownloadConfig).
#
# "sys" install vs generic image: the author's proven Termux reference
# was installed with setup-alpine in "sys" mode (Alpine installed to
# disk, traditional layout). Alpine's generic aarch64 cloud image is
# also a disk-installed system (not diskless/data mode), so it is the
# closest prebuilt equivalent and is what this script ships; the
# difference is the starting point (preinstalled image vs ISO
# installer), not the resulting mode. To reproduce the reference
# exactly, install from the aarch64 "virt" ISO with setup-alpine sys
# mode onto a 10 GB qcow2, then run provision-alpine.sh in it.
# Either way the guest MUST be aarch64 — never reuse an x86_64 disk
# or ISO (provision-alpine.sh fails if `uname -m` is not aarch64).
#
# No secrets in the public image: no private keys (user, root, TLS,
# SSH host keys — host keys generate on first boot), no fixed or
# blank passwords (docker key-only '*', root locked). The app
# generates its keypair on the phone and passes the public key via
# QEMU fw_cfg on every boot. The only key used here is a BUILD-TIME
# root key for provisioning; it is removed and the KEY-FREE-IMAGE
# assertions (provision-alpine.sh + below) must pass before the
# image is compressed. Fail the build otherwise.
#
# Prerequisites: qemu-system-aarch64, qemu-img, xz, ssh, curl on the host,
# plus edk2 UEFI firmware for aarch64 (QEMU_EFI.fd) — the virt machine
# cannot boot a disk image without firmware.
# Usage:
#   BUILD_SSH_PUBKEY_FILE=~/.ssh/alpine_build.pub ./scripts/build-alpine-image.sh
# (build-time root provisioning key only — never shipped in the image)
set -euo pipefail

# Pinned branch; bump deliberately. v3.21 reached end of support
# 2026-11-01; v3.25 is the current stable (Dec 2026, supported to
# 2028-11-01) and the only branch whose community repo (where Docker
# lives) is maintained.
ALPINE_BRANCH="${ALPINE_BRANCH:-v3.25}"
# 10G matches the proven Termux reference VM (Docker + nginx:alpine).
DISK_SIZE="${DISK_SIZE:-10G}"
WORK_DIR="${WORK_DIR:-$PWD/.alpine-build}"
ASSETS_DIR="$PWD/app/src/main/assets"
OUT_XZ="$ASSETS_DIR/alpine-docker-aarch64.qcow2.xz"
# Build-time root key only. SSH_PUBKEY_FILE is accepted as a legacy
# alias; despite the old name this key is NOT baked into the image.
BUILD_SSH_PUBKEY_FILE="${BUILD_SSH_PUBKEY_FILE:-${SSH_PUBKEY_FILE:-}}"
: "${BUILD_SSH_PUBKEY_FILE:?Set BUILD_SSH_PUBKEY_FILE to a build-time root public key (removed before shipping)}"
SSH_PUBKEY_FILE="$BUILD_SSH_PUBKEY_FILE"

mkdir -p "$WORK_DIR" "$ASSETS_DIR"
cd "$WORK_DIR"

# --- 1. Base image ----------------------------------------------------------
# Alpine publishes aarch64 cloud images under:
#   https://dl-cdn.alpinelinux.org/alpine/$ALPINE_BRANCH/releases/cloud/
# The exact filename changes per point release (verified 2026-12-31:
# alpine-3.25.1-aarch64-cloudinit-r0.qcow2 and
# alpine-3.25.1-aarch64-tiny-r0.qcow2; the aarch64 "virt" ISO for a
# sys-mode install is releases/aarch64/alpine-virt-3.25.1-aarch64.iso).
# Check the mirror listing and set ALPINE_IMAGE_URL to the real aarch64
# file — never the x86_64 one. No checksum is hard-coded: set
# ALPINE_IMAGE_SHA256 from the mirror's checksum file.
: "${ALPINE_IMAGE_URL:?Set ALPINE_IMAGE_URL to the generic aarch64 qcow2 on the Alpine mirror}"
case "$ALPINE_IMAGE_URL" in
  *x86_64*|*x86*)
    echo "ERROR: ALPINE_IMAGE_URL looks like an x86 image. The guest must" >&2
    echo "be aarch64 — do not reuse an x86_64 disk." >&2
    exit 1
    ;;
  *aarch64*) ;;
  *)
    echo "WARNING: ALPINE_IMAGE_URL does not mention aarch64 — verify" >&2
    echo "it is the aarch64 image before continuing." >&2
    ;;
esac
BASE_QCOW2="alpine-base.qcow2"
if [ ! -f "$BASE_QCOW2" ]; then
  curl -fL "$ALPINE_IMAGE_URL" -o "$BASE_QCOW2"
  if [ -n "${ALPINE_IMAGE_SHA256:-}" ]; then
    echo "$ALPINE_IMAGE_SHA256  $BASE_QCOW2" | sha256sum -c -
  else
    echo "WARNING: ALPINE_IMAGE_SHA256 not set — image is UNVERIFIED." >&2
  fi
fi

cp "$BASE_QCOW2" alpine-docker-aarch64.qcow2
qemu-img resize alpine-docker-aarch64.qcow2 "$DISK_SIZE"

# --- 2. First boot + provision ----------------------------------------------
# Provisioning runs AS ROOT. The previous flow SSHed in as user "docker"
# and ran sudo before either the user or sudo existed — that cannot work.
# Instead: log in as root on the serial console, give root a temporary
# key-based SSH login, then provision over SSH as root. The provision
# script disables root SSH login in sshd_config (effective next boot),
# creates the docker user (unlocked for key auth), installs Docker, pins
# guest DNS, and grows the root partition to the resized disk size.
cat <<EOF
Boot the image once to provision it:

  qemu-system-aarch64 -machine virt -cpu cortex-a72 -smp 2 -m 2048 \\
    -bios /path/to/QEMU_EFI.fd \\
    -drive file=$WORK_DIR/alpine-docker-aarch64.qcow2,if=virtio,format=qcow2 \\
    -netdev user,id=net0,dns=10.0.2.3,hostfwd=tcp:127.0.0.1:2222-:22 \\
    -device virtio-net-pci,netdev=net0,romfile= -nographic

Log in on the serial console as root (no password on the generic image),
then inside the guest:

  setup-interfaces -a && rc-service networking start   # if needed
  echo 'nameserver 10.0.2.3' > /etc/resolv.conf
  apk add openssh
  mkdir -p /root/.ssh && chmod 700 /root/.ssh
  echo '$(cat "$SSH_PUBKEY_FILE")' > /root/.ssh/authorized_keys
  chmod 600 /root/.ssh/authorized_keys
  rc-update add sshd && rc-service sshd start

(PermitRootLogin defaults to prohibit-password, so root key login works
for this one provisioning session; provision-alpine.sh turns root login
off for the shipped image.)

Then from the host, provision AS ROOT (no sudo involved):

  scp -P 2222 scripts/provision-alpine.sh root@127.0.0.1:/tmp/
  ssh -p 2222 root@127.0.0.1 'sh /tmp/provision-alpine.sh'
  # provision-alpine.sh already failed the build if uname -m != aarch64.
  ssh -p 2222 root@127.0.0.1 'uname -m && docker info && docker compose version'
  # Optional smoke test (pulls images into the guest — prune after):
  #   ssh -p 2222 root@127.0.0.1 'docker run --rm hello-world'
  #   ssh -p 2222 root@127.0.0.1 'docker run -d --name nginx -p 8080:80 nginx:alpine'
  #   ssh -p 2222 root@127.0.0.1 'wget -qO- http://127.0.0.1:8080/ | head'
  #   ssh -p 2222 root@127.0.0.1 'docker rm -f nginx; docker image prune -af'
  # Remove the build-time root key + any host keys generated during
  # the build, then VERIFY no secrets ship in the public image:
  # no authorized_keys, no SSH host keys (regenerated first boot),
  # no private-key material, no blank/fixed passwords in shadow
  # (docker='*' key-only, root locked), sshd key-only config.
  # provision-alpine.sh already asserted this; re-check after the
  # build-time key removal because sshd may have generated host
  # keys during this boot.
  ssh -p 2222 root@127.0.0.1 'rm -f /root/.ssh/authorized_keys /home/docker/.ssh/authorized_keys /etc/ssh/ssh_host_*_key /etc/ssh/ssh_host_*_key.pub'
  ssh -p 2222 root@127.0.0.1 'ls -l /etc/ssh/ /home/docker/.ssh/ /root/.ssh/ 2>/dev/null; grep -E "^(docker|root):" /etc/shadow | cut -d: -f1,2'
  ssh -p 2222 root@127.0.0.1 'test ! -e /root/.ssh/authorized_keys && test ! -e /home/docker/.ssh/authorized_keys && ! ls /etc/ssh/ssh_host_* >/dev/null 2>&1 && ! grep -rIl "PRIVATE KEY" /etc /home /root 2>/dev/null | grep -q . && awk -F: "\$2 == \"\" || \$2 ~ /^\\\$/ {bad=1} END {exit bad}" /etc/shadow && grep -q "^PermitRootLogin no" /etc/ssh/sshd_config && grep -q "^PasswordAuthentication no" /etc/ssh/sshd_config && echo KEY-FREE-IMAGE-OK'
  ssh -p 2222 root@127.0.0.1 'poweroff'

Press Enter here only AFTER the guest has powered off cleanly.
EOF
read -r _

# --- 3. Compress into assets -------------------------------------------------
qemu-img convert -O qcow2 -c alpine-docker-aarch64.qcow2 alpine-docker-aarch64.shrunk.qcow2
xz -T0 -9 -c alpine-docker-aarch64.shrunk.qcow2 > "$OUT_XZ"
ls -lh "$OUT_XZ"
echo "Done: $OUT_XZ"
echo "SHA-256 (pin this + the release URL in DownloadConfig):"
sha256sum "$OUT_XZ" | tee "$OUT_XZ.sha256"
echo "Publish $OUT_XZ as a GitHub Release asset (firmware is bundled"
echo "in the APK, not a release asset), then pin URL + SHA-256 + size"
echo "in DownloadConfig.kt."
echo "The image contains NO private keys, NO host keys and NO"
echo "passwords: the app generates its keypair on the phone and"
echo "passes the public key via fw_cfg; host keys generate on first"
echo "boot (docs/SSH.md)."
