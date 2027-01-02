#!/bin/sh
# provision-alpine.sh — run INSIDE the Alpine guest AS ROOT (serial console
# or root SSH during image build; see build-alpine-image.sh) to turn a
# stock Alpine aarch64 install into the Docker-ready image.
# STATUS: best-effort, untested end-to-end. Idempotent where practical.
#
# The shipped image contains NO private keys and NO passwords:
# no SSH user key, no root key, no TLS keys, no SSH host keys
# (generated on first boot — see dockdroid-ssh-key service), docker
# is key-only ('*' in shadow, not a password), root is locked.
# Assertions at the end of this script fail the build otherwise.
# The app generates its keypair
# on the phone and passes the public key via QEMU fw_cfg
# (opt/dockdroid/ssh_pubkey) on every boot; this script installs an
# OpenRC service that reads it and writes ~docker/.ssh/authorized_keys.
# A baked-in key would let anyone who downloads the public image log
# into everyone else's VM.
#
# Optional env:
#   GUEST_DNS        resolver to pin in the guest (default: 10.0.2.3,
#                    slirp DNS forwarder; must match VmConfig.guestDns)
#   PREPULL_IMAGES   space-separated images to pull into the image at
#                    build time, e.g. "nginx:alpine hello-world".
#                    First deploy of a pre-pulled image skips the
#                    registry pull — the main deploy cost under TCG
#                    (hello-world pull+run measured 97s vs 50s cached;
#                    nginx pull is larger). Cost: image size grows by
#                    the layers (nginx:alpine ~20 MB compressed in
#                    qcow2, estimate). Recommended for guest-v2.
#   GUEST_NOBARRIER  set to 1 to add ext4 nobarrier to fstab
#                    (faster journal; corruption risk if QEMU
#                    is killed — default off, app toggle too)
#   GUEST_QUIET      set to 1 to append quiet loglevel=3 to
#                    the kernel cmdline (default off: boot
#                    diagnostics in Logs are worth more)
#   REGISTRY_MIRROR  optional Docker registry mirror URL written to
#                    /etc/docker/daemon.json registry-mirrors. Only
#                    helps if the mirror is genuinely closer/faster
#                    from the phone network; unmeasured, off by
#                    default.
set -eu

if [ "$(id -u)" -ne 0 ]; then
  echo "ERROR: run this as root (serial console or root SSH), not via sudo" >&2
  echo "before sudo is configured." >&2
  exit 1
fi

GUEST_DNS="${GUEST_DNS:-10.0.2.3}"

# --- Architecture guard ------------------------------------------------------
# The guest MUST be aarch64 (the app runs qemu-system-aarch64). The ISO
# seen in the author's folder was x86_64 — never reuse an x86_64 disk:
# its binaries cannot run in the aarch64 VM. Fail loudly here rather
# than shipping a wrong-arch image.
ARCH="$(uname -m)"
if [ "$ARCH" != "aarch64" ]; then
  echo "ERROR: guest architecture is '$ARCH', expected 'aarch64'." >&2
  echo "ERROR: do not reuse an x86_64 disk/ISO for DockDroid." >&2
  exit 1
fi
echo "Guest architecture: $ARCH (ok)"

# --- DNS -------------------------------------------------------------------
# Guest DNS default is slirp's forwarder 10.0.2.3. Do NOT pin a
# public resolver: 1.1.1.1 timed out on the author's phone
# (2026-12-31), and unpatched 10.0.2.3 ALSO timed out in-app —
# Termux libslirp reads upstreams from Termux's private
# resolv.conf. The fetch script patches that path to the app's
# r.conf, and the app also runs a DNS proxy at guest 10.0.2.2 and
# heals resolv.conf to whichever path is live (GuestDns/DnsProxy).
# Baking 10.0.2.3 here covers early boot before the heal runs.
# The app sets dns=10.0.2.3 in the netdev, and we also pin it in
# the guest: resolv.conf.head is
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
# crun (C OCI runtime): ~2x faster container start than runc
# (Go) on native hosts; under TCG the saving is multiplied.
# Optional: if the package is unavailable, runc stays default.
apk add crun || echo "WARNING: crun unavailable; keeping runc" >&2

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
# locked accounts. Set the password field to '*': '*' is NOT a
# password and NOT blank — no password can ever match it, so password
# login is impossible, but the account is not locked, so key auth
# works. (Blank would be an empty field; a fixed password would be a
# $hash. Both are rejected by the assertions below.)
echo 'docker:*' | chpasswd -e

# Passwordless sudo for the docker user so the app can `sudo poweroff`.
mkdir -p /etc/sudoers.d
echo 'docker ALL=(ALL) NOPASSWD: ALL' > /etc/sudoers.d/docker
chmod 440 /etc/sudoers.d/docker

# --- SSH key via fw_cfg (no key baked into the image) -------------------------
# The app passes its public key on every boot:
#   -fw_cfg name=opt/dockdroid/ssh_pubkey,string=ssh-ed25519\ AAAA...\ dockdroid
# The guest kernel exposes it at
#   /sys/firmware/qemu_fw_cfg/by_name/opt/dockdroid/ssh_pubkey/raw
# This service runs every boot (idempotent): it installs the current
# app key as ~docker/.ssh/authorized_keys, replacing any previous one
# (so reinstalling the app / rotating the key just works), and removes
# authorized_keys entirely when no key is passed — a stale key must
# not keep working after the app identity changes.
mkdir -p /usr/local/sbin
cat > /usr/local/sbin/dockdroid-install-ssh-key <<'EOS'
#!/bin/sh
# Install the app SSH public key passed via QEMU fw_cfg. See
# scripts/provision-alpine.sh in the DockDroid repo.
set -u
# SSH host keys are NOT baked into the public image (every install
# would share the same host private key). Generate them on first
# boot if missing; later boots keep the generated keys. This runs
# before sshd (OpenRC depend). Alpine's sshd init may also do this,
# but do not rely on it.
if ! ls /etc/ssh/ssh_host_*_key >/dev/null 2>&1; then
  echo "dockdroid-ssh-key: generating SSH host keys (first boot)"
  ssh-keygen -A
fi
FW_CFG_DIR=/sys/firmware/qemu_fw_cfg/by_name/opt/dockdroid/ssh_pubkey
# With rc_parallel="YES" this service can run before the
# qemu_fw_cfg module is loaded (verified 2027-01-01: parallel
# boot left authorized_keys absent and SSH unusable). Load the
# module explicitly and wait briefly for the sysfs entry.
modprobe qemu_fw_cfg 2>/dev/null || true
KEY=""
attempt=0
while [ "$attempt" -lt 30 ]; do
  for candidate in "$FW_CFG_DIR/raw" "$FW_CFG_DIR" \
      /sys/firmware/qemu_fw_cfg/by_name/opt/dockdroid/ssh_pubkey/raw; do
    if [ -f "$candidate" ]; then
      KEY="$(tr -d '\000' < "$candidate" | head -n 1)"
      [ -n "$KEY" ] && break
    fi
  done
  [ -n "$KEY" ] && break
  attempt=$((attempt + 1))
  sleep 1
done
SSH_DIR=/home/docker/.ssh
mkdir -p "$SSH_DIR"
chown docker:docker "$SSH_DIR"
chmod 700 "$SSH_DIR"
case "$KEY" in
  ssh-ed25519\ *)
    printf '%s\n' "$KEY" > "$SSH_DIR/authorized_keys"
    chown docker:docker "$SSH_DIR/authorized_keys"
    chmod 600 "$SSH_DIR/authorized_keys"
    echo "dockdroid-ssh-key: installed app public key from fw_cfg"
    ;;
  "")
    rm -f "$SSH_DIR/authorized_keys"
    echo "dockdroid-ssh-key: WARNING no fw_cfg key" \
      "(opt/dockdroid/ssh_pubkey) — SSH login disabled" >&2
    ;;
  *)
    rm -f "$SSH_DIR/authorized_keys"
    echo "dockdroid-ssh-key: WARNING fw_cfg value is not an" \
      "ssh-ed25519 key — SSH login disabled" >&2
    ;;
esac
EOS
chmod 755 /usr/local/sbin/dockdroid-install-ssh-key

cat > /etc/init.d/dockdroid-ssh-key <<'EOS'
#!/sbin/openrc-run
description="Install DockDroid app SSH key from QEMU fw_cfg"
depend() {
    need localmount
    after modules
    before sshd
}
start() {
    ebegin "Installing DockDroid SSH key from fw_cfg"
    /usr/local/sbin/dockdroid-install-ssh-key
    eend $?
}
EOS
chmod 755 /etc/init.d/dockdroid-ssh-key
rc-update add dockdroid-ssh-key boot

# Belt and braces: the shipped image must contain no authorized_keys
# at all (build-time root key included). The fw_cfg service creates
# docker's on every boot; root login is disabled below.
rm -f /home/docker/.ssh/authorized_keys /root/.ssh/authorized_keys
if [ -e /home/docker/.ssh/authorized_keys ] || [ -e /root/.ssh/authorized_keys ]; then
  echo "ERROR: authorized_keys still present — refusing to ship a key" >&2
  echo "ERROR: baked into the public image." >&2
  exit 1
fi

# --- Boot speed ----------------------------------------------------------------
# Parallel OpenRC service startup: services with satisfied deps start
# concurrently instead of strictly one-by-one. Under TCG every serial
# second is multiplied, so this is a cheap win (exact saving
# unmeasured; needs guest-v2 phone measurement — docs/SPEED.md).
if grep -q '^#\?rc_parallel=' /etc/rc.conf; then
  sed -i 's/^#\?rc_parallel=.*/rc_parallel="YES"/' /etc/rc.conf
else
  echo 'rc_parallel="YES"' >> /etc/rc.conf
fi
# Entropy: the app passes virtio-rng, so no haveged needed. Hostname
# is static in the image; no DHCP hostname wait. fsck on a clean
# shutdown is a no-op pass; unclean shutdowns still check (deliberate
# — skipping fsck risks silent corruption after a killed QEMU).
#
# GRUB menu timeout: trim to 1s (real-time seconds saved every cold
# boot; 1s not 0 keeps a brief menu-interrupt window for recovery).
# In-place sed of existing lines only — never grub-mkconfig, which
# could rewrite entries. Missing config is a warning, not a failure
# (layout varies; the app also heals this at runtime on old images,
# GuestGrubTimeout).
GRUB_FOUND=0
for f in /boot/grub/grub.cfg /boot/grub.cfg /boot/efi/EFI/*/grub.cfg /boot/efi/grub/grub.cfg /boot/EFI/*/grub.cfg /efi/EFI/*/grub.cfg; do
  [ -f "$f" ] || continue
  GRUB_FOUND=1
  sed -i 's/^set timeout=.*/set timeout=1/' "$f"
done
if [ -f /etc/default/grub ]; then
  GRUB_FOUND=1
  sed -i 's/^#\?GRUB_TIMEOUT=.*/GRUB_TIMEOUT=1/' /etc/default/grub
fi
if [ "$GRUB_FOUND" = 1 ]; then
  echo "GRUB menu timeout set to 1s"
else
  echo "WARNING: no GRUB config found; menu timeout left as-is" >&2
fi
# The Alpine tiny/cloud aarch64 image actually boots via Limine
# (ESP mounted at /boot, /boot/limine/limine.conf, timeout: 10
# stock — verified in guest-v1 2027-01-01; the GRUB heal on the
# author's phone reported NOT_FOUND for this reason). Trim it
# the same way: in-place sed, 1s not 0.
for f in /boot/limine/limine.conf /boot/efi/limine/limine.conf /efi/limine/limine.conf; do
  [ -f "$f" ] || continue
  sed -i 's/^timeout:.*/timeout: 1/' "$f"
  echo "Limine menu timeout set to 1s ($f)"
done
# mitigations=off: under TCG the guest ISA is emulated, so
# speculative-execution mitigations cost cycles and protect
# against a channel that does not exist (Podroid reports
# 5-15% syscall-heavy; unmeasured on DockDroid yet). Append
# to existing cmdline/linux lines only, idempotently. The
# app heals the same onto old images at READY
# (GuestKernelCmdline) and can be toggled in Server mode.
for f in /boot/limine/limine.conf /boot/efi/limine/limine.conf /efi/limine/limine.conf; do
  [ -f "$f" ] || continue
  if grep -qs '^[[:space:]]*cmdline:' "$f" && ! grep -qs 'mitigations=off' "$f"; then
    sed -i '/^[[:space:]]*cmdline:/s/$/ mitigations=off/' "$f"
    echo "mitigations=off appended to Limine cmdline ($f)"
  fi
done
for f in /boot/grub/grub.cfg /boot/grub.cfg /boot/efi/EFI/*/grub.cfg /boot/EFI/*/grub.cfg /efi/EFI/*/grub.cfg; do
  [ -f "$f" ] || continue
  if grep -qs '^[[:space:]]*linux' "$f" && ! grep -qs 'mitigations=off' "$f"; then
    sed -i '/^[[:space:]]*linux/s/$/ mitigations=off/' "$f"
    echo "mitigations=off appended to GRUB linux lines ($f)"
  fi
done

# --- Services ------------------------------------------------------------------
# networking must also be in boot: the tiny cloud image only enables
# it in default, and docker (boot) then fails with "cannot start
# docker as networking would not start" (found in boot verification
# of the first built image, 2026-12-31).
rc-update add networking boot || true
rc-update add docker boot
rc-update add sshd boot
# OpenRC trim (app heals same onto old images,
# GuestOpenRcTrim; author 2027-01-02 OpenRC->sshd 149s,
# stop 58s): drop swap/cloud-getty (serial login unusable,
# no passwords), drop default duplicates, cap stop waits.
# Docker init default retry TERM/60/KILL/10 matched the
# 58s stop; daemon shutdown-timeout is 5 (below).
rc-update del swap boot 2>/dev/null || true
rc-update del cloud-getty boot 2>/dev/null || true
rc-update del cloud-getty default 2>/dev/null || true
rc-update del sshd default 2>/dev/null || true
rc-update del networking default 2>/dev/null || true
for kv in 'rc_tty_number=1' 'rc_timeout_stopsec="30"'; do
  key="${kv%%=*}"
  if grep -q "^#\?$key=" /etc/rc.conf; then
    sed -i "s|^#\?$key=.*|$kv|" /etc/rc.conf
  else
    echo "$kv" >> /etc/rc.conf
  fi
done
mkdir -p /etc/conf.d
for fkv in 'docker DOCKER_RETRY="TERM/25/KILL/5"' \
    'sshd key_types_to_generate="ed25519"'; do
  set -- $fkv; file="/etc/conf.d/$1"; kv="$2"; key="${kv%%=*}"
  touch "$file"
  if grep -q "^#\?$key=" "$file"; then
    sed -i "s|^#\?$key=.*|$kv|" "$file"
  else
    echo "$kv" >> "$file"
  fi
done
# Boot stage markers on the serial console: OpenRC service
# lines may go to tty1/syslog, not ttyAMA0, so the app saw
# OpenRC at 40.5s then nothing until READY 339s (author
# boot 2027-01-02). This service depends after sshd+docker
# in boot and prints explicit markers the app timestamps.
cat > /etc/init.d/dockdroid-boot-markers <<'EOS'
#!/sbin/openrc-run
description="DockDroid boot stage markers to serial console"
depend() {
    after sshd docker networking
}
start() {
    for dev in /dev/ttyAMA0 /dev/console; do
        [ -w "$dev" ] && echo "dockdroid-marker: sshd docker services started" > "$dev" 2>/dev/null
    done
    return 0
}
EOS
chmod 755 /etc/init.d/dockdroid-boot-markers
rc-update add dockdroid-boot-markers boot
# sshd auth speed: no reverse-DNS lookup per login (classic
# multi-second SSH delay; under TCG it stretches further),
# no GSSAPI attempt. Key auth only already.
for kv in "UseDNS no" "GSSAPIAuthentication no"; do
  key="${kv%% *}"
  if grep -q "^#\?$key" /etc/ssh/sshd_config; then
    sed -i "s/^#\?$key.*/$kv/" /etc/ssh/sshd_config
  else
    echo "$kv" >> /etc/ssh/sshd_config
  fi
done
echo "sshd UseDNS/GSSAPI disabled for fast key auth"
# Tuned daemon.json, written before docker starts so the
# daemon picks it up on first start: parallel layer downloads
# (10 vs default 3), local log driver with rotation,
# live-restore, crun default runtime when installed, optional
# registry mirror (see header). storage-driver deliberately
# unset: overlay2 is the modern default and pinning/changing
# it can orphan existing images. The app heals the same
# tuning (minus crun/mirror) onto old images only when
# daemon.json is absent (GuestDockerDaemon).
mkdir -p /etc/docker
{
  echo '{'
  echo '  "max-concurrent-downloads": 10,'
  echo '  "log-driver": "local",'
  echo '  "log-opts": {"max-size": "10m", "max-file": "3"},'
  printf '  "live-restore": true,\n  "shutdown-timeout": 5'
  if command -v crun >/dev/null 2>&1; then
    printf ',\n  "runtimes": {"crun": {"path": "%s"}},' "$(command -v crun)"
    printf '\n  "default-runtime": "crun"'
  fi
  if [ -n "${REGISTRY_MIRROR:-}" ]; then
    printf ',\n  "registry-mirrors": ["%s"]' "$REGISTRY_MIRROR"
  fi
  printf '\n}\n'
} > /etc/docker/daemon.json
echo "Docker daemon tuning written: $(cat /etc/docker/daemon.json)"
[ -n "${REGISTRY_MIRROR:-}" ] && \
  echo "Registry mirror configured: $REGISTRY_MIRROR"
rc-service docker start || true
rc-service sshd start || true
# Overlay metacopy (metadata-only copy-up, Podroid parity):
# only for the classic overlay2 driver, with the documented
# spelling overlay2.mountopt=metacopy=on. Docker 29 fresh
# installs default to the containerd overlayfs snapshotter,
# where overlay2 storage-opts do not apply — metacopy there
# is containerd snapshotter mount_options, unverified on
# Alpine's dockerd/containerd wiring, so skip and say so
# rather than writing config that may break dockerd start.
DOCKER_DRIVER="$(docker info --format '{{.Driver}}' 2>/dev/null || true)"
echo "Docker storage driver: ${DOCKER_DRIVER:-unknown}"
if [ "$DOCKER_DRIVER" = overlay2 ]; then
  if ! grep -qs 'metacopy' /etc/docker/daemon.json; then
    sed -i 's/"live-restore": true/"live-restore": true,\n  "storage-opts": ["overlay2.mountopt=metacopy=on"]/' \
      /etc/docker/daemon.json
    rc-service docker restart || true
    echo "overlay2 metacopy enabled; verify: docker info"
  fi
else
  echo "WARNING: metacopy skipped (driver is not overlay2;" >&2
  echo "WARNING: containerd snapshotter config unverified)" >&2
fi

# Pre-pull common images into the shipped image (see header). Needs
# working DNS at build time; failure is loud but not fatal — the
# image still works, first deploy just pulls as before.
if [ -n "${PREPULL_IMAGES:-}" ]; then
  for img in $PREPULL_IMAGES; do
    echo "Pre-pulling $img ..."
    docker pull "$img" || \
      echo "WARNING: pre-pull of $img failed (continuing)" >&2
  done
  docker images || true
fi

# Key-only SSH: no password login, no root login. NOTE: this takes effect
# on the next sshd restart/reboot, so a root SSH session used for image
# building keeps working until poweroff — by design.
sed -i 's/^#\?PasswordAuthentication.*/PasswordAuthentication no/' /etc/ssh/sshd_config
sed -i 's/^#\?PermitRootLogin.*/PermitRootLogin no/' /etc/ssh/sshd_config
grep -q '^PasswordAuthentication' /etc/ssh/sshd_config || \
  echo 'PasswordAuthentication no' >> /etc/ssh/sshd_config
grep -q '^PermitRootLogin' /etc/ssh/sshd_config || \
  echo 'PermitRootLogin no' >> /etc/ssh/sshd_config

# SSH local forwarding: the app TCP proxy relays phone ports to
# guest ports over SSH direct-tcpip channels (fallback when QEMU
# dynamic hostfwd_add refuses — see TcpForwardProxy). Alpine's
# openssh ships "AllowTcpForwarding no", which refuses every such
# channel. "local" permits the app's direct-tcpip channels while
# still forbidding remote (-R) listeners in the guest. Rewrite
# ALL AllowTcpForwarding lines (sshd uses the first obtained
# value); append if none exists. Idempotent. Images built before
# this are healed at runtime by the app (GuestSshForwarding).
sed -i 's/^#\?AllowTcpForwarding.*/AllowTcpForwarding local/' /etc/ssh/sshd_config
grep -q '^AllowTcpForwarding local' /etc/ssh/sshd_config || \
  echo 'AllowTcpForwarding local' >> /etc/ssh/sshd_config

# --- Guest I/O tuning + slimming ----------------------------------------------
# fstab: root is already noatime in the tiny image (verified
# guest-v2); add commit=60 (batch journal commits; up to ~60s
# metadata loss on hard kill, fs stays consistent). The app
# also remounts with these at READY on old images
# (GuestTuning), plus mq-deadline scheduler (runtime-only).
if [ -f /etc/fstab ]; then
  if grep -qsE '^LABEL=/[[:space:]]' /etc/fstab && \
      ! grep -qs 'commit=60' /etc/fstab; then
    sed -i -E '/^LABEL=\/[[:space:]]/s/(defaults,noatime)/\1,commit=60/' \
      /etc/fstab
    echo "fstab root: commit=60 added"
  fi
  if [ "${GUEST_NOBARRIER:-}" = 1 ] && \
      ! grep -qs 'nobarrier' /etc/fstab; then
    sed -i -E '/^LABEL=\/[[:space:]]/s/(commit=60)/\1,nobarrier/' \
      /etc/fstab
    echo "WARNING: fstab root nobarrier (GUEST_NOBARRIER=1)"
  fi
fi
# quiet loglevel=3 only when explicitly requested (see header).
if [ "${GUEST_QUIET:-}" = 1 ]; then
  for f in /boot/limine/limine.conf /boot/efi/limine/limine.conf /efi/limine/limine.conf; do
    [ -f "$f" ] || continue
    if grep -qs '^[[:space:]]*cmdline:' "$f" && ! grep -qs 'loglevel=3' "$f"; then
      sed -i '/^[[:space:]]*cmdline:/s/$/ quiet loglevel=3/' "$f"
      echo "quiet loglevel=3 appended ($f)"
    fi
  done
fi
# Slimming (audit: docs/SPEED.md "Guest slimming audit";
# verified against guest-v2 runlevels/world 2027-01-02):
# - swap service: no swap partition in the image; zram (app
#   toggle) is swapon'ed manually at READY. Disable.
# - rc_tty_number 12 -> 1: one serial console is all we use.
# - grow tools were provision-only; remove after the grow
#   above (findmnt/e2fsprogs-extra/cloud-utils-growpart).
#   e2fsprogs itself stays (fsck). doas duplicates sudo.
# Kept deliberately: acpid (ACPI powerdown), chronyd (clock
# after snapshot resume, default runlevel), hwdrivers/
# modules (virtio), syslog, sshd,
# networking, docker. nvme-cli/sgdisk/dosfstools/
# limine-efi-updater stay for now (small; removal untested
# against image rebuild tooling — see audit).
if grep -q '^rc_tty_number=' /etc/rc.conf; then
  sed -i 's/^rc_tty_number=.*/rc_tty_number=1/' /etc/rc.conf
fi
apk del cloud-utils-growpart e2fsprogs-extra findmnt doas \
  2>/dev/null || echo "WARNING: slimming apk del partially failed" >&2
# Caches/logs: apk cache is empty in guest-v2 already; keep
# it that way and drop build-time logs/tmp.
rm -rf /var/cache/apk/* /tmp/* 2>/dev/null || true
find /var/log -type f -exec truncate -s 0 {} + 2>/dev/null || true

# --- No secrets in the public image -------------------------------------------
# Root: locked, no password login (PermitRootLogin no above). Locking
# here does not kill a build-time root SSH session already connected.
echo 'root:!' | chpasswd -e

# Delete SSH host keys generated during provisioning/build. They are
# regenerated on first boot by dockdroid-ssh-key (ssh-keygen -A).
# A baked-in host private key would be identical for every install.
rm -f /etc/ssh/ssh_host_*_key /etc/ssh/ssh_host_*_key.pub

# Assertions — fail the build rather than ship secrets. Checks:
#  - no authorized_keys (docker/root), no host keys
#  - no private-key material in /etc, /home, /root
#  - /etc/shadow: no blank passwords, no password hashes anywhere;
#    docker is exactly '*', root is locked ('!' or '*')
#  - sshd_config: PermitRootLogin no, PasswordAuthentication no
FAIL=0
for f in /home/docker/.ssh/authorized_keys /root/.ssh/authorized_keys; do
  [ -e "$f" ] && { echo "ERROR: $f present in image" >&2; FAIL=1; }
done
if ls /etc/ssh/ssh_host_* >/dev/null 2>&1; then
  echo "ERROR: SSH host keys present in image:" >&2
  ls -l /etc/ssh/ssh_host_* >&2
  FAIL=1
fi
if grep -rIl 'PRIVATE KEY' /etc /home /root 2>/dev/null | grep -q .; then
  echo "ERROR: private key material found in image:" >&2
  grep -rIl 'PRIVATE KEY' /etc /home /root 2>/dev/null >&2
  FAIL=1
fi
# shadow field 2: empty = blank password, $... = fixed password hash.
if awk -F: '$2 == "" || $2 ~ /^\$/ {print "ERROR: usable password for " $1; bad=1} END {exit bad}' /etc/shadow; then
  :
else
  FAIL=1
fi
DOCKER_SHADOW="$(awk -F: '$1 == "docker" {print $2}' /etc/shadow)"
[ "$DOCKER_SHADOW" = "*" ] || {
  echo "ERROR: docker shadow field is '$DOCKER_SHADOW', expected '*'" >&2
  FAIL=1
}
ROOT_SHADOW="$(awk -F: '$1 == "root" {print $2}' /etc/shadow)"
case "$ROOT_SHADOW" in
  '!'|'*'|'!!'|'!*') ;;
  *) echo "ERROR: root shadow field '$ROOT_SHADOW' is not locked" >&2; FAIL=1 ;;
esac
grep -q '^PermitRootLogin no' /etc/ssh/sshd_config || {
  echo "ERROR: PermitRootLogin no not set" >&2; FAIL=1; }
grep -q '^PasswordAuthentication no' /etc/ssh/sshd_config || {
  echo "ERROR: PasswordAuthentication no not set" >&2; FAIL=1; }
grep -q '^AllowTcpForwarding local' /etc/ssh/sshd_config || {
  echo "ERROR: AllowTcpForwarding local not set (app TCP proxy" >&2
  echo "ERROR: direct-tcpip channels would be refused)" >&2; FAIL=1; }
if grep -qE '^AllowTcpForwarding[[:space:]]+(no|yes|remote|all)' \
    /etc/ssh/sshd_config; then
  echo "ERROR: conflicting AllowTcpForwarding line in sshd_config" >&2
  FAIL=1
fi
echo "Image /etc/ssh contents:"
ls -l /etc/ssh/
echo "Shadow entries (docker/root):"
grep -E '^(docker|root):' /etc/shadow | cut -d: -f1,2
if [ "$FAIL" -ne 0 ]; then
  echo "ERROR: KEY-FREE-IMAGE CHECK FAILED — do not ship this image." >&2
  exit 1
fi
echo "KEY-FREE-IMAGE-OK: no private keys, no host keys, no passwords"

echo "Provisioning done. Verify with: docker info && docker compose version"
