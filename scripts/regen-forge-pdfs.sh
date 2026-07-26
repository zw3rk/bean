#!/usr/bin/env bash
# regen-forge-pdfs.sh — keep the forge PDFs current, for EACH forge. Fetches the latest
# forge-metrics/diffusion CSVs from the producer box (darwin-2) and, only when a network's CSV has
# actually changed (= a new forge landed), regenerates its forge PDF via the nix R pipeline
# (`make forge-graph`). darwin-2 has no R/nix, so generation runs HERE.
#
# Driven by a launchd timer (com.zw3rk.bean-forge-pdfs) every couple of minutes: the fetch is cheap
# (a few scp) and the expensive R render only fires on a real change, so it tracks each forge closely
# without spinning R when nothing forged. launchd handles scheduling across sleep/wake/restart.
#
#   Manual one-shot (always regenerate):  make forge-graphs   (sets FORCE=1)
#   Change-detected (launchd default):     scripts/regen-forge-pdfs.sh
#   Fast marker+timings render (no oracle): SKIP_ORACLE=1 FORCE=1 bash scripts/regen-forge-pdfs.sh
#   CSV inputs on darwin-2:  ~/bean/forge-metrics-preview.csv (+diffusion), ~/forge-metrics-preprod.csv (+diffusion)
#   Outputs:  cardano-bean/reports/bean-<net>-forges.pdf(+png) — LOCAL ONLY, never pushed to darwin-2.
#   The ONLY darwin-2 interaction is the scp below that PULLS the raw CSVs (this is what a local
#   outbound firewall flags — it is a data fetch, not remote generation).
set -uo pipefail  # NOT -e: a transient scp/ssh hiccup must not abort the whole run

# This script manages its OWN nix (the fate step uses `nix develop -c …`; the render uses
# `make forge-graph` → `nix shell` for the ggplot2 packages). Running it INSIDE a nix dev shell
# double-nests those calls and the per-network render fails SILENTLY — you get
# "(preview/preprod/leios regen failed)" for all three with no visible cause. Run it bare.
if [ -n "${IN_NIX_SHELL:-}" ]; then
  echo "regen-forge-pdfs.sh: do NOT run inside 'nix develop' — it manages nix itself, and the nested" >&2
  echo "  render fails silently. Run it bare:  FORCE=1 bash scripts/regen-forge-pdfs.sh  (or: make forge-graphs)" >&2
  exit 2
fi

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"        # this worktree (committed forge-metrics.R)
OUT="${FORGE_PDF_OUT:-/Users/angerman/Projects/iohk/cardano-bean/reports}"  # where the PDFs are viewed
# The verdict/metrics cache. Overridable (FORGE_CSV_DIR) so a run from ANY worktree can REUSE the one
# warm cache: the authoritative win-rate CSV caches terminal ADOPTED/ORPHANED verdicts, so pointing a
# fresh worktree at the warm cache keeps the oracle sweep a cheap incremental delta (FT3/#166) instead
# of re-deciding every settled block against Koios/KleioScan from an empty cache.
CSVD="${FORGE_CSV_DIR:-$REPO/reports/forge-csv}"; STG="$CSVD/staging"
HOST="${FORGE_PRODUCER_HOST:-darwin-2}"
FORCE="${FORCE:-}"
# FT3 (#166): skip the slow on-chain oracle sweep (A4/#152's per-net gradle win-rate generator + the
# per-net forge-outcomes Koios fate step) and render the marker + stage-timing PDFs straight from
# forge-metrics + forge-restarts, in seconds. The win-rate headline then reflects the LAST-CACHED
# authoritative verdicts (refresh them deliberately with `make forge-winrate`). WINRATE=0 is an alias.
SKIP_ORACLE="${SKIP_ORACLE:-}"
[ "${WINRATE:-}" = 0 ] && SKIP_ORACLE=1
# #99/#174-style relay fan-out diffusion overlay: pull each `bean-relays` machine's OWN
# /data/relay-diffusion-<net>.csv and fold them (scripts/relay-diffusion-merge.py) into ONE
# fleet-normalized reports/forge-csv/relay-diffusion-<net>.csv, which forge-plots.R already reads as
# an optional sibling of forge-metrics-<net>.csv (no R-side change needed). RELAY_OVERLAY=0 disables
# it entirely (e.g. if the SSH round-trips prove too chatty for the launchd cadence). See
# fetch_relay_diffusion_overlay() below for the fail-open contract.
RELAY_OVERLAY="${RELAY_OVERLAY:-1}"
mkdir -p "$STG" "$OUT"
# launchd runs with a bare PATH — make nix + ssh reachable. id_rsa (no 1Password prompt) so it runs
# unattended. FORGE_PATH_PREPEND (empty by default) lets an offline test inject stub tools ahead of the
# real ones without altering the unattended path.
export PATH="${FORGE_PATH_PREPEND:+$FORGE_PATH_PREPEND:}/nix/var/nix/profiles/default/bin:$HOME/.nix-profile/bin:/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
SCP=(scp -q -o IdentityAgent=none -o ConnectTimeout=8)

# Fetch the CSVs into staging: two scp calls (one per remote dir) to keep ssh handshakes down.
# preview CSVs live in ~/bean; preprod CSVs live in the producer's home (cwd).
# forge-restarts-<net>.csv rides along (forge-metrics.R annotates node restarts from it).
# forge-diffusion-<net>.csv also carries A1's trailing relay_announce_ms/relay_n_pulls columns, which
# forge-metrics.R (Package D) joins with the outcomes to render the "relay share of landed blocks"
# panel — it is derived from the metrics CSV path by forge-graph, so no extra plumbing is needed here.
# forge-run-<net>.csv (WP1 run provenance) + forge-stage-detail-<net>.csv (WP3b body+KES split) are
# OPTIONAL producer v2 artifacts: they do not exist until the Java side deploys them, so a missing
# source is expected — scp fetches whatever is present and the trailing `|| true` swallows the rest.
# These are all SMALL (tens–hundreds of KB) render-critical inputs — always fetched.
"${SCP[@]}" "$HOST:bean/forge-metrics-preview.csv" "$HOST:bean/forge-diffusion-preview.csv" "$HOST:bean/forge-restarts-preview.csv" "$HOST:bean/forge-run-preview.csv" "$HOST:bean/forge-stage-detail-preview.csv" "$STG/" 2>/dev/null || true
"${SCP[@]}" "$HOST:forge-metrics-preprod.csv"      "$HOST:forge-diffusion-preprod.csv"      "$HOST:forge-restarts-preprod.csv"      "$HOST:forge-run-preprod.csv"      "$HOST:forge-stage-detail-preprod.csv"      "$STG/" 2>/dev/null || true
# leios CSVs live in ~/bean/leios/ (the 3rd producer, magic-164).
"${SCP[@]}" "$HOST:bean/leios/forge-metrics-leios.csv" "$HOST:bean/leios/forge-diffusion-leios.csv" "$HOST:bean/leios/forge-restarts-leios.csv" "$HOST:bean/leios/forge-run-leios.csv" "$HOST:bean/leios/forge-stage-detail-leios.csv" "$STG/" 2>/dev/null || true

# ── #99/#174: OPTIONAL relay fan-out diffusion overlay (fly `bean-relays`, unlike the darwin-2 scp
# above which is a plain file copy) ──────────────────────────────────────────────────────────────
# Each fly `bean-relays` machine in the `relays` process group writes its OWN
# /data/relay-diffusion-<net>.csv (RelayDiffusionRecorder). scripts/relay-diffusion-merge.py folds
# every machine's file into ONE fleet-normalized CSV per net, dropped at
# $CSVD/relay-diffusion-<net>.csv — forge-plots.R (forge_prepare's `rdcsv`) already derives that exact
# path as a sibling of forge-metrics-<net>.csv and overlays it when present (#99), so no R-side wiring
# is needed here, only the file. Machine discovery mirrors scripts/relay-reach-sample.sh: `fly machines
# list --json`, filtered to the `relays` process group. The fly app is `bean-relays`; the nix shell
# providing flyctl is `nix develop --accept-flake-config .#sentry-fly -c` (cloud/relay-fly/README.md).
#
# FAIL-OPEN CONTRACT (this is decoration, never a render dependency): fly/nix unreachable, zero started
# machines, a hung/unreachable machine, or an empty per-machine CSV are ALL swallowed with a stderr
# warning — the render below proceeds regardless, exactly as it always has when relay-diffusion-<net>.csv
# is simply absent. A partial fetch (some machines answered, some didn't) still merges and writes
# whatever was collected; a total fetch failure leaves any prior cached overlay file untouched rather
# than deleting it (a stale overlay is preferred over a missing one — forge_prepare shows what's there).
RELAY_MACHINES=""  # discovered lazily (once per run, not once per net) by relay_overlay_machines
relay_overlay_machines() {
  [ -n "$RELAY_MACHINES" ] && return 0
  # `timeout` (coreutils, present in this shell) bounds the fly call: a WireGuard/proxy stall must
  # never hang the whole regen — a 14h-wedged `fly machines list`/`fly ssh` once froze the launchd
  # 120s-cadence monitor for a full day. TERM at the deadline, KILL 5s later so the process GROUP
  # (fly + its ssh child) actually dies — killing only the pipeline head does not reach the ssh.
  RELAY_MACHINES="$(nix develop --accept-flake-config .#sentry-fly -c \
      timeout -k 5 "${RELAY_OVERLAY_LIST_TIMEOUT:-25}" \
      fly machines list --json -a "${RELAY_OVERLAY_APP:-bean-relays}" 2>/dev/null |
    sed -n '/^\[/,$p' |
    jq -r '.[] | select(.config.metadata.fly_process_group=="relays" and .state=="started") | .id' 2>/dev/null |
    tr '\n' ' ')"
}
fetch_relay_diffusion_overlay() {  # $1 = net (preview|preprod|leios)
  local net="$1" mtmp merged got_any=""
  [ "$RELAY_OVERLAY" = 0 ] && return 0
  relay_overlay_machines
  if [ -z "$RELAY_MACHINES" ]; then
    echo "  ($net relay-diffusion overlay: no bean-relays machines discovered — fly unavailable, or 0 started; skipping)" >&2
    return 0
  fi
  mtmp="$(mktemp -d)"
  for m in $RELAY_MACHINES; do
    # The `.#sentry-fly -c …` nix shell prints its banner to STDOUT before the command output, so a
    # header-anchored sed keeps only the CSV (from its `first_seen_iso,` header onward) — else the
    # banner is captured as the first line and the merge misparses every column into a header-only
    # result (the overlay silently shows nothing). Discovery already strips it the same way (sed '^[').
    # timeout (see relay_overlay_machines) bounds each per-machine ssh: one unreachable relay must
    # skip (fail-open), never hang the regen. exit 124 on timeout ⇒ empty CSV ⇒ non-contributor.
    if nix develop --accept-flake-config .#sentry-fly -c \
         timeout -k 5 "${RELAY_OVERLAY_SSH_TIMEOUT:-25}" \
         fly ssh console -a "${RELAY_OVERLAY_APP:-bean-relays}" --machine "$m" \
         -C "cat /data/relay-diffusion-$net.csv" 2>/dev/null \
         | sed -n '/^first_seen_iso,/,$p' >"$mtmp/$m.csv" \
       && [ -s "$mtmp/$m.csv" ]; then
      got_any=1
    else
      rm -f "$mtmp/$m.csv"  # machine down / no such net / empty file — just not a contributor
    fi
  done
  if [ -z "$got_any" ]; then
    echo "  ($net relay-diffusion overlay: no machine served a non-empty CSV — skipping)" >&2
    rm -rf "$mtmp"; return 0
  fi
  merged="$CSVD/relay-diffusion-$net.csv"
  # python3 runs BARE (no nix): it's pure stdlib and macOS/darwin-2's system python3 is always on the
  # bare PATH exported above, so the merge needs no nix shell of its own.
  if python3 "$REPO/scripts/relay-diffusion-merge.py" "$mtmp"/*.csv --out "$merged.tmp" 2>/dev/null; then
    mv "$merged.tmp" "$merged"
  else
    echo "  ($net relay-diffusion overlay: merge step failed — leaving any prior overlay in place)" >&2
    rm -f "$merged.tmp"
  fi
  rm -rf "$mtmp"
}

# ── #4 intra-swarm diffusion wavefront overlay ────────────────────────────────────────────────────
# The per-region diffusion wavefront (TipWavefront) is collected SEPARATELY and far less often than a
# forge — `make relay-tip-wavefront` streams the sparse `📥 [tip-arrival]` log lines off the fleet and
# writes reports/relay-wavefront/bean-relay-wavefront.csv (ALL nets, one row per block×region). Here
# we ONLY split that already-collected file per-net into reports/forge-csv/relay-wavefront-<net>.csv
# (a sibling of forge-metrics-<net>.csv that forge_prepare overlays as the swarm-arrival band, #4).
# Bare awk — no nix/fly, so the fast render path pays nothing and we never re-run the slow collector
# inline; RELAY_OVERLAY=0 disables it. Fail-open: an absent/empty source or a net not in the
# collection simply leaves no per-net file, and forge_prepare omits the band exactly as before.
WAVEFRONT_SRC="${RELAY_WAVEFRONT_CSV:-$REPO/reports/relay-wavefront/bean-relay-wavefront.csv}"
split_wavefront_overlay() {  # $1 = net (preview|preprod|leios)
  local net="$1" out="$CSVD/relay-wavefront-$1.csv"
  [ "$RELAY_OVERLAY" = 0 ] && return 0
  [ -s "$WAVEFRONT_SRC" ] || return 0
  awk -F, -v net="$net" 'NR==1 {print; next} $1==net' "$WAVEFRONT_SRC" >"$out.tmp" 2>/dev/null || {
    rm -f "$out.tmp"; return 0; }
  # Keep it only if the split has ≥1 data row (a header-only result ⇒ this net was not in the collection).
  if [ "$(wc -l <"$out.tmp")" -gt 1 ]; then mv "$out.tmp" "$out"; else rm -f "$out.tmp"; fi
}

# The LARGE oracle-input CSVs — forge-adoption-ledger-<net>.csv (the SUPERSEDED follow-back tracker,
# #152 shows it LABELLED unreliable so the old ~0% number is visible but never trusted) and, for leios,
# forge-adoption-decided-leios.csv (the KleioScan DECIDED verdicts forge_prepare reads so leios blocks
# map to the SAME landed/orphaned outcomes as preview/preprod). These grow to tens of MB and dominate
# the fetch. FT3 (#166): under SKIP_ORACLE we do NOT re-pull them — the render falls back to their
# CACHED copies (consistent with the last-cached win-rate headline), keeping the fast path lean. A
# missing source (or a skipped fetch) simply omits the note / uses the cache, via the trailing `|| true`.
if [ -z "$SKIP_ORACLE" ]; then
  "${SCP[@]}" "$HOST:bean/forge-adoption-ledger-preview.csv" "$STG/" 2>/dev/null || true
  "${SCP[@]}" "$HOST:forge-adoption-ledger-preprod.csv"      "$STG/" 2>/dev/null || true
  "${SCP[@]}" "$HOST:bean/leios/forge-adoption-decided-leios.csv" "$HOST:bean/leios/forge-adoption-ledger-leios.csv" "$STG/" 2>/dev/null || true
fi

cd "$REPO" || exit 1

# Normalize a producer CSV whose HEADER is narrower than its widest DATA row — a real drift on
# long-lived files: the header is written once at file creation (old bundle) and never rewritten as
# the producer grows trailing columns (e.g. leios stage-detail's EB timings, forge-diffusion's A1
# relay cols). R's read.csv fatally halts on data-wider-than-header ("more columns than column
# names"), which silently killed the leios render for weeks — so the aggregate kept showing the LAST
# successful leios PDF (stale old-chain data). We pad the header with generic trailing names to the
# widest data row's column count; forge-plots.R selects columns by NAME and ignores the extras, so no
# plotted value changes. Idempotent (a header already ≥ widest data is left untouched). Data is never
# modified. Applied to every fetched CSV below so future drift can't re-freeze a render.
normalize_header() {
  f="$1"; [ -s "$f" ] || return 0
  awk -F, '
    NR==1 { hcols=NF; header=$0; max=NF; next }
    { if (NF>max) max=NF }
    END {
      if (max>hcols) { for (i=hcols+1;i<=max;i++) header=header ",x" i }
      print header
    }' "$f" > "$f.hdr" 2>/dev/null || return 0
  # Rebuild only if the header actually grew (avoid needless churn / mtime bumps).
  newh=$(cat "$f.hdr"); oldh=$(head -1 "$f")
  if [ "$newh" != "$oldh" ]; then { printf '%s\n' "$newh"; tail -n +2 "$f"; } > "$f.norm" && mv "$f.norm" "$f"; fi
  rm -f "$f.hdr"
}

# WP5.1 (aggregate freshness): track whether ANY copied CSV changed this run — independent of whether
# a per-network render succeeded (`did`). The aggregate reads $CSVD, so a changed input must re-render
# it even if that network's own per-net PDF render was skipped or failed. Seeded from FORCE.
rc=0; did=""; csv_changed="$FORCE"
for NET in preview preprod leios; do
  sM="$STG/forge-metrics-$NET.csv"; sD="$STG/forge-diffusion-$NET.csv"
  M="$CSVD/forge-metrics-$NET.csv"; D="$CSVD/forge-diffusion-$NET.csv"
  O="$CSVD/forge-outcomes-$NET.csv"
  sRUN="$STG/forge-run-$NET.csv";          RUN="$CSVD/forge-run-$NET.csv"
  sDET="$STG/forge-stage-detail-$NET.csv"; DET="$CSVD/forge-stage-detail-$NET.csv"
  sADEC="$STG/forge-adoption-decided-$NET.csv"; ADEC="$CSVD/forge-adoption-decided-$NET.csv"  # FIX 3: leios only
  sLED="$STG/forge-adoption-ledger-$NET.csv";   LED="$CSVD/forge-adoption-ledger-$NET.csv"    # #152 superseded follow-back
  A="$CSVD/forge-adoption-authoritative-$NET.csv"                                             # #152 headline win-rate truth
  S="$CSVD/forge-adoption-sentry-$NET.csv"                     # Phase 3 consumer C — SHADOW ONLY, never read by forge-plots.R
  N="$CSVD/forge-adoption-n2n-$NET.csv"                        # N2N wire shadow (no indexer) — SHADOW ONLY, never read by forge-plots.R
  PDF="$OUT/bean-$NET-forges.pdf"
  [ -s "$sM" ] || { echo "  (no $NET metrics CSV — skipping)" >&2; continue; }
  # Re-render only when the fetched inputs changed (a new forge) — else FORCE or a missing PDF. A
  # forge's still-"unknown" fate resolves on the next forge's regen (acceptable lag, keeps idle ticks free).
  changed="$FORCE"; [ -f "$PDF" ] || changed=1
  cmp -s "$sM" "$M" || { changed=1; csv_changed=1; }
  cmp -s "$sD" "$D" 2>/dev/null || { changed=1; csv_changed=1; }
  cmp -s "$STG/forge-restarts-$NET.csv" "$CSVD/forge-restarts-$NET.csv" 2>/dev/null || { changed=1; csv_changed=1; }
  # OPTIONAL v2 artifacts: only compare when actually fetched, so their long absence before deploy
  # never spuriously marks a change on every idle tick.
  [ -s "$sRUN" ] && { cmp -s "$sRUN" "$RUN" 2>/dev/null || { changed=1; csv_changed=1; }; }
  [ -s "$sDET" ] && { cmp -s "$sDET" "$DET" 2>/dev/null || { changed=1; csv_changed=1; }; }
  # A new KleioScan adoption verdict (leios) is a real change → re-render so the fate resolves.
  [ -s "$sADEC" ] && { cmp -s "$sADEC" "$ADEC" 2>/dev/null || { changed=1; csv_changed=1; }; }
  cp "$sM" "$M"; [ -s "$sD" ] && cp "$sD" "$D"
  [ -s "$STG/forge-restarts-$NET.csv" ] && cp "$STG/forge-restarts-$NET.csv" "$CSVD/forge-restarts-$NET.csv"
  [ -s "$sRUN" ] && cp "$sRUN" "$RUN"
  [ -s "$sDET" ] && cp "$sDET" "$DET"
  # Repair any header-narrower-than-data drift on the render inputs (see normalize_header above) so a
  # stale short header can't halt R and re-freeze this network's PDF at old data.
  for _nf in "$M" "$D" "$RUN" "$DET" "$CSVD/forge-restarts-$NET.csv"; do normalize_header "$_nf"; done
  [ -s "$sADEC" ] && cp "$sADEC" "$ADEC"
  # #152: the superseded follow-back ledger (shown, labelled unreliable). A change is a real change.
  [ -s "$sLED" ] && { cmp -s "$sLED" "$LED" 2>/dev/null || { changed=1; csv_changed=1; }; cp "$sLED" "$LED"; }
  [ -n "$changed" ] || continue
  # #99/#174: refresh this net's relay fan-out diffusion overlay only when we're actually about to
  # render it (gated on $changed, same as the oracle steps below) — a no-op net between forges costs
  # zero extra SSH round-trips. Best-effort; see fetch_relay_diffusion_overlay()'s fail-open contract.
  fetch_relay_diffusion_overlay "$NET"
  split_wavefront_overlay "$NET"   # #4: per-net intra-swarm wavefront band (cheap local split)
  # FT3 (#166): the on-chain fate + authoritative win-rate steps below are the ONLY slow parts of a
  # regen — each is a per-net oracle sweep (Koios/KleioScan) over the forged blocks, and A4's win-rate
  # generator additionally spins gradle. SKIP_ORACLE bypasses BOTH so the render (make forge-graph,
  # oracle-free) always produces a fast marker + stage-timing PDF; the win-rate headline then reflects
  # whatever verdicts are already cached in $A (refresh with `make forge-winrate`).
  if [ -n "$SKIP_ORACLE" ]; then
    [ -s "$A" ] || echo "  ($NET win-rate headline: no cached authoritative verdicts — run make forge-winrate)" >&2
  else
    # On-chain fate via that network's Koios (block hash canonical? → landed; else who won the height →
    # lost VRF tiebreak / lost propagation race). INCREMENTAL: settled fates are cached, only new/"unknown"
    # forges are queried. Needs jq+curl, so run inside the nix dev shell. forge-metrics.R colours each
    # forge by forge-outcomes-<net>.csv (the metrics sibling). (Our own idx.kalxas.com is not publicly
    # reachable, so Koios is the fate source until an internal endpoint exists.)
    # leios has no Koios instance (leios.koios.rest doesn't resolve); its on-chain fate is tracked via
    # kleioscan in forge-adoption-leios.log, so skip the Koios fate step for it (PDF renders timing+diffusion).
    if [ "$NET" != leios ]; then
      nix develop --accept-flake-config -c \
        bash scripts/forge-outcomes.sh "$M" "$O" "https://$NET.koios.rest/api/v1" >/dev/null 2>&1 \
        || echo "  ($NET fate step skipped — Koios/jq unavailable)" >&2
    fi
    # #152: the AUTHORITATIVE on-chain win rate — the HEADLINE. The Java generator (reusing the #150
    # ForgeAdoptionOracle) asks the real chain the fate of every SETTLED forged block, idempotently
    # (terminal ADOPTED/ORPHANED verdicts are cached in $A and REUSED — only new/undecided blocks hit
    # the oracle) and rate-limit-friendly, writing forge-adoption-authoritative-<net>.csv next to the
    # metrics. Works for ALL nets incl leios (KleioScan), unifying its fate path. forge-metrics.R
    # prefers $A for the landed/orphaned verdict; forge-outcomes ($O) stays the loss_kind source for
    # the inherent(VRF)/fixable(propagation) split. Best-effort: a missing build or an unreachable
    # oracle simply leaves $A as-is (report falls back to forge-outcomes).
    nix develop --accept-flake-config -c \
      gradle -q :node-ops-forge:forgeAdoptionAuthoritative \
        -PadoptionArgs="--network $NET --metrics $M --out $A --outcomes $O --settle-slots 120" \
        >/dev/null 2>&1 \
      || echo "  ($NET authoritative win-rate step skipped — build/oracle unavailable)" >&2
    # Phase 3 consumer C — SENTRY-BACKED SHADOW, run in parallel alongside the authoritative step
    # above: the SAME forged blocks through SentryAdoptionOracle (the sentry fleet's passive
    # /v1/chain fork oracle) via the identical ForgeAdoptionAuthoritative merge logic, written to a
    # SEPARATE CSV ($S) so its verdicts can be diffed against $A over an epoch before anyone wires
    # it into forge-plots.R. A sentry-oracle failure (beta gate closed, sentry-api down) must NEVER
    # break the authoritative regen above — logged and swallowed, never fatal (fail-soft spirit).
    nix develop --accept-flake-config -c \
      gradle -q :node-ops-forge:forgeAdoptionSentry \
        -PadoptionArgs="--network $NET --metrics $M --out $S" \
        >/dev/null 2>&1 \
      || echo "  ($NET sentry-shadow adoption step skipped — build/oracle unavailable)" >&2
    # N2N WIRE step: ask live network peers DIRECTLY over ChainSync findIntersect (N2NAdoptionOracle)
    # "is this forged block on your chain?" — a point-membership query, no external indexer. Quorum =
    # the FULL-HISTORY IOG upstream (NetworkTarget default). We deliberately do NOT add bean's own
    # relay: a live probe showed it is WINDOWED (non-archival), so it cannot see settled blocks below
    # its window and would only drag verdicts to UNKNOWN; add real full-history SPO relays with
    # `--peer net:host:port:magic` to widen the quorum. forge-plots.R uses these verdicts as PRIMARY
    # (Koios/KleioScan is the per-block fallback).
    #
    # BOUND to the RECENT tail: on the first run there is no prior $N, so refresh() would probe the
    # ENTIRE history live (leios ≈ 9k blocks) — a ~10-min grind that hammers the upstream and once
    # starved this 120s-cadence monitor. Old blocks are covered by the authoritative fallback in
    # forge-plots.R, and N2N's value is resolving the RECENT indexer-lag pending blocks, so only the
    # last N matter. A short per-probe --timeout-ms + a hard `timeout` backstop keep the step bounded
    # even if the upstream is down (fail-open → R falls back to Koios). Tunable via
    # N2N_ADOPTION_TAIL / N2N_ADOPTION_TIMEOUT.
    Mn2n="$STG/forge-metrics-$NET.n2n-tail.csv"
    { head -1 "$M"; tail -n "${N2N_ADOPTION_TAIL:-80}" "$M"; } >"$Mn2n"
    # `timeout` runs INSIDE the nix shell — coreutils is guaranteed there, whereas the launchd PATH
    # (this script's line-56 PATH) has no `timeout`, so wrapping it OUTSIDE nix fails command-not-found
    # and silently skips the whole step (the fly-overlay fix above uses the same inside-nix pattern).
    nix develop --accept-flake-config -c \
      timeout -k 10 "${N2N_ADOPTION_TIMEOUT:-300}" \
        gradle -q :node-ops-forge:forgeAdoptionN2n \
          -Pn2nArgs="--network $NET --metrics $Mn2n --out $N --timeout-ms 3000" \
          >/dev/null 2>&1 \
      || echo "  ($NET n2n-shadow adoption step skipped/bounded — upstream slow or build gap)" >&2
    rm -f "$Mn2n"
  fi
  # Generation is LOCAL and the PDFs STAY local — never pushed back to the producer (darwin-2 owns only
  # the raw CSV data; render + artifacts live here on the dev box with R). OUTCOMES=0 so `make` does
  # not re-run its own (preview-only) fate step — we classified above, network-scoped.
  if make forge-graph CSV="$M" OUT="$PDF" OUTCOMES=0 >/dev/null 2>&1; then
    did="$did $NET"
  else
    echo "  ($NET regen failed)" >&2; rc=1
  fi
done

# Cross-network aggregate PDF (one COLUMN per network) — data-driven: include only nets whose
# forge-metrics-<net>.csv exists in $CSVD (so leios is skipped until it forges; it becomes a 3rd
# column automatically once its CSV lands). WP5.1: re-rendered whenever ANY copied CSV changed
# ($csv_changed) — not only when a per-network render printed 'did' — or the aggregate is missing, so
# a later CSV update can never leave a stale aggregate PDF. LOCAL only, like the per-network PDFs.
AGG="$OUT/bean-forge-aggregate.pdf"
AGG_NETS=""
for NET in preview preprod leios; do
  [ -s "$CSVD/forge-metrics-$NET.csv" ] && AGG_NETS="$AGG_NETS $CSVD/forge-metrics-$NET.csv"
done
if [ -n "$AGG_NETS" ] && { [ -n "$did" ] || [ -n "$csv_changed" ] || [ ! -f "$AGG" ]; }; then
  # shellcheck disable=SC2086  # AGG_NETS is a deliberate space-separated CSV-path list (no spaces in paths)
  if make forge-graph-aggregate OUT="$AGG" NETS="$AGG_NETS" >/dev/null 2>&1; then
    did="$did aggregate"
  else
    echo "  (aggregate regen failed)" >&2; rc=1
  fi
fi

if [ -n "$did" ]; then echo "$(date '+%Y-%m-%dT%H:%M:%S') regenerated forge PDFs:$did → $OUT"; fi
exit $rc
