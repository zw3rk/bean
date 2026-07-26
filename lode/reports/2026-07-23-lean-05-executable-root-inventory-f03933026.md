---
type: Report
title: "LEAN-05A executable-root and distribution inventory at f03933026"
date: 2026-07-23
---

# LEAN-05A executable-root and distribution inventory at f03933026

## 1. Result and authority

This is the read-only characterization gate for LEAN-05. It does not move code, alter a build,
generate a manifest, launch an executable, or touch a live system. The literal clean evidence base is:

    f039330267d11fa6d075b8a6aa92ffa49ee4db15

The report-only lease was verified on merged `master` at
`9b1c2d798e5abd2f1ad38f1e3fa83763a1996ccd`. Its exact write allowlist is this file.

At this base there are **71** production Java `main` methods, not the 70 implied by the older
15-index/5-benchmark census. PKG-09 moved `LeiosIndexProfileMain` from `benchmark` to `bean-index`
without changing the total: `bean-index` is now **16** and `benchmark` is now **4**. `node-app`
remains **38**. The build also declares **11** `application` defaults and **64** `JavaExec` tasks.
Two task roots are not production mains: `benchmark:jmh` runs the dependency class
`org.openjdk.jmh.Main`, while `sentry-ingest:pendingOrderEvidence` runs a real test-source class on
the test runtime classpath. All are reconciled below.

The ownership answer follows ADR-0040 and the scoped execution dossier:

- zw3rk retains the Bean node, its active fork-choice/adoption state, block-production engine, node
  protocol adapters, correctness replay, and core benchmarks.
- Bitgongjakso receives wallet, relay/swarm/control-plane applications, integration/fuzz tools,
  operator diagnostics, passive fork analysis, external adoption oracles/reporting, operational
  performance tooling, and node-operations infrastructure.
- Kalxas receives `bean-index`, the sentry family, Workers, ClickHouse/data applications, and their
  operational infrastructure.

`Main --relay-mode` is a temporary mixed router, not authority for zw3rk to retain `RelayMain`.
Likewise, `N2NAdoptionMain` and `SentryAdoptionMain` are external observation/reporting tools; active
node choice and the in-process `ForgeAdoptionLedger`/`ForgeAdoptionTracker` remain zw3rk. The wallet
`flood` modes are subcommands of `WalletCliMain`, not a seventy-second production main.

## 2. Reproducible census

Run from the literal base with a clean index:

```sh
git ls-files 'settings.gradle.kts' | xargs sed -n 's/^include("//p'
for f in $(git ls-files '*src/main/java/*.java' '*src/main/java/**/*.java'); do
  if rg -q 'public[[:space:]]+static[[:space:]]+void[[:space:]]+main[[:space:]]*\(' "$f"; then
    p=$(sed -n 's/^package \([^;]*\);/\1/p' "$f" | head -1)
    printf '%s\t%s.%s\n' "$f" "$p" "$(basename "$f" .java)"
  fi
done | LC_ALL=C sort > /tmp/lean05a-production-mains.tsv
cat /tmp/lean05a-production-mains.tsv
rg -n 'mainClass\.set|mainClass =' --glob 'build.gradle.kts'
rg -n 'tasks\.register<JavaExec>' --glob 'build.gradle.kts'
rg -n '^[A-Za-z0-9_.%-]+:.*##' Makefile
git ls-files 'scripts/**' | LC_ALL=C sort
```

## 3. Vocabulary and completion predicates

The `role` column uses only `RUNTIME_ROOT`, `SUPPORTED_OPERATOR_TOOL`, `DIAGNOSTIC_RCA`,
`BENCHMARK`, `INTEGRATION_HARNESS`, and `OBSOLETE`.

| Disposition | Meaning |
|---|---|
| `RETAIN_ZW3RK` | Retain in the node/correctness repository and its distribution. |
| `MOVE_KALXAS` | Move with the Kalxas product and prove a clean Kalxas launch. |
| `MOVE_BITGONG` | Move directly with the Bitgongjakso product. |
| `MOVE_AFTER_ZW3RK_SEAM` | Move only after consuming a released zw3rk contract rather than `node-app` internals. |
| `SPLIT_ROUTER` | Remove the destination-owned route after the replacement launcher is proven. |
| `CONDITIONAL` | Resolve the named decision/package predicate before the stated deadline. |
| `REMOVE_IF_UNREFERENCED` | Delete only after caller/task/script/reference searches are empty and the replacement is proven. |
| `REPLACE_PER_DESTINATION` | Replace a shared monorepo root independently in each destination. |
| `EXCLUDE_FROM_PRODUCT` | Development governance/evidence input, not a shipped product executable. |

Completion predicates:

- **CP-I:** clean zw3rk checkout builds/tests/launches the retained root and has no runtime dependency
  on a Bitgongjakso application path.
- **CP-B:** clean Bitgongjakso checkout builds/tests/launches the root using released zw3rk artifacts
  only; zw3rk has no reverse compile/runtime dependency on it.
- **CP-K:** clean Kalxas checkout builds/tests/launches the root against released zw3rk artifacts and
  its provider/consumer contract cells pass.
- **CP-SEAM:** the required zw3rk N2C/follow/sync/event contract is versioned, independently tested,
  and rejects `node-app` implementation imports.
- **CP-ROUTER:** the destination launcher preserves CLI/env/exit behavior; the old dispatcher route
  and distribution inclusion are then removed.
- **CP-OBS:** caller, `JavaExec`, application-default, Make, script, workflow, and documentation
  searches are empty or point to the named replacement.
- **CP-ROOT:** each disposable destination tree has its own minimal build/Nix/Make/CI/docs root and
  no product relies on the monorepo-global copy.

## 4. Exhaustive executable inventory

The following is deliberately TSV rather than a visually abbreviated Markdown table. It has the
required exact fourteen columns. Closure tokens are expanded to literal paths in sections 5–7.

```tsv
main_path	main_class	project	gradle_tasks	make_script_entrypoints	role	target_owner	distribution	helper_closure	test_resource_closure	disposition	producing_package	completion_predicate	deadline
bean-index/src/main/java/com/zw3rk/bean/index/BeanIndexMain.java	com.zw3rk.bean.index.BeanIndexMain	bean-index	application:run;indexServe	index-serve	RUNTIME_ROOT	Kalxas	kalxas-index	IDX-RUNTIME	IDX-RUNTIME-TESTS	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/Cip25BackfillMain.java	com.zw3rk.bean.index.Cip25BackfillMain	bean-index	cip25Backfill	-	SUPPORTED_OPERATOR_TOOL	Kalxas	kalxas-index-tools	IDX-CIP25	bean-index/src/test/java/com/zw3rk/bean/index/RocksDbCip25BackfillTest.java	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java	com.zw3rk.bean.index.CntDexExportMain	bean-index	cntDexExport	-	SUPPORTED_OPERATOR_TOOL	Kalxas	kalxas-index-tools	IDX-CNTDEX	bean-index/src/test/java/com/zw3rk/bean/index/CntDexExportMainTest.java;CntAssetMetadataSpillEquivalenceTest.java;RocksDbVsLsmCntExportTest.java	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/OracleSoakMain.java	com.zw3rk.bean.index.OracleSoakMain	bean-index	indexSoak	index-soak	DIAGNOSTIC_RCA	Kalxas	kalxas-index-tools	IDX-RUNTIME	lode/research/indexer/bean-index.md	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/anchor/AnchorRetryMain.java	com.zw3rk.bean.index.anchor.AnchorRetryMain	bean-index	-	-	SUPPORTED_OPERATOR_TOOL	Kalxas	kalxas-index-tools	IDX-ANCHOR	bean-index/src/test/java/com/zw3rk/bean/index/anchor/AnchorRetryMainTest.java	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/dex/GeniusYieldOrderBookAuditMain.java	com.zw3rk.bean.index.dex.GeniusYieldOrderBookAuditMain	bean-index	geniusYieldOrderBookAudit	-	DIAGNOSTIC_RCA	Kalxas	kalxas-index-tools	IDX-DEX	bean-index/src/test/java/com/zw3rk/bean/index/dex/GeniusYieldOrderBookAuditTest.java	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/dex/MuesliSwapAmmOneSideDepositAuditMain.java	com.zw3rk.bean.index.dex.MuesliSwapAmmOneSideDepositAuditMain	bean-index	muesliAmmOneSideDepositAudit	-	DIAGNOSTIC_RCA	Kalxas	kalxas-index-tools	IDX-DEX	bean-index/src/test/java/com/zw3rk/bean/index/dex/MuesliSwapAmmOneSideDepositAuditTest.java	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/dex/MuesliSwapOrderBookAuditMain.java	com.zw3rk.bean.index.dex.MuesliSwapOrderBookAuditMain	bean-index	muesliOrderBookAudit	-	DIAGNOSTIC_RCA	Kalxas	kalxas-index-tools	IDX-DEX	bean-index/src/test/java/com/zw3rk/bean/index/dex/MuesliSwapOrderBookAuditTest.java	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/dex/SplashSpectrumConsumedOrderAuditMain.java	com.zw3rk.bean.index.dex.SplashSpectrumConsumedOrderAuditMain	bean-index	splashSpectrumConsumedOrderAudit	-	DIAGNOSTIC_RCA	Kalxas	kalxas-index-tools	IDX-DEX	bean-index/src/test/java/com/zw3rk/bean/index/dex/SplashSpectrumConsumedOrderAuditTest.java	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/dex/SundaeSwapV3OrderAuditMain.java	com.zw3rk.bean.index.dex.SundaeSwapV3OrderAuditMain	bean-index	sundaeV3OrderAudit	-	DIAGNOSTIC_RCA	Kalxas	kalxas-index-tools	IDX-DEX	bean-index/src/test/java/com/zw3rk/bean/index/dex/SundaeSwapV3OrderAuditTest.java	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/dex/SundaeSwapV3PoolAuditMain.java	com.zw3rk.bean.index.dex.SundaeSwapV3PoolAuditMain	bean-index	sundaeV3PoolAudit	-	DIAGNOSTIC_RCA	Kalxas	kalxas-index-tools	IDX-DEX	bean-index/src/test/java/com/zw3rk/bean/index/dex/SundaeSwapV3PoolAuditTest.java;lode/runbooks/sundae-v3-backfill.md	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/dex/SundaeSwapV3PoolSpendAuditMain.java	com.zw3rk.bean.index.dex.SundaeSwapV3PoolSpendAuditMain	bean-index	sundaeV3PoolSpendAudit	-	DIAGNOSTIC_RCA	Kalxas	kalxas-index-tools	IDX-DEX	bean-index/src/test/java/com/zw3rk/bean/index/dex/SundaeSwapV3PoolSpendAuditTest.java;lode/runbooks/sundae-v3-backfill.md	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/dex/WingRidersV2ImmutableDbProbeMain.java	com.zw3rk.bean.index.dex.WingRidersV2ImmutableDbProbeMain	bean-index	-	-	DIAGNOSTIC_RCA	Kalxas	kalxas-index-tools	IDX-DEX	bean-index/src/test/java/com/zw3rk/bean/index/dex/WingRidersV2ImmutableDbProbeTest.java	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/leios/LeiosIndexProfileMain.java	com.zw3rk.bean.index.leios.LeiosIndexProfileMain	bean-index	leiosIndexProfile	scripts/bean-index-leios-profile.sh (no Make target)	BENCHMARK	Kalxas	kalxas-index-benchmark	IDX-LEIOS	bean-index/src/test/java/com/zw3rk/bean/index/leios/LeiosIndexProfileMainTest.java;scripts/test/bean-index-leios-profile-test.sh	MOVE_KALXAS	PKG-09;PKG-18	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/rollback/PreviewLsmRollbackDriverMain.java	com.zw3rk.bean.index.rollback.PreviewLsmRollbackDriverMain	bean-index	rollbackDriver	-	INTEGRATION_HARNESS	Kalxas	kalxas-index-tools	IDX-ROLLBACK	-	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-index/src/main/java/com/zw3rk/bean/index/rollback/SyntheticRollbackFixtureMain.java	com.zw3rk.bean.index.rollback.SyntheticRollbackFixtureMain	bean-index	rollbackFixture	-	INTEGRATION_HARNESS	Kalxas	kalxas-index-tools	IDX-ROLLBACK	bean-index/src/test/java/com/zw3rk/bean/index/rollback/SyntheticRollbackFixtureMainTest.java	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
bean-wallet/src/main/java/com/zw3rk/bean/wallet/App.java	com.zw3rk.bean.wallet.App	bean-wallet	application:run;walletCli;walletGui	wallet;wallet-cli	RUNTIME_ROOT	Bitgongjakso	bitgong-wallet	WALLET-APP	bean-wallet/src/test/java/com/zw3rk/bean/wallet/Regression_send_magic_and_slot_ttl.java;bean-wallet/src/test/**	MOVE_AFTER_ZW3RK_SEAM	PKG-13A;PKG-13B	CP-SEAM;CP-B	before PKG-16D starts
bean-wallet/src/main/java/com/zw3rk/bean/wallet/cli/WalletCliMain.java	com.zw3rk.bean.wallet.cli.WalletCliMain	bean-wallet	cli	wallet-cli;WALLET_ARGS=flood|flood --independent|flood --chains	SUPPORTED_OPERATOR_TOOL	Bitgongjakso	bitgong-wallet-cli	WALLET-CLI	bean-wallet/src/test/java/com/zw3rk/bean/wallet/cli/WalletCliMainTest.java;WalletCliMainFloodTest.java;WalletCliMainFloodIndependentTest.java;WalletCliMainFloodChainsTest.java;WalletCliMainRewardsTest.java	MOVE_AFTER_ZW3RK_SEAM	PKG-13A;PKG-13B	CP-SEAM;CP-B	before PKG-16D starts
bean-wallet/src/main/java/com/zw3rk/bean/wallet/reg/PoolRegMain.java	com.zw3rk.bean.wallet.reg.PoolRegMain	bean-wallet	poolReregister	-	SUPPORTED_OPERATOR_TOOL	Bitgongjakso	bitgong-wallet-cli	WALLET-CLI	lode/runbooks/bean-wallet-cli.md;lode/runbooks/leios-pool-reregistration.md	MOVE_AFTER_ZW3RK_SEAM	PKG-13A;PKG-13B	CP-SEAM;CP-B	before PKG-16D starts
bean-wallet/src/main/java/com/zw3rk/bean/wallet/reject/RejectDifferentialMain.java	com.zw3rk.bean.wallet.reject.RejectDifferentialMain	bean-wallet	rejectDiff	reject-diff	INTEGRATION_HARNESS	Bitgongjakso	bitgong-integration	WALLET-REJECT	bean-wallet/src/test/java/com/zw3rk/bean/wallet/reject/RejectVectorsTest.java;lode/plan/honest-enforcing-node.md	MOVE_AFTER_ZW3RK_SEAM	PKG-13A;PKG-13B	CP-SEAM;CP-B	before PKG-16D starts
benchmark/src/main/java/com/zw3rk/bean/benchmark/MempoolContentionMain.java	com.zw3rk.bean.benchmark.MempoolContentionMain	benchmark	mempoolContentionProfile	-	BENCHMARK	zw3rk	zw3rk-bench	BENCH-MEMPOOL	lode/research/performance/mempool-scalability-profiling.md	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
benchmark/src/main/java/com/zw3rk/bean/benchmark/MempoolScalabilityMain.java	com.zw3rk.bean.benchmark.MempoolScalabilityMain	benchmark	mempoolScalabilityProfile	-	BENCHMARK	zw3rk	zw3rk-bench	BENCH-MEMPOOL	lode/handoff/2026-07-23-mempool-scalability-profile.md;lode/research/performance/mempool-scalability-profiling.md	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
benchmark/src/main/java/com/zw3rk/bean/benchmark/perf/BeanPerfMain.java	com.zw3rk.bean.benchmark.perf.BeanPerfMain	benchmark	perfAnalyse	perf-analyse	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-ops	BENCH-PERF	benchmark/src/test/java/com/zw3rk/bean/benchmark/perf/BlockPropTest.java;ForgePerfTest.java;JfrFieldsTest.java;MachPerfTest.java	MOVE_BITGONG	LEAN-05	CP-B	before PKG-16D starts
benchmark/src/main/java/com/zw3rk/bean/benchmark/perf/ClusterDiffusionMain.java	com.zw3rk.bean.benchmark.perf.ClusterDiffusionMain	benchmark	perfCluster	perf-cluster;perf-cluster-harness;perf-cluster-netem	BENCHMARK	Bitgongjakso	bitgong-node-ops	BENCH-PERF	benchmark/src/test/java/com/zw3rk/bean/benchmark/perf/ClusterDiffusionTest.java;ClusterGroundTruthTest.java	MOVE_BITGONG	LEAN-05	CP-B	before PKG-16D starts
from-genesis-indexer/src/main/java/com/zw3rk/bean/indexer/FromGenesisLiveMain.java	com.zw3rk.bean.indexer.FromGenesisLiveMain	from-genesis-indexer	application:run;foldDuringSync	-	RUNTIME_ROOT	Kalxas	kalxas-index-conditional	FROMGEN	from-genesis-indexer/src/test/**;from-genesis-indexer/src/integrationTest/**	CONDITIONAL	PKG-10A;PKG-10B	CP-K	before PKG-20K starts
node-app/src/main/java/com/zw3rk/bean/node/FollowStallProbeMain.java	com.zw3rk.bean.node.FollowStallProbeMain	node-app	followStallProbe	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-tools	NODE-FOLLOW	lode/research/consensus/follow-stall-all-peers-wedge.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java	com.zw3rk.bean.node.FullNodeMain	node-app	fullNode	node;node-record;perf-serve	RUNTIME_ROOT	zw3rk	zw3rk-node	NODE-ACTIVE	node-app/src/test/**;node-app/src/integrationTest/**	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/LedgerCheckpointRealDbSoak.java	com.zw3rk.bean.node.LedgerCheckpointRealDbSoak	node-app	ledgerCheckpointRealDbSoak	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-tools	NODE-CHECKPOINT	node-app/src/test/java/com/zw3rk/bean/node/checkpoint/LedgerCheckpointSoakEngineTest.java;node-app/src/integrationTest/java/com/zw3rk/bean/node/checkpoint/Regression_157_realdb_verify_soak.java	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/Main.java	com.zw3rk.bean.node.Main	node-app	application:run	run;relay via --relay-mode	RUNTIME_ROOT	zw3rk	zw3rk-node	NODE-ROUTER	node-app/src/test/**;Makefile	SPLIT_ROUTER	LEAN-01;LEAN-05	CP-I;CP-ROUTER	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/SnapshotMain.java	com.zw3rk.bean.node.SnapshotMain	node-app	downloadSnapshot	snapshot	SUPPORTED_OPERATOR_TOOL	zw3rk	zw3rk-node-tools	NODE-SNAPSHOT	lode/research/consensus/restart-refold-fork.md;lode/research/performance/catchup-oom-rca.md	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/UtxoHealthMain.java	com.zw3rk.bean.node.UtxoHealthMain	node-app	utxoHealth	utxo-health	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-tools	NODE-CHECKPOINT	lode/postmortem/2026-06-12-node-restart-overlay-gap.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/bench/CorpusExportMain.java	com.zw3rk.bean.node.bench.CorpusExportMain	node-app	corpusExport	corpus-export	BENCHMARK	zw3rk	zw3rk-bench	NODE-REPLAY	node-app/src/test/java/com/zw3rk/bean/node/bench/CorpusExportMainTest.java;lode/plan/sync-measurement-harness.md	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/bench/ReplayBenchmarkMain.java	com.zw3rk.bean.node.bench.ReplayBenchmarkMain	node-app	replayBench	bench-replay	BENCHMARK	zw3rk	zw3rk-bench	NODE-REPLAY	lode/plan/sync-measurement-harness.md;lode/runbooks/enforcement-flips.md	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/forge/ForgeAdoptionAuthoritativeMain.java	com.zw3rk.bean.node.forge.ForgeAdoptionAuthoritativeMain	node-app	forgeAdoptionAuthoritative	scripts/forge-plots.R	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-forge-analysis	FORGE-EXTERNAL	scripts/test/forge-authoritative-winrate.R;lode/plan/network-fork-visibility-and-adoption.md	MOVE_BITGONG	LEAN-05	CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/forge/ForgeServeMain.java	com.zw3rk.bean.node.forge.ForgeServeMain	node-app	forgeServe	forge-serve	RUNTIME_ROOT	zw3rk	zw3rk-node	FORGE-CORE	node-app/src/test/java/com/zw3rk/bean/node/forge/**;lode/plan/block-producer-readiness.md	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/forge/N2NAdoptionMain.java	com.zw3rk.bean.node.forge.N2NAdoptionMain	node-app	forgeAdoptionN2n	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-forge-analysis	FORGE-N2N	node-app/src/test/java/com/zw3rk/bean/node/forge/N2NAdoptionMainTest.java	MOVE_BITGONG	LEAN-05	CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/forge/SentryAdoptionMain.java	com.zw3rk.bean.node.forge.SentryAdoptionMain	node-app	forgeAdoptionSentry	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-forge-analysis	FORGE-SENTRY	lode/plan/network-fork-visibility-and-adoption.md	MOVE_BITGONG	LEAN-05	CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/leios/BlockCaptureMain.java	com.zw3rk.bean.node.leios.BlockCaptureMain	node-app	blockCapture	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-tools	NODE-LEIOS	lode/plan/2026-07-18-repository-boundaries-and-lean-execution.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosFollowMain.java	com.zw3rk.bean.node.leios.LeiosFollowMain	node-app	leiosFollow	leios-follow	RUNTIME_ROOT	zw3rk	zw3rk-node	NODE-LEIOS	node-app/src/test/java/com/zw3rk/bean/node/leios/**;lode/plan/leios-implementation.md	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosKeyGenMain.java	com.zw3rk.bean.node.leios.LeiosKeyGenMain	node-app	leiosKeyGen	leios-keygen	SUPPORTED_OPERATOR_TOOL	Bitgongjakso	bitgong-node-tools	NODE-LEIOS	lode/plan/leios-participation.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/leios/VoteMissReport.java	com.zw3rk.bean.node.leios.VoteMissReport	node-app	voteMisses	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-tools	NODE-LEIOS	node-app/src/test/java/com/zw3rk/bean/node/leios/VoteMissReportTest.java	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/localclient/LocalNodeMain.java	com.zw3rk.bean.node.localclient.LocalNodeMain	node-app	localNode	n2c-serve	RUNTIME_ROOT	zw3rk	zw3rk-node	NODE-N2C	node-app/src/test/java/com/zw3rk/bean/node/localclient/**	RETAIN_ZW3RK	PKG-13A;LEAN-05	CP-I	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/localclient/StakingQueryCaptureMain.java	com.zw3rk.bean.node.localclient.StakingQueryCaptureMain	node-app	captureStakingQueries	staking-crosscheck-capture	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-tools	NODE-N2C	node-app/src/integrationTest/java/com/zw3rk/bean/node/localclient/StakingQueryGoldenCrossCheckIT.java;StakingQueryLoopbackIT.java;lode/runbooks/staking-crosscheck.md	MOVE_AFTER_ZW3RK_SEAM	PKG-13A;LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/relay/NetworkForkMain.java	com.zw3rk.bean.node.relay.NetworkForkMain	node-app	networkFork	net-fork-scan;am-i-forked;diverge	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-fork-analysis	D11-FORKORACLE	node-app/src/test/java/com/zw3rk/bean/node/forkoracle/DivergenceAnalyzerTest.java;SentryChainHttpContractTest.java;node-app/src/test/java/com/zw3rk/bean/node/relay/NetworkForkMainTest.java	MOVE_BITGONG	LEAN-01;LEAN-05	CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/relay/RelayAuthKeygen.java	com.zw3rk.bean.node.relay.RelayAuthKeygen	node-app	relayAuthKeygen	-	SUPPORTED_OPERATOR_TOOL	Bitgongjakso	bitgong-relay-tools	RELAY-RUNTIME	node-app/src/test/java/com/zw3rk/bean/node/relay/RelayAuthKeygenTest.java	MOVE_AFTER_ZW3RK_SEAM	LEAN-01;LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/relay/RelayFleetHealthMain.java	com.zw3rk.bean.node.relay.RelayFleetHealthMain	node-app	relayFleetHealth	relay-fly-health;relay-fork-check	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-relay-tools	RELAY-OPS	node-app/src/test/java/com/zw3rk/bean/node/relay/RelayFleetHealthMainTest.java;scripts/test/relay-fly-health-test.sh	MOVE_AFTER_ZW3RK_SEAM	LEAN-01;LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/relay/RelayFreshnessSpikeMain.java	com.zw3rk.bean.node.relay.RelayFreshnessSpikeMain	node-app	relayFreshnessSpike	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-relay-tools	RELAY-OPS	node-app/src/test/java/com/zw3rk/bean/node/relay/**	MOVE_AFTER_ZW3RK_SEAM	LEAN-01;LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/relay/RelayMain.java	com.zw3rk.bean.node.relay.RelayMain	node-app	relay	relay;cloud/relay-fly/entrypoint.sh	RUNTIME_ROOT	Bitgongjakso	bitgong-relay-app	RELAY-RUNTIME	node-app/src/test/java/com/zw3rk/bean/node/relay/**;cloud/relay-fly/**	MOVE_AFTER_ZW3RK_SEAM	LEAN-01;LEAN-05	CP-SEAM;CP-ROUTER;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/relay/RelayProbeMain.java	com.zw3rk.bean.node.relay.RelayProbeMain	node-app	relayProbe	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-relay-tools	RELAY-OPS	lode/plan/relay-metrics-tracking.md;lode/plan/relay-outbound-peering.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-01;LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/relay/TipWavefrontMain.java	com.zw3rk.bean.node.relay.TipWavefrontMain	node-app	relayTipWavefront	relay-tip-wavefront;relay-wavefront-pdf	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-relay-tools	RELAY-WAVEFRONT	node-app/src/test/java/com/zw3rk/bean/node/relay/TipWavefrontMainTest.java;scripts/relay-tip-wavefront.sh;scripts/relay-wavefront-pdf.sh	MOVE_AFTER_ZW3RK_SEAM	LEAN-01;LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/replay/DecodeBench.java	com.zw3rk.bean.node.replay.DecodeBench	node-app	decodeBench	-	BENCHMARK	zw3rk	zw3rk-bench	NODE-REPLAY	benchmark/src/test/java/com/zw3rk/bean/benchmark/BenchSmokeTest.java	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/replay/EtaContinueMain.java	com.zw3rk.bean.node.replay.EtaContinueMain	node-app	etaContinue	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-tools	NODE-REPLAY	lode/reports/2026-07-23-three-owner-split-scope-and-execution.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/replay/EtaRefoldMain.java	com.zw3rk.bean.node.replay.EtaRefoldMain	node-app	etaRefold	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-tools	NODE-REPLAY	lode/plan/2026-07-18-repository-boundaries-and-lean-execution.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/replay/EtaScheduleProbeMain.java	com.zw3rk.bean.node.replay.EtaScheduleProbeMain	node-app	etaScheduleProbe	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-tools	NODE-REPLAY	lode/reports/2026-07-23-three-owner-split-scope-and-execution.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/replay/GenesisRatifyCompareMain.java	com.zw3rk.bean.node.replay.GenesisRatifyCompareMain	node-app	genesisRatifyCompare	genesis-ratify-compare	INTEGRATION_HARNESS	Bitgongjakso	bitgong-integration	NODE-REPLAY	lode/reports/2026-07-23-three-owner-split-scope-and-execution.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/replay/GenesisReplayMain.java	com.zw3rk.bean.node.replay.GenesisReplayMain	node-app	genesisReplay	genesis-replay;genesis-phase2	INTEGRATION_HARNESS	zw3rk	zw3rk-correctness	NODE-REPLAY	lode/plan/from-genesis-phase2-soak.md;lode/plan/sync-from-genesis.md	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/replay/GenesisStakingReplayMain.java	com.zw3rk.bean.node.replay.GenesisStakingReplayMain	node-app	genesisRatify	genesis-ratify	INTEGRATION_HARNESS	zw3rk	zw3rk-correctness	NODE-REPLAY	lode/plan/from-genesis-accounting-and-checkpoint.md	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/replay/V2CtxRcaMain.java	com.zw3rk.bean.node.replay.V2CtxRcaMain	node-app	v2CtxRca	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-tools	NODE-REPLAY	lode/research/plutus/preconway-v1v2-budget-no-evaluator-drift.md;lode/research/plutus/preconway-v1v2-budget-overcount.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/replay/WitnessBench.java	com.zw3rk.bean.node.replay.WitnessBench	node-app	witnessBench	-	BENCHMARK	zw3rk	zw3rk-bench	NODE-REPLAY	benchmark/src/test/java/com/zw3rk/bean/benchmark/BenchSmokeTest.java	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/sync/FromGenesisSyncMain.java	com.zw3rk.bean.node.sync.FromGenesisSyncMain	node-app	fromGenesisSync	-	RUNTIME_ROOT	zw3rk	zw3rk-node	NODE-SYNC	lode/research/performance/from-genesis-network-sync.md	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/sync/GenesisSyncProbe.java	com.zw3rk.bean.node.sync.GenesisSyncProbe	node-app	genesisSyncProbe	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-tools	NODE-SYNC	lode/audit-2026-06-19-network.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/sync/PeerDiscoveryMain.java	com.zw3rk.bean.node.sync.PeerDiscoveryMain	node-app	discoverPeers	-	DIAGNOSTIC_RCA	Bitgongjakso	bitgong-node-tools	NODE-SYNC	lode/reports/2026-07-23-three-owner-split-scope-and-execution.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
node-app/src/main/java/com/zw3rk/bean/node/sync/TurboChunkSyncMain.java	com.zw3rk.bean.node.sync.TurboChunkSyncMain	node-app	turboSync	turbo-sync	RUNTIME_ROOT	zw3rk	zw3rk-node	NODE-SYNC	lode/research/genesis-sync/sync-and-fold-paths.md	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
sentry-agent/src/main/java/com/zw3rk/bean/sentry/agent/SentryMain.java	com.zw3rk.bean.sentry.agent.SentryMain	sentry-agent	application:run	sentry;sentry-fly-deploy	RUNTIME_ROOT	Kalxas	kalxas-sentry	SENTRY-AGENT	sentry-agent/src/test/**;cloud/sentry-fly/**	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
sentry-coordinator/src/main/java/com/zw3rk/bean/sentry/coordinator/CoordinatorMain.java	com.zw3rk.bean.sentry.coordinator.CoordinatorMain	sentry-coordinator	application:run	sentry-coordinator	RUNTIME_ROOT	Kalxas	kalxas-sentry	SENTRY-COORD	sentry-coordinator/src/test/**;config/sentry-coordinator.properties.example	MOVE_KALXAS	PKG-05;PKG-18	CP-K	before PKG-20K starts
sentry-enricher/src/main/java/com/zw3rk/bean/sentry/enricher/EnricherMain.java	com.zw3rk.bean.sentry.enricher.EnricherMain	sentry-enricher	application:run	sentry-enricher	RUNTIME_ROOT	Kalxas	kalxas-sentry	SENTRY-ENRICH	sentry-enricher/src/test/**;scripts/sentry-deploy-verified-body.sh	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
sentry-enricher/src/main/java/com/zw3rk/bean/sentry/enricher/ValidatorMain.java	com.zw3rk.bean.sentry.enricher.ValidatorMain	sentry-enricher	-	-	OBSOLETE	Kalxas	none	SENTRY-ENRICH	lode/decisions/0025-sentry-dry-run-validator.md;replacement sentry-validator/src/main/java/com/zw3rk/bean/sentry/validator/DryRunValidatorMain.java	REMOVE_IF_UNREFERENCED	PKG-05	CP-OBS	before PKG-20K starts
sentry-forktracker/src/main/java/com/zw3rk/bean/sentry/forktracker/ForkTrackerMain.java	com.zw3rk.bean.sentry.forktracker.ForkTrackerMain	sentry-forktracker	application:run	sentry-forktracker	RUNTIME_ROOT	Kalxas	kalxas-sentry	SENTRY-FORK	sentry-forktracker/src/test/**	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
sentry-ingest/src/main/java/com/zw3rk/bean/sentry/ingest/IngestMain.java	com.zw3rk.bean.sentry.ingest.IngestMain	sentry-ingest	application:run	sentry-ingest	RUNTIME_ROOT	Kalxas	kalxas-sentry	SENTRY-INGEST	sentry-ingest/src/test/**	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
sentry-validator/src/main/java/com/zw3rk/bean/sentry/validator/DryRunValidatorMain.java	com.zw3rk.bean.sentry.validator.DryRunValidatorMain	sentry-validator	application:run	sentry-dist	RUNTIME_ROOT	Kalxas	kalxas-sentry	SENTRY-VALIDATE	sentry-validator/src/test/**;lode/research/bean-sentry/dry-run-validator-remaining.md	MOVE_KALXAS	PKG-05;PKG-18	CP-K	before PKG-20K starts
tx-fuzzer/src/main/java/com/zw3rk/bean/fuzzer/FuzzerMain.java	com.zw3rk.bean.fuzzer.FuzzerMain	tx-fuzzer	application:run;fuzz	fuzz	INTEGRATION_HARNESS	Bitgongjakso	bitgong-integration	FUZZ	tx-fuzzer/src/test/**;lode/research/fuzzing/README.md	MOVE_AFTER_ZW3RK_SEAM	LEAN-05;PKG-16D	CP-B	before PKG-16D starts
-	org.openjdk.jmh.Main	benchmark	jmh	bench	BENCHMARK	zw3rk	zw3rk-bench	BENCH-JMH	benchmark/src/main/java/com/zw3rk/bean/benchmark/BlockDecodeBench.java;Ed25519VerifyBench.java;MempoolRevalidationBench.java;MempoolScalabilityBench.java;UtxoLookupBench.java;WitnessVerifyBench.java;benchmark/src/test/java/com/zw3rk/bean/benchmark/BenchSmokeTest.java	RETAIN_ZW3RK	LEAN-05	CP-I	before PKG-16D starts
sentry-ingest/src/test/java/com/zw3rk/bean/sentry/ingest/PendingOrderEvidenceMain.java	com.zw3rk.bean.sentry.ingest.PendingOrderEvidenceMain	sentry-ingest	pendingOrderEvidence	-	DIAGNOSTIC_RCA	Kalxas	kalxas-sentry-evidence	SENTRY-PENDING	sentry-ingest/src/test/**;test runtime classpath	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
-	-	cloud/coordinator-cf	-	coordinator-cf-dev;coordinator-cf-deploy;cloud/coordinator-cf/src/worker.ts	RUNTIME_ROOT	Kalxas	kalxas-worker	CF-COORD	cloud/coordinator-cf/test/**	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
-	-	cloud/sentry-api-cf	-	sentry-api-cf-dev;sentry-api-cf-deploy;cloud/sentry-api-cf/src/worker.ts	RUNTIME_ROOT	Kalxas	kalxas-worker	CF-API	cloud/sentry-api-cf/test/**	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
-	-	cloud/relay-fly	-	cloud/relay-fly/entrypoint.sh;relay-fly-deploy;relay-fly-scale	RUNTIME_ROOT	Bitgongjakso	bitgong-relay-app	RELAY-FLY	cloud/relay-fly/fly.toml;cloud/relay-fly/scale.sh;cloud/relay-fly/Dockerfile	MOVE_AFTER_ZW3RK_SEAM	LEAN-01;LEAN-05	CP-SEAM;CP-B	before PKG-16D starts
-	-	cloud/sentry-fly	-	cloud/sentry-fly/entrypoint.sh;sentry-fly-deploy;sentry-fly-scale	RUNTIME_ROOT	Kalxas	kalxas-sentry	SENTRY-FLY	cloud/sentry-fly/fly.toml;cloud/sentry-fly/scale.sh;cloud/sentry-fly/Dockerfile	MOVE_KALXAS	PKG-18;PKG-20K	CP-K	before PKG-20K starts
-	-	scripts/bean-index-leios-profile.sh	-	scripts/bean-index-leios-profile.sh (direct only; no Make target)	BENCHMARK	Kalxas	kalxas-index-benchmark	IDX-LEIOS	scripts/test/bean-index-leios-profile-test.sh	MOVE_KALXAS	PKG-09;PKG-18	CP-K	before PKG-20K starts
-	-	ops/darwin-2	-	ops/darwin-2/com.bean.producer-supervisor.plist;ops/darwin-2/bean-supervise.sh	SUPPORTED_OPERATOR_TOOL	Bitgongjakso	bitgong-node-ops	OPS-DARWIN	ops/darwin-2/README.md;ops/darwin-2/bean-node.sh;ops/darwin-2/deploy.sh;ops/darwin-2/leios-supervisor.sh	MOVE_BITGONG	LEAN-05;PKG-18	CP-B	before PKG-16D starts
-	-	db	-	db/dev2bean-run.sh	INTEGRATION_HARNESS	Bitgongjakso	bitgong-integration	INTEGRATION-DB	db/dev2bean-run.sh	MOVE_BITGONG	LEAN-05;PKG-18	CP-B	before PKG-16D starts
-	-	config/architecture	-	scripts/check-kalxas-extraction-manifest.sh	INTEGRATION_HARNESS	Shared	development-governance	PKG06-CONTROL	scripts/test/kalxas-extraction-manifest-test.sh;config/architecture/kalxas-extraction.paths	EXCLUDE_FROM_PRODUCT	PKG-06F1	CP-ROOT	before PKG-20K starts
```

## 5. Helper, test, resource, and documentation closure

The tokens in the executable table are traceability labels, not wildcard move instructions. The
future manifests must resolve them to literal tracked paths and fail closed on drift.

| Token/family | Literal closure and ownership rule |
|---|---|
| `IDX-*` | The helper packages under `bean-index/src/main/java/com/zw3rk/bean/index/` that are imported by the named root, the corresponding literal tests under `bean-index/src/test/java/com/zw3rk/bean/index/`, and `bean-index/build.gradle.kts` move to Kalxas. `IDX-DEX`, `IDX-ANCHOR`, `IDX-ROLLBACK`, and `IDX-LEIOS` stay separate manifest groups so operator/audit tools are not mistaken for the index server. |
| `WALLET-*` | The imported wallet GUI/CLI/payment/registration/reject helpers, `bean-wallet/build.gradle.kts`, the named CLI tests, and `lode/runbooks/bean-wallet-cli.md` move after PKG-13A/B. `WalletCliMain` owns `send`, `braid`, `pool`, `flood`, `flood --independent`, and `flood --chains`; none is a new class root. |
| `BENCH-MEMPOOL`; `BENCH-JMH` | `benchmark/src/main/java/com/zw3rk/bean/benchmark/MempoolBenchFixture.java`, `MempoolRevalidationBench.java`, `MempoolScalabilityBench.java`, and `UtxoLookupBench.java`, plus their zw3rk test slices, stay with zw3rk. |
| `BENCH-PERF` | The literal production files in `benchmark/src/main/java/com/zw3rk/bean/benchmark/perf/` and tests `BlockPropTest.java`, `ClusterDiffusionTest.java`, `ClusterGroundTruthTest.java`, `ForgePerfTest.java`, `JfrFieldsTest.java`, and `MachPerfTest.java` move to Bitgongjakso. `BenchSmokeTest` is split by referenced destination root. |
| `NODE-ACTIVE`; `NODE-FOLLOW`; `NODE-CHECKPOINT`; `NODE-REPLAY`; `NODE-N2C`; `NODE-LEIOS`; `NODE-SYNC` | Resolve each main's imports transitively. Keep correctness engines and node adapters in zw3rk; move only operator launch/report/capture/RCA composition after a released seam. Focused core tests remain with the behavior they prove even when their operator main moves. |
| `RELAY-*` | Use the literal 53-production-file, 5-follow-file, 91-test-file, script/fixture/Fly inventory in `lode/reports/2026-07-23-lean-01-relay-closure-c0b873f5f.md`. Its per-file dispositions control; this report only owns executable distribution. |
| `SENTRY-*`; `CF-*` | Each named sentry project's build file, imported sentry modules, project-local tests/resources, the two Worker trees, six sentry example configs, and six ClickHouse files listed in section 7 move to Kalxas. |
| `FROMGEN` | `from-genesis-indexer/build.gradle.kts`, its production/test/integration source, and its configuration move only if PKG-10A/10B remove the `node-app` implementation dependency; otherwise the package is redesigned or omitted. |
| `FUZZ` | `tx-fuzzer/build.gradle.kts`, its five production Java files, tests, and `lode/research/fuzzing/README.md` move to Bitgongjakso after the supported protocol artifacts replace monorepo project edges. |

The exact production-main census is independently checkable by diffing the first two TSV columns
against the sorted command in section 2. For test closure, generate a literal candidate set per main:

```sh
while IFS="$(printf '\t')" read -r path class; do
  simple=${class##*.}
  rg -l "\\b${simple}\\b" --glob '*src/test/**/*.java' --glob '*src/integrationTest/**/*.java' \
    --glob 'scripts/test/**' --glob 'lode/**' || true
done < /tmp/lean05a-production-mains.tsv
```

Then classify each returned path by the behavior it proves; do not move a core correctness test merely
because it mentions an operator main. Resources and fixtures follow the consuming test, never a
directory name alone.

### 5.1 D-11 passive fork-analysis closure: exactly ten production files

All ten files below move to Bitgongjakso with passive `NetworkForkMain`. They consume Kalxas
`/v1/chain` as observation data and must not enter zw3rk active chain selection:

```text
node-app/src/main/java/com/zw3rk/bean/node/forkoracle/BattleKind.java
node-app/src/main/java/com/zw3rk/bean/node/forkoracle/BranchInfo.java
node-app/src/main/java/com/zw3rk/bean/node/forkoracle/ChainBlock.java
node-app/src/main/java/com/zw3rk/bean/node/forkoracle/ChainDag.java
node-app/src/main/java/com/zw3rk/bean/node/forkoracle/ChainSnapshot.java
node-app/src/main/java/com/zw3rk/bean/node/forkoracle/Divergence.java
node-app/src/main/java/com/zw3rk/bean/node/forkoracle/DivergenceAnalyzer.java
node-app/src/main/java/com/zw3rk/bean/node/forkoracle/ForkBranch.java
node-app/src/main/java/com/zw3rk/bean/node/forkoracle/SentryChainClient.java
node-app/src/main/java/com/zw3rk/bean/node/forkoracle/SentryChainException.java
```

The direct tests are
`node-app/src/test/java/com/zw3rk/bean/node/forkoracle/DivergenceAnalyzerTest.java` and
`node-app/src/test/java/com/zw3rk/bean/node/forkoracle/SentryChainHttpContractTest.java`.
The external Kalxas provider fixture is a required PKG-03B/PKG-12 compatibility cell.

### 5.2 Forge engine versus adoption/reporting

The retained zw3rk engine is the following literal closure:

```text
node-app/src/main/java/com/zw3rk/bean/node/ForgeAdoptionLedger.java
node-app/src/main/java/com/zw3rk/bean/node/ForgeAdoptionTracker.java
node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java
node-app/src/main/java/com/zw3rk/bean/node/forge/BlockProducer.java
node-app/src/main/java/com/zw3rk/bean/node/forge/ForgeServeMain.java
node-app/src/main/java/com/zw3rk/bean/node/forge/ForgeService.java
node-app/src/main/java/com/zw3rk/bean/node/forge/LeadershipSchedule.java
node-app/src/main/java/com/zw3rk/bean/node/forge/LeadershipScheduleProvider.java
node-app/src/main/java/com/zw3rk/bean/node/forge/LeiosVotingKey.java
node-app/src/main/java/com/zw3rk/bean/node/forge/PoolKeys.java
node-app/src/main/java/com/zw3rk/bean/node/forge/ProducerService.java
```

The external classification, HTTP oracle, CSV/reporting, command, and PoolTool closure moved to
the Bitgongjakso `node-ops-forge` application in the 2026-07-26 re-audit:

```text
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/AdoptionStatus.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/AuthoritativeVerdictCsv.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/ForgeAdoptionAuthoritative.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/ForgeAdoptionAuthoritativeMain.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/ForgeAdoptionOracle.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/ForgeMetricsCsv.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/ForgeOpsMain.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/ForgeOutcomesCsv.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/ForgeWinRateSummary.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/HttpAdoptionOracle.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/JsonLite.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/KleioScanAdoptionOracle.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/KoiosAdoptionOracle.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/N2NAdoptionMain.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/N2NAdoptionOracle.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/SentryAdoptionMain.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/SentryAdoptionOracle.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/forge/SentryChainWindowClient.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/pooltool/PoolToolReporter.java
node-ops-forge/src/main/java/com/zw3rk/bean/node/pooltool/PoolToolTipEventSinkProvider.java
```

The exact moved test closure is all 16 Java tests under `node-ops-forge/src/test/java`: the six CSV
and authoritative behavior tests, the two N2N tests, the two Sentry tests, three forge-adoption
regressions, `PoolToolReporterTest`, `PoolToolTipEventSinkProviderTest`, and `ForgeOpsMainTest`.
The four deterministic Kalxas chain contract resources moved with their Sentry consumer.

The coupling is now discharged through the pure-JDK, versioned zw3rk
`node-observability-api/.../tip/` seam. `FullNodeMain` loads
`TipEventSinkProviderV1` with `ServiceLoader`; retained `TipEventSinkWiring` fans the existing
package-private `TipEvents` bus into neutral `TipEventV1` values. `node-app` has no compile or
runtime project edge to `node-ops-forge`. The Bitgong distribution owns the service descriptor and
PoolTool provider. The post-split negative check is:

```sh
rg -n 'bean\\.node\\.(relay|forkoracle|pooltool)|bean\\.node\\.forge\\.(ForgeAdoption|N2NAdoption|SentryAdoption|.*Csv|.*Summary|.*Oracle)' \
  node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java \
  node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java
```

It returns no destination-application import. Retained `ForgeAdoptionLedger` and
`ForgeAdoptionTracker` remain explicitly allowed active-node state, not external-oracle code.
Passive `forkoracle` and `bean-commons` were not widened into this package: the moved Sentry
consumer instead has a narrow, bounded pure-JDK window client for its exact external-response
fields.

### 5.3 Obsolete-root proof

`sentry-enricher/.../ValidatorMain.java` is the only `OBSOLETE` production-main row. It has no
application default, `JavaExec`, Make target, script caller, or Java caller at this base. Searches
find only historical documents and the replacement
`sentry-validator/.../DryRunValidatorMain.java`; `sentry-validator/build.gradle.kts` declares that
replacement as its supported application. Deletion remains gated by CP-OBS, so a later caller
invalidates the classification rather than being silently dropped.

## 6. Script, fixture, Make, and deployment closure

These are literal product groups; unlisted scripts are unresolved until the final PKG-06C/LEAN-05
manifest refresh and are not assigned by a broad `scripts/**` rule.

### 6.1 Bitgongjakso relay and wavefront

The LEAN-01 closure supplies these nine Fly files:

```text
cloud/relay-fly/.dockerignore
cloud/relay-fly/.gitignore
cloud/relay-fly/Dockerfile
cloud/relay-fly/README.md
cloud/relay-fly/entrypoint-leios.sh
cloud/relay-fly/entrypoint.sh
cloud/relay-fly/fly.toml
cloud/relay-fly/mem.sh
cloud/relay-fly/scale.sh
```

It also supplies these operator scripts and tests/fixtures:

```text
scripts/check-relay-proxy-proto.sh
scripts/relay-diffusion-merge.py
scripts/relay-fly-health.sh
scripts/relay-fly-telemetry.sh
scripts/relay-reach-sample.sh
scripts/relay-resource-sample.sh
scripts/relay-tip-wavefront.sh
scripts/relay-wavefront-pdf.sh
scripts/relay-wavefront-plot.R
scripts/test/fixtures/relay-fly-telemetry/aaaaaaaaaa0001.json
scripts/test/fixtures/relay-fly-telemetry/bbbbbbbbbb0002.json
scripts/test/fixtures/relay-fly-telemetry/machines.json
scripts/test/fixtures/relay-tip-wavefront/framachine0001.json
scripts/test/fixtures/relay-tip-wavefront/grumachine0003.json
scripts/test/fixtures/relay-tip-wavefront/iadmachine0002.json
scripts/test/fixtures/relay-tip-wavefront/machines.json
scripts/test/fixtures/relay-tip-wavefront/nrtmachine0007.json
scripts/test/fixtures/relay-tip-wavefront/sinmachine0006.json
scripts/test/fixtures/relay-tip-wavefront/sjcmachine0005.json
scripts/test/fixtures/relay-tip-wavefront/stopmachine004.json
scripts/test/leios-relay-topology-test.sh
scripts/test/regen-forge-pdfs-relay-overlay-test.sh
scripts/test/relay-diffusion-merge-test.sh
scripts/test/relay-fly-health-test.sh
scripts/test/relay-fly-telemetry-test.sh
scripts/test/relay-proxy-proto-test.sh
scripts/test/relay-tip-wavefront-test.sh
scripts/test/relay-wavefront-pdf-test.sh
scripts/test/relay-wavefront-plot-test.R
```

The relevant Make aliases are `relay`, `dist-relay`, `relay-fly-deploy`, `relay-fly-logs`,
`relay-fly-mem`, `relay-fly-status`, `relay-fly-health`, `relay-fork-check`,
`relay-fly-telemetry`, `relay-tip-wavefront`, `relay-wavefront-pdf`, and `relay-fly-scale`.
The accompanying documents are `lode/runbooks/light-relay-deploy.md`,
`lode/runbooks/relay-auth-keygen.md`, `lode/runbooks/relay-fly-deploy.md`, and the LEAN-01 report.

### 6.2 Bitgongjakso forge analysis, performance, and node operations

Move these external analysis/report scripts with the Bitgongjakso adoption closure; do not move
the in-process forge engine:

```text
scripts/forge-adoption-ledger.sh
scripts/forge-adoption-ops-gate.sh
scripts/forge-aggregate.R
scripts/forge-attribution-join.sh
scripts/forge-graph-watch.sh
scripts/forge-metrics.R
scripts/forge-outcomes.sh
scripts/forge-plots.R
scripts/forge-winrate.sh
scripts/install-forge-pdf-timer.sh
scripts/regen-forge-pdfs.sh
scripts/test/forge-adoption-ledger-test.sh
scripts/test/forge-adoption-ops-gate-test.sh
scripts/test/forge-attribution-join-test.sh
scripts/test/forge-authoritative-winrate.R
scripts/test/forge-outcome-attribution.R
scripts/test/forge-report-hardening.R
scripts/test/regen-forge-pdfs-relay-overlay-test.sh
scripts/test/regen-forge-pdfs-skip-oracle-test.sh
```

Operational performance closure is
`scripts/perf-cluster-harness.sh`, `scripts/perf-cluster-netem.sh`,
`scripts/perf-cluster-parity.sh`, `scripts/perf-diff.sh`,
`scripts/perf-diff-devnet.sh`, and `scripts/test/perf-diff-test.sh`.
Darwin producer operations are exactly:

```text
ops/darwin-2/README.md
ops/darwin-2/bean-node.sh
ops/darwin-2/bean-supervise.sh
ops/darwin-2/com.bean.producer-supervisor.plist
ops/darwin-2/deploy.sh
ops/darwin-2/leios-supervisor.sh
scripts/test/darwin-bean-node-launcher-test.sh
```

`db/dev2bean-run.sh` is a Bitgongjakso integration root. zw3rk retains the core node runner behavior,
but `scripts/run-node.sh`, `scripts/fetch-network-config.sh`, and `scripts/fetch-snapshot.sh` require
a LEAN-05 per-command split: the reusable node launch contract stays with zw3rk while host setup,
deployment, and monitoring wrappers move to Bitgongjakso. No whole `scripts/` disposition is made.

### 6.3 Kalxas index, sentry, Worker, and data operations

The index profiler is exactly
`scripts/bean-index-leios-profile.sh` plus
`scripts/test/bean-index-leios-profile-test.sh` and Gradle
`:bean-index:leiosIndexProfile`. There is intentionally **no Make target** for it at this base.

Principal index operations are the literal scripts
`bean-index-backend-profile.sh`, `bean-index-preview-smoke.sh`,
`bean-index-query-profile-compare.sh`, `bean-index-query-profile.R`,
`bean-index-query-profile.sh`, `cip26-cnt-reload.sh`, `cnt-dex-full-index-audit.sh`,
`cnt-dex-gate-preflight.sh`, `cnt-label-audit.sh`, `cntdex-rocksdb-vs-lsm-diff.sh`,
`deploy-index.sh`, `dex-cnt-operational-evidence.sh`, `dex-pair-label-audit.sh`,
`dex-pool-differential.sh`, `koios-parity-bean-index-live.sh`, `koios-parity-live.sh`,
`make-dist-index.sh`, and `public-dex-cnt-recheck.sh`, all under `scripts/`; each keeps its
same-basename or explicitly referenced test under `scripts/test/`.

Principal sentry operations are:

```text
scripts/sentry-api-cf-deploy.sh
scripts/sentry-api-cf-smoke.sh
scripts/sentry-api-performance-guard.sh
scripts/sentry-backup-lib.sh
scripts/sentry-backup-restore.sh
scripts/sentry-backup-ship.sh
scripts/sentry-deploy-verified-body.sh
scripts/sentry-public-summary-refresh.sh
scripts/test/bean-sentry-module-test.sh
scripts/test/bean-sentry-package-test.sh
scripts/test/sentry-api-cf-deploy-test.sh
scripts/test/sentry-api-performance-guard-test.sh
scripts/test/sentry-backup-test.sh
scripts/test/sentry-public-summary-refresh-test.sh
```

The exact sentry image/Nix files are `nix/bean-sentry-image.nix`,
`nix/bean-sentry-module.nix`, and `nix/bean-sentry.nix`.

## 7. Literal global/root surfaces

No row below authorizes a broad `config/**`, `cloud/**`, `lode/**`, or root-directory move.

| Literal path | Target/disposition | Completion |
|---|---|---|
| `.gitignore`; `.tech-debt-baseline`; `AGENTS.md`; `CLAUDE.md`; `README.md`; `USAGE.md` | `REPLACE_PER_DESTINATION` | destination-specific policy/docs at PKG-18, finalized by PKG-19B |
| `Makefile`; `build.gradle.kts`; `settings.gradle.kts`; `gradle.properties`; `flake.nix`; `flake.lock` | `REPLACE_PER_DESTINATION` | minimal destination build/launch roots; CP-ROOT before PKG-20B |
| `LICENSE`; `NOTICE` | each repository retains the legally required copy | legal/provenance review before either real cut |
| `presentation_expose.zip`; `presentation_expose-reports.zip` | `EXCLUDE_FROM_PRODUCT` | omit from runtime distributions; preserve only if evidence/archive policy requires |
| `.github/workflows/ci.yml` | `REPLACE_PER_DESTINATION` | PKG-19B lands three least-privilege immutable-artifact workflows before PKG-20B |
| `.github/workflows/bean-sentry-release.yml` | Kalxas | destination workflow proven in PKG-19B before PKG-20K |
| `config/architecture/module-layers.tsv` | shared development input, separately copied/generated | final PKG-06/06B/07 refresh before both rehearsals |
| `config/architecture/kalxas-extraction.paths` | shared Kalxas manifest input, not product distribution | PKG-06F1 and final PKG-06 refresh before PKG-20K |
| `scripts/check-kalxas-extraction-manifest.sh` | shared development checker, not product distribution | PKG-06F1; negative selection test green |
| `scripts/test/kalxas-extraction-manifest-test.sh` | shared development checker test, not product distribution | PKG-06F1; green in clean checkout |
| `config/license-header.txt` | `REPLACE_PER_DESTINATION` | retain the source-header check in each tree that carries the covered Java |

The six Kalxas sentry examples are:

```text
config/sentry-coordinator.properties.example
config/sentry-dryrun.properties.example
config/sentry-enricher.properties.example
config/sentry-forktracker.properties.example
config/sentry-ingest.properties.example
config/sentry.properties.example
```

The six Kalxas ClickHouse/data files are:

```text
config/sentry-clickhouse/cnt-dex-verify.sh
config/sentry-clickhouse/load.sh
config/sentry-clickhouse/pool-dim-refresh.sh
config/sentry-clickhouse/pool-dim.mjs
config/sentry-clickhouse/queries.sql
config/sentry-clickhouse/schema.sql
```

Documents move by subject only. The minimum shared decision/provenance set is
`lode/decisions/0040-three-owner-repository-boundary.md`,
`lode/plan/2026-07-18-repository-boundaries-and-lean-execution.md`,
`lode/reports/2026-07-23-three-owner-split-scope-and-execution.md`, this report, and the per-package
provenance map. Product runbooks named above accompany their product; historical reports remain
preserved according to the final provenance/archive decision rather than being copied under a
blanket `lode/**` rule.

## 8. Reconciliation and hard gates

### 8.1 Build-root reconciliation

- The eleven `application` defaults are exactly: `node-app:Main`, `bean-index:BeanIndexMain`,
  `bean-wallet:App`, `from-genesis-indexer:FromGenesisLiveMain`, `tx-fuzzer:FuzzerMain`,
  `sentry-agent:SentryMain`, `sentry-ingest:IngestMain`, `sentry-enricher:EnricherMain`,
  `sentry-forktracker:ForkTrackerMain`, `sentry-coordinator:CoordinatorMain`, and
  `sentry-validator:DryRunValidatorMain`.
- Every one of the 64 `JavaExec` tasks appears in `gradle_tasks`. `benchmark:jmh` and
  `sentry-ingest:pendingOrderEvidence` are explicit rows because neither is a production-main root.
- All 71 production mains appear exactly once: 16 index, 4 wallet, 4 benchmark, 1 conditional
  from-genesis, 38 node-app, 7 sentry, and 1 fuzzer.
- `WalletCliMain flood` is a subcommand closure. It does not increase the main count.
- PKG-09 explains the only older-census drift: index 15 to 16, benchmark 5 to 4, total unchanged.

### 8.2 Required stop conditions

LEAN-05 implementation must stop rather than widen if any of these is false:

1. every executable/task/default has exactly one role, target owner, distribution, and execution
   contract;
2. every imported helper and consumed test/resource/fixture/script/Make alias is either assigned
   literally or remains behind an explicit conditional;
3. zw3rk production has no compile/runtime dependency on a moved Bitgongjakso application;
4. a Bitgongjakso main that needs node behavior consumes only a released zw3rk seam;
5. active fork choice, `ForgeAdoptionLedger`, and `ForgeAdoptionTracker` remain zw3rk;
6. passive forkoracle and external N2N/Sentry adoption/reporting remain outside zw3rk;
7. no operator executable is implicitly retained merely because it currently lives in `node-app`;
8. no root is called obsolete without CP-OBS caller/task/script/reference evidence;
9. destination distributions launch from clean disposable trees; and
10. no live node, service, Worker, database, DNS, remote, or deployment is used by characterization.

### 8.3 Conditional packages and deadlines

| Condition | Packages | Deadline |
|---|---|---|
| relay/follow and node-tool separation | `LEAN-01`, `LEAN-05` | before `PKG-16D` starts |
| supported N2C facade and wallet migration | `PKG-13A`, `PKG-13B` | before `PKG-16D` starts |
| operational/core benchmark split | `LEAN-05` | before `PKG-16D` starts |
| Kalxas from-genesis decision/seam | `PKG-10A`, `PKG-10B` | before `PKG-20K` starts |
| root build/Nix/launch replacements | `PKG-16D`, `PKG-18` | before either `PKG-20` rehearsal |
| durable three-repository workflows | `PKG-19B` | before either `PKG-20` rehearsal |
| Bitgongjakso organization/remote/owners | `D-12`, `PKG-21B` | before the real Bitgongjakso cut |

## 9. Verification contract

This report is complete when the following read-only checks are green at the literal base:

```sh
# table shape and enums
awk -F '\t' '<extract the tsv fence; require NF == 14>'

# exact main census and build roots
<section-2 sorted main command>
rg -n 'mainClass\.set|mainClass =' --glob 'build.gradle.kts'
rg -n 'tasks\.register<JavaExec>' --glob 'build.gradle.kts'

# obsolete and forbidden-edge evidence
rg -n 'ValidatorMain' --glob '!lode/reports/2026-07-23-lean-05-executable-root-inventory-f03933026.md'
rg -n 'bean\.node\.(relay|forkoracle|pooltool)|bean\.node\.forge\.(ForgeAdoption|N2NAdoption|SentryAdoption|.*Csv|.*Summary|.*Oracle)' \
  node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java \
  node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java

# documentation and patch integrity
bash scripts/lode-check.sh
git diff --check
```

The forbidden-edge command exposed the `PoolToolReporter` coupling at the inventory base. Its
2026-07-26 acceptance result after extraction is empty. The implementation and verification record
is [the LEAN-05 forge/PoolTool report](2026-07-26-lean-05-forge-pooltool-e5ad10f9b.md).

`scripts/lode-index.sh --check` is intentionally not an allowlisted acceptance check for this isolated
report lease: adding a report makes the generated report index stale, while the lease explicitly
forbids editing generated indexes. The coordinator should regenerate/check indexes once the report
train is integrated; content, frontmatter, links, anchors, ADR numbering, and patch whitespace are
fully checkable here without widening the lease.

| Surface | Count |
|---|---:|
| Gradle projects | 29 |
| production Java mains | 71 |
| `node-app` production mains | 38 |
| `bean-index` production mains | 16 |
| `benchmark` production mains | 4 |
| all other production mains | 13 |
| `application` defaults | 11 |
| `JavaExec` tasks | 64 |
| task-only JVM roots | 2 |
| documented Make targets | 140 |
| Make targets invoking scripts | 62 |
| concrete script paths referenced by Make | 95 |
| tracked `scripts/` files / shell files / shebang files / executable-mode files | 184 / 146 / 158 / 133 |
