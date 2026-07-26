#!/usr/bin/env bash
# Verify both committed owner history maps against one exact repository HEAD.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: check-cut-history-maps.sh [--repository DIR]

Both owner maps must match the same exact committed HEAD. The first failure stops the gate.
EOF
}

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
REPOSITORY=$ROOT
while (($#)); do
  case "$1" in
    --repository)
      shift
      (($#)) || { usage >&2; exit 2; }
      REPOSITORY=$1
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      printf 'unknown argument: %s\n' "$1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

REPOSITORY=$(cd "$REPOSITORY" && pwd -P)
CUT_SHA=$(git -C "$REPOSITORY" rev-parse HEAD)
"$ROOT/scripts/architecture/generate-cut-history-map.sh" \
  --repository "$REPOSITORY" \
  --cut-sha "$CUT_SHA" \
  --owner kalxas \
  --check "$REPOSITORY/config/architecture/kalxas-history-filter.paths"
"$ROOT/scripts/architecture/generate-cut-history-map.sh" \
  --repository "$REPOSITORY" \
  --cut-sha "$CUT_SHA" \
  --owner bitgongjakso \
  --check "$REPOSITORY/config/architecture/bitgongjakso-history-filter.paths"
printf 'PASS: both CUT history maps are fresh at %s\n' "$CUT_SHA"
