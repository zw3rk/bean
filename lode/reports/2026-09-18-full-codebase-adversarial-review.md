# Full-codebase adversarial review — 2026-09-18

**HEAD:** `a0ac351aa10ba229ccb6f2e489515f3302dae219`  
**Branch:** `fix/leios-vote-seed-on-subscribe`  
**Reviewed against:** current source of the 18 included projects in `settings.gradle.kts`, plus architecture gates, ADRs, and the production wiring in `FullNodeMain`.  
**Method:** eight independent read-only specialist passes (Leios, Conway ledger, Dijkstra, network/mux, multi-peer adoption, storage/crypto/plutus, architecture, mempool/forge), then a lead re-read of every finding that survived at the cited file and line. Old reports in `lode/reports/` were leads only. An item is **OPEN**, **FIXED**, or **PARTIAL** only after a current-source check.

This is a risk-led assessment, not a line-by-line attestation of 2,255 Java sources. Small modules (cbor, mux, crypto-ffi-sodium, native-access gates) were read through. Large modules (node-app, ledger-conway, network-protocols, consensus) were inventoried, then the production follow / validate / produce / Leios / snapshot paths were read in depth.

**Severity:** **Critical** — a supported configuration can admit invalid chain state or permanently starve consensus. **High** — consensus admission, derived ledger state, or producer liveness is materially wrong on a live path. **Medium** — narrower integrity, resource, or dual-path defect. **Low** — bounded diagnostic / API / hygiene.

**Posture caveat used throughout:** bean's honest self-report is that many gates default MONITOR / OFF (`EnforcementPosture`, `DeferredRules`, `MultiPeerBranchLedgerGate`). A documented soak is not a closed defect if the production default still adopts the bad candidate. It is a **default-admission** defect.

---

## Executive verdict

The retained node is no longer the September-8 tree. A1's *omitted* multi-peer ledger gate, A2's absent-issuer leadership skip, M-1 fall-through, Word32 redeemer indices, W-2 create-side addresses, W36 partial withdrawals, EB CRC, DEF-05 BLS flat constants, and the native-access / dependency-direction gates are real code, not comments.

What remains is a different class of failure: **half-closed rules and dual paths**. The predicate exists in a unit-tested helper; production then feeds `Long.MAX_VALUE`, default MONITOR, `publishOwnVotes` instead of `putVotes`, parent-only apply, or Conway-only `isConway()`. That is worse than an honest deferral, because regressions and banners imply the hole is shut.

The single most important new finding on this branch is that **the vote-seed-on-subscribe fix does not run on the production publish path**. Magic-164 own votes go through `LeiosRelayStore.publishOwnVotes`, which never enters `recentVotes`. The new regression only calls `putVotes`.

Architecturally, the Gradle DAG now matches ADR-0008/0009 and is CI-enforced. The composition root, era dispatch, and follow/validate/produce paths do not. ADR-0012's `EraCodec` was never built. God-class extracts added seams and then grew the original files (`FullNodeMain` 5961 → 6319). The architectural risk is no longer "modules can depend the wrong way." It is **"two live paths, three Era types, and MONITOR gates that look like enforcement."**

**Open work items in this report: 1 Critical-class residual (default multi-peer ledger admission), 18 High, 14 Medium, plus architecture drift.** Counts are work items, not CVSS.

---

## Coverage

| Domain | Specialist | Lead re-read |
|---|---|---|
| Leios vote/cert/EB/producer | yes | `LeiosRelayStore`, `LeiosProducerService` caster, Gate B, `EbFoldingBlockSink.foldOnCertificate` |
| Conway ledger / mempool / gov / snapshot | yes | withdrawals, RATIFY Inputs, `script_data_hash`, SnapshotLoader, W35 invalid-tx, checkpoint |
| Dijkstra / hard-fork | yes | `GovernanceTracker`, `LedgerHandleTxApplier`, `DijkstraLedgerValidator.validate`, `Era.DIJKSTRA` |
| Network / mux / handshake | yes | `LeiosFetchClient`, `StreamBearer`/`Mux` SDU, handshake query |
| Multi-peer / forge adoption | yes | A1 gate + default MONITOR, A3 `selfAdoptForged`, A4 `forkFor`, M-1 fall-through |
| Storage / crypto / plutus | yes | `LsmUtxoStore.flush`/`delete`, `peelToFlat`, Flat BLS, `equalsData` |
| Architecture / ADRs / gates | yes | layer table, `ArchitectureTest`, file-size baseline, EnforcementPosture |
| Mempool / forge | yes | `MempoolPruneBlockSink.endReorgBatch`, GOD-2, EB reservation TTL |

Not done: live-network soak, `make integration-check`, cold artifact proof, third-party native library internals, untracked orphan dirs (`sentry-*`, `wallet`, …) as product code.

---

## Prioritized finding register

| ID | Sev | Problem | Activation |
|---|---|---|---|
| **L-VOTE** | High | `publishOwnVotes` never seeds late subscribers — the branch's named fix misses the production path | magic-164 producer → relay backhaul reconnect |
| **L-GOV** | High | `GovernanceTracker` still Conway-only; Dijkstra/EB gov never folds | arm-8 / certified EB |
| **L-A1** | High | Multi-peer ledger gate exists but defaults MONITOR; invalid forward branches still adopt | `--peers` (every live follower) |
| **L-FEE** | High | `minFee` omits Alonzo `txscriptfee` (ex-unit prices, ceiling of sum) | Plutus tx, producer mempool |
| **L-SDH** | High | `script_data_hash` (body key 11) still skipped | Plutus forge / mempool |
| **L-RAT** | High | RATIFY `withdrawalCanWithdraw` is wired; every production `Inputs` builder passes `Long.MAX_VALUE` | epoch boundary treasury action |
| **L-A3** | High | Delayed `selfAdoptForged` still applies an orphan | local forge vs concurrent reorg |
| **L-SNAP** | High | SnapshotLoader MemPack TxIn zero-pads; CompactValue varint still wraps | snapshot/bootstrap `state` |
| **L-GB** | High | Gate B apply is parent-only; validate uses the full hierarchy | Dijkstra sub-tx on a certified EB |
| **L-W35** | High | W35 `invalid_transactions` still `(int) readUInt()` | Leios W35 non-segregated body |
| **L-SLOT** | High | Dijkstra validator has no slot; validity interval never runs on Gate B | expired / not-yet-valid EB tx |
| **N-W3** | High | CIP `LeiosFetchClient.fetchBlocks` unbounded collect | CIP LeiosFetch (not demo) |
| **S-FLUSH** | High | LSM flush publishes a run then can fail before tombstone discipline; `delete` treats memtable Present as unflushed | overlay checkpoint fault |
| **P-PEEL** | High | `peelToFlat` unwraps every wrapper; remainder policy ≠ pinned deserializer | phase-2 scripts |
| **A-ERA** | High | Three `Era` enums; `Era.DIJKSTRA.codecsImplemented=false` while codecs run; `eraForProtocol` default Conway | protocol major 12 |
| **L-CKPT** | High | Checkpoint still drops `rewardFeeSnapshot` | `-Dcardano.bean.ledger.checkpoint=true` |
| **N-TXS** | High | Standing `BlockTxsOffer` pull still blocks the vote drain (10 s) | demo notify loop, vote window ~4 s |
| **M-BATCH** | High (if R1 armed) | `endReorgBatch` drops the spent-input union before `pruneConfirmed` | reorg-bracketed follow + R1 |
| **L-TERM** | Medium-High | `validCommitteeTerm` still assumed true | UpdateCommittee at RATIFY |
| **L-A4r** | Medium | Fork snapshots major; intra-candidate enactment is not re-armed | isolated candidate with a hard fork |
| **L-TRACK** | Medium | `LedgerStateTracker` still silently skips novel earlier-slot blocks | σ/certs vs UTxO LSM |
| **N-SDU** | Medium | SDU deadline is 60 s × header+payload and cannot interrupt a blocked read | mux ingress |
| **P-FLAT** | Medium-High | Flat UTF-8 replacement, filler, PV11 ctor bounds still diverge | phase-2 Flat |
| **P-EQ** | Medium | `equalsData` re-decodes per node, O(bytes×depth), cap 100_000 | Plutus equalsData |
| **M-GOD2** | Medium | Phase-2 CEK still under `synchronized admit` | Plutus flood |
| **M-EBTTL** | Medium | EB reservation expires while the EB is still certifiable | Leios producer dual occupancy |
| **N-HS** | Medium | N2C `query=true` becomes a full session; producer egress advertises initiator-only while serving | handshake |
| **S-PRUNE** | Medium | ImmutableDb drop-timeout leaves a gap; reopen requires consecutive ids | history truncation + pin |
| **L-NET** | Medium | `requireOutputAddresses` skipped when `networkId < 0` | relaxed mempool |
| **L-GOV2** | Medium | Votes on missing actions still recorded; `GovernanceEnactor` swallows throw and marks enacted | GOV / one-shot enact |
| **ARCH-GOD** | Medium | God-class extracts did not shrink control flow; file-size gate warns and exits 0 | maintainability / review cost |
| **ARCH-DUAL** | Medium | Dual follow, dual gov fold, dual CBOR, dual UTxO engines, demo vs CIP Leios | divergence |
| **C-SCRATCH** | Low | Platform-thread native scratch retains superseded `Arena.ofAuto` segments | long-lived workers |
| **N-KA** | Low | KeepAlive response has no arity check | mux leftover |
| **N-PS** | Low | PeerSharing truncates oversize replies | memory then drop |

---

## Findings

### L-VOTE — High — Own-vote publish never seeds a late subscription

**Files:**  
`network-protocols/.../leios/demo/LeiosRelayStore.java:144–149` (`rememberForSeeding`), `:368–374` (`putVotes`), `:407–423` (`publishOwnVotes` — append only), `:665–687` (`notificationSource` copies `recentVotes` then starts at current tail).  
`node-app/.../leios/LeiosProducerService.java:3213–3220` (production caster).  
`network-protocols/.../demo/Regression_leios_vote_seed_on_late_subscribe.java:58–64` (uses `putVotes` only).

**Problem.** Commit `6d473c830` ("seed a new subscription with the votes it just missed") stores recent batches in `recentVotes` from `putVotes`. Magic-164 own votes are published with `publishOwnVotes`, which never calls `rememberForSeeding`. A reconnecting `voteNotificationSource()` therefore still starts at the live tail and misses the batches that motivated the fix (producer → authenticated relay backhaul, p50 session 280 ms, 73% of sessions serving zero votes). Stale javadoc at `:617–621` still says votes are not seeded.

`putVotes` also does not hold the store monitor across remember + append (unlike `putEb` at `:243–254`). A subscriber between the two can be seeded **and** see the log append (duplicate). `publishOwnVotes` has the inverse hole (miss).

**Impact.** The named fix of this branch does not close the measured production loss. Peer-forwarded votes (`LeiosFollowMain` → `putVotes`) are seeded; own casts are not. Duplicate delivery is likely idempotent in the tally; missing delivery is lost on-chain credit.

**Fix.**
1. Call `rememberForSeeding` from `publishOwnVotes` **before** `append`.
2. Take the seed snapshot and `logTail.get()` under the same monitor (the `putEb` pattern). Dedup seed vs log so a concurrent subscribe cannot double-deliver.
3. Do not hold the committee lifecycle lock across a path that also takes the store monitor (`putTxs` still does, `:268–277`).
4. Update the javadoc at `:617–621`.

**Tests (write these first).**
- **−** `publishOwnVotes(batch)` then `voteNotificationSource().next()` must not time out / must not see only a later live vote. Today this fails.
- **+** same sequence delivers that batch; split-batch loop (`LeiosProducerService.java:3211–3216`) too.
- **−/+** concurrent subscribe during `publishOwnVotes` / `putVotes`: never both missing and duplicated.
- **Regression name:** extend `Regression_leios_vote_seed_on_late_subscribe` with a `publishOwnVotes` twin. Do not consider the original test sufficient.

---

### L-GOV — High — Governance never follows Dijkstra or certified EBs

**Files:** `consensus/.../runtime/GovernanceTracker.java:233–237`; `node-app/.../NodeBootstrap.java` (governance as a sibling sink); `FullNodeMain` wires this tracker into mempool / validator (~1827 in older reports; confirm at HEAD via `GovernanceTracker` construction). Contrast `LedgerStateTracker.java:329–338`, which was flipped to `isParsed()` because the Conway-only gate froze CertState on magic-164.

**Problem.** `applyBlock` returns on every non-Conway block, then `ConwayBlockBody.decode(block.bodySegments())`. After the Conway→Dijkstra fork:
- ranking-block proposals / votes / DRep certs are skipped;
- certified-EB governance is never delivered here;
- `GovernanceEnactor` ratifies from this live `GovState`, so ParameterChange / HardForkInitiation after the fork do not enact.

A naive `isConway() → isParsed()` flip is still wrong: CIP-176 is one body segment (`BlockView`). `ConwayBlockBody.decode(segments)` indexes segment 1 and throws; the tracker swallows that as a skip (`GovernanceTracker.java:384–388`). Must use `ConwayShapedBody.of` + contained decode, the same way UTxO/σ already do.

**Impact.** UTxO and CertState can advance across Dijkstra RBs and certified EBs while proposal/vote/delegation views freeze at the Conway tip. Served pparams and committee state then lie.

**Fix.** Route the once-applied transaction stream (RB + certified EB, Conway **and** Dijkstra) into one governance fold. Prefer deleting the sibling tracker and using `LedgerAccountingGovernanceState` as the only fold, or teach this tracker `ConwayShapedBody` + EB closure. Rollback/reapply must match UTxO.

**Tests.**
- **−** Dijkstra CIP-176 RB carrying a proposal: `GovState` unchanged (today).
- **+** same body via `ConwayShapedBody.of`: proposal tabled under the body id.
- **−/+** certified EB with a vote; fork rollback/reapply; snapshot resume parity.
- Do **not** accept `isConway() \|\| isDijkstra()` without the CIP-176 decode test.

---

### L-A1 — High — Multi-peer ledger gate is MONITOR by default

**Files:** `MultiPeerBranchLedgerGate.java:39–65, 82–90, 137–146`; `FullNodeMain.java:5565–5578`; `ChainDbReorgExecutor.java:598–618`.

**Problem.** The omitted-gate bug is closed: `followMultiPeer` installs `MultiPeerBranchLedgerGate` on every reorg executor. Forward extensions are judged on a threaded overlay; a fork below tip is `STATE_UNAVAILABLE` rather than a live-tip guess. **Default `Mode.parse(null)` is MONITOR:** log the verdict and adopt anyway. Every live `--peers` follower is this path. `-Dcardano.bean.multipeer.ledgerGate=enforce` is opt-in. A null validator still skips install (`FullNodeMain.java:5569`).

`EnforcementPosture` still calls multi-peer "the recommended enforcing topology" (`EnforcementPosture.java:28–32`). That is header structure, not ledger admission.

**Impact.** A header/body-consistent branch whose transactions break a ledger rule still becomes canonical at the shipped default. ENFORCE would refuse; MONITOR is persist-only and is explicitly "not a claim that the branch was validated" (`MultiPeerBranchLedgerGate.java:60–65`).

**Fix.**
1. Keep the gate. Drive soak evidence.
2. Under `--enforce-validation`, default the gate to ENFORCE (or fail boot if MONITOR while the banner says enforce).
3. Fork-below-tip `STATE_UNAVAILABLE` must refuse under enforce (already the class contract). Do not judge it against live-tip state.

**Tests.**
- Existing: `Regression_a1_multipeer_branch_ledger_gate`, `Regression_a1_branch_ledger_threading`, `Regression_a1_branch_gate_policy`.
- **Missing −:** production `FullNodeMain` construction, `--peers`, default MONITOR, invalid forward branch **is adopted** (characterization of today's default).
- **Missing −:** same with `ledgerGate=enforce` **leaves ChainDb unchanged**.
- **+:** valid forward branch adopts in both postures.
- Include missing-witness / unconserved-value / failing-script, and a valid-prefix / invalid-suffix fork.

---

### L-FEE — High — Minimum fee omits script execution-unit charge

**Files:** `ProtocolParams.java:348–359` (`txSize*minFeeA + minFeeB + tierRefScriptFee` only); `LedgerValidator.java:1104–1132` (`requireMinFee` calls that). No `txscriptfee` / `totExUnits` anywhere in `*.java`.

Pinned: `alonzoMinFeeTx = shelleyMinFeeTx <+> txscriptfee prices (totExUnits tx)`; Conway adds `tierRefScriptFee` on top (`conformance/catalogue/02-fees-value-arithmetic.md` FEE-41). `txscriptfee` is **ceiling of the sum** of exact-rational mem and step costs, not floor, not per-component ceiling.

**Impact.** Bean's minFee is strictly below the network's for any redeemer-bearing tx. Mempool admits and a producer can forge a Plutus tx whose fee sits between bean's min and the real min; honest nodes reject (`FeeTooSmallUTxO`) → self-orphan. Follow of a network-valid tx is not a fork (those fees already cover the real min).

**Fix.** Add `txscriptfee` to `ProtocolParams.minFee` (or a sibling used by `requireMinFee` and mempool size/fee). Use `ValueConservation` / `Ratio` ceiling-of-sum. Do not floor. Do not round mem and steps separately.

**Tests.**
- **−** redeemer ex-units such that `sizeFee + refScriptFee ≤ fee < sizeFee + refScriptFee + txscriptfee` → must reject. Today it accepts.
- **+** fee `==` ceiling(mem*priceMem + steps*priceSteps) + size terms → accept.
- **−** per-component ceiling vs ceiling-of-sum discriminator (FEE-41 trap).
- Golden: Alonzo `goldenMinFee` vector (`Alonzo/Golden.hs:230–268`) — prices 0.0577 / 0.0000721 against the pinned mainnet block.

---

### L-SDH — High — `script_data_hash` still decode-and-drop

**Files:** `ConwayTx.java:457` (`case 11 -> r.skipValue()`); `ScriptIntegrity.java` (compute-only); `DeferredRules.java:49–55`; `StrictWireValidation.java:36–38` excludes the rule. Production callers of `ScriptIntegrity.scriptDataHash` are tests + indexing, not UTXOW.

**Impact.** A Plutus tx with a wrong or absent key 11 still passes bean mempool phase-2 (default on, `Mempool.java:4158–4159`) and can be forged. Honest nodes reject at UTXOW (`ScriptIntegrityHashMismatch`). Documented as HE-C3; still open.

**Fix.** Retain original-wire redeemer/datum bytes through decode. Match `ScriptIntegrity.scriptDataHash` against key 11 on the mempool path first, then follow (monitor, then enforce). Do not flip follow to halt on soak residue.

**Tests.**
- **−** mempool admit: well-formed scripts, **wrong** key 11 → reject.
- **−** key 11 **absent** while redeemers present → reject.
- **+** golden match against a real Conway PlutusV1 (double-bagged views) and V2/V3 body.
- Follow: monitor-only count first.

---

### L-RAT — High — RATIFY treasury bound is dead on every live Inputs builder

**Files:** `RatifyLoop.java:170–221` (`withdrawalCanWithdraw` is real); `GovernanceEnactment.java:77–91` (6-arg `Inputs` defaults `treasury` to `Long.MAX_VALUE`); production builders all use that form:
- `SnapshotGovStateLoader.java:437–438`
- `LiveRatifyInputs.java:119–120`
- `LedgerAccountingGovernanceState.java:597–603`

`GovernanceEnactor.applyBlock:178–186` catches `RuntimeException`, sets `enacted = true`, never retries. Apply-time guard `LedgerState.applyEnactedTreasuryWithdrawals:2402–2408` can throw if pots are short; that then **skips the whole boundary** (pparams + withdrawals).

**Impact.** A `TreasuryWithdrawals` action whose sum exceeds the live treasury is ratified. Upstream RATIFY refuses it (RUL-72). Bean can then either over-debit (if pots are large enough in the apply helper) or skip the boundary and freeze served pparams. `Regression_def07_treasury_withdrawal_bounds` drives `RatifyLoop.ratify(..., treasury)` directly and never constructs production `Inputs`.

**Fix.** Pass `ledger.pots().treasury()` (or the snapshot equivalent) into every `Inputs` builder. Delete the 6-arg overload or make it test-only. `GovernanceEnactor` must not mark `enacted` on throw if sibling ParameterChange was not applied.

**Tests.**
- **−** `SnapshotGovStateLoader.buildInputs` / `LiveRatifyInputs.assemble` / `LedgerAccountingGovernanceState.inputs` with pots treasury `1e9`, proposal `1e9+1` → not in `enactedIds`.
- **+** proposal `==` treasury → enacted; a second same-epoch withdrawal that would exceed remaining treasury stalls.
- **−** `GovernanceEnactor`: apply-time throw must not mark the boundary done / must not drop a sibling ParameterChange.

---

### L-A3 — High — Delayed local-forge adoption can still fold an orphan

**Files:** `ProducerWiring.java:384–390` (`selfAdoptForged` applies the supplied point/body with no canonical check); `ForgeLoop.java:1363–1371` (append can succeed, then `onForged` runs later); `AdoptionSinkCoordinator.java:35–50` (serializes sink calls only). ChainDb append is **outside** that lock.

**Problem.** The 2026-09-08 probe still describes the code: forge at slot 200, switch ChainDb to a competing slot-190, delayed callback still advances derived sinks. Slot-only idempotency guards do not catch a higher-slot orphan after a lower-slot competing tip.

**Fix.** One adoption generation across ChainDb selection and derived state. Reject or reconcile stale callbacks under the same serialization boundary. Membership check **before** taking the sink lock is not enough.

**Tests.**
- **−** latched delayed callback after a real coordinator switch to a lower-slot competing tip: sink must not advance to the orphan. (`ORPHAN chain-slot=190 sink-slot=200` is the old probe.)
- **+** still-canonical delayed callback applies.
- **−** reorg **during** callback processing.
- Verify mempool pruning does not confirm the orphan's transactions.

---

### L-SNAP — High — Bootstrap MemPack still fail-open

**Files:** `SnapshotLoader.java:1403–1409` (`Arrays.copyOf(key, 32)` zero-pads; index accumulate has no overflow/canonicality check); `MaryCompactValue.java:64–77, 135–142` (`varLen` wraps; `(int) varLen` for asset count); `SnapshotLoader` pots still `readUInt()` with no `nonNegative` (`:360–367`). Contrast `LedgerSnapshotCodec.TableCursor` / `PackReader`.

**Impact.** A 1-byte key becomes the all-zero txid index 0. Hostile varint coin can be negative. Asset count `2^31` becomes `Integer.MIN_VALUE` and native assets vanish. Negative `ssFee` seeds reward state. The hardened facade is not the bootstrap path.

**Fix.** Share one validating TxIn + CompactValue decoder with `LedgerSnapshotCodec`. `requireNonNegative` on every SnapshotLoader `readUInt` that becomes a coin/counter.

**Tests.**
- **−** TxIn key length 1, 32, 41, `txid‖00‖01` vs `txid‖01` — reject or canonicalise exactly as the facade.
- **−** CompactValue varint with high bit of `long` coin → reject; asset count `2^31` → reject, not ada-only.
- **−** `ssFee` / treasury CBOR `2^63` → reject at load.

---

### L-GB — High — Gate B apply ≠ validate for hierarchies

**Files:** `LeiosEbValidatingGate` (validate uses `DijkstraLedgerValidator` full hierarchy); `LedgerHandleTxApplier.java:215–233` (apply uses `conwayProjection` + `UtxoBlockDiff.ofValidTx` on the **parent** body only). Live fold uses `applyLevels` and files each level under **that level's** id (`UtxoBlockDiff.java:409–420`).

**Impact.** Two sequential EB txs on one certified closure:
- Tx1 sub spends `A` / creates sub outputs → handle still has `A`, no sub outputs;
- Tx2 parent spends `A` → Gate B **accepts** a double-spend the network rejects;
- Tx2 spends a Tx1 sub output → Gate B **false-rejects** a valid chain.

Under MONITOR the certificate still folds (`LeiosEbValidatingGate.java:85–91`, `EbFoldingBlockSink.foldOnCertificate:1097–1105`). The gate then **votes and measures wrong**. Under ENFORCE it is a false park or a park-bypass.

**Fix.** Apply the same `applyLevels` (or a handle equivalent) that the live fold uses. One code path for decide and speculative apply.

**Tests.**
- **−** two EB entries, Tx1 hierarchy spends `A` at sub, Tx2 spends `A` at parent → Gate B must **not** FOLD.
- **+** same pair after `applyLevels` on the handle → Gate B reject the double-spend, accept the chained sub-output spend.
- `DijkstraSubTxWire` already builds these shapes for consensus fold tests; Gate B has no twin.

---

### L-W35 — High — W35 invalid-transaction indices still truncate

**Files:** `ConwayBlockBody.java:492–501` (`invalid.add((int) r.readUInt())` in `decodeInvalidTransactionIndices`). Conway segregated path uses `StrictCborReader.readWord32()` (`ConwayTx.java:1429`). Redeemers are fixed.

**Impact.** On the deployed W35 non-segregated producer body, `0x1_0000_0000` becomes index 0. A phase-2-invalid tx 0 is applied as valid, or a valid tx 0 as invalid (collateral). That is a ledger fork, not Conway segwit.

Same class still live: `SnapshotLoader.readAccountDRep:721`, `Relay.java:103,146`.

**Fix.** `readWord32()` / `readUInt32Exact` at every remaining production `(int) readUInt()` that is a domain index. Do not "fix" KeepAlive cookies and handshake version maps without checking the CDDL (those may be uint).

**Tests.**
- **−** W35 `decodeNonSegregated`, `invalid_transactions {0x1_0000_0000}` → decode **fail**, not “tx 0 invalid”.
- **+** index `0` and `2^32-1` (if in range) decode as those indices.
- **−** SnapshotLoader DRep tag `0x1_0000_0000` → fail, not key-DRep.

---

### L-SLOT — High — Dijkstra / Gate B never see a slot

**Files:** `DijkstraLedgerValidator.java:446` (`validate(DecodedTransaction)` — no slot); hierarchical path never calls `requireValidityInterval`. Single-level `applyTransaction` skips it when slot is empty (`LedgerValidator.java:1620–1623`). `LedgerHandleTxApplier` **has** a slot and only stamps handle layers.

**Impact.** Gate B admits expired / not-yet-valid Dijkstra txs. Conway mempool does check (`Mempool.java:3189–3195`).

**Fix.** Thread the EB/RB slot into `DijkstraLedgerValidator.validate` and `requireValidityInterval` on both single-level and hierarchy paths.

**Tests.**
- **−** Dijkstra standalone, `invalid_hereafter = N`, Gate B at slot `≥ N` → must not FOLD.
- **+** same bytes through `requireValidityInterval(tx, slot)` → `OutsideValidityIntervalUTxO`.
- **+** `invalid_before` still in the future → reject; slot inside the interval → accept.

---

### N-W3 — High — CIP LeiosFetch collect is unbounded

**Files:** `LeiosFetchClient.java:58–70` (`while (true)` add every `Block` until `NoMoreBlocks`). Callers: `LeiosFollow.java`, `LeiosObservationSession.java`. Demo wire has per-message list caps; this CIP client does not. Per-message timeout **restarts** on every reply. Mux 16 MiB bounds one undecoded message, not the already-decoded list.

**Fix.** Cap count to `ebHashes.size()`, require unique matching hashes, cumulative byte budget, teardown on extra/duplicate/unrelated. Copy `TxSubmission2` / `BlockFetchClient.collectBatch` discipline.

**Tests.**
- **−** extra `Block` after the requested set → `ProtocolException` + channel teardown.
- **−** duplicate hash / unrelated hash → reject before append.
- **+** requested N hashes → exactly N matching unique blocks then `NoMoreBlocks`.
- Existing tests are happy-path only (`LeiosDriverLoopbackTest`).

---

### S-FLUSH — High — Live LSM can resurrect a spent output after a caught flush error

**Files:** `LsmUtxoStore.java:612–638` (publish run, `persistManifest()`, then `memtable.removeSettled`); `:390–396` (`delete`: memtable `Present` is removed with **no tombstone**, on the assumption it was never flushed); `FullNodeMain.startOverlayCheckpointLoop` catches `RuntimeException` and retries (`:2650–2656`). Follow continues on the same live store.

**Impact.** If `persistManifest` / directory fsync throws after the run is in `runs` but before `removeSettled`, a later spend sees memtable `Present` and `remove`s it. The flushed run still has the output. Live lookup can resurrect a spent UTxO. The existing crash-reopen test does not spend on the **same** instance after the fault.

**Fix.** Tombstone on spend whenever the key may already be in a published run. Or do not publish the run until manifest+fsync succeeded, and undo the `runs` prepend on failure. Stage-and-commit.

**Tests.**
- **−** create → fold → inject `MANIFEST_DIRECTORY_FSYNC` / `AFTER_MANIFEST_WRITE` → spend/fold on the **same** store → live lookup must not be Present. Today the specialist claims it is.
- **+** same sequence with no fault → Tombstone both live and reopen.
- Existing `flushCrashPublishesOnlyACompleteOldOrNewGeneration` closes and reopens; that is not this bug.

---

### P-PEEL — High — Script unwrap is not the pinned deserializer

**Files:** `Phase2Validator.peelToFlat:741–746` unwraps **every** whole-buffer CBOR bytestring. Pinned `SerialiseViaFlat`: exactly one wrapper. `tryUnwrap` returns null if `position() != length` (`:757–758`), so a legal V1/V2 **outer remainder** is left as raw Flat and fails. Pinned: remainder tolerated for V1/V2, rejected for V3.

**Impact.** False-reject of legal V1/V2 remainder scripts; false-accept of double-wrapped scripts the reference refuses. `OnChainScriptDifferentialTest` copies the same recursive peel (`:292–294`) and cannot catch the mismatch.

**Fix.** One wrapper. Version-gated remainder. Fail closed on two wrappers.

**Tests.**
- **−** two wrappers → fail (reference).
- **−** one wrapper + V3 remainder → fail.
- **+** one wrapper + V1/V2 remainder → succeed.
- **−** raw Flat at the ledger boundary → fail.
- Do not use the differential test as the oracle for the peel itself.

---

### A-ERA — High — Era registry does not dispatch, and it lies about Dijkstra

**Files:** `network-protocols/.../era/Era.java:93–104` (`DIJKSTRA.codecsImplemented = false`, `forgeImplemented = true`); `HeaderFacts.Era`; `ConsensusHeaderProjection.Era`; `LedgerAccountingProvider.eraForProtocol:1483–1495` (`default -> "CONWAY"` — protocol major 12 is Conway). No `EraCodec` type exists. Tests lock `codecsImplemented == false` (`EraTest`, `Regression_adversarial_m06_m07_dijkstra_codec_gate`).

**Impact.** Any caller that trusts the registry will skip Dijkstra codecs that already run. N2C/accounting era labels absorb PV12 as Conway. Three enums can drift by hand. ADR-0012's "fail loud at unregistered" is not the runtime.

**Fix.** One `Era` identity. Flip `codecsImplemented` to match reality, or stop calling Dijkstra codecs when it is false. `eraForProtocol` fail-loud / `Era.forProtocolMajor` for unknown majors. Delete or delegate the consensus duplicates.

**Tests.**
- **−** protocol major 12 is **not** Conway.
- **+** majors 9–11 are Conway.
- Unregistered major throws.
- The three enums cannot drift (single source or generated equality test).

---

### L-CKPT — High — Checkpoint resume still drops `rewardFeeSnapshot`

**Files:** `LedgerState.java:2937–2941` (restore re-derives from live `pots.fees()`); `LedgerStateCheckpointCodec` has `pendingTreasuryDonation` (v6, FIXED) and **no** `rewardFeeSnapshot`. HashMap pre-size from file `n` still at codec `:530+` and `GovStateCheckpointCodec.java:446+` (S-4).

**Impact.** Mid-epoch checkpoint + resume → first post-restore reward pot consumes live fees, not frozen `ssFee`. σ / reward divergence until the next freeze. Opt-in (`-Dcardano.bean.ledger.checkpoint=true`) but unconditional in the codec.

**Tests.**
- **−** cut checkpoint after fees accrued mid-epoch; restore; `rewardFeeSnapshot` must equal the frozen SNAP value, **not** `pots.fees()`.
- **+** round-trip includes `rewardFeeSnapshot` (new format version).
- **−** map count `2^29` → bounded reject, not OOME.

---

### N-TXS — High — Standing BlockTxsOffer pull still stalls the vote drain

**Files:** `LeiosEbFollower.java:1343–1373` (`BlockTxsOffer` still `pullClosure` on the standing fetch channel); `TARGETED_REPLY_TIMEOUT_NANOS = 10s` (`:1117`). Vote window `[announce+3, +7]` (~4 s). Bare `BlockOffer` was moved to the throwaway puller (`:1323–1329`); txs offers were not.

**Impact.** A complete-but-slow or silent txs offer delays every subsequent `Votes` item on that standing link past usefulness. Seeded votes on reconnect wait behind the same pull.

**Fix.** Same as `BlockOffer`: do not inline-pull on the standing notify thread. `closureOffered` / ladder only. Bound standing fetch well under `L_vote` if a standing pull must remain.

**Tests.**
- **−** `BlockTxsOffer` whose txs reply is silent for 10 s, then a `Votes` item: votes must be stored inside the vote window, not after the fetch timeout.
- **+** txs offer with an immediate complete closure still deposits.
- **Regression name:** `Regression_standing_txs_offer_must_not_block_vote_drain`.

---

### M-BATCH — High if R1 armed — Reorg batch drops the spent-input union

**Files:** `MempoolPruneBlockSink.java:313–328` (accumulates `pendingSpentInputs`); `:499–515` copies `pendingIds` then **assigns `pendingSpentInputs = new ArrayList<>()`** before `mempool.pruneConfirmed(ids, pendingSpentInputs, slot)`.

**Problem.** Confirmed ids are copied; spends are discarded. A complete union becomes `[]`. A fail-closed `null` (undecodable / missing EB closure) is also replaced by `[]`. `ReorgCoordinator` brackets every branch apply (`ReorgCoordinator.java:202`) — the hot follow path.

With `-Dcardano.bean.mempool.reval.noop` (R1), empty non-null spends mean “no watched input was spent” (`Mempool.java:3776–3780`). A foreign chunk that double-spends a held input without confirming the held tx skips the overlay rebuild. Defaults off; magic-164 has armed similar flags before.

**Fix.** Copy `pendingSpentInputs` (including `null`) **before** clearing, and pass that copy to `pruneConfirmed`.

**Tests.**
- **−** `beginReorgBatch` + foreign block spending a held input, R1 on: held tx **must be dropped** after `endReorgBatch`. Today it is not.
- **+** same with the copied union; `null` poison still forces the full pass.
- Existing `Regression_r1_prune_sink_reports_spent_inputs_or_declines` never drives the batch flush.

---

### L-TERM — Medium-High — `validCommitteeTerm` still assumed true

**Files:** `RatifyLoop.java:50–53, 172–186`. Accept conjunction has delay, prev-action, treasury (dead, L-RAT), and `acceptedByEveryone`. No max-term check. `Governance.UpdateCommittee` already carries `added` terms (`Governance.java:229–234`).

**Tests.**
- **−** `UpdateCommittee` member expiry `currentEpoch + maxTerm + 1` → not enacted.
- **+** expiry `== currentEpoch + maxTerm` → enacted (inclusive).
- **−** same after a same-epoch `ParameterChange` that lowers `committeeMaxTermLength`.

---

### L-A4r — Medium — Isolated fork does not re-arm intra-candidate enactment

**Files:** `BlockValidator.forkFor:321–334` (FIXED: snapshots the value, not the live supplier); `SinglePeerValidationWindow.java:169–170` never re-arms `enactedProtocolMajor` after a candidate hard-fork.

**Tests.** Existing `Regression_a4_fork_loses_enacted_protocol_major` covers inherit vs default. **Missing:** script gated differently at majors 10 and 11 on a candidate that enacts inside the branch.

---

### L-TRACK — Medium — σ tracker still skips novel earlier-slot blocks

**Files:** `SnapshotUtxoLsm.applyDiff:580–617` (FIXED: same-slot different hash throws; earlier slot inside the rollback window and not `alreadyApplied` throws). `LedgerStateTracker.java:342–364` only mirrors the **same-slot** half and still **returns** on earlier slots.

**Tests.** `Regression_novel_earlier_slot_block_is_not_silently_dropped` covers LSM. **Missing −:** tracker earlier-slot novel point inside the window → fail loud, not skip.

---

### N-SDU — Medium — SDU deadline is split and cannot interrupt a blocked read

**Files:** `StreamBearer.java:42, 63–97`; `Mux.java:450, 482–485`. Two `readFully` calls, each 60 s → ~118 s per SDU (DEF-14). Deadline checked **before** `in.read`; a blocked read is not given remaining-time `SO_TIMEOUT`. N2C Unix streams do not honour `SO_TIMEOUT` (`NodeToClientServer.java:81–83`).

**Tests.** `Regression_ar404_bearer_per_sdu_deadline` uses a non-blocking 1-byte stream — not this bug. **−** blocking stream past the deadline must throw; late last chunk must not succeed; header+payload share one deadline.

---

### P-FLAT — Medium-High — Flat grammar still diverges

**File:** `UplcFlatDecoder.java`. DEF-05 BLS constants: **FIXED** (`:540–553`); test is top-level only.

Still open: UTF-8 `new String(..., UTF_8)` replacement (`:524–526`) vs `decodeUtf8'` fail; filler skips bits rather than `0*1` (`:301–309`); PV11 Constr fields unbounded (`:677–688`) vs 1024; integer cap 4096 bits vs unbounded Natural (false-reject).

**Tests.**
- **−** malformed UTF-8 STRING constant → fail (REPORT), not U+FFFD.
- **−** Constr fields 1025 at PV11 → fail; **+** 1024 succeed.
- **+** nonempty `list blsG1` also throws (extend `Regression_def05_reject_flat_bls_constants`).

---

### P-EQ — Medium — `equalsData` is structurally correct and asymptotically heavier than charged

**Files:** `BuiltinData.java:188–245`; `BuiltinCbor.MAX_DATA_DEPTH = 100_000`. Re-decodes/copies at every node. Cost O(bytes × depth), not O(B^D). Charge is linear in Data size.

**Tests.** Nested list vs budget; instrument before rewrite. Do not "fix" by changing equality.

---

### M-GOD2 — Medium — Phase-2 still runs under the mempool monitor

**Files:** `Mempool.java:1751` (`synchronized admit`), `:4313–4345`, comment `:4211–4216`. CapacityPolicy extract did not move CEK. `-Dcardano.bean.mempool.ingest.shedThrough` + `atCapShedOldest` re-opens the flood (`MempoolTxConsumer.java:145–166`).

**Tests.** **−** admit Plutus while a second thread times `forgeSnapshot` / prune wait. **+** CEK off-monitor or a documented admission timeout.

---

### M-EBTTL — Medium — EB reservation expires while the EB is still certifiable

**Files:** `LeiosProducerNotifier.java:240–247`; `LeiosParams` cert deadline typically announce+15; notifier test **requires** re-queue after expiry (`LeiosProducerNotifierTest.java:206–215`). RB packing excludes reserved ids only while reserved (`ProducerWiring.java:582–592`).

**Tests.** **−** reserve, expire, re-admit, pack RB, then certify the old EB → must not double-apply. **+** RB packing refuses or the EB is aborted at deadline. I6 must not select a reserved id.

---

### N-HS — Medium — Handshake fail-open residues

**Files:** `NodeToClientHandshake.java:106–113, 151` (`query` discarded, then `acceptVersion`). N2N correctly replies and refuses (`HandshakeServer.java:142–148`). `RelayUpstreamClient.java:273–283` negotiates `initiatorOnly=true` then starts responders.

**Tests.** **−** N2C `query=true` → `MsgQueryReply` / refused, no protocol threads. **+** producer dial proposes `initiatorOnly=false`.

---

### S-PRUNE — Medium — Drop-timeout leaves an unreopenable segment layout

**Files:** `ImmutableDb.java:575–599, 416–424, 652–655`. `dropSegment` on drain timeout leaves the file; prune continues; reopen requires consecutive ids.

**Tests.** **−** pin segment 0, prune below 0–1 with 2 retained, close, reopen → today discontinuous ids. **+** no pin → reopen succeeds. Existing `Regression_lowlvl12_dropsegment_bounded_spin` does not close/reopen.

---

### L-NET — Medium — Create-side address check skipped when `networkId < 0`

**Files:** `LedgerValidator.java:1413–1416`. Relaxed mempool sets `networkId = -1` (`Mempool.java:1158`). W-2 regressions construct `new LedgerValidator(utxo, null, 0)` so the gate is on.

**Tests.** **−** `networkId == -1` must still reject `Malformed` at create (split network nibble from shape). Pointer type-4/5 `length >= 32` is not CIP-19 structure (`Addresses.java:126`).

---

### L-GOV2 — Medium — Missing-action votes leak; one-shot enactor fail-opens

**Files:** `GovState.applyAll:196–202`; `DeferredRules.java:56–61`; `GovernanceEnactor.java:178–186`. `requireDisallowedVoters` only when `govStateRequired` (`LedgerValidator.java:1546–1578`; FullNodeMain does wire it).

**Tests.** **−** vote on unknown `GovActionId` with `requireGovState()` → `GovActionsDoNotExist` and **no** extra `GovState` entry. **−** CC vote on `NoConfidence` / SPO vote on `TreasuryWithdrawals` → `DisallowedVoters`.

---

### ARCH-GOD — Medium — Extracts added seams; control flow stayed and grew

**Evidence (baseline `config/architecture/file-size-baseline.tsv` vs `wc -l` at HEAD):**

| File | Baseline | Now |
|---|---|---|
| `FullNodeMain.java` | 5961 | **6319** (+358) after “extract 22 named wiring stages” |
| `MultiPeerFollower.java` | 5472 | **5490** |
| `Mempool.java` | 4819 | **4832** |
| `LedgerState.java` | 2770 | **3102** (+332) |
| `LedgerValidator.java` | 2544 | **2395** (WitnessValidator extract, still ≫ 1000) |
| `LeiosProducerService.java` | 3656 | **3654** |
| `ChainDb.java` | 1834 | **1825** (`VolatileFragment` is a real extract) |

`scripts/check-file-size-trend.sh` **warns and exits 0** unless `BEAN_FILE_SIZE_TREND_STRICT=1`. It is not in `policy-check`.

`WitnessValidator` (643 lines) is a genuine ADR-0015 split. `ProducerWiring`, `FailOpenDecision`, `MultiPeerBranchLedgerGate`, `VolatileFragment` are genuine seams. None of them took the control-flow out of the god files. ADR-0015 is still **Proposed**. ADR-0012 `EraCodec` does not exist. ADR-0035 is still **Proposed** while Leios is a live producer path.

---

### ARCH-DUAL — Medium — Dual paths that can (and do) diverge

1. **Single-peer vs multi-peer follow.** `NodeFollower` still exists (~1958 lines). Multi-peer is what `--peers` runs. Ledger gate default MONITOR. Header posture also differs (`EnforcementPosture.java:28–32`).
2. **GovernanceTracker vs `LedgerAccountingGovernanceState`.** L-GOV.
3. **Decide vs apply vs vote for Dijkstra hierarchies.** L-GB.
4. **Demo Leios vs CIP Leios.** `ArchitectureTest.leiosDemoWireDoesNotLeakIntoConsensus` is real; magic-164 forges the demo stack (`LeiosVoteTally` + `signDemoVote`). CIP `EbCertVerifier` is a second certifier.
5. **Two CBOR profiles.** `BuiltinCbor` vs `:cbor` — documented, must not be "unified".
6. **Two rollback UTxO engines.** `SnapshotUtxoLsm` is live; `RollbackUtxoStoreSupport` (~2020 lines) still ships as the crash/fault harness **and** a second story.
7. **Follow vs mempool phase-2.** Mempool default on; follow follows `--enforce-validation`. Same key, different default (`Mempool.java:4172–4178`).
8. **`N2nDuplex` exists; two orchestrators remain.** `N2nSplitBoundaryTest` only asserts a package name.

---

## Architecture (intended vs actual)

### What now holds (do not re-litigate)

- **ADR-0008/0009 module direction** is CI-enforced: `scripts/check-dependency-direction.sh` R1–R9, `config/architecture/module-layers.tsv`, `scripts/check-native-access.sh` (flag + source `Linker`/`SymbolLookup`/`System.load` scan), `ArchitectureTest` sodium-consumer manifest both ways, ledger↛consensus/network source rules. `crypto` is pure JVM; `BlsVote` lives there and latches a sodium backend.
- **`N2nDuplex`** is a real type in `node-diffusion` (better than the ADR's `node-app/.../relay/` location) and both follow paths start it.
- **`VolatileFragment`** owns ChainDb's volatile trio; bulk reorg publishes one view.
- **Publication / three-owner cut** (ADR-0042) is fail-closed. Orphan root dirs are not included projects.
- **`Mempool` in `ledger-conway`** is an ADR-0009 decision, not a violation.

### What the ADRs still claim that the code does not do

| ADR | Claim | Code |
|---|---|---|
| 0012 | `EraCodec` facade; fail-loud unregistered; M7.0 implemented | `Era` enum only; three duplicates; Dijkstra codecs run while `codecsImplemented=false`; `eraForProtocol` default Conway |
| 0015 | UTXOW extract until `LedgerValidator` ≪ 1000 | class exists; file still 2395; status Proposed |
| 0017 | one duplex, one follow topology | two follow classes; vacuous `N2nSplitBoundaryTest` |
| 0035 | Proposed; no codecs against moving CDDL; M9.0 foundation | live producer + demo wire in main |
| 0009 plan | `make verify-rules` | target does not exist; gates run from `policy-check` / `boundary-check` |
| EnforcementPosture | multi-peer is the enforcing topology | ledger gate default MONITOR |
| `Era.java:47–54` | Conway fully implemented; other eras recognised but not decodable | Dijkstra is decoded, forged, and partially validated |

### Policy/gate gaps

| Gate | Does | Gap |
|---|---|---|
| `check-dependency-direction.sh` | R1–R9 | Not era dispatch, not UTXOW, not “one duplex” |
| `check-native-access.sh` | Flag + downcall allow-list | Package-prefix hole (`….crypto.sodium.`); a native type outside it is invisible |
| `ArchitectureTest` | Source-text locks | Vacuous-ArchUnit rewrite is real; does not encode 0012/0015/0017 |
| `file-size-trend` | Warns | Never fails; `FullNodeMain` +358 would only warn |
| `config-key-docs-check` | Undocumented `cardano.bean.*` ≤ 40 | Frozen debt of 40 keys |
| `test-pairing-check` | Advisory | Never fails |
| JUnit evidence | `tests` includes skipped | Skip-only suite can look executed (O1, 2026-09-08) |

### Fail-open defaults vs “enforcing node”

- `cardano.bean.multipeer.ledgerGate` default **MONITOR**
- `cardano.bean.leios.eb.enforce` default **OFF** (`FullNodeMain.java:1714`)
- Exact chain-extensions, pinned Mithril roots, bootstrap witnesses: `enforce` **and** explicit property (`EnforcementPosture.java:69–91`)
- Leios vote-closure: default MONITOR; unknown values fall back to monitor (`FullNodeMain.java:308–326`)
- Dijkstra tag-19 PoP: fail-open if unwired (`DijkstraLedgerValidator.java:1038–1068`)
- `RelayEgressAuth.load` fail-open
- `#77` header quorum fail-open — **intentional**, does not adopt
- Leadership compiled default ENFORCE; live mainnet/preprod typically `-Dcardano.bean.peer.leadership.off=true`
- Mempool phase-2 default **true**, independently of follow

`EnforcementPosture` and `DeferredRules` are honest. The operator-facing risk is `--enforce-validation` plus a MONITOR ledger gate still adopting an invalid multi-peer branch, and a deferred-rules banner that still lists HE-C3 while other half-closed rules (RATIFY treasury `Long.MAX_VALUE`) are **not** on the banner.

---

## Status of previously reported defects

| Id | 2026-09-08 / 09-15 | This HEAD |
|---|---|---|
| A1 omitted multi-peer ledger gate | Critical | **FIXED** gate; **OPEN** default MONITOR (L-A1) |
| A2 absent issuer skips ENFORCE | High | **FIXED** (`PeerHeaderValidator.java:414–447`) |
| A3 delayed forge orphan | High | **OPEN** (L-A3) |
| A4 fork loses enacted major | High | **FIXED** snapshot; **OPEN** intra-candidate re-arm (L-A4r) |
| A5 gov skips Dijkstra/EB | High | **OPEN** (L-GOV) |
| M-1(a) stakeless issuer | Critical/High | **FIXED** |
| M-1(b/c) CANNOT_FETCH / fall-through | High | **FIXED** (`MultiPeerFollower.java:4688–4708`) + held-reanchor guard |
| L1 minFee omits ex-unit charge | High | **OPEN** (L-FEE) |
| L2 explicit zero collateral | High | **FIXED** (`totalPresent()`, `Regression_l2_explicit_zero_total_collateral`) |
| L4 RATIFY treasury/committee | High | **PARTIAL** — fold exists, production treasury `Long.MAX_VALUE` (L-RAT); `validCommitteeTerm` still assumed (L-TERM) |
| L5 script wrapper | High | **OPEN** (P-PEEL) |
| L6 Flat grammar | High | **PARTIAL** — BLS constants FIXED (DEF-05); UTF-8/filler/PV11 OPEN (P-FLAT) |
| L8 / HE-C3 `script_data_hash` | High | **OPEN** (L-SDH) |
| W1 `(int) readUInt` redeemers | High | **FIXED** on Conway redeemers + segregated invalid-tx; **OPEN** W35 body (L-W35) |
| W2 output addresses | High | **MOSTLY FIXED**; skipped if `networkId < 0` (L-NET) |
| W3 CIP fetch aggregate bound | High | **OPEN** (N-W3) |
| W4 SDU interrupt | Medium | **OPEN** (N-SDU) |
| W5 native scratch leak | Medium | **FIXED** confined-arena on virtual threads; residual superseded `ofAuto` (C-SCRATCH) |
| A6 EB sidecar CRC | Medium | **FIXED** |
| DEF-07 treasury over-withdraw | High | **PARTIAL** = L-RAT |
| DEF-08 duplicate withdrawal keys | High | **FIXED** |
| DEF-06 voter hash | High | **FIXED** (crash was already overstated) |
| DEF-05 BLS flat constants | High | **FIXED** (decode-time refusal) |
| DEF-12 indefinite cert array | Medium | **NOT A DEFECT** (upstream accepts) |
| DEF-15 / GOD-2 mempool monitor | Medium | **OPEN** (M-GOD2) |
| checkpoint `pendingTreasuryDonation` | High | **FIXED** (v6) |
| checkpoint `rewardFeeSnapshot` | High | **OPEN** (L-CKPT) |
| S-1/S-2/S-3 SnapshotLoader MemPack | High | **OPEN** (L-SNAP) |
| MithrilSignerKeyStore fsync | High | **FIXED** (`force(true)` + dir fsync) |
| EB unbounded retention (W2 09-08) | High | **FIXED** (`EB_RETENTION=1024`, 128 MiB) |
| `61da2b98c` novel earlier-slot | — | **FIXED** in LSM; **OPEN** in tracker (L-TRACK) |
| `1ef5d53ed` undecodable tx wedge | — | **FIXED** |
| `87b85c098` A1 gate | — | landed; default MONITOR remains |
| W36 partial withdrawals (`a0ac351aa`) | — | **IMPLEMENTED** (`== W36`, recursive provided scripts, overlay subtract) |
| Vote seed on subscribe (`6d473c830`) | — | **INCOMPLETE** (L-VOTE) |

---

## Explicit non-issues (checked and rejected)

- **Fail-open #77** does not adopt the rejected header. It refuses to ban/wedge. Tests exist (`FailOpenDecisionTest`, `Regression_77_follow_fail_open_no_ban_all_wedge`).
- **Trusted-seed `>k` re-anchor** is operator trust, not a long-range hole for untrusted peers.
- **#149 skip on unsettled σ** is still the right wedge-avoidance; A2 did not collapse it into “issuer absent.”
- **Indefinite certificate / set framing** — upstream accepts; do not “fix” to CDDL-strict (DEF-12).
- **Gate B MONITOR folding on the certificate** is a product choice (quorum authority vs local phase-1). The **bugs** are wrong measurement (L-GB, L-SLOT) and the missing vote seed (L-VOTE), not the fold-on-cert policy itself. ENFORCE is owner-gated.
- **W36 overlay subtract vs Conway zero** — equivalent on every exact-drain tx. Recursive `scriptsProvided` (parent ∪ subs) is the load-bearing half and has `Regression_w36_legacy_reference_script_on_sub_input`.
- **Sub-tx cert/gov refusal** is fail-closed liveness, not silent σ drift. Do not delete the guard without implementing ENTITIES-from-`certStateAfterSubLedgers`.
- **`publishOwnVotes` drain bound** (own batch under the read lock, `drainRemainder` after unlock) still holds; do not put `rememberForSeeding` on a path that also runs `ebTxObserver` under the store monitor while holding the committee lock.
- **Duplicate-signer quorum** on `EbCertVerifier` is distinct-before-weight.
- **KES unsigned window** — `compareUnsigned`; a `kesPeriod ≥ 2^63` rejects.
- **`ipow(Long.MIN_VALUE)`** — unreachable from leader math.
- **`Main` 2-arg `ChainDb`** — diagnostic follower, documented default-OFF.
- **Gradle include list vs orphan dirs** — exact 18 projects; orphans are not built.
- **ARCH-5 genesis↔replay cycle** — closed (`GenesisUtxo` in `node.genesis`).
- **ARCH-6 split `crypto` package** — closed (BlsVote 2026-09-16).
- **Collateral ada-only on the balance, not per input** — Babbage; documented.
- **Empty BLS constant containers** — cons-bit 0, not decoded as points.

---

## Remediation checklist

Audience: write the **− / + / regression** tests **before** the fix. Do not change an existing test to match a broken program. Order is fix-priority, not effort.

### T0 — Test harness for this list (do first)

- [ ] One convention: every item below gets a `Regression_<id>_...` that failed on this HEAD (red) and a positive control that already passes.
- [ ] Prefer driving the **production seam** (`FullNodeMain` construction, `publishOwnVotes`, `Inputs` builders, Gate B handle) over the helper that already has a passing unit test.
- [ ] Do not arm default-OFF flags in the − case unless the test name says the flag is on.

### T1 — L-VOTE (High) — seed `publishOwnVotes`

1. Write −/+ tests listed under L-VOTE.
2. `rememberForSeeding` before `append` on `publishOwnVotes`.
3. Snapshot seed + tail under one monitor; dedup.
4. Extend `Regression_leios_vote_seed_on_late_subscribe`; do not treat `putVotes`-only as done.

**Done when:** a caster-path reconnect delivers the just-cast batch; concurrent subscribe neither drops nor duplicates.

### T2 — L-A1 (High) — multi-peer ledger admission

1. Characterization −: default MONITOR adopts an invalid forward branch (document today's default).
2. −: `ledgerGate=enforce` refuses; ChainDb unchanged.
3. Flip default to ENFORCE under `--enforce-validation`, or fail boot if MONITOR while the banner says enforce.
4. Banner / `EnforcementPosture` must not call multi-peer “enforcing” unless the ledger gate enforces.

**Done when:** `--enforce-validation --peers` cannot adopt a missing-witness / unconserved-value branch.

### T3 — L-GOV (High) — one governance fold

1. − Dijkstra RB proposal / certified-EB vote through `GovernanceTracker.applyBlock`.
2. Route `ConwayShapedBody` + EB closure, or delete the tracker.
3. Rollback/reapply parity with UTxO/σ.

**Done when:** a Dijkstra proposal tabled on a certified EB is visible to RATIFY after adopt and gone after rollback.

### T4 — L-FEE + L-SDH (High) — Plutus fee and integrity on the mempool

1. − underpriced Plutus (L-FEE); − wrong/absent key 11 (L-SDH).
2. Implement `txscriptfee` ceiling-of-sum; match key 11 on admit.
3. Follow path: monitor first.

**Done when:** bean will not forge a Plutus tx the network rejects for fee or `script_data_hash`.

### T5 — L-RAT + L-TERM (High / Medium-High) — live RATIFY inputs

1. − production `Inputs` builders with finite treasury (L-RAT).
2. Pass real treasury; delete 6-arg `Long.MAX_VALUE` overload from production.
3. `validCommitteeTerm` in the same pass (L-TERM).
4. `GovernanceEnactor` must not mark enacted on throw.

**Done when:** an over-treasury withdrawal is not in `enactedIds` when built the way `GovernanceEnactor` builds it.

### T6 — L-GB + L-SLOT (High) — Gate B decide == apply

1. Hierarchy −/+ on the handle (L-GB).
2. Slot into `DijkstraLedgerValidator.validate` (L-SLOT).
3. Share `applyLevels` with the live fold.

**Done when:** Gate B's FOLD/PARK on a two-level EB matches `UtxoBlockDiff.applyLevels` and `requireValidityInterval`.

### T7 — L-A3 (High) — one adoption generation

1. Delayed-callback −/+ with real coordinator (L-A3).
2. Bind ChainDb append and sink fold; reject stale callbacks.

**Done when:** the slot-200 / slot-190 probe cannot advance a sink to an orphan.

### T8 — L-SNAP + L-CKPT + L-W35 (High) — bootstrap / checkpoint / W35 index

1. Share facade TxIn/value decoders (L-SNAP).
2. v7 checkpoint carries `rewardFeeSnapshot` (L-CKPT).
3. `readWord32` on W35 `invalid_transactions` (L-W35).

**Done when:** hostile snapshot keys/varints reject; mid-epoch checkpoint restore preserves frozen `ssFee`; W35 `2^32` index fails decode.

### T9 — N-W3 + N-TXS + N-SDU (High / Medium) — network bounds

1. CIP fetch cap (N-W3).
2. Standing txs offer must not block votes (N-TXS).
3. One SDU deadline that can interrupt a blocked read (N-SDU).

### T10 — S-FLUSH + S-PRUNE (High / Medium) — storage continuation

1. Live spend after failed manifest fsync (S-FLUSH).
2. Prune + close/reopen (S-PRUNE).

### T11 — P-PEEL + P-FLAT (High / Medium-High) — Plutus deserializer parity

1. Wrapper/remainder matrix on `Phase2Validator.peelToFlat`.
2. UTF-8 REPORT, PV11 1024/1025, nonempty list-of-G1.

### T12 — M-BATCH + M-GOD2 + M-EBTTL (High-if-armed / Medium) — mempool/forge

1. Copy spent union in `endReorgBatch` (even if R1 stays off — the assignment is unconditionally wrong).
2. Do not re-arm R7.
3. CEK off the monitor or a latency bound.
4. Reservation TTL vs certifiability.

### T13 — A-ERA + ARCH-GOD + ARCH-DUAL (architecture)

1. Single `Era` identity; `eraForProtocol` fail-loud; flip or honour `codecsImplemented`.
2. Put `check-file-size-trend.sh` in `boundary-check`; freeze growth; STRICT after one re-seed.
3. Encode ADR-0012/0015/0017 in `ArchitectureTest` (no second `enum Era`; follow entry points must not construct ChainSync/BlockFetch outside `N2nDuplex`).
4. Collapse `--target` to a 1-peer `MultiPeerFollower`. Do not start this until T2/T3 exist — it is a behaviour merge.
5. One governance fold (T3). One Dijkstra apply path (T6). Excise or clearly harness-only `RollbackUtxoStore` facade.
6. Ratchet undocumented `cardano.bean.*` keys toward 0.
7. Add half-closed rules that are **not** on `DeferredRules` (RATIFY treasury `Long.MAX_VALUE`, Gate B parent-only apply) to the startup banner until closed.

**Done when:** `Era.DIJKSTRA.codecsImplemented` matches whether Dijkstra codecs run; `FullNodeMain` line count is not higher than the baseline without a documented split; a new `enum Era` fails CI.

### T14 — Defaults / soak-then-flip (ops, after T2–T6)

Order: bootstrap witnesses (malformed-address class) → `leios.eb.enforce` after Gate B decide==apply → tag-19 PoP fail-closed if unwired under `--enforce-validation` → leadership OFF → MONITOR → ENFORCE only with evidence. Each flip needs −/+ on the production seam **and** an `EnforcementPosture` / `DeferredRules` banner change so the boot line cannot lie.

---

## Suggested first week (if the audience can only do seven tests)

These seven failed or would fail on this HEAD and lock the worst production holes:

1. `Regression_leios_vote_seed_on_late_subscribe` twin for **`publishOwnVotes`** (T1).
2. `Inputs` builder treasury `1e9` vs withdrawal `1e9+1` through `SnapshotGovStateLoader.buildInputs` (T5).
3. Dijkstra RB proposal through `GovernanceTracker.applyBlock` (T3).
4. Underpriced Plutus minFee (T4).
5. Gate B two-level double-spend on the handle (T6).
6. W35 `invalid_transactions {2^32}` (T8).
7. `endReorgBatch` spent-union copy (T12) — even with R1 off, the argument passed today is unconditionally empty.

Then implement T1, T5, T3, T4 in that order.

---

## Artifacts

- This report: `lode/reports/2026-09-18-full-codebase-adversarial-review.md`
- Scratch: `/var/folders/pr/d_p9k5mj2ng95cw0z3b0ksy80000gn/T/grok-501/full-codebase-review-6c875a0c/`
- Specialist transcripts: Grok session subagents (Leios, Conway, Dijkstra, network, multi-peer, storage/crypto/plutus, architecture, mempool/forge)

No product code was edited. Say **implement todos** (or pick T1, T3, …) to apply fixes under TDD.
