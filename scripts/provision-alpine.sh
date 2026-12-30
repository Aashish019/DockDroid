#!/bin/sh
# provision-alpine.sh — run INSIDE the Alpine guest (as root or via sudo)
# to turn a stock Alpine aarch64 install into the Docker-ready image.
# STATUS: best-effort, untested end-to-end.
set -eu

# Docker lives in Alpine's community repository.
if ! grep -q '/community' /etc/apk/repositories; then
  # Uncomment the community line if present, else append it.
  sed -i 's|^#\(.*/community\)|\1|' /etc/apk/repositories || true
  grep -q '/community' /etc/apk/repositories || \
    echo "https://dl-cdn.alpinelinux.org/alpine/v3.21/community" >> /etc/apk/repositories
fi

apk update
apk add docker docker-cli-compose openssh sudo

# Docker needs cgroups; Alpine's OpenRC service handles the basics.
rc-update add docker boot
rc-update add sshd boot
rc-service docker start || true
rc-service sshd start || true

# The app SSHes in as user "docker" (key auth only) and runs docker
# commands, so that user must be in the docker group. Note: docker-group
# membership is effectively root inside the guest — acceptable here because
# the guest is a single-user sandbox VM, but do not reuse this image as a
# multi-user server.
id docker >/dev/null 2>&1 || adduser -D docker
addgroup docker docker

# Passwordless sudo for the docker user so the app can `sudo poweroff`.
# Same single-user-sandbox reasoning as above.
echo 'docker ALL=(ALL) NOPASSWD: ALL' > /etc/sudoers.d/docker
chmod 440 /etc/sudoers.d/docker

# Key-only SSH: no password login, no root login.
sed -i 's/^#\?PasswordAuthentication.*/PasswordAuthentication no/' /etc/ssh/sshd_config
sed -i 's/^#\?PermitRootLogin.*/PermitRootLogin no/' /etc/ssh/sshd_config

# Grow the root filesystem to fill the (resized) disk on first boot.
apk add e2fsprogs-extra cloud-utils-growpart || true
# (Exact partition layout depends on the base image; adjust if this fails.)

echo "Provisioning done. Verify with: docker info && docker compose version"
