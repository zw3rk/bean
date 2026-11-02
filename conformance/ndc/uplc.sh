#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
#
# make ndc-uplc: write bean's `uplc-conformance` pragma report to OUT_DIR/uplc-conformance.json. Offline.
#   uplc.sh OUT_DIR
set -euo pipefail
# shellcheck source=conformance/ndc/lib.sh
. "$(dirname "$0")/lib.sh"
GRADLE="${GRADLE:-./gradlew} -Dndc.uplc.strictParse=true" \
  ndc_run_report plutus-uplc ndcUplcReport uplc-conformance "${1:?out dir}" 3600
