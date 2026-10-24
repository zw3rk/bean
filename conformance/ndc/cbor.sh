#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
#
# make ndc-cbor: write bean's `cbor-decoding` pragma report to OUT_DIR/cbor-decoding.json. Offline.
#   cbor.sh OUT_DIR
set -euo pipefail
# shellcheck source=conformance/ndc/lib.sh
. "$(dirname "$0")/lib.sh"
ndc_run_report ledger-conway ndcCborReport cbor-decoding "${1:?out dir}" 3600
