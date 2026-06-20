# Tests and Confidence

How do you trust a Cardano node written from scratch in Java in ~2 weeks? You
don't trust it — you make **reality the oracle**. cardano-bean was built
test-first (CLAUDE.md rule 0: red → green → refactor), with a hard gate that
*both* positive and negative tests exist before any production line is written
(rules 4 & 8). The result is a large, multi-layered suite where the highest tier
asserts byte-for-byte agreement with the canonical Haskell node, the canonical
`uplc` evaluator, the upstream Plutus conformance corpus, and the live Preview
network.

> **Note on running the suite.** The full Gradle suite was **not run** while
> producing this document. It requires the nix dev shell and native libraries
> (libsodium-vrf, blst) and is expensive; per the task brief we report the test
> **inventory** (cheap `git`/`grep`/`find` counts) plus the **documented green
> status** recorded in `CLAUDE.md` and the project memory. To actually run it:
> `nix develop -c make test` (unit + property), `make test-integration`
> (live Preview), `make conformance-upstream`, `make pluc-diff`,
> `make onchain-diff` (see [Make targets](#4-build--test-tooling)).

---

## 1. Test inventory

Counts are from the working tree on `master` (2026-06-20), via `git ls-files`,
`find`, and `grep`.

### Headline numbers

| Metric | Count | How counted |
|---|---:|---|
| `@Test` methods | **1945** | `grep -rho '@Test' --include='*.java' . \| wc -l` |
| `@Property` methods (jqwik) | **22** | `grep -rho '@Property' --include='*.java' . \| wc -l` |
| **Total test methods** | **1967** | sum of the above |
| Unit test files (`src/test`) | 519 | `find . -path '*/src/test/*' -name '*.java'` (incl. helpers/fixtures) |
| Property test files (`src/propertyTest`) | 6 | `git ls-files '*/src/propertyTest/*.java'` |
| Integration test files (`src/integrationTest`) | 41 | `git ls-files '*/src/integrationTest/*.java'` |
| Regression tests (`…/regression/Regression_*.java`) | **44** | `git ls-files '**/regression/Regression_*.java'` |

> The 362-file figure in the brief refers to the distinct `*Test.java` /
> `*IT.java` *classes*; the raw `find` over `src/test` counts every Java file in
> the test source sets (including shared fixtures, codec helpers, and oracle
> harnesses such as `GoldenTxInfoOracle.java`, `PluC.java`), which is why the
> file totals are higher. The load-bearing numbers are the **1967 test methods**
> and the **44 regressions**.

### Per-module breakdown (test *files* by source set)

Modules are from `settings.gradle.kts`. `unit` = `src/test`, `property` =
`src/propertyTest`, `integration` = `src/integrationTest`.

| Module | unit | property | integration |
|---|---:|---:|---:|
| `cbor` | 6 | 0 | 0 |
| `crypto` | 7 | 0 | 0 |
| `crypto-ffi-sodium` | 4 | 0 | 0 |
| `network-mux` | 7 | 0 | 0 |
| `network-protocols` | 42 | 0 | 4 |
| `ledger-api` | 1 | 0 | 0 |
| `ledger-byron` | 8 | 0 | 0 |
| `ledger-conway` | 81 | 0 | 5 |
| `consensus` | 19 | 0 | 0 |
| `storage` | 7 | 1 | 0 |
| `node-app` | 99 | 0 | 23 |
| `testkit` | 0 | 0 | 0 |
| `bean-wallet` | 20 | 0 | 0 |
| `plutus-uplc` | 25 | 3 | 0 |
| `benchmark` | 7 | 0 | 0 |
| `bean-index` | 47 | 1 | 2 |
| `tx-fuzzer` | 4 | 1 | 1 |

The heaviest test investment tracks the highest-risk surfaces: `node-app`
(the full-node follow/forge/N2C path, 99 unit + 23 integration), `ledger-conway`
(Conway tx/UTxO/witness validation, 81 unit + 5 integration), and
`network-protocols` (the wire codecs, 42 unit + 4 live-Preview integration).

### Property tests (jqwik, `@Property`) — invariants, not examples

These assert *laws* over randomly-generated input:

- `plutus-uplc/.../UplcDifferentialProperties.java` — random UPLC terms must
  evaluate identically (result + budget) on bean and the PluC C reference.
- `plutus-uplc/.../UplcFuzzProperties.java` — robustness/DoS invariants
  (no crash, decode-safety, determinism, charge-before-allocate). Run via
  `make uplc-fuzz`.
- `plutus-uplc/.../PluC.java` — the PluC differential harness/oracle binding.
- `storage/.../IndexSegmentProperties.java` — mmap index-segment invariants.
- `bean-index/.../IndexProperties.java` — indexer round-trip / rollback laws.
- `tx-fuzzer/.../MempoolFuzzProperties.java` — mempool admission invariants
  under adversarial txs.

### Regression tests — 44 fixed bugs, each frozen forever (rule 9)

Every bug becomes a *failing test first*, named `Regression_<issue>_<slug>`,
committed **before** the fix (visible in `git log`). The full list lives under
`*/src/test/.../regression/`. A dozen of the most telling — each encodes a real,
subtle bug that reality caught:

| Regression test | The bug it pins |
|---|---|
| `Regression_nonce_duplicate_block_double_fold` (`node-app`) | Live follow re-delivered blocks → VRF double-folded into the evolving Praos nonce → wrong η past an epoch boundary. The single hardest consensus bug; only a live producer reproduced it. |
| `Regression_phase2_v3_spending_inline_datum` (`ledger-conway`) | Conway uses Babbage spending-datum semantics (inline ⟂ hash → `Just` for both), not Alonzo's; an earlier "fix" was wrong, caught by the `ctxdump` real-ledger oracle. |
| `Regression_phase2_multi_mint_script_pairing` (`ledger-conway`) | Multi-policy mints ran the *wrong* Plutus script (redeemer index ignored). |
| `Regression_builtin_flat_tags` (`plutus-uplc`) | Builtin flat-wire tags were an *invented* scheme that diverged from canonical `DefaultFun` from tag 16 on — so real scripts decoded the wrong builtin. The textual conformance corpus (uses names, not tags) couldn't see it; only on-chain differential did. |
| `Regression_flat_debruijn_one_based_eval` (`plutus-uplc`) | de Bruijn indices must be 1-based end-to-end; a 0-based CEK lookup mis-resolved flat-decoded scripts — invisible to the named-variable corpus. |
| `Regression_empty_multiasset_output_value` / `Regression_preview_114551628_empty_multiasset_value` (`ledger-conway`) | A real Preview block (slot 114551628) carries `[coin,{}]`; bean's decoder must match the Haskell ledger's leniency or the follower wedges. |
| `Regression_min_fee_size_excludes_is_valid` (`ledger-conway`) | Min-fee size computation used the wrong 3-element CBOR shape (`is_valid` wrongly included) → +1 byte false-reject for aux-data txs. |
| `Regression_nesbcur_seed_block_count_drift` (`ledger-conway`) | Bootstrap seeded `nesBprev` but not `nesBcur` → per-pool block counts collapsed at the first boundary → rewards drift → sporadic leadership divergence epochs later. |
| `Regression_ns8_segwit_header_arm_offset` (`network-protocols`) | Era-wrapper header arm offset (the `ns8`/telescope-8 Conway index). |
| `Regression_chainsync_tip_deadlock` (`network-protocols`) | A ChainSync tip-handling deadlock. |
| `Regression_42_localtxsubmission_reject_hardfork` (`ledger-conway`) | Hard-fork rejection over LocalTxSubmission (N2C). |
| `Regression_cbor_indefinite_length_strings` (`cbor`) | Indefinite-length CBOR strings — a real on-chain encoding that crashed an earlier decoder. |

Full list: `git ls-files '**/regression/Regression_*.java'` (44 files across
`cbor`, `ledger-conway`, `network-protocols`, `node-app`, `plutus-uplc`,
`bean-wallet`).

---

## 2. Reality is the oracle — the strongest confidence story

The unit and property tests prove internal consistency. The tier that earns real
trust is the one where the expected value comes from *outside* bean — the
canonical implementation, the spec authors, or the live chain. A class of bugs
that are *invisible to bean's own tests* (e.g. the wrong-flat-tag and 0-based de
Bruijn bugs above) were caught *only* because an external oracle disagreed.

### A. UPLC conformance — 999/999 vs upstream IntersectMBO/plutus, value **and** budget

- **Test:** `plutus-uplc/src/test/java/com/zw3rk/bean/plutus/uplc/ConformanceTest.java`
- **Corpus:** `plutus-uplc/conformance/uplc/evaluation/` — **999** `.uplc`
  cases, vendored verbatim from upstream `IntersectMBO/plutus` at commit
  `252301cbb76fab8b764f26338e9c0682275b05a4` (Apache-2.0). Provenance:
  `plutus-uplc/conformance/README.md`.
- **What it proves:** bean's UPLC parser + de-Bruijn pass + CEK machine produce
  the *exact* result of every conformance case — and, crucially,
  `ConformanceTest.assertBudget(...)` asserts the computed **execution budget
  (CPU + memory)** against the vendored `*.uplc.budget.expected` goldens on every
  succeeding case (real variant-E cost model). Not just "right answer" but "right
  answer at the right cost."
- **Documented status (CLAUDE.md):** **100% — 999/999** across term (70),
  example (17), interleaving (18), builtin/constant (97), builtin/semantics
  (797). Re-run against fresh upstream: `make conformance-upstream`.

### B. On-chain script differential — real validators, the chain accepted them

- **Test:** `plutus-uplc/src/test/java/com/zw3rk/bean/plutus/uplc/OnChainScriptDifferentialTest.java`
  (+ `make onchain-diff`)
- **Oracle (twofold):** (1) the blockchain itself **accepted** each transaction,
  so the script must evaluate to success (never `error`); (2) the canonical
  `uplc` evaluator (and PluC, the C reference) independently reproduce the
  execution budget.
- **What it proves:** bean **decodes the real flat wire format** (4-bit type-tag
  list, chunked byte strings, filler alignment — its *own* `UplcFlatDecoder`) of
  real DEX/NFT/lending validators (tens of thousands of CEK steps, large `Data`)
  and evaluates them in agreement with the canonical evaluator.
- **Documented status (CLAUDE.md / memory):** `decodeFail=0`; **all 12
  formerly-divergent on-chain scripts are now byte-exact (result + CPU + memory)
  vs the canonical `uplc@252301c`**, built locally from the corpus commit. This
  is what surfaced the wrong-flat-tag and `mkNilData` bugs (regressions above).

### C. Ledger-state cross-check — bean's derived consensus state == the node's stored values

- **Test:** `ledger-conway/src/integrationTest/java/com/zw3rk/bean/ledger/conway/LedgerStateCrossCheckIT.java`
- **Oracle:** a **real Conway snapshot produced by cardano-node** — the node's
  own *stored* `nesPd` (pool distribution) and `nesRu` (reward update).
- **What it proves:** seed a `LedgerState` from the snapshot exactly as
  `FullNodeMain` does, then verify bean's **derived** values reproduce the
  ledger's stored ones: `poolDistributionForEpoch == nesPd` (leader-election
  distribution) and `computeRewardUpdate == nesRu` (epoch reward update). This is
  the whole 1b/1c stake + rewards engine, validated against the canonical node's
  arithmetic.
- **Documented status (memory):** **byte-exact vs nesRu, 3879/3879**.

### D. Differential vs PluC C reference — every corpus case + random terms

- **Tests:** `PluCDifferentialTest.java`, `UplcDifferentialProperties.java`
  (`make pluc-diff`, gated `-Dpluc.differential=true`).
- **What it proves:** every conformance case *and* jqwik-generated random terms
  evaluate identically (result + budget where variant-C≡E) on bean and the
  independent C evaluator. Random terms catch what fixed corpora cannot.

### E. CIP reference vectors — the spec authors as oracle

- **Test:** `plutus-uplc/src/test/java/com/zw3rk/bean/plutus/uplc/CipReferenceVectorsTest.java`
- **Oracle:** ~96 worked vectors **transcribed verbatim from the CIPs**
  (CIP-0121/0122/0123/0109 — integer↔bytestring, bitwise, shift/rotate,
  expMod). A *spec-author-sourced* oracle, deliberately independent of the
  implementation-derived conformance corpus, "so a shared upstream bug cannot
  hide." (Bonus: this very test found a CIP-0122 `readBit` documentation bug.)

### F. Live Preview / live-node integration (`src/integrationTest`, 41 ITs)

These talk to a **real relay / real chain** (run via `make test-integration
NETWORK=preview`). Highlights:

- `network-protocols/.../PreviewHandshakeIT`, `PreviewChainSyncIT`,
  `PreviewBlockFetchIT`, `PreviewBlockHashIT` — handshake, chain-sync,
  block-fetch, and block-hash agreement against a live Preview relay.
- `node-app/.../PreviewFollowIT`, `PreviewForwardValidationIT`,
  `PreviewWitnessIT` — follow the live tip and forward-validate real blocks.
- `node-app/.../OffHeapUtxoCrossCheckIT` — the off-heap UTxO store cross-checked
  against a node's `query-utxo` dump (the "oracle cross-check soak").
- `node-app/.../replay/{GenesisToShelleyReplayIT, MainnetByronUtxoReplayIT,
  MainnetByronWitnessIT, MultiEraReplayIT, MultiEraConservationIT,
  MultiEraWitnessIT, MultiEraNativeScriptIT, PreprodByronChainIT,
  PreprodGenesisVrfIT, PreviewGenesisVrfIT}` — replay real mainnet/preprod/preview
  history across eras and assert UTxO conservation, witnesses, native scripts,
  and VRF.
- `node-app/.../DevnetForgeAsPoolIT`, `DevnetKeyInteropIT`, `DevnetValidateIT`,
  `LeadershipScheduleIT` — the M3.5 cross-check: a **stock cardano-node adopts
  bean's forged blocks byte-for-byte** on a private Conway devnet.
- `ledger-conway/.../SnapshotLoaderIT`, `SnapshotUtxoIT` — load + serve a real
  Mithril Conway snapshot.

### G. The off-chain oracle soak (bean-index)

`bean-index/.../OracleCrossCheckTest.java` + `OracleCrossCheck.java` /
`OracleSoakMain.java` / `OracleUtxoJson.java`: bean's indexed UTxO is
continuously diff'd against a node's `query-utxo` dump (latest commit
`1eae7e00 feat(bean-index): oracle cross-check soak`).

### H. CDDL conformance — bean's wire bytes vs the ledger CDDL

- `network-protocols/.../HandshakeCddlConformanceTest.java`,
  `MiniProtocolCddlConformanceTest.java`,
  `ledger-conway/.../MaryValueCddlConformanceTest.java`: bean's encoders are
  checked against the Cardano CDDL / blueprint handshake vectors (oracle-grade
  per CLAUDE.md).

### I. Adversarial / fuzz (`tx-fuzzer`, negative tests)

- `tx-fuzzer` is a whole module for adversarial input: `ConwayTxFuzzer`,
  `AdversarialTx`, `N2cBlaster` blast a running node's N2C tx-submission with
  malformed txs (`make fuzz SOCKET=…`); `N2nConsumerFuzzTest`,
  `N2nProviderFuzzTest`, `MempoolFuzzProperties`, `N2cBlastIT` fuzz the N2N/N2C
  seams; `MempoolOracleTest` checks mempool admission against an oracle.
- `node-app/.../AdversarialFollowTest`, `plutus-uplc/.../AdversarialInputTest` —
  adversarial chain-follow and UPLC input.

---

## 3. The TDD gate and rule enforcement

The test discipline is **mechanical**, not aspirational. `make verify-rules`
runs every governance gate (and is part of the per-change Definition of Done):

```
verify-rules: license-check commit-check tech-debt-check docs-check \
              native-access-check dep-direction-check
```

| Gate | Script | Enforces |
|---|---|---|
| `license-check` | `scripts/check-license-headers.sh` | Apache-2.0 header on every source file (rule 14). |
| `commit-check` | `scripts/check-commit-trailers.sh` | No banned trailers (`Co-authored-by`, "Generated by", any AI/tool attribution) (rule 13). |
| `tech-debt-check` | `scripts/tech-debt-check.sh` | The 50-commit tech-debt ritual is current (rule 7). |
| `docs-check` | `scripts/lode-check.sh` etc. | `lode/` links + ADR numbering + frontmatter (rule 2). |
| `native-access-check` | `scripts/check-native-access.sh` | `--enable-native-access` (FFM downcalls) confined to sanctioned modules only — fails on native-access creep (ADR-0008). |
| `dep-direction-check` | `scripts/check-dependency-direction.sh` | Dependencies flow downward only; `ledger-conway` must **not** depend on the native `crypto-ffi-sodium` leaf (ADR-0009). |

**Test-pairing gate (rule 8):** `scripts/check-test-pairing.sh` (run by
`make lint`) verifies *every* production class has a matching
`Test`/`Properties`/`IT`/`NegativeTest`. It is warn-only by design — TDD writes
the test first, so this surfaces drift rather than blocking.

**TDD loop (rule 0):** `make test-watch [MODULE=<m>]` continuously re-runs tests
on change. The red→green sequencing is auditable in `git log` (the failing-test
commit precedes the fix commit).

---

## 4. Build & test tooling

All work runs inside the nix dev shell; the Makefile is the sole entrypoint.

| Target | What it runs |
|---|---|
| `make test [MODULE=<m>]` | Full suite (unit + property) via `gradle check`. |
| `make test-unit` | JUnit 5 unit tests only. |
| `make test-property` | jqwik property tests only. |
| `make test-integration NETWORK=<net>` | Integration tests vs a **live relay**. |
| `make test-watch` | Continuous re-run (the TDD loop). |
| `make conformance-upstream [SUBSET=…]` | Re-fetch the upstream plutus-conformance corpus and run `ConformanceTest`. |
| `make pluc-diff` | Differential the CEK vs the PluC C reference (corpus + random terms; result + budget). |
| `make onchain-diff [SAMPLE=N]` | Differential vs PluC/uplc on **real on-chain scripts**. |
| `make uplc-fuzz` | UPLC robustness/DoS invariants (`UplcFuzzProperties`). |
| `make fork-choice-diff` | Praos chain-order fork-choice differential. |
| `make fuzz SOCKET=<path>` | Blast a running node's N2C with adversarial txs. |
| `make lint` | shellcheck + nix fmt + **test-pairing** + script self-tests. |
| `make verify-rules` | All governance gates (see §3). |

The differential targets (`pluc-diff`, `onchain-diff`) are opt-in
(`-Dpluc.differential=true`) and gated on the PluC binary / corpus being present;
the conformance and integration targets `assumeTrue(...)`-skip when their
corpus/network is absent, so the default `make test` is hermetic.

---

## 5. Presentation-worthy test names

The 15 most evocative class / method names — each names a real, hard-won piece of
confidence. (From `git ls-files '*Test.java' '*IT.java'` and the regression list.)

1. `LedgerStateCrossCheckIT` — bean's derived consensus state == cardano-node's stored values.
2. `OffHeapUtxoCrossCheckIT` — off-heap UTxO vs a node's `query-utxo` dump.
3. `OnChainScriptDifferentialTest` — real on-chain validators, byte-exact vs canonical `uplc`.
4. `ConformanceTest` — 999/999 upstream Plutus conformance, value **and** budget.
5. `CipReferenceVectorsTest` — spec-author-sourced CIP vectors (found a CIP doc bug).
6. `DevnetForgeAsPoolIT` — a stock cardano-node adopts bean's forged blocks byte-for-byte.
7. `OracleCrossCheckTest` — the continuous index-vs-node UTxO soak.
8. `AdversarialFollowTest` — chain-follow under adversarial peers.
9. `AdversarialInputTest` — UPLC under adversarial input.
10. `HandshakeCddlConformanceTest` — bean's wire bytes vs the Cardano CDDL.
11. `MainnetByronWitnessIT` — replay + witness-check real mainnet Byron history.
12. `MultiEraConservationIT` — UTxO value conservation across every era.
13. `Regression_nonce_duplicate_block_double_fold` — the double-folded Praos nonce bug.
14. `Regression_builtin_flat_tags` — the invented-flat-tag bug only on-chain differential could see.
15. `Regression_flat_debruijn_one_based_eval` — the 0-based de Bruijn off-by-one invisible to the textual corpus.

Honourable mentions: `BlockCountSeedDriftIT`, `BeanSigmaDriftReplayIT`,
`ShardedParallelFoldEquivalenceTest`, `MultiEraReplayPathEquivalenceTest`,
`N2cBlastIT`, `PreviewForwardValidationIT`.

---

## 6. Confidence summary (one slide)

- **1967 test methods** (1945 `@Test` + 22 jqwik `@Property`), **44 frozen
  regressions**, across **17 modules** and three source sets (unit / property /
  live-integration).
- **Reality is the oracle** at the top tier: **999/999** UPLC conformance vs
  upstream Plutus (value + CPU + memory); **byte-exact** on-chain scripts vs the
  canonical `uplc`; ledger-state derivation **byte-exact vs cardano-node's
  stored nesPd/nesRu**; a **stock cardano-node adopts bean's blocks
  byte-for-byte**; and 41 live-network integration tests against real Preview /
  Preprod / mainnet history.
- **Mechanical discipline:** test-first (rule 0), positive+negative gate (rules
  4/8), regression-per-bug (rule 9), all enforced by `make verify-rules` +
  `make lint`'s test-pairing check.
- The suite was **not executed here** (needs nix + native libs; expensive); the
  green status above is the documented status in `CLAUDE.md` / project memory.
  Reproduce with `make test`, `make test-integration`, `make
  conformance-upstream`, `make pluc-diff`, `make onchain-diff`.
