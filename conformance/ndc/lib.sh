# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
#
# Shared by the per-scenario drivers (cbor.sh, uplc.sh, ledger.sh, turbo.sh). Sourced, not run.

ndc_repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
GRADLE=${GRADLE:-nix develop -c gradle}

ndc_die() { echo "ndc: $*" >&2; exit 1; }

# ndc_run_report MODULE TASK SCENARIO_ID OUT_DIR TIMEOUT_SECS [extra gradle args...]
#
# Runs `:MODULE:TASK` (bounded by TIMEOUT_SECS, stdin from /dev/null), then requires JUnit evidence
# that the task EXECUTED tests in this run (a fresh TEST-*.xml with tests>=1, so a renamed or
# untagged class cannot pass with zero tests), then copies MODULE/build/reports/ndc/SCENARIO_ID.json
# to OUT_DIR. With NDC_SKIP_GRADLE=1 the Gradle run is skipped (it was run elsewhere, e.g. on a build
# host, and its results copied back) and the evidence only has to exist.
ndc_run_report() {
  local module=$1 task=$2 id=$3 out=$4 t=$5; shift 5
  local results="$ndc_repo/$module/build/test-results/$task"
  local report="$ndc_repo/$module/build/reports/ndc/$id.json"
  local stamp; stamp=$(mktemp)
  # shellcheck disable=SC2064
  trap "rm -f '$stamp'" RETURN
  if [ "${NDC_SKIP_GRADLE:-0}" != 1 ]; then
    rm -f "$report"
    # shellcheck disable=SC2086
    (cd "$ndc_repo" && timeout --foreground "$t" $GRADLE --no-daemon --continue "$@" ":$module:$task" < /dev/null) \
      || ndc_die "$id: :$module:$task failed (or exceeded ${t}s)"
  else
    touch -t 197001010000 "$stamp"
  fi
  local ok=0 x n
  for x in $(find "$results" -name 'TEST-*.xml' -newer "$stamp" 2>/dev/null); do
    n=$(sed -n 's/.*<testsuite [^>]*tests="\([0-9]*\)".*/\1/p' "$x" | head -1)
    [ "${n:-0}" -ge 1 ] && ok=1
  done
  [ $ok = 1 ] || ndc_die "$id: :$module:$task ran no tests in this run (class renamed or untagged?)"
  [ -s "$report" ] || ndc_die "$id: :$module:$task wrote no report at $report"
  mkdir -p "$out"
  cp "$report" "$out/$id.json"
  echo "ndc: $id report written to $out/$id.json"
}
