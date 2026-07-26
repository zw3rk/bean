#!/usr/bin/env bash
# LEAN-07 / FORK-COMMONS: passive fork operations belong to Bitgongjakso.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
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

for type in \
  BattleKind BranchInfo ChainBlock ChainDag ChainSnapshot Divergence \
  DivergenceAnalyzer ForkBranch SentryChainClient SentryChainException; do
  require_file \
    "node-ops-forge/src/main/java/com/zw3rk/bean/node/forkoracle/$type.java"
  reject_path "node-app/src/main/java/com/zw3rk/bean/node/forkoracle/$type.java"
done

for test in \
  ChainDagTest DivergenceAnalyzerTest SentryChainClientTest SentryChainHttpContractTest; do
  require_file \
    "node-ops-forge/src/test/java/com/zw3rk/bean/node/forkoracle/$test.java"
  reject_path "node-app/src/test/java/com/zw3rk/bean/node/forkoracle/$test.java"
done

require_file \
  node-ops-forge/src/main/java/com/zw3rk/bean/node/relay/NetworkForkMain.java
require_file \
  node-ops-forge/src/test/java/com/zw3rk/bean/node/relay/NetworkForkMainTest.java
require_file node-ops-forge/src/test/resources/forkoracle/chain-preview.json
require_file scripts/test/lean05-fork-commons-installed-smoke.sh
reject_path node-app/src/main/java/com/zw3rk/bean/node/relay/NetworkForkMain.java
reject_path node-app/src/test/java/com/zw3rk/bean/node/relay/NetworkForkMainTest.java
reject_path node-app/src/test/resources/forkoracle/chain-preview.json

grep -Fq 'implementation(project(":bean-commons"))' node-ops-forge/build.gradle.kts \
  || fail "node-ops-forge does not consume the Bitgongjakso bean-commons leaf"
if grep -Fq 'implementation(project(":bean-commons"))' node-app/build.gradle.kts; then
  fail "node-app still consumes Bitgongjakso bean-commons"
fi

grep -Fq 'tasks.register<JavaExec>("networkFork")' node-ops-forge/build.gradle.kts \
  || fail "node-ops-forge lacks the preserved networkFork task"
if grep -Fq 'tasks.register<JavaExec>("networkFork")' node-app/build.gradle.kts; then
  fail "node-app still owns the networkFork task"
fi

for target in net-fork-scan am-i-forked diverge; do
  target_line=$(grep -A1 "^$target:" Makefile | tail -n 1)
  [[ "$target_line" == *':node-ops-forge:networkFork'* ]] \
    || fail "Make $target does not preserve the node-ops-forge networkFork alias"
done

for command in fork-scan am-i-forked diverge; do
  grep -Fq "$command" \
    node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/ForgeOpsMain.java \
    || fail "forge-ops help/dispatch omits $command"
done

network_fork=node-ops-forge/src/main/java/com/zw3rk/bean/node/relay/NetworkForkMain.java
if grep -Eq 'N2nPeerHealth[.](renderForkSection|FORK_EXIT_CODE)' "$network_fork"; then
  fail "moved CLI still reaches package-private N2nPeerHealth implementation details"
fi
grep -Fq 'private static final int FORK_EXIT_CODE = 3;' "$network_fork" \
  || fail "moved CLI does not preserve the documented fork exit code"
grep -Fq 'private static String renderForkSection' "$network_fork" \
  || fail "moved CLI does not localize fork rendering"

expected_node=$'node-app\t5\tzw3rk\tnode-application\tsplit-before-cut\t-\t-\t-\t-'
grep -Fqx "$expected_node" config/architecture/module-layers.tsv \
  || fail "node-app still carries the bean-commons boundary exception"
expected_commons=$'bean-commons\t0\tbitgongjakso\tleaf-library\tmove\t-\t-\t-\t-'
grep -Fqx "$expected_commons" config/architecture/module-layers.tsv \
  || fail "bean-commons is not an unconditional Bitgongjakso leaf"

echo "PASS: LEAN-07 passive fork and bean-commons split contract"
