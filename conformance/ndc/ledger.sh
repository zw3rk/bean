#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
#
# make ndc-ledger / ndc-ledger-baseline: write bean's `ledger-rules` pragma report to
# OUT_DIR/ledger-rules.json. Offline.
#   ledger.sh OUT_DIR
#
# The run also applies the exact-equality ratchet conformance/ndc/ledger-rules.ratchet.json: it
# fails, naming every fixture id that differs, when bean's behaviour changed in either direction.
# With NDC_LEDGER_BASELINE=1 (make ndc-ledger-baseline) the ratchet is rewritten from this run
# instead; do that in a triage commit that says why each changed id changed. With NDC_SKIP_GRADLE=1
# nothing is run (the task ran elsewhere, e.g. on a build host): only the evidence is collected.
set -euo pipefail
# shellcheck source=conformance/ndc/lib.sh
. "$(dirname "$0")/lib.sh"
extra=()
if [ "${NDC_LEDGER_BASELINE:-0}" = 1 ]; then
  extra+=(-Dndc.ledger.writeBaseline=true)
fi
ndc_run_report ledger-conway ndcLedgerReport ledger-rules "${1:?out dir}" 3600 "${extra[@]+"${extra[@]}"}"
