#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fake_gradle="$TMP/fake-gradle"
cat >"$fake_gradle" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
out=""
for arg in "$@"; do
  case "$arg" in
    -PleiosProfileOutDir=*) out="${arg#-PleiosProfileOutDir=}" ;;
  esac
done
[ -n "$out" ] || { echo "missing Leios profile out dir" >&2; exit 1; }
mkdir -p "$out"
case "${FAKE_PROFILE_MODE:-ok}" in
  ok|errors10)
    cat >"$out/operation-summary.tsv" <<'TSV'
operation	samples	p50_nanos	p95_nanos	min_nanos	max_nanos
putEb	2	100	200	90	210
putVotes	2	150	250	140	260
query.ebByHash	2	50	80	40	90
query.votesByEb	2	60	90	50	100
query.voterParticipation	2	70	110	60	120
reopen	1	1000	1000	1000	1000
TSV
    ;;
  missing-op)
    cat >"$out/operation-summary.tsv" <<'TSV'
operation	samples	p50_nanos	p95_nanos	min_nanos	max_nanos
putEb	2	100	200	90	210
query.ebByHash	2	50	80	40	90
query.votesByEb	2	60	90	50	100
query.voterParticipation	2	70	110	60	120
reopen	1	1000	1000	1000	1000
TSV
    ;;
  *)
    echo "unknown fake mode" >&2
    exit 1
    ;;
esac
cat >"$out/operation-samples.tsv" <<'TSV'
operation	phase	sample_index	duration_nanos
putEb	load	1	100
TSV
if [ "${FAKE_PROFILE_MODE:-ok}" = "errors10" ]; then
  cat >"$out/summary.properties" <<'PROPS'
errors=10
PROPS
else
  cat >"$out/summary.properties" <<'PROPS'
errors=0
PROPS
fi
FAKE
chmod +x "$fake_gradle"

out="$TMP/report"
GRADLE_BIN="$fake_gradle" OUT_DIR="$out" RUN_ID="script-test" EBS=4 QUERY_SAMPLES=4 \
  "$ROOT/scripts/bean-index-leios-profile.sh" >/dev/null

[ -s "$out/environment.properties" ]
[ -s "$out/git-status.txt" ]
grep -F 'putVotes' "$out/operation-summary.tsv" >/dev/null
grep -F 'errors=0' "$out/summary.properties" >/dev/null

set +e
FAKE_PROFILE_MODE=missing-op GRADLE_BIN="$fake_gradle" OUT_DIR="$TMP/missing-op" RUN_ID="script-test-missing" EBS=4 QUERY_SAMPLES=4 \
  "$ROOT/scripts/bean-index-leios-profile.sh" >/dev/null 2>&1
status=$?
set -e
[ "$status" -ne 0 ] || { echo "expected missing operation profile to fail" >&2; exit 1; }

set +e
FAKE_PROFILE_MODE=errors10 GRADLE_BIN="$fake_gradle" OUT_DIR="$TMP/errors10" RUN_ID="script-test-errors" EBS=4 QUERY_SAMPLES=4 \
  "$ROOT/scripts/bean-index-leios-profile.sh" >/dev/null 2>&1
status=$?
set -e
[ "$status" -ne 0 ] || { echo "expected errors=10 profile to fail" >&2; exit 1; }

echo "bean-index Leios profile script test ok"
