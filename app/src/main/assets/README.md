# assets — Alpine disk image goes here (not committed)

Place the compressed guest image here before building a runnable APK:

```
app/src/main/assets/alpine-docker-aarch64.qcow2.xz
```

On first launch the app extracts it to `filesDir/vm/alpine.qcow2` with a
progress bar. The image must contain Alpine Linux aarch64 with OpenRC,
OpenSSH, Docker Engine and the Compose plugin pre-installed and enabled,
plus the `docker` user with your SSH public key in `authorized_keys`
(see `docs/SSH.md`).

Build it with `scripts/build-alpine-image.sh` (best-effort, untested).
The image is git-ignored: it is hundreds of MB and is a build artifact.
An APK built without it still installs and runs; it just shows a clear
"setup incomplete" state instead of pretending the VM can start.
