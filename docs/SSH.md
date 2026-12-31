# SSH access to the guest

The app talks to the Alpine guest over SSH at `127.0.0.1:2222` (QEMU
hostfwd to guest port 22, bound to loopback only), as user `docker`,
**key authentication only**.
There is deliberately no hardcoded password anywhere in this project.

Ed25519 note: JSch's built-in Ed25519 needs Java 15+, which Android does
not have, so the app bundles BouncyCastle (`bcprov-jdk18on`), which JSch
auto-detects. Without it, `id_ed25519` auth would fail at runtime. This
adds several MB to the APK; switching to ECDSA keys would avoid the
dependency if size ever matters more than key type.

## Current design (manual provisioning)

1. Generate a dedicated keypair for the VM — do not reuse a personal key:

   ```bash
   ssh-keygen -t ed25519 -f alpine_vm_key -C dockdroid
   ```

2. Bake the **public** key into the guest image at
   `/home/docker/.ssh/authorized_keys` (see `scripts/build-alpine-image.sh`).
3. Put the **private** key inside the app's private storage at
   `files/ssh/id_ed25519`, e.g. during development:

   ```bash
   adb push alpine_vm_key /data/local/tmp/id_ed25519
   adb shell run-as com.aashish.dockdroid mkdir -p files/ssh
   adb shell run-as com.aashish.dockdroid cp /data/local/tmp/id_ed25519 files/ssh/id_ed25519
   adb shell run-as com.aashish.dockdroid chmod 600 files/ssh/id_ed25519
   ```

   (`run-as` only works on debuggable builds.)
4. Optionally pin the guest host key: copy the guest's
   `/etc/ssh/ssh_host_ed25519_key.pub` into a `known_hosts` file at
   `files/ssh/known_hosts` in standard format
   (`[127.0.0.1]:2222 ssh-ed25519 AAAA...`). If that file exists the app
   verifies strictly; if not, it falls back to trust-on-first-use, which is
   only acceptable because this is a loopback connection to our own VM.

Never commit a private key. `.gitignore` already excludes `id_ed25519*`,
`id_rsa*`, `*.pem`, and `known_hosts` as a safety net.

## Known gap / next step

Manual key placement is fine for development but not for real users.
The planned fix is in-app key generation on first run (generate an Ed25519
keypair in the app, store the private key in app-private storage, and
inject the public key into the guest on first boot — e.g. via a small
cloud-init-style seed file on a virtio-9p/serial channel, or a first-boot
script in the image that reads the key from a QEMU fw_cfg entry).
Until that exists, the setup checklist shows the SSH key as a separate
item so the missing piece is visible instead of failing mysteriously.
