# Measuring the guest on your phone (Termux)

Reference setup (proven 2026-12-31): Alpine **3.25.1** QEMU VM on an
unrooted phone, **2048 MB** RAM, **10 GB** disk, **"sys"** install,
Docker + `hello-world` + `nginx:alpine` working. The guest must be
**aarch64** — do not reuse an x86_64 disk/ISO (the ISO in the folder
was x86_64).

Placeholders to adjust to your Termux setup:

- `$DISK` — path to your aarch64 qcow2, e.g. `~/alpine.qcow2`
- `$EFI` — path to `QEMU_EFI.fd` firmware
- SSH is forwarded phone **2222 → guest 22**; web is phone
  **8080 → guest 8080** (both loopback only)

## 1. Boot time to the login prompt

Run QEMU in the foreground with a timestamped start. Watch the serial
console; when the `login:` prompt appears, note the time (or press
Ctrl-C in a second Termux session running the timer below).

```bash
# Termux session 1 — start the VM, printing the start time first:
DISK=~/alpine.qcow2
EFI=~/QEMU_EFI.fd
date '+QEMU start: %H:%M:%S'
time qemu-system-aarch64 \
  -machine virt -accel tcg,thread=multi -cpu cortex-a72 \
  -smp 2 -m 2048 \
  -bios "$EFI" \
  -drive file="$DISK",if=virtio,format=qcow2,cache=writeback \
  -netdev user,id=net0,dns=10.0.2.3,hostfwd=tcp:127.0.0.1:2222-:22,hostfwd=tcp:127.0.0.1:8080-:8080 \
  -device virtio-net-pci,netdev=net0,romfile= \
  -device virtio-rng-pci,romfile= \
  -nographic
```

(`-smp 2` and `-cpu cortex-a72` match the app defaults — see the
CPU-model benchmark and Comparison test A for why. KVM devices use
`-accel kvm -cpu host` instead.)

Record: **boot time = (time the `login:` prompt appears) − (QEMU start
time)**. The `time` wrapper only reports when QEMU exits, so it is a
cross-check for total session length, not boot time.

Guest-side cross-checks after logging in (seconds since guest kernel
start; excludes QEMU/firmware time, so it will be smaller):

```bash
cat /proc/uptime        # first number = seconds since boot
dmesg | tail            # last kernel timestamps
```

Also useful: time from QEMU start until SSH answers. From a second
Termux session, right after starting QEMU:

```bash
start=$(date +%s)
until ssh -p 2222 -o ConnectTimeout=2 -o BatchMode=yes docker@127.0.0.1 true 2>/dev/null; do
  sleep 2
done
echo "SSH ready after $(( $(date +%s) - start ))s"
```

(Adjust the guest user/key to your manual setup. `BatchMode=yes` makes
it fail fast instead of prompting for a password.)

## 2. `docker run --rm hello-world` — first and second run

SSH into the guest first:

```bash
ssh -p 2222 docker@127.0.0.1
```

First run (includes pulling the image — note the pull separately from
the container start if Docker prints both):

```bash
time docker run --rm hello-world
```

Second run (image cached; measures container start only):

```bash
time docker run --rm hello-world
```

Record both `real` times, and whether the first run had to pull.
To repeat a true "first run" later: `docker rmi hello-world` first.

## 3. nginx check on phone 8080

Inside the guest, publish nginx on guest 8080 (container port 80):

```bash
docker run -d --name nginx -p 8080:80 nginx:alpine
time curl -s http://127.0.0.1:8080/ | head
```

Then from Termux on the phone (outside the guest), through the
8080 → guest 8080 forward:

```bash
time curl -s http://127.0.0.1:8080/ | head
```

Or open `http://127.0.0.1:8080` in the phone browser. Clean up with
`docker rm -f nginx` inside the guest.

## What to report back

| Measurement | Value |
|---|---|
| Boot: QEMU start → `login:` prompt | ___ s |
| Guest `/proc/uptime` at login | ___ s |
| QEMU start → SSH ready (optional) | ___ s |
| `docker run --rm hello-world` first run (pull) | ___ s |
| `docker run --rm hello-world` second run (cached) | ___ s |
| `curl http://127.0.0.1:8080/` from phone | ___ s |

Plus: phone model, RAM given to the VM (2048 MB reference), and
whether anything else heavy was running on the phone.

## Phone baseline (measured 2026-12-31)

Author's phone, Termux, aarch64 guest, **2 vCPU**, **2048 MB** RAM:

| Measurement | Value |
|---|---|
| `docker run --rm hello-world` first run (with pull) | **1m37s (97 s)** |
| `docker run --rm hello-world` second run (cached) | **50 s** |

Conclusion: container actions are slow under TCG. The app therefore
uses generous per-operation SSH timeouts (ps/logs 90 s, start/stop
180 s, restart 240 s, deploy/compose 600 s — see `DockerTimeouts`),
shows progress with elapsed time, and blocks double taps while an
action is in flight. The first command after boot is much slower
again (see Comparison test A), so the first user Docker command each
boot gets +180 s on top of its normal budget.

## CPU-model benchmark: `cortex-a72` beats `max` under TCG

Measured 2026-12-31 on the author's phone (aarch64 Alpine guest,
Termux QEMU, 2048 MB, bridge network unless noted;
`docker run --rm hello-world`):

| CPU model / vCPUs | First run after boot | Cached |
|---|---|---|
| `max,pauth-impdef` / 2 | not measured | 50 s (single sample) |
| `max,pauth-impdef` / 4 | 2m7s (127 s) | 58–61 s |
| `cortex-a72` / 4 | 1m3s (63 s) | 35 s |
| `cortex-a72` / 2 | 1m11s (71 s) | **30.7 s** |

Also measured: `--network=host` at `max` / 2 vCPUs gave **30 s**
cached, vs 50 s on bridge at the same CPU model — host networking
also looks much faster (single measurement; see Comparison test B).
That is a networking result, not a CPU result, so do not combine the
two numbers into a claimed total until host networking is measured
at `cortex-a72` too.

Conclusion: **the app uses `-cpu cortex-a72` for TCG** (KVM keeps
`-cpu host`, where the real CPU runs the guest) and **keeps
`-smp 2`** — `cortex-a72` / 2 was fastest cached (30.7 s). A simpler
fixed CPU model is cheaper for TCG to emulate than `max` with all
its features. Note the first run after boot is still ~71 s even at
`cortex-a72` / 2, so the first-command-after-boot timeout allowance
(+180 s) stays.

## Comparison test A: `-smp 4` vs `-smp 2` — done, `-smp 2` wins

Measured 2026-12-31 on the author's phone (aarch64, 2048 MB, bridge
network). At `-smp 4`: first `docker run --rm hello-world` after boot
**2m7s (127 s)**, then cached runs **60.6 s, 58.1 s, 58.7 s**. At
`-smp 2` the cached run was **50 s** (single sample). **4 vCPUs gave
no speedup** — under TCG the extra vCPU threads contend for the
phone's real cores — so the app default is now `-smp 2`
(`VmConfig.vcpus = 2`).

Two lessons baked into the app: (1) default to 2 vCPUs; (2) the
**first command after boot is much slower** than later ones (127 s
vs ~59 s cached — cold daemon/containerd/page cache), so the first
user Docker command each boot gets +180 s timeout allowance
(`DockerTimeouts.FIRST_COMMAND_EXTRA_MS`), and the readiness probe
gets 120 s so a ~2-minute first Docker response can succeed in one
attempt (polling retries regardless while QEMU is alive).

To rerun the comparison, use the exact same measurements with only
the vCPU count changed. Keep RAM (2048 MB), disk, and forwards
identical, and let the phone cool / close heavy apps between runs.

```bash
# Termux: historical protocol as measured (-cpu max, -smp 4;
# baseline was -cpu max, -smp 2). For a fresh comparison today,
# use -cpu cortex-a72 in both runs and change only -smp:
date '+QEMU start: %H:%M:%S'
time qemu-system-aarch64 \
  -machine virt -accel tcg,thread=multi -cpu max \
  -smp 4 -m 2048 \
  -bios "$EFI" \
  -drive file="$DISK",if=virtio,format=qcow2,cache=writeback \
  -netdev user,id=net0,dns=10.0.2.3,hostfwd=tcp:127.0.0.1:2222-:22,hostfwd=tcp:127.0.0.1:8080-:8080 \
  -device virtio-net-pci,netdev=net0,romfile= \
  -device virtio-rng-pci,romfile= \
  -nographic
```

Then inside the guest (SSH), same as section 2. For a true first run,
remove the image first:

```bash
docker rmi hello-world   # force pull on next run; ignore error if absent
time docker run --rm hello-world   # first run (pull)
time docker run --rm hello-world   # second run (cached)
```

Results (2026-12-31, author's phone, 2048 MB, bridge):

| Measurement | -smp 2 | -smp 4 |
|---|---|---|
| `docker run --rm hello-world` first run after boot | not measured | **127 s (2m7s)** |
| `docker run --rm hello-world` first run (with pull) | 97 s (1m37s) | not measured |
| `docker run --rm hello-world` cached | 50 s (single sample) | 60.6 s, 58.1 s, 58.7 s |
| Boot: QEMU start → `login:` prompt | ___ s | ___ s |
| `curl http://127.0.0.1:8080/` from phone | ___ s | ___ s |

Conclusion: no speedup from 4 vCPUs; app defaults to `-smp 2`. Note
the first-after-boot penalty (127 s vs ~59 s cached at `-smp 4`) —
that, not the vCPU count, is what timeouts must allow for.

## Comparison test B: `--network=host` vs bridge `-p 8080:80`

Default (bridge): `docker run -d --name nginx -p 8080:80 nginx:alpine`
publishes guest 8080 → container 80; phone 8080 forwards to guest
8080. Docker sets up NAT/iptables in the guest for every published
port, which costs emulated CPU.

Host networking skips that NAT: the container shares the guest network
namespace. Trade-offs:

- Pro: less guest CPU per connection; container sees guest interfaces
  directly; no port-publishing rules to create at start.
- Con: no isolation — the container can bind any guest port and reach
  guest services (including sshd) as if local; port conflicts are
  with the guest itself; `-p` publishing is ignored/not allowed.
- **Port gotcha:** with `--network=host` the app must itself listen on
  guest **8080** for the phone forward. Stock `nginx:alpine` listens
  on **80**, so plain host-mode nginx is reachable inside the guest at
  `http://127.0.0.1:80/` but NOT via phone 8080 until nginx is
  configured with `listen 8080;`.

Test commands (inside the guest):

```bash
# Timing, host vs bridge (cached image):
time docker run --rm hello-world
time docker run --rm --network=host hello-world

# nginx host mode: listens on guest 80 (stock config)
docker rm -f nginx 2>/dev/null
docker run -d --name nginx --network=host nginx:alpine
time curl -s http://127.0.0.1:80/ | head     # guest-local: works
# From Termux on the phone this will NOT answer yet (forward is 8080):
time curl -s --max-time 10 http://127.0.0.1:8080/ | head

# nginx host mode on guest 8080 (what the phone forward needs):
docker rm -f nginx
docker run -d --name nginx --network=host nginx:alpine \
  sh -c 'sed -i "s/listen[[:space:]]*80;/listen 8080;/" /etc/nginx/conf.d/default.conf && nginx -g "daemon off;"'
time curl -s http://127.0.0.1:8080/ | head   # guest-local
# Then from Termux on the phone:
time curl -s http://127.0.0.1:8080/ | head   # via 8080 -> guest 8080
docker rm -f nginx
```

The app's Deploy dialog offers both: bridge with `-p 8080:80` is the
default; the "Host networking" switch produces
`docker run -d --name nginx --network=host nginx:alpine` (remember the
`listen 8080;` requirement above).

Measured 2026-12-31: `docker run --rm --network=host hello-world`
cached took **30 s** at `-cpu max` / 2 vCPUs, vs 50 s on bridge at
the same CPU model. That suggests host networking is also much
faster, but it is a single measurement at the old CPU model — it
does not by itself prove the same gain at `cortex-a72`, and bridge
stays the default for isolation. Re-measure at `cortex-a72` / 2
before changing any default.

## Guest DNS failure in-app (2026-12-31) — root cause + retest

Phone evidence: app READY, nginx deploy failed DNS twice —
`lookup registry-1.docker.io on 1.1.1.1:53: i/o timeout`, then after
healing to slirp, `lookup ... on 10.0.2.3:53: i/o timeout`. The
manual Termux VM pulled fine on the same phone/network.

Root cause (verified in the bundled binaries): Termux's libslirp
reads upstream resolvers from
`/data/data/com.termux/files/usr/etc/resolv.conf` — that exact
string occurs once in `libslirp.so` (and once in `libgio-2.0.so`).
In Termux that file exists; inside DockDroid it is another app's
private data, so slirp's 10.0.2.3 forwarder had no upstream.
Direct guest UDP to 1.1.1.1 also timed out (carrier/slirp UDP).

Fixes now layered:
1. App DNS proxy on host `127.0.0.1:53` (UDP+TCP), guest
   nameserver `10.0.2.2`, forwarding to the phone's system DNS
   servers with TCP retry. Android may refuse binding port 53 —
   the Logs tab shows the bind result and the guest target chosen.
2. `fetch-termux-qemu.py` patches the hardcoded resolv.conf path
   in libslirp/libgio to `/data/data/com.aashish.dockdroid/r.conf`;
   the app writes system DNS servers there before launching QEMU,
   so slirp `10.0.2.3` works as it did in Termux.
3. DNS-over-TCP fallback: QEMU `guestfwd=tcp:10.0.2.100:53 ->
   127.0.0.1:5353` (app proxy TCP listener; must listen before
   QEMU starts or QEMU refuses). Needs `options use-vc` in guest
   resolv.conf — Docker daemon's Go resolver honours it, musl's
   likely does not, so this is a manual fallback, not automatic.

Phone retest (new APK, restart VM, wait READY):
1. Logs tab: expect `DNS proxy: UDP53=... guest nameserver=...`
   and `Guest DNS healed/ok (nameserver 10.0.2.2 or 10.0.2.3)`.
2. Deploy nginx:alpine again — pull should resolve and complete.
3. If it still fails, in the guest (SSH/Termux):
   `cat /etc/resolv.conf`, `nslookup registry-1.docker.io`,
   `nslookup registry-1.docker.io 10.0.2.2`,
   `nslookup registry-1.docker.io 10.0.2.3`,
   `wget -qO- https://registry-1.docker.io/v2/ ; echo $?`
   (401/empty body = TCP+TLS egress works, DNS was the issue;
   timeout = outbound TCP via slirp is also broken).
   There is no `restrict=on` in the netdev, so guest outbound
   TCP should NAT through slirp like it did in Termux.

## Why boot takes ~330 s — and whether Rust would help

Author's phone: uptime 339 s at READY+deploying, QEMU RAM
2573 MB (2048 MB guest), device free RAM 1690 MB.

The bottleneck is QEMU TCG software emulation: unrooted phones
expose no /dev/kvm, so every guest instruction is translated and
executed by QEMU on the phone CPU, and Docker/Go binaries are
heavy. Rewriting the app in Rust would not speed the guest —
the Kotlin app only launches QEMU and talks SSH; ~all the time
is inside QEMU/guest. Real speedups, in order:
- KVM hardware virtualisation (rooted/KVM-enabled device, or
  Android Virtualization Framework on supported Pixels): guest
  runs at near-native speed. Not available unrooted here.
- Snapshot resume (savevm/loadvm): **phone-verified
  2027-01-01 — resume to READY in under a minute** (author:
  "its up within under a min") vs ~330 s cold boot. Save at
  READY, stop, resume. Disk+RAM revert to the save point, so
  re-save after big changes.
- Direct kernel boot (-kernel/-initrd/-append root=...): skips
  edk2 firmware + bootloader. Expected saving is the firmware
  phase only (seconds to tens of seconds under TCG), not the
  Alpine+Docker userspace boot. Not implemented: extracting
  vmlinuz/initramfs from the guest image and keeping them in
  sync with image updates adds a failure mode; the proven -bios
  path stays default until measured on device.
- Already applied: -cpu cortex-a72 (30.7 s vs 50 s cached
  hello-world), -smp 2, cache=writeback, and now
  -accel tcg,thread=multi,tb-size=256 (bigger translation cache;
  RAM tradeoff — watch QEMU RSS). aio=native/io_uring are not
  supported in the Termux QEMU build (checked strings), so disk
  AIO stays on threads. discard=unmap is space, not speed.
- Readiness polling adds at most one poll interval (5 s,
  backing off to 30 s only after repeated failures) of apparent
  delay; the 120 s probe budget does not delay READY once SSH
  answers.
- RAM: 2048 MB guest + TCG overhead = 2573 MB RSS with only
  1690 MB free — memory pressure may add paging/thermal slowdown.
  Worth a 1536 MB comparison run before changing the default:
  record boot-to-READY and cached hello-world at 1536 vs 2048.


## App boot A/B (author phone, 2027-01-02)

Boot time card, cold boot: baseline READY 339 s
(OpenRC 40.5 s); zram only 290 s; nodefaults only
193 s and 253 s (OpenRC 31.9, sshd 180.9, login 200.0,
Docker 253.0, heals 270.6); stop 58 s clean ACPI.
Manual earlier: VM 349 s, SSH/Docker 410 s.
