#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

led="$tmp/led-slot-outcomes-preview.csv"
outcomes="$tmp/forge-outcomes-preview.csv"
ledger="$tmp/forge-adoption-ledger-preview.csv"

cat > "$led" <<'CSV'
ts_iso,network,slot,pool,reason,eligible_led,forged,block_no,hash
2026-07-04T00:00:00Z,preview,100,poolaaaaaaaaaaaa,forged,true,true,10,aaaaaaaa
2026-07-04T00:00:01Z,preview,101,poolaaaaaaaaaaaa,forged,true,true,11,bbbbbbbb
2026-07-04T00:00:02Z,preview,102,poolaaaaaaaaaaaa,forged,true,true,11,cccccccc
2026-07-04T00:00:03Z,preview,103,poolaaaaaaaaaaaa,forge_veto,true,false,,
2026-07-04T00:00:04Z,preview,104,poolaaaaaaaaaaaa,forged,true,true,12,dddddddd
2026-07-04T00:00:05Z,preview,105,poolaaaaaaaaaaaa,not_led,false,false,,
CSV

cat > "$outcomes" <<'CSV'
block,hash,outcome,slot_gap,loss_kind
10,aaaaaaaa,landed,,landed
11,bbbbbbbb,slot_battle,0,vrf
11,cccccccc,landed,,landed
CSV

bash "$repo_root/scripts/forge-adoption-ledger.sh" "$led" "$outcomes" "$ledger" >/dev/null

rows="$(wc -l < "$ledger" | tr -d ' ')"
[ "$rows" = "6" ] || {
  echo "expected 6 ledger lines (header + 5 KPI rows), got $rows" >&2
  exit 1
}

field() {
  local line="$1"
  local col="$2"
  awk -F, -v line="$line" -v col="$col" 'NR == line { print $col }' "$ledger"
}

# Positive: landed forged led slot increments the numerator.
[ "$(field 2 10)" = "external" ]
[ "$(field 2 11)" = "adopted" ]
[ "$(field 2 12)" = "true" ]
[ "$(field 2 13)" = "" ]

# Negative/regression: duplicate block_no joins by hash, so the bbbbbbbb loser and cccccccc winner
# do not collapse into the same outcome.
[ "$(field 3 9)" = "bbbbbbbb" ]
[ "$(field 3 11)" = "orphaned" ]
[ "$(field 3 13)" = "vrf" ]
[ "$(field 3 16)" = "0" ]
[ "$(field 3 17)" = "vrf" ]
[ "$(field 4 9)" = "cccccccc" ]
[ "$(field 4 11)" = "adopted" ]
[ "$(field 4 12)" = "true" ]

# Positive: an eligible led slot that did not forge stays in the denominator with a skip reason.
[ "$(field 5 6)" = "forge_veto" ]
[ "$(field 5 10)" = "producer" ]
[ "$(field 5 11)" = "not_forged" ]
[ "$(field 5 12)" = "false" ]
[ "$(field 5 13)" = "forge_veto" ]

# Negative: missing external fate is surfaced as unknown, not adopted.
[ "$(field 6 9)" = "dddddddd" ]
[ "$(field 6 11)" = "unknown_external" ]
[ "$(field 6 12)" = "" ]

echo "forge-adoption-ledger-test: PASS"
