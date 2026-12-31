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
  -machine virt -accel tcg,thread=multi -cpu max \
  -smp 4 -m 2048 \
  -bios "$EFI" \
  -drive file="$DISK",if=virtio,format=qcow2,cache=writeback \
  -netdev user,id=net0,dns=1.1.1.1,hostfwd=tcp:127.0.0.1:2222-:22,hostfwd=tcp:127.0.0.1:8080-:8080 \
  -device virtio-net-pci,netdev=net0,romfile= \
  -device virtio-rng-pci,romfile= \
  -nographic
```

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
