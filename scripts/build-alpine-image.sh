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
#      (Docker Engine + Compose plugin + OpenSSH + docker user + your key).
#   3. Shut down cleanly, compress with qemu-img + xz into app assets.
#
# Prerequisites: qemu-system-aarch64, qemu-img, xz, ssh, curl on the host,
# plus edk2 UEFI firmware for aarch64 (QEMU_EFI.fd) — the virt machine
# cannot boot a disk image without firmware.
# Usage:
#   SSH_PUBKEY_FILE=~/.ssh/alpine_vm.pub ./scripts/build-alpine-image.sh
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
: "${SSH_PUBKEY_FILE:?Set SSH_PUBKEY_FILE to the public key to bake into the guest}"

mkdir -p "$WORK_DIR" "$ASSETS_DIR"
cd "$WORK_DIR"

# --- 1. Base image ----------------------------------------------------------
# Alpine publishes generic aarch64 images under:
#   https://dl-cdn.alpinelinux.org/alpine/$ALPINE_BRANCH/releases/aarch64/
# The exact filename changes per point release (e.g.
# generic_alpine-3.25.x-aarch64-uefi-cloudinit-r0.qcow2). Check the mirror
# listing and set ALPINE_IMAGE_URL to the real file. No checksum is
# hard-coded: set ALPINE_IMAGE_SHA256 from the mirror's .sha256 file.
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

  qemu-system-aarch64 -machine virt -cpu max -smp 4 -m 2048 \\
    -bios /path/to/QEMU_EFI.fd \\
    -drive file=$WORK_DIR/alpine-docker-aarch64.qcow2,if=virtio,format=qcow2 \\
    -netdev user,id=net0,dns=1.1.1.1,hostfwd=tcp:127.0.0.1:2222-:22 \\
    -device virtio-net-pci,netdev=net0,romfile= -nographic

Log in on the serial console as root (no password on the generic image),
then inside the guest:

  setup-interfaces -a && rc-service networking start   # if needed
  echo 'nameserver 1.1.1.1' > /etc/resolv.conf
  apk add openssh
  mkdir -p /root/.ssh && chmod 700 /root/.ssh
  echo '$(cat "$SSH_PUBKEY_FILE")' > /root/.ssh/authorized_keys
  chmod 600 /root/.ssh/authorized_keys
  rc-update add sshd && rc-service sshd start

(PermitRootLogin defaults to prohibit-password, so root key login works
for this one provisioning session; provision-alpine.sh turns root login
off for the shipped image.)

Then from the host, provision AS ROOT (no sudo involved):

  scp -P 2222 scripts/provision-alpine.sh "$SSH_PUBKEY_FILE" root@127.0.0.1:/tmp/
  ssh -p 2222 root@127.0.0.1 \
    'SSH_PUBKEY_FILE=/tmp/$(basename "$SSH_PUBKEY_FILE") sh /tmp/provision-alpine.sh'
  ssh -p 2222 root@127.0.0.1 'docker info && docker compose version'
  ssh -p 2222 root@127.0.0.1 'poweroff'

Press Enter here only AFTER the guest has powered off cleanly.
EOF
read -r _

# --- 3. Compress into assets -------------------------------------------------
qemu-img convert -O qcow2 -c alpine-docker-aarch64.qcow2 alpine-docker-aarch64.shrunk.qcow2
xz -T0 -9 -c alpine-docker-aarch64.shrunk.qcow2 > "$OUT_XZ"
ls -lh "$OUT_XZ"
echo "Done: $OUT_XZ"
echo "Reminder: the matching PRIVATE key must end up at files/ssh/id_ed25519"
echo "inside the app (see docs/SSH.md). Never commit it."
