---
type: Report
title: "Repository-boundary reproducible baseline at 3a522d9ac"
date: 2026-07-23
---

# Repository-boundary reproducible baseline at `3a522d9ac`

## 1. Baseline identity and method

This is the PKG-00B characterization dossier. It records current facts at the immutable source
commit:

    3a522d9ac3bd48fb4f219fa4cbabf1800b32746d

The coordinator-supplied current `master` at issue was:

    3cd9d64e9432411b9fe372d01f13d1d61cc202b4

The only tracked delta between those commits is the coordinator-owned lease ledger:

    git diff --name-status \
      3a522d9ac3bd48fb4f219fa4cbabf1800b32746d..\
      3cd9d64e9432411b9fe372d01f13d1d61cc202b4
    M lode/handoff/2026-07-23-repository-boundary-coordination.md

The base commit existed, the package worktree started clean, and `make` printed 140 documented
targets. No source, build, configuration, index, service, remote, credential, or live system was
changed. Generated Gradle output and API Worker `node_modules` were ignored local test products.

All counts below come from tracked files at the base. “Distinct import” means a distinct normalized
Java import target after removing `import`, optional `static`, and the final semicolon. It is a
current coupling census, not a supported-API declaration.

## 2. Gradle project and edge graph

### 2.1 Authoritative settings set

This command and the Nix/Gradle project model both returned exactly 29 projects:

    sed -n '/^include(/,/^)/p' settings.gradle.kts \
      | grep -oE '"[a-z0-9-]+"' | tr -d '"' | sort -u
    nix develop --accept-flake-config -c \
      gradle projects --offline --console=plain --no-daemon

The settings projects are:

1. `bean-commons`
2. `bean-index`
3. `bean-wallet`
4. `benchmark`
5. `cbor`
6. `consensus`
7. `crypto`
8. `crypto-ffi-sodium`
9. `from-genesis-indexer`
10. `ledger-api`
11. `ledger-byron`
12. `ledger-conway`
13. `ledger-dijkstra`
14. `network-mux`
15. `network-protocols`
16. `node-app`
17. `plutus-uplc`
18. `sentry-agent`
19. `sentry-coordinator`
20. `sentry-enricher`
21. `sentry-event`
22. `sentry-forktracker`
23. `sentry-ingest`
24. `sentry-protocol`
25. `sentry-spool`
26. `sentry-validator`
27. `storage`
28. `testkit`
29. `tx-fuzzer`

The Gradle command ran with OpenJDK 25.0.3 and Gradle 9.4.1 and completed successfully.

### 2.2 Direct main project edges

These are the exact declared direct `api` and `implementation` project edges. There are no declared
main `compileOnly` or `runtimeOnly` project edges.

| Depender | Direct main project dependencies |
|---|---|
| `bean-index` | `cbor`, `consensus`, `crypto`, `ledger-byron`, `ledger-conway`, `network-protocols`, `plutus-uplc`, `storage` |
| `bean-wallet` | `cbor`, `crypto`, `crypto-ffi-sodium`, `ledger-conway`, `network-protocols` |
| `benchmark` | `bean-index`, `cbor`, `crypto`, `ledger-conway`, `network-protocols`, `node-app`, `storage` |
| `consensus` | `crypto`, `crypto-ffi-sodium`, `ledger-conway`, `network-protocols`, `storage` |
| `crypto-ffi-sodium` | `crypto` |
| `from-genesis-indexer` | `bean-index`, `node-app`, `storage` |
| `ledger-byron` | `cbor`, `crypto` |
| `ledger-conway` | `cbor` (`api`), `crypto`, `network-protocols`, `plutus-uplc` |
| `ledger-dijkstra` | `cbor` (`api`), `ledger-conway` (`api`), `crypto`, `plutus-uplc` |
| `network-mux` | `cbor` (`api`) |
| `network-protocols` | `cbor` (`api`), `network-mux` (`api`), `crypto` |
| `node-app` | `bean-commons`, `consensus`, `crypto`, `crypto-ffi-sodium`, `ledger-byron`, `ledger-conway`, `ledger-dijkstra`, `network-protocols`, `plutus-uplc`, `storage` |
| `plutus-uplc` | `cbor`, `crypto`, `crypto-ffi-sodium` |
| `sentry-agent` | `sentry-protocol` |
| `sentry-coordinator` | `sentry-event` |
| `sentry-enricher` | `ledger-conway`, `network-protocols`, `sentry-event` |
| `sentry-event` | `cbor` (`api`) |
| `sentry-forktracker` | `sentry-event` |
| `sentry-ingest` | `bean-index`, `ledger-conway`, `sentry-event` |
| `sentry-protocol` | `network-protocols` (`api`), `sentry-event` (`api`), `sentry-spool` (`api`), `crypto` |
| `sentry-validator` | `cbor`, `crypto`, `ledger-conway`, `network-protocols`, `sentry-enricher`, `sentry-event`, `sentry-forktracker`, `storage` |
| `testkit` | `cbor` |
| `tx-fuzzer` | `cbor`, `crypto`, `ledger-conway`, `network-protocols` |

Reproduction:

    rg -n 'project\(' --glob 'build.gradle.kts' --glob '!**/build/**'

and, to limit the main table to direct production configurations:

    for f in $(git ls-files '*build.gradle.kts'); do
      p=${f%/build.gradle.kts}
      perl -ne 'if (/^\s*(api|implementation|compileOnly|runtimeOnly)\(project\(\":([^\"]+)\"\)/) {
        print "$ARGV\t$1\t$2\n"
      }' "$f"
    done

### 2.3 Relevant test-only project edges

| Depender | Configuration | Dependency |
|---|---|---|
| `bean-index` | `testImplementation` | `testkit` |
| `consensus` | `testImplementation` | `testkit` |
| `from-genesis-indexer` | `testImplementation` | `testkit` |
| `ledger-conway` | `testImplementation` | `testkit` |
| `ledger-dijkstra` | `testImplementation` | `testkit` |
| `network-protocols` | `testImplementation` | `testkit` |
| `node-app` | `testImplementation` | `plutus-uplc` |
| `plutus-uplc` | `testImplementation` | `testkit` |
| `sentry-coordinator` | `testImplementation` | `sentry-protocol` |
| `sentry-protocol` | `testImplementation` | `testkit` |
| `storage` | `testImplementation` | `testkit` |
| `tx-fuzzer` | `testImplementation` | `testkit` |
| `tx-fuzzer` | `integrationTestImplementation` | `node-app` |

These declared edges are reported separately because the current direction checker intentionally
parses only `api` and `implementation`. PKG-01/PKG-07C must inspect resolved configurations before
deciding whether a declared test edge is unused.

### 2.4 Current architecture checker

    bash scripts/check-dependency-direction.sh
    ✓ dependency direction: all runtime edges flow downward; ledger-conway is native-free

Exit status was 0. The success message is narrower than it sounds. Its hand-written `RANK` table
contains only these 19 projects:

`bean-commons`, `bean-index`, `bean-wallet`, `benchmark`, `cbor`, `consensus`, `crypto`,
`crypto-ffi-sodium`, `ledger-api`, `ledger-byron`, `ledger-conway`, `ledger-dijkstra`,
`network-mux`, `network-protocols`, `node-app`, `plutus-uplc`, `storage`, `testkit`, and
`tx-fuzzer`.

It omits exactly ten settings projects:

`from-genesis-indexer`, `sentry-agent`, `sentry-coordinator`, `sentry-enricher`, `sentry-event`,
`sentry-forktracker`, `sentry-ingest`, `sentry-protocol`, `sentry-spool`, and
`sentry-validator`.

The checker also does not report resolved transitive, test, annotation-processor, service-loader,
native, or distribution closure. Its green result is therefore a baseline fact, not proof that all
29 projects obey the accepted D-10 table.

## 3. Production source sizes

The tracked production Java inventory is 1,238 files and 271,758 lines:

    git ls-files '*/src/main/java/**/*.java' | wc -l
    git ls-files '*/src/main/java/**/*.java' | xargs wc -l | tail -1

| Project | Files | Lines |
|---|---:|---:|
| `bean-commons` | 5 | 1,215 |
| `bean-index` | 304 | 62,743 |
| `bean-wallet` | 70 | 14,923 |
| `benchmark` | 17 | 3,114 |
| `cbor` | 7 | 1,651 |
| `consensus` | 45 | 8,081 |
| `crypto` | 14 | 1,547 |
| `crypto-ffi-sodium` | 8 | 2,330 |
| `from-genesis-indexer` | 1 | 189 |
| `ledger-api` | 1 | 108 |
| `ledger-byron` | 8 | 1,287 |
| `ledger-conway` | 91 | 28,807 |
| `ledger-dijkstra` | 12 | 2,340 |
| `network-mux` | 9 | 1,907 |
| `network-protocols` | 128 | 17,967 |
| `node-app` | 354 | 89,240 |
| `plutus-uplc` | 21 | 8,921 |
| `sentry-agent` | 8 | 1,765 |
| `sentry-coordinator` | 7 | 752 |
| `sentry-enricher` | 12 | 1,784 |
| `sentry-event` | 13 | 1,800 |
| `sentry-forktracker` | 5 | 1,330 |
| `sentry-ingest` | 14 | 1,810 |
| `sentry-protocol` | 35 | 4,186 |
| `sentry-spool` | 2 | 380 |
| `sentry-validator` | 10 | 1,860 |
| `storage` | 30 | 8,142 |
| `testkit` | 2 | 266 |
| `tx-fuzzer` | 5 | 1,313 |

### 3.1 `node-app` package sizes

| Package under `com.zw3rk.bean.node` | Files | Lines |
|---|---:|---:|
| package root | 99 | 31,100 |
| `bench` | 6 | 1,526 |
| `checkpoint` | 6 | 1,497 |
| `follow` | 5 | 1,101 |
| `forge` | 24 | 5,946 |
| `forkoracle` | 10 | 984 |
| `genesis` | 3 | 614 |
| `leios` | 16 | 4,251 |
| `localclient` | 24 | 6,190 |
| `mithril` | 35 | 6,438 |
| `p2p` | 9 | 1,829 |
| `perf` | 8 | 868 |
| `pooltool` | 1 | 287 |
| `relay` | 53 | 13,557 |
| `replay` | 35 | 8,908 |
| `sync` | 20 | 4,144 |

The package rows sum to the project total. In particular, the previously reported relay measurement
reproduces exactly: 53 production classes and 13,557 lines.

### 3.2 `bean-index` package sizes

The analogous top-level split is: root 71/22,942; `analytics` 1/185; `anchor` 15/2,295;
`backend` 11/2,260; `backfill` 10/1,283; `cnt` 27/3,376; `defi` 7/726; `dex` 60/12,046;
`http` 38/9,523; `ingest` 12/1,754; `leios` 22/3,135; `node` 4/365; `pool` 2/117;
`projection` 11/576; `rollback` 5/968; `utxorpc` 6/844; and `validation` 2/348.
Those rows sum to 304 files and 62,743 lines.

## 4. Owner-boundary import census

### 4.1 Kalxas ordinary and conditional surfaces

The ordinary Kalxas JVM set is `bean-index` plus the nine `sentry-*` projects. It contains 410
production Java files. Its distinct imports from current zw3rk package families are:

| zw3rk family | Distinct imported types |
|---|---:|
| `cbor` | 2 |
| `consensus` | 3 |
| `crypto` | 2 |
| `ledger` | 69 |
| `network` | 56 |
| `storage` | 10 |
| **Total** | **142** |

This independently reproduces, rather than copies, the earlier 142 count. There is no mismatch at
this base.

The conditional `from-genesis-indexer` adds one production file and directly imports 13 Bean types:
three Kalxas index types plus ten zw3rk types. The zw3rk types are six unpublished `node-app` types
(`NativeCrypto`, `DalekBatchVerifier`, `MultiEraReplay`, `ChainStore`, `FromGenesisSync`, and
`PeerDiscovery`) and four storage types (`ImmutableDb`, `Pruner`, `RetentionPolicy`, and
`SealPolicy`). Because ordinary Kalxas already imports `storage.ImmutableDb`, adding the conditional
project contributes ten direct imports but only nine new distinct zw3rk imports. The union is therefore
151, not 152.

Reproduction:

    roots=(bean-index sentry-event sentry-spool sentry-protocol sentry-agent \
      sentry-ingest sentry-enricher sentry-forktracker sentry-coordinator sentry-validator)
    files=()
    for r in "${roots[@]}"; do
      while IFS= read -r f; do files+=("$f"); done \
        < <(git ls-files "$r/src/main/java/**/*.java")
    done
    awk '/^import (static )?com\.zw3rk\.bean\./ {
      s=$0; sub(/^import static /,"",s); sub(/^import /,"",s); sub(/;$/,"",s); print s
    }' "${files[@]}" | sort -u

Filter the normalized result to
`com.zw3rk.bean.(cbor|consensus|crypto|ledger|network|storage|plutus).*` and group on the
fifth dot-separated field. Scan `from-genesis-indexer/src/main/java` separately, excluding
`com.zw3rk.bean.index.*`, then union the two sorted sets.

### 4.2 Bitgongjakso current import pressure

The three whole projects already assigned to Bitgongjakso (`bean-commons`, `bean-wallet`, and
`tx-fuzzer`) contain 80 production files. Together they import 25 distinct zw3rk core types:
3 CBOR, 3 crypto, 3 ledger, and 16 network types. `bean-wallet` imports all 25; `tx-fuzzer`
imports a 12-type subset; `bean-commons` imports none.

There is not yet an accepted D-01B machine-resolved mixed-source manifest, so an “exact final
Bitgongjakso import count” would overstate the evidence. A reproducible provisional scan of only the
explicit ADR-0040 roots—those 80 files, all `relay/**`, all `forkoracle/**`, the 16 named external
adoption/report classes, the 14 named operator mains, `pooltool/**`, and `benchmark/perf/**`—contains
181 files/39,034 lines. It imports 85 distinct stable zw3rk family types (3 CBOR, 5 consensus,
3 crypto, 20 ledger, 50 network, 4 storage) plus 27 distinct current `node-app` types not defined by
that provisional moved set. Those 27 are the follow/checkpoint/fork/Leios/performance seams that
PKG-06C, LEAN-01, and LEAN-05 must resolve. This is a lower-bound coupling census, not a final
extraction closure.

The relay package alone imports 51 stable zw3rk-family types and 18 non-relay `node-app` types. Its
size and coupling confirm why ADR-0040 forbids moving the package before a supported follow/diffusion
boundary exists.

### 4.3 zw3rk reverse imports

The 13 whole zw3rk core/library projects (`cbor`, crypto projects, network projects, ledger projects,
`consensus`, `storage`, `plutus-uplc`, and `testkit`) have zero production imports from
`bean-commons`, wallet, index, sentry, or fuzzer packages.

The two mixed containers have current reverse imports:

- `node-app` imports one Bitgongjakso-bound type, `bean.commons.json.BoundedJson`, only from the
  passive `SentryChainClient` closure;
- `benchmark` imports seven Kalxas index types, all from the Kalxas-bound
  `LeiosIndexProfileMain`.

Under ADR-0040's path dispositions neither reverse import belongs to the final retained zw3rk product.
That conclusion remains provisional until the checked manifests prove it.

## 5. Executable, application, and distribution roots

The reproducible main scan is:

    git ls-files '*/src/main/java/**/*.java' \
      | xargs rg -l 'static\s+void\s+main\s*\(' | sort

It finds 71 production main-bearing files.

### 5.1 `node-app`: 38 mains

`FollowStallProbeMain`, `FullNodeMain`, `LedgerCheckpointRealDbSoak`, `Main`, `SnapshotMain`,
`UtxoHealthMain`; `bench/{CorpusExportMain,ReplayBenchmarkMain}`;
`forge/{ForgeAdoptionAuthoritativeMain,ForgeServeMain,N2NAdoptionMain,SentryAdoptionMain}`;
`leios/{BlockCaptureMain,LeiosFollowMain,LeiosKeyGenMain,VoteMissReport}`;
`localclient/{LocalNodeMain,StakingQueryCaptureMain}`;
`relay/{NetworkForkMain,RelayAuthKeygen,RelayFleetHealthMain,RelayFreshnessSpikeMain,RelayMain,
RelayProbeMain,TipWavefrontMain}`;
`replay/{DecodeBench,EtaContinueMain,EtaRefoldMain,EtaScheduleProbeMain,GenesisRatifyCompareMain,
GenesisReplayMain,GenesisStakingReplayMain,V2CtxRcaMain,WitnessBench}`; and
`sync/{FromGenesisSyncMain,GenesisSyncProbe,PeerDiscoveryMain,TurboChunkSyncMain}`.

### 5.2 `bean-index`: 15 mains

`BeanIndexMain`, `Cip25BackfillMain`, `CntDexExportMain`, `OracleSoakMain`,
`anchor/AnchorRetryMain`;
`dex/{GeniusYieldOrderBookAuditMain,MuesliSwapAmmOneSideDepositAuditMain,
MuesliSwapOrderBookAuditMain,SplashSpectrumConsumedOrderAuditMain,SundaeSwapV3OrderAuditMain,
SundaeSwapV3PoolAuditMain,SundaeSwapV3PoolSpendAuditMain,WingRidersV2ImmutableDbProbeMain}`;
and `rollback/{PreviewLsmRollbackDriverMain,SyntheticRollbackFixtureMain}`.

### 5.3 Other JVM mains

- `bean-wallet` (4): `App`, `WalletCliMain`, `PoolRegMain`, `RejectDifferentialMain`.
- `benchmark` (5): zw3rk `MempoolContentionMain`, `MempoolScalabilityMain`; Kalxas
  `LeiosIndexProfileMain`; Bitgongjakso `BeanPerfMain`, `ClusterDiffusionMain`.
- `from-genesis-indexer` (1): `FromGenesisLiveMain`.
- `tx-fuzzer` (1): `FuzzerMain`.
- Sentry (7): `SentryMain`, `IngestMain`, `EnricherMain`, enricher `ValidatorMain`,
  `ForkTrackerMain`, `CoordinatorMain`, and `DryRunValidatorMain`.

Eleven projects apply Gradle's `application` plugin and therefore own an `installDist` root:
`node-app`, `bean-index`, `bean-wallet`, `from-genesis-indexer`, `tx-fuzzer`, `sentry-agent`,
`sentry-ingest`, `sentry-enricher`, `sentry-forktracker`, `sentry-coordinator`, and
`sentry-validator`. Their default mains are respectively `Main`, `BeanIndexMain`, `App`,
`FromGenesisLiveMain`, `FuzzerMain`, `SentryMain`, `IngestMain`, `EnricherMain`,
`ForkTrackerMain`, `CoordinatorMain`, and `DryRunValidatorMain`.

There are also 64 declared `JavaExec` task roots. By project:

- `bean-index`: `indexServe`, `cntDexExport`, `cip25Backfill`, three Sundae audits, two Muesli
  audits, `geniusYieldOrderBookAudit`, `splashSpectrumConsumedOrderAudit`, `indexSoak`,
  `rollbackDriver`, `rollbackFixture`;
- `bean-wallet`: `walletCli`, `cli`, `poolReregister`, `walletGui`, `rejectDiff`;
- `benchmark`: `jmh`, `perfAnalyse`, `perfCluster`, `mempoolScalabilityProfile`,
  `mempoolContentionProfile`, `leiosIndexProfile`;
- `from-genesis-indexer`: `foldDuringSync`;
- `node-app`: `forgeServe`, three adoption tasks, `localNode`, `utxoHealth`,
  `ledgerCheckpointRealDbSoak`, `fullNode`, `relay`, `relayAuthKeygen`, `downloadSnapshot`,
  `followStallProbe`, `captureStakingQueries`, `blockCapture`, `leiosFollow`, `leiosKeyGen`,
  `voteMisses`, `corpusExport`, `replayBench`, `genesisReplay`, `genesisRatify`, three Eta tasks,
  `genesisRatifyCompare`, `v2CtxRca`, `decodeBench`, `fromGenesisSync`, `turboSync`,
  `discoverPeers`, `genesisSyncProbe`, `relayProbe`, `relayFreshnessSpike`, `relayFleetHealth`,
  `networkFork`, `relayTipWavefront`, `witnessBench`;
- `sentry-ingest`: `pendingOrderEvidence`, whose main is intentionally in `src/test` and whose
  classpath is `sourceSets["test"].runtimeClasspath`;
- `tx-fuzzer`: `fuzz`.

The two Cloudflare Worker application roots are both `src/worker.ts`, selected by their respective
`wrangler.toml`: `cloud/coordinator-cf` (`bean-sentry-coordinator`) and
`cloud/sentry-api-cf` (`bean-sentry-api`).

## 6. Root scripts, workflows, cloud, operations, and configuration

`git ls-files` reports 8,241 tracked paths. The current root is a mixed product root and must be
replaced per destination, not copied wholesale. Its tracked root files are:

`.gitignore`, `.tech-debt-baseline`, `AGENTS.md`, `CLAUDE.md`, `LICENSE`, `Makefile`, `NOTICE`,
`README.md`, `USAGE.md`, `build.gradle.kts`, `flake.lock`, `flake.nix`, `gradle.properties`,
`settings.gradle.kts`, and two generated presentation ZIP archives.

Important measured root surfaces:

| Surface | Current tracked extent |
|---|---:|
| `Makefile` | 722 lines / 140 documented targets |
| `scripts/**` | 174 files |
| tracked shell scripts | 143 files / 33,521 lines |
| workflows | `.github/workflows/ci.yml`, `.github/workflows/bean-sentry-release.yml` |
| `cloud/cf-terraform` | 4 files |
| `cloud/coordinator-cf` | 19 files |
| `cloud/relay-fly` | 9 files |
| `cloud/sentry-api-cf` | 70 files |
| `cloud/sentry-fly` | 8 files |
| `ops/darwin-2` | 6 files |
| `config/sentry-clickhouse` | 6 files |

`config/` additionally contains the D-10 `config/architecture/module-layers.tsv`, the license header,
and six sentry examples (`sentry`, ingest, enricher, forktracker, coordinator, dry-run). Sentry Nix
roots are `nix/bean-sentry.nix`, `nix/bean-sentry-image.nix`, and
`nix/bean-sentry-module.nix`. `db/dev2bean-run.sh`, `cloud/relay-fly`, and `ops/darwin-2` are
Bitgongjakso-bound roots; coordinator/API/sentry Fly, ClickHouse, and Cloudflare Terraform are
Kalxas-bound roots.

The source cut must construct owner-local settings/build conventions, Nix/flake, Make dispatch,
workflow, ignore, documentation, license/notice, locks, and dependency verification. It must not copy
the current mixed Makefile, settings, CI, flake, script directory, `config/**`, `.github/**`, or
`lode/**` wholesale. It must exclude ignored databases, caches, build output, distributions, wallets,
keys, snapshots, raw captures, Terraform state, and credentials.

## 7. Runtime HTTP consumers

Current hard cross-owner HTTP consumers are:

- Bitgongjakso wallet `IndexBackfillClient` -> Kalxas Bean Index
  `GET /matches/{address}`;
- Bitgongjakso wallet `HandleClient` -> Kalxas Bean Index
  `GET /handle/{url-encoded-name}`;
- Bitgongjakso passive `SentryChainClient`, `NetworkForkMain`, and `SentryAdoptionOracle` ->
  Kalxas `GET /v1/chain?network=<encoded>&minutes=<1..360>`.

The `/v1/chain` path is diagnostic/adoption evidence, not active zw3rk consensus. zw3rk retains active
fork choice and adoption correctness. These runtime consumers explain `node-app -> bean-commons`
today and are mandatory offline provider/consumer contracts before the relevant source cuts.

## 8. Offline Worker commands

Command discovery:

    rg -n 'coordinator-cf-test|sentry-api-cf-test|node --test' \
      Makefile cloud/coordinator-cf cloud/sentry-api-cf

Both Workers declare:

    node --test --experimental-transform-types test/*.test.ts

The coordinator Worker has no npm runtime dependencies. This exact test command, executed inside the
repository Nix environment, passed 30/30 with zero failures:

    nix develop --accept-flake-config -c sh -c \
      'cd cloud/coordinator-cf && \
       node --test --experimental-transform-types test/*.test.ts'

The API Worker has a committed lockfile and runtime npm dependencies. Running its test command before
installing the lockfile failed 9 files with `ERR_MODULE_NOT_FOUND:
@modelcontextprotocol/sdk`; 236 tests passed, but the process correctly exited 1. This is malformed/
negative command evidence, not a product regression. The complete deterministic command is:

    nix develop --accept-flake-config -c sh -c \
      'cd cloud/sentry-api-cf && \
       npm ci --ignore-scripts --no-audit --no-fund && \
       node --test --experimental-transform-types test/*.test.ts'

It installed 180 lockfile packages and passed: 371 tests, 347 pass, 0 fail, 24 skipped. The skipped
entries are the suite's explicit Koios “unservable/out-of-scope” cases, not missing secrets.

Neither passing suite needed a Cloudflare credential, Wrangler login, live Worker, ClickHouse, R2,
Fly, or other live state. `npm ci` needs package retrieval on a cold cache; test execution itself is
offline. A first attempt to enter the dedicated `.#coordinator-cf` shell spent more than two minutes
materializing its cold Nix closure and was interrupted before tests started. The observed green tests
used Node 24.18.0 available inside the root repository Nix environment; this does not substitute for
future CI proof using the fully materialized pinned Worker shell.

## 9. Documentation and text gates

At the clean base:

    nix develop --accept-flake-config -c make docs-check

passed with:

    ✓ lode docs: links and anchors resolve, ADRs numbered, OKF-conformant
    ✓ lode index fresh: README global index + 70 per-directory index.md

This reproduces the repaired state after `1e4620010`; the former two missing historical documents and
one OKF-frontmatter failure are not current baseline failures.

The package report itself is the sole allowlisted tracked change. The coordinator owns the generated
index refresh, so this branch deliberately does not edit any `index.md` or the global lode index.

## 10. Current facts versus decisions

Facts established here:

- settings and Gradle agree on 29 projects;
- the existing checker passes while inspecting only 19;
- all declared direct main and relevant test project edges are enumerated above;
- ordinary Kalxas imports exactly 142 distinct zw3rk production types; conditional from-genesis raises
  the distinct union to 151 and leaks six `node-app` types;
- the 38/15 node/index main counts, 53/13,557 relay size, project/package sizes, application/default/
  JavaExec/Worker roots, and mixed root surfaces reproduce;
- the two Worker suites run without secrets or live state when the API lockfile is installed;
- the documentation baseline is green.

Interpretation retained from ADR-0040:

- zw3rk core artifacts must point downward to both consumers;
- Kalxas and Bitgongjakso source do not become supported merely because current Java types are public;
- root material is selected or regenerated by owner;
- final mixed-source counts remain provisional until checked manifests resolve every path.

This report makes no D-01B, D-02B, D-04B, D-06, D-07, or D-12 decision and authorizes no source cut,
publication, remote, or deployment.
