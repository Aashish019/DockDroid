# Server mode: use the phone as a server

DockDroid's main goal: **fast boot + run a server on the
phone**. Termux cannot run Docker (no namespaces/cgroups for
regular apps), so DockDroid runs real Docker Engine/Compose
inside an Alpine Linux VM (QEMU). Server mode is the set of
features that make that VM usable as an always-on home
server. Everything here is opt-in and off/loopback by
default.

## Quick start: a service reachable from your LAN

1. Start the VM (or Resume snapshot) and wait for READY.
2. Deploy your service (Containers → Deploy image/compose).
   Deployed containers get `--restart unless-stopped`
   (compose example includes `restart: unless-stopped`), so
   they come back after VM restarts.
3. Ports tab → add a forward for the guest port with
   **Expose on LAN** switched on. Read the warning.
4. From another device on the same Wi-Fi/LAN, open
   `http://<phone-IP>:<phone-port>`. Find the phone IP in
   Android Settings → About → Status, or your router's
   client list. Give the phone a DHCP reservation in the
   router so the IP does not change.

Forwards without "Expose on LAN" bind `127.0.0.1` only
(phone itself). Built-in forwards (SSH 2222, web 8080) are
**always loopback-only** and cannot be LAN-exposed — guest
SSH is never reachable from the LAN through DockDroid.

## Server-mode toggles (Dashboard)

- **Auto-start VM on app launch** (default off): starts the
  VM when DockDroid opens; resumes the snapshot when one
  exists (server back in under a minute, phone-measured),
  else cold-boots. Note: this is app-launch, not
  boot-completed — after a phone reboot you must open
  DockDroid once (Android restricts background FGS starts;
  a boot receiver is future work).
- **Watchdog: restart VM if Docker stays unresponsive**
  (default off): probes `docker info` every 60 s after
  READY. Three consecutive failures (~3+ minutes, probe
  budget 90 s each) = unresponsive. With the toggle off it
  only logs; with it on, the VM restarts (snapshot resume
  when available, else cold boot). One success resets the
  counter, so a busy pull does not trigger restarts.
- **QEMU disk iothread** (default on): dedicated virtio-blk
  I/O thread; Podroid calls it the largest single win for
  image pull/extraction (their measurement). If QEMU exits
  early with it on, the app retries once without it and
  logs so. Toggle off to A/B on your phone.
- **Guest mitigations=off** (default on): appended to the
  guest kernel cmdline (Limine/GRUB heal at READY, baked
  into new images, direct-kernel `-append`). Under TCG the
  guest ISA is emulated, so speculative-execution
  mitigations cost cycles for no benefit; Podroid reports
  5–15% syscall-heavy (unmeasured on DockDroid yet).
  Applies from the next **cold** boot — after that boot,
  re-save the snapshot so resumes keep it.

- **Direct kernel boot** (default off): skip edk2+Limine
  via `-kernel/-initrd`. Needs guest-v2 kernel assets on
  disk; missing assets or an early QEMU exit fall back to
  edk2 automatically (Logs say which path booted).
- **Guest I/O tuning** (default on): mq-deadline +
  ext4 `noatime,commit=60` remount at READY.
- **Guest zram swap** (default off): lz4 1.5x RAM;
  compression costs emulated CPU, A/B it.
- **Guest ext4 nobarrier** (default off): faster journal,
  corruption risk if QEMU is killed. Snapshot first.
- **Quiet boot** (default off): `quiet loglevel=3` next
  cold boot; fewer Logs diagnostics.
- **QEMU -nodefaults** (default on; phone 193/253s vs 339s):
  early exit auto-retries without it.
- **Disk cache** button: writeback (default) /
  writethrough (safer, slower) / unsafe (fastest,
  corruption risk if killed). Next VM start.
  Details + A/B protocol: docs/SPEED.md. UML backend
  spike plan (AVF is not exposed on the author's phone):
  docs/UML.md.

Speed expectations, honestly: cold boot ~330 s and
container actions tens of seconds under TCG on the author's
phone; snapshot resume under a minute. Stage timings now
appear in Logs as `[boot +12.3s] …` lines (firmware /
bootloader / kernel / initramfs / OpenRC / sshd / dockerd /
READY) so boot work can be measured, not guessed. The
Dashboard **Boot time** card shows the same stages with a
live timer while booting and a final
`READY in Xs (VM Xs, SSH/Docker Xs)` headline (VM = guest
booted/sshd listening; SSH/Docker = Docker fully open),
persisted across app restarts, with Copy/Share buttons —
screenshot it for A/B toggle tests (author baseline
2027-01-02: VM 349 s, SSH/Docker 410 s; card runs
339 s baseline, 290 s zram, 193/253 s nodefaults).

## Keep it alive: battery, heat, Android killing apps

- Keep the phone **plugged in**. A running VM + WakeLock
  drains battery; that is inherent, and the persistent
  notification makes it visible.
- Ventilation matters: sustained TCG is sustained CPU.
  Avoid cases/pillows, watch for thermal throttling
  (everything gets slower) and battery swelling on old
  phones used as permanent servers.
- Exempt DockDroid from battery optimisation
  (Settings → Apps → DockDroid → Battery → Unrestricted)
  and allow background activity; some OEMs also need
  "autostart" permission. The foreground service +
  partial WakeLock is the sanctioned keep-alive, but
  aggressive OEM killers can still stop it.
- Wi-Fi power saving can add latency/drop LAN connections;
  if your router/phone offers it, keep Wi-Fi on during
  sleep.

## Reaching it from outside home

Prefer a VPN overlay over exposing ports to the internet:

- **Tailscale in the guest** (recommended): install
  Tailscale inside Alpine (`apk add tailscale`, enable the
  service, `tailscale up`), then reach services via the
  guest's tailnet IP from your other devices anywhere. No
  router changes, no public exposure. Note the guest is
  behind slirp NAT; Tailscale's DERP relay handles that,
  with some latency cost under TCG. Alternatively run
  Tailscale on the phone and use LAN forwards — but then
  only LAN-exposed forwards are reachable, which is the
  point of the per-forward opt-in.
- **Router port-forward + DDNS** (use with care): forward
  a router port to `<phone-IP>:<LAN forward port>`, add a
  DDNS hostname if your ISP gives dynamic IPs. This puts
  the service on the public internet: only do it for
  services with strong auth, keep them updated, and expect
  constant scanning. CGNAT (common on mobile/ISP plans)
  makes inbound port-forwarding impossible — another
  reason to prefer Tailscale.

## Security checklist

- [ ] LAN exposure only per service that needs it; review
      Ports tab — anything marked `(LAN)` is reachable by
      every device on the network.
- [ ] Every LAN/internet-exposed service has its own
      login/password; never expose admin panels, databases,
      or Docker's API socket.
- [ ] Guest SSH stays key-only and loopback-only (built-in
      forward cannot be LAN-exposed; image contains no
      keys/passwords — see docs/SSH.md).
- [ ] Untrusted Wi-Fi (café, hostel): remove LAN forwards
      or stop the VM.
- [ ] Keep guest images/containers updated; snapshot
      resume reverts disk to save time, so **re-save the
      snapshot after updates/changes** or they vanish on
      resume.
- [ ] Back up compose files/data outside the phone; a
      phone is a single point of failure.

## AVF status on the author's phone

Moto Edge 60 Pro, Android 17: Developer options **does**
show "Linux development environment — (Experimental) Run
Linux terminal on Android" (author screenshots
2027-01-01/02, toggle turned ON), so a system AVF stack
exists despite the Dimensity 8350 being below the
reported 9400+ line. In-app probe 2027-01-02 (sdk 37):
`feature=false manager=false capabilities=null
apexVirt=true nodes=[] grants=false` — AVF is **not
exposed to third-party apps** on this ROM (feature
undeclared, manager unregistered); the Linux Terminal
works because it is a privileged system app. adb grants
(`MANAGE_VIRTUAL_MACHINE`, `USE_CUSTOM_VIRTUAL_MACHINE`)
cannot create the feature declaration, so an AVF backend
is not feasible for DockDroid on her phone unless a
grant experiment + re-probe surprises. Server mode
therefore stays QEMU/TCG + snapshot resume; UML is the
near-native research route. See docs/COMPETITORS.md.
