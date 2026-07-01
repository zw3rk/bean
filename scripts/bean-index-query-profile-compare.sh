#!/usr/bin/env bash
#
# Compare two bean-index query-profile report directories for canonical disabled-regression checks.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

die() { printf '[bean-index-query-profile-compare] ERROR: %s\n' "$*" >&2; exit 1; }

BASELINE_DIR="${1:-${BASELINE_DIR:-}}"
CANDIDATE_DIR="${2:-${CANDIDATE_DIR:-}}"
OUT_DIR="${3:-${OUT_DIR:-}}"
[ -n "$BASELINE_DIR" ] || die "missing baseline query-profile directory"
[ -n "$CANDIDATE_DIR" ] || die "missing candidate query-profile directory"
[ -n "$OUT_DIR" ] || OUT_DIR="$ROOT/lode/reports/bean-index-query-profile-compare/$(date -u +"%Y%m%dT%H%M%SZ")"

BASELINE_SUMMARY="$BASELINE_DIR/query-summary.tsv"
CANDIDATE_SUMMARY="$CANDIDATE_DIR/query-summary.tsv"
[ -s "$BASELINE_SUMMARY" ] || die "missing baseline query-summary.tsv: $BASELINE_SUMMARY"
[ -s "$CANDIDATE_SUMMARY" ] || die "missing candidate query-summary.tsv: $CANDIDATE_SUMMARY"
BASELINE_ENV="$BASELINE_DIR/environment.properties"
CANDIDATE_ENV="$CANDIDATE_DIR/environment.properties"

mkdir -p "$OUT_DIR"

P50_FACTOR="${P50_FACTOR:-1.25}"
P95_FACTOR="${P95_FACTOR:-1.25}"
ABSOLUTE_SLACK_MS="${ABSOLUTE_SLACK_MS:-2.0}"
EXCLUDE_CATEGORY_REGEX="${EXCLUDE_CATEGORY_REGEX:-^(known_heavy|suspect)$}"
REQUIRE_MATCHING_ENV="${REQUIRE_MATCHING_ENV:-1}"
MATCH_ENV_KEYS="${MATCH_ENV_KEYS:-network immutabledb lsm_dir rocksdb_dir route_include_regex route_exclude_regex category_include_regex category_exclude_regex}"
REQUIRE_NO_LEIOS="${REQUIRE_NO_LEIOS:-1}"

require_number() {
  local name="$1" value="$2" allow_zero="$3"
  local predicate="positive"
  [ "$allow_zero" = "1" ] && predicate="non-negative"
  awk -v value="$value" -v allow_zero="$allow_zero" '
    BEGIN {
      if (value !~ /^[0-9]+([.][0-9]+)?$/) {
        exit 1
      }
      if (allow_zero == "1") {
        exit (value + 0) >= 0 ? 0 : 1
      }
      exit (value + 0) > 0 ? 0 : 1
    }
  ' || die "$name must be numeric and $predicate: $value"
}

require_number P50_FACTOR "$P50_FACTOR" 0
require_number P95_FACTOR "$P95_FACTOR" 0
require_number ABSOLUTE_SLACK_MS "$ABSOLUTE_SLACK_MS" 1

prop_value() {
  local file="$1" key="$2"
  awk -F= -v key="$key" '
    $1 == key {
      print substr($0, index($0, "=") + 1)
      found = 1
      exit
    }
    END { exit found ? 0 : 1 }
  ' "$file"
}

require_no_leios_report() {
  local label="$1" dir="$2" env_file="$3" leios
  [ -s "$env_file" ] || die "missing $label environment.properties: $env_file"
  leios="$(prop_value "$env_file" leios_enabled)" \
    || die "$label report missing leios_enabled=false marker"
  [ "$leios" = "false" ] \
    || die "$label query profile was not run with Leios disabled: leios_enabled=$leios"
  if [ -d "$dir/runtime" ] \
    && find "$dir/runtime" -type f -name '*.command' -print0 \
      | xargs -0 grep -Eq -- '(^|[[:space:]])--leios([[:space:]]|$)'; then
    die "$label runtime command includes --leios"
  fi
}

if [ "$REQUIRE_MATCHING_ENV" = "1" ]; then
  [ -s "$BASELINE_ENV" ] || die "missing baseline environment.properties: $BASELINE_ENV"
  [ -s "$CANDIDATE_ENV" ] || die "missing candidate environment.properties: $CANDIDATE_ENV"
  for key in $MATCH_ENV_KEYS; do
    baseline_value="$(prop_value "$BASELINE_ENV" "$key")" \
      || die "baseline environment missing required key: $key"
    candidate_value="$(prop_value "$CANDIDATE_ENV" "$key")" \
      || die "candidate environment missing required key: $key"
    [ "$baseline_value" = "$candidate_value" ] \
      || die "environment mismatch for $key: baseline='$baseline_value' candidate='$candidate_value'"
  done
fi

if [ "$REQUIRE_NO_LEIOS" = "1" ]; then
  require_no_leios_report baseline "$BASELINE_DIR" "$BASELINE_ENV"
  require_no_leios_report candidate "$CANDIDATE_DIR" "$CANDIDATE_ENV"
fi

{
  printf 'baseline_dir=%s\n' "$(cd "$BASELINE_DIR" && pwd -P)"
  printf 'candidate_dir=%s\n' "$(cd "$CANDIDATE_DIR" && pwd -P)"
  printf 'require_matching_env=%s\n' "$REQUIRE_MATCHING_ENV"
  printf 'match_env_keys=%s\n' "$MATCH_ENV_KEYS"
  printf 'require_no_leios=%s\n' "$REQUIRE_NO_LEIOS"
  printf 'p50_factor=%s\n' "$P50_FACTOR"
  printf 'p95_factor=%s\n' "$P95_FACTOR"
  printf 'absolute_slack_ms=%s\n' "$ABSOLUTE_SLACK_MS"
  printf 'excluded_category_regex=%s\n' "$EXCLUDE_CATEGORY_REGEX"
} >"$OUT_DIR/inputs.properties"

set +e
awk -F'\t' -v OFS='\t' \
  -v comparison="$OUT_DIR/comparison.tsv" \
  -v summary="$OUT_DIR/summary.properties" \
  -v p50Factor="$P50_FACTOR" \
  -v p95Factor="$P95_FACTOR" \
  -v slack="$ABSOLUTE_SLACK_MS" \
  -v excludeCategory="$EXCLUDE_CATEGORY_REGEX" '
  function remember_header(file,    i) {
    for (i = 1; i <= NF; i++) {
      h[file, $i] = i
    }
  }
  function require_header(file, name) {
    if (!((file, name) in h)) {
      print "missing required query-summary column: " name > "/dev/stderr"
      badHeader = 1
    }
  }
  function value(file, name) {
    return $(h[file, name])
  }
  function numeric(v) {
    return v ~ /^[0-9]+([.][0-9]+)?$/
  }
  function keep(file,    category, errors, p50, p95) {
    category = value(file, "category")
    errors = value(file, "errors")
    p50 = value(file, "p50_ms")
    p95 = value(file, "p95_ms")
    if (category ~ excludeCategory) {
      return 0
    }
    if (errors != "0") {
      return 0
    }
    return numeric(p50) && numeric(p95)
  }
  function key(file) {
    return value(file, "backend") SUBSEP value(file, "route_id")
  }
  BEGIN {
    print "backend", "route_id", "category", "surface", "method", \
      "baseline_p50_ms", "candidate_p50_ms", "p50_allowed_ms", "p50_ratio", \
      "baseline_p95_ms", "candidate_p95_ms", "p95_allowed_ms", "p95_ratio", "verdict" > comparison
  }
  FNR == 1 {
    file++
    remember_header(file)
    require_header(file, "backend")
    require_header(file, "route_id")
    require_header(file, "category")
    require_header(file, "surface")
    require_header(file, "method")
    require_header(file, "errors")
    require_header(file, "p50_ms")
    require_header(file, "p95_ms")
    if (badHeader) {
      exit 4
    }
    next
  }
  file == 1 {
    if (!keep(file)) {
      next
    }
    k = key(file)
    bCategory[k] = value(file, "category")
    bSurface[k] = value(file, "surface")
    bMethod[k] = value(file, "method")
    bP50[k] = value(file, "p50_ms") + 0
    bP95[k] = value(file, "p95_ms") + 0
    bSeen[k] = 1
    next
  }
  file == 2 {
    if (!keep(file)) {
      next
    }
    k = key(file)
    cP50[k] = value(file, "p50_ms") + 0
    cP95[k] = value(file, "p95_ms") + 0
    cSeen[k] = 1
    next
  }
  END {
    for (k in cSeen) {
      if (!(k in bSeen)) {
        incomparable++
        continue
      }
      split(k, parts, SUBSEP)
      allowed50 = bP50[k] * p50Factor + slack
      allowed95 = bP95[k] * p95Factor + slack
      ratio50 = bP50[k] == 0 ? 0 : cP50[k] / bP50[k]
      ratio95 = bP95[k] == 0 ? 0 : cP95[k] / bP95[k]
      verdict = (cP50[k] <= allowed50 && cP95[k] <= allowed95) ? "pass" : "regression"
      if (verdict == "regression") {
        regressions++
      }
      compared++
      printf "%s\t%s\t%s\t%s\t%s\t%.6f\t%.6f\t%.6f\t%.6f\t%.6f\t%.6f\t%.6f\t%.6f\t%s\n", \
        parts[1], parts[2], bCategory[k], bSurface[k], bMethod[k], \
        bP50[k], cP50[k], allowed50, ratio50, bP95[k], cP95[k], allowed95, ratio95, verdict >> comparison
    }
    print "compared_routes=" (compared + 0) > summary
    print "regressions=" (regressions + 0) >> summary
    print "incomparable_routes=" (incomparable + 0) >> summary
    print "p50_factor=" p50Factor >> summary
    print "p95_factor=" p95Factor >> summary
    print "absolute_slack_ms=" slack >> summary
    print "excluded_category_regex=" excludeCategory >> summary
    if (compared == 0) {
      exit 3
    }
    if (regressions > 0) {
      exit 2
    }
  }
' "$BASELINE_SUMMARY" "$CANDIDATE_SUMMARY"
status=$?
set -e

case "$status" in
  0) ;;
  2) printf '[bean-index-query-profile-compare] regression detected; see %s\n' "$OUT_DIR/comparison.tsv" >&2 ;;
  3) die "no comparable canonical routes" ;;
  *) die "comparison failed with status $status" ;;
esac

exit "$status"
