#!/usr/bin/env bash
# Generate or verify the checked current+historical path map consumed by git-filter-repo.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
exec perl "$ROOT/scripts/architecture/cut-materializer.pl" history-map "$@"

