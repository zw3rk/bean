#!/usr/bin/env bash
# Watch the BEAN pools' stake activate. Stake delegated now counts for leader election only after it
# propagates through the snapshot cycle: it lands in the MARK snapshot, becomes SET at the next epoch
# boundary, then GO (the active stake leader election uses) at the boundary after — ~2 epochs. This
# prints each pool's mark/set/go stake; once GO is non-zero a pool can lead slots, and bean's
# --producer will forge for it.
#
#   SOCK=/tmp/oracle.socket scripts/preview-pools/pool-stake.sh
set -uo pipefail
CLI="${CLI:-/tmp/cardano-tools/cardano-cli}"
SOCK="${SOCK:-/tmp/oracle.socket}"
MAGIC="${MAGIC:-2}"
WALLET_MAIN="${WALLET_MAIN:-/Users/angerman/Projects/iohk/cardano-bean/wallet/preview}"
POOLS_DIR="${POOLS_DIR:-wallet/preview-pools}"

printf '%-7s %-56s %14s %14s %14s\n' POOL "POOL-ID" MARK SET GO
for n in 1 2 3 4 5 6 7 8 9 10; do
  if [ "$n" = "1" ]; then PID=$(cat "$WALLET_MAIN/pool.id" 2>/dev/null); else PID=$(cat "$POOLS_DIR/BEAN$n/pool.id" 2>/dev/null); fi
  [ -n "$PID" ] || continue
  snap=$($CLI query stake-snapshot --stake-pool-id "$PID" --testnet-magic "$MAGIC" --socket-path "$SOCK" 2>/dev/null)
  # per-pool query: the pool's stake (if any) is the single entry under .pools; empty ⇒ 0.
  m=$(jq -r '(.pools | to_entries[0].value.stakeMark) // 0' <<<"$snap" 2>/dev/null)
  s=$(jq -r '(.pools | to_entries[0].value.stakeSet)  // 0' <<<"$snap" 2>/dev/null)
  g=$(jq -r '(.pools | to_entries[0].value.stakeGo)   // 0' <<<"$snap" 2>/dev/null)
  printf '%-7s %-56s %14s %14s %14s\n' "BEAN$n" "$PID" "${m:-0}" "${s:-0}" "${g:-0}"
done
echo
echo "MARK = delegated, awaiting boundary · SET = next epoch · GO = active for leadership (forge-able)."
