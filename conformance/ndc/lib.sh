# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
#
# Shared by the per-scenario drivers (cbor.sh, uplc.sh, ledger.sh, turbo.sh). Sourced, not run.

ndc_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
ndc_repo=$(cd "$ndc_dir/../.." && pwd)
GRADLE=${GRADLE:-nix develop -c gradle}

ndc_die() { echo "ndc: $*" >&2; exit 1; }

# ndc_mtime FILE: modification time in epoch seconds (BSD and GNU stat).
ndc_mtime() { stat -c %Y "$1" 2>/dev/null || stat -f %m "$1"; }

# ndc_run_report MODULE TASK SCENARIO_ID OUT_DIR TIMEOUT_SECS [extra gradle args...]
#
# Runs `:MODULE:TASK` (bounded by TIMEOUT_SECS, stdin from /dev/null), then requires JUnit evidence
# that the task EXECUTED tests in this run (a fresh TEST-*.xml with tests-skipped>=1, so a renamed or
# untagged class cannot pass with zero tests), then copies MODULE/build/reports/ndc/SCENARIO_ID.json
# to OUT_DIR. With NDC_SKIP_GRADLE=1 the Gradle run is skipped (it was run elsewhere, e.g. on a build
# host, and its results copied back) and the evidence must exist, show no failures, and match the report.
#
# Provenance (NDC-R2): after collecting, it writes OUT_DIR/../ndc-details/<report>.provenance.json
# (override the directory with NDC_DETAILS_DIR): commit, dirty flag and paths, Gradle task, the
# report's generated_at and SHA-256, host if known, and the binding of the commit to the report:
# "observed" (Gradle ran here, snapshot taken before) or "inferred-at-collection" (NDC_SKIP_GRADLE=1)
# (conformance/ndc/provenance.py). The sidecar is
# not in OUT_DIR because the report schemas forbid extra fields and validators scan OUT_DIR. Sibling
# reports of the same scenario written by the same run (`uplc-turbo.<basis>.json` beside
# `uplc-turbo.as-shipped.json`; same generated_at) get a sidecar too, since their driver copies them.
ndc_run_report() {
  local module=$1 task=$2 id=$3 out=$4 t=$5; shift 5
  local results="$ndc_repo/$module/build/test-results/$task"
  local report="$ndc_repo/$module/build/reports/ndc/$id.json"
  local stamp; stamp=$(mktemp)
  # shellcheck disable=SC2064
  trap "rm -f '$stamp'" RETURN
  local details=${NDC_DETAILS_DIR:-$(dirname "$out")/ndc-details}
  local start="" host="${NDC_BUILD_HOST:-}" binding=observed
  if [ "${NDC_SKIP_GRADLE:-0}" != 1 ]; then
    # Every sidecar of the scenario goes, not just this report's: a rerun that fails after the report
    # was copied could otherwise leave an old sibling sidecar (uplc-turbo.current-thread.provenance.json)
    # next to a new report. Exactly <base>.provenance.json and <base>.<basis>.provenance.json, so a
    # scenario whose id merely starts with this base (fake-scenario-2) keeps its sidecar.
    rm -f "$report" "$details/$id.provenance.json" "$details/${id%%.*}.provenance.json" \
      "$details/${id%%.*}".*.provenance.json
    # The tree as it is when the run starts: a tree dirty now but clean at collection is still dirty.
    start=$(python3 -I "$ndc_dir/provenance.py" snapshot --repo "$ndc_repo") \
      || ndc_die "$id: cannot snapshot the repository state"
    [ -n "$host" ] || host=$(hostname -s 2>/dev/null || true)
    # shellcheck disable=SC2086
    (cd "$ndc_repo" && timeout --foreground "$t" $GRADLE --no-daemon --continue "$@" ":$module:$task" < /dev/null) \
      || ndc_die "$id: :$module:$task failed (or exceeded ${t}s)"
  else
    # The run happened elsewhere: the commit is the local HEAD at collection, inferred, and only the
    # mtime scan below ties it to what the run measured.
    binding=inferred-at-collection
    touch -t 197001010000 "$stamp"
  fi
  # JUnit evidence: at least one testsuite that ran tests in this run (so a renamed or untagged
  # class cannot pass with zero tests) and no failures or errors in ANY suite (so a failed run
  # cannot pass on a report left behind by an earlier run). With NDC_SKIP_GRADLE=1 the XML and
  # the report were copied back from another run, so they must also belong together: the test
  # writes the report while the suite runs, hence report mtime <= XML mtime <= report mtime +
  # suite duration + 60 s. A stale report beside the XML of a later (failed) run fails this.
  local ok=0 x line n f e sk tm xm rptm
  while IFS= read -r -d '' x; do
    line=$(grep -m1 '<testsuite ' "$x" || true)
    n=$(printf '%s' "$line" | sed -n 's/.*[ ]tests="\([0-9]*\)".*/\1/p')
    f=$(printf '%s' "$line" | sed -n 's/.*[ ]failures="\([0-9]*\)".*/\1/p')
    e=$(printf '%s' "$line" | sed -n 's/.*[ ]errors="\([0-9]*\)".*/\1/p')
    sk=$(printf '%s' "$line" | sed -n 's/.*[ ]skipped="\([0-9]*\)".*/\1/p')
    [ "${f:-1}" = 0 ] && [ "${e:-1}" = 0 ] \
      || ndc_die "$id: $x reports failures=${f:-?} errors=${e:-?}; a failed run is not evidence"
    # Skipped tests executed nothing: only tests minus skipped counts as evidence.
    [ $(( ${n:-0} - ${sk:-0} )) -ge 1 ] && ok=1
    if [ "${NDC_SKIP_GRADLE:-0}" = 1 ] && [ -s "$report" ]; then
      tm=$(printf '%s' "$line" | sed -n 's/.*[ ]time="\([0-9]*\)[.0-9]*".*/\1/p')
      xm=$(ndc_mtime "$x"); rptm=$(ndc_mtime "$report")
      { [ "$rptm" -le "$xm" ] && [ "$xm" -le $((rptm + ${tm:-0} + 60)) ]; } \
        || ndc_die "$id: $report (mtime $rptm) is not from the run that wrote $x (mtime $xm, ${tm:-?}s): stale report"
    fi
  done < <(find "$results" -name 'TEST-*.xml' -newer "$stamp" -print0 2>/dev/null)
  [ $ok = 1 ] || ndc_die "$id: :$module:$task ran no tests in this run (class renamed or untagged?)"
  [ -s "$report" ] || ndc_die "$id: :$module:$task wrote no report at $report"
  # With NDC_SKIP_GRADLE=1 the report must also postdate the source it claims to measure: a file
  # under any module, the testkit, the build logic or these drivers that is newer than the
  # report means the run measured other code (for example a deliberately mutated tree). Modification
  # times, not commit times: a commit made after the run does not change what the run measured.
  if [ "${NDC_SKIP_GRADLE:-0}" = 1 ]; then
    # Every module's source tree (the module under test depends on others: ledger-conway on :cbor,
    # :crypto and :plutus-uplc, and so on, so the dependency closure is "all of them"), the testkit,
    # the Gradle build files (settings, properties, version catalog, the root and every module's
    # build script, buildSrc without its own build output) and these drivers.
    local newer scan=() p
    for p in "$ndc_repo"/*/src "$ndc_repo"/*/build.gradle.kts; do
      [ -e "$p" ] && scan+=("${p#"$ndc_repo"/}")
    done
    for p in buildSrc conformance/ndc settings.gradle.kts gradle.properties build.gradle.kts gradle; do
      [ -e "$ndc_repo/$p" ] && scan+=("$p")
    done
    newer=$(cd "$ndc_repo" && find "${scan[@]}" \
      \( -name __pycache__ -o -path buildSrc/build -o -path buildSrc/.gradle -o -path buildSrc/.kotlin \) -prune \
      -o -type f -newer "$report" -print 2>/dev/null | head -3)
    [ -z "$newer" ] \
      || ndc_die "$id: report predates the source (newer: $(printf '%s' "$newer" | tr '\n' ' ')): rerun the task"
  fi
  # A build host that records itself (<module>/build/reports/ndc/.ndc-build-host, written by the
  # copy-back wrapper) names the host of an NDC_SKIP_GRADLE=1 run; NDC_BUILD_HOST still wins.
  local hostfile; hostfile="$(dirname "$report")/.ndc-build-host"
  if [ -z "$host" ] && [ "${NDC_SKIP_GRADLE:-0}" = 1 ] && [ -s "$hostfile" ]; then
    host=$(head -n1 "$hostfile" | tr -d '\r\n')
  fi
  mkdir -p "$out"
  cp "$report" "$out/$id.json"
  echo "ndc: $id report written to $out/$id.json"
  # Provenance sidecars: this report and any same-run siblings (see the header).
  local base=${id%%.*} sib=() f2
  for f2 in "$(dirname "$report")/$base".*.json; do
    case "$f2" in *.diagnostics.json|*.provenance.json) continue ;; esac
    [ -f "$f2" ] && [ "$f2" != "$report" ] && sib+=(--sibling "$f2")
  done
  python3 -I "$ndc_dir/provenance.py" write --repo "$ndc_repo" --details "$details" \
    --task ":$module:$task" --start "$start" --host "$host" --binding "$binding" "${sib[@]+"${sib[@]}"}" "$out/$id.json" \
    || ndc_die "$id: cannot write the provenance sidecar into $details"
}
