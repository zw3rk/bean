#!/usr/bin/env bash
# Build a disposable, history-preserving owner repository from an exact committed cut tuple.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: filter-three-owner-history.sh --repository DIR --cut-sha SHA
       --owner kalxas|bitgongjakso --overlay REPOSITORY_PATH
       --history-map REPOSITORY_PATH --output ABSOLUTE_PATH
       --evidence ABSOLUTE_PATH

The output/evidence paths must be absent. Only local disposable history rehearsal is supported;
this command never creates a remote, pushes, publishes, deploys, or removes source.
EOF
}

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
REPOSITORY=
CUT_SHA=
OWNER=
OVERLAY=
HISTORY_MAP=
OUTPUT=
EVIDENCE=
while (($#)); do
  case "$1" in
    --repository) shift; (($#)) || { usage >&2; exit 2; }; REPOSITORY=$1 ;;
    --cut-sha) shift; (($#)) || { usage >&2; exit 2; }; CUT_SHA=$1 ;;
    --owner) shift; (($#)) || { usage >&2; exit 2; }; OWNER=$1 ;;
    --overlay) shift; (($#)) || { usage >&2; exit 2; }; OVERLAY=$1 ;;
    --history-map) shift; (($#)) || { usage >&2; exit 2; }; HISTORY_MAP=$1 ;;
    --output) shift; (($#)) || { usage >&2; exit 2; }; OUTPUT=$1 ;;
    --evidence) shift; (($#)) || { usage >&2; exit 2; }; EVIDENCE=$1 ;;
    -h|--help) usage; exit 0 ;;
    *) printf 'unknown argument: %s\n' "$1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

for binding in REPOSITORY CUT_SHA OWNER OVERLAY HISTORY_MAP OUTPUT EVIDENCE; do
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
  kalxas|bitgongjakso) ;;
  *) printf 'history filtering supports kalxas or bitgongjakso only\n' >&2; exit 1 ;;
esac
command -v git-filter-repo >/dev/null 2>&1 \
  || { printf 'git-filter-repo is required in the pinned development shell\n' >&2; exit 1; }
command -v gitleaks >/dev/null 2>&1 \
  || { printf 'gitleaks is required in the pinned development shell\n' >&2; exit 1; }
[[ $(git-filter-repo --version) == a40bce548d2c ]] \
  || { printf 'git-filter-repo version is not the pinned 2.47.0 implementation\n' >&2; exit 1; }
[[ $(gitleaks version) == 8.30.1 ]] \
  || { printf 'gitleaks version is not the pinned 8.30.1 implementation\n' >&2; exit 1; }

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
temporary=$(mktemp -d "${TMPDIR:-/tmp}/bean-cut-history.XXXXXX")
stage=$(mktemp -d "$output_parent/.$(basename "$OUTPUT").staging.XXXXXX")
rmdir "$stage"
evidence_stage=$(mktemp -d "$evidence_parent/.$(basename "$EVIDENCE").staging.XXXXXX")
cleanup() {
  rm -rf "$temporary" "$stage" "$evidence_stage"
}
trap cleanup EXIT

resolution="$temporary/resolution.tsv"
filter_spec="$temporary/filter.paths"
"$ROOT/scripts/architecture/resolve-three-owner-cut.sh" \
  --repository "$REPOSITORY" \
  --cut-sha "$CUT_SHA" \
  --owner "$OWNER" \
  --overlay "$OVERLAY" \
  --output "$resolution"
"$ROOT/scripts/architecture/generate-cut-history-map.sh" \
  --repository "$REPOSITORY" \
  --cut-sha "$CUT_SHA" \
  --owner "$OWNER" \
  --check "$HISTORY_MAP"
perl "$ROOT/scripts/architecture/cut-materializer.pl" filter-spec \
  --repository "$REPOSITORY" \
  --cut-sha "$CUT_SHA" \
  --map "$HISTORY_MAP" \
  --output "$filter_spec"

git clone --quiet --no-local --no-checkout "$REPOSITORY" "$stage"
git -C "$stage" remote remove origin
while IFS= read -r ref; do
  git -C "$stage" update-ref -d "$ref"
done < <(git -C "$stage" for-each-ref --format='%(refname)' refs/heads)
git -C "$stage" update-ref refs/heads/master "$CUT_SHA"

declare -a retained_tags=()
while IFS= read -r tag; do
  tag_commit=$(git -C "$stage" rev-list -n 1 "$tag")
  if git -C "$stage" merge-base --is-ancestor "$tag_commit" "$CUT_SHA"; then
    retained_tags+=("$tag")
  else
    git -C "$stage" update-ref -d "$tag"
  fi
done < <(git -C "$stage" for-each-ref --format='%(refname)' refs/tags)

git -C "$stage" checkout --quiet master
declare -a filter_refs=(refs/heads/master)
filter_refs+=("${retained_tags[@]}")
git -C "$stage" filter-repo \
  --force \
  --replace-refs delete-no-add \
  --prune-empty always \
  --prune-degenerate always \
  --paths-from-file "$filter_spec" \
  --refs "${filter_refs[@]}" >/dev/null

perl "$ROOT/scripts/architecture/cut-materializer.pl" apply-overlay \
  --repository "$REPOSITORY" \
  --cut-sha "$CUT_SHA" \
  --resolution "$resolution" \
  --staging "$stage"
for root_file in settings.gradle.kts build.gradle.kts gradle.properties; do
  [[ -f "$stage/$root_file" ]] || continue
  if grep -E 'SNAPSHOT|mavenLocal[[:space:]]*\(|includeBuild[[:space:]]*\(|flatDir|files[[:space:]]*\(|\.\./' \
    "$stage/$root_file" >/dev/null; then
    printf 'forbidden source/dependency fallback in committed root overlay: %s\n' "$root_file" >&2
    exit 1
  fi
done
git -C "$stage" add -A
root_date=$(git -C "$REPOSITORY" show -s --format=%cI "$CUT_SHA")
GIT_AUTHOR_NAME="Cardano Bean Split Coordinator" \
GIT_AUTHOR_EMAIL="split-coordinator@example.invalid" \
GIT_AUTHOR_DATE="$root_date" \
GIT_COMMITTER_NAME="Cardano Bean Split Coordinator" \
GIT_COMMITTER_EMAIL="split-coordinator@example.invalid" \
GIT_COMMITTER_DATE="$root_date" \
  git -C "$stage" -c commit.gpgsign=false \
    commit -qm "cut: apply $OWNER root overlay at $CUT_SHA"

perl "$ROOT/scripts/architecture/cut-materializer.pl" \
  verify-gitleaks-baseline --staging "$stage"
(
  cd "$stage"
  unset GITLEAKS_CONFIG GITLEAKS_CONFIG_TOML
  GITLEAKS_CONFIG_TOML=$'[extend]\nuseDefault = true\n' \
    gitleaks detect --no-banner --redact --no-git --source . \
      --gitleaks-ignore-path .gitleaksignore >/dev/null
)

history_scan="$temporary/history-scan"
history_report="$temporary/history-report.json"
empty_history_ignore="$temporary/empty-history-gitleaksignore"
: >"$empty_history_ignore"
git clone --quiet --no-local "$stage" "$history_scan"
rm "$history_scan/.gitleaksignore"
[[ ! -e "$history_scan/.gitleaksignore" \
  && ! -L "$history_scan/.gitleaksignore" ]] \
  || { printf 'full-history scan retained a repository Gitleaks ignore\n' >&2; exit 1; }
(
  unset GITLEAKS_CONFIG GITLEAKS_CONFIG_TOML
  GITLEAKS_CONFIG_TOML=$'[extend]\nuseDefault = true\n' \
    gitleaks git --no-banner --redact --exit-code 0 \
      --gitleaks-ignore-path "$empty_history_ignore" \
      --report-format json --report-path "$history_report" \
      "$history_scan" >/dev/null
)
perl "$ROOT/scripts/architecture/cut-materializer.pl" \
  verify-gitleaks-history-baseline \
  --staging "$stage" --report "$history_report"
perl "$ROOT/scripts/architecture/cut-materializer.pl" git-tree-ledger \
  --repository "$stage" \
  --commit HEAD \
  --output "$evidence_stage/tree.tsv"
cp "$stage/.git/filter-repo/commit-map" "$evidence_stage/commit-map"
cp "$stage/.git/filter-repo/ref-map" "$evidence_stage/ref-map"

tree_sha=$(shasum -a 256 "$evidence_stage/tree.tsv" | awk '{print $1}')
commit_map_sha=$(shasum -a 256 "$evidence_stage/commit-map" | awk '{print $1}')
ref_map_sha=$(shasum -a 256 "$evidence_stage/ref-map" | awk '{print $1}')
history_head=$(git -C "$stage" rev-parse HEAD)
git_version=$(git --version | sed 's/^git version //')
{
  printf 'format=bean-cut-history-v1\n'
  printf 'cut_sha=%s\n' "$CUT_SHA"
  printf 'owner=%s\n' "$OWNER"
  printf 'history_head=%s\n' "$history_head"
  printf 'tree_sha256=%s\n' "$tree_sha"
  printf 'commit_map_sha256=%s\n' "$commit_map_sha"
  printf 'ref_map_sha256=%s\n' "$ref_map_sha"
  printf 'git=%s\n' "$git_version"
  printf 'git_filter_repo=2.47.0\n'
  printf 'gitleaks=8.30.1\n'
} >"$evidence_stage/tuple.properties"

mv "$evidence_stage" "$EVIDENCE"
mv "$stage" "$OUTPUT"
trap - EXIT
rm -rf "$temporary"
printf 'PASS filtered %s history at CUT_SHA %s\n' "$OWNER" "$CUT_SHA"
