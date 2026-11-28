# Measuring Nextroom on the editors' Macs (handoff page 11)

`bench/run.sh` runs both copies on one Mac over loopback. It finds bottlenecks but is **not**
the release measurement. For release numbers, use two Macs on the flat's network with the real drives.

## 1. Calibrate the bottleneck
On both Macs (`brew install iperf3` once):

```bash
iperf3 -s                                  # Mac B (receiver)
```
```bash
iperf3 -c <Mac B IP> -t 30                 # Mac A: single-stream LAN goodput
```
```bash
python3 bench/disk_speed.py "/Volumes/<source drive>" 16      # Mac A: read speed
```
```bash
python3 bench/disk_speed.py "$HOME/Downloads" 16              # Mac B: write speed
```
Use a size larger than the Mac's free RAM if you can. Record both Macs' models, macOS, link (Ethernet or Wi-Fi) and drives.

## 2. Run a transfer
Copy `build/Nextroom.app` to both Macs. On the receiver:

```bash
open -n Nextroom.app --args --test-auto-accept
```
On the sender, with the fixture somewhere the app can read (Downloads, or pick it once via Share with Nextroom):

```bash
open -n Nextroom.app --args --test-auto-send "/Volumes/<drive>/NextroomBench Large" --test-chat-burst
```
Fixtures: a 100 GB media file, and the 10,000-entry folder from `python3 bench/make_folder.py <dir>` plus one closed project library.

## 3. Read the numbers
On each Mac, after the transfer completes:

```bash
/usr/bin/log show --last 30m --predicate 'subsystem == "app.nextroom"' --style compact | grep -E "recv-complete|send-|chat-ack"
```
- `recv-complete … elapsed=` is acceptance to verified publication, including flush; `manifest=` is reported separately; `goodput=` is MB/s (decimal).
- `send-done sent=` minus the file size is the retransmitted bytes after a resume.
- `chat-ack ms=` per message: take the p95.
- `peakMB=` is the process's peak footprint; subtract the idle footprint (Activity Monitor › Memory) for "additional".

Use the full path `/usr/bin/log`: zsh has a built-in `log` command that hides it.

Run three times per direction, on wired Ethernet and on home Wi-Fi, and record the medians against page 11.
For the folder target, time a Finder copy of the same fixture over SMB between the same volumes.
For resume, cut the network at 80% (unplug or turn Wi-Fi off), quit both apps, relaunch, and check `send-attempt resume-bytes=`.
