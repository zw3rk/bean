#!/usr/bin/env python3
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Generator for mithril-sync.ipynb, "Sync from a Mithril snapshot" (`make notebook` runs it)."""
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import nbcells  # noqa: E402

INTRO = r"""
# Sync a public network from a Mithril snapshot

This walkthrough runs the Bean release package as a **relay that only follows** (no keys, no
listening port) on mainnet, preprod or preview:

1. install Java 25 with the system package manager, get, verify and unpack the package;
2. download the network's configuration files (pinned SHA-256);
3. `cardano-bean mithril-download`: the latest certified Mithril snapshot (ledger state only), its
   ancillary signature and Merkle root checked;
4. boot the node from it; at start it verifies the certificate chain to Bean's bundled genesis key
   and binds the snapshot to it;
5. catch up to the network tip through the settled catch-up stage, over outbound TCP only;
6. follow the chain: adopt new blocks with full validation;
7. check the tip over the node's N2C socket against the log, and that nothing was refused;
8. stop the node.

Choose the network with `BEAN_NETWORK` (default `preprod`). The steps and the marker lines are the
same on every network.

| Network | Ancillary archive (download / unpacked)¹ | Heap (`-Xmx`)² | Disk | Wall time |
|---|---|---|---|---|
| preview | 267 MB / 710 MB | 4 GB (at most 2.4 GB used)³ | 0.7 GB snapshot + 0.7 GB node state³ | download + verify 7 min, boot verification 32 s³ |
| preprod | 460 MB / 1.08 GB | 5 GB (at most 1.8 GB used)⁴ | 1.1 GB snapshot + 1.1 GB node state⁴ | 14 min: download + verify 105 s, boot 21 s, catch-up 328 s (2,066 blocks), 21 blocks followed in 373 s⁴ |
| mainnet | 1.41 GB / 2.62 GB | 8 GB (at most 4.5 GB live)⁵ | 2.5 GB snapshot + node state | boot to the tip 13-23 min⁵ |

¹ From the Mithril aggregators' latest `cardano-database` artifacts on 2026-11-17 (preview epoch
1484, preprod epoch 326, mainnet epoch 668). ² The heaps the production nodes run with
([docs/networks.md](../../docs/networks.md#memory)). Mainnet does not fit a standard 8 GB GitHub
runner, so CI runs preprod by default and mainnet only on a larger runner you name. ³ Measured on
2026-11-18 on a macOS arm64 host (package 0.1.0-cut.226e6b23dbb3); that run stalled after the boot
(step 5, see the report), so it has no catch-up or follow time. ⁴ CI, 2026-11-18, standard
`ubuntu-24.04` runner (2 vCPU, 8 GB), release-smoke run 44223368310. ⁵ Measured on 2026-11-22 on a
macOS arm64 host with 16 GB (package 0.1.0-cut.b4a5d9ed28b6, snapshot slot 203644787): the live heap
after a full GC peaked at 4.5 GB on Temurin and on GraalVM, and the node reached the tip with `-Xmx6g`
and with `-Xmx8g`; `-Xmx4g` runs out of memory during the boot. Across three epoch boundaries and in a
restart the live heap stayed at or below 5.0 GB ([docs/networks.md](../../docs/networks.md#memory)).

Knobs (environment variables): `BEAN_NETWORK`, `BEAN_HEAP`, `BEAN_FOLLOW_BLOCKS` (default 20),
`BEAN_TIP_WINDOW_SECONDS` (default 300), `BEAN_CATCHUP_MINUTES` (default 180),
`BEAN_FOLLOW_MINUTES` (default 45), `BEAN_STALL_MINUTES` (default 10), plus `BEAN_PACKAGE` / `BEAN_RELEASE_TAG` and `BEAN_WORK` as in
[`install.nb`](../install.nb/).
"""

PARAMS_MD = r"""
## Network parameters

The configuration files come from the Cardano operations book with pinned SHA-256 values. The
peers are the book's bootstrap peers, plus 20 stake-weighted relays from the ledger
(`--ledger-peers 20`). The wall-clock slot is computed from the network's Shelley start.
"""

PARAMS = r"""
NET=${BEAN_NETWORK:-preprod}
FOLLOW_BLOCKS=${BEAN_FOLLOW_BLOCKS:-20}
TIP_WINDOW=${BEAN_TIP_WINDOW_SECONDS:-300}
CATCHUP_MINUTES=${BEAN_CATCHUP_MINUTES:-180}
STALL_MINUTES=${BEAN_STALL_MINUTES:-10}
METRICS=http://127.0.0.1:12798
FOLLOW_MINUTES=${BEAN_FOLLOW_MINUTES:-45}
case "$NET" in
  mainnet)
    MAGIC=764824073; HEAP=${BEAN_HEAP:-8g}
    PEERS=backbone.cardano.iog.io:3001,backbone.mainnet.cardanofoundation.org:3001,backbone.mainnet.emurgornd.com:3001
    SHELLEY_SLOT=4492800; SHELLEY_TIME=1596059091          # 2020-07-29T21:44:51Z
    PINS="config.json c8390a9a3821df7e90108da9c809d814024c0dc9c5a4b676c069a0f3ed4f7532
byron-genesis.json 4f28b3b437b2c4f6ee26cc70964b3a5f1a274b0b3909c31535091c00316c13aa
shelley-genesis.json 59cd3932c6dd792bc5020ca3336064a8faabde4e4a8dc7d143ff4df6eec36961
alonzo-genesis.json 7333bfafe311589fa09e8bf59a47ec0d85a1959f00748cc0800591d2c7646408
conway-genesis.json 0e70fc5317732e178aa2a3c6579e5123573d25525ee11af1261f3c4151fffddb" ;;
  preprod)
    MAGIC=1; HEAP=${BEAN_HEAP:-5g}
    PEERS=preprod-node.play.dev.cardano.org:3001
    SHELLEY_SLOT=86400; SHELLEY_TIME=1655769600            # 2022-06-21T00:00:00Z
    PINS="config.json 9d8b377123f2835b999d2a73c9b9466906deafdbc42b0f16af537bb9922c07c6
byron-genesis.json d88fbffdf78daaccfaddf504e95840c73ce527c06fa4140aefb55d3f91c00cef
shelley-genesis.json 4b9d32c09159c2948e4386ba1f59db5a249a89b43b84dfd8368f465e650095de
alonzo-genesis.json 7333bfafe311589fa09e8bf59a47ec0d85a1959f00748cc0800591d2c7646408
conway-genesis.json c196814fe2e8f36ad1910e5c287184970339657729e7ad4fc354c34e149be3f8" ;;
  preview)
    MAGIC=2; HEAP=${BEAN_HEAP:-4g}
    PEERS=preview-node.play.dev.cardano.org:3001
    SHELLEY_SLOT=0; SHELLEY_TIME=1666656000                # 2022-10-25T00:00:00Z, no Byron era
    PINS="config.json b419ad6346f6397686ec012b18fc43462ccd64979bc68c5c612bf05e260d22ba
byron-genesis.json 71d2a0844c5b613b7ba30231544e401c836980b92993e6e4f8035b870b8c454d
shelley-genesis.json c5ccb45161676718a8c08b1362ec1ef2cee516fd123aecafacf0f3e4625a746a
alonzo-genesis.json 7333bfafe311589fa09e8bf59a47ec0d85a1959f00748cc0800591d2c7646408
conway-genesis.json 8084f642f123b534e7a728ce39a475e347edb7cf98383601d1c968df62439c97" ;;
  *) NET=invalid ;;
esac
wall_slot() { echo $(( SHELLEY_SLOT + $(date +%s) - SHELLEY_TIME )); }
socket_tip() { cardano-bean query-tip --socket "$SOCKET" --magic "$MAGIC" 2>/dev/null || true; }
metric() { curl -fsS --max-time 10 "$METRICS/metrics" 2>/dev/null | awk -v m="$1" '$1 == m { printf "%d\n", $2; exit }'; }
# What counts as progress: the socket tip, the newest logged adoption, or a new non-zero
# [sync-mon] line of the settled catch-up stage. It does NOT use the node's adoption metrics.
progress_mark() {
  echo "$(socket_tip | sed -n 's/.*slot=\([0-9]*\).*/\1/p')|$(tail -n 5000 "$LOG" | grep -E 'adopted run via|followed block [0-9]+ at slot' | tail -n 1 | sed -n 's/.*at slot \([0-9]*\).*/\1/p')|$(tail -n 5000 "$LOG" | grep '\[sync-mon\]' | grep -v '\] 0 blk/s' | tail -n 1 | cut -c1-40)"
}
# A stall fails loudly, after collecting what explains it; the node is never restarted to recover.
stall_dump() {
  d=$BEAN_WORK/stall-$NET
  mkdir -p "$d"
  echo "$1" >"$d/reason.txt"
  tail -n 500 "$LOG" >"$d/node-log-tail.txt"
  curl -fsS --max-time 10 "$METRICS/metrics" >"$d/metrics.txt" 2>&1
  curl -fsS --max-time 10 "$METRICS/peers" >"$d/peers.json" 2>&1
  { command -v ss >/dev/null && ss -tnp 2>/dev/null | grep -E "pid=$NODE_PID[,)]"; } >"$d/connections.txt" \
    || lsof -nP -a -p "$NODE_PID" -iTCP >"$d/connections.txt" 2>&1 || true
  # The jcmd beside the running java first; a `jcmd` on PATH may be another runtime's, or macOS's
  # /usr/bin stub, so each candidate must answer `jcmd -l`.
  jcmd=
  for c in "$(dirname "$(readlink -f "$(command -v java)")")/jcmd" "$(command -v jcmd 2>/dev/null)"; do
    if [ -x "$c" ] && "$c" -l >/dev/null 2>&1; then jcmd=$c; break; fi
  done
  if [ -n "$jcmd" ]; then
    "$jcmd" "$NODE_PID" Thread.print >"$d/threads.txt" 2>&1
  else
    # A JRE package has no jcmd: SIGQUIT makes the JVM print every thread to its stdout (the log)
    # and keep running.
    kill -QUIT "$NODE_PID" 2>/dev/null; sleep 3
    tail -n 4000 "$LOG" >"$d/threads.txt"
    echo "(no jcmd in this runtime: thread dump via SIGQUIT, from the node log)" >>"$d/reason.txt"
  fi
  echo "--- diagnostics in $d:"; ls -l "$d"
  echo "--- connections:"; head -n 30 "$d/connections.txt"
  echo "--- log tail:"; tail -n 30 "$d/node-log-tail.txt" | cut -c1-240
  echo "BEAN_STALL network=$NET $1"
}
CFG=$BEAN_WORK/config/$NET
SNAP=$BEAN_WORK/snapshots/$NET
DB=$BEAN_WORK/db/$NET
# AF_UNIX paths are limited to ~104 bytes, so the socket lives in a short directory of its own.
SOCKET_DIR=/tmp/bean-$(id -u)-$NET
mkdir -p "$SOCKET_DIR"
SOCKET=$SOCKET_DIR/node.socket
LOG=$BEAN_WORK/node-$NET.log
T0=$(date +%s)
# Stage marks: each step that a later step depends on leaves one, so after a failure the later
# cells fail at once instead of waiting out their budgets.
rm -f "$BEAN_WORK"/stage-*-"$NET"
df -k "$BEAN_WORK" | tail -n 1 | awk '{ print "free disk at start: " int($4 / 1048576) " GiB" }'
echo "network=$NET magic=$MAGIC heap=$HEAP peers=$PEERS wall-clock slot=$(wall_slot)"
[ "$NET" != invalid ] || { echo "✗ BEAN_NETWORK must be mainnet, preprod or preview" >&2; false; }
"""

CONFIG_MD = r"""
## 2b. The network's configuration files

Bean takes the Shelley genesis on the command line and reads `config.json`, `conway-genesis.json`
and `alonzo-genesis.json` from the same directory. Each download must match its pinned SHA-256.
"""

CONFIG = r"""
( set -euo pipefail
  mkdir -p "$CFG"
  echo "$PINS" | while read -r file sha; do
    curl -fsSL --retry 3 -o "$CFG/$file" "https://book.play.dev.cardano.org/environments/$NET/$file"
    actual=$($SUM "$CFG/$file" | cut -d' ' -f1)
    [ "$actual" = "$sha" ] || { echo "✗ $file: sha256 $actual, pinned $sha" >&2; exit 1; }
    echo "$file: OK"
  done
  echo "BEAN_CONFIG_OK network=$NET"
)
"""

MITHRIL_MD = r"""
## 3. Download and verify the Mithril snapshot

`cardano-bean mithril-download` asks the network's Mithril aggregator for the latest certified
`cardano-database` snapshot and downloads only its **ancillary** part (the ledger state and the
newest immutable files), the digest list and the certificate chain. It recomputes the Merkle root
from the digests, checks it against the signed root and checks the ancillary manifest signature.
It exits non-zero on any failure; a rerun overwrites a partial download, so a network error is
retried twice. The full log goes to `mithril-$NET.log`.
"""

MITHRIL = r"""
( set -euo pipefail
  start=$(date +%s)
  for attempt in 1 2 3; do
    rm -rf "$SNAP"
    if cardano-bean mithril-download --network "$NET" --db "$SNAP" >"$BEAN_WORK/mithril-$NET.log" 2>&1; then break; fi
    grep -v '^[[:space:]]*at ' "$BEAN_WORK/mithril-$NET.log" | tail -n 8
    [ "$attempt" -lt 3 ] || { echo "✗ mithril-download failed 3 times" >&2; exit 1; }
    echo "attempt $attempt failed; retrying in 30 s"
    sleep 30
  done
  seconds=$(( $(date +%s) - start ))
  tail -n 25 "$BEAN_WORK/mithril-$NET.log"
  grep -q '✓ downloaded + content-checked' "$BEAN_WORK/mithril-$NET.log"
  slot=$(ls "$SNAP/ledger")
  du -sh "$SNAP" | awk '{ print "snapshot on disk: " $1 }'
  touch "$BEAN_WORK/stage-mithril-$NET"
  echo "BEAN_MITHRIL_VERIFIED network=$NET slot=$slot seconds=$seconds"
)
SNAPSHOT_SLOT=$(ls "$SNAP/ledger" 2>/dev/null | head -n 1)
echo "snapshot slot: $SNAPSHOT_SLOT (wall clock is $(( $(wall_slot) - ${SNAPSHOT_SLOT:-0} )) slots ahead)"
[ -n "$SNAPSHOT_SLOT" ]
"""

BOOT_MD = r"""
## 4. Boot the node from the snapshot

The node runs in the background, its output in `node-$NET.log`, its pid in `node-$NET.pid`. It is a
follower: no `--listen` (nothing listens on the network), no keys. The N2C socket and the
metrics endpoint are local (`/metrics` binds loopback). The settled catch-up stage
(`-Dcardano.bean.sync.fastCatchUp=true`) fetches the settled part of the gap from several peers in
parallel. At start the node verifies the snapshot against Mithril's certificate chain and Bean's
bundled trust roots. This cell waits for that verification, up to 30 minutes.
"""

BOOT = r"""
NODE_PID=
if [ -f "$BEAN_WORK/stage-mithril-$NET" ]; then
mkdir -p "$DB"
BEAN_JAVA_OPTS="-Xmx$HEAP -XX:+ExitOnOutOfMemoryError -Dcardano.bean.sync.fastCatchUp=true" \
  nohup cardano-bean --network "$NET" \
    --shelley-genesis "$CFG/shelley-genesis.json" \
    --snapshot "$SNAP/ledger/$SNAPSHOT_SLOT" \
    --db-dir "$DB" --socket "$SOCKET" \
    --peers "$PEERS" --ledger-peers 20 \
    --metrics-port 12798 --metrics-bind 127.0.0.1 >"$LOG" 2>&1 &
NODE_PID=$!
echo "$NODE_PID" >"$BEAN_WORK/node-$NET.pid"
fi
BOOT_T0=$(date +%s)
echo "node pid ${NODE_PID:-<not started>}, log $LOG"
( set -uo pipefail
  [ -n "$NODE_PID" ] || { echo "✗ no verified snapshot (step 3); the node was not started" >&2; exit 1; }
  deadline=$(( $(date +%s) + 1800 ))
  until grep -q 'Mithril certificate chain verified' "$LOG" && grep -q 'from snapshot slot' "$LOG"; do
    kill -0 "$NODE_PID" 2>/dev/null || { tail -n 60 "$LOG"; echo "✗ the node exited during boot" >&2; exit 1; }
    [ "$(date +%s)" -lt "$deadline" ] || { tail -n 60 "$LOG"; echo "✗ no verified boot within 30 min" >&2; exit 1; }
    sleep 10
  done
  grep -E 'Mithril (certificate chain|cardano-database Merkle root|ancillary signature)|snapshot :|from snapshot slot|settled-catch-up' "$LOG" | cut -c1-240 | head -n 12
  touch "$BEAN_WORK/stage-boot-$NET"
  echo "BEAN_SNAPSHOT_VERIFIED_AT_BOOT network=$NET slot=$SNAPSHOT_SLOT seconds=$(( $(date +%s) - BOOT_T0 ))"
)
"""

CATCHUP_MD = r"""
## 5. Catch up to the network tip

Poll the node's tip over its N2C socket (`cardano-bean query-tip`) until it is within
`BEAN_TIP_WINDOW_SECONDS` (5 minutes) of the wall-clock slot, for at most
`BEAN_CATCHUP_MINUTES`. Progress prints every two minutes.

**Stall detection.** Progress is the socket tip, the newest adoption the node logged, or a new
non-zero `[sync-mon]` line of the settled catch-up stage. If none of them moves for
`BEAN_STALL_MINUTES` (10), the cell collects diagnostics into `stall-$NET/` (log tail, `/metrics`,
`/peers`, the node's TCP connections, a thread dump: `jcmd` when the runtime has it, otherwise
SIGQUIT; neither `openjdk-25-jre-headless` nor the Temurin JRE ships `jcmd`, which is in
`openjdk-25-jdk-headless`), prints `BEAN_STALL` and fails. It never restarts the
node: a stall is a finding, not something to paper over.
"""

CATCHUP = r"""
( set -uo pipefail
  [ -f "$BEAN_WORK/stage-boot-$NET" ] || { echo "✗ the node did not boot from a verified snapshot (step 4)" >&2; exit 1; }
  deadline=$(( $(date +%s) + CATCHUP_MINUTES * 60 ))
  last_print=0
  mark=$(progress_mark); moved=$(date +%s)
  while :; do
    kill -0 "$NODE_PID" 2>/dev/null || { tail -n 80 "$LOG"; echo "✗ the node exited while catching up" >&2; exit 1; }
    tip=$(socket_tip)
    slot=$(echo "$tip" | sed -n 's/.*slot=\([0-9]*\).*/\1/p')
    now=$(date +%s)
    if [ -n "$slot" ]; then
      lag=$(( $(wall_slot) - slot ))
      if [ "$lag" -le "$TIP_WINDOW" ]; then
        echo "$tip"
        touch "$BEAN_WORK/stage-tip-$NET"
        echo "BEAN_TIP_REACHED network=$NET slot=$slot lag_seconds=$lag catchup_seconds=$(( now - BOOT_T0 )) from_snapshot_slot=$SNAPSHOT_SLOT"
        break
      fi
    fi
    m=$(progress_mark)
    if [ "$m" != "$mark" ]; then mark=$m; moved=$now; fi
    if [ $(( now - moved )) -ge $(( STALL_MINUTES * 60 )) ]; then
      stall_dump "phase=catch-up no progress for ${STALL_MINUTES} min; socket tip: ${tip:-none}; behind: ${lag:-?} s"
      exit 1
    fi
    if [ $(( now - last_print )) -ge 120 ]; then
      echo "$(date -u +%H:%M:%S) tip: ${tip:-<socket not answering yet>}  behind: ${lag:-?} s  last progress $(( now - moved )) s ago"
      grep -E '\[sync-mon\]|settled catch-up done|settled-catch-up\]' "$LOG" | tail -n 1 | cut -c1-200
      last_print=$now
    fi
    [ "$now" -lt "$deadline" ] || { tail -n 40 "$LOG"; echo "✗ not within ${TIP_WINDOW}s of the tip after ${CATCHUP_MINUTES} min" >&2; exit 1; }
    sleep 15
  done
)
"""

FOLLOW_MD = r"""
## 6. Follow the chain

From the tip reached above, wait until the node has adopted `BEAN_FOLLOW_BLOCKS` (20) more blocks,
each validated in full, for at most `BEAN_FOLLOW_MINUTES`. A block arrives about every 20 seconds.
The same stall detection applies. The node's adoption metrics are sampled at both ends for step 6b.
"""

FOLLOW = r"""
( set -uo pipefail
  block_of() { socket_tip | sed -n 's/.*block=\([0-9]*\).*/\1/p'; }
  [ -f "$BEAN_WORK/stage-tip-$NET" ] || { echo "✗ the node never reached the tip (step 5); not following" >&2; exit 1; }
  start=$(date +%s)
  b0=$(block_of)
  [ -n "$b0" ] || { echo "✗ no tip over the socket" >&2; exit 1; }
  echo "$(metric bean_last_adopted_slot) $(metric bean_blocks_adopted_total)" >"$BEAN_WORK/metrics-start-$NET"
  target=$(( b0 + FOLLOW_BLOCKS ))
  echo "following from block $b0 to block $target"
  deadline=$(( start + FOLLOW_MINUTES * 60 ))
  last=$b0; moved=$start
  while :; do
    kill -0 "$NODE_PID" 2>/dev/null || { tail -n 80 "$LOG"; echo "✗ the node exited while following" >&2; exit 1; }
    b=$(block_of)
    now=$(date +%s)
    if [ -n "$b" ] && [ "$b" != "$last" ]; then echo "$(date -u +%H:%M:%S) block $b"; last=$b; moved=$now; fi
    if [ -n "$b" ] && [ "$b" -ge "$target" ]; then
      echo "$(socket_tip | sed -n 's/.*slot=\([0-9]*\).*/\1/p') $(metric bean_last_adopted_slot) $(metric bean_blocks_adopted_total) $(( b - b0 ))" >"$BEAN_WORK/metrics-end-$NET"
      touch "$BEAN_WORK/stage-followed-$NET"
      echo "BEAN_FOLLOWED network=$NET blocks=$(( b - b0 )) from=$b0 to=$b seconds=$(( now - start ))"
      break
    fi
    if [ $(( now - moved )) -ge $(( STALL_MINUTES * 60 )) ]; then
      stall_dump "phase=follow no new block for ${STALL_MINUTES} min; tip block ${b:-?}"
      exit 1
    fi
    [ "$now" -lt "$deadline" ] || { echo "✗ only $(( ${b:-$b0} - b0 )) new blocks in ${FOLLOW_MINUTES} min" >&2; exit 1; }
    sleep 10
  done
)
"""

METRICS_MD = r"""
## 6b. The node's adoption metrics

`/metrics` (Prometheus, bound to loopback with `--metrics-bind 127.0.0.1`) must agree with what the
socket shows: `bean_last_adopted_slot` advanced while following and is within 120 slots of the
socket tip, and `bean_blocks_adopted_total` rose by at least the number of blocks followed.

Until the fix on branch `fix/adopted-metrics` is merged, the node leaves these at -1 and 0 after a
Mithril boot, so this step fails. That is intended: it is the regression check for that fix.
"""

METRICS_CELL = r"""
( set -uo pipefail
  [ -f "$BEAN_WORK/stage-followed-$NET" ] || { echo "✗ the node did not follow (step 6)" >&2; exit 1; }
  read -r slot0 count0 <"$BEAN_WORK/metrics-start-$NET"
  read -r tip_slot slot1 count1 followed <"$BEAN_WORK/metrics-end-$NET"
  curl -fsS --max-time 10 "$METRICS/metrics" | grep -E '^bean_(last_adopted_slot|blocks_adopted_total) '
  echo "bean_last_adopted_slot: ${slot0:-?} -> ${slot1:-?} (socket tip slot $tip_slot)"
  echo "bean_blocks_adopted_total: ${count0:-?} -> ${count1:-?} (blocks followed: $followed)"
  [ -n "$slot0" ] && [ -n "$slot1" ] && [ -n "$count0" ] && [ -n "$count1" ] || { echo "✗ /metrics did not report both metrics" >&2; exit 1; }
  [ "$slot1" -gt "$slot0" ] || { echo "✗ bean_last_adopted_slot did not advance" >&2; exit 1; }
  d=$(( tip_slot - slot1 )); [ "$d" -lt 0 ] && d=$(( -d ))
  [ "$d" -le 120 ] || { echo "✗ bean_last_adopted_slot is $d slots from the socket tip" >&2; exit 1; }
  [ $(( count1 - count0 )) -ge "$followed" ] || { echo "✗ bean_blocks_adopted_total rose by $(( count1 - count0 )), fewer than $followed" >&2; exit 1; }
  echo "BEAN_METRICS_OK network=$NET last_adopted_slot=$slot1 tip_slot=$tip_slot adopted_delta=$(( count1 - count0 ))"
)
"""

CHECK_MD = r"""
## 7. Check the result

* The tip over the N2C socket must equal the last tip the node logged (block and slot).
* The log must hold no refused block, no ban, no failed verification and no divergence. The
  settled catch-up stage's own summary must count zero refusals. The one exception: up to three
  peers banned for sharing no point with our chain (far behind, or on another network) are
  listed but allowed; four or more would mean this node is off the chain, so they fail.

The tip comes from Bean's own client, `cardano-bean query-tip` (N2C handshake plus the
LocalStateQuery `GetChainPoint` and `GetChainBlockNo` queries). `cardano-cli` is not part of the
release, but it works against Bean's socket too, if you have it:

```sh
CARDANO_NODE_SOCKET_PATH=$SOCKET cardano-cli query tip --testnet-magic $MAGIC   # or --mainnet
```
"""

CHECK = r"""
( set -uo pipefail
  logged_tip() {
    # "[multipeer] adopted run via … → tip block B at slot S" (several peers) or
    # "⛓  followed block B at slot S" (one peer): the newest one wins.
    grep -E 'adopted run via .* tip block [0-9]+ at slot [0-9]+|followed block [0-9]+ at slot [0-9]+' "$LOG" \
      | tail -n 1 | sed -n 's/.*block \([0-9]*\) at slot \([0-9]*\).*/\1 \2/p'
  }
  [ -f "$BEAN_WORK/stage-boot-$NET" ] || { echo "✗ the node did not boot (step 4)" >&2; exit 1; }
  agreed=
  for _ in $(seq 1 24); do
    socket_tip=$(cardano-bean query-tip --socket "$SOCKET" --magic "$MAGIC" 2>/dev/null | sed -n 's/.*slot=\([0-9]*\) block=\([0-9]*\).*/\2 \1/p')
    log_tip=$(logged_tip)
    if [ -n "$socket_tip" ] && [ "$socket_tip" = "$log_tip" ]; then agreed=$socket_tip; break; fi
    sleep 5
  done
  echo "socket tip (block slot): ${socket_tip:-?}   logged tip: ${log_tip:-?}"
  [ -n "$agreed" ] || { echo "✗ the socket tip never matched the logged tip" >&2; exit 1; }
  echo "BEAN_TIP_AGREES network=$NET block=${agreed% *} slot=${agreed#* }"

  bad='REFUSING adoption|BANNED —|VERIFY-FAIL|ADOPT-STUCK|DIVERGENCE|monitor divergence|refusal:|QUARANTINED|⛔ REJECT|FATAL \[node-wide\]|stopped on an exception'
  # A public peer that shares none of our recent points (far behind, or on another network) is
  # banned with "no intersection found"; that judges the peer, not our chain. Up to three of them
  # among ~20 ledger peers is normal; many would mean WE are off the chain, so they still fail.
  apart='BANNED — no intersection found'
  hits=$(grep -E "$bad" "$LOG" | grep -cv "$apart" || true)
  apart_hits=$(grep -c "$apart" "$LOG" || true)
  grep -E "$bad" "$LOG" | head -n 20 | cut -c1-240
  [ "$apart_hits" -eq 0 ] || echo "peers with no intersection (not counted below 4): $apart_hits"
  [ "$apart_hits" -lt 4 ] || hits=$((hits + apart_hits))
  done_line=$(grep 'settled catch-up done' "$LOG" | tail -n 1)
  echo "${done_line:-settled catch-up: no summary line (the follower did the whole catch-up)}" | cut -c1-260
  refused=$(echo "$done_line" | grep -oE '(headerRefused|bodyRefused|ledgerRefused|chainLinkViol)=[1-9][0-9]*' || true)
  grep 'stage not run or ended' "$LOG" | head -n 3 | cut -c1-240
  [ "$hits" -eq 0 ] && [ -z "$refused" ] || { echo "✗ $hits refusal/divergence line(s); catch-up counters: ${refused:-0}" >&2; exit 1; }
  echo "BEAN_NO_REFUSALS network=$NET"
)
"""

STOP_MD = r"""
## 8. Stop the node, and the numbers

Stop the node by its pid (SIGTERM, then SIGKILL after 2 minutes), then record what the run took:
disk for the snapshot and the node's state, the heap the node reported, and the wall time.
`summary-$NET.txt` and `node-$NET-tail.log` (the last 3000 log lines) are what CI uploads.
"""

STOP = r"""
( set -uo pipefail
  [ -n "$NODE_PID" ] || { echo "✗ there is no node to stop (it was never started)" >&2; exit 1; }
  if kill -0 "$NODE_PID" 2>/dev/null; then
    kill -TERM "$NODE_PID"
    for _ in $(seq 1 120); do kill -0 "$NODE_PID" 2>/dev/null || break; sleep 1; done
    kill -0 "$NODE_PID" 2>/dev/null && { echo "SIGTERM ignored for 2 min: SIGKILL"; kill -KILL "$NODE_PID"; }
  fi
  tail -n 3000 "$LOG" >"$BEAN_WORK/node-$NET-tail.log"
  heap=$(grep -oE 'heap(_used)?=[0-9]+MiB' "$LOG" | sed 's/heap[_a-z]*=//; s/MiB//' | sort -n | tail -n 1)
  {
    echo "network: $NET (package $VERSION, $PLATFORM)"
    echo "snapshot slot: $SNAPSHOT_SLOT"
    du -sh "$SNAP" | awk '{ print "disk, snapshot: " $1 }'
    du -sh "$DB" | awk '{ print "disk, node state: " $1 }'
    echo "heap: -Xmx$HEAP, highest logged use ${heap:-?} MiB"
    echo "wall time, whole walkthrough from the parameters cell: $(( ($(date +%s) - T0) / 60 )) min"
    grep -E 'settled catch-up done|from snapshot slot' "$LOG" | tail -n 2 | cut -c1-260
  } | tee "$BEAN_WORK/summary-$NET.txt"
  kill -0 "$NODE_PID" 2>/dev/null && exit 1
  echo "BEAN_NODE_STOPPED network=$NET pid=$NODE_PID"
)
"""


def cells():
    common = nbcells.common_cells()
    return (
        [("markdown", "intro", INTRO), ("markdown", "params-md", PARAMS_MD)]
        + common[:2]
        + [("code", "params", PARAMS)]
        + common[2:]
        + [
            ("markdown", "config-md", CONFIG_MD),
            ("code", "config", CONFIG),
            ("markdown", "mithril-md", MITHRIL_MD),
            ("code", "mithril", MITHRIL),
            ("markdown", "boot-md", BOOT_MD),
            ("code", "boot", BOOT),
            ("markdown", "catchup-md", CATCHUP_MD),
            ("code", "catchup", CATCHUP),
            ("markdown", "follow-md", FOLLOW_MD),
            ("code", "follow", FOLLOW),
            ("markdown", "metrics-md", METRICS_MD),
            ("code", "metrics", METRICS_CELL),
            ("markdown", "check-md", CHECK_MD),
            ("code", "check", CHECK),
            ("markdown", "stop-md", STOP_MD),
            ("code", "stop", STOP),
        ]
    )


if __name__ == "__main__":
    nbcells.main(cells)(os.path.join(os.path.dirname(os.path.abspath(__file__)), "mithril-sync.ipynb"))
