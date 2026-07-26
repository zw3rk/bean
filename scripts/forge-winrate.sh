#!/usr/bin/env bash
# forge-winrate.sh — the AUTHORITATIVE, repeatable win-rate monitor for all three producers (#161).
#
# One command, one screen: for each network (preview/preprod/leios) it (1) pulls the latest
# forge-metrics-<net>.csv from the producer box (darwin-2, ssh), then (2) runs A4's generator
# (`:node-ops-forge:forgeAdoptionAuthoritative`, #152) — which asks the #150 ForgeAdoptionOracle
# (Koios for preview/preprod, KleioScan for leios) the real on-chain fate of every SETTLED forged
# block — and prints its rolling per-net summary: authoritative on-chain win rate, landed/orphaned/
# pending, and the inherent(VRF)-vs-fixable(propagation) loss split.
#
# It does NOT re-implement the verdict logic: the Java generator + oracle are the single source of
# truth (idempotent, terminal verdicts cached in reports/forge-csv/forge-adoption-authoritative-<net>.csv,
# rate-limit friendly, pending excluded from the denominator). This is why the number matches
# Koios/KleioScan — the same broken-follow-back RCA the #152 generator fixed (see
# lode/reports/2026-07-06-forge-winrate-monitor.md and ForgeAdoptionTracker's Javadoc).
#
#   make forge-winrate                 # all three nets, recent window, pull-from-darwin-2
#   WINDOW=100 make forge-winrate      # score only the last 100 forges per net
#   NETS=preprod make forge-winrate    # one net
#   FETCH=0 make forge-winrate         # score the cached CSVs, no darwin-2 pull (offline)
#
# CSV inputs on darwin-2:  ~/bean/forge-metrics-preview.csv, ~/forge-metrics-preprod.csv,
#                          ~/bean/leios/forge-metrics-leios.csv
# Cache (shared with regen-forge-pdfs.sh):  reports/forge-csv/forge-adoption-authoritative-<net>.csv
set -uo pipefail  # NOT -e: a transient scp/oracle hiccup on one net must not abort the others

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
HOST="${FORGE_PRODUCER_HOST:-darwin-2}"
NETS="${NETS:-preview preprod leios}"
WINDOW="${WINDOW:-0}"              # score only the most recent N forges (0 = every forge in the CSV)
SETTLE_SLOTS="${SETTLE_SLOTS:-1800}" # FORGE-2 (deep review 2026-07-13): 1800 (~30min on 1s nets), well past Koios/KleioScan indexer lag, so a genuinely-adopted-but-not-yet-indexed forge reads PENDING, not a false ORPHANED. Was 120 (~2min, inside lag). The generator additionally requires a 2nd empty answer ≥--orphan-confirm-gap-minutes (default 10) before ORPHANED is terminal.
THROTTLE_MS="${THROTTLE_MS:-250}"  # pause after each oracle hit (public rate-limit courtesy)
FETCH="${FETCH:-1}"                # 0 ⇒ skip the darwin-2 pull, score whatever is cached
CSVD="$REPO/reports/forge-csv"     # the SAME cache dir regen-forge-pdfs.sh maintains — reuse it
mkdir -p "$CSVD"
# Run from the repo root so `nix develop` finds flake.nix and gradle resolves the project, no
# matter which directory the monitor is invoked from (all CSV paths below are absolute anyway).
cd "$REPO" || { echo "forge-winrate: cannot cd to repo root $REPO" >&2; exit 1; }

# The generator runs gradle, which needs the nix dev shell. If we are already inside one, call gradle
# directly; otherwise wrap each call in `nix develop -c` (matches regen-forge-pdfs.sh).
#
# A bare PATH lets the script run unattended from a timer — BUT only set it when we are NOT already
# inside a nix dev shell. The prescribed invocation `nix develop -c make forge-winrate` sets
# IN_NIX_SHELL and puts gradle at a /nix/store/…-gradle/bin path that the restricted PATH below does
# NOT contain; clobbering PATH there makes bare `gradle` unresolvable, so every generator call fails
# with a misleading "generator/oracle unavailable (build or network)" — the authoritative monitor
# looked dead. Preserve the dev-shell PATH when inside one; only impose the timer PATH when outside.
if [ -n "${IN_NIX_SHELL:-}" ]; then
  GRADLE=(gradle)                        # dev-shell gradle is already on PATH — do not touch PATH
else
  export PATH="/nix/var/nix/profiles/default/bin:$HOME/.nix-profile/bin:/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
  GRADLE=(nix develop --accept-flake-config -c gradle)
fi
SCP=(scp -q -o IdentityAgent=none -o ConnectTimeout=8)

# Remote source path for each net's forge-metrics CSV (verified layout on darwin-2): preview lives in
# ~/bean, preprod in the producer's home, leios in ~/bean/leios (the 3rd producer, magic-164).
remote_metrics() {
  case "$1" in
    preview) printf '%s' "$HOST:bean/forge-metrics-preview.csv" ;;
    preprod) printf '%s' "$HOST:forge-metrics-preprod.csv" ;;
    leios) printf '%s' "$HOST:bean/leios/forge-metrics-leios.csv" ;;
    *) return 1 ;;
  esac
}

# ANSI only on a tty (a timer/pipe gets plain text).
if [ -t 1 ]; then
  B=$'\033[1m'; DIM=$'\033[2m'; RST=$'\033[0m'
else
  B=""; DIM=""; RST=""
fi

win_label="all"
[ "$WINDOW" != 0 ] && win_label="last $WINDOW"
printf '%s══ cardano-bean AUTHORITATIVE on-chain win rate · window=%s forges · settle=%s slots ══%s\n' \
  "$B" "$win_label" "$SETTLE_SLOTS" "$RST"
printf '%ssource: #150 oracle — Koios (preview/preprod) + KleioScan (leios) · %s%s\n' \
  "$DIM" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$RST"

read -ra NET_ARR <<<"$NETS"
rc=0
for NET in "${NET_ARR[@]}"; do
  M="$CSVD/forge-metrics-$NET.csv"
  A="$CSVD/forge-adoption-authoritative-$NET.csv"
  O="$CSVD/forge-outcomes-$NET.csv"
  if [ "$FETCH" = 1 ]; then
    if src="$(remote_metrics "$NET")"; then
      "${SCP[@]}" "$src" "$M" 2>/dev/null \
        || printf '  %s(%s: darwin-2 pull failed — scoring the cached CSV if present)%s\n' "$DIM" "$NET" "$RST"
    else
      printf '  %s%s%s: unknown network (no remote CSV path)\n' "$B" "$NET" "$RST"; rc=1; continue
    fi
  fi
  if [ ! -s "$M" ]; then
    printf '  %s%s%s: no forge-metrics CSV at %s — skipped\n' "$B" "$NET" "$RST" "$M"; rc=1; continue
  fi
  # Build the generator args. The loss split (inherent vs fixable) needs forge-outcomes-<net>.csv;
  # when it is absent orphans read as "unclassified" — still an honest, non-blocking result.
  args=(--network "$NET" --metrics "$M" --out "$A"
    --settle-slots "$SETTLE_SLOTS" --throttle-ms "$THROTTLE_MS" --window "$WINDOW")
  [ -s "$O" ] && args+=(--outcomes "$O")
  printf '\n'
  # A4's generator (#152) reusing the #150 oracle — the SINGLE source of truth. gradle -PadoptionArgs
  # is a space-joined string; the cache paths under reports/forge-csv contain no spaces.
  if out="$("${GRADLE[@]}" -q --console=plain :node-ops-forge:forgeAdoptionAuthoritative \
    -PadoptionArgs="${args[*]}" 2>/dev/null)"; then
    printf '%s' "$out" | grep -E '^network=|^  landed=|^  losses:' \
      || { printf '  %s%s%s: generator produced no summary\n' "$B" "$NET" "$RST"; rc=1; }
  else
    printf '  %s%s%s: generator/oracle unavailable (build or network)\n' "$B" "$NET" "$RST"; rc=1
  fi
  [ -s "$O" ] || printf '  %s(loss split unclassified — run make forge-graphs to populate forge-outcomes-%s.csv)%s\n' \
    "$DIM" "$NET" "$RST"
done

printf '\n%sauthoritative source: make forge-winrate (this monitor).%s\n' "$B" "$RST"
printf '%sthe live darwin-2 watch-forge-adoption*.sh loops are a fast PROVISIONAL signal only —\n' "$DIM"
printf 'they poll the SAME Koios/KleioScan oracle but off greppable node.log, without the settle\n'
printf 'window / idempotent cache. Trust this number; the loops for a live heartbeat.%s\n' "$RST"
exit $rc
