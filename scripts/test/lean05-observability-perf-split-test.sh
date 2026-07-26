#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT"

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

require_file() {
  [[ -f "$1" ]] || fail "missing required file: $1"
}

reject_path() {
  [[ ! -e "$1" ]] || fail "retired split path remains: $1"
}

require_line() {
  local file=$1
  local line=$2
  grep -Fqx "$line" "$file" || fail "$file lacks exact line: $line"
}

assert_exact_java_set() {
  local root=$1
  local expected=$2
  local actual
  actual=$(mktemp "${TMPDIR:-/tmp}/lean05-java-set.XXXXXX")
  trap 'rm -f "$actual"' RETURN
  if [[ -d "$root" ]]; then
    find "$root" -type f -name '*.java' | sort >"$actual"
  else
    : >"$actual"
  fi
  diff -u "$expected" "$actual" \
    || fail "unexpected Java source set under $root"
  rm -f "$actual"
  trap - RETURN
}

grep -Fq '"node-observability-api"' settings.gradle.kts \
  || fail "settings omit node-observability-api"
grep -Fq '"node-ops-perf"' settings.gradle.kts \
  || fail "settings omit node-ops-perf"

expected_api_main=$(mktemp "${TMPDIR:-/tmp}/lean05-api-main.XXXXXX")
expected_perf_main=$(mktemp "${TMPDIR:-/tmp}/lean05-perf-main.XXXXXX")
expected_perf_test=$(mktemp "${TMPDIR:-/tmp}/lean05-perf-test.XXXXXX")
trap 'rm -f "$expected_api_main" "$expected_perf_main" "$expected_perf_test"' EXIT

cat >"$expected_api_main" <<'EOF'
node-observability-api/src/main/java/com/zw3rk/bean/observability/Cdf.java
node-observability-api/src/main/java/com/zw3rk/bean/observability/jfr/BeanEventNames.java
node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkContextV1.java
node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkProviderV1.java
node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkV1.java
node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventV1.java
EOF
cat >"$expected_perf_main" <<'EOF'
node-ops-perf/src/main/java/com/zw3rk/bean/benchmark/perf/BeanPerfMain.java
node-ops-perf/src/main/java/com/zw3rk/bean/benchmark/perf/BlockProp.java
node-ops-perf/src/main/java/com/zw3rk/bean/benchmark/perf/ClusterDiffusion.java
node-ops-perf/src/main/java/com/zw3rk/bean/benchmark/perf/ClusterDiffusionMain.java
node-ops-perf/src/main/java/com/zw3rk/bean/benchmark/perf/ForgePerf.java
node-ops-perf/src/main/java/com/zw3rk/bean/benchmark/perf/JfrFields.java
node-ops-perf/src/main/java/com/zw3rk/bean/benchmark/perf/MachPerf.java
EOF
cat >"$expected_perf_test" <<'EOF'
node-ops-perf/src/test/java/com/zw3rk/bean/benchmark/perf/BlockPropTest.java
node-ops-perf/src/test/java/com/zw3rk/bean/benchmark/perf/ClusterDiffusionTest.java
node-ops-perf/src/test/java/com/zw3rk/bean/benchmark/perf/ClusterGroundTruthTest.java
node-ops-perf/src/test/java/com/zw3rk/bean/benchmark/perf/ForgePerfTest.java
node-ops-perf/src/test/java/com/zw3rk/bean/benchmark/perf/JfrFieldsTest.java
node-ops-perf/src/test/java/com/zw3rk/bean/benchmark/perf/MachPerfTest.java
EOF

assert_exact_java_set node-observability-api/src/main/java "$expected_api_main"
assert_exact_java_set node-ops-perf/src/main/java "$expected_perf_main"
assert_exact_java_set node-ops-perf/src/test/java "$expected_perf_test"

require_line \
  node-observability-api/src/main/java/com/zw3rk/bean/observability/Cdf.java \
  'package com.zw3rk.bean.observability;'
require_line \
  node-observability-api/src/main/java/com/zw3rk/bean/observability/jfr/BeanEventNames.java \
  'package com.zw3rk.bean.observability.jfr;'

non_jdk_import=$(
  grep -R -nH -E '^import ' node-observability-api/src/main/java 2>/dev/null \
    | grep -v -E ':import (static )?java[.]' || true
)
[[ -z "$non_jdk_import" ]] \
  || fail "node-observability-api is not pure JDK: $non_jdk_import"

reject_path node-app/src/main/java/com/zw3rk/bean/node/perf/Cdf.java
reject_path node-app/src/main/java/com/zw3rk/bean/node/perf/jfr/BeanEventNames.java
reject_path node-app/src/test/java/com/zw3rk/bean/node/perf/CdfTest.java
reject_path benchmark/src/main/java/com/zw3rk/bean/benchmark/perf
reject_path benchmark/src/test/java/com/zw3rk/bean/benchmark/perf

old_import=$(
  grep -R -nH -E \
    '^import com[.]zw3rk[.]bean[.]node[.]perf([.]jfr)?[.](Cdf|BeanEventNames);' \
    --include='*.java' . || true
)
[[ -z "$old_import" ]] || fail "old observability import remains: $old_import"

require_line config/architecture/module-layers.tsv \
  $'node-observability-api\t0\tzw3rk\tobservability-api-library\tretain\t-\t-\t-\t-'
require_line config/architecture/module-layers.tsv \
  $'node-ops-perf\t1\tbitgongjakso\tperformance-tool\tmove\t-\t-\t-\t-'
require_line config/architecture/module-layers.tsv \
  $'benchmark\t6\tzw3rk\tcore-benchmark\tretain\t-\t-\t-\t-'

grep -Fq 'implementation(project(":node-observability-api"))' \
  node-ops-perf/build.gradle.kts \
  || fail "node-ops-perf does not consume node-observability-api"
if grep -Fq 'project(":node-app")' node-ops-perf/build.gradle.kts; then
  fail "node-ops-perf must have no project edge to node-app"
fi
if grep -Fq -- '--enable-native-access' node-ops-perf/build.gradle.kts; then
  fail "offline JFR analysis must not carry an unnecessary native-access grant"
fi

for task in perfAnalyse perfCluster; do
  grep -Fq "tasks.register<JavaExec>(\"$task\")" node-ops-perf/build.gradle.kts \
    || fail "node-ops-perf lacks $task"
  if grep -Fq "tasks.register<JavaExec>(\"$task\")" benchmark/build.gradle.kts; then
    fail "benchmark still owns $task"
  fi
done
grep -Fq 'com.zw3rk.bean.benchmark.perf.BeanPerfMain' node-ops-perf/build.gradle.kts \
  || fail "perfAnalyse main class changed"
grep -Fq 'com.zw3rk.bean.benchmark.perf.ClusterDiffusionMain' \
  node-ops-perf/build.gradle.kts \
  || fail "perfCluster main class changed"

for retained in \
  benchmark/src/main/java/com/zw3rk/bean/benchmark/BlockDecodeBench.java \
  benchmark/src/main/java/com/zw3rk/bean/benchmark/MempoolScalabilityBench.java \
  benchmark/src/main/java/com/zw3rk/bean/benchmark/MempoolScalabilityMain.java \
  benchmark/src/test/java/com/zw3rk/bean/benchmark/BenchSmokeTest.java; do
  require_file "$retained"
done
grep -Fq 'tasks.register<JavaExec>("jmh")' benchmark/build.gradle.kts \
  || fail "benchmark lost its JMH task"
grep -Fq 'tasks.register<JavaExec>("mempoolScalabilityProfile")' \
  benchmark/build.gradle.kts \
  || fail "benchmark lost its mempool profiler"

grep -Fq ':node-ops-perf:perfAnalyse' Makefile \
  || fail "Make perf-analyse does not target node-ops-perf"
grep -Fq ':node-ops-perf:perfCluster' Makefile \
  || fail "Make perf-cluster does not target node-ops-perf"
grep -Fq 'gradle :node-ops-perf:perfAnalyse' scripts/perf-diff-devnet.sh \
  || fail "perf-diff-devnet does not target node-ops-perf"
if grep -R -nH -E ':benchmark:(perfAnalyse|perfCluster)' Makefile scripts \
  --include='*.sh' 2>/dev/null; then
  fail "old benchmark perf task entrypoint remains"
fi

echo "PASS: LEAN-05 observability/performance split contract"
