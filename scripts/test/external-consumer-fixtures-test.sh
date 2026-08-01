#!/usr/bin/env bash
# TDD boundary for both mandatory standalone CUT-04 clean-cache consumers.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)

"$ROOT/scripts/check-external-consumer-fixtures.sh" "$ROOT"

for owner in kalxas bitgongjakso; do
  fixture="$ROOT/architecture-tests/external-consumer-$owner"
  find "$fixture/src/main/java" -type f -name '*ConsumerMain.java' -print -quit | grep -q . \
    || {
      printf 'FAIL: %s fixture lacks an application smoke source\n' "$owner" >&2
      exit 1
    }
  find "$fixture/src/main/java" -type f -name '*NativeSmoke.java' -print -quit | grep -q . \
    || {
      printf 'FAIL: %s fixture lacks a native smoke source\n' "$owner" >&2
      exit 1
    }
  find "$fixture/src/test/java" -type f -name '*ConsumerTest.java' -print -quit | grep -q . \
    || {
      printf 'FAIL: %s fixture lacks a compile/test consumer source\n' "$owner" >&2
      exit 1
    }
done

bitgong_build="$ROOT/architecture-tests/external-consumer-bitgongjakso/build.gradle.kts"
bitgong_main="$ROOT/architecture-tests/external-consumer-bitgongjakso/src/main/java/kr/co/bitgongjakso/cut04/BitgongjaksoConsumerMain.java"
bitgong_test="$ROOT/architecture-tests/external-consumer-bitgongjakso/src/test/java/kr/co/bitgongjakso/cut04/BitgongjaksoConsumerTest.java"
consensus_only_build="$ROOT/architecture-tests/external-consumer-bitgongjakso/consensus-only/build.gradle.kts"
consensus_only_source="$ROOT/architecture-tests/external-consumer-bitgongjakso/consensus-only/src/main/java/kr/co/bitgongjakso/cut04/ConsensusOnlyConsumer.java"
# shellcheck disable=SC2016
grep -Fq '"$cutGroup:node-observability-api:$cutVersion"' "$bitgong_build" \
  || {
    printf 'FAIL: Bitgongjakso fixture does not resolve node-observability-api\n' >&2
    exit 1
  }
grep -Fq 'com.zw3rk.bean.observability.tip.TipEventV1' "$bitgong_main" \
  || {
    printf 'FAIL: Bitgongjakso application does not compile the versioned tip seam\n' >&2
    exit 1
  }
grep -Fq 'TipEventV1.SCHEMA' "$bitgong_test" \
  || {
    printf 'FAIL: Bitgongjakso test does not exercise the versioned tip seam\n' >&2
    exit 1
  }
# shellcheck disable=SC2016
grep -Fq '"$cutGroup:consensus:$cutVersion"' "$bitgong_build" \
  || {
    printf 'FAIL: Bitgongjakso fixture does not resolve the pinned consensus seam\n' >&2
    exit 1
  }
# shellcheck disable=SC2016
grep -Fq '"$cutGroup:ledger-conway:$cutVersion"' "$bitgong_build" \
  || {
    printf 'FAIL: Bitgongjakso fixture does not resolve the pinned ledger diagnostics seam\n' >&2
    exit 1
  }
[[ -f "$consensus_only_build" && -f "$consensus_only_source" ]] \
  || {
    printf 'FAIL: Bitgongjakso fixture lacks the consensus-only transitive API proof\n' >&2
    exit 1
  }
# shellcheck disable=SC2016
grep -Fq '"$cutGroup:consensus:$cutVersion"' "$consensus_only_build" \
  || {
    printf 'FAIL: consensus-only proof does not resolve the pinned consensus artifact\n' >&2
    exit 1
  }
if grep -Fq 'ledger-conway' "$consensus_only_build"; then
  printf 'FAIL: consensus-only proof masks the consensus apiElements edge with a direct ledger dependency\n' >&2
  exit 1
fi
for seam in \
  com.zw3rk.bean.consensus.LeadershipScheduleProbe.Request \
  com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint \
  com.zw3rk.bean.ledger.conway.PraosNonces \
  com.zw3rk.bean.ledger.conway.Ratio; do
  grep -Fq "$seam" "$consensus_only_source" \
    || {
      printf 'FAIL: consensus-only proof does not compile the transitive %s signature\n' "$seam" >&2
      exit 1
    }
done
for seam in \
  ChainSyncPipeline \
  N2nFollowSession \
  N2nFollowSessionFactory \
  N2nFollowSessions \
  PeerDiscovery \
  PeerEndpoint \
  PipelinedFollow; do
  grep -Fq "com.zw3rk.bean.node.n2n.$seam" "$bitgong_main" \
    || {
      printf 'FAIL: Bitgongjakso application does not compile the pinned %s seam\n' "$seam" >&2
      exit 1
    }
done
for seam in \
  com.zw3rk.bean.consensus.LeadershipScheduleProbe \
  com.zw3rk.bean.consensus.leios.LeiosVotingKey \
  com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint \
  com.zw3rk.bean.ledger.conway.PParamsScalars; do
  grep -Fq "$seam" "$bitgong_main" \
    || {
      printf 'FAIL: Bitgongjakso application does not compile the pinned %s seam\n' "$seam" >&2
      exit 1
    }
done
for exercise in \
  PeerEndpoint.parse \
  PipelinedFollow.receive \
  LeadershipScheduleProbe.probe \
  LeiosVotingKey.SEED_LENGTH \
  PraosNonceCheckpoint.defaultPath \
  PParamsScalars.decode; do
  grep -Fq "$exercise" "$bitgong_test" \
    || {
      printf 'FAIL: Bitgongjakso test does not exercise %s\n' "$exercise" >&2
      exit 1
    }
done
grep -Fq 'LeiosVotingKey.fromSeed' "$bitgong_main" \
  || {
    printf 'FAIL: native-enabled Bitgongjakso application does not construct a validated Leios key\n' >&2
    exit 1
  }
if grep -Fq 'LeiosVotingKey.fromSeed' "$bitgong_test"; then
  printf 'FAIL: native-free Bitgongjakso unit tests perform BLS key derivation\n' >&2
  exit 1
fi
grep -Fq 'cardano.bean.libblst.path' "$ROOT/scripts/run-external-consumer.sh" \
  || {
    printf 'FAIL: clean runner does not provision an explicit libblst path for the application\n' >&2
    exit 1
  }
if ! perl -0777 -e '
  my $script = <>;
  die "missing ordered common positive tasks\n"
    unless $script =~ /positive_tasks=\(\s*clean\s+compileJava\s+test\s+installDist\s*\)/;
  my @owner_scope;
  while ($script =~ /if \[\[ "\$OWNER" == bitgongjakso \]\]; then\n(.*?)\nfi/sg) {
    my $body = $1;
    push @owner_scope, $body if $body =~ /positive_tasks\+=/;
  }
  die "consensus-only task is not in one Bitgongjakso owner scope\n"
    unless @owner_scope == 1
      && $owner_scope[0] =~
        /^\s*positive_tasks\+=\(:consensus-only:compileJava\)\s*$/m;
  my $consensus_only_count = () =
    $script =~ /:consensus-only:compileJava/g;
  die "consensus-only task is duplicated or unconditional\n"
    unless $consensus_only_count == 1;
  die "positive task array is not passed to Gradle\n"
    unless $script =~ /"\$\{positive_tasks\[@\]\}"/;
' "$ROOT/scripts/run-external-consumer.sh"; then
  printf 'FAIL: clean runner does not select positive tasks by owner\n' >&2
  exit 1
fi
grep -Fq 'com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries' "$bitgong_main" \
  || {
    printf 'FAIL: Bitgongjakso application does not compile the pinned staking-query seam\n' >&2
    exit 1
  }
grep -Fq 'StakingLsqQueries.getStakePools' "$bitgong_test" \
  || {
    printf 'FAIL: Bitgongjakso test does not exercise the pinned staking-query seam\n' >&2
    exit 1
  }
grep -Fq 'java.srcDir("owner-source/bean-commons")' "$bitgong_build" \
  || {
    printf 'FAIL: Bitgongjakso fixture does not compile owner-local bean-commons source\n' >&2
    exit 1
  }
grep -Fq 'com.zw3rk.bean.commons.json.BoundedJson' "$bitgong_main" \
  || {
    printf 'FAIL: Bitgongjakso application does not compile bean-commons\n' >&2
    exit 1
  }
# shellcheck disable=SC2016
grep -Fq 'cp -R "$ROOT/bean-commons/src/main/java/." "$owner_source/"' \
  "$ROOT/scripts/run-external-consumer.sh" \
  || {
    printf 'FAIL: clean runner does not stage exact Bitgongjakso bean-commons owner source\n' >&2
    exit 1
  }

kalxas_build="$ROOT/architecture-tests/external-consumer-kalxas/build.gradle.kts"
kalxas_main="$ROOT/architecture-tests/external-consumer-kalxas/src/main/java/com/kalxas/cut04/KalxasConsumerMain.java"
kalxas_test="$ROOT/architecture-tests/external-consumer-kalxas/src/test/java/com/kalxas/cut04/KalxasConsumerTest.java"
grep -Fq 'java.srcDir("owner-source/dex-pending")' "$kalxas_build" \
  || {
    printf 'FAIL: Kalxas fixture does not compile owner-local dex-pending source\n' >&2
    exit 1
  }
grep -Fq 'java.srcDir("owner-source/kalxas-chain-model")' "$kalxas_build" \
  || {
    printf 'FAIL: Kalxas fixture does not compile owner-local chain-model source\n' >&2
    exit 1
  }
grep -Fq 'com.zw3rk.bean.dex.pending.Dex' "$kalxas_main" \
  || {
    printf 'FAIL: Kalxas application does not compile the pending DEX domain\n' >&2
    exit 1
  }
grep -Fq 'Dex.MINSWAP_V2.displayName()' "$kalxas_test" \
  || {
    printf 'FAIL: Kalxas test does not exercise the pending DEX domain\n' >&2
    exit 1
  }
# shellcheck disable=SC2016
if grep -Fq '"$cutGroup:dex-pending:$cutVersion"' "$kalxas_build"; then
  printf 'FAIL: Kalxas fixture treats owner-local dex-pending as an zw3rk publication coordinate\n' >&2
  exit 1
fi
# shellcheck disable=SC2016
grep -Fq 'cp -R "$ROOT/dex-pending/src/main/java/." "$owner_source/"' \
  "$ROOT/scripts/run-external-consumer.sh" \
  || {
    printf 'FAIL: clean runner does not stage exact Kalxas dex-pending owner source\n' >&2
    exit 1
  }
# shellcheck disable=SC2016
grep -Fq 'cp -R "$ROOT/kalxas-chain-model/src/main/java/." "$chain_model_source/"' \
  "$ROOT/scripts/run-external-consumer.sh" \
  || {
    printf 'FAIL: clean runner does not stage exact Kalxas chain-model owner source\n' >&2
    exit 1
  }
for model in AssetId MultiAsset; do
  # shellcheck disable=SC2016
  grep -Fq '"$chain_model_source/com/zw3rk/bean/kalxas/model/'"$model"'.java"' \
    "$ROOT/scripts/run-external-consumer.sh" \
    || {
      printf 'FAIL: clean runner does not verify staged Kalxas %s source\n' "$model" >&2
      exit 1
    }
done

TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-external-consumer-policy.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

make_policy_root() {
  local destination=$1
  mkdir -p "$destination/architecture-tests" "$destination/scripts"
  cp "$ROOT/settings.gradle.kts" "$destination/settings.gradle.kts"
  cp -R "$ROOT/architecture-tests/external-consumer-kalxas" \
    "$destination/architecture-tests/"
  cp -R "$ROOT/architecture-tests/external-consumer-bitgongjakso" \
    "$destination/architecture-tests/"
  cp "$ROOT/scripts/run-external-consumer-kalxas.sh" \
    "$destination/scripts/run-external-consumer-kalxas.sh"
  cp "$ROOT/scripts/run-external-consumer-bitgongjakso.sh" \
    "$destination/scripts/run-external-consumer-bitgongjakso.sh"
}

expect_policy_reject() {
  local label=$1
  local relative=$2
  local injected=$3
  local policy_root="$TMP/$label"
  make_policy_root "$policy_root"
  printf '%s\n' "$injected" >>"$policy_root/$relative"
  if "$ROOT/scripts/check-external-consumer-fixtures.sh" "$policy_root" \
    >"$TMP/$label.out" 2>&1; then
    printf 'FAIL: external-consumer policy accepted %s\n' "$label" >&2
    exit 1
  fi
}

settings=architecture-tests/external-consumer-kalxas/settings.gradle.kts
build=architecture-tests/external-consumer-kalxas/build.gradle.kts
expect_policy_reject maven-local "$settings" 'mavenLocal()'
expect_policy_reject composite-build "$settings" 'includeBuild("../producer")'
expect_policy_reject flat-directory "$settings" 'flatDir { dirs("../lib") }'
expect_policy_reject dependency-substitution "$settings" 'dependencySubstitution {}'
expect_policy_reject source-control "$settings" 'sourceControl {}'
expect_policy_reject file-dependency "$build" 'dependencies { implementation(files("../bean.jar")) }'
expect_policy_reject project-dependency "$build" 'dependencies { implementation(project(":cbor")) }'
expect_policy_reject dynamic-version "$build" \
  'dependencies { implementation("com.zw3rk.bean:cbor:1.+") }'
expect_policy_reject snapshot-version "$build" \
  'dependencies { implementation("com.zw3rk.bean:cbor:1.0-SNAPSHOT") }'
# shellcheck disable=SC2016
expect_policy_reject owner-source-as-zw3rk-coordinate "$build" \
  'dependencies { implementation("$cutGroup:dex-pending:$cutVersion") }'

printf 'PASS: standalone external-consumer fixture structure\n'
