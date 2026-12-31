# Publishing DockDroid v2.0.0 (author steps)

v2.0.0 is the compose + speed round: in-app compose deploy,
snapshot/resume, readiness/guest tweaks. **Order matters:**
tag/publish v1.0.0 at `1dcb459` first (docs/RELEASE-v1.md),
then land this round on main, then publish v2.

Cuu cannot create tags/releases or upload assets (GitHub App
limits); the release workflow does build + tag + upload.

## Prerequisites

- [ ] v1.0.0 published (above)
- [ ] `DOCKDROID_DEBUG_KEYSTORE_BASE64` secret set
- [ ] `.github/workflows/release.yml` pasted into the repo
- [ ] CI green on main with the v2 changes

## Phone smoke test (before tagging)

- [ ] Boot to green READY; deploy nginx; open :8080
- [ ] **Compose**: Containers → Deploy compose → deploy the
      example (or your own file via Load .yml) → container up,
      page serves; Compose down stops it
- [ ] **Snapshot**: Save snapshot at READY → Stop VM → Resume
      snapshot → READY noticeably faster; note the time
- [ ] Status light grey → amber → green throughout

## Publish

1. GitHub repo → **Actions** → **Release** → **Run workflow**.
2. Branch: `main`. Version: `v2.0.0`, pre-release: off.
3. Wait for green: tag + Release **DockDroid v2.0.0** created
   with `DockDroid-v2.0.0.apk` and notes from
   `docs/RELEASE-v2.0.0.md`.
4. Install the release APK on the phone as a final check
   (updates in place if signed with the stable key).
