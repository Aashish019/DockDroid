## DockDroid v1.0.0

**Docker on Android, via an Alpine Linux VM in QEMU. No root.**

First phone-verified release: the VM boots to READY, Docker
responds, `nginx:alpine` pulls and runs with `-p 8080:80`, and
the nginx welcome page serves at `http://localhost:8080`.

### Install

1. Download `DockDroid-v1.0.0.apk` below and install it
   (arm64 phone; sideloading must be allowed).
2. Open DockDroid and tap **Set up guest image + firmware**
   (downloads the Alpine+Docker guest image, ~172 MB, SHA-256
   verified and resumable; QEMU and firmware are in the APK).
3. Tap **Start VM**. Under TCG emulation boot takes several
   minutes (~330 s measured); the status light turns green when
   Docker is responding.
4. Containers tab → **Deploy image** (nginx example prefilled),
   then open `http://127.0.0.1:8080`.

### Notes

- Debug-signed APK (~90 MB, QEMU inside). QEMU is GPL-2.0;
  licence notice and source links are in the APK at
  `assets/licences/QEMU-LICENCE.txt`.
- The guest image is the separate `guest-v1` release asset,
  downloaded by the app on first run — you do not need to
  download it manually.
- No secrets in the guest image: the SSH key is generated in
  the app and passed via fw_cfg; host keys are generated on
  first boot.
- Known limits: slow TCG boot and container actions, no KVM on
  unrooted phones. See CHANGELOG.md.
