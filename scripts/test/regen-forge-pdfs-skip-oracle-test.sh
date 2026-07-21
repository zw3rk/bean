#!/usr/bin/env bash
# regen-forge-pdfs-skip-oracle-test.sh — offline test for FT3 (#166).
#
# Locks in the SKIP_ORACLE / WINRATE=0 fast path in scripts/regen-forge-pdfs.sh: with the knob set the
# regen renders the marker + stage-timing PDFs (per-net AND the combined aggregate) from the cached
# CSVs WITHOUT the slow on-chain oracle sweep (A4/#152's gradle win-rate generator + the forge-outcomes
# Koios fate step); the default path still runs the oracle. Fully offline — stub tools (scp/nix/make)
# are injected via FORGE_PATH_PREPEND, so no darwin-2, nix, or gradle is required.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo_root/scripts/regen-forge-pdfs.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

log="$tmp/calls.log"
stub="$tmp/bin"
mkdir -p "$stub"

# scp: the STAGING dir is pre-seeded below, so the "darwin-2" fetch is a no-op success.
cat >"$stub/scp" <<EOF
#!/usr/bin/env bash
echo "scp \$*" >>"$log"
exit 0
EOF
# nix: the oracle steps call it (nix develop -c forge-outcomes.sh / gradle forgeAdoptionAuthoritative),
# AND (#4/#99) the relay-diffusion overlay fetch calls it to reach flyctl. So a bare "nix" in the log
# no longer means "the oracle ran" — the ORACLE is detected by its OWN command (forge-outcomes /
# forgeAdoptionAuthoritative), which the relay-overlay fetch never invokes.
cat >"$stub/nix" <<EOF
#!/usr/bin/env bash
echo "nix \$*" >>"$log"
exit 0
EOF
# make: the render seam. Log the target + args, then "produce" the OUT= PDF so the regen counts it.
cat >"$stub/make" <<EOF
#!/usr/bin/env bash
echo "make \$*" >>"$log"
for a in "\$@"; do case "\$a" in OUT=*) : >"\${a#OUT=}" ;; esac; done
exit 0
EOF
chmod +x "$stub"/scp "$stub"/nix "$stub"/make

# Pre-seed STAGING with a minimal forge-metrics + a forge-restarts carrying the deploy marker for each
# net, so the change-detection fires and the render is exercised without any real fetch.
csvd="$tmp/csv"
stg="$csvd/staging"
outdir="$tmp/out"
mkdir -p "$stg" "$outdir"
for net in preview preprod leios; do
  cat >"$stg/forge-metrics-$net.csv" <<CSV
ts_iso,slot,block_no,pool,total_ms,wake_ms,work_ms,sigma_ms,vrf_ms,kes_ms,enc_ms,append_ms,residual_ms,hash
2026-07-06T00:40:00Z,100,10,pool,6,1,5,0.02,0.05,1,0.1,0.05,0.5,aaaaaaaa
CSV
  cat >"$stg/forge-restarts-$net.csv" <<CSV
ts_utc,network,commit
2026-07-06T00:33:52Z,$net,9f9f57d74
CSV
done

# Invoke the real regen with the stub tools + temp cache/out dirs. IN_NIX_SHELL is cleared because the
# regen refuses to run nested in a dev shell (and this test itself runs under `nix develop`).
run_regen() {
  env -u IN_NIX_SHELL \
    FORGE_PATH_PREPEND="$stub" FORGE_CSV_DIR="$csvd" FORGE_PDF_OUT="$outdir" \
    FORGE_PRODUCER_HOST="unused.invalid" "$@" \
    bash "$script"
}

fail() { echo "regen-forge-pdfs-skip-oracle-test: FAIL — $1" >&2; exit 1; }

# ── Case 1: SKIP_ORACLE=1 — render happens, oracle does NOT ────────────────────
: >"$log"
rm -f "$outdir"/*.pdf
run_regen SKIP_ORACLE=1 FORCE=1 >"$tmp/run1.out" 2>&1 || fail "SKIP_ORACLE run exited non-zero"
grep -qE '^nix .*(forge-outcomes|forgeAdoptionAuthoritative)' "$log" && fail "SKIP_ORACLE=1 still invoked the oracle sweep"
grep -q 'make forge-graph ' "$log" || fail "SKIP_ORACLE=1 did not render the per-net PDFs"
grep -q 'forge-graph-aggregate' "$log" || fail "SKIP_ORACLE=1 did not render the aggregate PDF"
# The stub `make` writes empty placeholder PDFs, so assert existence (-f), not non-empty (-s).
for net in preview preprod leios; do
  [ -f "$outdir/bean-$net-forges.pdf" ] || fail "missing rendered PDF for $net under SKIP_ORACLE=1"
done
[ -f "$outdir/bean-forge-aggregate.pdf" ] || fail "missing rendered aggregate PDF under SKIP_ORACLE=1"

# ── Case 2: WINRATE=0 is an alias for SKIP_ORACLE ─────────────────────────────
: >"$log"
rm -f "$outdir"/*.pdf
run_regen WINRATE=0 FORCE=1 >"$tmp/run2.out" 2>&1 || fail "WINRATE=0 run exited non-zero"
grep -qE '^nix .*(forge-outcomes|forgeAdoptionAuthoritative)' "$log" && fail "WINRATE=0 still invoked the oracle sweep"
grep -q 'make forge-graph ' "$log" || fail "WINRATE=0 did not render the per-net PDFs"

# ── Case 3: default path DOES run the oracle win-rate generator ───────────────
: >"$log"
rm -f "$outdir"/*.pdf
run_regen FORCE=1 >"$tmp/run3.out" 2>&1 || fail "default run exited non-zero"
grep -qE '^nix .*(forge-outcomes|forgeAdoptionAuthoritative)' "$log" || fail "default path did not invoke the oracle sweep"
grep -q 'forgeAdoptionAuthoritative' "$log" || fail "default path did not run the authoritative win-rate generator"
grep -q 'make forge-graph ' "$log" || fail "default path did not render the PDFs"

echo "regen-forge-pdfs-skip-oracle-test: PASS"
