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
3. `cardano-bean mithril-download`: the latest certified Mithril snapshot (ledger state only),
   verified against Mithril's certificate chain;
4. boot the node from it; it verifies the snapshot again at start;
5. catch up to the network tip through the settled catch-up stage, over outbound TCP only;
6. follow the chain: adopt new blocks with full validation;
7. check the tip over the node's N2C socket against the log, and that nothing was refused;
8. stop the node.

Choose the network with `BEAN_NETWORK` (default `preprod`). The steps and the marker lines are the
same on every network.

| Network | Ancillary archive (download / unpacked)¹ | Heap (`-Xmx`)² | Disk | Wall time |
|---|---|---|---|---|
| preview | 267 MB / 710 MB | 4 GB | measured by the run (step 9) | measured by the run (step 9) |
| preprod | 460 MB / 1.08 GB | 5 GB | measured by the run (step 9) | measured by the run (step 9) |
| mainnet | 1.41 GB / 2.62 GB | 24 GB | measured by the run (step 9) | measured by the run (step 9) |

¹ From the Mithril aggregators' latest `cardano-database` artifacts on 2026-11-17 (preview epoch
1484, preprod epoch 326, mainnet epoch 668). ² The heaps the production nodes run with
([docs/networks.md](../../docs/networks.md#memory)). Mainnet does not fit a standard 8 GB GitHub
runner, so CI runs preprod by default and mainnet only on a larger runner you name.

Knobs (environment variables): `BEAN_NETWORK`, `BEAN_HEAP`, `BEAN_FOLLOW_BLOCKS` (default 20),
`BEAN_TIP_WINDOW_SECONDS` (default 300), `BEAN_CATCHUP_MINUTES` (default 180),
`BEAN_FOLLOW_MINUTES` (default 45), plus `BEAN_PACKAGE` / `BEAN_RELEASE_TAG` and `BEAN_WORK` as in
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
FOLLOW_MINUTES=${BEAN_FOLLOW_MINUTES:-45}
case "$NET" in
  mainnet)
    MAGIC=764824073; HEAP=${BEAN_HEAP:-24g}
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
CFG=$BEAN_WORK/config/$NET
SNAP=$BEAN_WORK/snapshots/$NET
DB=$BEAN_WORK/db/$NET
SOCKET=$DB/node.socket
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
    --metrics-port 12798 >"$LOG" 2>&1 &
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
"""

CATCHUP = r"""
( set -uo pipefail
  [ -f "$BEAN_WORK/stage-boot-$NET" ] || { echo "✗ the node did not boot from a verified snapshot (step 4)" >&2; exit 1; }
  deadline=$(( $(date +%s) + CATCHUP_MINUTES * 60 ))
  last_print=0
  while :; do
    kill -0 "$NODE_PID" 2>/dev/null || { tail -n 80 "$LOG"; echo "✗ the node exited while catching up" >&2; exit 1; }
    tip=$(cardano-bean query-tip --socket "$SOCKET" --magic "$MAGIC" 2>/dev/null || true)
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
    if [ $(( now - last_print )) -ge 120 ]; then
      echo "$(date -u +%H:%M:%S) tip: ${tip:-<socket not answering yet>}  behind: ${lag:-?} s"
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
"""

FOLLOW = r"""
( set -uo pipefail
  block_of() { cardano-bean query-tip --socket "$SOCKET" --magic "$MAGIC" 2>/dev/null | sed -n 's/.*block=\([0-9]*\).*/\1/p'; }
  [ -f "$BEAN_WORK/stage-tip-$NET" ] || { echo "✗ the node never reached the tip (step 5); not following" >&2; exit 1; }
  start=$(date +%s)
  b0=$(block_of)
  [ -n "$b0" ] || { echo "✗ no tip over the socket" >&2; exit 1; }
  target=$(( b0 + FOLLOW_BLOCKS ))
  echo "following from block $b0 to block $target"
  deadline=$(( start + FOLLOW_MINUTES * 60 ))
  last=$b0
  while :; do
    kill -0 "$NODE_PID" 2>/dev/null || { tail -n 80 "$LOG"; echo "✗ the node exited while following" >&2; exit 1; }
    b=$(block_of)
    if [ -n "$b" ] && [ "$b" != "$last" ]; then echo "$(date -u +%H:%M:%S) block $b"; last=$b; fi
    if [ -n "$b" ] && [ "$b" -ge "$target" ]; then
      echo "BEAN_FOLLOWED network=$NET blocks=$(( b - b0 )) from=$b0 to=$b seconds=$(( $(date +%s) - start ))"
      break
    fi
    [ "$(date +%s)" -lt "$deadline" ] || { echo "✗ only $(( ${b:-$b0} - b0 )) new blocks in ${FOLLOW_MINUTES} min" >&2; exit 1; }
    sleep 10
  done
)
"""

CHECK_MD = r"""
## 7. Check the result

* The tip over the N2C socket must equal the last tip the node logged (block and slot).
* The log must hold no refused block, no ban, no failed verification and no divergence. The
  settled catch-up stage's own summary must count zero refusals.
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
  hits=$(grep -cE "$bad" "$LOG" || true)
  grep -E "$bad" "$LOG" | head -n 20 | cut -c1-240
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
  heap=$(grep -oE 'heap=[0-9]+MiB' "$LOG" | sed 's/heap=//; s/MiB//' | sort -n | tail -n 1)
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
            ("markdown", "check-md", CHECK_MD),
            ("code", "check", CHECK),
            ("markdown", "stop-md", STOP_MD),
            ("code", "stop", STOP),
        ]
    )


if __name__ == "__main__":
    nbcells.main(cells)(os.path.join(os.path.dirname(os.path.abspath(__file__)), "mithril-sync.ipynb"))
