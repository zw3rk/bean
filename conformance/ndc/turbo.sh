#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
#
# make ndc-turbo: measure the uplc-turbo benchmark subset and write OUT_DIR/uplc-turbo.json.
# Offline, opt-in, bounded by NDC_TURBO_TIMEOUT seconds.
#   turbo.sh OUT_DIR
set -euo pipefail
# shellcheck source=conformance/ndc/lib.sh
. "$(dirname "$0")/lib.sh"
ndc_die "uplc-turbo: not implemented yet (NDC-12)"
