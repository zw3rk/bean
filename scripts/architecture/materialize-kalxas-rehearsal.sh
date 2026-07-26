#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
exec "$ROOT/scripts/architecture/materialize-three-owner-rehearsal.sh" \
  --owner kalxas \
  --overlay config/architecture/kalxas-root-template \
  "$@"

