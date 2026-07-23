---
type: Report
title: "Rule 7 tech-debt sweep 73 - evidence and blocked baseline"
date: 2026-07-23
---

# Rule 7 tech-debt sweep 73 - evidence and blocked baseline

## Verdict

The audit is complete, but resetting `.tech-debt-baseline` is **not justified**.
The baseline remains `3320`. Two unresolved governance gates would make a reset
dishonest:

1. `nix develop --accept-flake-config -c make lint` stops at
   `nixpkgs-fmt --check flake.nix`. The failure predates this sweep: the byte-identical
   `flake.nix` at frozen parent `8ef0b4db79f8f826f53135971aee86961cd178ff`
   also reports `1 / 1 would have been reformatted`.
2. Commit `bad3db639b377065c3a58a5eb7688626ad50b145`
   (`bean-index: fix AnchorRetryJob failed-set query (HAVING, not outer WHERE on argMax)`)
   fixed a production ClickHouse 24.3 failure without a regression assertion that
   distinguishes the rejected outer-`WHERE` form from the accepted `HAVING` form.
   `ClickHouseFailedAnchorSourceTest` only checks that `argMax` and the two verdict
   strings occur, so it passes both SQL shapes.

This sweep changes documentation only. It does not modify product, build, source,
test, configuration, generated indices, or the baseline.

## Frozen scope

- Branch: `maintenance/tech-debt-sweep-73-8ef0b4db7`
- Leased worktree: `/Users/angerman/Projects/iohk/bean-maint-tech-debt-73`
- Frozen audit SHA: `fd5840f3e44b9fd55bf1462802e7005de4109b07`
- Frozen parent/program SHA: `8ef0b4db79f8f826f53135971aee86961cd178ff`
- Previous baseline file: `3320`
- Frozen `HEAD` count: `4325`
- `bash scripts/tech-debt-check.sh 50`: exit `2`, **DUE 1005/50**
- Baseline-writing commit: `aa1ae71770002b5dc5eb353a79f98a08b6a9e4ad`
  has an actual current-history count of `3323`; its range to the frozen audit SHA
  contains `1002` commits. The ritual correctly uses the recorded integer, hence
  the reported `1005`.

No remote, deploy, live node, live service, or network performance action was
performed.

## Marker triage

Command:

```sh
git grep -nE "TODO|FIXME|XXX|HACK" -- "*.java"
```

Scope: all `2786` tracked Java files, including all `1238` tracked production Java
files. Five textual hits were reviewed:

| Location | Disposition |
|---|---|
| `bean-index/.../BeanIndexMain.java:661` | Real deferred `TODO(#164)`: add the live demo-wire follower path behind `--leios-wire=demo`. The bridge/follower pieces exist, but runtime assembly still uses the CIP-wire follower. Keep; execute as a focused Kalxas/Leios package after the repository boundary is stable. |
| `consensus/.../LeiosCommittee.java:105` | Documentation of an upstream protocol gap: the upstream stake-based scheme is still TODO for `sigma_c < 1`. Not a local dead-code marker. Keep until upstream semantics are fixed. |
| `crypto-ffi-sodium/.../BlsVote.java:214` | Accurate quotation of upstream `FIXME: REMOVE THIS` for the demo prototype's public-data-derived voting key. Not a local implementation TODO. Keep as a security warning. |
| `crypto-ffi-sodium/.../BlsVote.java:228` | The same upstream prototype warning, including the word `hack`. Not local cleanup. Keep. |
| `cbor/.../CborDiagnostic.java:91` | False positive: Javadoc describes the `\\uXXXX` Unicode escape spelling. |

No `FIXME CLAUDE:` or untriaged local marker was found. The previous ritual's
hand-maintained module-list command was incomplete; the runbook now scans every
tracked Java file.

## Production Java over 1000 lines

Command:

```sh
git ls-files "*src/main/**/*.java" |
  while IFS= read -r file; do
    lines=$(wc -l < "$file")
    if [ "$lines" -gt 1000 ]; then
      printf "%s\t%s\n" "$lines" "$file"
    fi
  done |
  sort -nr
```

Twenty-five files exceed the threshold:

| Lines | Production file |
|---:|---|
| 4706 | `node-app/.../MultiPeerFollower.java` |
| 4044 | `node-app/.../FullNodeMain.java` |
| 3538 | `bean-index/.../BeanIndexMain.java` |
| 2367 | `bean-index/.../RocksDbIndex.java` |
| 2297 | `ledger-conway/.../Mempool.java` |
| 1966 | `ledger-conway/.../LedgerState.java` |
| 1692 | `node-app/.../ProducerWiring.java` |
| 1631 | `node-app/.../NodeFollower.java` |
| 1609 | `node-app/.../forge/ProducerService.java` |
| 1483 | `ledger-conway/.../LedgerValidator.java` |
| 1418 | `storage/.../ChainDb.java` |
| 1405 | `plutus-uplc/.../UplcParser.java` |
| 1388 | `ledger-conway/.../SnapshotLoader.java` |
| 1365 | `bean-index/.../LedgerAccountingProjection.java` |
| 1346 | `ledger-conway/.../ConwayTx.java` |
| 1310 | `consensus/.../ForgeLoop.java` |
| 1307 | `ledger-conway/.../HardForkApplyTxErrCodec.java` |
| 1290 | `node-app/.../leios/LeiosProducerService.java` |
| 1254 | `ledger-conway/.../ScriptContextBuilder.java` |
| 1243 | `node-app/.../sync/FromGenesisSync.java` |
| 1227 | `bean-index/.../http/OgmiosRpc.java` |
| 1128 | `node-app/.../localclient/SnapshotUtxoLsm.java` |
| 1113 | `bean-wallet/.../ui/UtxoGraphView.java` |
| 1072 | `node-app/.../replay/Phase2GenesisSoak.java` |
| 1055 | `plutus-uplc/.../BuiltinCbor.java` |

Sweep #72 recorded 19. Six files newly cross the threshold:
`ProducerWiring` (`850` to `1692`), `ProducerService` (`807` to `1609`),
`ChainDb` (`813` to `1418`), `ForgeLoop` (`600` to `1310`),
`LeiosProducerService` (`656` to `1290`), and `SnapshotUtxoLsm` (`868` to
`1128`). Existing hotspots also grew sharply: `MultiPeerFollower` `2610` to
`4706`, `FullNodeMain` `2878` to `4044`, and `Mempool` `1031` to `2297`.

These are architecture/refactor packages, not safe sweep edits. The repository
split makes owner-specific extraction more important than arbitrary line-count
splitting.

## Dependency evidence

The non-project declarations were inventoried from every `build.gradle.kts`.
Product/runtime declarations remain:

| Project | External dependency | Classification |
|---|---|---|
| `crypto` | `org.bouncycastle:bcprov-jdk18on:1.78.1` | Approved cryptographic provider. |
| `bean-index` | `org.rocksdb:rocksdbjni:10.10.1` | Kalxas index persistence backend. |
| `bean-index` | `io.helidon.webserver:helidon-webserver:4.4.0` | Kalxas HTTP transport. |
| `bean-index` | `io.helidon.webserver:helidon-webserver-http2:4.4.0` | Kalxas HTTP/2 transport. |
| `benchmark` | `org.openjdk.jmh:jmh-core` | Benchmark-only, not a product runtime. |
| `node-app` | `org.apache.commons:commons-compress:1.27.1` | ADR-0014 Mithril archive plumbing. |
| `node-app` | `com.github.luben:zstd-jni:1.5.6-8` | ADR-0014 Mithril `.tar.zst` plumbing. |

`buildSrc`'s jqwik declaration and `testkit`'s JUnit/jqwik API declarations are
test infrastructure, not product runtime dependencies.

Command:

```sh
nix develop --accept-flake-config -c make dep-direction-check
```

Result: green; `29` projects, `83` direct main edges, `13` declared
test/integration edges, and `8` live D-10 exceptions. Every main edge is
strictly downward or carries D-10 metadata; `ledger-conway` remains native-free.

## Lint and test evidence

The required aggregate command was run exactly:

```sh
nix develop --accept-flake-config -c make lint
```

It failed at `nixpkgs-fmt --check flake.nix` with
`1 / 1 would have been reformatted`. Shellcheck completed first and was green.
No file was formatted. The same check against a temporary copy from
`8ef0b4db79f8f826f53135971aee86961cd178ff` fails identically, proving the
failure was not introduced by this sweep.

The remaining stopped recipe commands were then run explicitly in one Nix shell:

```sh
./scripts/check-test-pairing.sh
bash scripts/test/json-match-test.sh
bash scripts/test/bench-compare-test.sh
bash scripts/test/perf-diff-test.sh
bash scripts/test/dex-pool-differential-test.sh
bash scripts/test/cip26-registry-refresh-test.sh
bash scripts/test/cip26-public-evidence-test.sh
bash scripts/test/public-dex-cnt-recheck-test.sh
bash scripts/test/public-mempool-recheck-test.sh
bash scripts/test/source-authority-recheck-test.sh
bash scripts/test/no-nul-bytes-test.sh
bash scripts/test/relay-proxy-proto-test.sh
bash scripts/test/cnt-dex-gate-preflight-test.sh
bash scripts/test/cnt-label-audit-test.sh
```

All exited `0`. `check-test-pairing.sh` itself exits `0` but emits `997`
advisory “no test found” lines because it requires a matching production-class
basename; behavior/regression tests with different names do not satisfy it.
That count is neither proof of 997 missing tests nor a meaningful green coverage
gate.

## Bug-fix pairing review since baseline

The current-history range
`aa1ae71770002b5dc5eb353a79f98a08b6a9e4ad..fd5840f3e44b9fd55bf1462802e7005de4109b07`
contains `1002` commits. A subject scan for explicit word-level
`fix|fixed|fixes|bug|bugs|defect|defects|regression|repro` found `120` commits;
`37` of those modify production Java. Mechanical pairing found:

- `26/37` also modify a test/property/integration path;
- `5/37` immediately follow a test/RED/regression/repro commit;
- `6/37` needed manual review.

Manual review of those six:

- `ef28df782` shares the RED regression in `470135223`
  (`Regression_leios_adopt_throughput_under_load`) with adjacent Fix B/A commits.
- `f29c3f259` repairs merge damage that made `NodeConfig` uncompilable; the
  immediately preceding Mithril wiring commit carries
  `NodeConfigMithrilSignerTest`, so compilation plus that behavior test is the
  existing guard.
- `d72772ab7` is covered by `RelayNetworkFollowTest`, added in the preceding
  freshness phase (`a5eb0ddb1`).
- `fa89589e3` changes explanatory `RelayAuth` comments only; “no placebo fix” is
  not a behavior fix.
- `f4059500e` is part of the drain/rollback defect series with the RED
  `armed-mempool-stays-armed` and rollback tests already landed in the adjacent
  commits.
- `bad3db639` has **no discriminating regression**. The existing source test
  asserts only broad SQL tokens and would not fail on the invalid query shape.
  This is the unresolved rule-9 blocker.

This is evidence about explicit bug-labelled production commits, not a claim that
subject heuristics prove every semantic change is correctly categorized.

## Documentation evidence

Before adding this report:

```sh
nix develop --accept-flake-config -c make docs-check
```

passed: links and anchors resolve, ADRs are numbered, OKF frontmatter conforms,
and the README plus `70` per-directory indices were fresh.

The content inventory found `33` textual `OPEN:` occurrences. Several are
instructions or historical prose rather than open work. One current research
question is now demonstrably stale:
`lode/research/performance/chain-sync-and-block-adoption.md` still asks whether
synchronized per-block mempool revalidation is material, while
`lode/research/performance/mempool-scalability-profiling.md` measures it as a
dominant O(N) allocation/latency problem. That source document is outside this
sweep's write lease and is recorded as a follow-up.

Seven `superseded|deprecated` mentions in ADRs were reviewed. ADR-0004 and
ADR-0013 are explicitly superseded by ADR-0018; ADR-0033 and ADR-0036 describe
superseded sub-decisions; ADR-0024 describes an implementation evolution; the
remaining occurrence is the ADR template. No stale ADR status requiring an
in-lease edit was found.

After adding this report, `lode-check.sh` must remain green. An
`lode-index.sh --check` failure naming only this new unindexed report is expected:
the coordinator owns generated shared indices for this leased package.

## Offline performance and footprint evidence

Commands run:

```sh
nix develop --accept-flake-config -c bash scripts/test/bench-compare-test.sh
nix develop --accept-flake-config -c bash scripts/test/perf-diff-test.sh
nix develop --accept-flake-config -c gradle \
  :benchmark:test --max-workers=1 --console=plain
```

All passed. These prove deterministic comparator rejection/acceptance behavior
and benchmark/JFR analysis harness correctness. They do **not** measure the
current code's throughput, RSS, heap, or allocation footprint.

The repository has committed 2026-06-14 replay metric JSON files but does not
carry their `preview-baseline` corpus or the matching snapshot. `make
bench-replay` requires explicit `CORPUS=` and `SNAPSHOT_DIR=`; `scripts/rss-sample.sh`
requires an already-running JVM. Therefore no comparable, zero-live-input
footprint regression can be executed from a fresh checkout today. Current
footprint verdict: **NOT MEASURED — missing committed corpus/snapshot pair**.

The runbook now states the executable harness-only commands, the explicit
candidate replay/compare commands, and the rule that missing corpus/snapshot
inputs must be recorded as NOT MEASURED rather than promoted into a performance
claim.

## Follow-up packages

1. **SWEEP73-F1 - restore lint.** Lease `flake.nix` only; run the pinned
   `nixpkgs-fmt`, prove the semantic diff is formatting-only, then run `make
   lint`, relevant Nix evaluations/builds, and `git diff --check`.
2. **SWEEP73-F2 - pin ClickHouse failed-anchor SQL.** Tests-first lease for
   `bean-index/.../anchor/ClickHouseFailedAnchorSourceTest.java`; add a regression
   that rejects an outer `WHERE` over the `argMax` alias and requires aggregate
   filtering in `HAVING`, then run focused and `:bean-index:check` gates. Do not
   re-query a live ClickHouse service for this unit predicate.
3. **SWEEP73-F3 - make test-pairing truthful.** Redesign
   `scripts/check-test-pairing.sh` around touched production paths or an explicit
   source-to-test/waiver manifest. Preserve advisory mode until its 997 current
   warnings are classified; do not call the present basename heuristic a
   coverage gate.
4. **SWEEP73-F4 - owner-aligned large-class extraction.** After the split
   characterization gates, separately lease: zw3rk node/follow/forge composition;
   zw3rk mempool affected-set/scalability work; Kalxas index composition/RocksDB;
   and focused `ChainDb`/`ForgeLoop` extractions. Preserve behavior with
   characterization tests; do not combine these into one refactor.
5. **SWEEP73-F5 - reproducible offline footprint gate.** Choose and license a
   small committed/safely fetched immutable corpus plus matching snapshot/UTxO
   fixture, pin host-class metadata, and add an explicit candidate replay command
   that produces like-for-like JSON for `bench-compare`. Until then the ritual
   must report NOT MEASURED.
6. **SWEEP73-F6 - close stale performance OPEN.** Update
   `chain-sync-and-block-adoption.md` with the measured mempool scalability
   result and link the profiling report/fix plan.
7. **SWEEP73-F7 - BeanIndex demo-wire runtime assembly.** Resolve
   `TODO(#164)` in an owner-scoped Kalxas/Leios package after the repository split
   seam is accepted.

## Baseline decision and next safe move

Do not change `.tech-debt-baseline`. Land this evidence report and the proven
runbook corrections, then execute SWEEP73-F1 and SWEEP73-F2 under separate exact
leases. Re-run the full ritual from their combined clean tip. Only then, if
`make lint`, dependency direction, docs content, regression pairing, and the
chosen honest performance-evidence disposition are all accepted, record the
new commit count in `.tech-debt-baseline`.
