#!/usr/bin/env bash
# forge-attribution-join.sh — P3.2 (6.4): the forge-outcome attribution join.
#
# Joins forge-diffusion-<net>.csv (reach: distinct_pulls + first_external_pull_ms from P3.2 6.1, plus
# n_pulls / relay_n_pulls for the dominant path) with the per-forge adoption verdict CSV — either the
# node's own forge-adoption-decided-<net>.csv (columns block_no,verdict,slot,our_hash,canonical_hash)
# OR forge-adoption-ledger-<net>.csv (adoption_status + reorg_depth) — by block HASH, emitting ONE
# attributed row per forge:
#
#     block_no,hash,verdict,reorg_depth,distinct_external_pulls,first_external_pull_ms,dominant_path
#
# This turns "was this orphan a fork-choice loss or a diffusion failure?" from a manual multi-CSV
# cross-reference into one row: an ORPHANED block with distinct_external_pulls>0 diffused to real
# external peers and lost fork-choice; an ORPHANED block with 0 external reach never diffused. It is
# the highest-value tracing artifact of P3.2 — see
# lode/plan/forge-adoption-diffusion-improvement-plan.md §P3.2 (6.4).
#
# Usage: scripts/forge-attribution-join.sh [forge-diffusion.csv] [adoption.csv] [out.csv]
#   Defaults: adoption = forge-diffusion path with forge-diffusion→forge-adoption-decided;
#             out      = forge-diffusion path with forge-diffusion→forge-attribution.
set -euo pipefail

diffusion="${1:-forge-diffusion.csv}"
adoption="${2:-${diffusion/forge-diffusion/forge-adoption-decided}}"
out="${3:-${diffusion/forge-diffusion/forge-attribution}}"

[ -f "$diffusion" ] || {
  echo "forge-attribution-join: no such diffusion file: $diffusion" >&2
  exit 2
}

adoption_arg=""
if [ -f "$adoption" ]; then
  adoption_arg="$adoption"
else
  echo "forge-attribution-join: no adoption file: $adoption (verdict + reorg_depth left blank)" >&2
fi

tmp=$(mktemp "${out}.tmp.XXXXXX")
trap 'rm -f "$tmp"' EXIT

awk -v adoption="$adoption_arg" '
# field by header name from a split()-ed adoption row.
function afield(cols, hdr, name,   i) { i = hdr[name]; return (i ? cols[i] : "") }
# field by header name from the CURRENT diffusion record ($1..$NF).
function dval(name) { return (name in dh) ? $(dh[name]) : "" }
BEGIN {
  FS = OFS = ","
  print "block_no,hash,verdict,reorg_depth,distinct_external_pulls,first_external_pull_ms," \
        "dominant_path"
  # Index the adoption verdicts by block hash, tolerant of BOTH schemas: forge-adoption-decided
  # (hash column our_hash, verdict column verdict, no reorg_depth) and forge-adoption-ledger
  # (hash column hash, verdict column adoption_status = adopted/orphaned, reorg_depth present).
  if (adoption != "") {
    while ((getline line < adoption) > 0) {
      n = split(line, c, FS)
      if (!ahdr_seen) {
        for (i = 1; i <= n; i++) ah[c[i]] = i
        ahdr_seen = 1
        continue
      }
      key = afield(c, ah, "hash")
      if (key == "") key = afield(c, ah, "our_hash")
      v = afield(c, ah, "verdict")
      if (v == "") v = toupper(afield(c, ah, "adoption_status"))   # adopted→ADOPTED, orphaned→ORPHANED
      rd = afield(c, ah, "reorg_depth")
      if (key != "") { verdict_by_hash[key] = v; reorg_by_hash[key] = rd }
    }
  }
}
NR == 1 { for (i = 1; i <= NF; i++) dh[$i] = i; next }   # capture the diffusion header
{
  bno = dval("block_no")
  hash = dval("hash")
  dxp = dval("distinct_pulls")            # P3.2 (6.1): distinct EXTERNAL peers = network reach
  fxp = dval("first_external_pull_ms")
  npd = dval("n_pulls") + 0               # direct-peer pulls
  npr = dval("relay_n_pulls") + 0         # relay-egress pulls
  # DiffusionPath dominant-path attribution.
  if (npd == 0 && npr == 0)      dom = "none"
  else if (npr == 0)             dom = "direct"
  else if (npd == 0)             dom = "relay"
  else if (npr > npd)            dom = "relay"
  else if (npd > npr)            dom = "direct"
  else                          dom = "both"
  v = (hash in verdict_by_hash) ? verdict_by_hash[hash] : ""
  rd = (hash in reorg_by_hash) ? reorg_by_hash[hash] : ""
  print bno, hash, v, rd, dxp, fxp, dom

  total++
  dompath[dom]++
  if (v == "ADOPTED") adopted++
  else if (v == "ORPHANED") {
    orphaned++
    if (dxp + 0 > 0) orphan_reached++    # diffused to ≥1 real external peer → fork-choice-loss class
    else orphan_noreach++                # never reached a real external peer → diffusion-gap class
  }
}
END {
  printf "forge-attribution-join: %d forge(s) → adopted=%d orphaned=%d", \
    total + 0, adopted + 0, orphaned + 0 > "/dev/stderr"
  if (orphaned + 0 > 0) {
    printf " (of orphaned: %d reached ≥1 external peer [fork-choice-loss], %d no external reach" \
           " [diffusion-gap])", orphan_reached + 0, orphan_noreach + 0 > "/dev/stderr"
  }
  printf " | paths: relay=%d direct=%d both=%d none=%d\n", \
    dompath["relay"] + 0, dompath["direct"] + 0, dompath["both"] + 0, dompath["none"] + 0 \
    > "/dev/stderr"
}
' "$diffusion" > "$tmp"

mv "$tmp" "$out"
echo "forge-attribution-join: → $out" >&2
