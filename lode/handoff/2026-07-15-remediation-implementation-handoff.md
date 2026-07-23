---
type: Report
title: "Remediation implementation handoff (for opus-4.8) — integrated 2026-07-15 code+security reviews"
date: 2026-07-15
---

# Remediation implementation handoff — for opus-4.8

> **Historical implementation registry.** This was the work order used to build the July 2026
> remediation train. It is preserved for finding IDs, provenance, and acceptance criteria; it is not
> a current queue. The integration outcome and remaining owner-gated work are recorded in the
> [remediation landing handoff](2026-07-16-remediation-landing.md).

**Purpose.** This is the single actionable work order for implementing and fixing **all** findings from the
two 2026-07-15 reviews. It merges and de-duplicates them into one canonical registry, assigns each finding
an implementation workstream, and gives per-finding file anchors, a fix approach, and an acceptance test.
An implementing agent (opus-4.8) should be able to work top-to-bottom from this file.

**Reviewed commit:** `03b2663282e220e3631571de6c85f2635416630a` (both reviews). Verify anchors against this
commit before editing — later commits may shift line numbers.

**Source reviews (read for full evidence & rationale):**
1. [2026-07-15 code, security & functional-state review](../reports/2026-07-15-code-security-review.md) —
   IDs `STATE-01`, `POOL-01/02`, `CBOR-01..05`, `AUTH-01`, `DOS-01`, `CLOUD-01`, `KEY-01/02`, `NET-01`,
   `API-01`, `BOOT-01`, `STORE-01`, `IMM-01`, `SENTRY-01`, `CRYPTO-01`, `GOV-01`, `TEST-01`, `OPS-01`.
2. [2026-07-15 deep code + security review (excluded-modules pass)](../reports/2026-07-15-deep-code-security-review.md) —
   IDs `LED-1..11`, `PLUTUS-1..5`, `LOWLVL-1..16`, `WALLET-1..10`, `INDEX-1..8`, `CLOUD-1..4`.
3. Prior context: [2026-07-13 node/relay/sentry review](../reports/2026-07-13-node-relay-sentry-deep-review.md)
   (its `FOLLOW/DIFF/RELAY/SENTRY` headline defects were fixed on master before this commit — do **not**
   re-open them), and the [2026-07-03 security audit](../reports/2026-07-03-security-audit/README.md)
   (historical low-risk catalogue; honour its fixed/superseded notes).
4. Pickup note: [2026-07-15 code-security-review handoff](2026-07-15-code-security-review.md).

**The two reviews are complementary, not contradictory.** They independently converged on the same core
(evict-before-validate, phase-2-under-monitor, the Plutus CBOR over-allocation, the coordinator content-ID
gap, the `HdWallet.toString()` key leak, mutable-provider crypto, index/WS budgets, mutable value-object
aliases). Each also found what the other missed: the code-security review has the consensus-decode
strictness family (`CBOR-*`), Byron auth, Mithril budgets, governance, storage-metadata and the red-gate
audit; the deep review has the σ/reward correctness cluster (`LED-2/6/7/8/9/10`), the non-standard wallet
derivation (`WALLET-2`), the native `Arena` leak (`LOWLVL-2`) and the deep-rollback/settler race
(`LOWLVL-3`). This handoff carries the union.

---

## Working agreements (non-negotiable — from `CLAUDE.md`)

1. **TDD, red-first.** For every fix, write the failing test(s) first (positive + negative), then the
   minimal fix, then refactor under green. A bugfix additionally gets a regression test at
   `…/test/…/regression/Regression_<issue>_<slug>.java` whose failing commit precedes the fix commit.
2. **Never weaken a test to match code** without explicit owner approval + a written rationale.
3. **No consensus-enforcement flip on the strength of a review.** Every `CBOR-*`, `AUTH-01`, `LED-*`
   accept/reject change must be gated by **reject-side differentials against the pinned cardano-node /
   cardano-ledger oracle** before it can enforce. Land the strict decoder in **monitor/log-divergence
   mode first**; flip to reject only after a zero-false-reject soak (see `lode/runbooks/enforcement-flips.md`
   and the "Synthesize soaks" discipline in `CLAUDE.md` — replay settled history through the production
   path offline instead of a wall-clock live run where possible).
4. **Keep state-correctness fixes atomic and separate** from the broad `StrictCbor` / immutable-value-type
   refactors, so each can be reviewed and landed independently.
5. **Work in a feature worktree**, never on `master`. Commit proactively per concern; do not push/merge to
   master without an explicit ask. `nix develop -c make verify-rules` must be green (note the currently-red
   gate under `G1/TEST-01`).
6. **All work through the nix shell / Makefile:** `nix develop -c make <target>`, `nix develop -c gradle
   <module>:check`. Never invoke `gradle`/`java`/`javac` directly.

---

## The functional-state north star (why several findings share a root)

Multiple HIGH findings (`STATE-01`, `POOL-01`, `LED-2`) share one root cause: **methods that decide while
mutating**. The remediation target is a **pure decision/delta core with an explicit atomic commit
boundary** — decode+validate into an immutable delta, *then* apply it to the mutable/off-heap store. This
does **not** mean copying the whole ledger/UTxO per block.

```text
BlockTransition.evaluate(LedgerSnapshot, DecodedBlock) -> Either<BlockError, LedgerDelta>
MempoolTransition.admit(MempoolSnapshot, CandidateTx)  -> Either<Reject, AdmissionDelta>
```

- `LedgerDelta` = UTxO puts/deletes + stake/cert/gov/pot changes + new point (a delta, not a full copy).
- The mutable store applies the delta **only after** all validation succeeds; rollback stores typed
  **inverse deltas**, not `Runnable` closures.
- Model the journal state as `Idle | Open(point, deltaBuilder)` so a nested/abandoned frame is
  **unrepresentable** (kills `STATE-01`'s overwrite-the-undo-frame bug by construction).

Workstream A implements the containment fixes now and lays the first slice of this core; Workstream G2
generalises it. Do not attempt the whole rewrite up front.

---

## Canonical finding registry (merged, de-duplicated)

`Src`: `CSR` = code-security review, `DEEP` = deep review, `both` = independently found by both.
`V`: ✅ reviewer re-verified line-by-line at `03b266328`; ◑ source-review-cited (quoted, re-confirm before fix).
Anchors are `file:line` at `03b266328`.

### Workstream A — State integrity (do FIRST; behind fault-injection / pure-model invariant tests)

| ID | Canon | Src | V | Sev | Anchor(s) |
|----|-------|-----|---|-----|-----------|
| A1 | STATE-01 | CSR | ◑ | HIGH | `LedgerStateTracker.java:161-220`, `LedgerState.java:1871-1885`, `NodeFollower.java:1277-1323`, `CompositeBlockSink.java:35-43` |
| A2 | POOL-01 = DEEP LED-3 | both | ✅ | HIGH | `Mempool.java:662-687,1329-1345` |
| A3 | DEEP LED-2 | DEEP | ✅ | MED (σ) | `LedgerState.java:248-282`, `StakeDelegationCerts.java` (bucketing) |

- **A1 — single-peer block apply is not atomic across chain + sinks.** `LedgerStateTracker.applyBlock`
  opens the undo frame and mutates epoch state / block counts (`beginBlock`→`advanceEpochTo`→`recordBlock`)
  **before** decoding the body; on a decode/sink throw, `NodeFollower` rolls back `ChainDb` but never calls
  `ledger.rollbackTo(parentPoint)`, and `beginBlock` overwrites the still-open frame on retry, destroying
  the inverse ops. `CompositeBlockSink` has no compensation if a later sink throws after an earlier one
  committed. **Live only on the single-peer fallback** (`--target` without `--peers`); the multi-peer
  producer path (`ReorgCoordinator.java:101-141`) already rolls both back. **Fix:** (immediate containment)
  make each stateful sink self-roll-back in `catch`; make `LedgerState.beginBlock` **reject a nested open
  frame**; have `NodeFollower` compensate the composite before rolling back `ChainDb`, and call
  `ledger.rollbackTo(parent)` on the ledger too. (Structural) move toward the `prepare()/commit()/compensate()`
  transactional `BlockSink` in the north-star section. **Acceptance:** fault-injection test injecting a
  throw after *each* sink and after each decode/mutation step → chain tip **and every ledger-state digest**
  unchanged after failure, clean retry produces the identical state as a no-fault apply.
- **A2 — mempool eviction before validation (unauthenticated eviction primitive + stale overlay).**
  `admit` calls `evictToFit(tx.size())` (`Mempool.java:662`, removes oldest held txs at `:1335`) **before**
  `validate(tx)` (`:671`); a rejection returns without restoring the evictions, and the working overlay is
  not repaired (a later child can spend an evicted parent's output). **Fix:** make admission a pure decision
  over a snapshot — validate against a candidate overlay **before** eviction; on reject, be **bit-for-bit
  state-preserving**; compute the full survivor set (incl. dependent descendants), rebuild the overlay, and
  publish membership+overlay+bytes+metadata together. Prefer hard-reject / fee-per-byte replacement over
  FIFO displacement. **Acceptance:** pure-model regression — (i) an invalid admission cannot evict any held
  tx; (ii) an evicted parent cannot remain resolvable in `working`; (iii) after any random
  admit/reject/evict/remove/revalidate sequence, `working` equals a fresh replay of the held set.
- **A3 — `applyStakeCerts` applies certs grouped-by-kind, not in tx order → σ divergence.** Registrations
  run before deregistrations regardless of wire order (`LedgerState.java:248-282`; the decoder buckets by
  kind). Intra-tx `[dereg C, reg C]` ends with C **unregistered** in bean (vs registered on-chain) → C's
  stake drops from the next frozen mark → σ under-count (the #158/#159 marginal-leadership class);
  `[pool_retirement P, pool_registration P]` reaps P. **Fix:** carry the ordered `Certificates.certs()`
  (as `CertState.applyCertificates` already does) into `applyStakeCerts` and fold per-cert in tx order.
  **Acceptance:** a synthetic ground-truth test (per `CLAUDE.md` "Synthetic ground truth") with both
  intra-tx orderings, asserting the post-state registration/delegation/deposit set and the resulting σ.

### Workstream B — Consensus acceptance / decode strictness (behind oracle reject-differentials; monitor-first, no enforce flip)

| ID | Canon | Src | V | Sev | Anchor(s) |
|----|-------|-----|---|-----|-----------|
| B1 | CBOR-01 | CSR | ◑ | HIGH | `ConwayBlockBody.java:94-111` |
| B2 | CBOR-02 (+ DEEP LED-4, LED-11) | both | ✅ | HIGH | `CborReader.java:91-103`, `ConwayTx.java:1037-1039,1093-1097,1283-1318,354/372/404`, `ConwayOutputCodec.java:322-353`, `LedgerValidator.java:551-558` |
| B3 | CBOR-03 | CSR | ◑ | HIGH | `ConwayOutputCodec.java:212-245,299-340`, `ConwayTx.java:315-399` |
| B4 | CBOR-04 | CSR | ✅ | HIGH | `ConwayOutputCodec.java:181-209` (+ `referenceScriptSize` 83-112) |
| B5 | CBOR-05 | CSR | ◑ | HIGH | `ConwayTx.decodeTransaction` (`:81-87`) |
| B6 | AUTH-01 | CSR | ✅ | HIGH | `LedgerValidator.java:919-927`, `ConwayTx.java:1213-1217` |
| B7 | DEEP LED-6 | DEEP | ✅ | MED | `LedgerState.java:1298-1300,1391-1396` vs `:513-518` |
| B8 | DEEP LED-7/8 | DEEP | ◑ | MED | `LedgerState.java:428-459,1322-1337,1571-1583`, `StakeSnapshots.java:126-130` |
| B9 | DEEP LED-9 | DEEP | ✅ | MED (mainnet-genesis only) | `Rewards.java:94-103`, `RewardsCalculator.java:85,134` |
| B10 | DEEP LED-10 | DEEP | ◑ | MED | `LedgerValidator.java:1244-1251` |
| B11 | DEEP LED-5 | DEEP | ◑ | LOW-today | `LedgerValidator.java:226-232` |
| B12 | GOV-01 | CSR | ◑ | MED | `RatifyLoop.java:49-53,129-172`, `FullNodeMain.java:1484-1542` |

- **B1 — parallel block vectors not checked for equal length / valid indices.** `ConwayBlockBody` decodes
  bodies/witnesses/aux/invalid independently, substitutes an empty witness map when the witness vector is
  short, ignores extra witnesses, never rejects out-of-range aux/invalid indices. **Fix:** require exact
  body==witness cardinality and validate all aux/invalid indices in `[0, txCount)` before decoding any tx,
  on both 3-segment (pre-Alonzo) and 4-segment shapes. **Acceptance:** reject vectors for short/long
  witness lists, duplicate/`==count`/narrowed indices; differential vs node deserialization.
- **B2 — unsigned reads + narrowing bypass integer domains.** `readUInt()` returns negative for ≥2⁶³;
  redeemer tag/index read with unchecked `(int)`; ExUnits summed with unchecked `+=` (overflow/negative can
  bypass the max); mint quantities reject only zero (must be signed non-zero Int64 — this is **DEEP LED-4**);
  tx input index above `uint .size 2`; validity-interval slots ≥2⁶³ read as "unconstrained" (**DEEP LED-11**);
  small discriminants narrowed before their domain is established (a large uint's low bits aliasing a tag).
  **Fix:** add domain-specific readers to the `cbor` module — `readUInt16Exact`, `readUInt32Exact`,
  `readUInt63`, `readSmallTag(max)`, `readPositiveCoin`, `readNonZeroInt64` — and use `Math.addExact`/
  `BigInteger` for totals. This is the first concrete slice of the `StrictCbor` library (G2). **Acceptance:**
  per-domain accept/reject vectors + a differential on the ExUnits-sum-overflow case.
- **B3 — Conway map/field grammar not enforced.** Duplicate policy/asset keys accepted and summed
  (`ConwayOutputCodec.merge`); missing-required TxOut keys defaulted to empty address / zero value; required
  body keys 0/1/2 not presence-tracked; present-but-empty certificates/withdrawals/mint/etc. accepted;
  donation `0` accepted where key 22 is `positive_coin`. **Fix:** one **strict schema decoder** tracking
  seen keys + required fields, an explicit unknown-key policy, and per-field non-empty/domain validators;
  table-drive from the pinned CDDL / `lode/research/fuzzing/conway-tx-surface.md` where feasible. **Acceptance:**
  reject vectors for each required/non-empty/no-duplicate rule, differential vs node.
- **B4 — reference scripts fail open.** `decodeReferenceScript` catches every `RuntimeException` →
  `RefScript.NONE` (`:203-208`) and maps unknown types to `null` (native-ish), so a malformed/unknown
  ref-script silently disappears from phase-2 resolution **and** the min-fee surcharge (`referenceScriptSize`
  returns 0 on malformed) — turning a decode failure into a different, lower-fee tx. **Fix:** require array
  arity 2, exact type in 0..3, type-appropriate payload, complete inner-CBOR consumption, successful
  native-script parse; **never** translate a decode error to absence. **Acceptance:** reject vectors for
  bad arity / unknown type / truncated payload; a fee-surcharge differential.
- **B5 — standalone tx envelope arity is advisory.** `decodeTransaction` uses `n>=4` only to gate `is_valid`,
  never requires `n∈{3,4}` nor that consumed elements == declared header count; N2C/direct mempool callers
  reach this (N2N already rejects). **Fix:** require exact era arity, reject indefinite envelopes unless the
  reference accepts them, require consumed==declared; keep Conway→Dijkstra reshaping **after** strict decode.
- **B6 — Byron inputs unauthenticated (HIGH).** A spent input whose `paymentCredential()` is `null` (Byron)
  is skipped from required keys (`LedgerValidator.java:924-927`) and bootstrap witnesses are consumed
  unverified (`ConwayTx.java:1213-1217`) — a Byron UTxO spends with no signature check. Reachable on
  **from-genesis mainnet** replay (Byron era). **Fix:** implement bootstrap-witness structure + verification
  (address reconstruction from pubkey+chaincode+attributes, Ed25519 over the tx id); until then **fail
  closed** on any tx spending a Byron-addressed UTxO. **Acceptance:** a real Byron positive vector +
  forged/missing/other-key negatives against a node oracle.
- **B7 — rewards to deregistered accounts credited, not routed to treasury (DEEP LED-6).**
  `applyRewardUpdate` (`:1298`) and the proposal-deposit refund (`:1391`) credit unconditionally, while
  `reapRetiredPools` (`:513-518`) correctly does registered-else-treasury — a same-file inconsistency and a
  divergence from cardano-ledger `applyRUpd` (unregistered rewards → treasury; a delegator deregistering
  between go-freeze and boundary is common). **Fix:** apply the registered-else-treasury branch in both
  reward-credit paths. **Acceptance:** synthetic ground-truth reward test with a mid-epoch deregistration,
  asserting the treasury/reserves deltas and the reward map.
- **B8 — no per-snapshot pool params (retiring-pool distribution + reward params) (DEEP LED-7/8).**
  `poolDistributionForEpoch` filters by the **live** `registeredPools` (`:1571`) and `reapRetiredPools`
  removes immediately (`:521`), so a pool retired *into* an epoch whose stake is still in that epoch's `set`
  drops from bean's distribution (node keeps it electable via the snapshot's own `ssPoolParams`);
  `putPoolParams` overwrites the reward-frozen params in place (`:428`) so a mid-epoch cost/margin/pledge
  change is used a boundary early. **Fix (one structural change covers both):** freeze per-pool VRF/params
  with each `StakeSnapshot`. **Acceptance:** synthetic snapshot with a boundary-retiring pool + a mid-epoch
  param change; assert the electable set and the reward pots.
- **B9 — `apparentPerformance` missing the `d≥0.8⇒1` cap (DEEP LED-9).** `Rewards.apparentPerformance`
  (`:98-103`) computes `beta·activeStake/poolStake` with no `d` cap; cardano-ledger returns 1 when `d≥0.8`.
  **Narrow scope: only from-genesis mainnet early-Shelley epochs (~208-221); inert on d=0 nets.** **Fix:**
  thread `d` into `apparentPerformance`, return `Ratio.ONE` for `d≥4/5`. **Acceptance:** mainnet early-Shelley
  reward-replay differential (guard behind the `setDecentralisation` seam).
- **B10 — double `poolDeposit` for two registrations of the same pool in one tx (DEEP LED-10).** The
  conservation loop (`:1244-1251`) adds `poolDeposit` per `PoolRegister` not in the **pre-tx** `certState`;
  `[pool_registration P, pool_registration P]` (valid: second is a re-reg, charges nothing) is double-charged
  → `ValueNotConserved` false-reject. **Fix:** track tx-internal registered pool ids in a local set while
  looping. **Acceptance:** a reject differential on the double-registration tx.
- **B11 — `applyBlockTransaction` overrides the block's `is_valid` with bean's phase-2 verdict (DEEP LED-5).**
  `:229` `if (!blockTx.valid() || !phase2.valid()) applyInvalid(...)`. Only the monitor `BlockValidator`
  calls this today (throwaway overlay), so no live corruption — but a bean-side phase-2 false-negative
  cascades spurious `BadInputsUTxO`, and any future real-state caller inherits a silent consensus divergence.
  **Fix:** honour `blockTx.valid()` for the state transition; report `phase2.valid()!=blockTx.valid()` as a
  monitor signal only (behind an explicit enforce flag).
- **B12 — recurring RATIFY/ENACT incomplete & opt-in (GOV-01).** `RatifyLoop` treats committee-term /
  withdrawal gates as true (`:49-53`) and `enactInto` changes only pparams/HF version (`:161-172`) — treasury/
  committee/constitution actions recorded enacted without applying their transition; gated by
  `-Dcardano.bean.ratify.enact`. **Fix (containment):** do not allow public-producer enforce until every gov
  action has a typed pure transition + epoch-by-epoch differential evidence. **Model** RATIFY/ENACT as
  `GovState -> GovEvent -> Either<Failure, GovDelta>` applied at the same atomic boundary as other ledger
  changes; replace the system-property gate with a validated `EnforcementPosture` value.

### Workstream C — Adversarial-input / DoS (bound hostile work)

| ID | Canon | Src | V | Sev | Anchor(s) |
|----|-------|-----|---|-----|-----------|
| C1 | DOS-01 = DEEP PLUTUS-1 (+ PLUTUS-3) | both | ✅ | HIGH | `BuiltinCbor.java:412-423,471-483`, `ExMemory.java:168`, `Phase2Validator.java:174`, `DeepStack.java:69` |
| C2 | POOL-02 = DEEP LED-1 | both | ✅ | HIGH | `Mempool.java:1204,1255`, `Phase2Validator.java:165`, `LedgerValidator.java:225,825` |
| C3 | DEEP PLUTUS-2 | DEEP | ✅ | MED (consensus) | `BuiltinBitwise.java:93-94,112-113`, `UplcFlatDecoder.java:215` |
| C4 | NET-01 = DEEP INDEX-1/2/6 | both | ✅ | MED (INDEX-1: crit-dos) | `WebSocketFraming.java:112-135`, `OgmiosWebSocketServer.java:113-125,189-233,430-465`, `JsonParser.java:51-107` |
| C5 | API-01 = DEEP INDEX-4/5 | both | ◑ | MED | `BeanIndexMain.java:355-391,3430-3465`, `JdkHttpTransport.java:68-71`, `OgmiosRpc.java:361-383`, `KupoHttpServer.java:116-130`, `RocksDbCheckpointAdmin.java:115-143`, `ScanAddressApi.java:101-112` |
| C6 | BOOT-01 | CSR | ◑ | MED | `MithrilArchive.java:48-89`, `MithrilAggregatorClient.java:103-177`, `NodeBootstrap.java:99-120` |
| C7 | DEEP PLUTUS-4/5 | DEEP | ◑ | LOW | `ExMemory.java:165,197`, `CekMachine.java:700`, `UplcFlatDecoder.java:329-337` |

- **C1 — Plutus CBOR byte-string over-allocation, before/independent of the budget (HIGH).**
  `decodeCborLength` returns an unsigned 64-bit length as a **signed** `long` (`BuiltinCbor.java:412-423`);
  `decodeCborByteString`'s guard `pos+len>cbor.length` is bypassed when `len<0`, then `new byte[(int) len]`
  (`:479`) allocates up to ~2 GB (header `5b 80 00 00 00 7f ff ff ff`). It fires during **cost measurement**
  (`ExMemory.dataSize:168` calls `decodeCborByteString(...).length`, computed as *input* to the cost function
  **before** the budget check), so even a bounded budget doesn't stop it. The resulting `OutOfMemoryError`
  is an `Error` and **escapes** `Phase2Validator`'s `catch(Exception)` (`:174`; `DeepStack.run` rethrows
  `Error` at `:69`) → not fail-closed (**PLUTUS-3**). **Fix:** reject
  `Long.compareUnsigned(len, cbor.length-pos) > 0` (and `len<0`) before allocating — mirror `CborReader`'s
  bounds-checked slice; route `BuiltinCbor` length/skip through the vetted `cbor` reader (part of G2). **And
  widen `Phase2Validator`'s catch to `Throwable`** so any residual OOM/SOE fails the tx closed. Also bound the
  `UplcFlatDecoder` continuation-chunk `BigInteger` growth (`:125-149`). **Acceptance:** an adversarial script
  `(con data #5b…)` reaching each site (`unBData`, `equalsData`, `serialiseData`, cost measurement) throws a
  **clean script failure** with a small heap ceiling (`-Xmx256m`), no `OutOfMemoryError` escapes.
- **C2 — phase-2 runs under the mempool monitor, under the attacker's declared budget, before the ExUnits
  cap (HIGH).** `Mempool.validate` runs `validatePhase2` (`:1204`) before `applyTransaction` (`:1255`) whose
  `requireExUnits` clamp is at `LedgerValidator.java:825`; `evaluateScripts` uses
  `new ExBudget(redeemer.exUnitsSteps(), redeemer.exUnitsMem())` (`Phase2Validator.java:165`), unclamped. A
  non-terminating script declaring `exUnitsSteps=2⁶³` spins under the `synchronized` monitor, wedging all
  mempool traffic. **The block path is correctly ordered** (`requireExUnits :225` before `evaluatePhase2 :228`);
  this is mempool-only. **Fix:** enforce all structural/size/ExUnits limits (`requireExUnits`, or clamp each
  redeemer's declared budget to `maxTxExUnits`) **before** `validatePhase2`; evaluate against an immutable
  snapshot **outside** the commit lock, then recheck the snapshot version + inputs in a short commit phase
  (pairs with A2's `MempoolDecision`). **Acceptance:** an admit of a huge-declared-budget non-terminating
  script is rejected by the ExUnits cap **without** entering the CEK, and does not hold the monitor.
- **C3 — `readBit`/`writeBits` truncate a `BigInteger` index via `longValue()` before the bounds check
  (consensus divergence).** `bitIndex = idx.longValue()` (`BuiltinBitwise.java:93`, `:112`) wraps an index
  `≥2⁶⁴` into range, returning/writing bit 0 where CIP-122/the node errors; constant-cost so the budget
  doesn't intervene → an accept↔reject flip on a live V3 chain. Siblings `shift/rotateByteString` correctly
  use `longValueExact()`. Related: VAR de-Bruijn index `(int) idx` truncation (`UplcFlatDecoder.java:215`).
  **Fix:** compare the full `BigInteger` against `[0, 8·len)` before narrowing, or `intValueExact()` →
  out-of-range error. **Acceptance:** conformance/differential vectors with out-of-64-bit indices.
- **C4 — hand-rolled WebSocket/JSON stack lacks whole-message budgets.** **INDEX-1 (crit):** fragmented-message
  reassembly appends 16-MiB frames with no aggregate cap (`WebSocketFraming.java:112-135`) → unauthenticated
  remote OOM (shared JVM with ingest). Also: no connection semaphore / socket read+handshake timeout / header
  line-count/length cap (`OgmiosWebSocketServer.java`); `JsonParser` unbounded recursion + duplicate-key
  overwrite + only `RuntimeException` caught (`JsonParser.java:51-107`). **Fix:** enforce
  `buf.size()+cont.length ≤ MAX_PAYLOAD` (close 1009); adopt Helidon's WebSocket facility (or a maintained
  RFC-6455 impl) instead of extending this parser; adopt **one constrained streaming JSON stack** (G2) with
  depth/number/string/duplicate-key limits, catching `Throwable`. **Acceptance:** a fragmented-frame flood and
  a deep-JSON body both yield a clean close/400 under a small heap, no OOM/SOE escapes.
- **C5 — index surfaces default broad + unbounded/administrative work.** Default `bindHost` blank → wildcard
  bind for Kupo/Ogmios/UtxoRPC/Rich/Cardanoscan (`bindHostOrNull`→`InetSocketAddress(port)`), unauthenticated,
  incl. Ogmios `submitTransaction`; `KupoHttpServer allow_full_scan=true` unpaginated scan;
  `RocksDbCheckpointAdmin` accepts any POST, creates a checkpoint, returns its FS path (disk-fill); unpaginated
  `ScanAddressApi.utxoList` while holding the read lock. **Fix:** default every surface to `127.0.0.1`,
  explicit public-bind flag that prints the address; split admin onto a loopback/unix-socket listener with
  auth + rate/disk quotas; replace boolean full-scan with mandatory cursor pagination + server-side budgets
  (the `Page` machinery, clamped to 1000, already exists — use it). **Acceptance:** default bind is loopback;
  a whale-address / 10k-address query is paginated/capped, not one in-heap string.
- **C6 — Mithril fetch/extract has no complete resource policy.** `MithrilArchive` streams every tar entry to
  disk with no total/entry/per-entry/ratio/free-space limit and uses `readAllBytes`; verification runs *after*
  extraction; `MithrilAggregatorClient` accepts a preferred archive URI from aggregator metadata with no
  scheme/host/resolved-address policy and unbounded `ofByteArray` handlers / no deadlines (SSRF + zip-bomb).
  **Fix:** centralise an outbound-fetch policy (**BoundedHttp**, G2): HTTPS-only, allowed-host/redirect
  validation, reject loopback/private/link-local resolved addresses, connect/request/idle deadlines, bounded
  handlers; extract to a temp dir under byte/entry budgets, verify there, fsync, atomic-publish. (Note:
  `NodeBootstrap` already defaults public **producers** to strict verify — do not regress that.) **Acceptance:**
  fuzz the extractor with an oversized/zip-bomb/entry-count archive; assert bounded failure. SSRF unit test on
  a loopback/private URI → rejected.
- **C7 — Plutus defense-in-depth.** `ExMemory.dataSize/dataNodeCount` recurse over attacker Data with **no**
  `MAX_DATA_DEPTH` cap (its three siblings have it) — thread a depth + cap. Special-builtin cost charged with
  an empty size vector (`CekMachine.java:700`) — correct only because the special set is `constant_cost`; add
  an assertion/guard. `parseConstType` reads tags without its entry's bounds guard (`UplcFlatDecoder.java:329-337`)
  — route through the guard.

### Workstream D — Secret / trust hazards (immediate; D1 first)

| ID | Canon | Src | V | Sev | Anchor(s) |
|----|-------|-----|---|-----|-----------|
| D1 | KEY-01 = DEEP WALLET-1 | both | ✅ | HIGH (crit) | `HdWallet.java:151-154` (+ `:139-141` `rootKey()`) |
| D2 | CLOUD-01 = DEEP CLOUD-1 | both | ✅ | HIGH | `coordinator-cf/src/worker.ts:148-214`, `sentry-api-cf/src/rest.ts:263-337` |
| D3 | SENTRY-01 | CSR | ◑ | MED | `RawObject.java:33-49`, `IngestServer.java:150-156`, `LocalFsObjectStore.java:47-60` |
| D4 | DEEP WALLET-2 | DEEP | ✅ | HIGH (interop) | `Bip32Ed25519.java:49-103`, `HdWallet.java:45-52` |
| D5 | KEY-02 = DEEP WALLET-3/4 | both | ◑ | MED | `WalletVault.java:99-163`, `App.java:75-81`, `StoredWallet` (`:77-91`) |
| D6 | OPS-01 (= DEEP CLOUD "BETA_STEALTH") | both | ◑ | LOW | `sentry-api-cf/src/worker.ts:123-152`, `wrangler.toml:77-84` |
| D7 | DEEP CLOUD-2/3/4 | DEEP | ◑ | MED/hardening | `coordinator-cf/src/worker.ts:30,119-121,250`, `cf-terraform/rulesets.tf` |

- **D1 — `HdWallet.toString()` prints the root private key (do NOW; one line).** `:153`
  `"HdWallet[root=" + HEX.formatHex(rootKey.key()) + "]"`. `WalletState.WalletInfo` / `WalletAction.AddWallet`
  records contain `HdWallet`, so their generated `toString` leaks it transitively. **Fix:** redacted stable id
  (short hash of the root **public** key); remove/narrow `rootKey()` (`:139-141`). **Acceptance:** a test that
  scans every secret-bearing `toString()` for known secret bytes and fails on a match.
> **⚠ OWNER DIRECTIVE (2026-07-16) — capture-all forensics: VERIFY-AND-FLAG, never reject/drop.** The
> sentry fleet captures **ALL** network traffic including **invalid/malformed/malicious** bodies for later
> forensic analysis. The literal "reject on hash-mismatch" fix below is **WRONG** — it would discard exactly
> the adversarial traffic forensics wants. D2/D3 are **reframed** to separate *captured* from *trusted*:
> keep capturing everything, but compute the Cardano identity and record a `verified` bit (or quarantine
> namespace), and make only the **trusted-serving paths** consume `verified = true`. See the memory
> `sentry-forensic-capture-all-verify-flag-not-reject`. (This is a live-cloud change — owner-gated deploy +
> the hash-location decision below; NOT autonomous.)

- **D2 — coordinator does not distinguish a verified body from a poisoned one before serving it as canonical.**
  `putBody` (`worker.ts:175-196`) stores caller bytes under `raw/<net>/<kind>/<idhex>` with only a size check —
  **no** recomputation of the tx id / block-header hash; `getBody` serves it `immutable, max-age=1yr`; the
  sentry-api public read decodes+caches without checking the header hash; first-writer-wins (claim SKIP) makes
  it durable. A fleet-token holder / compromised sentry poisons any body. **Fix (verify-and-FLAG, not reject):**
  compute the **key-specific Cardano identity** (tx id = `Blake2b256(body)` / block-header hash — **not** a raw
  SHA-256) on ingest and store a `verified` bit per object (or write mismatches to a quarantine key); a body may
  be stored regardless (forensics), but **the trusted-serving paths must consume only `verified` bodies** —
  `getBody`/`/v1/block-contents`/`/v1/tx-detail`/`/v1/mempool` and the ClickHouse `populateScriptRegistry` cron
  key on `verified = true`, and first-writer-wins must not let an unverified body block the later verified one.
  Decide *where* the blake2b/tx-id/header-hash computation lives in the Worker (open design point). **Acceptance:**
  a bytes-≠-key PUT is **retained** (captured, `verified = false`), is **never served as the canonical body** for
  its key, and cannot shadow the later verified body; forensic queries can still read the unverified object.
  **(Follow-up: audit/classify existing `raw/*` objects into verified/unverified.)**
- **D3 — `RawObject` does not record whether its content address is verified.** Clones inputs but doesn't
  establish/record the digest match; `IngestServer` sends network records straight to `ObjectStore.put`;
  `LocalFsObjectStore` treats an existing path as proof. **Fix (verify-and-FLAG):** compute the digest at
  construction/from-CBOR and carry a `verified` flag; **store both verified and unverified** (capture-all), but
  expose the flag so trusted consumers filter on it and an unverified object cannot shadow a verified one.
  **Acceptance:** a mis-keyed `RawObject` is *captured but marked unverified* (not dropped); trusted reads
  return only verified content; capture is never gated on verification.
- **D4 — HD derivation is not the CIP-1852/BIP32-Ed25519 scheme it documents (interop; HIGH).** `Bip32Ed25519`
  implements a bespoke single-HMAC chain with a 32-byte clamped key + big-endian indices
  (`:49-103`); the real scheme uses 64-byte extended keys (kL‖kR), `kL_child=kL_parent+8·trunc28(Z_L)`,
  little-endian indices, PBKDF2-over-entropy master gen, and public-key derivation (impossible here because
  `deriveNonHardened` re-hashes the value as an RFC-8032 seed). Bean recovers its **own** wallets but a
  Daedalus/Yoroi/Eternl/hardware mnemonic derives wrong addresses (and vice-versa). **Fix:** implement the real
  V2 scheme, cross-checked against `cardano-addresses` CIP-1852 test vectors (port upstream goldens first per
  rule-3/4); **until then, remove the CIP-1852/Icarus claims from the Javadoc and warn on mnemonic import/export.**
  **Acceptance:** `cardano-addresses` vector parity for master + hardened + non-hardened derivation.
- **D5 — wallet vault + secret lifecycle.** `--mnemonic <words>` on argv (visible in `ps` for daemon/gui
  lifetime); vault passphrase copied into an un-zeroizable `String` (`new String(passphrase)`, `:156`);
  serializer `ByteArrayOutputStream` buffer (holds mnemonics) never wiped; `WalletVault.save` truncates the
  final path directly (a crash destroys the only vault) with no explicit 0600; `StoredWallet.secret` a
  `String`. (Crypto itself — scrypt N=2¹⁵ + AES-256-GCM, random salt/IV, fail-closed tag — is sound.) **Fix:**
  read the mnemonic from stdin/prompt/env-file; encode chars→UTF-8 into a wipeable buffer; wipe the serializer
  buffer; introduce **AtomicFiles** (G2) — 0600 temp + force + atomic rename + parent-dir fsync + recoverable
  prior version; bound vault bytes before read/decrypt. **Acceptance:** no plaintext secret survives in a heap
  dump after use; a crash mid-save leaves a recoverable vault.
- **D6 — stealth gate is not access control.** Hard-coded `kalxas:beta`, cookie = base64 of it
  (`worker.ts:123-152`), enabled in `wrangler.toml`. **Fix:** document as crawl/UI obscurity (fine as-is if no
  confidential data), or — if access control is intended — a rotated Worker secret + random/HMAC-signed
  expiring secure cookie.
- **D7 — coordinator hardening (DEEP CLOUD-2/3/4).** No rate-limit on `coordinator.kalxas.com` (absent from
  `rulesets.tf`) + open `network` charset → R2 denial-of-wallet (`claim→put` loop, random keys); one fleet-wide
  `AUTH_TOKEN` reused as bearer **and** HMAC key (one compromised sentry = full access, no per-node revocation);
  raw exception messages echoed to clients (`worker.ts:119`). **Fix:** add the coordinator host to the
  rate-limit ruleset + allowlist `network`; per-sentry identity with a **server-only** capability-signing key;
  generic 500 + correlation id.

### Workstream E — Durable state / native memory / value semantics

| ID | Canon | Src | V | Sev | Anchor(s) |
|----|-------|-----|---|-----|-----------|
| E1 | STORE-01 (+ DEEP LOWLVL-4/5/8) | both | ◑/✅ | MED | `Manifest.java:88-116`, `LsmUtxoStore.java:181-188,731-734`, `UtxoRun.java:146-234,289-302`, `SortedRun.java:342-399`, `BloomFilter.java:166-183`, `ImmutableDb.java:524-569`, `CborReader.java:54-58,70-76` |
| E2 | IMM-01 (+ DEEP LOWLVL-15) | both | ✅ | MED | `Transaction.java:36-59,275-290`, `AssetId.java:27-50`, `WitnessSet.java:36-43`, `OperationalCert.java:36` |
| E3 | CRYPTO-01 = DEEP LOWLVL-11 | both | ✅ | MED | `Ed25519.java:59-73`, `Blake2b.java:53-60`, `PoolKeys.java:43-69` |
| E4 | DEEP LOWLVL-2 | DEEP | ✅ | MED (mem) | `SodiumEd25519.java:80-97`, `SodiumBlake2b.java:67-83` |
| E5 | DEEP LOWLVL-3 | DEEP | ◑ | HIGH | `ChainDb.java:363-388,477-514`, `ImmutableDb.java:180-183` |
| E6 | DEEP LOWLVL-1 | DEEP | ✅ | LOW (dead code) | `SchnorrBip340Native.java:85-87` |
| E7 | DEEP LOWLVL-7/12 | DEEP | ◑ | MED | `ImmutableDb.java:331-342,393-410` |
| E8 | DEEP LOWLVL-9/10 | DEEP | ◑ | crypto-policy | `Secp256k1.java:64-88`, `SodiumVrf.java:151-163`, `Sum6Kes.java:269-276` |

- **E1 — corrupt persistent metadata is trusted too far.** Unbounded signed `count` in `Manifest`; manifest
  names passed to `UtxoRun.open`/deletion (a `../` name escapes the store dir); unchecked
  `HEADER_BYTES+count*RECORD_BYTES`; disk-derived lengths/offsets trusted before allocation/mmap; bloom size
  unchecked; **`ImmutableDb.loadIndex` leaks a FileChannel per segment on a corrupt sidecar** (DEEP LOWLVL-5,
  the catch clears the map without `Segment::close`); **`UtxoRun.build` materialises every index record on the
  heap and re-sorts an already-sorted merge stream** (DEEP LOWLVL-4 — heap ∝ total UTxO at oldest-level
  compaction, violating ADR-0022); **`CborReader(src,offset,limit)` doesn't validate its bounds** (DEEP
  LOWLVL-8 — a raw IOOBE escapes the framing layer's `CborException` classification). **Fix:** a shared
  **VerifiedArtifact** reader (G2) — checked arithmetic, exact file-size/EOF, checksums, explicit maxima;
  validate every manifest name as a basename with a normalised resolved path under the store root; add a
  streaming sorted-input build path for `UtxoRun`; close channels in the `loadIndex` catch; validate
  `CborReader` bounds (throw `CborException`). **Acceptance:** fuzz every open path with truncated/extended/
  bit-flipped files → bounded failure, no `../` escape, no fd leak.
- **E2 — mutable aliases undermine value semantics (incl. map keys).** `Transaction.Input` (**the UTxO map
  key**) doesn't clone `txId` or override the accessor (`:275-290`) — a mutated key silently corrupts the map;
  `AssetId` accessors return internal arrays (also a map key); `WitnessSet` doesn't `List.copyOf`; several
  `byte[]`-records keep reference `equals`/`hashCode` (`OperationalCert`, `StoredBlock`, `ChainDb.Block`).
  **Fix:** introduce `Hash28`/`Hash32`/`BytesKey` value types (part of **ContentIdentity**, G2) that cache a
  stable content hash and don't expose backing storage; `List.copyOf` + deep-immutable elements at boundaries;
  content-based `equals`/`hashCode` where records are compared (`UtxoKey`/`HashKey` show the pattern). Add an
  architecture test rejecting public record `byte[]` components unless both construction- and accessor-copying
  are verified. **Acceptance:** the architecture test + a "mutate-after-insert" regression on `Transaction.Input`.
- **E3 — crypto accept-set is mutable after verification starts.** `Ed25519`/`Blake2b.setBackend` are public
  process-global `volatile` with no latch — any thread/test can swap the consensus-critical verifier mid-run
  (CRY-1: BC and libsodium accept sets differ). **Fix:** latch (one-shot CAS install + freeze before worker
  threads, or throw on install-after-first-use; package-private reset for tests), or thread an immutable
  `CryptoSuite` through the composition root. Related: `PoolKeys` retains hot VRF arrays without defensive
  copy — treat hot keys as scoped capabilities. **Acceptance:** a second `setBackend` after first use throws;
  concurrent-verify test sees one implementation.
- **E4 — per-thread confined `Arena`s never closed → native leak under virtual-thread churn.**
  `SodiumEd25519`/`SodiumBlake2b` keep `ThreadLocal<Scratch>` whose `Arena.ofConfined()` is documented "never
  closed" (`SodiumEd25519.java:78`); confined-arena native memory frees only on `close()`, so each dead
  per-connection virtual thread leaks its scratch (the hash scratch grows to the largest block body it hashed,
  ~90 KB) — a steady leak on a churning relay/sentry (ties to the 256 MB fly-tier OOM history). **Fix:** a
  bounded `Scratch` pool, or `Arena.ofAuto()` for scratch, or a fresh confined arena per call when
  `Thread.currentThread().isVirtual()`. **Acceptance:** a churn test (spawn+die N verifying virtual threads)
  shows bounded native RSS.
- **E5 — deep-rollback races the off-monitor settler append (HIGH).** The settler appends to `ImmutableDb`
  off the monitor (`ChainDb.java:373`), re-checking the front only after; `rollbackTo(hash, true)` (the #183
  trusted re-anchor, `:477`) can clear the fragment mid-append → the abandoned fork's block is durably settled
  (#52 hazard), and the new fork's same-height block later throws `out-of-order append`
  (`ImmutableDb.java:180`), which propagates out of the un-try/catch'd `settleLoop` and **kills the settler**
  → the fragment grows until every `addBlock` parks forever (silent wedge). **Fix:** a `settleInFlight` flag
  set under the monitor before the off-monitor append; `rollbackTo(...,true)`/`switchToFork(...,true)` waits
  for it to clear; wrap `settleLoop` in try/catch (log + park/retry); consider an `ImmutableDb` truncate-tip
  facility for the deep re-anchor. **Acceptance:** a race test (deep rollback during an in-flight settle)
  leaves a consistent settled tip and a live settler.
- **E6 — `SchnorrBip340Native` calls `secp256k1_context_create(0)` → `abort()` (dead code).** Flags 0 fail
  the type check → default illegal-arg callback → `abort()` kills the JVM (`:85-87`). **Only reference is a
  Javadoc `{@link}` in `Bls12381.java:39` — no caller.** **Fix:** pass `1` + a `static final` context, or
  **delete the class** until the future migration (also clears LOWLVL-13's dead BLS aggregate stubs).
- **E7 — `ImmutableDb.close()` unsynchronized vs `append`; `dropSegment` unbounded spin under the monitor.**
  `close()` isn't `synchronized` (safe only because `ChainDb.close` joins the settler first) — one-word fix;
  `dropSegment` busy-spins while holding the store monitor (`:393`) — bound it like `LsmUtxoStore.closeQuietly`
  (leave-the-mapping fallback).
- **E8 — crypto hygiene.** Low-S/64-byte-compact/msg-32 canonicality lives only in the Plutus caller, not in
  `Secp256k1` (`:64-88`) — move down or add `verifyCanonical`; VRF secret bytes not zeroized in freed native
  buffers (`SodiumVrf.copyIn`); `Sum6Kes.update` clones `rightSeed` every evolution, multiplying un-wipeable
  seed copies (`:274`) — zeroize freed native pages, avoid the clone.

### Workstream F — Wallet correctness (user-facing; DEEP WALLET-5..10)

| ID | Canon | Src | V | Sev | Anchor(s) |
|----|-------|-----|---|-----|-----------|
| F1 | DEEP WALLET-5 | DEEP | ◑ | MED | `Signer.java:46-56,87-93`, `HdWallet.java:119-137` |
| F2 | DEEP WALLET-6 | DEEP | ◑ | MED | `SendPanel.java:219,260,309` |
| F3 | DEEP WALLET-7 | DEEP | ◑ | MED | `TransactionBuilder.java:94-114` vs `:180-183` |
| F4 | DEEP WALLET-8 | DEEP | ◑ | MED | `CoinSelector.java:96-99`, `TransactionBuilder.java:43-47,79-81` |
| F5 | DEEP WALLET-9 | DEEP | ◑ | MED | `App.java:262,293-301` |
| F6 | DEEP WALLET-10 | DEEP | ◑ | immut | `HdWallet.java:37,119-137` |

- **F1** signer falls back to a positional key **guess** on an address-lookup miss, and the lookup table is
  built only from **enterprise** addresses → any base-address UTxO signs with the wrong key
  (`MissingVKeyWitnesses`). **Fix:** index by payment-credential hash (bytes `[1,29)`); fail loudly, never guess.
- **F2** ADA→lovelace via `(long)(parseDouble*1e6)` loses a lovelace on inputs like `"4.10"`. **Fix:**
  `new BigDecimal(text).movePointRight(6).longValueExact()`.
- **F3** `TransactionBuilder.build()` emits sub-min-UTxO dust change (its sibling `buildExplicit` checks).
  **Fix:** apply the same dust check (or fold dust into fee).
- **F4** coin-selection fee estimate under-counts per-input cost ~3.4× (`200+inputCount*42`), no re-select →
  spurious `InsufficientFunds`. **Fix:** iterate selection with the exact fee, or raise the constant to ≥145.
- **F5** `send` hardcodes magic 2 and passes wall-clock epoch-seconds where a slot is expected (no real TTL).
  **Fix:** use `argMagic(args)`; TTL = `currentSlot + N` from the queried chain point.
- **F6** `HdWallet.pathCache` is an unsynchronized lazily-built `HashMap` used from multiple virtual threads.
  **Fix:** `ConcurrentHashMap`+`computeIfAbsent`, or eager precompute.

### Workstream G — Gates & code reduction (LAST; behind characterization tests)

- **G1 — TEST-01: the default correctness gate is deterministically red at `03b266328`.** Fix before relying
  on `make test`/`verify-rules`:
  1. `N2nConsumerFuzzTest.adversarialTxsDeliveredInWindowAreNeverAdmitted` fails at `:180` — the July-4
     `TxSubmission2Server.java:167-200` correctly tears down a provider returning an undecodable body, but the
     June-19 corpus expects the connection to continue. **Split** malformed-protocol vectors (expect teardown)
     from structurally-valid semantic rejects (expect mempool reject/continue). This is a **stale test
     contract**, not a code regression — get owner approval before editing the test (working-agreement #2).
  2. `ConcurrentReadBenchmark.readsScaleWithCoresUnlikeTheOldMonitor` fails at `:133-137` (wall-clock
     throughput assertion, core-topology-sensitive). **Move to JMH / a noise-aware gate**; keep only
     deterministic lock/correctness tests in `check`.
  3. `make verify-rules` also stops on the **tech-debt ritual (473 commits overdue, threshold 50)** — run the
     `lode/runbooks/tech-debt-ritual.md` sweep and reset `.tech-debt-baseline` (license + trailer checks pass).
- **G2 — libraryize repeated trust-boundary mechanics** (each subsumes multiple findings above; build the
  slice a finding needs, then generalise):
  - **`StrictCbor`** (B2/B3/B4/B5, C1) — checked integer domains, exact arity, strict maps,
    required/non-empty fields, bounded collections, complete-consumption; **consolidate the 5 hand-rolled
    definite/indefinite CBOR iterators** (`ConwayCbor` already has `forEachItem`/`forEachMapEntry`/
    `forEachByteKey`; `StakeDelegationCerts`, `DelegationCerts`, `ConwayTx`×3, `SnapshotLoader`×3, `BuiltinCbor`
    each re-roll it — and the copies diverged in security-relevant ways: PLUTUS-1, and
    `HardForkApplyTxErrCodec` decodes only definite lengths while its encoder emits indefinite >23-element
    collections, a round-trip gap).
  - **`ContentIdentity`** (D2/D3, E2) — `Hash28`/`Hash32`/tx-id/block-id/raw-SHA-256 types, verified on
    creation, no backing-array exposure.
  - **`BoundedHttp`** (C6, and the coordinator/anchor clients) — URI/redirect/IP policy, body caps, deadlines,
    streaming byte budgets.
  - **`AtomicFiles`** (D5, E1) — 0600 temp+force+rename+dir-fsync+recovery+bounded reads.
  - **`VerifiedArtifact`** (E1) — version/header/length/checksum/path validation for storage + snapshot files.
  - **one JSON stack** (C4) — replace `JsonParser`, `MithrilJson`, TextEnvelope regex parsing and the generic
    tree walkers with a constrained streaming parser (depth/number/string/duplicate-key limits).
  - **transactional cores** — `BlockTransition`/`MempoolTransition` (the north-star; feeds A1/A2/C2).
- **G3 — split composition-root monoliths** (only after a behavioural issue/dependency bundle is identified —
  never on line count alone): `BeanIndexMain` (3,495; `IndexServerConfig`+`IndexServerDependencies`, one start
  method — collapses the `Servers.start` overload ladder), `MultiPeerFollower` (3,374), `FullNodeMain` (3,093;
  make it a lifecycle owner of `StorageRuntime`/`FollowRuntime`/`ProducerRuntime`/`ApiRuntime` records),
  `LedgerState` (1,910), `Mempool` (1,473), `LedgerValidator` (1,414) — split by pure transition domain.
- **G4 — small dedups / dead code / sealed-switch:** `OgmiosRpc.submitFailure` is a **590-line `instanceof`
  chain over the `sealed` `ConwayApplyTxErr`** — convert to an exhaustive `switch` (compile-flags new variants;
  extract to `OgmiosSubmitFailure.java`); telescoping constructors on every HTTP server + `Transaction` →
  `record Deps`+`withX`; `LedgerValidator.u64`/`TWO_POW_64` dup of `ValueConservation.u64`;
  `applyBlockTransaction` vs `applyTransaction` duplicate the 10-rule pipeline (drift = latent rule-gap — one
  private `validateAndApply`); `RawUtxoStore`/`UtxoRun` shared binary search + 3 `readFullyAt`/`writeFullyAt`
  copies (`RawUtxoStore.build` is missing the fsync `UtxoRun.build` has); `Mempool.ebTxRefs` re-hashes a body
  whose txid it holds; dead code — the 5 BLS aggregate stubs, `OffHeapHashMap` (superseded by `LsmSortedStore`),
  `SchnorrBip340Native` (E6); `CborDiagnostic` renders text strings unescaped (log-spoofing).

---

## Prioritized remediation order

1. **Immediate secret/trust one-liners:** **D1** (`toString` key leak), then **C4/INDEX-1** (WS OOM) and the
   **C1** allocation guard + `Throwable` catch. These are tiny and high-impact.
2. **Stop state corruption (behind fault/invariant tests):** **A1**, **A2**, **A3**. Land each atomically;
   begin the `MempoolTransition`/`BlockTransition` slice.
3. **Close consensus-acceptance gaps (monitor-first, oracle reject-differentials):** **B6 (Byron)**, **B1-B5**,
   the strict numeric/map helpers (**B2/B3**), then the σ/reward cluster **B7/B8/B9/B10** and **B11/B12**. No
   producer enforce flip without zero-false-reject soak evidence.
4. **Establish content-address integrity + secret hazards:** **D2**, **D3**, **D4 (wallet derivation)**, **D5**;
   then audit/quarantine existing R2 objects; **D7** coordinator hardening.
5. **Bound hostile work:** **C2**, **C3**, **C5**, **C6**, **C7**.
6. **Harden durable state / native memory / value semantics:** **E5 (settler race)**, **E4 (Arena leak)**,
   **E1**, **E2**, **E3**, **E7/E8**, **E6**.
7. **Wallet correctness:** **F1-F6**.
8. **Restore gates then reduce code:** **G1**, then **G2** libraries (behind characterization tests), **G3/G4**.

## Generative/invariant tests to build alongside (from both reviews)

- For every rejected block/tx: assert **all** state digests and applied points are unchanged (A1/A2).
- Mempool: compare the optimized impl against a slow **pure model** after every generated
  admit/reject/evict/remove/revalidate sequence (A2).
- Differential **all** strict-CBOR reject vectors against the pinned cardano-node/cardano-ledger oracle
  (B1-B6) — prefer the offline settled-history replay per the "Synthesize soaks" discipline.
- Fuzz every persistent-format open path and every public parser under heap/time budgets (E1, C4, C6).
- Architecture/reflection test rejecting public record `byte[]` components without verified copy-in+copy-out;
  content-address constructor tests (E2, D2/D3).
- Keep performance assertions in JMH/noise-aware gates, not JUnit `check` (G1).

## Do-not-regress / already-fixed (do not re-open)

- July-13 `FOLLOW/DIFF/RELAY/SENTRY` headline defects — fixed on master before `03b266328`.
- `TxSubmission2` binds returned bodies to requested id/size (`TxSubmission2Server.java:155-175`); `MuxChannel.scanItem`
  has a depth limit + signed-overflow rejection; `SwarmBodyFetcher` verifies the fetched header hash/point.
  None of these fix **CLOUD-01/D2** at R2 ingestion.
- Coordinator missing-secret auth is fail-closed unless `ALLOW_INSECURE_DEV=1`; public-network **producer**
  snapshot verification defaults to strict (BOOT-01 does not claim otherwise). Cloud SQLi/traversal/secret/XSS
  surfaces are clean (the one gap is CLOUD-01/D2).
- Dijkstra witness novelties are explicitly rejected/deferred by `DijkstraLedgerValidator` — keep them
  capability-gated until implemented, don't "enable".

## Provenance & verification status

- Reviewer-verified (✅) at `03b266328`: A2, A3, B2(part)/B4/B6, B7, B9, C1, C2, C3, C4(INDEX-1), D1, D2, D4,
  E2, E3, E4, E6.
- Source-review-cited (◑): re-confirm the anchor before editing; both source reviews quote the code and are
  internally consistent, and every overlapping finding matched between the two independent passes.
- Full evidence, failure scenarios and positives (calibration — the codebase is disciplined; CBOR reader
  adversarial-hardened, coin math overflow-safe, RewardsCalculator bit-exact, rule-10 clean, LSM lock-free
  retry sound) are in the two source reviews linked at the top.
