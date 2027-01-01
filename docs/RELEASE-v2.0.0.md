## DockDroid v2.0.0 — 2027-01-01

**Docker on Android, via an Alpine Linux VM in QEMU. No root.**

### What's new

- **Deploy compose in the app**: Containers tab → Deploy compose.
  Paste a `docker-compose.yml` or load one from phone storage;
  it is written to `~/compose/<project>/` in the guest,
  validated with `docker compose config -q`, and started with
  `docker compose up -d`. Stop it later with **Compose down**.
  No manual SSH.
- **Snapshot/resume for fast boot**: save a snapshot when READY,
  resume it next start instead of the ~330 s cold boot.
  Phone-verified: resume brings the VM up in under a minute.
  Explicit button; falls back to cold boot if resume fails.
  Warning: resuming restores disk, clock and containers to the
  snapshot-save moment — anything created after saving is lost,
  so save a fresh snapshot after big changes.
- **Terminal tab**: interactive guest shell over SSH with quick
  command chips (`docker ps`, `docker images`, `df -h`,
  `free -m`, `uptime`), Ctrl-C, Clear and Reconnect.
- **Container delete**: Delete button with confirmation
  (`docker rm -f`). Image delete is not in yet.
- **Port forwards that actually work**: dynamic forwards via
  native QMP `hostfwd_add`, with an app TCP proxy fallback
  (SSH direct-tcpip) if QEMU refuses. Forwards persist and
  apply at boot; new guest ports auto-forward on deploy. If
  nothing is listening on the guest port yet, the app says so
  ("Forward ready … nothing is listening on guest port N yet")
  instead of claiming success.
- **Fixes from phone testing**: guest sshd `AllowTcpForwarding`
  healed at runtime for existing images (and baked into the
  provision script for new ones); a QMP socket bug
  (`soTimeout` set before `connect()`) that broke snapshot
  save, dynamic forwards and clean VM shutdown is fixed —
  Stop VM now does a clean ACPI powerdown.
- **Readable Logs**: ANSI escapes stripped for display (GRUB
  menu output was bracket garbage; raw log unchanged), GRUB
  menu timeout trimmed to 1 s, firmware TPM/TRNG warnings
  documented as harmless.
- Status light (green READY / amber starting / red error /
  grey stopped), slow-action progress with double-tap guard.

Everything from v1.0.0 still applies: phone-verified nginx on
`http://localhost:8080`, QEMU bundled in the APK (GPL notice
inside), guest image downloaded on first run (SHA-256 pinned),
in-app SSH key via fw_cfg, no secrets in the public guest image.

### Install / update

Download `DockDroid-v2.0.0.apk` below. If you installed v1 from
a CI artifact signed with an ephemeral key, uninstall once
first; releases signed with the stable CI key update in place.

### Known limits

- TCG emulation is slow: cold boot ~330 s (snapshot resume is
  the workaround), container actions tens of seconds to
  minutes, no KVM on unrooted phones.
- Snapshot resume reverts disk/clock/containers to save time.
- Terminal is not a full VT100 emulator — `vim`/`top` output
  will garble; plain commands work fine.
- No image delete yet.
- APK is a debug build (~90 MB with QEMU inside).

See CHANGELOG.md and docs/SPEED.md.
