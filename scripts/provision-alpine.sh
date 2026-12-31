#!/bin/sh
# provision-alpine.sh — run INSIDE the Alpine guest AS ROOT (serial console
# or root SSH during image build; see build-alpine-image.sh) to turn a
# stock Alpine aarch64 install into the Docker-ready image.
# STATUS: best-effort, untested end-to-end. Idempotent where practical.
#
# Optional env:
#   SSH_PUBKEY_FILE  public key to install for user "docker"
#                    (default: /tmp/alpine_vm_key.pub if present)
#   GUEST_DNS        resolver to pin in the guest (default: 1.1.1.1;
#                    must match VmConfig.guestDns in the app)
set -eu

if [ "$(id -u)" -ne 0 ]; then
  echo "ERROR: run this as root (serial console or root SSH), not via sudo" >&2
  echo "before sudo is configured." >&2
  exit 1
fi

GUEST_DNS="${GUEST_DNS:-1.1.1.1}"
SSH_PUBKEY_FILE="${SSH_PUBKEY_FILE:-/tmp/alpine_vm_key.pub}"

# --- DNS -------------------------------------------------------------------
# QEMU slirp's default DNS forwarding (10.0.2.3 -> host resolver) is
# unreliable when the host is an Android app. The app pins dns=1.1.1.1 in
# the netdev, and we also pin it in the guest: resolv.conf.head is
# prepended by Alpine's udhcpc script on every DHCP lease, so this
# survives reboots; resolv.conf covers the current boot.
printf 'nameserver %s\n' "$GUEST_DNS" > /etc/resolv.conf.head
printf 'nameserver %s\n' "$GUEST_DNS" > /etc/resolv.conf

# --- Repositories ------------------------------------------------------------
# Docker lives in Alpine's community repository. Community is only
# maintained for the LATEST stable branch, which is why the image must be
# built on a current release (see ALPINE_BRANCH in build-alpine-image.sh).
# Derive the branch from the installed release instead of hard-coding it,
# so this script stays correct when the base image is bumped.
ALPINE_BRANCH="v$(cut -d. -f1,2 /etc/alpine-release)"
cat > /etc/apk/repositories <<EOF
https://dl-cdn.alpinelinux.org/alpine/$ALPINE_BRANCH/main
https://dl-cdn.alpinelinux.org/alpine/$ALPINE_BRANCH/community
EOF

apk update
# findmnt is its own Alpine subpackage (from util-linux) and is NOT in the
# base image; without it the partition-grow below would silently skip.
apk add docker docker-cli-compose openssh sudo \
  cloud-utils-growpart e2fsprogs-extra findmnt

# --- Grow root filesystem to fill the disk -----------------------------------
# build-alpine-image.sh qemu-img-resizes the qcow2 (default 10G), but the
# partition/filesystem inside still has the base image's size until grown.
# Best-effort and guarded: exact layout depends on the base image.
# Failures here are LOUD (stderr WARNING) but do not abort provisioning:
# a small root fs is recoverable later, a half-provisioned image is not.
echo "Root filesystem before grow:"
df -h / || echo "WARNING: df -h / failed" >&2
if ! command -v findmnt >/dev/null 2>&1; then
  echo "WARNING: findmnt not found even after apk add — partition grow" >&2
  echo "WARNING: SKIPPED. Root fs may be much smaller than the disk." >&2
  ROOT_SRC=""
else
  ROOT_SRC="$(findmnt -n -o SOURCE / 2>/dev/null || true)"
fi
case "$ROOT_SRC" in
  /dev/vda[0-9]*|/dev/sda[0-9]*|/dev/nvme[0-9]n[0-9]p[0-9]*)
    DISK="$(printf '%s' "$ROOT_SRC" | sed -E 's/p?[0-9]+$//')"
    PART="$(printf '%s' "$ROOT_SRC" | grep -oE '[0-9]+$')"
    echo "Growing $ROOT_SRC (disk $DISK partition $PART) to fill the disk..."
    growpart "$DISK" "$PART" || \
      echo "WARNING: growpart failed or nothing to grow (continuing)" >&2
    resize2fs "$ROOT_SRC" || \
      echo "WARNING: resize2fs failed (continuing; check fs type)" >&2
    ;;
  *)
    echo "WARNING: root device '$ROOT_SRC' not recognised; partition" >&2
    echo "WARNING: grow SKIPPED. Grow manually if the disk was resized" >&2
    echo "WARNING: (growpart + resize2fs), then check df -h /." >&2
    ;;
esac
echo "Root filesystem after grow:"
df -h / || echo "WARNING: df -h / failed" >&2

# --- docker user ---------------------------------------------------------------
# The app SSHes in as user "docker" (key auth only) and runs docker
# commands, so that user must be in the docker group. Note: docker-group
# membership is effectively root inside the guest — acceptable here because
# the guest is a single-user sandbox VM, but do not reuse this image as a
# multi-user server.
#
# If the docker GROUP already exists (the docker package creates it) but
# the user does not, plain `adduser -D docker` fails because BusyBox
# adduser tries to create a same-named group. Pass -G in that case.
if ! id docker >/dev/null 2>&1; then
  if getent group docker >/dev/null 2>&1; then
    adduser -D -G docker docker
  else
    adduser -D docker
  fi
fi
if ! id -nG docker | tr ' ' '\n' | grep -qx docker; then
  addgroup docker docker
fi

# `adduser -D` leaves the account LOCKED ('!' in /etc/shadow), and sshd
# with UsePAM=no (Alpine default) may reject even key-based login for
# locked accounts. Set the password field to '*': no password login is
# possible, but the account is not locked, so key auth works.
echo 'docker:*' | chpasswd -e

# Passwordless sudo for the docker user so the app can `sudo poweroff`.
mkdir -p /etc/sudoers.d
echo 'docker ALL=(ALL) NOPASSWD: ALL' > /etc/sudoers.d/docker
chmod 440 /etc/sudoers.d/docker

# Install the app's public key if supplied.
if [ -f "$SSH_PUBKEY_FILE" ]; then
  mkdir -p /home/docker/.ssh
  cp "$SSH_PUBKEY_FILE" /home/docker/.ssh/authorized_keys
  chown -R docker:docker /home/docker/.ssh
  chmod 700 /home/docker/.ssh
  chmod 600 /home/docker/.ssh/authorized_keys
  echo "Installed SSH public key for user docker from $SSH_PUBKEY_FILE"
else
  echo "WARNING: no public key at $SSH_PUBKEY_FILE — the app will not be" >&2
  echo "able to SSH in until authorized_keys is installed for docker." >&2
fi

# --- Services ------------------------------------------------------------------
rc-update add docker boot
rc-update add sshd boot
rc-service docker start || true
rc-service sshd start || true

# Key-only SSH: no password login, no root login. NOTE: this takes effect
# on the next sshd restart/reboot, so a root SSH session used for image
# building keeps working until poweroff — by design.
sed -i 's/^#\?PasswordAuthentication.*/PasswordAuthentication no/' /etc/ssh/sshd_config
sed -i 's/^#\?PermitRootLogin.*/PermitRootLogin no/' /etc/ssh/sshd_config
grep -q '^PasswordAuthentication' /etc/ssh/sshd_config || \
  echo 'PasswordAuthentication no' >> /etc/ssh/sshd_config
grep -q '^PermitRootLogin' /etc/ssh/sshd_config || \
  echo 'PermitRootLogin no' >> /etc/ssh/sshd_config

echo "Provisioning done. Verify with: docker info && docker compose version"
