#!/usr/bin/env bash
# Compatibility entrypoint for callers of the historical node distribution script. The staging
# implementation enforces an exact clean source SHA, an absent external output, pinned tools,
# mandatory native libraries, immutable evidence, and verification before atomic installation.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
exec "$ROOT/scripts/stage-local-node-distribution.sh" "$@"
