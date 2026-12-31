# Licensing notes

DockDroid's own code is MIT-licensed (see `../LICENSE`). That does **not**
relicense anything it bundles or runs. Before distributing an APK or a
guest image, check each component:

- **QEMU** — GPL-2.0, with some parts under LGPL-2.1+. Distributing QEMU
  binaries (e.g. inside an APK) triggers GPL obligations, including making
  the corresponding source available. This is the big one; do not ship a
  QEMU-bundling APK casually. The current packaging route reuses Termux's
  build (`scripts/fetch-termux-qemu.py`, docs/QEMU-PACKAGING.md): the
  corresponding source is QEMU upstream plus Termux's build recipes
  (termux-packages), and both must be offered/kept available, with
  notices intact, before any public distribution. Renaming sonames and
  patching RUNPATH in the binaries does not change these obligations.
  The APK therefore ships `assets/licences/QEMU-LICENCE.txt` (QEMU
  11.1.4, GPL-2.0/LGPL-2.1+ notice, upstream + termux-packages source
  links) and `assets/licences/edk2-licenses.txt`; CI runs the fetch
  script before `assembleDebug` and fails if QEMU, firmware or the
  licence notices are missing from the APK, because a public CI
  artifact containing QEMU is a distribution of GPL binaries.
- **QEMU dependencies** (glib LGPL, pixman MIT, libslirp BSD-3-Clause,
  libffi MIT, zlib, plus the audio/SPICE/GStreamer/OpenSSL/GnuTLS
  libraries the Termux build links) — keep their notices. The fetch
  script's bundle manifest lists every package/version bundled.
- **edk2 firmware** (`assets/firmware/QEMU_EFI.fd`,
  edk2-aarch64-code.fd from qemu-common) — TianoCore, primarily
  BSD-2-Clause-Patent; full texts in
  `assets/licences/edk2-licenses.txt` inside the APK.
- **Alpine Linux** — the distribution aggregates many packages under their
  own licences (mostly MIT/BSD/GPL). Redistributing a modified guest image
  means redistributing those packages; include licence texts as Alpine does.
- **Docker Engine / CLI / Compose** — Apache-2.0.
- **JSch (mwiede fork)** — BSD-style licence; **XZ for Java (tukaani)** —
  public domain / BSD. AndroidX/Compose — Apache-2.0.

This file is a pointer, not legal advice. When in doubt, publish source,
keep notices intact, and prefer linking to upstream builds over silently
rebundling binaries.
