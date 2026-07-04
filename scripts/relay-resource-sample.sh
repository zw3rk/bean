#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# relay-resource-sample.sh — one READ-ONLY memory sample of the Fly relay fleet,
# appended to reports/relay-resources.csv for the forge-adoption ops gate.
#
# The relay app runs separate Fly process groups:
#   relays -> preview+preprod light relay JVM
#   leios  -> magic-164 producer-dial-in light relay JVM
#
# Each machine is a 256 MB microVM, where RSS/HWM above ~150 MB is already close to
# the kernel kill line. This script SSHes to every matching machine and runs the
# image's /mem.sh helper, which reads VmHWM/VmRSS for the java process only.
#
# CSV:
#   ts_utc,app,process_group,machine,region,vm_hwm_mb,vm_rss_mb
# ─────────────────────────────────────────────────────────────────────────────
set -uo pipefail

REPO="${REPO:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)}"
OUT="${RELAY_RESOURCE_CSV:-$REPO/reports/relay-resources.csv}"
APP="${RELAY_RESOURCE_APP:-bean-relays}"
PROCESS_GROUPS="${RELAY_RESOURCE_GROUPS:-relays leios}"
DEVSHELL="${RELAY_RESOURCE_DEVSHELL:-$REPO/cloud/relay-fly}"

wants_group() {
  local candidate="$1"
  local group
  for group in $PROCESS_GROUPS; do
    if [ "$candidate" = "$group" ]; then
      return 0
    fi
  done
  return 1
}

mkdir -p "$REPO/reports"
[ -f "$OUT" ] || echo "ts_utc,app,process_group,machine,region,vm_hwm_mb,vm_rss_mb" >"$OUT"

cd "$DEVSHELL" || exit 1
TS=$(date -u +%Y-%m-%dT%H:%M:%SZ)

MACHINES="$(
  nix develop ../..#sentry-fly -c fly machines list --json -a "$APP" 2>/dev/null |
    sed -n '/^\[/,$p' |
    jq -r '.[] | [.id, (.region // ""), (.config.metadata.fly_process_group // "")] | @tsv' 2>/dev/null
)"

if [ -z "$MACHINES" ]; then
  echo "relay-resource-sample $TS: ERROR — no machines discovered for app=$APP" >&2
  exit 1
fi

rows=0
while IFS=$'\t' read -r machine region group; do
  [ -n "$machine" ] || continue
  wants_group "$group" || continue
  raw="$(
    nix develop ../..#sentry-fly -c fly ssh console -a "$APP" --machine "$machine" -C /mem.sh 2>/dev/null ||
      true
  )"
  hwm_kb="$(printf '%s\n' "$raw" | awk '/VmHWM:/ { print $2; exit }')"
  rss_kb="$(printf '%s\n' "$raw" | awk '/VmRSS:/ { print $2; exit }')"
  if ! [[ "$hwm_kb" =~ ^[0-9]+$ && "$rss_kb" =~ ^[0-9]+$ ]]; then
    echo "relay-resource-sample $TS: WARN — no java memory row for group=$group machine=$machine" >&2
    continue
  fi
  hwm_mb="$(awk -v kb="$hwm_kb" 'BEGIN{ printf "%.0f", kb / 1024 }')"
  rss_mb="$(awk -v kb="$rss_kb" 'BEGIN{ printf "%.0f", kb / 1024 }')"
  echo "$TS,$APP,$group,$machine,$region,$hwm_mb,$rss_mb" >>"$OUT"
  echo "relay-resource-sample $TS $group/$machine($region): hwm=${hwm_mb}M rss=${rss_mb}M"
  rows=$((rows + 1))
done <<<"$MACHINES"

if [ "$rows" -eq 0 ]; then
  echo "relay-resource-sample $TS: ERROR — no resource rows collected for groups: $PROCESS_GROUPS" >&2
  exit 1
fi
