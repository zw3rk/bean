#!/usr/bin/env bash
# Fixtures for build.gradle.kts's `exactZw3rkArtifactVersion` (RG-04, re-confirmed by the
# 2026-08-17 pre-publication review): this checkout's OWN publish version may be bound to a
# real `0.1.0-cut.<sha12>` coordinate ONLY through the cryptographically checked `-PbeanCutSha`
# path. `$ZW3RK_ARTIFACT_VERSION` is a cold-CONSUMER input (re-verified against externally
# bundled provenance evidence in gradle/zw3rk-cut-repository.settings.gradle.kts) and must never
# be accepted verbatim here — that would let a well-formed-but-unbound cut version masquerade
# as this checkout's own immutable coordinate, and nothing downstream re-checks provenance
# (only the publish plugin's regex, which only checks shape).
#
# Requires a JVM/Gradle on PATH (or --gradle) — like scripts/test/node-boundary-check-test.sh,
# this runs inside `nix develop`.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GRADLE=gradle
while (($#)); do
  case "$1" in
    --gradle)
      shift
      GRADLE=${1-}
      ;;
    *)
      printf 'usage: %s [--gradle GRADLE_EXECUTABLE]\n' "$0" >&2
      exit 2
      ;;
  esac
  shift
done

fails=0
note_pass() { printf '  \xe2\x9c\x93 %s\n' "$1"; }
note_fail() { printf '  \xe2\x9c\x97 %s\n' "$1"; fails=$((fails + 1)); }

project_version() {
  # Prints just the root project's resolved `version:` value from `gradle properties`.
  ( cd "$ROOT" && "$GRADLE" --offline -q "$@" properties 2>/dev/null ) \
    | awk -F': ' '/^version:/ { print $2; exit }'
}

# 1) No -PbeanCutSha, no $ZW3RK_ARTIFACT_VERSION -> the safe default, never a cut-shaped version.
v=$(unset ZW3RK_ARTIFACT_VERSION; project_version) || true
if [ "$v" = "0.0.0-unpublished" ]; then
  note_pass "no inputs: version is 0.0.0-unpublished"
else
  note_fail "no inputs: expected 0.0.0-unpublished, got '$v'"
fi

# 2) THE REGRESSION CASE. $ZW3RK_ARTIFACT_VERSION set to a well-formed but UNBOUND cut version,
#    no -PbeanCutSha. Before this fix, this value was accepted verbatim and would have flowed
#    straight into this checkout's own POMs. It must NOT produce a cut-shaped version now.
v=$(ZW3RK_ARTIFACT_VERSION='0.1.0-cut.deadbeef1234' project_version) || true
if [ "$v" = "0.0.0-unpublished" ]; then
  note_pass "unbound \$ZW3RK_ARTIFACT_VERSION alone cannot masquerade as this checkout's version"
else
  note_fail "unbound \$ZW3RK_ARTIFACT_VERSION alone should be ignored; project.version became '$v' (fail-open regression)"
fi

# 3) A valid -PbeanCutSha equal to HEAD binds the real cut version, regardless of whether
#    $ZW3RK_ARTIFACT_VERSION also happens to be set (to something else, even) — the commit-bound
#    property must win, never the env fallback.
#
#    HEAD is re-read immediately before each attempt (not once at the top of this script) and
#    retried once: this repo can have other work landing on the same branch mid-run (a shared
#    working tree, multiple concurrent contributors), and build.gradle.kts's own
#    `committedSourceSha` is read fresh on every gradle invocation — a HEAD that moved between
#    "read it here" and "gradle reads it itself" is exactly the kind of race this check must
#    tolerate in its OWN test, not just in the property it's testing.
step3_ok=0
for attempt in 1 2; do
  head_sha=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}")
  v=$(ZW3RK_ARTIFACT_VERSION='0.1.0-cut.deadbeef1234' project_version "-PbeanCutSha=$head_sha") || true
  expected="0.1.0-cut.${head_sha:0:12}"
  if [ "$v" = "$expected" ]; then
    step3_ok=1
    break
  fi
  now_sha=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}")
  if [ "$now_sha" != "$head_sha" ] && [ "$attempt" -eq 1 ]; then
    continue # HEAD moved mid-attempt; retry once against the new HEAD.
  fi
  break
done
if [ "$step3_ok" -eq 1 ]; then
  note_pass "-PbeanCutSha=HEAD binds the real cut version ($expected), ignoring a conflicting \$ZW3RK_ARTIFACT_VERSION"
else
  note_fail "-PbeanCutSha=HEAD: expected '$expected', got '$v'"
fi

# 4) A -PbeanCutSha that does NOT match HEAD must fail configuration outright (pre-existing
#    guard; confirms this fix didn't loosen it).
if ( cd "$ROOT" && "$GRADLE" --offline -q -PbeanCutSha='0000000000000000000000000000000000000f' properties \
    ) >/dev/null 2>&1; then
  note_fail "-PbeanCutSha not matching HEAD should fail configuration but succeeded"
else
  note_pass "-PbeanCutSha not matching HEAD fails configuration"
fi

if [ "$fails" -ne 0 ]; then
  printf 'FAIL: artifact-version-provenance self-test: %d failure(s)\n' "$fails" >&2
  exit 1
fi
printf 'PASS: artifact-version-provenance fixtures (RG-04)\n'
