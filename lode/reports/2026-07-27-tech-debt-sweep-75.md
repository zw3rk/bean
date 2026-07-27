---
type: Report
title: "Rule 7 tech-debt sweep 75 - final audit evidence"
date: 2026-07-27
---

# Rule 7 tech-debt sweep 75 - final audit evidence

## Final verdict

Sweep 75 is complete at audited parent
`0faf097d741e9aa9332826b3a7186e76824b206a`. Five Java marker hits were
individually triaged, every tracked production Java source over 1,000 lines was
inventoried, non-project dependency declarations were classified, and the
documentation/ADR content was reconciled with current repository state.

Manual Rule-9 pairing found one missing discriminating regression; SWEEP75-F1
is merged at
`81bffd1a7880bf3523f04b320532e4c8e9178c74`, with historical-parent RED,
current 2/2 GREEN, and `:node-diagnostics:check` green. The required lint,
dependency-direction, documentation, benchmark-comparison, JFR-analysis, and
`:benchmark:test` gates are green. Current throughput, RSS, heap, and allocation
footprint are **NOT MEASURED** because the repository still lacks a matching
committed replay corpus/snapshot pair. `.tech-debt-baseline` records the audited
parent's reachable count, `4845`; the bookkeeping commit is the first commit
after that baseline.

No production source, runtime behavior, live system, deployment, remote, or
credential was changed by this audit. The only corrective edits are stable ADR
wording: ADR-0040 now delegates mutable execution status to the active split
handoff, and ADR-0041 labels its opening counts as decision-base evidence.

## Audited scope

- Branch: `maintenance/tech-debt-sweep-75-b691fd8f3`
- Worktree: `/Users/angerman/Projects/iohk/cardano-bean-tech-debt-75`
- Audited parent: `0faf097d741e9aa9332826b3a7186e76824b206a`
- Previous audited parent: `006d19baeb0ed9a40b5a7f7f9d4eb807dc705d32`
- Previous baseline file: `4414`
- Audited-parent reachable count: `4845`
- Pre-reset debt at the audited parent: **DUE 431/50**
- Audited history range: `431` commits, with zero merge commits
- Tracked Java: `2920`; tracked production Java: `1302`

The final baseline is the audited-parent count, `4845`.

## Marker triage

Command:

```sh
git grep -nE "TODO|FIXME|XXX|HACK" -- "*.java"
```

Five textual hits were reviewed:

| Location | Disposition |
|---|---|
| `bean-index/src/main/java/com/zw3rk/bean/index/BeanIndexMain.java:661` | Genuine deferred `TODO(#164)`: add the live demo-wire follower assembly behind `--leios-wire=demo`. Retain as an owner-scoped Kalxas/Leios package; the bridge/follower exists but the live runtime still assembles the CIP-wire default. |
| `cbor/src/main/java/com/zw3rk/bean/cbor/CborDiagnostic.java:91` | False positive: Javadoc documents the `\\uXXXX` Unicode escape spelling. |
| `consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosCommittee.java:105` | Documents the upstream stake-based committee gap for `sigma_c < 1`; no local semantics exist to implement. Keep as an upstream limitation. |
| `crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/BlsVote.java:225` | Accurate quotation of the upstream prototype's `FIXME: REMOVE THIS` public-data-derived voting key. Keep as provenance and a security warning. |
| `crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/BlsVote.java:239` | The same deliberate demo-only hack warning in Javadoc. It is not a local cleanup marker. |

No `FIXME CLAUDE:` marker exists. Marker membership is unchanged from sweep 74;
line movement in `BlsVote` is non-semantic. The exact current marker output
SHA-256 is
`3e6a6c08bf5a461bde957df61ff49d991835757bdcbdd5b93f9ff0c13c2740a7`.

## Production Java over 1,000 lines

The runbook's tracked-source command found 28 files:

| Lines | Production file |
|---:|---|
| 4663 | `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java` |
| 3933 | `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java` |
| 3538 | `bean-index/src/main/java/com/zw3rk/bean/index/BeanIndexMain.java` |
| 2364 | `bean-index/src/main/java/com/zw3rk/bean/index/RocksDbIndex.java` |
| 2302 | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java` |
| 1966 | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java` |
| 1916 | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerAccountingProvider.java` |
| 1694 | `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java` |
| 1638 | `node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java` |
| 1609 | `node-app/src/main/java/com/zw3rk/bean/node/forge/ProducerService.java` |
| 1483 | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java` |
| 1465 | `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/Phase2Diagnostics.java` |
| 1418 | `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java` |
| 1405 | `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcParser.java` |
| 1388 | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/SnapshotLoader.java` |
| 1378 | `bean-index/src/main/java/com/zw3rk/bean/index/LedgerAccountingProjection.java` |
| 1346 | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java` |
| 1310 | `consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java` |
| 1307 | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/HardForkApplyTxErrCodec.java` |
| 1290 | `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerService.java` |
| 1284 | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerSnapshotCodec.java` |
| 1256 | `node-app/src/main/java/com/zw3rk/bean/node/sync/FromGenesisSync.java` |
| 1253 | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptContextBuilder.java` |
| 1227 | `bean-index/src/main/java/com/zw3rk/bean/index/http/OgmiosRpc.java` |
| 1127 | `consensus/src/main/java/com/zw3rk/bean/consensus/utxo/SnapshotUtxoLsm.java` |
| 1114 | `bean-wallet/src/main/java/com/zw3rk/bean/wallet/ui/UtxoGraphView.java` |
| 1073 | `node-app/src/main/java/com/zw3rk/bean/node/replay/Phase2GenesisSoak.java` |
| 1055 | `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCbor.java` |

Sweep 74 recorded 25. The three new hotspots are the immutable accounting-provider
facade (`1916`), the extracted node-diagnostics facade (`1465`), and the bounded
ledger snapshot codec (`1284`).
`SnapshotUtxoLsm` moved from `node-app/.../localclient` into
`consensus/.../utxo`; `MultiPeerFollower` fell by 43 lines and `FullNodeMain`
fell by 111. The owner split is extracting responsibilities, but the three new
files show that large-file pressure can move into a supported seam.

These remain separately leased characterization/refactor packages, not safe
ritual edits. The exact sorted inventory SHA-256 is
`3b44251b3fe868d28fa8569ddda399fe771b79d46caab966321baddd1da9a2c9`.

## Dependency evidence

The six product/runtime dependencies are unchanged:

| Project | External dependency | Classification |
|---|---|---|
| `crypto` | `org.bouncycastle:bcprov-jdk18on:1.78.1` | Approved cryptographic provider. |
| `bean-index` | `org.rocksdb:rocksdbjni:10.10.1` | Kalxas index persistence backend. |
| `bean-index` | `io.helidon.webserver:helidon-webserver:4.4.0` | Kalxas HTTP transport. |
| `bean-index` | `io.helidon.webserver:helidon-webserver-http2:4.4.0` | Kalxas HTTP/2 transport. |
| `node-app` | `org.apache.commons:commons-compress:1.27.1` | ADR-0014 Mithril archive plumbing. |
| `node-app` | `com.github.luben:zstd-jni:1.5.6-8` | ADR-0014 Mithril `.tar.zst` plumbing. |

`benchmark`'s JMH core (and annotation processor) is benchmark-only.
`testkit`'s JUnit BOM/Jupiter/jqwik API declarations and `buildSrc`'s jqwik
injection are test infrastructure.

The raw runbook regex now returns 30 declarations rather than sweep 74's 10.
The 20 additional textual declarations are not new third-party runtime
dependencies:

- 18 use the exact `$cutGroup`/`$cutVersion` zw3rk artifact family inside isolated
  architecture-test consumers (Bitgongjakso, Kalxas, consensus-only, and
  node-diagnostics);
- `bean-platform` generates coordinates for the repository's own aligned
  platform; and
- `tx-fuzzer` wires its own `mainOutput` into a local source set.

The exact byte-sorted declaration-inventory SHA-256 is
`59baf092b3b7d3be3a83d639405142fa52a58f3cd900a7c6e2d6409a7dabbc9f`.
The complete dependency-direction gate passed: 38 projects, 113 direct main
edges, 18 declared test/integration edges, zero live declared exceptions, and
all main edges flow downward or carry D-10 metadata.

## Documentation and ADR evidence

Before this report, the repository contained 34 exact open-marker occurrences,
unchanged from the fully audited sweep-74 parent. Nine are instructions,
historical reports, a closed-item sentence, or an open-question heading. The
remaining 25 are still-current research, fixture, protocol, performance,
tooling, or owner-gated questions. The mempool revalidation question closed by
sweep 74 remains `ANSWERED`; no newly resolved question was found.

Seven exact `superseded|deprecated` occurrences remain correctly contextualized:
the template; ADR-0004 and ADR-0013 superseded by ADR-0018; one rejected
ADR-0013 alternative; implementation evolution in ADR-0024; the superseded
ADR-0033 sub-decision; and ADR-0036's superseded retry approach.

ADR-0008's expanded native-access allowlist matches the split fixtures.
ADR-0041 is accepted and consistent with the locally authorized split. ADR-0040
correctly remains accepted for boundary preparation with source cuts gated, but
its embedded R3 checkpoint and “next packages” block had become stale. That
perishable status was removed in favor of the active full-split handoff.
ADR-0041's two opening counts were also corrected from “current” to explicit
decision-base evidence. Neither edit changes an ADR decision or status.

Generated documentation indexes, lode ownership, and owner manifests are part
of this report package. The aggregate `make docs-check` passed.

Direct non-Nix generation checks passed:

```text
scripts/lode-check.sh
  PASS — links/anchors, ADR numbering, and OKF conformance
scripts/lode-index.sh --check
  PASS — global README and 70 per-directory indexes fresh
scripts/architecture/classify-lode-ownership.sh --check
  PASS — 1,863 paths; deterministic catalog
scripts/architecture/resolve-lode-ownership.sh --check
  PASS — deterministic universal, Bitgongjakso, and zw3rk manifests
git diff --check
  PASS
```

The catalog now contains 652 zw3rk moves, 1,031 Kalxas moves, 64 Bitgongjakso
moves, 71 repository-local replacements, and 45 shared contracts. Its canonical
SHA-256 is
`63f7c94935d42d838c060d1fd52934b24f955cb2558ba954e4cb3beb0c86daac`.

The full three-owner manifest checker is intentionally commit-bound. Its
pre-commit run stopped because the worktree manifest differed from frozen
`HEAD`; this was the expected fail-closed result for an uncommitted new report,
not a passing structural gate. The final committed-state run is recorded below.

## Regression, lint, graph, and harness gates

The range from the prior audited parent contains 431 non-merge commits. A
word-level subject scan found 35 explicit
`fix|fixed|fixes|bug|bugs|defect|defects|regression|repro` candidates. Manual
review classified them as:

- one regression-only commit (`c96f7834a`, whose subject mentions “fix”);
- one behavior-neutral ShellCheck reachability cleanup (`0a073e7e1`, covered by
  the required lint gate);
- 33 actual fix commits, all with a same-commit, immediately preceding, or
  explicitly adjacent discriminating regression after SWEEP75-F1.

Representative pairings include the Conway-envelope RED `7bb36da4b` before
`d121eceda`; R9 seam tests `bd79f0040`, `7354cd203`, `3e9513c2d`, and
`a06aab6d7`; storage REDs `744e0b618` and `1828ff027`; diagnostic REDs
`a38399cf2`, `a41a8a313`, `f0ed04b18`, and `4f7254b01`; and the architecture
checker/runner RED series immediately preceding their fixes. The final new fix
candidate, `67289745a`, is preceded by the discriminating decoded-block
projection regression `d3b8efd75`. Same-commit architecture shell tests carry
explicit negative fixtures and failure assertions.

One additional actual housekeeping fix, `0faf097d7`, is outside that word-level
subject set because its subject is `chore:` and “fixture” is not the standalone
token “fix.” It suppresses ShellCheck only around intentional literal
`$cutGroup`/`$cutVersion` fixture strings and is paired by
`scripts/test/external-consumer-fixtures-test.sh`; focused ShellCheck, that
behavior test, and `bash -n` are green.

The unpaired commit changes `RealDbSoakRunner.deleteScratch` from
`Files.walk(...).sorted(...).toList()`—which materializes every descendant—to
streaming `Files.walkFileTree`. The preceding bounded-tree tests and following
scratch-path tests do not distinguish those implementations. Sweep closure
therefore requires **SWEEP75-F1**, a separate tests-only regression that fails
on the old unbounded source shape and pins the streaming traversal; an
allocation/heap threshold test would be nondeterministic.

SWEEP75-F1 was developed as exact one-path commit
`c1ddfb8c124077574053085e6494e52ba6eff6a4` and merged, after rebase, as
`81bffd1a7880bf3523f04b320532e4c8e9178c74`. Its source-shape regression
requires `walkFileTree`, `SimpleFileVisitor`, file deletion, and post-order
directory deletion while forbidding `Files.walk`, `sorted`, and `toList`. It is
confirmed RED on the historical parent and 2/2 GREEN on the merged commit;
`:node-diagnostics:check` is green. No production file changed in SWEEP75-F1.

All ritual commands passed:

```sh
nix develop -c make lint
nix develop --accept-flake-config -c make dep-direction-check
nix develop -c make docs-check
nix develop --accept-flake-config -c bash scripts/test/bench-compare-test.sh
nix develop --accept-flake-config -c bash scripts/test/perf-diff-test.sh
nix develop --accept-flake-config -c gradle \
  :benchmark:test --max-workers=1 --console=plain
```

The `:benchmark:test` gate ran alone after an independent process check showed
no active scheduled PDF regeneration or Gradle process.

Closing committed-state checks passed:

```text
git rev-list --count HEAD^
  PASS — 4845, exactly the recorded audited-parent baseline
git rev-list --count HEAD
  PASS — 4846, exactly one bookkeeping commit after the baseline
scripts/tech-debt-check.sh 50
  PASS — 1/50
scripts/lode-check.sh
  PASS — links/anchors, ADR numbering, and OKF conformance
scripts/lode-index.sh --check
  PASS — global README and 70 per-directory indexes fresh
scripts/architecture/classify-lode-ownership.sh --check
  PASS — 1,863 paths; deterministic catalog
scripts/architecture/resolve-lode-ownership.sh --check
  PASS — deterministic universal, Bitgongjakso, and zw3rk manifests
scripts/check-three-owner-extraction-manifests.sh --require-final
  PASS — 8,620 tracked paths, zero conditionals, and deterministic complete sets
```

The final three-owner check reports 5,544 zw3rk-retained paths, 2,220 Kalxas
moves, 541 Bitgongjakso moves, 177 generated/shared contracts, 89
repository-global replacements, and 49 excluded paths. As its output states,
this is a structural final-manifest check only; it does not grant cut authority.

## Performance and footprint boundary

The comparison/JFR harness gates passed, and they prove only harness
correctness. The repository has no committed matching replay inputs:
`CORPUS` and `SNAPSHOT_DIR` default empty, while the documented
`preview-baseline` corpus and matching snapshot are absent from the tracked
tree. Therefore current throughput, RSS, heap, and allocation footprint are
**NOT MEASURED — missing committed corpus/snapshot pair**.

No live process or operator measurement is an offline substitute.

## Follow-ups

1. Keep actual performance **NOT MEASURED** unless a matching immutable corpus
   and snapshot become available.
2. Treat `LedgerAccountingProvider`, `Phase2Diagnostics`, and
   `LedgerSnapshotCodec` as new owner-aligned large-file characterization
   candidates; do not mix their extraction into this sweep.
3. Retain the existing owner-scoped Bean Index demo-wire assembly follow-up for
   `TODO(#164)`.

## Baseline decision

**RECORDED.** `.tech-debt-baseline` is `4845`, the reachable count of audited
parent `0faf097d741e9aa9332826b3a7186e76824b206a`. The amended bookkeeping
commit is the first subsequent commit; `scripts/tech-debt-check.sh 50` reports
the expected `1/50`.
