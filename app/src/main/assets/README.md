# assets — optional bundled guest image (dev builds only)

The normal path is a **first-run download**: the app fetches
`alpine-docker-aarch64.qcow2.xz` and `QEMU_EFI.fd` over HTTPS
(resumable, SHA-256 verified against `DownloadConfig.kt`, free-space
checked) and extracts the image to `filesDir/vm/alpine.qcow2`.
QEMU itself ships in `jniLibs/arm64-v8a/` and is never downloaded.

For development you may instead bundle the image here before building:

```
app/src/main/assets/alpine-docker-aarch64.qcow2.xz
```

The image must contain Alpine Linux **aarch64** (never reuse an
x86_64 disk) with OpenRC, OpenSSH, Docker Engine and the Compose
plugin pre-installed and enabled, plus the `docker` user and the
fw_cfg SSH-key service. It must contain **no SSH key** — the app
generates its keypair on the phone and passes the public key via
QEMU fw_cfg on every boot (see `docs/SSH.md`).

Build it with `scripts/build-alpine-image.sh` (best-effort, untested).
The image is git-ignored: it is hundreds of MB and is a build artifact.
An APK built without it (and without a configured download) still
installs and runs; it just shows a clear "setup incomplete" state
instead of pretending the VM can start.
