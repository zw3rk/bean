#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
exec "$ROOT/scripts/architecture/materialize-three-owner-rehearsal.sh" \
  --owner bitgongjakso \
  --overlay config/architecture/bitgongjakso-root-template \
  "$@"

