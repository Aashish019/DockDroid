# SSH access to the guest

The app talks to the Alpine guest over SSH at `127.0.0.1:2222` (QEMU
hostfwd to guest port 22, bound to loopback only), as user `docker`,
**key authentication only**.
There is deliberately no hardcoded password anywhere in this project.

Ed25519 note: JSch's built-in Ed25519 needs Java 15+, which Android does
not have, so the app bundles BouncyCastle (`bcprov-jdk18on`), which JSch
auto-detects — both for signing and for generating the keypair.
Without it, `id_ed25519` auth would fail at runtime. This adds several
MB to the APK; switching to ECDSA keys would avoid the dependency if
size ever matters more than key type.

## Design: no key in the public image

The published guest image contains **no SSH key at all**. A baked-in
key would let anyone who downloads the image log into everyone else's
VM (docker-group membership is effectively root inside the guest).

Instead, on every boot:

1. The app ensures its Ed25519 keypair exists, generating it in-app on
   first run (`SshKeyManager`). The private key stays in app-private
   storage at `files/ssh/id_ed25519` (0600) and is never logged or
   committed.
2. QEMU is launched with the public key in fw_cfg:

   ```
   -fw_cfg name=opt/dockdroid/ssh_pubkey,string=ssh-ed25519 AAAA... dockdroid
   ```

   (Commas in the value would be doubled per QEMU option syntax; an
   authorized_keys line contains none.)
3. A guest OpenRC service (`dockdroid-ssh-key`, installed by
   `scripts/provision-alpine.sh`, runs before sshd) reads
   `/sys/firmware/qemu_fw_cfg/by_name/opt/dockdroid/ssh_pubkey/raw`
   and installs it as `/home/docker/.ssh/authorized_keys`
   (docker:docker, 0600). If fw_cfg carries no valid key, it removes
   `authorized_keys` and logs a warning — SSH login is then disabled
   rather than falling back to a stale key.

Consequences:

- Reinstalling the app (new keypair) just works on next boot; the old
  key stops working because authorized_keys is replaced every boot.
- The image can be published publicly; it trusts only the key the
  owner's phone passes at boot.
- Booting the image manually (e.g. in Termux) without the fw_cfg
  entry gives no SSH login. Pass your own key the same way, or log in
  on the serial console.

## Build-time key (image building only)

`scripts/build-alpine-image.sh` uses a temporary root key
(`BUILD_SSH_PUBKEY_FILE`) to provision the image over SSH. It is
removed before compression, and the script verifies
`/root/.ssh/authorized_keys` and `/home/docker/.ssh/authorized_keys`
are absent and `PermitRootLogin no` is set before poweroff. Never
ship an image that fails that check.

## Host key

Optionally pin the guest host key: copy the guest's
`/etc/ssh/ssh_host_ed25519_key.pub` into a `known_hosts` file at
`files/ssh/known_hosts` in standard format
(`[127.0.0.1]:2222 ssh-ed25519 AAAA...`). If that file exists the app
verifies strictly; if not, it falls back to trust-on-first-use, which
is only acceptable because this is a loopback connection to our own
VM. Note the host key is generated inside the guest image, so all
installs of the same image share it until regenerated — regenerating
host keys on first boot is a future hardening step.

Never commit a private key. `.gitignore` already excludes `id_ed25519*`,
`id_rsa*`, `*.pem`, and `known_hosts` as a safety net.
