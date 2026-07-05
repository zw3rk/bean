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
CSVD="$REPO/reports/forge-csv"; STG="$CSVD/staging"
HOST="${FORGE_PRODUCER_HOST:-darwin-2}"
FORCE="${FORCE:-}"
mkdir -p "$STG" "$OUT"
# launchd runs with a bare PATH — make nix + ssh reachable. id_rsa (no 1Password prompt) so it runs unattended.
export PATH="/nix/var/nix/profiles/default/bin:$HOME/.nix-profile/bin:/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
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
# forge-adoption-ledger-<net>.csv (the SUPERSEDED follow-back tracker) rides along too: #152 shows it
# in the report LABELLED unreliable so the old ~0% number is visible but never trusted (a missing file
# simply omits the note). The AUTHORITATIVE CSV is generated locally below (it needs the #150 oracle).
"${SCP[@]}" "$HOST:bean/forge-metrics-preview.csv" "$HOST:bean/forge-diffusion-preview.csv" "$HOST:bean/forge-restarts-preview.csv" "$HOST:bean/forge-run-preview.csv" "$HOST:bean/forge-stage-detail-preview.csv" "$HOST:bean/forge-adoption-ledger-preview.csv" "$STG/" 2>/dev/null || true
"${SCP[@]}" "$HOST:forge-metrics-preprod.csv"      "$HOST:forge-diffusion-preprod.csv"      "$HOST:forge-restarts-preprod.csv"      "$HOST:forge-run-preprod.csv"      "$HOST:forge-stage-detail-preprod.csv"      "$HOST:forge-adoption-ledger-preprod.csv"      "$STG/" 2>/dev/null || true
# leios CSVs live in ~/bean/leios/ (the 3rd producer, magic-164). There is no leios.koios.rest — its
# on-chain fate is tracked separately via kleioscan. FIX 3: the adoption watcher writes DECIDED
# verdicts to forge-adoption-decided-leios.csv (block_no,verdict,slot,our_hash,canonical_hash), which
# forge_prepare reads so leios blocks map to the SAME landed/orphaned outcomes as preview/preprod —
# fetched here next to the other leios CSVs (a missing file skips cleanly via the trailing `|| true`).
"${SCP[@]}" "$HOST:bean/leios/forge-metrics-leios.csv" "$HOST:bean/leios/forge-diffusion-leios.csv" "$HOST:bean/leios/forge-restarts-leios.csv" "$HOST:bean/leios/forge-run-leios.csv" "$HOST:bean/leios/forge-stage-detail-leios.csv" "$HOST:bean/leios/forge-adoption-decided-leios.csv" "$HOST:bean/leios/forge-adoption-ledger-leios.csv" "$STG/" 2>/dev/null || true

cd "$REPO" || exit 1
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
  [ -s "$sADEC" ] && cp "$sADEC" "$ADEC"
  # #152: the superseded follow-back ledger (shown, labelled unreliable). A change is a real change.
  [ -s "$sLED" ] && { cmp -s "$sLED" "$LED" 2>/dev/null || { changed=1; csv_changed=1; }; cp "$sLED" "$LED"; }
  [ -n "$changed" ] || continue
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
  # (terminal verdicts cached in $A) and rate-limit-friendly, writing forge-adoption-authoritative-
  # <net>.csv next to the metrics. Works for ALL nets incl leios (KleioScan), unifying its fate path.
  # forge-metrics.R prefers $A for the landed/orphaned verdict; forge-outcomes ($O) stays the
  # loss_kind source for the inherent(VRF)/fixable(propagation) split. Best-effort: a missing build
  # or an unreachable oracle simply leaves $A as-is (report falls back to forge-outcomes).
  nix develop --accept-flake-config -c \
    gradle -q :node-app:forgeAdoptionAuthoritative \
      -PadoptionArgs="--network $NET --metrics $M --out $A --outcomes $O --settle-slots 120" \
      >/dev/null 2>&1 \
    || echo "  ($NET authoritative win-rate step skipped — build/oracle unavailable)" >&2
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
