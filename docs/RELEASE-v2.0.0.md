## DockDroid v2.0.0

**Docker on Android, via an Alpine Linux VM in QEMU. No root.**

### What's new

- **Deploy compose in the app**: Containers tab → Deploy compose.
  Paste a `docker-compose.yml` or load one from phone storage;
  it is written to `~/compose/<project>/` in the guest,
  validated, and started with `docker compose up -d`. Stop it
  later with **Compose down**. No manual SSH.
- **Snapshot/resume for fast boot**: save a snapshot when READY,
  resume it next start instead of the ~330 s cold boot
  (explicit button; falls back to cold boot if resume fails).
- Faster readiness detection and guest boot tweaks for the next
  guest image (parallel OpenRC, optional pre-pulled images).

Everything from v1.0.0 still applies: phone-verified nginx on
`http://localhost:8080`, QEMU bundled in the APK (GPL notice
inside), guest image downloaded on first run (SHA-256 pinned),
in-app SSH key via fw_cfg, status light, slow-action progress.

### Install / update

Download `DockDroid-v2.0.0.apk` below. If you installed v1 from
a CI artifact signed with an ephemeral key, uninstall once
first; releases signed with the stable CI key update in place.

Known limits: TCG emulation is slow (cold boot ~330 s, container
actions tens of seconds to minutes), no KVM on unrooted phones.
See CHANGELOG.md and docs/SPEED.md.
