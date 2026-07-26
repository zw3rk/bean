#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
exec "$ROOT/scripts/architecture/filter-three-owner-history.sh" \
  --owner bitgongjakso \
  --overlay config/architecture/bitgongjakso-root-template \
  --history-map config/architecture/bitgongjakso-history-filter.paths \
  "$@"
