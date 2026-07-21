#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# regen-forge-pdfs-relay-overlay-test.sh — offline test for the #99/#174 relay fan-out diffusion
# overlay wiring in scripts/regen-forge-pdfs.sh (fetch_relay_diffusion_overlay /
# relay_overlay_machines). Companion to scripts/test/relay-diffusion-merge-test.sh, which already
# golden-tests the merge ARITHMETIC in isolation — this test instead exercises the SHELL GLUE: machine
# discovery via a stubbed `fly machines list --json`, per-machine `fly ssh console` fetch, and handing
# the results to the REAL scripts/relay-diffusion-merge.py (run un-stubbed, exactly as production
# does), asserting the merged file lands at reports/forge-csv/relay-diffusion-<net>.csv.
#
# Only `nix`/`scp`/`make` are stubbed (same technique as regen-forge-pdfs-skip-oracle-test.sh);
# `jq` and `python3` are the REAL system binaries — both are on this repo's bare launchd PATH (see
# regen-forge-pdfs.sh's exported PATH), so this stays a faithful shell-level test, not a mock of the
# actual JSON/CSV parsing.
#
# Run directly:  bash scripts/test/regen-forge-pdfs-relay-overlay-test.sh
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo_root/scripts/regen-forge-pdfs.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

fail() { echo "regen-forge-pdfs-relay-overlay-test: FAIL — $1" >&2; exit 1; }

log="$tmp/calls.log"
stub="$tmp/bin"
fix="$tmp/fixtures"
mkdir -p "$stub" "$fix"

# scp: the STAGING dir is pre-seeded below, so the darwin-2 fetch is a no-op success (as in the
# skip-oracle test — this test isn't exercising the producer-CSV fetch, only the relay overlay).
cat >"$stub/scp" <<EOF
#!/usr/bin/env bash
echo "scp \$*" >>"$log"
exit 0
EOF

# make: the render seam — log the target + "produce" the OUT= PDF so the regen counts a successful
# render (same convention as regen-forge-pdfs-skip-oracle-test.sh).
cat >"$stub/make" <<EOF
#!/usr/bin/env bash
echo "make \$*" >>"$log"
for a in "\$@"; do case "\$a" in OUT=*) : >"\${a#OUT=}" ;; esac; done
exit 0
EOF

# nix: stands in for BOTH `nix develop -c ...` (the oracle steps we force-skip via SKIP_ORACLE=1) AND
# the `.#sentry-fly -c fly ...` wrapper the relay overlay uses. Dispatches on the trailing `fly`
# subcommand so ONE stub can answer both "machines list" (returns fixtures/machines.json) and
# "ssh console" (cats fixtures/machine-<id>-<net>.csv, mirroring what that machine would emit for
# `cat /data/relay-diffusion-<net>.csv`). Any other invocation (the oracle path, when exercised) is a
# silent no-op success, same as the skip-oracle test's stub.
cat >"$stub/nix" <<EOF
#!/usr/bin/env bash
echo "nix \$*" >>"$log"
argv=("\$@")
case "\$*" in
  *"fly machines list"*)
    cat "$fix/machines.json" 2>/dev/null
    ;;
  *"fly ssh console"*)
    m=""
    for ((i = 0; i < \${#argv[@]}; i++)); do
      [ "\${argv[i]}" = "--machine" ] && m="\${argv[i+1]}"
    done
    last=\$(( \${#argv[@]} - 1 ))
    cstr="\${argv[last]}"                                    # the -C "cat /data/relay-diffusion-<net>.csv" string
    net="\$(printf '%s' "\$cstr" | sed -n 's#.*relay-diffusion-\([a-zA-Z0-9]*\)\.csv.*#\1#p')"
    f="$fix/machine-\${m}-\${net}.csv"
    # Emit the sentry-fly nix-shell banner FIRST on stdout (as the real \`.#sentry-fly -c\` wrapper
    # does), so this test exercises the header-anchored banner strip the fetch must apply — without it
    # the banner lands as the CSV's first line and the merge misparses every column (header-only out).
    [ -f "\$f" ] && { echo "sentry-fly  ·  flyctl fly vX.Y (stub banner)"; cat "\$f"; }
    ;;
esac
exit 0
EOF
chmod +x "$stub"/scp "$stub"/make "$stub"/nix

csvd="$tmp/csv"
stg="$csvd/staging"
outdir="$tmp/out"
mkdir -p "$stg" "$outdir"
for net in preview preprod leios; do
  cat >"$stg/forge-metrics-$net.csv" <<CSV
ts_iso,slot,block_no,pool,total_ms,wake_ms,work_ms,sigma_ms,vrf_ms,kes_ms,enc_ms,append_ms,residual_ms,hash
2026-07-15T00:40:00Z,100,10,pool,6,1,5,0.02,0.05,1,0.1,0.05,0.5,aaaaaaaa
CSV
done

run_regen() {
  env -u IN_NIX_SHELL \
    FORGE_PATH_PREPEND="$stub" FORGE_CSV_DIR="$csvd" FORGE_PDF_OUT="$outdir" \
    FORGE_PRODUCER_HOST="unused.invalid" SKIP_ORACLE=1 "$@" \
    bash "$script"
}

# ── Case 1: RELAY_OVERLAY=0 — the toggle fully disables the feature ────────────────────────────────
: >"$log"
run_regen RELAY_OVERLAY=0 FORCE=1 >"$tmp/run1.out" 2>&1 || fail "RELAY_OVERLAY=0 run exited non-zero"
grep -qi "relay-diffusion overlay" "$tmp/run1.out" "$log" 2>/dev/null && fail "RELAY_OVERLAY=0 still attempted the relay overlay"
grep -q "fly machines list" "$log" && fail "RELAY_OVERLAY=0 still called fly machines list"
[ -f "$csvd/relay-diffusion-preview.csv" ] && fail "RELAY_OVERLAY=0 wrote a relay-diffusion CSV anyway"

# ── Case 2: RELAY_OVERLAY=1 (default) but NO machines discovered (empty fixtures) — must degrade to a
# warning, and the per-net render must still succeed (fail-open: the overlay is decoration, never a
# render dependency) ─────────────────────────────────────────────────────────────────────────────
: >"$log"; rm -f "$csvd"/relay-diffusion-*.csv "$outdir"/*.pdf
printf '[]' >"$fix/machines.json"   # `fly machines list --json` with zero machines
run_regen FORCE=1 >"$tmp/run2.out" 2>&1 || fail "RELAY_OVERLAY=1/no-machines run exited non-zero"
grep -q "no bean-relays machines discovered" "$tmp/run2.out" \
  || fail "no warning printed when zero machines were discovered"
[ -f "$outdir/bean-preview-forges.pdf" ] || fail "preview PDF still failed to render despite the overlay being decoration-only"
[ -f "$csvd/relay-diffusion-preview.csv" ] && fail "a relay-diffusion CSV appeared despite zero machines"

# ── Case 3: RELAY_OVERLAY=1, ONE machine answers with a real per-machine CSV — the merged file must
# land at $CSVD/relay-diffusion-preview.csv (produced by the REAL relay-diffusion-merge.py, not a
# stub) and carry the block hash through. This is a WIRING check (does the glue call the merge script
# correctly, over the correctly-discovered per-machine files) — the merge ARITHMETIC itself is already
# golden-tested in scripts/test/relay-diffusion-merge-test.sh, so a light content check suffices here.
: >"$log"; rm -f "$csvd"/relay-diffusion-*.csv "$outdir"/*.pdf
cat >"$fix/machines.json" <<'JSON'
[{"id":"m1","state":"started","config":{"metadata":{"fly_process_group":"relays"}}}]
JSON
cat >"$fix/machine-m1-preview.csv" <<'CSV'
first_seen_iso,slot,hash,announce_ms,ext_announces,int_announces,n_pulls,ext_pulls,int_pulls,first_pull_ms,first_pull_class,first_pull_peer,ext_first_pull_ms,int_first_pull_ms,ext_announce_ms,int_announce_ms
2026-07-15T00:40:00.000000Z,100,aaaaaaaa,5.000,1,1,1,1,0,50.000,ext,peer1,50.000,,10.000,
CSV
# preprod/leios: zero machines answer (no fixture file for those nets) — must not affect preview.
run_regen FORCE=1 >"$tmp/run3.out" 2>&1 || fail "RELAY_OVERLAY=1/one-machine run exited non-zero"
[ -s "$csvd/relay-diffusion-preview.csv" ] || fail "no merged relay-diffusion-preview.csv was written"
grep -q "^2026-07-15T00:40:00.000000Z,100,aaaaaaaa," "$csvd/relay-diffusion-preview.csv" \
  || fail "merged relay-diffusion-preview.csv is missing the expected block row:
$(cat "$csvd/relay-diffusion-preview.csv")"
[ -f "$csvd/relay-diffusion-preprod.csv" ] && fail "preprod got a relay-diffusion CSV despite no machine answering for it"
[ -f "$outdir/bean-preview-forges.pdf" ] || fail "preview PDF failed to render alongside a successful overlay fetch"

echo "regen-forge-pdfs-relay-overlay-test: PASS"
