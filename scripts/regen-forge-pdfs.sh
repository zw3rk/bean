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
#   Outputs:  cardano-bean/reports/bean-<net>-forges.pdf(+png), mirrored back to darwin-2:~/bean/
set -uo pipefail  # NOT -e: a transient scp/ssh hiccup must not abort the whole run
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
"${SCP[@]}" "$HOST:bean/forge-metrics-preview.csv" "$HOST:bean/forge-diffusion-preview.csv" "$STG/" 2>/dev/null || true
"${SCP[@]}" "$HOST:forge-metrics-preprod.csv"      "$HOST:forge-diffusion-preprod.csv"      "$STG/" 2>/dev/null || true

cd "$REPO"
rc=0; did=""
for NET in preview preprod; do
  sM="$STG/forge-metrics-$NET.csv"; sD="$STG/forge-diffusion-$NET.csv"
  M="$CSVD/forge-metrics-$NET.csv"; D="$CSVD/forge-diffusion-$NET.csv"
  PDF="$OUT/bean-$NET-forges.pdf"
  [ -s "$sM" ] || { echo "  (no $NET metrics CSV — skipping)" >&2; continue; }
  # Skip the R render unless something changed (metrics OR diffusion) — or FORCE, or the PDF is missing.
  if [ -z "$FORCE" ] && [ -f "$PDF" ] && cmp -s "$sM" "$M" && cmp -s "$sD" "$D" 2>/dev/null; then
    continue
  fi
  cp "$sM" "$M"; [ -s "$sD" ] && cp "$sD" "$D"
  # OUTCOMES=0: the on-chain fate step used Koios, which is retired; the diffusion CSV drives the plot.
  # Generation is LOCAL and the PDFs STAY local — we never push them back to the producer (darwin-2
  # only owns the raw CSV data; rendering + the artifacts live here on the dev box with R).
  if make forge-graph CSV="$M" OUT="$PDF" OUTCOMES=0 >/dev/null 2>&1; then
    did="$did $NET"
  else
    echo "  ($NET regen failed)" >&2; rc=1
  fi
done
if [ -n "$did" ]; then echo "$(date '+%Y-%m-%dT%H:%M:%S') regenerated forge PDFs:$did → $OUT"; fi
exit $rc
