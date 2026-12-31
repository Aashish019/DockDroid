#!/usr/bin/env python3
"""Fetch Termux's QEMU build and package it into jniLibs (chosen route).

Why: cross-compiling QEMU + glib/pixman/libslirp/... for Bionic from
scratch is the hardest part of this project (see build-qemu-android.sh,
kept as the from-source alternative). Termux already builds
qemu-system-aarch64-headless for Android (Bionic, /system/bin/linker64,
API 24+). This script reuses those binaries:

  1. Downloads the Termux apt index (Packages + Contents) for aarch64.
  2. Downloads qemu-system-aarch64-headless + qemu-utils .debs and every
     package providing a library in their ELF DT_NEEDED closure
     (verified against the index SHA-256 for every .deb).
  3. Assembles ONLY the reachable libraries (not whole packages) into
     app/src/main/jniLibs/arm64-v8a/ as lib*.so, renaming the QEMU
     executables to libqemu-system-aarch64.so / libqemu-img.so so
     Android extracts them to nativeLibraryDir (SELinux-executable).
  4. Renames versioned sonames (libglib-2.0.so.0 -> libglib-2.0.so):
     Android only extracts lib*.so from jniLibs, so a .so.0 file would
     silently not be extracted. DT_NEEDED/DT_SONAME strings are patched
     in place (the new name is a prefix of the old, so no ELF relayout).
  5. Patches DT_RUNPATH from the Termux prefix to $ORIGIN in place, so
     the loader finds bundled libs next to the executable regardless of
     LD_LIBRARY_PATH / linker-namespace behaviour.
  6. Patches the hardcoded Termux resolv.conf path in
     libslirp.so/libgio-2.0.so to /data/data/com.aashish.dockdroid/
     r.conf (shorter, NUL-padded in place; tied to applicationId).
     Without this, slirp's 10.0.2.3 DNS forwarder reads upstreams
     from Termux's private data — unreadable in DockDroid — and
     every guest lookup times out (author's phone, 2026-12-31).
     The app writes the phone's system DNS servers to r.conf
     before launching QEMU.
  7. Verifies: every DT_NEEDED is bundled or an Android system lib,
     every file is AArch64, no RUNPATH points at the Termux prefix.
  8. Also fetches qemu-common (21 MB .deb) and extracts ONLY
     edk2-aarch64-code.fd -> assets/firmware/QEMU_EFI.fd (bundled
     firmware, proven on the author's phone with -bios; the app
     installs it to files/vm/QEMU_EFI.fd, SHA-256 verified against
     FirmwareConfig) and edk2-licenses.txt -> assets/licences/.
     The other ~350 MB of qemu-common data is not extracted.

Measured 2026-12-31 against QEMU 1:11.1.4: 72 packages downloaded
(33.7 MB of .debs; the full apt dependency closure would be 96
packages / 64.7 MB, and qemu-common alone installs 350 MB of data for
every architecture — we take none of it), 71 files assembled,
70.9 MB uncompressed in jniLibs (~23 MB zipped; note legacy jniLibs
packaging stores .so uncompressed in the APK, so the APK grows by
roughly the uncompressed size). The size is mostly QEMU itself
(31 MB) plus audio/SPICE/GStreamer libraries Termux links in that a
minimal build would not need — that is the price of this route vs
cross-compiling a minimal QEMU.

NOT device-verified yet: the bundle's ELF structure is verified here,
but whether Android's linker namespace + SELinux let the app exec it
from nativeLibraryDir, and whether QEMU's hardcoded Termux paths
(share/qemu data dir, etc/qemu.conf, tmp) cause runtime failures,
can only be proven on a phone. See docs/QEMU-PACKAGING.md for the
device test steps. QEMU is GPL-2.0: distributing an APK with these
binaries triggers source-availability obligations (docs/LICENSING.md).
Binaries are git-ignored and must never be committed.

Usage:
  python3 scripts/fetch-termux-qemu.py [--out DIR] [--work DIR]
      [--firmware-out FILE] [--licences-out DIR]
Defaults: --out app/src/main/jniLibs/arm64-v8a
          --work .qemu-termux-build (git-ignored)
          --firmware-out app/src/main/assets/firmware/QEMU_EFI.fd
          --licences-out app/src/main/assets/licences
Requires: python3 (stdlib only), readelf, dpkg-deb, tar, network
access to packages.termux.dev. CI-safe: non-interactive, fails
loudly (non-zero exit) on any verification mismatch.
"""
import argparse, hashlib, json, os, re, shutil, struct, subprocess, sys
import urllib.parse, urllib.request

BASE = 'https://packages.termux.dev/apt/termux-main/'
SYSTEM = {'libc.so', 'libm.so', 'libdl.so', 'liblog.so', 'libandroid.so'}
SEEDS = ['qemu-system-aarch64-headless', 'qemu-utils']
# Firmware pinned in app FirmwareConfig.kt — keep in sync. If Termux
# ships a new qemu-common and this hash changes, the script fails
# loudly instead of silently bundling firmware the app will reject;
# verify the new file boots, then update both pins.
FIRMWARE_SHA256 = ('47765fe344818cbc464b1c14ae658fb4b854f5c2ceffa982'
                   '411731eb4865594d')
FIRMWARE_MEMBER = ('./data/data/com.termux/files/usr/share/qemu/'
                   'edk2-aarch64-code.fd')
# Termux libslirp/libgio hardcode this resolv.conf path for DNS
# upstreams. Patch it to a file in DockDroid's own data dir (must
# stay shorter than the original; applicationId is
# com.aashish.dockdroid — update both together if it ever changes).
TERMUX_RESOLV_CONF = b'/data/data/com.termux/files/usr/etc/resolv.conf'
APP_RESOLV_CONF = b'/data/data/com.aashish.dockdroid/r.conf'
RESOLV_CONF_PATCH_LIBS = {'libslirp.so', 'libgio-2.0.so'}
EDK2_LICENCES_MEMBER = ('./data/data/com.termux/files/usr/share/qemu/'
                        'edk2-licenses.txt')
SEED_ELFS = {
    'libqemu-system-aarch64.so':
        'qemu-system-aarch64-headless/data/data/com.termux/files/usr/bin/qemu-system-aarch64',
    'libqemu-img.so':
        'qemu-utils/data/data/com.termux/files/usr/bin/qemu-img',
}

def fetch(url, dest):
    print(f'GET {url}')
    urllib.request.urlretrieve(url, dest)

def parse_packages(path):
    pkgs, cur = {}, {}
    for line in open(path):
        if line.strip() == '':
            if 'Package' in cur:
                pkgs[cur['Package']] = cur
            cur = {}
        elif ': ' in line and not line.startswith(' '):
            k, v = line.rstrip('\n').split(': ', 1)
            cur[k] = v
    if 'Package' in cur:
        pkgs[cur['Package']] = cur
    return pkgs

def parse_contents(path):
    soname_pkg = {}
    for line in open(path):
        parts = line.rsplit(None, 1)
        if len(parts) != 2:
            continue
        m = re.search(r'/usr/lib/([^/]+)$', parts[0])
        if m:
            soname_pkg.setdefault(m.group(1), parts[1].split('/')[-1])
    return soname_pkg

def needed(elf):
    out = subprocess.run(['readelf', '-d', elf],
                         capture_output=True, text=True).stdout
    return re.findall(r'\(NEEDED\)\s+Shared library: \[([^\]]+)\]', out)

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--out', default='app/src/main/jniLibs/arm64-v8a')
    ap.add_argument('--work', default='.qemu-termux-build')
    ap.add_argument('--firmware-out',
                    default='app/src/main/assets/firmware/QEMU_EFI.fd')
    ap.add_argument('--licences-out',
                    default='app/src/main/assets/licences')
    args = ap.parse_args()
    work = os.path.abspath(args.work)
    out_dir = os.path.abspath(args.out)
    os.makedirs(os.path.join(work, 'debs'), exist_ok=True)
    os.makedirs(os.path.join(work, 'extract'), exist_ok=True)

    fetch(BASE + 'dists/stable/main/binary-aarch64/Packages.gz',
          os.path.join(work, 'Packages.gz'))
    subprocess.run(f"gzip -dc {work}/Packages.gz > {work}/Packages",
                   shell=True, check=True)
    fetch(BASE + 'dists/stable/main/Contents-aarch64.gz',
          os.path.join(work, 'Contents.gz'))
    subprocess.run(f"gzip -dc {work}/Contents.gz > {work}/Contents",
                   shell=True, check=True)
    pkgs = parse_packages(os.path.join(work, 'Packages'))
    soname_pkg = parse_contents(os.path.join(work, 'Contents'))

    downloaded = {}
    def download_pkg(name, extract=True):
        if name in downloaded:
            return downloaded[name]
        p = pkgs[name]
        dest = os.path.join(work, 'debs', name + '.deb')
        if not os.path.exists(dest):
            fetch(BASE + urllib.parse.quote(p['Filename']), dest)
        sha = hashlib.sha256(open(dest, 'rb').read()).hexdigest()
        if sha != p['SHA256']:
            sys.exit(f'{name}: SHA-256 mismatch vs apt index')
        if extract:
            extract_dir = os.path.join(work, 'extract', name)
            if not os.path.exists(extract_dir):
                os.makedirs(extract_dir)
                subprocess.run(['dpkg-deb', '-x', dest, extract_dir],
                               check=True)
        downloaded[name] = p
        print(f'  {name} {p["Version"]} ({p["Size"]} B, sha256 ok)')
        return p

    for n in SEEDS:
        download_pkg(n)

    def provided():
        prov = {}
        base = os.path.join(work, 'extract')
        for pkg in os.listdir(base):
            libdir = os.path.join(base, pkg,
                                  'data/data/com.termux/files/usr/lib')
            if os.path.isdir(libdir):
                for fn in os.listdir(libdir):
                    if '.so' in fn:
                        prov.setdefault(fn, os.path.join(libdir, fn))
        return prov

    # Walk the ELF closure: download a package whenever a NEEDED soname
    # is neither bundled yet nor an Android system library.
    for _ in range(30):
        prov = provided()
        want, seen = set(), set()
        elfs = [os.path.join(work, 'extract', e) for e in SEED_ELFS.values()]
        elfs += list(prov.values())
        for elf in elfs:
            rp = os.path.realpath(elf)
            if rp in seen or not os.path.isfile(rp):
                continue
            seen.add(rp)
            for son in needed(rp):
                if son not in SYSTEM and son not in prov:
                    want.add(son)
        if not want:
            break
        for son in sorted(want):
            pkg = soname_pkg.get(son)
            if not pkg:
                sys.exit(f'no Termux package provides {son}')
            download_pkg(pkg)
    else:
        sys.exit('dependency closure did not converge')

    # Reachable libraries only (packages contain extra .so files we
    # must not bundle — e.g. X11/GStreamer plugins pulled in by
    # unrelated libraries in the same package).
    prov = provided()
    reach, stack = {}, []
    for e in SEED_ELFS.values():
        stack += needed(os.path.join(work, 'extract', e))
    while stack:
        son = stack.pop()
        if son in SYSTEM or son in reach:
            continue
        if son not in prov:
            sys.exit(f'missing library {son}')
        reach[son] = os.path.realpath(prov[son])
        stack += needed(reach[son])

    def new_name(son):
        return re.sub(r'\.so\..*$', '.so', son)
    rename = {s: new_name(s) for s in reach if new_name(s) != s}
    if len({new_name(s) for s in reach}) != len(reach):
        sys.exit('soname rename collision')

    def patch_elf(data):
        assert data[:4] == b'\x7fELF' and data[4] == 2, 'not ELF64'
        e_phoff = struct.unpack_from('<Q', data, 32)[0]
        e_phentsize = struct.unpack_from('<H', data, 54)[0]
        e_phnum = struct.unpack_from('<H', data, 56)[0]
        loads, dyn = [], None
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            p_type = struct.unpack_from('<I', data, off)[0]
            p_offset, p_vaddr, _pa, p_filesz = \
                struct.unpack_from('<QQQQ', data, off + 8)
            if p_type == 1:
                loads.append((p_vaddr, p_offset, p_filesz))
            elif p_type == 2:
                dyn = (p_offset, p_filesz)
        def v2o(v):
            for va, off, sz in loads:
                if va <= v < va + sz:
                    return off + (v - va)
            raise ValueError('vaddr outside PT_LOAD')
        entries, strtab_v = [], None
        for j in range(dyn[1] // 16):
            tag, val = struct.unpack_from('<qQ', data, dyn[0] + j * 16)
            entries.append((tag, val))
            if tag == 5:
                strtab_v = val
            if tag == 0:
                break
        strtab = v2o(strtab_v)
        def get(idx):
            end = data.index(b'\x00', strtab + idx)
            return data[strtab + idx:end].decode()
        def put(idx, new):
            old = get(idx)
            assert len(new) <= len(old)
            b = new.encode()
            data[strtab + idx:strtab + idx + len(old) + 1] = \
                b + b'\x00' * (len(old) - len(b) + 1)
        for tag, val in entries:
            if tag in (1, 14) and get(val) in rename:  # NEEDED / SONAME
                put(val, rename[get(val)])
            elif tag in (15, 29) and 'com.termux' in get(val):
                put(val, '$ORIGIN')  # RPATH / RUNPATH
        return data

    os.makedirs(out_dir, exist_ok=True)
    sources = {name: os.path.join(work, 'extract', rel)
               for name, rel in SEED_ELFS.items()}
    for son, path in reach.items():
        sources[new_name(son)] = path
    manifest = {}
    assert len(APP_RESOLV_CONF) < len(TERMUX_RESOLV_CONF)
    for name, src in sorted(sources.items()):
        data = patch_elf(bytearray(open(src, 'rb').read()))
        if name in RESOLV_CONF_PATCH_LIBS:
            count = bytes(data).count(TERMUX_RESOLV_CONF)
            if count != 1:
                sys.exit(f'{name}: expected exactly 1 hardcoded '
                         f'resolv.conf path, found {count} — Termux '
                         'build changed; re-verify DNS patch')
            idx = bytes(data).index(TERMUX_RESOLV_CONF)
            data[idx:idx + len(TERMUX_RESOLV_CONF)] = (
                APP_RESOLV_CONF +
                b'\x00' * (len(TERMUX_RESOLV_CONF) - len(APP_RESOLV_CONF)))
            print(f'  patched resolv.conf path in {name} -> '
                  f'{APP_RESOLV_CONF.decode()}')
        dst = os.path.join(out_dir, name)
        open(dst, 'wb').write(data)
        os.chmod(dst, 0o755)
        manifest[name] = {'size': len(data),
                          'sha256': hashlib.sha256(bytes(data)).hexdigest()}

    problems = []
    for name in manifest:
        path = os.path.join(out_dir, name)
        out = subprocess.run(['readelf', '-d', path],
                             capture_output=True, text=True).stdout
        for n in needed(path):
            if n not in manifest and n not in SYSTEM:
                problems.append(f'{name} needs {n}')
        if 'com.termux' in out:
            problems.append(f'{name} still references Termux prefix')
        if name in RESOLV_CONF_PATCH_LIBS:
            blob = open(path, 'rb').read()
            if TERMUX_RESOLV_CONF in blob:
                problems.append(f'{name} still has Termux resolv.conf path')
            if APP_RESOLV_CONF not in blob:
                problems.append(f'{name} missing patched r.conf path')
        hdr = subprocess.run(['readelf', '-h', path],
                             capture_output=True, text=True).stdout
        if 'AArch64' not in hdr:
            problems.append(f'{name} is not AArch64')
    total = sum(m['size'] for m in manifest.values())
    print(f'\n{len(manifest)} files, {total} bytes '
          f'({total / 1e6:.1f} MB) -> {out_dir}')
    print(f'packages: {len(downloaded)}; renamed sonames: {len(rename)}')
    if problems:
        sys.exit('VERIFICATION FAILED:\n' + '\n'.join(problems))
    print('ELF closure verified: all NEEDED bundled or system, '
          'RUNPATH=$ORIGIN, all AArch64.')
    # --- Firmware + edk2 licences from qemu-common -------------------
    # Download the .deb (SHA-256 verified vs index) but extract only
    # the two members we ship; qemu-common installs ~350 MB total.
    download_pkg('qemu-common', extract=False)
    deb = os.path.join(work, 'debs', 'qemu-common.deb')
    fw_out = os.path.abspath(args.firmware_out)
    lic_dir = os.path.abspath(args.licences_out)
    os.makedirs(os.path.dirname(fw_out), exist_ok=True)
    os.makedirs(lic_dir, exist_ok=True)
    for member, dest in [(FIRMWARE_MEMBER, fw_out),
                         (EDK2_LICENCES_MEMBER,
                          os.path.join(lic_dir, 'edk2-licenses.txt'))]:
        # dpkg-deb --fsys-tarfile streams data.tar; tar extracts one
        # member to stdout. Member names in Termux debs start ./data/.
        tar = subprocess.run(
            f"dpkg-deb --fsys-tarfile {deb!r} | tar -xO {member!r}",
            shell=True, capture_output=True)
        if tar.returncode != 0 or not tar.stdout:
            sys.exit(f'failed to extract {member} from qemu-common.deb: '
                     + tar.stderr.decode(errors='replace')[:500])
        open(dest, 'wb').write(tar.stdout)
        print(f'  {member} -> {dest} ({len(tar.stdout)} B)')
    fw_sha = hashlib.sha256(open(fw_out, 'rb').read()).hexdigest()
    if fw_sha != FIRMWARE_SHA256:
        sys.exit(f'firmware SHA-256 {fw_sha} != pinned {FIRMWARE_SHA256}. '
                 'Termux qemu-common changed: verify the new firmware '
                 'boots, then update FIRMWARE_SHA256 here and '
                 'FirmwareConfig.SHA256 in the app together.')
    print(f'Firmware verified: {fw_out} sha256 ok '
          f'({os.path.getsize(fw_out)} B, compresses to ~1.6 MB in APK)')

    json.dump({'packages': {n: {'version': p['Version'],
                                 'sha256': p['SHA256']}
                             for n, p in sorted(downloaded.items())},
               'files': manifest, 'renamed_sonames': rename,
               'total_bytes': total},
              open(os.path.join(work, 'bundle-manifest.json'), 'w'),
              indent=1)
    print('Next: build the APK and device-test (docs/QEMU-PACKAGING.md). '
          'Do NOT commit the .so files or firmware (git-ignored).')

if __name__ == '__main__':
    main()
