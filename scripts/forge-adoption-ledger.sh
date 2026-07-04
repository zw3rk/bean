#!/usr/bin/env bash
# forge-adoption-ledger.sh — join led-slot outcomes with external forge fate.
#
# The live producer writes forge-adoption-ledger-<net>.csv from its local follow verdicts. This helper
# builds the same schema offline from led-slot-outcomes-<net>.csv plus forge-outcomes-<net>.csv
# (produced by forge-outcomes.sh / Koios), so reports can compute adopted / eligible led slots with
# skip reasons from an external canonical-chain source.
#
# Usage: scripts/forge-adoption-ledger.sh [led-slot-outcomes.csv] [forge-outcomes.csv] [out.csv]
set -euo pipefail

led="${1:-led-slot-outcomes.csv}"
outcomes="${2:-${led/led-slot-outcomes/forge-outcomes}}"
out="${3:-${led/led-slot-outcomes/forge-adoption-ledger}}"

[ -f "$led" ] || {
  echo "forge-adoption-ledger: no such led-slot file: $led" >&2
  exit 2
}

outcome_arg=""
if [ -f "$outcomes" ]; then
  outcome_arg="$outcomes"
else
  echo "forge-adoption-ledger: no forge-outcomes file: $outcomes (forged rows become unknown_external)" >&2
fi

tmp=$(mktemp "${out}.tmp.XXXXXX")
trap 'rm -f "$tmp"' EXIT

awk -v outcomes="$outcome_arg" '
BEGIN {
  FS = OFS = ","
  print "ts_iso,network,slot,pool,eligible_led,outcome_reason,forged,block_no,hash," \
        "verdict_source,adoption_status,adopted,skip_reason,latency_slots,reorg_depth," \
        "slot_gap,loss_kind"
  if (outcomes != "") {
    while ((getline line < outcomes) > 0) {
      n = split(line, c, FS)
      if (!outcome_header_seen) {
        for (i = 1; i <= n; i++) {
          oh[c[i]] = i
        }
        outcome_header_seen = 1
        continue
      }
      block = field(c, oh, "block")
      hash = field(c, oh, "hash")
      outcome = field(c, oh, "outcome")
      slot_gap = field(c, oh, "slot_gap")
      loss_kind = field(c, oh, "loss_kind")
      payload = outcome SUBSEP slot_gap SUBSEP loss_kind
      if (hash != "") {
        outcome_by_hash[hash] = payload
      }
      if (block != "") {
        outcome_by_block[block] = payload
      }
    }
    close(outcomes)
  }
}

FNR == 1 {
  for (i = 1; i <= NF; i++) {
    lh[$i] = i
  }
  next
}

{
  ts = lcol("ts_iso")
  network = lcol("network")
  slot = lcol("slot")
  pool = lcol("pool")
  reason = lcol("reason")
  eligible = lcol("eligible_led")
  forged = lcol("forged")
  block_no = lcol("block_no")
  hash = lcol("hash")

  if (eligible != "true" && reason == "not_led") {
    next
  }

  source = "producer"
  status = eligible == "" ? "unknown_eligibility" : "not_forged"
  adopted = eligible == "" ? "" : "false"
  skip_reason = reason
  slot_gap = ""
  loss_kind = ""

  if (forged == "true") {
    source = "external"
    payload = ""
    if (hash != "" && (hash in outcome_by_hash)) {
      payload = outcome_by_hash[hash]
    } else if (block_no != "" && (block_no in outcome_by_block)) {
      payload = outcome_by_block[block_no]
    }
    if (payload == "") {
      status = "unknown_external"
      adopted = ""
      skip_reason = ""
    } else {
      split(payload, p, SUBSEP)
      outcome = p[1]
      slot_gap = p[2]
      loss_kind = p[3]
      if (outcome == "landed") {
        status = "adopted"
        adopted = "true"
        skip_reason = ""
      } else if (outcome == "unknown" || outcome == "") {
        status = "unknown_external"
        adopted = ""
        skip_reason = ""
      } else {
        status = "orphaned"
        adopted = "false"
        skip_reason = loss_kind != "" ? loss_kind : outcome
      }
    }
  }

  print ts, network, slot, pool, eligible, reason, forged, block_no, hash, source, status, \
        adopted, skip_reason, "", "", slot_gap, loss_kind
}

function field(row, header, name) {
  return (name in header) ? row[header[name]] : ""
}

function lcol(name) {
  return (name in lh) ? $(lh[name]) : ""
}
' "$led" > "$tmp"

mv "$tmp" "$out"
trap - EXIT

printf 'forge-adoption-ledger: wrote %s\n' "$out" >&2
