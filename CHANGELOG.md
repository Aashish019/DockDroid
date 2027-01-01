# Changelog

## v2.0.0 — 2026-12-31

In-app compose deploy + speed round. (Tag after CI green and a
phone smoke test; see docs/RELEASE-v2.md.)

- **Deploy compose in the app**: Containers tab → Deploy compose.
  Paste YAML or load a `.yml` file from phone storage; the file is
  written to `~/compose/<project>/docker-compose.yml` in the guest
  (base64 over SSH), validated with `docker compose config -q`,
  then `docker compose up -d`. Compose projects list with
  **Compose down**. No manual SSH needed.
- **Snapshot/resume for fast boot**: Save snapshot when READY
  (`savevm`), Resume snapshot next start (`-loadvm`) with
  cold-boot fallback on failure. Explicit only; see docs/SPEED.md.
- Logs tab strips ANSI escapes for display (edk2/GRUB menu output
  was bracket garbage; raw log unchanged). Boot trims:
  `-boot menu=off,splash-time=0`, GRUB menu timeout 1 s (provision
  script + runtime heal for existing images). edk2 TPM/TRNG
  warnings explained in docs/SPEED.md — harmless.
- Readiness poll backoff capped at 15 s; guest `rc_parallel` and
  optional pre-pulled images / registry mirror in the provision
  script for the guest-v2 image; direct-kernel-boot code path
  prepared behind a config flag (off by default).
- Release workflow (`.github/workflows/release.yml`,
  workflow_dispatch) builds, verifies and publishes the APK as a
  GitHub Release asset.
- versionName base 2.0.0 (release builds carry the exact version;
  CI artifacts keep a `-ci.<run>` suffix; versionCode stays the
  CI run number).

Known limits: TCG boot ~330 s cold (snapshot resume is the
workaround), slow container actions, no KVM on unrooted phones.

## v1.0.0 — 2026-12-31

First phone-verified release (commit `1dcb459`). Tag this commit
as v1.0.0 **before** the v2 changes land on main, or dispatch the
release workflow from that commit.

- Docker on Android, no root: Alpine Linux aarch64 VM in QEMU
  (TCG, `-cpu cortex-a72 -smp 2`), Docker Engine + Compose inside.
- **Phone-verified end-to-end**: VM boots to READY, `nginx:alpine`
  pulls and runs with `-p 8080:80`, welcome page serves at
  `http://localhost:8080`.
- QEMU bundled into the APK by CI (`scripts/fetch-termux-qemu.py`,
  Termux build, GPL notice in APK); edk2 firmware bundled and
  installed on setup; guest image downloads on first run
  (resumable, SHA-256 pinned, `guest-v1` release asset).
- No secrets in the public guest image: SSH key generated in-app
  and passed via fw_cfg, host keys generated on first boot, no
  passwords. Guest DNS via app DNS proxy + patched libslirp
  (both 1.1.1.1 and stock slirp DNS timed out on a real phone).
- Status light (green READY / amber starting / red error / grey
  stopped), slow-action progress with double-tap guard and
  generous per-operation timeouts, dynamic port forwarding.
- Stable CI signing setup so APK updates install in place
  (one-time secret + workflow; see README "Updating the APK").

Known limits: TCG cold boot ~330 s, container actions take tens
of seconds to minutes, no KVM on unrooted phones, APK is a debug
build (~90 MB with QEMU inside).
