#!/bin/zsh
# Nextroom transfer benchmark (handoff page 11), single-Mac loopback edition.
# Runs sender (instance A) and receiver (instance B) on this Mac, so LAN speed is not measured:
# use it to find bottlenecks. For release numbers follow bench/README.md on the two real Macs.
#
#   bench/run.sh                 # large file + 10,000-entry folder + chat latency, 3 runs each
#   LARGE_GB=20 RUNS=5 bench/run.sh
set -euo pipefail
cd "$(dirname "$0")/.."

LARGE_GB=${LARGE_GB:-8}
RUNS=${RUNS:-3}
APP=build/Nextroom.app
SRC="$HOME/Downloads/.nextroom-bench-src"  # the sandboxed app can read Downloads
OUT=bench/results
mkdir -p "$OUT" "$SRC"
REPORT="$OUT/$(date +%Y-%m-%d-%H%M)-local.md"
LOG=$(mktemp -t nextroom-bench)
RECEIVER=${RECEIVER:-Mira} # display name of test instance B; the sender only offers to this peer

[ -d "$APP" ] || ./build.sh

echo "== Fixtures"
if [ ! -f "$SRC/NextroomBench Large/master.mov" ] || [ $(stat -f %z "$SRC/NextroomBench Large/master.mov") -ne $((LARGE_GB * 1073741824)) ]; then
  mkdir -p "$SRC/NextroomBench Large"
  echo "writing ${LARGE_GB} GiB of random data…"
  dd if=/dev/urandom of="$SRC/NextroomBench Large/master.mov" bs=1m count=$((LARGE_GB * 1024)) 2>/dev/null
fi
[ -d "$SRC/NextroomBench Folder" ] || python3 -I bench/make_folder.py "$SRC/NextroomBench Folder"
FOLDER_ENTRIES=$(find "$SRC/NextroomBench Folder" | wc -l | tr -d ' ')
FOLDER_BYTES=$(du -sk "$SRC/NextroomBench Folder" | cut -f1)
echo "folder fixture: $FOLDER_ENTRIES entries, $((FOLDER_BYTES / 1024)) MiB"

echo "== Calibration"
DISK=$(python3 -I bench/disk_speed.py "$SRC" 4)
echo "$DISK"
IPERF="not measured (both instances on one Mac); run iperf3 between the two Macs"

run_transfer() { # $1 = fixture path, $2 = published name, $3 = extra sender args
  pkill -f -- "--instance [AB]" 2>/dev/null || true; sleep 1 # only the test copies, never one you opened
  rm -rf "$HOME/Downloads/$2"
  : > "$LOG"
  /usr/bin/log stream --style compact --predicate 'subsystem == "app.nextroom"' > "$LOG" 2>/dev/null &
  local streamer=$!
  sleep 1
  open -n "$APP" --args --instance A --test-auto-send "$1" --test-auto-send-to "$RECEIVER" ${=3}
  sleep 3
  open -n "$APP" --args --instance B --test-auto-accept
  local i=0
  until grep -q "recv-complete" "$LOG"; do
    sleep 1; i=$((i + 1))
    if [ $i -gt 1800 ]; then echo "timed out" >&2; break; fi
  done
  sleep 3 # let chat ACKs and send-done land
  kill $streamer 2>/dev/null || true
  pkill -f -- "--instance [AB]" 2>/dev/null || true
  rm -rf "$HOME/Downloads/$2"
  cp "$LOG" "$LOG.$2.$RANDOM"
}

field() { grep "$1" "$LOG" | tail -1 | sed -E "s/.*$2=([0-9.]+).*/\1/"; }
median() { sort -n | awk '{a[NR]=$1} END {if (NR==0) print "n/a"; else if (NR%2) print a[(NR+1)/2]; else print (a[NR/2]+a[NR/2+1])/2}'; }

echo "== Large file (${LARGE_GB} GiB) ×$RUNS, with a 100-message chat burst"
LG=(); LE=(); LM=(); CHAT=()
for r in $(seq 1 $RUNS); do
  run_transfer "$SRC/NextroomBench Large" "NextroomBench Large" "--test-chat-burst"
  LG+=$(field recv-complete goodput); LE+=$(field recv-complete elapsed); LM+=$(field recv-complete peakMB)
  CHAT+=($(grep "chat-ack" "$LOG" | sed -E 's/.*ms=([0-9.]+).*/\1/'))
  echo "  run $r: $(field recv-complete goodput) MB/s, $(field recv-complete elapsed) s, receiver peak $(field recv-complete peakMB) MiB, sender peak $(field send-done peakMB) MiB, chat ACKs $(grep -c chat-ack "$LOG")"
done
CHAT_N=${#CHAT[@]}
CHAT_P95=$(printf "%s\n" $CHAT | sort -n | awk -v n=$CHAT_N 'NR==int(n*0.95+0.999){print; exit}')
CHAT_P50=$(printf "%s\n" $CHAT | median)

echo "== Folder ($FOLDER_ENTRIES entries) ×$RUNS"
FE=(); FM=(); DT=()
for r in $(seq 1 $RUNS); do
  run_transfer "$SRC/NextroomBench Folder" "NextroomBench Folder" ""
  FE+=$(field recv-complete elapsed); FM+=$(field recv-complete manifest)
  rm -rf "$SRC/.ditto"
  t0=$(python3 -c 'import time;print(time.time())'); ditto "$SRC/NextroomBench Folder" "$SRC/.ditto"; t1=$(python3 -c 'import time;print(time.time())')
  DT+=$(python3 -c "print(f'{$t1-$t0:.3f}')"); rm -rf "$SRC/.ditto"
  echo "  run $r: nextroom $(field recv-complete elapsed) s (manifest $(field recv-complete manifest) s), ditto ${DT[-1]} s"
done
FE_MED=$(printf "%s\n" $FE | median); DT_MED=$(printf "%s\n" $DT | median)

cat > "$REPORT" <<EOF
# Nextroom benchmark — local loopback ($(date "+%Y-%m-%d %H:%M"))

Both instances on one Mac: $(sysctl -n hw.model), $(sw_vers -productVersion), $(sysctl -n machdep.cpu.brand_string).
Source and destination on the same volume. **Not a LAN measurement**: use it to find bottlenecks only.

## Calibration
- Disk (uncached, same volume): $DISK
- LAN goodput: $IPERF

## Results (median of $RUNS)
| Workload | Result | Page 11 target |
|---|---|---|
| Large file, ${LARGE_GB} GiB | $(printf "%s\n" $LG | median) MB/s, $(printf "%s\n" $LE | median) s | ≥ 85% of min(LAN, read, write) |
| Folder, $FOLDER_ENTRIES entries | $FE_MED s vs ditto $DT_MED s ($(python3 -c "print(f'{$FE_MED/$DT_MED:.2f}')")×), manifest $(printf "%s\n" $FM | median) s | ≤ 1.25× Finder copy |
| Chat during copy | p50 $CHAT_P50 ms, p95 $CHAT_P95 ms over $CHAT_N ACKs | p95 < 250 ms |
| Receiver peak memory | $(printf "%s\n" $LM | median) MiB total footprint | < 256 MiB additional |

Ditto is a local stand-in for the Finder SMB copy the target compares against.
EOF
echo; cat "$REPORT"
rm -f "$LOG"
