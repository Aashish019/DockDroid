#!/usr/bin/env bash
# build-alpine-image.sh — build alpine-docker-aarch64.qcow2.xz, the guest
# image the app extracts on first launch.
#
# STATUS: BEST-EFFORT / UNTESTED. The flow is the standard one, but it has
# not been run end-to-end by the author. Expect to fix details (exact
# Alpine image filename on the mirror, first-boot timing under emulation).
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

ALPINE_BRANCH="${ALPINE_BRANCH:-v3.21}"     # pinned branch; bump deliberately
DISK_SIZE="${DISK_SIZE:-8G}"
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
# generic_alpine-3.21.x-aarch64-uefi-cloudinit-r0.qcow2). Check the mirror
# listing and set ALPINE_IMAGE_URL to the real file. No checksum is
# hard-coded: set ALPINE_IMAGE_SHA256 from the mirror's .sha256 file.
: "${ALPINE_IMAGE_URL:?Set ALPINE_IMAGE_URL to the generic aarch64 qcow2 on the Alpine mirror}"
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
# The generic image expects cloud-init or a serial-console login to set up
# the first user. Two honest options:
#   a) Attach a cloud-init seed ISO (user-data with your SSH key + packages).
#   b) Boot with -nographic, log in as root on the serial console (no
#      password on the generic image), run setup-sshd / adduser manually,
#      then run provision-alpine.sh.
# This script prints the boot command and waits; provisioning over SSH is
# automated once sshd is reachable on localhost:2222.
cat <<EOF
Boot the image once to provision it:

  qemu-system-aarch64 -machine virt -cpu max -smp 4 -m 2048 \\
    -bios /path/to/QEMU_EFI.fd \\
    -drive file=$WORK_DIR/alpine-docker-aarch64.qcow2,if=virtio,format=qcow2 \\
    -netdev user,id=net0,hostfwd=tcp::2222-:22 \\
    -device virtio-net-pci,netdev=net0 -nographic

Log in on the serial console, then inside the guest:
  setup-interfaces -a && rc-service networking start   # if needed
  apk add openssh sudo
  rc-update add sshd && rc-service sshd start
  adduser -D docker && addgroup docker docker
  mkdir -p /home/docker/.ssh
  echo '$(cat "$SSH_PUBKEY_FILE")' > /home/docker/.ssh/authorized_keys
  chown -R docker:docker /home/docker/.ssh && chmod 700 /home/docker/.ssh

Then from the host:
  scp -P 2222 scripts/provision-alpine.sh docker@127.0.0.1:/tmp/
  ssh -p 2222 docker@127.0.0.1 'sudo sh /tmp/provision-alpine.sh'
  ssh -p 2222 docker@127.0.0.1 'sudo poweroff'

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
