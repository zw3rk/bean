#!/usr/bin/env bash
# Materialize one disposable owner tree from an exact committed cut tuple.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: materialize-three-owner-rehearsal.sh --repository DIR --cut-sha SHA
       --owner kalxas|bitgongjakso|zw3rk --overlay REPOSITORY_PATH
       --output ABSOLUTE_PATH --evidence ABSOLUTE_PATH

Both output paths must be absent. This command reads committed Git objects only, never the live
worktree. It refuses unresolved conditionals and does not initialize, publish, deploy, or create a
final repository.
EOF
}

case "${BASH_SOURCE[0]}" in
  /dev/fd/*)
    [[ -n "${BEAN_SPLIT_SOURCE_DATA_ROOT:-${BEAN_SPLIT_DESCRIPTOR_ROOT:-}}" ]] \
      || { printf 'descriptor-bound source root is missing\n' >&2; exit 1; }
    ROOT=${BEAN_SPLIT_SOURCE_DATA_ROOT:-$BEAN_SPLIT_DESCRIPTOR_ROOT}
    unset BEAN_SPLIT_DESCRIPTOR_ROOT
    source_tool_bound=1
    ;;
  *)
    ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
    source_tool_bound=0
    ;;
esac
if ((source_tool_bound == 1)); then
  RESOLVER=${BEAN_SPLIT_TOOL_RESOLVE_THREE_OWNER_CUT:?bound owner resolver is required}
  CUT_MATERIALIZER=${BEAN_SPLIT_TOOL_CUT_MATERIALIZER:?bound cut materializer is required}
else
  RESOLVER="$ROOT/scripts/architecture/resolve-three-owner-cut.sh"
  CUT_MATERIALIZER="$ROOT/scripts/architecture/cut-materializer.pl"
fi
REPOSITORY=
CUT_SHA=
OWNER=
OVERLAY=
OUTPUT=
EVIDENCE=
while (($#)); do
  case "$1" in
    --repository) shift; (($#)) || { usage >&2; exit 2; }; REPOSITORY=$1 ;;
    --cut-sha) shift; (($#)) || { usage >&2; exit 2; }; CUT_SHA=$1 ;;
    --owner) shift; (($#)) || { usage >&2; exit 2; }; OWNER=$1 ;;
    --overlay) shift; (($#)) || { usage >&2; exit 2; }; OVERLAY=$1 ;;
    --output) shift; (($#)) || { usage >&2; exit 2; }; OUTPUT=$1 ;;
    --evidence) shift; (($#)) || { usage >&2; exit 2; }; EVIDENCE=$1 ;;
    -h|--help) usage; exit 0 ;;
    *) printf 'unknown argument: %s\n' "$1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

for binding in REPOSITORY CUT_SHA OWNER OVERLAY OUTPUT EVIDENCE; do
  [[ -n "${!binding}" ]] || {
    printf 'missing required option for %s\n' "$binding" >&2
    usage >&2
    exit 2
  }
done
[[ "$OUTPUT" == /* ]] || { printf 'output path must be absolute\n' >&2; exit 1; }
[[ "$EVIDENCE" == /* ]] || { printf 'evidence path must be absolute\n' >&2; exit 1; }
[[ ! -e "$OUTPUT" && ! -L "$OUTPUT" ]] \
  || { printf 'output already exists: %s\n' "$OUTPUT" >&2; exit 1; }
[[ ! -e "$EVIDENCE" && ! -L "$EVIDENCE" ]] \
  || { printf 'evidence path already exists: %s\n' "$EVIDENCE" >&2; exit 1; }
[[ "$CUT_SHA" =~ ^[0-9a-f]{40}$ ]] \
  || { printf 'CUT_SHA must be a full lowercase 40-hex commit\n' >&2; exit 1; }
case "$OWNER" in
  kalxas|bitgongjakso|zw3rk) ;;
  *) printf 'invalid owner: %s\n' "$OWNER" >&2; exit 1 ;;
esac

REPOSITORY=$(cd "$REPOSITORY" && pwd -P)
output_parent=$(cd "$(dirname "$OUTPUT")" && pwd -P)
evidence_parent=$(cd "$(dirname "$EVIDENCE")" && pwd -P)
OUTPUT="$output_parent/$(basename "$OUTPUT")"
EVIDENCE="$evidence_parent/$(basename "$EVIDENCE")"
case "$OUTPUT/" in
  "$REPOSITORY/"*) printf 'output path is inside the source repository\n' >&2; exit 1 ;;
esac
case "$EVIDENCE/" in
  "$REPOSITORY/"*) printf 'evidence path is inside the source repository\n' >&2; exit 1 ;;
esac

umask 077
temporary=$(mktemp -d "${TMPDIR:-/tmp}/bean-cut-materialize.XXXXXX")
stage=$(mktemp -d "$output_parent/.$(basename "$OUTPUT").staging.XXXXXX")
evidence_stage=$(mktemp -d "$evidence_parent/.$(basename "$EVIDENCE").staging.XXXXXX")
cleanup() {
  rm -rf "$temporary" "$stage" "$evidence_stage"
}
trap cleanup EXIT

resolution="$temporary/resolution.tsv"
bash "$RESOLVER" \
  --repository "$REPOSITORY" \
  --cut-sha "$CUT_SHA" \
  --owner "$OWNER" \
  --overlay "$OVERLAY" \
  --output "$resolution"

perl "$CUT_MATERIALIZER" materialize \
  --repository "$REPOSITORY" \
  --cut-sha "$CUT_SHA" \
  --owner "$OWNER" \
  --resolution "$resolution" \
  --staging "$stage" \
  --evidence-staging "$evidence_stage"

command -v gitleaks >/dev/null 2>&1 \
  || { printf 'gitleaks is required in the pinned development shell\n' >&2; exit 1; }
perl "$CUT_MATERIALIZER" verify-gitleaks-baseline --staging "$stage"
(
  cd "$stage"
  unset GITLEAKS_CONFIG
  export GITLEAKS_CONFIG_TOML=$'[extend]\nuseDefault = true\n'
  gitleaks detect --no-banner --redact --no-git --source . \
    --gitleaks-ignore-path .gitleaksignore >/dev/null
)

for root_file in settings.gradle.kts build.gradle.kts gradle.properties; do
  [[ -f "$stage/$root_file" ]] || continue
  if grep -E 'SNAPSHOT|mavenLocal[[:space:]]*\(|includeBuild[[:space:]]*\(|flatDir|files[[:space:]]*\(|\.\./' \
    "$stage/$root_file" >/dev/null; then
    printf 'forbidden source/dependency fallback in committed root overlay: %s\n' "$root_file" >&2
    exit 1
  fi
done

mv "$evidence_stage" "$EVIDENCE"
mv "$stage" "$OUTPUT"
trap - EXIT
rm -rf "$temporary"
printf 'PASS materialized %s rehearsal tree at CUT_SHA %s\n' "$OWNER" "$CUT_SHA"
