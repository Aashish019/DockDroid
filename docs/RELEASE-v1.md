# Publishing DockDroid v1.0.0 (author steps)

v1.0.0 is the phone-verified state at commit `1dcb459`
(nginx deploy, DNS proxy, status light, stable-signing prep).
**Publish v1 before the v2 (compose) changes land on main**, or
dispatch the release workflow from that commit — the workflow
builds from the branch/tag you select when dispatching.

Cuu cannot create tags/releases or upload assets (GitHub App
limits), so these steps are yours. The release workflow does the
build, verification, tagging and APK upload for you.

## One-time prerequisites

1. **Signing secret**: generate the debug keystore and add the
   `DOCKDROID_DEBUG_KEYSTORE_BASE64` Actions secret
   (README "Updating the APK"). Without it the release APK is
   ephemeral-signed and will not install over a previous APK.
2. **Workflows**: paste `.github/workflows/android.yml` (stable
   signing version) and `.github/workflows/release.yml` into the
   repo via the GitHub web UI (Cuu cannot push workflow files).

## Pre-release checklist

- [ ] CI green on the commit being released
- [ ] Signing secret set (above)
- [ ] Phone smoke test on that build: boot to green READY,
      deploy nginx, open `http://127.0.0.1:8080`, status light
      grey → amber → green

## Publish

1. GitHub repo → **Actions** → **Release** → **Run workflow**.
2. Branch: `main` (while it is still at/near `1dcb459`; if v2
   has landed, select the v1 commit/tag instead).
3. Version: `v1.0.0`, pre-release: off. Run it.
4. Wait for green. The workflow creates tag + Release
   **DockDroid v1.0.0** with `DockDroid-v1.0.0.apk` attached and
   notes from `docs/RELEASE-v1.0.0.md` (if that file is not on
   the dispatched commit, generated notes are used — paste the
   notes text from that file into the release afterwards).
5. Check the release page shows the APK asset, then install it
   on the phone as a final check.

Relationship to `guest-v1`: that release holds the guest disk
image the app downloads on first run. It stays as is; v1.0.0 is
the app release. Do not delete `guest-v1`.
