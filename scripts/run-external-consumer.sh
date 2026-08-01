#!/usr/bin/env bash
# Build and execute one owner-shaped standalone consumer from a fresh fixture/repository/cache.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
STAGER="$ROOT/scripts/stage-local-artifact-repository.sh"
MATERIALIZER="$ROOT/scripts/materialize-external-consumer-verification.sh"
VERIFIER="$ROOT/scripts/verify-local-artifact-repository.sh"
GRADLE=${GRADLE:-gradle}
OWNER=
ARTIFACT_REPOSITORY=
ARTIFACT_TUPLE=

usage() {
  printf '%s\n' \
    'usage: scripts/run-external-consumer.sh --owner <kalxas|bitgongjakso>' \
    '       [--artifact-repository VERIFIED_REPOSITORY --artifact-tuple TUPLE_FILE]'
}

while (($#)); do
  case "$1" in
    --owner)
      shift
      OWNER=${1-}
      ;;
    --artifact-repository)
      shift
      ARTIFACT_REPOSITORY=${1-}
      ;;
    --artifact-tuple)
      shift
      ARTIFACT_TUPLE=${1-}
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      printf '✗ unknown argument: %s\n' "$1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

case "$OWNER" in
  kalxas)
    main_output=KALXAS_CONSUMER_OK
    native_output=KALXAS_NATIVE_OK
    native_class=com.kalxas.cut04.KalxasNativeSmoke
    checksum_artifact=storage
    ;;
  bitgongjakso)
    main_output=BITGONGJAKSO_CONSUMER_OK
    native_output=BITGONGJAKSO_NATIVE_OK
    native_class=kr.co.bitgongjakso.cut04.BitgongjaksoNativeSmoke
    checksum_artifact=node-diffusion
    ;;
  *)
    fail "--owner must be kalxas or bitgongjakso"
    ;;
esac

FIXTURE_SOURCE="$ROOT/architecture-tests/external-consumer-$OWNER"
[[ -d "$FIXTURE_SOURCE" ]] || fail "missing standalone fixture: $FIXTURE_SOURCE"
[[ -x "$STAGER" && -x "$MATERIALIZER" && -x "$VERIFIER" ]] \
  || fail "consumer prerequisites are not executable"
if [[ -n "$ARTIFACT_REPOSITORY" || -n "$ARTIFACT_TUPLE" ]]; then
  [[ -n "$ARTIFACT_REPOSITORY" && -n "$ARTIFACT_TUPLE" ]] \
    || fail "--artifact-repository and --artifact-tuple must be supplied together"
fi
[[ -z "$(git -C "$ROOT" status --porcelain)" ]] \
  || fail "producer source tree must be clean for a standalone-consumer proof"

SOURCE_SHA=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}")
VERSION="0.1.0-cut.${SOURCE_SHA:0:12}"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-external-consumer-$OWNER.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
FIXTURE="$TMP/fixture"
if [[ -n "$ARTIFACT_REPOSITORY" ]]; then
  "$VERIFIER" --source-sha "$SOURCE_SHA" \
    --artifact-tuple "$ARTIFACT_TUPLE" "$ARTIFACT_REPOSITORY" >/dev/null
  REPOSITORY=$(cd "$ARTIFACT_REPOSITORY" && pwd -P)
else
  REPOSITORY="$TMP/repository"
fi
cp -R "$FIXTURE_SOURCE" "$FIXTURE"
[[ ! -e "$FIXTURE/buildSrc" ]] || fail "fresh fixture unexpectedly contains buildSrc"
if [[ "$OWNER" == bitgongjakso ]]; then
  owner_source="$FIXTURE/owner-source/bean-commons"
  [[ ! -e "$owner_source" ]] || fail "Bitgongjakso fixture carries a stale bean-commons source copy"
  mkdir -p "$owner_source"
  cp -R "$ROOT/bean-commons/src/main/java/." "$owner_source/"
  [[ -f "$owner_source/com/zw3rk/bean/commons/json/BoundedJson.java" ]] \
    || fail "exact Bitgongjakso bean-commons source closure was not staged"
else
  owner_source="$FIXTURE/owner-source/dex-pending"
  [[ ! -e "$owner_source" ]] || fail "Kalxas fixture carries a stale dex-pending source copy"
  mkdir -p "$owner_source"
  cp -R "$ROOT/dex-pending/src/main/java/." "$owner_source/"
  [[ -f "$owner_source/com/zw3rk/bean/dex/pending/Dex.java" ]] \
    || fail "exact Kalxas dex-pending source closure was not staged"
  chain_model_source="$FIXTURE/owner-source/kalxas-chain-model"
  [[ ! -e "$chain_model_source" ]] \
    || fail "Kalxas fixture carries a stale chain-model source copy"
  mkdir -p "$chain_model_source"
  cp -R "$ROOT/kalxas-chain-model/src/main/java/." "$chain_model_source/"
  [[ -f "$chain_model_source/com/zw3rk/bean/kalxas/model/AssetId.java" ]] \
    || fail "exact Kalxas AssetId source closure was not staged"
  [[ -f "$chain_model_source/com/zw3rk/bean/kalxas/model/MultiAsset.java" ]] \
    || fail "exact Kalxas MultiAsset source closure was not staged"
fi

if [[ -z "$ARTIFACT_REPOSITORY" ]]; then
  "$STAGER" --source-sha "$SOURCE_SHA" --output "$REPOSITORY" --gradle "$GRADLE"
fi
LEDGER="$REPOSITORY/.bean-evidence/sha256sums.tsv"
LEDGER_SHA=$(
  perl -MDigest::SHA=sha256_hex -0777 -ne 'print sha256_hex($_)' "$LEDGER"
)
"$MATERIALIZER" \
  --fixture "$FIXTURE" \
  --repository "$REPOSITORY" \
  --version "$VERSION" \
  --ledger-sha256 "$LEDGER_SHA"

gradle_rejects() {
  local label=$1
  local repository=$2
  local version=$3
  local ledger_sha=$4
  local project_dir=${5:-$FIXTURE}
  local cache="$TMP/gradle-home-negative-$label"
  local -a properties=()
  mkdir -p "$cache"
  [[ "$repository" == OMIT ]] || properties+=("-Pzw3rkCutRepository=$repository")
  [[ "$version" == OMIT ]] || properties+=("-Pzw3rkCutVersion=$version")
  [[ "$ledger_sha" == OMIT ]] || properties+=("-Pzw3rkCutLedgerSha256=$ledger_sha")
  if GRADLE_USER_HOME="$cache" "$GRADLE" \
    --project-dir "$project_dir" \
    --no-daemon \
    --max-workers=1 \
    --refresh-dependencies \
    --dependency-verification strict \
    "${properties[@]}" \
    help >"$TMP/$label.out" 2>&1; then
    fail "consumer accepted negative input: $label"
  fi
}

gradle_rejects missing-repository OMIT "$VERSION" "$LEDGER_SHA"
gradle_rejects wrong-repository "$TMP/does-not-exist" "$VERSION" "$LEDGER_SHA"
gradle_rejects missing-version "$REPOSITORY" OMIT "$LEDGER_SHA"
gradle_rejects wrong-version "$REPOSITORY" "0.1.0-cut.000000000000" "$LEDGER_SHA"
gradle_rejects missing-ledger "$REPOSITORY" "$VERSION" OMIT
gradle_rejects wrong-ledger "$REPOSITORY" "$VERSION" \
  0000000000000000000000000000000000000000000000000000000000000000

tampered_repository="$TMP/tampered-repository"
cp -R "$REPOSITORY" "$tampered_repository"
tampered_jar=
while IFS= read -r candidate; do
  tampered_jar=$candidate
  break
done < <(
  find "$tampered_repository/com/zw3rk/bean/$checksum_artifact/$VERSION" \
    -maxdepth 1 -type f -name "$checksum_artifact-$VERSION.jar"
)
[[ -n "$tampered_jar" ]] || fail "cannot locate artifact for checksum negative"
printf 'tamper\n' >>"$tampered_jar"
checksum_cache="$TMP/gradle-home-negative-checksum"
mkdir -p "$checksum_cache"
if GRADLE_USER_HOME="$checksum_cache" "$GRADLE" \
  --project-dir "$FIXTURE" \
  --no-daemon \
  --max-workers=1 \
  --refresh-dependencies \
  --dependency-verification strict \
  "-Pzw3rkCutRepository=$tampered_repository" \
  "-Pzw3rkCutVersion=$VERSION" \
  "-Pzw3rkCutLedgerSha256=$LEDGER_SHA" \
  compileJava >"$TMP/wrong-checksum.out" 2>&1; then
  fail "strict verification accepted a producer artifact with the wrong checksum"
fi

missing_checksum_fixture="$TMP/missing-checksum-fixture"
cp -R "$FIXTURE" "$missing_checksum_fixture"
perl -0pi -e \
  's{<artifact name="\Q'"$checksum_artifact-$VERSION.jar"'\E">.*?</artifact>\s*}{}s' \
  "$missing_checksum_fixture/gradle/verification-metadata.xml"
missing_checksum_cache="$TMP/gradle-home-negative-missing-checksum"
mkdir -p "$missing_checksum_cache"
if GRADLE_USER_HOME="$missing_checksum_cache" "$GRADLE" \
  --project-dir "$missing_checksum_fixture" \
  --no-daemon \
  --max-workers=1 \
  --refresh-dependencies \
  --dependency-verification strict \
  "-Pzw3rkCutRepository=$REPOSITORY" \
  "-Pzw3rkCutVersion=$VERSION" \
  "-Pzw3rkCutLedgerSha256=$LEDGER_SHA" \
  compileJava >"$TMP/missing-checksum.out" 2>&1; then
  fail "strict verification accepted a producer artifact with no recorded checksum"
fi

GRADLE_USER_HOME="$TMP/gradle-home-positive"
export GRADLE_USER_HOME
[[ -z "$(find "$GRADLE_USER_HOME" -mindepth 1 -print -quit 2>/dev/null)" ]] \
  || fail "positive consumer cache is not empty"
positive_tasks=(clean compileJava test installDist)
if [[ "$OWNER" == bitgongjakso ]]; then
  positive_tasks+=(:consensus-only:compileJava)
fi
"$GRADLE" \
  --project-dir "$FIXTURE" \
  --no-daemon \
  --max-workers=1 \
  --refresh-dependencies \
  --dependency-verification strict \
  "-Pzw3rkCutRepository=$REPOSITORY" \
  "-Pzw3rkCutVersion=$VERSION" \
  "-Pzw3rkCutLedgerSha256=$LEDGER_SHA" \
  "${positive_tasks[@]}"

case "$(uname -s)" in
  Darwin)
    sodium_leaf=libsodium.dylib
    blst_leaf=libblst.dylib
    ;;
  Linux)
    sodium_leaf=libsodium.so
    blst_leaf=libblst.so
    ;;
  *) fail "unsupported native-smoke host: $(uname -s)" ;;
esac
sodium_path=
library_path="${CARDANO_BEAN_LIBSODIUM-}:${DYLD_FALLBACK_LIBRARY_PATH-}:${DYLD_LIBRARY_PATH-}:${LD_LIBRARY_PATH-}"
IFS=: read -r -a library_directories <<<"$library_path"
for directory in "${library_directories[@]}"; do
  if [[ -n "$directory" && -f "$directory/$sodium_leaf" ]]; then
    sodium_path="$directory/$sodium_leaf"
    break
  fi
done
[[ -n "$sodium_path" ]] || fail "native smoke requires an explicit Nix-provided $sodium_leaf"
blst_path=
blst_library_path="${CARDANO_BEAN_LIBBLST-}:${DYLD_FALLBACK_LIBRARY_PATH-}:${DYLD_LIBRARY_PATH-}:${LD_LIBRARY_PATH-}"
IFS=: read -r -a blst_library_directories <<<"$blst_library_path"
for directory in "${blst_library_directories[@]}"; do
  if [[ -n "$directory" && -f "$directory/$blst_leaf" ]]; then
    blst_path="$directory/$blst_leaf"
    break
  fi
done
[[ -n "$blst_path" ]] || fail "native smoke requires an explicit Nix-provided $blst_leaf"

distribution="$FIXTURE/build/install/external-consumer-$OWNER"
launcher="$distribution/bin/external-consumer-$OWNER"
[[ -x "$launcher" && -d "$distribution/lib" ]] || fail "installDist output is incomplete"
native_java_opts="-Dcardano.bean.libsodium.path=$sodium_path -Dcardano.bean.libblst.path=$blst_path"
first_main=$(JAVA_OPTS="$native_java_opts" "$launcher")
second_main=$(JAVA_OPTS="$native_java_opts" "$launcher")
[[ "$first_main" == "$main_output" && "$second_main" == "$first_main" ]] \
  || fail "application smoke output is not deterministic: $first_main / $second_main"
first_native=$(
  java --enable-native-access=ALL-UNNAMED \
    "-Dcardano.bean.libsodium.path=$sodium_path" \
    "-Dcardano.bean.libblst.path=$blst_path" \
    -cp "$distribution/lib/*" "$native_class"
)
second_native=$(
  java --enable-native-access=ALL-UNNAMED \
    "-Dcardano.bean.libsodium.path=$sodium_path" \
    "-Dcardano.bean.libblst.path=$blst_path" \
    -cp "$distribution/lib/*" "$native_class"
)
[[ "$first_native" == "$native_output" && "$second_native" == "$first_native" ]] \
  || fail "native smoke output is not deterministic: $first_native / $second_native"

printf 'PASS: standalone %s consumer compile/test/installDist/application/native smoke (%s; ledger %s)\n' \
  "$OWNER" "$VERSION" "$LEDGER_SHA"
