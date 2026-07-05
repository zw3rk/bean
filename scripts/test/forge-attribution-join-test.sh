#!/usr/bin/env bash
# forge-attribution-join-test.sh — TDD/golden test for P3.2 (6.4), scripts/forge-attribution-join.sh.
#
# Drives SYNTHETIC forge-diffusion + adoption CSVs whose expected join is HAND-COMPUTED through the
# REAL production script and asserts each attributed row — "synthetic ground truth through the
# production path" (CLAUDE.md), no external oracle. Covers BOTH adoption schemas (decided + ledger),
# the ORPHANED reach split (fork-choice-loss vs diffusion-gap), and a pre-P3.2 diffusion CSV.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo_root/scripts/forge-attribution-join.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# ── synthetic diffusion (only the columns the join reads; the join is header-name based) ──────────
# 10/aaaa: direct-only, reach 2, first ext 50ms      → direct ; ADOPTED
# 11/bbbb: relay-only, reach 0                         → relay  ; ORPHANED (diffusion-gap)
# 12/cccc: 1 direct + 1 relay, reach 1, first ext 90ms → both   ; ORPHANED (fork-choice-loss)
# 13/dddd: no pulls anywhere, reach 0                  → none   ; verdict blank (not yet decided)
diff="$tmp/forge-diffusion-preview.csv"
cat > "$diff" <<'CSV'
block_no,hash,n_pulls,relay_n_pulls,distinct_pulls,first_external_pull_ms
10,aaaa,3,0,2,50.000
11,bbbb,0,2,0,
12,cccc,1,1,1,90.000
13,dddd,0,0,0,
CSV

# ── adoption verdicts, forge-adoption-DECIDED schema (block_no,verdict,slot,our_hash,canonical_hash) ─
decided="$tmp/forge-adoption-decided-preview.csv"
cat > "$decided" <<'CSV'
block_no,verdict,slot,our_hash,canonical_hash
10,ADOPTED,100,aaaa,aaaa
11,ORPHANED,101,bbbb,eeee
12,ORPHANED,102,cccc,ffff
CSV

out="$tmp/forge-attribution-preview.csv"
summary="$(bash "$script" "$diff" "$decided" "$out" 2>&1 >/dev/null)"

cell() { # cell <line> <col>
  awk -F, -v line="$1" -v col="$2" 'NR == line { print $col }' "$out"
}

# header
[ "$(cell 1 1)" = "block_no" ]
[ "$(cell 1 3)" = "verdict" ]
[ "$(cell 1 4)" = "reorg_depth" ]
[ "$(cell 1 5)" = "distinct_external_pulls" ]
[ "$(cell 1 7)" = "dominant_path" ]

# row 10 (aaaa): ADOPTED, reach 2, first ext 50ms, dominant direct
[ "$(cell 2 1)" = "10" ]
[ "$(cell 2 2)" = "aaaa" ]
[ "$(cell 2 3)" = "ADOPTED" ]
[ "$(cell 2 4)" = "" ]            # decided schema has no reorg_depth
[ "$(cell 2 5)" = "2" ]
[ "$(cell 2 6)" = "50.000" ]
[ "$(cell 2 7)" = "direct" ]

# row 11 (bbbb): ORPHANED, reach 0 (diffusion-gap), dominant relay
[ "$(cell 3 3)" = "ORPHANED" ]
[ "$(cell 3 5)" = "0" ]
[ "$(cell 3 6)" = "" ]
[ "$(cell 3 7)" = "relay" ]

# row 12 (cccc): ORPHANED, reach 1 (fork-choice-loss), dominant both
[ "$(cell 4 3)" = "ORPHANED" ]
[ "$(cell 4 5)" = "1" ]
[ "$(cell 4 7)" = "both" ]

# row 13 (dddd): forged, not yet decided ⇒ verdict blank; dominant none
[ "$(cell 5 3)" = "" ]
[ "$(cell 5 7)" = "none" ]

# the stderr summary attributes the orphan split (the headline artifact)
echo "$summary" | grep -q "adopted=1 orphaned=2" || { echo "summary: $summary" >&2; exit 1; }
echo "$summary" | grep -q "1 reached ≥1 external peer" || { echo "summary: $summary" >&2; exit 1; }
echo "$summary" | grep -q "1 no external reach" || { echo "summary: $summary" >&2; exit 1; }
echo "$summary" | grep -q "relay=1 direct=1 both=1 none=1" || { echo "summary: $summary" >&2; exit 1; }

# ── second schema: forge-adoption-LEDGER (adoption_status + reorg_depth) must flow reorg_depth ─────
ledger="$tmp/forge-adoption-ledger-preview.csv"
cat > "$ledger" <<'CSV'
hash,adoption_status,reorg_depth
aaaa,adopted,
bbbb,orphaned,5
cccc,orphaned,3
CSV
out2="$tmp/forge-attribution-ledger.csv"
bash "$script" "$diff" "$ledger" "$out2" >/dev/null 2>&1
lcell() { awk -F, -v line="$1" -v col="$2" 'NR == line { print $col }' "$out2"; }
[ "$(lcell 2 3)" = "ADOPTED" ]     # adoption_status "adopted" upper-cased
[ "$(lcell 3 3)" = "ORPHANED" ]
[ "$(lcell 3 4)" = "5" ]           # reorg_depth flows from the ledger schema
[ "$(lcell 4 4)" = "3" ]

# ── pre-P3.2 diffusion CSV (no distinct_pulls / first_external_pull_ms) degrades, does not error ───
prea="$tmp/forge-diffusion-prea.csv"
cat > "$prea" <<'CSV'
block_no,hash,n_pulls,relay_n_pulls
10,aaaa,3,0
11,bbbb,0,2
CSV
out3="$tmp/forge-attribution-prea.csv"
bash "$script" "$prea" "$decided" "$out3" >/dev/null 2>&1
pcell() { awk -F, -v line="$1" -v col="$2" 'NR == line { print $col }' "$out3"; }
[ "$(pcell 2 5)" = "" ]            # distinct_external_pulls blank (column absent upstream)
[ "$(pcell 2 6)" = "" ]           # first_external_pull_ms blank
[ "$(pcell 2 7)" = "direct" ]     # dominant_path still computed from n_pulls/relay_n_pulls
[ "$(pcell 3 7)" = "relay" ]

# ── missing adoption file ⇒ verdict/reorg blank, still one row per forge, exit 0 ──────────────────
out4="$tmp/forge-attribution-noadopt.csv"
bash "$script" "$diff" "$tmp/does-not-exist.csv" "$out4" >/dev/null 2>&1
ncell() { awk -F, -v line="$1" -v col="$2" 'NR == line { print $col }' "$out4"; }
[ "$(ncell 2 3)" = "" ]           # no adoption source ⇒ verdict blank
[ "$(ncell 2 7)" = "direct" ]     # reach/path still attributed from diffusion alone
rows="$(wc -l < "$out4" | tr -d ' ')"
[ "$rows" = "5" ] || { echo "expected header + 4 forges, got $rows" >&2; exit 1; }

echo "forge-attribution-join-test: ALL CHECKS PASSED"
