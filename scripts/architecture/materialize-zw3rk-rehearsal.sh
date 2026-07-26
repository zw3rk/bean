#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
exec "$ROOT/scripts/architecture/materialize-three-owner-rehearsal.sh" \
  --owner zw3rk \
  --overlay config/architecture/zw3rk-root-template \
  "$@"
