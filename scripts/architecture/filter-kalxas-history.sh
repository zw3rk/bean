#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
exec "$ROOT/scripts/architecture/filter-three-owner-history.sh" \
  --owner kalxas \
  --overlay config/architecture/kalxas-root-template \
  --history-map config/architecture/kalxas-history-filter.paths \
  "$@"

