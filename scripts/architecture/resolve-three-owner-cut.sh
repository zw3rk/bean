#!/usr/bin/env bash
# Resolve one owner's committed source manifest plus committed root overlay into a canonical,
# mode-aware path ledger. This performs no materialization and grants no cut authority.
set -euo pipefail

case "${BASH_SOURCE[0]}" in
  /dev/fd/*)
    ROOT=${BEAN_SPLIT_SOURCE_DATA_ROOT:?bound source-data root is required}
    CUT_MATERIALIZER=${BEAN_SPLIT_TOOL_CUT_MATERIALIZER:?bound cut materializer is required}
    ;;
  *)
    ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
    CUT_MATERIALIZER="$ROOT/scripts/architecture/cut-materializer.pl"
    ;;
esac
exec perl "$CUT_MATERIALIZER" resolve "$@"
