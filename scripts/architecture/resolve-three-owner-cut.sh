#!/usr/bin/env bash
# Resolve one owner's committed source manifest plus committed root overlay into a canonical,
# mode-aware path ledger. This performs no materialization and grants no cut authority.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
exec perl "$ROOT/scripts/architecture/cut-materializer.pl" resolve "$@"

