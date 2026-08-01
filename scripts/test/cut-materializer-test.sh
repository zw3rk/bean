#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=scripts/test/cut-materializer-fixture.sh
source "$ROOT/scripts/test/cut-materializer-fixture.sh"

RESOLVER="$ROOT/scripts/architecture/resolve-three-owner-cut.sh"
MATERIALIZER="$ROOT/scripts/architecture/materialize-three-owner-rehearsal.sh"
KALXAS="$ROOT/scripts/architecture/materialize-kalxas-rehearsal.sh"
BITGONG="$ROOT/scripts/architecture/materialize-bitgongjakso-rehearsal.sh"
zw3rk="$ROOT/scripts/architecture/materialize-zw3rk-rehearsal.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-cut-materializer-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

expect_failure() {
  local label=$1
  local expected=$2
  shift 2
  local output
  if output=$("$@" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  [[ "$output" == *"$expected"* ]] \
    || fail "$label: expected '$expected', got: $output"
}

for command in "$RESOLVER" "$MATERIALIZER" "$KALXAS" "$BITGONG" "$zw3rk"; do
  [[ -x "$command" ]] || fail "missing executable $command"
done

fixture="$TMP/source"
cut_fixture_new_repository "$fixture"
cut_sha=$(git -C "$fixture" rev-parse HEAD)

"$RESOLVER" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --owner kalxas \
  --overlay config/architecture/kalxas-root-template \
  --output "$TMP/kalxas-resolution-a.tsv"
"$RESOLVER" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --owner kalxas \
  --overlay config/architecture/kalxas-root-template \
  --output "$TMP/kalxas-resolution-b.tsv"
cmp "$TMP/kalxas-resolution-a.tsv" "$TMP/kalxas-resolution-b.tsv" \
  || fail "resolver output is not deterministic"
grep -F $'100755\tblob\towned/bin/run.sh\tkalxas-product/bin/run.sh' \
  "$TMP/kalxas-resolution-a.tsv" >/dev/null \
  || fail "resolver omitted executable mode"
grep -F $'120000\tblob\towned/current-link\tkalxas-product/current-link' \
  "$TMP/kalxas-resolution-a.tsv" >/dev/null \
  || fail "resolver omitted symlink mode"
grep -F $'100644\tblob\tconfig/architecture/kalxas-root-template/README.md\tREADME.md' \
  "$TMP/kalxas-resolution-a.tsv" >/dev/null \
  || fail "resolver omitted root overlay"

printf 'dirty worktree content\n' >"$fixture/owned/current.txt"
"$KALXAS" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --output "$TMP/kalxas-a" \
  --evidence "$TMP/kalxas-a.evidence"
"$KALXAS" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --output "$TMP/kalxas-b" \
  --evidence "$TMP/kalxas-b.evidence"

[[ $(<"$TMP/kalxas-a/kalxas-product/current.txt") == "first revision" ]] \
  || fail "materializer read the dirty worktree instead of the committed CUT_SHA"
[[ -x "$TMP/kalxas-a/kalxas-product/bin/run.sh" ]] \
  || fail "materializer lost executable mode"
[[ -L "$TMP/kalxas-a/kalxas-product/current-link" ]] \
  || fail "materializer lost symlink"
[[ $(readlink "$TMP/kalxas-a/kalxas-product/current-link") == current.txt ]] \
  || fail "materializer changed symlink target"
[[ $(<"$TMP/kalxas-a/README.md") == "kalxas root" ]] \
  || fail "materializer did not apply committed overlay"
[[ $(<"$TMP/kalxas-a/buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt") \
    == "package com.zw3rk.bean.build" ]] \
  || fail "materializer rejected the checked-in root-build Kotlin package"
[[ $(<"$TMP/kalxas-a/presentation_expose/raw/summary.txt") \
    == "committed presentation source" ]] \
  || fail "materializer rejected a legitimate nested raw source path"
[[ $(<"$TMP/kalxas-a/.gitleaksignore") \
    == "fixture-identifiers.properties:generic-api-key:1" ]] \
  || fail "materializer did not preserve the exact root secret-scan baseline"
grep -F $'fixture-identifiers.properties:generic-api-key:1\t01b427e57c78224871d910739929f92ccc2ad86e99eaf8ac590fb904564d2add' \
  "$TMP/kalxas-a/.gitleaksignore.sha256" >/dev/null \
  || fail "materializer did not preserve the fingerprint digest binding"
cmp "$TMP/kalxas-a.evidence/tree.tsv" "$TMP/kalxas-b.evidence/tree.tsv" \
  || fail "materialized tree ledgers differ"
cmp "$TMP/kalxas-a.evidence/tuple.properties" "$TMP/kalxas-b.evidence/tuple.properties" \
  || fail "materialized tuples differ"

"$BITGONG" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --output "$TMP/bitgong" \
  --evidence "$TMP/bitgong.evidence"
"$zw3rk" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --output "$TMP/zw3rk" \
  --evidence "$TMP/zw3rk.evidence"
[[ $(<"$TMP/bitgong/bitgong-product/app.txt") == "bitgong source" ]] \
  || fail "Bitgongjakso wrapper selected the wrong source"
[[ $(<"$TMP/zw3rk/zw3rk-product/node.txt") == "zw3rk source" ]] \
  || fail "zw3rk wrapper selected the wrong source"

expect_failure "existing output" "output already exists" \
  "$KALXAS" --repository "$fixture" --cut-sha "$cut_sha" \
  --output "$TMP/kalxas-a" --evidence "$TMP/new-evidence"
expect_failure "existing evidence" "evidence path already exists" \
  "$KALXAS" --repository "$fixture" --cut-sha "$cut_sha" \
  --output "$TMP/new-output" --evidence "$TMP/kalxas-a.evidence"
expect_failure "relative output" "output path must be absolute" \
  "$KALXAS" --repository "$fixture" --cut-sha "$cut_sha" \
  --output relative-output --evidence "$TMP/relative-evidence"
expect_failure "output inside source" "output path is inside the source repository" \
  "$KALXAS" --repository "$fixture" --cut-sha "$cut_sha" \
  --output "$fixture/rehearsal" --evidence "$TMP/source-evidence"
expect_failure "short SHA" "CUT_SHA must be a full lowercase" \
  "$KALXAS" --repository "$fixture" --cut-sha "${cut_sha:0:12}" \
  --output "$TMP/short" --evidence "$TMP/short.evidence"
expect_failure "missing overlay" "committed overlay is absent" \
  "$MATERIALIZER" --repository "$fixture" --cut-sha "$cut_sha" \
  --owner kalxas --overlay config/architecture/absent-root-template \
  --output "$TMP/missing-overlay" --evidence "$TMP/missing-overlay.evidence"

historical_baseline="$TMP/historical-gitleaks-baseline"
mkdir -p "$historical_baseline"
git -C "$historical_baseline" init -q
git -C "$historical_baseline" config user.name "Historical Gitleaks fixture"
git -C "$historical_baseline" config user.email \
  "historical-gitleaks@example.invalid"
historical_path=historical-credential.properties
current_reviewed_path=current-reviewed-credential.properties
printf '%s\n' \
  'payment_credential=0123456789abcdef0123456789abcdef0123456789abcdef01234567' \
  >"$historical_baseline/$historical_path"
printf '%s\n' \
  'api_key = "Z5D31YJ7r1Qn8VgT2pL9mK4xC6bH0sWa"' \
  >"$historical_baseline/$current_reviewed_path"
cut_fixture_commit "$historical_baseline" "fixture: add historical false positive"
historical_commit=$(git -C "$historical_baseline" rev-parse HEAD)
historical_blob=$(
  git -C "$historical_baseline" rev-parse "$historical_commit:$historical_path"
)
current_reviewed_blob=$(
  git -C "$historical_baseline" \
    rev-parse "$historical_commit:$current_reviewed_path"
)
historical_blob_sha256=$(
  git -C "$historical_baseline" cat-file blob "$historical_blob" \
    | shasum -a 256 \
    | awk '{print $1}'
)
current_reviewed_blob_sha256=$(
  git -C "$historical_baseline" cat-file blob "$current_reviewed_blob" \
    | shasum -a 256 \
    | awk '{print $1}'
)
[[ "$historical_commit" =~ ^[0-9a-f]{40}$ \
  && "$historical_blob" =~ ^[0-9a-f]{40}$ \
  && "$current_reviewed_blob" =~ ^[0-9a-f]{40}$ \
  && "$historical_blob_sha256" =~ ^[0-9a-f]{64}$ \
  && "$current_reviewed_blob_sha256" =~ ^[0-9a-f]{64}$ ]] \
  || fail "historical Gitleaks fixture lacks exact commit/blob identities"

printf '%s\n' 'payment_credential=fixture-current-safe-value' \
  >"$historical_baseline/$historical_path"
cut_fixture_commit "$historical_baseline" "fixture: change current false-positive bytes"
current_blob=$(git -C "$historical_baseline" rev-parse "HEAD:$historical_path")
current_blob_sha256=$(
  git -C "$historical_baseline" cat-file blob "$current_blob" \
    | shasum -a 256 \
    | awk '{print $1}'
)
[[ "$current_blob" =~ ^[0-9a-f]{40}$ \
  && "$current_blob_sha256" =~ ^[0-9a-f]{64}$ \
  && "$current_blob_sha256" != "$historical_blob_sha256" ]] \
  || fail "historical and current Gitleaks fixture blobs are not distinct"

historical_fingerprint="$historical_commit:$historical_path:generic-api-key:1"
current_fingerprint="$current_reviewed_path:generic-api-key:1"
current_history_fingerprint="$historical_commit:$current_reviewed_path:generic-api-key:1"
printf '%s\n' "$current_fingerprint" \
  >"$historical_baseline/.gitleaksignore"
printf '%s\n' \
  $'fingerprint\tsha256' \
  "$current_fingerprint"$'\t'"$current_reviewed_blob_sha256" \
  >"$historical_baseline/.gitleaksignore.sha256"
printf '%s\n' \
  $'fingerprint\tblob\tsha256' \
  "$historical_fingerprint"$'\t'"$historical_blob"$'\t'"$historical_blob_sha256" \
  >"$historical_baseline/.gitleaks-history.sha256"
cut_fixture_commit "$historical_baseline" \
  "fixture: bind historical finding to its exact blob"

perl "$ROOT/scripts/architecture/cut-materializer.pl" \
  verify-gitleaks-baseline --staging "$historical_baseline"
(
  cd "$historical_baseline"
  gitleaks detect --no-banner --redact --no-git --source . \
    --gitleaks-ignore-path .gitleaksignore >/dev/null
) || fail "current-tree Gitleaks review did not remain independent"

empty_history_ignore="$TMP/empty-history-gitleaksignore"
history_report="$TMP/historical-gitleaks-report.json"
history_scan="$TMP/historical-gitleaks-scan"
: >"$empty_history_ignore"
git clone -q --no-local "$historical_baseline" "$history_scan"
rm "$history_scan/.gitleaksignore"
[[ ! -e "$history_scan/.gitleaksignore" \
  && ! -L "$history_scan/.gitleaksignore" ]] \
  || fail "full-history Gitleaks scan retained a repository ignore file"
gitleaks git --no-banner --redact --exit-code 0 \
  --gitleaks-ignore-path "$empty_history_ignore" \
  --report-format json --report-path "$history_report" \
  "$history_scan" >/dev/null
[[ -s "$history_report" ]] \
  || fail "unignored full-history Gitleaks scan emitted no findings"
history_fingerprints=$(
  perl -MJSON::PP -0777 -e '
    my $report = decode_json(<>);
    print join("\n", sort map { $_->{Fingerprint} // "" } @{$report}), "\n";
  ' "$history_report"
)
expected_history_fingerprints=$(printf '%s\n' \
  "$current_history_fingerprint" "$historical_fingerprint" | LC_ALL=C sort)
[[ "$history_fingerprints" == "$expected_history_fingerprints" ]] \
  || fail "full-history Gitleaks report differs from both exact reviewed findings"
perl "$ROOT/scripts/architecture/cut-materializer.pl" \
  verify-gitleaks-history-baseline \
  --staging "$historical_baseline" --report "$history_report"

duplicate_history_report="$TMP/duplicate-history-report.json"
perl -MJSON::PP -0777 -e '
  my $report = decode_json(<>);
  push @{$report}, {%{$report->[0]}};
  print JSON::PP->new->canonical->encode($report);
' "$history_report" >"$duplicate_history_report"
perl "$ROOT/scripts/architecture/cut-materializer.pl" \
  verify-gitleaks-history-baseline \
  --staging "$historical_baseline" --report "$duplicate_history_report" \
  2>"$TMP/duplicate-history-report.stderr" \
  && [[ ! -s "$TMP/duplicate-history-report.stderr" ]] \
  || fail "duplicate traversal of one exact historical finding was rejected"

missing_history_field_report="$TMP/missing-history-field-report.json"
perl -MJSON::PP -0777 -e '
  my $report = decode_json(<>);
  delete $report->[0]{Commit};
  print JSON::PP->new->canonical->encode($report);
' "$history_report" >"$missing_history_field_report"
expect_failure "historical Gitleaks report missing commit field" \
  "historical Gitleaks finding lacks required scalar fields" \
  perl "$ROOT/scripts/architecture/cut-materializer.pl" \
    verify-gitleaks-history-baseline \
    --staging "$historical_baseline" --report "$missing_history_field_report"

mismatched_history_field_report="$TMP/mismatched-history-field-report.json"
perl -MJSON::PP -0777 -e '
  my $report = decode_json(<>);
  $report->[0]{File} = "different-reviewed-path.properties";
  print JSON::PP->new->canonical->encode($report);
' "$history_report" >"$mismatched_history_field_report"
expect_failure "historical Gitleaks report fingerprint field mismatch" \
  "historical Gitleaks fingerprint fields do not match report" \
  perl "$ROOT/scripts/architecture/cut-materializer.pl" \
    verify-gitleaks-history-baseline \
    --staging "$historical_baseline" --report "$mismatched_history_field_report"

current_digest_baseline="$TMP/current-digest-gitleaks-baseline"
git clone -q --no-local "$historical_baseline" "$current_digest_baseline"
printf '%s\n' \
  $'fingerprint\tblob\tsha256' \
  "$historical_fingerprint"$'\t'"$historical_blob"$'\t'"$current_blob_sha256" \
  >"$current_digest_baseline/.gitleaks-history.sha256"
expect_failure "current-tip digest for historical Gitleaks finding" \
  "historical Gitleaks blob digest mismatch" \
  perl "$ROOT/scripts/architecture/cut-materializer.pl" \
    verify-gitleaks-history-baseline \
    --staging "$current_digest_baseline" --report "$history_report"

current_only_baseline="$TMP/current-only-gitleaks-baseline"
git clone -q --no-local "$historical_baseline" "$current_only_baseline"
printf '%s\n' \
  "$current_fingerprint" \
  "$historical_path:generic-api-key:1" \
  >"$current_only_baseline/.gitleaksignore"
printf '%s\n' \
  $'fingerprint\tsha256' \
  "$current_fingerprint"$'\t'"$current_reviewed_blob_sha256" \
  "$historical_path:generic-api-key:1"$'\t'"$current_blob_sha256" \
  >"$current_only_baseline/.gitleaksignore.sha256"
printf '%s\n' $'fingerprint\tblob\tsha256' \
  >"$current_only_baseline/.gitleaks-history.sha256"
perl "$ROOT/scripts/architecture/cut-materializer.pl" \
  verify-gitleaks-baseline --staging "$current_only_baseline"
expect_failure "changed historical bytes claimed by current-tree review" \
  "historical Gitleaks finding differs from reviewed current bytes" \
  perl "$ROOT/scripts/architecture/cut-materializer.pl" \
    verify-gitleaks-history-baseline \
    --staging "$current_only_baseline" --report "$history_report"

changed_baseline="$TMP/changed-baseline-source"
git clone -q "$fixture" "$changed_baseline"
git -C "$changed_baseline" config user.name "Changed baseline fixture"
git -C "$changed_baseline" config user.email "changed-baseline@example.invalid"
printf '%s\n' \
  'payment_credential=76543210fedcba9876543210fedcba9876543210fedcba9876543210' \
  >"$changed_baseline/config/architecture/kalxas-root-template/fixture-identifiers.properties"
cut_fixture_commit "$changed_baseline" "fixture: change ignored value at the same coordinate"
changed_baseline_sha=$(git -C "$changed_baseline" rev-parse HEAD)
expect_failure "same-coordinate changed secret" \
  "gitleaks baseline source digest changed" \
  "$KALXAS" --repository "$changed_baseline" --cut-sha "$changed_baseline_sha" \
  --output "$TMP/changed-baseline" \
  --evidence "$TMP/changed-baseline.evidence"

for forbidden_root in build raw; do
  forbidden="$TMP/forbidden-$forbidden_root-source"
  git clone -q "$fixture" "$forbidden"
  git -C "$forbidden" config user.name "Forbidden root fixture"
  git -C "$forbidden" config user.email "forbidden-root@example.invalid"
  mkdir -p "$forbidden/config/architecture/kalxas-root-template/$forbidden_root"
  printf 'must not materialize\n' \
    >"$forbidden/config/architecture/kalxas-root-template/$forbidden_root/content.txt"
  git -C "$forbidden" add -f -- \
    "config/architecture/kalxas-root-template/$forbidden_root/content.txt"
  cut_fixture_commit "$forbidden" "fixture: add forbidden root $forbidden_root"
  forbidden_sha=$(git -C "$forbidden" rev-parse HEAD)
  expect_failure "root $forbidden_root destination" \
    "forbidden root component '$forbidden_root'" \
    "$KALXAS" --repository "$forbidden" --cut-sha "$forbidden_sha" \
    --output "$TMP/forbidden-$forbidden_root" \
    --evidence "$TMP/forbidden-$forbidden_root.evidence"
done

unsafe="$TMP/unsafe-source"
git clone -q "$fixture" "$unsafe"
git -C "$unsafe" config user.name "Unsafe fixture"
git -C "$unsafe" config user.email "unsafe@example.invalid"
rm "$unsafe/config/architecture/kalxas-root-template/README.md"
ln -s /etc/passwd "$unsafe/config/architecture/kalxas-root-template/README.md"
cut_fixture_commit "$unsafe" "fixture: add unsafe absolute symlink"
unsafe_sha=$(git -C "$unsafe" rev-parse HEAD)
expect_failure "unsafe symlink" "unsafe symlink target" \
  "$KALXAS" --repository "$unsafe" --cut-sha "$unsafe_sha" \
  --output "$TMP/unsafe" --evidence "$TMP/unsafe.evidence"

secret="$TMP/secret-source"
git clone -q "$fixture" "$secret"
git -C "$secret" config user.name "Secret fixture"
git -C "$secret" config user.email "secret@example.invalid"
printf '%s\n' \
  '[[rules]]' \
  'id = "poisoned-no-match"' \
  'description = "ambient config must not replace the default policy"' \
  "regex = '''THIS_LITERAL_MUST_NEVER_APPEAR_4f320248c9b34f72'''" \
  >"$TMP/poisoned-gitleaks.toml"
printf 'api_key = "Z5D31YJ7r1Qn8VgT2pL9mK4xC6bH0sWa"\n' \
  >"$secret/config/architecture/kalxas-root-template/secret.env"
cut_fixture_commit "$secret" "fixture: add detected secret"
secret_sha=$(git -C "$secret" rev-parse HEAD)
expect_failure "secret scan" "leaks found" \
  env \
  GITLEAKS_CONFIG="$TMP/poisoned-gitleaks.toml" \
  GITLEAKS_CONFIG_TOML="$(<"$TMP/poisoned-gitleaks.toml")" \
  "$KALXAS" --repository "$secret" --cut-sha "$secret_sha" \
  --output "$TMP/secret" --evidence "$TMP/secret.evidence"
[[ ! -e "$TMP/secret" && ! -e "$TMP/secret.evidence" ]] \
  || fail "secret rejection left partial outputs"

fallback="$TMP/fallback-source"
git clone -q "$fixture" "$fallback"
git -C "$fallback" config user.name "Fallback fixture"
git -C "$fallback" config user.email "fallback@example.invalid"
printf 'pluginManagement { includeBuild("../zw3rk") }\n' \
  >"$fallback/config/architecture/kalxas-root-template/settings.gradle.kts"
cut_fixture_commit "$fallback" "fixture: add sibling source fallback"
fallback_sha=$(git -C "$fallback" rev-parse HEAD)
expect_failure "source fallback" "forbidden source/dependency fallback" \
  "$KALXAS" --repository "$fallback" --cut-sha "$fallback_sha" \
  --output "$TMP/fallback" --evidence "$TMP/fallback.evidence"

collision="$TMP/collision-source"
git clone -q "$fixture" "$collision"
git -C "$collision" config user.name "Collision fixture"
git -C "$collision" config user.email "collision@example.invalid"
printf 'collision\n' >"$collision/owned/README.md"
cut_fixture_commit "$collision" "fixture: add case-fold destination collision"
perl -pi -e \
  's/\tkalxas-product\tkalxas\t/\treadme.md\tkalxas\t/' \
  "$collision/config/architecture/kalxas-extraction.paths"
cut_fixture_commit "$collision" "fixture: map owner tree over root template"
collision_sha=$(git -C "$collision" rev-parse HEAD)
expect_failure "case-fold collision" "case-fold-equivalent destination" \
  "$KALXAS" --repository "$collision" --cut-sha "$collision_sha" \
  --output "$TMP/collision" --evidence "$TMP/collision.evidence"

conditional="$TMP/conditional-source"
git clone -q "$fixture" "$conditional"
git -C "$conditional" config user.name "Conditional fixture"
git -C "$conditional" config user.email "conditional@example.invalid"
cut_fixture_make_conditional_commit "$conditional"
conditional_sha=$(git -C "$conditional" rev-parse HEAD)
expect_failure "conditional manifest" "unresolved conditional paths" \
  "$KALXAS" --repository "$conditional" --cut-sha "$conditional_sha" \
  --output "$TMP/conditional" --evidence "$TMP/conditional.evidence"

printf 'PASS: deterministic three-owner snapshot materializers\n'
