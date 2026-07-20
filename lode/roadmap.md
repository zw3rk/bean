---
type: Roadmap
title: "Roadmap — cardano-bean"
---

# Roadmap — cardano-bean

> **⚠ STALE — read §9 first.** §0–§8 below are a **2026-06-10 snapshot** and are now
> substantially out of date: the module-boundaries refactor (crypto-ffi-sodium +
> consensus) **shipped**; M5 Plutus is **999/999 conformance** with blst pairing + a
> real cost model (not "88/90 / ~45% / pairing missing"); M4 is done (M4.5 gate
> passed); the license-header CI failure in §1.3 is long fixed. Treat §0–§8 as a
> historical phase plan; the **current** gap list is **[§9 — Known gaps gating
> enforcement / mainnet](#9-known-gaps-gating-enforcement--mainnet-addendum-2026-06-15)**.

**Written**: 2026-06-10 (§0–§8); §9 addendum 2026-06-15  
**Based on**: CLAUDE.md milestones, audit `22db583`, module-boundaries-refactor plan `026898c`, ADR-0006 · 0008 · 0009 (then 10 ADRs; now 14), tech-debt ritual, conformance test harness  
**Next review**: after tech-debt sweep #3

---

## 0. Executive Summary  *(2026-06-10 snapshot — stale; see §9)*

> *Updated 2026-06-16 to current reality; the phase plans in §2–§8 below remain the
> 2026-06-10 historical snapshot — see [§9](#9-known-gaps-gating-enforcement--mainnet-addendum-2026-06-15) for the live gap list.*

cardano-bean is a Cardano node in Java 25 LTS. Milestones M1 through M4 are complete and gated (M3.5, M4.5 passed against stock cardano-node/cardano-cli oracles). M5 (Plutus phase-2) is substantially complete — **all 101 canonical Plutus builtins implemented (Flat tags 0–100, BLS12-381 via blst), UPLC conformance 999/999** (value + execution budget), CEK evaluator, real flat-format codec, ledger integration; the open gap is now an **eval / ScriptContext divergence** on real V3 scripts (`Encountered error term`; the earlier flat-decode desync is **fixed**) that keeps live phase-2 *enforcement* in monitor mode (§9.2). M6 (Preprod → Mainnet) is in progress: in-node Mithril bootstrap verify + download (ADR-0013/0014), off-heap UTxO laddering (ADR-0006/0010), Preprod/van-Rossem soaks.

The two architecture boundaries that drifted are now **restored and gated** — `crypto-ffi-sodium` (native confinement, ADR-0008) and `consensus` (ADR-0009) are real modules, enforced by `make verify-rules`. Off-heap storage is partially landed (settled block store off-disk; `RawUtxoStore` backs the live UTxO; `MmappedUtxo` superseded, pending retirement — ADR-0006/0010).

§2–§8 below are the original **2026-06-10** six-phase plan, kept for history; the current gating work is §9.

---

## 1. State as of 2026-06-10 *(historical snapshot — see §0 above and §9 for current)*

> The tables in §1.3–§1.5 are a 2026-06-10 snapshot and are **superseded**: the
> `crypto-ffi-sodium` and `consensus` modules now exist (§1.4 "Absent" is wrong, ADR-0008/0009);
> M5 is 101/101 builtins + 999/999 conformance with blst BLS pairing + a real cost model + the
> PluC/`uplc` differential oracles (§1.5 "88/90 / pairing missing / ~45% / no oracle" is wrong);
> and `make verify-rules` is green except the pre-existing tech-debt cadence (§1.3's license-header
> failure was fixed same-day). Kept verbatim only as a point-in-time record.

### 1.1 Milestones completed

| Milestone | Gates passed | Key deliverables |
|-----------|-------------|-----------------|
| **M1** Talk & follow | Preview handshake + following | Mux, N2N handshake, ChainSync, BlockFetch |
| **M2** Validating relay | Phase-1 validation | Conway snapshots, UTXO/UTXOW, rewards, native scripts |
| **M3** Block-producing SPO | M3.5: stock node adopts our blocks | KES/VRF signing, mempool, leader election |
| **M3.x** Diffuse & produce | Preview block production | TxSubmission2, pool registered on Preview |
| **M4** N2C interface | M4.5: stock cardano-cli registers BEAN pool | Unix socket, LocalTxSubmission, LocalStateQuery, LocalChainSync, LocalTxMonitor |

### 1.2 Code quality baseline

- **155 tests** across 9 modules, all passing after audit fixes (`22db583`)
- **89 audit findings** identified and resolved (21 critical, 25 warning, 43 suggestion)
- **Conformance harness** exists for 2,476 PluC test vectors — gated behind system property, not running in CI
- **Tech-debt baseline**: 153 commits since last sweep #2. **Sweep DUE** (75 new commits, threshold is 50)

### 1.3 CI gate failures

```
make verify-rules → FAIL
  ✗ missing Apache-2.0 headers (3 test files):
    plutus-uplc/.../Bls12381Test.java
    plutus-uplc/.../Secp256k1BuiltinTest.java
    plutus-uplc/.../V3BuiltinsTest.java
```

### 1.4 Architecture — CLAUDE.md vs reality

| CLAUDE.md module list | Actual module | Assessment |
|------------------------|---------------|------------|
| `cbor` | `cbor` | ✅ Matches |
| `crypto-spi` | — | ❌ Absent — collapsed into monolithic `crypto` |
| `crypto-bc` | — | ❌ Absent — BouncyCastle code in monolithic `crypto` |
| `crypto-ffi-sodium` | — | ❌ Absent — `SodiumVrf.java` in monolithic `crypto`; `--enable-native-access` blanket-granted to all modules |
| `crypto-kes` | — | ❌ Absent — `Sum6Kes.java` in monolithic `crypto` |
| `network-mux` | `network-mux` | ✅ Matches |
| `network-protocols` | `network-protocols` | ✅ Matches |
| `storage` | `storage` | ✅ Matches (block store off-disk per ADR-0006 update; UTxO heap-resident) |
| `ledger-core` | — | ❌ Absent — shared ledger abstractions not extracted |
| `ledger-conway` | `ledger-conway` | 🟡 Monolithic — also contains consensus (HeaderValidator, LeaderElection, BlockForge, FixedPoint, NonIntegral) |
| `consensus` | — | ❌ Absent — fused into `ledger-conway` + `node-app` |
| `config` | directory exists | 🟡 Not in `settings.gradle.kts` — not built as a module |
| `node-app` | `node-app` | ✅ Matches |
| `testkit` | `testkit` | ✅ Matches |
| `conformance-tests` | — | ❌ Absent |
| `plutus-uplc` | `plutus-uplc` | ✅ Added (not in CLAUDE.md module list — needs docs update) |

### 1.5 Plutus phase-2 (M5) detail

| Component | Status | Notes |
|-----------|--------|-------|
| UPLC AST (90 builtins, 8 term types) | ✅ | `plutus-uplc/UplcAst.java` |
| Textual parser + de Bruijn | ✅ | `UplcParser.java` |
| Flat format decoder/encoder | ✅ | `UplcFlatDecoder.java`, `UplcFlatEncoder.java` |
| CEK Machine | ✅ | All term forms, closures, builtin forcing, cost tracking |
| Integers + Bytestrings + Hashing | ✅ | 19 builtins |
| Crypto verify (Ed25519, ECDSA, Schnorr) | ✅ | 3 builtins |
| String builtins | ✅ | 4 builtins |
| Pairs/Lists/Constructors | ✅ | 8 builtins |
| Data builtins | ✅ | 12 builtins |
| V3 bitwise + expModInteger | ✅ | 12 builtins |
| BLS12-381 G1 operations | ✅ | 7 builtins |
| BLS12-381 G2 operations | ✅ | 7 builtins — pure Java Fp² arithmetic |
| BLS12-381 pairing | ❌ | 6 builtins guarded: `UnsupportedOperationException` |
| **Total implemented** | **88/90** | |
| Cost model | 🟡 | Flat (10000, 100) for all builtins — no per-builtin cost models |
| WitnessSet Plutus scripts | ✅ | V1/V2/V3 scripts decoded from CBOR |
| Phase2Validator bridge | ✅ | Evaluates scripts, checks results, tracks ex-units |
| ScriptDataBuilder | 🟡 | Works but TxInfo uses minimal data; address extraction just fixed (C17) |
| Conformance tests | 🟡 | Harness built, ~45% pass rate for builtin semantics (299/662), gated |
| M5.4 differential oracle | ❌ | No cross-check against PluC |
| M5.5 gate | ❌ | No validation against stock node |

---

## 2. Phase 0 — Immediate (hours)

### 2.0: Fix license headers → unblock `make verify-rules`

**Files**: `plutus-uplc/src/test/java/com/zw3rk/bean/plutus/uplc/{Bls12381Test,Secp256k1BuiltinTest,V3BuiltinsTest}.java`

```bash
# Add Apache-2.0 header to each file, then:
nix develop -c make verify-rules   # must be green
```

### 2.1: Tech-debt sweep #3 (rule 7)

```bash
n=3
git checkout -b tech-debt/$n
```

**Checklist** (from `lode/runbooks/tech-debt-ritual.md`):

1. **Dead code / TODOs** — triage every TODO/FIXME/XXX/HACK:
   ```bash
   grep -rnE "TODO|FIXME|XXX|HACK" --include="*.java" \
     cbor crypto network-mux network-protocols storage ledger-conway node-app plutus-uplc
   ```

2. **File size** — split source files over ~1000 lines:
   ```bash
   find . -name "*.java" -path "*/src/main/*" -not -path "*/build/*" | xargs wc -l | awk '$1 > 1000'
   ```
   Expected over-limit: `Builtins.java` (2,166 lines — record this as a tech-debt item in the new baseline; splitting it requires its own ADR).

3. **Tests** — coverage gaps and regression tests:
   ```bash
   nix develop -c make lint   # runs check-test-pairing.sh
   ```
   Review bean-wallet findings (owned by separate team — flag, do not fix).

4. **Dependencies** — confirm runtime deps are crypto-only (rule 10):
   ```bash
   grep -rhnE "^[[:space:]]*(implementation|api|runtimeOnly)\(" --include="*.gradle.kts" . \
     | grep -avE "test|jqwik|junit|project\("
   ```

5. **Docs** — reconcile lode/ with reality:
   ```bash
   nix develop -c make docs-check
   ```

6. **Performance** — re-check RSS/heap footprint hasn't regressed.

```bash
# Record baseline and merge
git rev-list --count HEAD > .tech-debt-baseline
git commit -am "chore: record tech-debt baseline at $(git rev-list --count HEAD) (sweep #$n)"
git checkout master && git merge --ff-only tech-debt/$n && git branch -d tech-debt/$n
```

**Verification**: `nix develop -c make tech-debt-check` reports clean (no DUE warning). `make lint` green (except bean-wallet warnings — flagged for that team).

---

## 3. Phase 1 — Module Boundaries Refactor (days)

*Per the execution plan in `lode/plan/module-boundaries-refactor.md` (commit `026898c`). Gate: Phase 0 must be complete and master clean (`git status` clean).*

### 3.0: Baseline

```bash
git checkout -b refactor/module-boundaries
nix develop -c make build test verify-rules   # must be ALL green → snapshot
```

Add two enforcement checks that will gate the refactor:

- **Dependency-direction check**: parse `build.gradle.kts` files, assert only declared edges exist (see target graph in §3.3 of the plan)
- **Native-access-scope check**: assert `--enable-native-access` appears only on `crypto-ffi-sodium` (test), `storage` (when mmap lands), and `node-app` (runtime)

### 3.1: Extract `crypto-ffi-sodium` · confine native access (ADR-0008)

| Step | Action | Verification |
|------|--------|-------------|
| 1 | Land native-access-scope check (fails — blanket ALL-UNNAMED) | Red gate — confirms the problem |
| 2 | Create `crypto-ffi-sodium` Gradle module (add to `settings.gradle.kts`, create `build.gradle.kts` with native-access on test task) | Module compiles standalone |
| 3 | `git mv crypto/.../SodiumVrf.java + SodiumVrfTest.java → crypto-ffi-sodium/.../crypto/sodium/` | File history preserved |
| 4 | Repoint VRF consumers: `ledger-conway` (temporarily) and `node-app` depend on `crypto-ffi-sodium` | Compiles |
| 5 | Remove blanket `--enable-native-access` from `buildSrc/.../cardano-bean.java-conventions.gradle.kts`; grant narrowly (crypto-ffi-sodium test, node-app run, storage future) | Native-access-scope check goes green |
| 6 | Remove bean-wallet's native-access if it has no VRF use (coordinate with wallet team) | Doc request |
| 7 | `nix develop -c make build test verify-rules` | All green |

**Verification**: Only `crypto-ffi-sodium`'s test task and `node-app`'s run task carry the flag. `crypto` module no longer links against native code. All tests pass.

### 3.2: Extract `consensus` module (ADR-0009)

**Prerequisite** — kill the back-edge (`Mempool → BlockForge.RawTx`):

| Step | Action | Verification |
|------|--------|-------------|
| 1 | Extract `BlockForge.RawTx` → standalone `RawTx` record in `ledger-conway` | `Mempool` and `BlockForge` both reference the same `RawTx`; no circular dep |
| 2 | Repoint `Mempool` + `BlockForge` to the extracted `RawTx` | Compiles; Mempool tests pass |
| 3 | Commit: `ledger-conway: extract RawTx from BlockForge, kill consensus→ledger back-edge` | Green |

**Extract consensus module**:

| Step | Action | Verification |
|------|--------|-------------|
| 1 | Land dependency-direction check (fails — `ledger-conway` has internal consensus edges) | Red gate |
| 2 | Create `consensus` module (deps: ledger-conway, crypto, crypto-ffi-sodium, storage, network-protocols, testkit) | Module skeleton compiles |
| 3 | `git mv` into `consensus` (package `com.zw3rk.bean.consensus`): `LeaderElection.java`, `HeaderValidator.java`, `BlockForge.java`, `FixedPoint.java`, `NonIntegral.java` + their tests + `LeaderElectionProperties.java` | History preserved |
| 4 | Move `node-app/.../forge/ForgeLoop.java` + `SlotClock.java` → `consensus` | `node-app` depends on `consensus` |
| 5 | Fix imports repo-wide; **drop `ledger-conway`'s temporary `crypto-ffi-sodium` dep** | `ledger-conway` no longer compiles against native — confinement payoff |
| 6 | `nix develop -c make build test verify-rules` | All green; dependency-direction check green |
| 7 | Commit | |

**Verification**: `ledger-conway` has no native dependency. `consensus` depends downward on `ledger-conway` with no back-edges. The target dependency graph holds.

### 3.3: Reconcile docs + make gates permanent

| Step | Action |
|------|--------|
| 1 | Update CLAUDE.md module table → final state (see target graph below) |
| 2 | Mark ADR-0008 + ADR-0009 status **Accepted (implemented)** |
| 3 | Run `make docs` to refresh lode/ indices |
| 4 | Wire dependency-direction + native-access-scope checks into `make verify-rules` / `make lint` |
| 5 | Document `Builtins.java` (2,166 lines) split as a separate tech-debt item |

**Target dependency graph** (end state):

```
cbor ─────────────── (leaf, no deps)
crypto ───────────── pure JVM: Ed25519, Blake2b, BLS12-381, Secp256k1, SchnorrBip340, Sum6Kes, OperationalCert
crypto-ffi-sodium ── NEW leaf: SodiumVrf only — the SOLE native-downcall module  [--enable-native-access]
storage ──────────── (mmap later → flag here when it lands, ADR-0006)
network-mux       ← cbor
network-protocols ← cbor, crypto, network-mux, testkit
plutus-uplc       ← cbor, crypto, testkit
ledger-conway     ← cbor, crypto, plutus-uplc          (pure ledger; NO native, NO consensus)
consensus ── NEW  ← ledger-conway, crypto, crypto-ffi-sodium, storage, network-protocols, testkit
                    (LeaderElection, HeaderValidator, BlockForge, FixedPoint, NonIntegral, ForgeLoop, SlotClock)
node-app          ← consensus, ledger-conway, network-protocols, storage, crypto-ffi-sodium   [native at runtime]
bean-wallet       ← cbor, crypto, ledger-conway, network-protocols   (no native)
```

### 3.4: Prove no behaviour changed

| Step | Action | Verification |
|------|--------|-------------|
| 1 | `nix develop -c make ci-local` | All green on refactor branch |
| 2 | Re-run M3.5 gate: forge a block with bean, stock cardano-node adopts it on Conway devnet | Stock node accepts our block |
| 3 | Re-run M4.5 gate: stock cardano-cli submits tx through bean's N2C socket | Tx accepted, diffused, lands on-chain |
| 4 | Confirm scoped `--enable-native-access`: no native-access warnings from modules that shouldn't have it; node still loads libsodium VRF at runtime | |
| 5 | Merge to master (no `--force`) | |

---

## 4. Phase 2 — M5 Completion (days to weeks)

*Gated on Phase 1 (module refactor). Module boundaries must be stable before adding the remaining M5 pieces.*

### 4.0: BLS12-381 pairing (6 builtins)

**Current state**: `millerLoop`, `mulMlResult`, `finalVerify`, `g1VerifyAggregate`, `g2VerifyAggregate`, `ggVerifyAggregate` throw `UnsupportedOperationException`.

**Options**:

| Option | Effort | Risk | Description |
|--------|--------|------|-------------|
| A | 3–5 days | Medium | Complete the pure Java Miller loop + final exponentiation (Fp¹² tower arithmetic already drafted). Needs thorough testing against reference vectors. |
| B | 1–2 days | Low | Integrate `blst` native library via FFM in `crypto-ffi-sodium`. Wraps proven C library. Requires blst in nix shell. |

**Decision needed**: owner selects option.

### 4.1: Conformance test suite

1. Set `pluc.conformance.dir` in `plutus-uplc/build.gradle.kts` to point at PluC data directory (`~/Projects/zw3rk/pluc-claude-code/data/conformance-tests/uplc/evaluation/`)
2. Run full suite, triage failures into categories:
   - **Parser gaps**: `case` statement support (121 failures)
   - **Format mismatches**: trailing whitespace, builtin name casing, de Bruijn conventions
   - **Evaluator bugs**: check each failure individually
3. Fix all failures; target 100% pass rate or document remaining gaps
4. Gate in CI: `make test` must include conformance suite
5. **M5.4 differential oracle**: cross-check results and ex-unit budgets against PluC for all vectors

### 4.2: M5.5 gate — live Plutus validation

1. Start a stock cardano-node on Preview (already running via `make oracle`)
2. Query recent blocks containing Plutus transactions
3. Decode witness sets with our extended `WitnessSet` decoder
4. Evaluate scripts with `Phase2Validator`
5. Verify: our evaluation produces the same valid/invalid classification as the stock node
6. If any mismatches: triage and fix

### 4.3: Complete ScriptContext

Current `buildTxInfo` constructs minimal data. Remaining:
- Full multi-asset `Value` encoding (ADA + native tokens)
- All 11 TxInfo fields: `dcert`, `wdrl`, `validRange`, `signatories`, `redeemers`, `data`
- Proper address encoding (payment credential + staking credential)
- Reference script resolution from inputs

### 4.4: Schnorr BIP340 via native libsecp256k1

CLAUDE.md calls for native libsecp256k1 via FFM (not pure-Java BouncyCastle). Add `libsecp256k1` to nix shell, wire via FFM, replace current implementation.

### 4.5: Per-builtin cost models

Replace flat `(10000, 100)` cost with per-builtin cost model parameters from protocol parameters. Wired through `CostModel.java` → `CekMachine.java` → `Builtins.java`.

---

## 5. Phase 3 — Off-Heap Storage (weeks)

*Gated on Phase 2 (M5 complete). Owner-gated per ADR-0006.*

### 5.0: Design phase

This is milestone-scale infrastructure work requiring its own design process and ADRs.

**Already done** (ADR-0006 update):
- Settled block store (`ImmutableDb`) keeps block bytes off-heap, reads from disk on demand. Heap bounded by block count, not byte size.

**Remaining**:

| Component | Current | Target |
|-----------|---------|--------|
| UTxO map | `HashMap<Input, UtxoEntry>` on heap (~24 GB for mainnet) | `MemorySegment` over `FileChannel.map` (FFM), confined to `storage` module |
| LedgerDb diff history | `Deque<LedgerDiff>` on heap | Keep last k diffs on heap; rest persisted |
| Block file indices | `ImmutableDb` heap index (offset + length per block) | `MemorySegment` mmap'd index file |

**Key constraints**:
- `--enable-native-access` stays confined to `storage` and `crypto-ffi-sodium`
- Must not change the public API (existing tests as safety net)
- Snapshot loading (`SnapshotLoader`) already uses `MemorySegment` for Mithril data — that path is the model

---

## 6. Phase 4 — M6: Preprod → Mainnet (weeks)

*Gated on Phase 3 (off-heap storage). Without mmap'd UTxO, mainnet sync OOMs.*

### 6.0: Preprod

1. Full Preprod sync with validation (phase-1 + phase-2)
2. Cross-check UTxO, stake distribution, and protocol parameters against stock node oracle
3. Run as a validating relay on Preprod for ≥1 epoch
4. Monitor memory, CPU, disk, and network metrics

### 6.1: Mainnet

1. Snapshot-based bootstrap (Mithril Conway snapshot)
2. Full Mainnet sync with validation
3. Cross-check every aspect against stock node oracle
4. Long-running soak test (minimum 1 epoch, ideally 2+ for full epoch transition)

---

## 7. Ongoing Obligations

Tasks that run continuously regardless of phase:

| Obligation | Rule | Frequency |
|------------|------|-----------|
| Tech-debt sweep | Rule 7 | Every 50 commits |
| TDD (red-green-refactor) | Rule 0 | Every change |
| Regression test per bug | Rule 9 | Every bug fix |
| No attribution trailers | Rule 13 | Every commit |
| Apache-2.0 headers | Rule 14 | Every new file |
| Update lode/ on behaviour change | Rule 2 | Per change |
| Crypto only from libraries | Rule 10 | Per crypto change |

---

## 8. Summary

| Phase | Name | Gate | Effort | Blocks |
|-------|------|------|--------|--------|
| **0** | License headers + tech-debt sweep | none | hours | Phase 1 |
| **1** | Module-boundaries refactor | Phase 0 clean master | days | Phase 2 |
| **2** | M5 completion | Phase 1 merged | days–weeks | Phase 3 |
| **3** | Off-heap storage | Phase 2 complete, owner decision | weeks | Phase 4 |
| **4** | M6 Preprod → Mainnet | Phase 3 complete | weeks | — |

**Immediate next action**: Phase 0.0 — add Apache-2.0 headers to 3 test files, verify `make verify-rules` green.

---

<a id="9-known-gaps-gating-enforcement--mainnet-addendum-2026-06-15"></a>

## 9. Known gaps gating enforcement / mainnet (addendum 2026-06-15)

*This addendum records the cross-cutting gaps that gate validating-relay enforcement
and mainnet readiness, surfaced while landing the in-node Mithril snapshot
verification (ADR-0013). §0–§8 above predate the M5/consensus progress and are stale;
treat this section as the current gap list. Each item is owned by a separate work
stream — listed here so they are tracked, not to claim them.*

> **STATUS 2026-06-27 — the enforce frontier is TESTNET-COMPLETE.** All three follow-path
> layers are now default-on with synthesize-first accept-side gates discharged + kill-switches:
> **header + phase-1** flipped 2026-06-23 (§9.1), **phase-2** flipped 2026-06-27 (§9.2, the HE-C6
> flip — see `lode/reports/2026-06-27-phase2-enforce-flip-hec6.md`). The remaining enforce residue
> is **mainnet** (HE-E5 monitor soak → HE-E6 per-layer flip), gated on off-heap UTxO landing — a
> separate M6 work stream — and the belt-and-suspenders live multi-epoch follows (owner-gated).

### 9.1 Header-validation **enforcement** flip (CONS-1 / G1 → G3) — FLIPPED 2026-06-23

Header **+ phase-1** enforce is now **DEFAULT-ON** (`NodeConfig`: `BEAN_ENFORCE_VALIDATION`
defaults true; `--monitor` / `=0` is the kill-switch). `FullNodeMain`'s `HeaderMonitor` rejects a
divergent followed header (single-peer halts; multi-peer `PeerHeaderValidator` de-peers to a valid
chain), and the phase-1 `BlockValidator` rejects a divergent block.

The G1 gate — header validation was 100 %-divergent past the first epoch boundary — was
**root-caused + fixed** (`d2ddc509`): the follow loop re-delivers blocks (catch-up→live overlap),
and re-folding **double-counted** VRF into the evolving/candidate nonce; a `lastFoldedSlot`
idempotency guard fixes it (regression `Regression_nonce_duplicate_block_double_fold`). The
accept-side is discharged offline (synthesize-first, runbook §0.1): `SyntheticEnforceSoakIT`
(production `HeaderMonitor` in enforce mode over settled boundaries + injected duplicate
re-delivery — 40 622 Preview headers / 12 boundaries / 1 082 dupes / 0 false-rejects) +
`GenesisVrfReplay` (all ~296 preprod + preview boundaries, 0 VRF failures) + the live oracle-match
runs (Preprod e293→tip incl. the PV10→PV11 hard fork; Preview boundaries; 0 header divergences).

- **Residual (belt-and-suspenders, not a gate):** a live multi-epoch enforce follow on both
  networks — the real-time-network residue per runbook §0.1; owner/infra-gated. Mainnet stays
  gated on off-heap UTxO (HE-E5/E6).
- **Mainnet header soak (HE-E5, 2026-07-20).** The synthesize-first form is built:
  `SyntheticMainnetEnforceSoakIT` drives the production `HeaderMonitor` in enforce mode over a real
  mainnet ImmutableDB (mainnet magic/k=2160/Byron-prefix schedule/21600-slot chunks) — **opt-in,
  operator-gated** (real KES/VRF/opcert crypto is the non-synthesizable residue; no mainnet DB on the
  dev box, so **not yet run** on real mainnet history). The **offline** half is **green**:
  `SyntheticMainnetEtaPredicateTest` proves the mainnet epoch schedule + ⌈4k/f⌉ window and **η
  idempotency across ≥3 mainnet boundaries** under duplicate/out-of-order re-delivery (0 false-reject
  predicate holds by construction). **FINDING:** the same test reproduces the **#198** class at
  mainnet params — `HeaderMonitor`'s forward-only guard (`HeaderMonitor.java:290`, no `rollbackTo`)
  **corrupts η(next) under a candidate-window reorg with a divergent sibling**, which on mainnet
  would false-reject every enforce-mode header from the next boundary; the `GenesisVrfReplay.State`
  undo-log fixes it. **Before HE-E6 header enforce, port the undo-log to `HeaderMonitor`** (or run
  mainnet header enforce only on the rollback-correct multi-peer `PeerHeaderValidator` path). See
  `lode/runbooks/enforcement-flips.md` §5.1 + the #198 RCA §"Same-class exposure".
- **Refs:** `lode/runbooks/enforcement-flips.md` §2.1, §5.1; `lode/research/crypto/praos-nonce.md`;
  `lode/reports/2026-06-16-oracle-match-validation.md`;
  `lode/reports/2026-07-18-leios-ep17-eta-divergence-rca.md`.

### 9.2 M5 phase-2 live divergence — now an eval (ScriptContext) gap, not flat decode

**Updated 2026-06-16 (re-checked against the live preprod gov soak).** The earlier
`unknown term tag 12/10` **flat-decode desync is FIXED** — the builtin-flat-tags +
`mkNilData` typed-list + real-wire-format rewrite resolved it. Current preprod gov
soak (darwin-1, PV10, `/tmp/bean-gov-preprod12.log`): **0× `unknown term tag`**;
confirmed on a real V3 SPEND script (txid `b760df3f`) that decodes cleanly (UPLC
1.1.0, no desync). The Babbage+ collateral ada-only balance fix also landed
(`d2d873ec`), so those cascades are gone too.

The **dominant live divergence was eval, not decode**: `Encountered error term` on
**V3 SPEND, ≈10010×** in that soak — the script decoded and evaluated, then hit the
validator's `error` path even though the node accepted the tx (`is_valid=true`).
**Root-caused 2026-06-16 via the ctxdump field-diff on `b760df3f`** (the documented
forensics): the whole TxInfo matched the node, but bean's V3 `SpendingScript`
scriptInfo carried `Maybe Datum = Nothing` where the node has **`Just <datum>`** — bean
was dropping the spent output's datum (both inputs were datum-**hash** outputs whose
value is in the witness datums). The canonical `uplc` evaluator confirmed the error is
the datum (it errors on bean's `Nothing`-datum context).

**Already fixed on master (`af0a6c22`)** — `scriptInfoV3` now reuses
`resolveSpendingDatum`, which matches Conway's rule exactly. The rule had flip-flopped
twice (`7c223f4b` made it hash-only/`Nothing`-for-inline; `af0a6c22` reverted), so it
is now **settled against upstream**: Conway's `AlonzoEraUTxO ConwayEra` sets
`getSpendingDatum = getBabbageSpendingDatum` = `strictMaybeToMaybe (txOut^.dataTxOutL)
<|> witnessByHash` → **`Just` for inline AND hash datums, `Nothing` only for a no-datum
output**. The earlier "inline → `Nothing`" reading (and ctxdump's stale code comment)
was the misdiagnosis; bean's `resolveSpendingDatum` (inline → Just; else hash → Just;
else null) is byte-faithful to `getBabbageSpendingDatum`. The **live soak
(`b93684497`, 07:43) predates the fix (`af0a6c22`, 09:01)** — that is why its log still
shows ≈10010×.

- **Mechanisms discharged OFFLINE (2026-06-24, HE-C4).** The §9.2 gate's *mechanisms* are
  now confirmed on master by three green offline oracles + the per-class regressions — the
  synthesize-first discharge of "≈10010× → ~0 + tails → 0":
  - **onchain-diff** — CEK eval byte-exact + budget-exact vs canonical `uplc` on ~150 real
    on-chain scripts (`bothOk`, `budgetMismatch=0`; the only residue is PluC's own
    C-recursion limit, where bean matches canonical `uplc`).
  - **`TranslationGoldenTest`** — bean's ScriptContext is byte-exact per-field against
    cardano-ledger's translation golden on **100 real Conway txs** (the regression gate that
    pins the ≈10010× *datum* mechanism, plus V1/V2 TxId wrapping, B-stage fields).
  - **`Phase2RejectCorpusTest`** — the is_valid=false (reject) direction.
  - 10 per-class regressions: datum (`af0a6c22`), multi-mint (the `HEAD_LIST`-on-MINT class),
    serialiseData canonical CBOR, V1/V2 TxId, validRange slot→POSIX, ref-script resolution.
- **HE-C5 (contiguous-traffic AGGREGATE) — DISCHARGED 2026-06-27; HE-C6 FLIPPED.** The unblock
  foreseen here ("per-PV cost-model loading enabling a from-genesis differential") was taken:
  per-epoch deployed cost models (`EpochCostModelTable`) + enacted PV (`EnactedProtocolVersion`)
  turned the from-genesis replay from a *false* oracle into a **true** one. The all-era
  from-genesis soak is **byte-exact** — `safeDirection=0, dangerous=0, threw=0` over **5.7M
  redeemers / 3,625,313 script txs** across Alonzo+Babbage+Conway (preprod, full history) —
  surfacing + fixing **11 real phase-2 bugs**, each regression-pinned. So **block-path phase-2
  enforce is now default-on under the enforce posture** (alongside header + phase-1), overridable
  per-layer via `-Dcardano.bean.phase2.enforce`; the mempool still enforces phase-2 independently.
  The windowed form (Preview A6 + preprod, ~14 k blocks, 0 div) stands as additional confirmation.
  Residual belt-and-suspenders (not a gate): a Preview from-genesis confirmation + a live
  multi-epoch enforce follow. Report:
  `lode/reports/2026-06-27-phase2-enforce-flip-hec6.md`; runbook
  `lode/runbooks/enforcement-flips.md` §2.3.
- **Refs:** `af0a6c22`; upstream `Cardano.Ledger.Babbage.UTxO.getBabbageSpendingDatum`
  + `Cardano.Ledger.Conway.UTxO` (`getSpendingDatum = getBabbageSpendingDatum`);
  `lode/runbooks/phase2-divergence-forensics.md`;
  `lode/reports/2026-06-24-phase2-finish-offline-oracles.md`.

### 9.3 (tracked elsewhere) `--producer` G1c rewards

The block-producer spine (`--producer`) is feature-complete; the remaining
**reward-calculation (G1c)** + the G1 soak gate + G3 enforce flip are tracked in the
producer work stream — listed here only for completeness; not part of the
Mithril/genesis-sync stream.
