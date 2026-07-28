#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
CHECKER="$ROOT/scripts/check-owner-coordinate-conversion.sh"
PLACEMENT_CHECKER="$ROOT/scripts/check-shared-path-placement.sh"
CONTRACT_REL=config/architecture/owner-root-coordinate-conversion.tsv
PLACEMENT_REL=config/architecture/shared-path-placement.tsv
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-owner-coordinate-readiness-test.XXXXXX")
TMP=$(cd "$TMP" && pwd -P)
trap 'rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

assert_contains() {
  local label=$1
  local haystack=$2
  local needle=$3
  [[ "$haystack" == *"$needle"* ]] \
    || fail "$label: expected '$needle', got: $haystack"
}

expect_failure() {
  local label=$1
  local expected=$2
  shift 2
  local output
  if output=$("$@" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  assert_contains "$label" "$output" "$expected"
}

write_owner_manifest() {
  local output=$1
  local owner=$2
  local cut_sha=$3
  local version=$4
  local payload_sha
  payload_sha=$(printf '%s' "$owner:$cut_sha:$version" | shasum -a 256 | awk '{print $1}')
  {
    printf 'format=bean-owner-cold-proof-bundle-v1\n'
    printf 'owner=%s\n' "$owner"
    printf 'cut_sha=%s\n' "$cut_sha"
    printf 'version=%s\n' "$version"
    printf 'path\tsha256\n'
    printf 'buildSrc/gradle.lockfile\t%s\n' "$payload_sha"
  } >"$output"
}

write_acceptance_manifest() {
  local output=$1
  local cut_sha=$2
  local version=$3
  local zw3rk_manifest=$4
  local bitgong_manifest=$5
  local kalxas_manifest=$6
  {
    printf 'format=bean-local-split-acceptance-bundle-v1\n'
    printf 'source_sha=%s\n' "$cut_sha"
    printf 'census_base_sha=%s\n' "$cut_sha"
    printf 'version=%s\n' "$version"
    printf 'decision=ADR-0041\n'
    printf 'authority_scope=LOCAL_THREE_REPOSITORY_SPLIT_ONLY\n'
    printf 'machine_proof_scope=artifact+configuration+native+distribution+global-closure\n'
    printf 'path\tsha256\n'
    printf 'owners/bitgongjakso/bundle-manifest.tsv\t%s\n' \
      "$(sha256_file "$bitgong_manifest")"
    printf 'owners/zw3rk/bundle-manifest.tsv\t%s\n' "$(sha256_file "$zw3rk_manifest")"
    printf 'owners/kalxas/bundle-manifest.tsv\t%s\n' \
      "$(sha256_file "$kalxas_manifest")"
  } >"$output"
}

write_proof_inputs() {
  local directory=$1
  local cut_sha=$2
  local version="0.1.0-cut.${cut_sha:0:12}"
  mkdir -p "$directory"
  write_owner_manifest "$directory/zw3rk.tsv" zw3rk "$cut_sha" "$version"
  write_owner_manifest \
    "$directory/bitgongjakso.tsv" bitgongjakso "$cut_sha" "$version"
  write_owner_manifest "$directory/kalxas.tsv" kalxas "$cut_sha" "$version"
  write_acceptance_manifest \
    "$directory/acceptance.tsv" "$cut_sha" "$version" \
    "$directory/zw3rk.tsv" "$directory/bitgongjakso.tsv" "$directory/kalxas.tsv"
}

write_transition_record() {
  local output=$1
  local candidate_sha=$2
  local contract_sha=$3
  local inputs=$4
  {
    printf 'format=bean-owner-coordinate-readiness-transition-v1\n'
    printf 'candidate_cut_sha=%s\n' "$candidate_sha"
    printf 'version=0.1.0-cut.%s\n' "${candidate_sha:0:12}"
    printf 'coordinate_contract_sha256=%s\n' "$contract_sha"
    printf 'zw3rk_owner_manifest_sha256=%s\n' "$(sha256_file "$inputs/zw3rk.tsv")"
    printf 'bitgongjakso_owner_manifest_sha256=%s\n' \
      "$(sha256_file "$inputs/bitgongjakso.tsv")"
    printf 'kalxas_owner_manifest_sha256=%s\n' \
      "$(sha256_file "$inputs/kalxas.tsv")"
    printf 'acceptance_manifest_sha256=%s\n' \
      "$(sha256_file "$inputs/acceptance.tsv")"
    printf 'terminal_replay_required=true\n'
    printf 'reviewer=fixture.reviewer\n'
    printf 'reviewed_at=2026-07-28T00:00:00Z\n'
  } >"$output"
}

write_terminal_closure() {
  local output=$1
  local terminal_sha=$2
  local contract_sha=$3
  local inputs=$4
  {
    printf 'format=bean-owner-coordinate-terminal-closure-v1\n'
    printf 'terminal_cut_sha=%s\n' "$terminal_sha"
    printf 'version=0.1.0-cut.%s\n' "${terminal_sha:0:12}"
    printf 'coordinate_contract_sha256=%s\n' "$contract_sha"
    printf 'zw3rk_owner_manifest_sha256=%s\n' "$(sha256_file "$inputs/zw3rk.tsv")"
    printf 'bitgongjakso_owner_manifest_sha256=%s\n' \
      "$(sha256_file "$inputs/bitgongjakso.tsv")"
    printf 'kalxas_owner_manifest_sha256=%s\n' \
      "$(sha256_file "$inputs/kalxas.tsv")"
    printf 'acceptance_manifest_sha256=%s\n' \
      "$(sha256_file "$inputs/acceptance.tsv")"
    printf 'status=TERMINAL_COLD_PROOF_ACCEPTED\n'
    printf 'closed_at=2026-07-28T01:00:00Z\n'
  } >"$output"
}

proof_args() {
  local inputs=$1
  printf '%s\n' \
    --zw3rk-owner-manifest "$inputs/zw3rk.tsv" \
    --bitgongjakso-owner-manifest "$inputs/bitgongjakso.tsv" \
    --kalxas-owner-manifest "$inputs/kalxas.tsv" \
    --acceptance-manifest "$inputs/acceptance.tsv"
}

[[ -x "$CHECKER" ]] || fail "missing executable checker: $CHECKER"
[[ -x "$PLACEMENT_CHECKER" ]] \
  || fail "missing executable checker: $PLACEMENT_CHECKER"

output=$("$CHECKER" "$ROOT" 2>&1) \
  || fail "current coordinate contract failed: $output"
assert_contains "pending contract" "$output" \
  $'COORDINATES\trows=51\tbitgongjakso=30\tkalxas=21\tstatus=CONVERTED_DUAL_CONTEXT_PENDING_COLD_PROOF'
assert_contains "pending proof status" "$output" \
  $'PROOF_STATUS\tPENDING_COLD_PROOF'

coordinate_fixture="$TMP/coordinate-source"
git clone -q --shared "$ROOT" "$coordinate_fixture"
contract="$coordinate_fixture/$CONTRACT_REL"
contract_backup="$TMP/coordinate-contract.tsv"
cp "$contract" "$contract_backup"

restore_contract() {
  cp "$contract_backup" "$contract"
}

perl -pi -e \
  'if ($. == 1) { s/required_coordinate/required_artifact/ }' "$contract"
expect_failure "malformed header" "coordinate contract header mismatch" \
  "$CHECKER" "$coordinate_fixture"
restore_contract

perl -pi -e \
  'if ($. == 2) { s/com[.]zw3rk[.]bean:cbor/com.zw3rk.bean:stale/ }' \
  "$contract"
expect_failure "stale coordinate" "coordinate differs from the zw3rk artifact family" \
  "$CHECKER" "$coordinate_fixture"
restore_contract

perl -ni -e 'print unless eof' "$contract"
expect_failure "non-51 contract" "expected 51 coordinate rows" \
  "$CHECKER" "$coordinate_fixture"
restore_contract

perl -pi -e \
  'if ($. == 2) { s/CONVERTED_DUAL_CONTEXT_PENDING_COLD_PROOF/CONVERTED_DUAL_CONTEXT_CANDIDATE_ACCEPTED/ }' \
  "$contract"
expect_failure "mixed status" \
  "coordinate rows must atomically retain CONVERTED_DUAL_CONTEXT_PENDING_COLD_PROOF" \
  "$CHECKER" "$coordinate_fixture"
restore_contract

perl -pi -e \
  's/CONVERTED_DUAL_CONTEXT_PENDING_COLD_PROOF/TERMINAL_COLD_PROOF_ACCEPTED/g' \
  "$contract"
expect_failure "source terminal claim" \
  "terminal cold-proof status is external evidence and is forbidden in the source contract" \
  "$CHECKER" "$coordinate_fixture"
restore_contract

transition_fixture="$TMP/transition-source"
git clone -q --shared "$ROOT" "$transition_fixture"
mkdir -p "$transition_fixture/scripts"
cp "$CHECKER" "$transition_fixture/scripts/check-owner-coordinate-conversion.sh"
cp "$PLACEMENT_CHECKER" "$transition_fixture/scripts/check-shared-path-placement.sh"
git -C "$transition_fixture" add \
  scripts/check-owner-coordinate-conversion.sh scripts/check-shared-path-placement.sh
git -C "$transition_fixture" config user.name "coordinate readiness fixture"
git -C "$transition_fixture" config user.email "coordinate-readiness@example.invalid"
git -C "$transition_fixture" config commit.gpgSign false
git -C "$transition_fixture" commit --allow-empty -qm \
  "fixture: select coordinate readiness candidate"
candidate_sha=$(git -C "$transition_fixture" rev-parse HEAD)
contract_sha=$(sha256_file "$transition_fixture/$CONTRACT_REL")
candidate_inputs="$TMP/candidate-inputs"
write_proof_inputs "$candidate_inputs" "$candidate_sha"
transition_record="$TMP/transition.properties"
write_transition_record \
  "$transition_record" "$candidate_sha" "$contract_sha" "$candidate_inputs"

perl -pi -e \
  'if (m{^config/architecture/owner-root-coordinate-conversion[.]tsv\t}) { s/\tBLOCKED$/\tREADY/ }' \
  "$transition_fixture/$PLACEMENT_REL"
git -C "$transition_fixture" add "$PLACEMENT_REL"
git -C "$transition_fixture" commit -qm "fixture: request coordinate terminal replay"
terminal_sha=$(git -C "$transition_fixture" rev-parse HEAD)

mapfile -t candidate_proof_args < <(proof_args "$candidate_inputs")
transition_output=$(
  "$CHECKER" \
    --transition-record "$transition_record" \
    "${candidate_proof_args[@]}" \
    "$transition_fixture" 2>&1
) || fail "valid C-to-T transition failed: $transition_output"
assert_contains "transition acceptance" "$transition_output" \
  $'PROOF_STATUS\tCANDIDATE_ACCEPTED_TERMINAL_REPLAY_REQUIRED'

bad_record="$TMP/bad-transition.properties"
grep -v '^zw3rk_owner_manifest_sha256=' "$transition_record" >"$bad_record"
expect_failure "missing transition hash" \
  "transition record keys or order mismatch" \
  "$CHECKER" --transition-record "$bad_record" \
  "${candidate_proof_args[@]}" "$transition_fixture"

cp "$transition_record" "$bad_record"
zw3rk_sha=$(sha256_file "$candidate_inputs/zw3rk.tsv")
bitgong_sha=$(sha256_file "$candidate_inputs/bitgongjakso.tsv")
perl -pi -e \
  "s/zw3rk_owner_manifest_sha256=$zw3rk_sha/zw3rk_owner_manifest_sha256=$bitgong_sha/; s/bitgongjakso_owner_manifest_sha256=$bitgong_sha/bitgongjakso_owner_manifest_sha256=$zw3rk_sha/" \
  "$bad_record"
expect_failure "swapped transition hashes" \
  "zw3rk owner manifest SHA-256 mismatch" \
  "$CHECKER" --transition-record "$bad_record" \
  "${candidate_proof_args[@]}" "$transition_fixture"

cp "$transition_record" "$bad_record"
perl -pi -e \
  's/coordinate_contract_sha256=[0-9a-f]{64}/coordinate_contract_sha256=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/' \
  "$bad_record"
expect_failure "transition TSV mismatch" \
  "transition coordinate contract SHA-256 mismatch" \
  "$CHECKER" --transition-record "$bad_record" \
  "${candidate_proof_args[@]}" "$transition_fixture"

cp "$transition_record" "$bad_record"
perl -pi -e \
  's/candidate_cut_sha=[0-9a-f]{40}/candidate_cut_sha=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/' \
  "$bad_record"
expect_failure "transition candidate mismatch" \
  "transition candidate CUT is not an ancestor of the terminal source" \
  "$CHECKER" --transition-record "$bad_record" \
  "${candidate_proof_args[@]}" "$transition_fixture"

cp "$transition_record" "$bad_record"
perl -pi -e \
  's/version=0[.]1[.]0-cut[.][0-9a-f]{12}/version=0.1.0-cut.aaaaaaaaaaaa/' \
  "$bad_record"
expect_failure "transition version mismatch" \
  "transition version is not derived from candidate CUT" \
  "$CHECKER" --transition-record "$bad_record" \
  "${candidate_proof_args[@]}" "$transition_fixture"

cp "$transition_record" "$bad_record"
perl -pi -e \
  's/terminal_replay_required=true/terminal_replay_required=false/' "$bad_record"
expect_failure "transition must retain replay" \
  "transition record must require terminal replay" \
  "$CHECKER" --transition-record "$bad_record" \
  "${candidate_proof_args[@]}" "$transition_fixture"

wrong_owner_args=(
  --zw3rk-owner-manifest "$candidate_inputs/bitgongjakso.tsv"
  --bitgongjakso-owner-manifest "$candidate_inputs/bitgongjakso.tsv"
  --kalxas-owner-manifest "$candidate_inputs/kalxas.tsv"
  --acceptance-manifest "$candidate_inputs/acceptance.tsv"
)
expect_failure "owner manifest mismatch" \
  "zw3rk owner manifest SHA-256 mismatch" \
  "$CHECKER" --transition-record "$transition_record" \
  "${wrong_owner_args[@]}" "$transition_fixture"

tampered_acceptance="$TMP/tampered-acceptance.tsv"
cp "$candidate_inputs/acceptance.tsv" "$tampered_acceptance"
perl -pi -e \
  's#owners/zw3rk/bundle-manifest[.]tsv\t[0-9a-f]{64}#owners/zw3rk/bundle-manifest.tsv\taaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa#' \
  "$tampered_acceptance"
acceptance_mismatch_args=(
  --zw3rk-owner-manifest "$candidate_inputs/zw3rk.tsv"
  --bitgongjakso-owner-manifest "$candidate_inputs/bitgongjakso.tsv"
  --kalxas-owner-manifest "$candidate_inputs/kalxas.tsv"
  --acceptance-manifest "$tampered_acceptance"
)
expect_failure "acceptance byte mismatch" \
  "acceptance manifest SHA-256 mismatch" \
  "$CHECKER" --transition-record "$transition_record" \
  "${acceptance_mismatch_args[@]}" "$transition_fixture"

cp "$transition_record" "$bad_record"
tampered_acceptance_sha=$(sha256_file "$tampered_acceptance")
perl -pi -e \
  "s/acceptance_manifest_sha256=[0-9a-f]{64}/acceptance_manifest_sha256=$tampered_acceptance_sha/" \
  "$bad_record"
expect_failure "acceptance owner binding mismatch" \
  "acceptance manifest owner binding mismatch: zw3rk" \
  "$CHECKER" --transition-record "$bad_record" \
  "${acceptance_mismatch_args[@]}" "$transition_fixture"

expect_failure "bare READY placement" \
  "READY coordinate placement requires an exact transition record or terminal closure" \
  "$PLACEMENT_CHECKER" --require-cut-ready "$transition_fixture"

placement_output=
if placement_output=$(
  "$PLACEMENT_CHECKER" \
    --require-cut-ready \
    --coordinate-transition-record "$transition_record" \
    --coordinate-zw3rk-owner-manifest "$candidate_inputs/zw3rk.tsv" \
    --coordinate-bitgongjakso-owner-manifest "$candidate_inputs/bitgongjakso.tsv" \
    --coordinate-kalxas-owner-manifest "$candidate_inputs/kalxas.tsv" \
    --coordinate-acceptance-manifest "$candidate_inputs/acceptance.tsv" \
    "$transition_fixture" 2>&1
); then
  fail "valid transition unexpectedly cleared the unrelated archive blocker"
fi
assert_contains "transition clears only coordinate blocker" "$placement_output" \
  "--require-cut-ready rejects 1 blocked or planned placements"

terminal_inputs="$TMP/terminal-inputs"
write_proof_inputs "$terminal_inputs" "$terminal_sha"
terminal_record="$TMP/terminal-closure.properties"
write_terminal_closure \
  "$terminal_record" "$terminal_sha" "$contract_sha" "$terminal_inputs"
mapfile -t terminal_proof_args < <(proof_args "$terminal_inputs")
terminal_output=$(
  "$CHECKER" \
    --terminal-closure "$terminal_record" \
    "${terminal_proof_args[@]}" \
    "$transition_fixture" 2>&1
) || fail "valid terminal closure failed: $terminal_output"
assert_contains "terminal closure" "$terminal_output" \
  $'PROOF_STATUS\tTERMINAL_COLD_PROOF_ACCEPTED'

bad_terminal="$TMP/bad-terminal.properties"
grep -v '^kalxas_owner_manifest_sha256=' "$terminal_record" >"$bad_terminal"
expect_failure "missing terminal binding" \
  "terminal closure keys or order mismatch" \
  "$CHECKER" --terminal-closure "$bad_terminal" \
  "${terminal_proof_args[@]}" "$transition_fixture"

cp "$terminal_record" "$bad_terminal"
perl -pi -e \
  's/terminal_cut_sha=[0-9a-f]{40}/terminal_cut_sha=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/' \
  "$bad_terminal"
expect_failure "terminal CUT mismatch" \
  "terminal closure CUT differs from repository HEAD" \
  "$CHECKER" --terminal-closure "$bad_terminal" \
  "${terminal_proof_args[@]}" "$transition_fixture"

cp "$terminal_record" "$bad_terminal"
perl -pi -e \
  's/coordinate_contract_sha256=[0-9a-f]{64}/coordinate_contract_sha256=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/' \
  "$bad_terminal"
expect_failure "terminal TSV mismatch" \
  "terminal coordinate contract SHA-256 mismatch" \
  "$CHECKER" --terminal-closure "$bad_terminal" \
  "${terminal_proof_args[@]}" "$transition_fixture"

cp "$terminal_record" "$bad_terminal"
perl -pi -e \
  's/status=TERMINAL_COLD_PROOF_ACCEPTED/status=READY/' "$bad_terminal"
expect_failure "terminal status mismatch" \
  "terminal closure status must be TERMINAL_COLD_PROOF_ACCEPTED" \
  "$CHECKER" --terminal-closure "$bad_terminal" \
  "${terminal_proof_args[@]}" "$transition_fixture"

cp "$terminal_record" "$bad_terminal"
terminal_zw3rk_sha=$(sha256_file "$terminal_inputs/zw3rk.tsv")
terminal_bitgong_sha=$(sha256_file "$terminal_inputs/bitgongjakso.tsv")
perl -pi -e \
  "s/zw3rk_owner_manifest_sha256=$terminal_zw3rk_sha/zw3rk_owner_manifest_sha256=$terminal_bitgong_sha/" \
  "$bad_terminal"
expect_failure "terminal owner binding mismatch" \
  "zw3rk owner manifest SHA-256 mismatch" \
  "$CHECKER" --terminal-closure "$bad_terminal" \
  "${terminal_proof_args[@]}" "$transition_fixture"

cp "$terminal_record" "$bad_terminal"
perl -pi -e \
  's/acceptance_manifest_sha256=[0-9a-f]{64}/acceptance_manifest_sha256=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/' \
  "$bad_terminal"
expect_failure "terminal acceptance binding mismatch" \
  "acceptance manifest SHA-256 mismatch" \
  "$CHECKER" --terminal-closure "$bad_terminal" \
  "${terminal_proof_args[@]}" "$transition_fixture"

printf 'PASS: owner coordinate conversion and external readiness evidence contracts\n'
