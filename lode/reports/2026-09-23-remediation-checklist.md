# Cardano-Bean Remediation Checklist: Complete Defect Register & Code Grounding

This checklist provides an actionable, prioritized engineering remediation plan for all confirmed and plausible defects identified in the `cardano-bean` architecture and adversarial review. Every item is double-verified against the source tree with exact file paths, line references, failure mechanisms, and remediation actions.

---

## Remediation Priority Matrix

```mermaid
pie title Defect Severity Distribution
    "Critical (P0: Chain Fork / Remote Exploitation)" : 2
    "High (P1: Self-Orphan / Denial of Service / Desync)" : 17
    "Medium-High (P2: Integrity & State Divergence)" : 16
    "Medium (P3: Operational & Edge Robustness)" : 21
    "Low / Debt (P4: Hygiene & Structural Refactoring)" : 18
```

| Priority Tier | Count | Target Milestone | Description |
|---|:---:|---|---|
| **P0: Critical** | 2 | Immediate Block | Can force the node onto an illegitimate chain or corrupt live UTxO state. |
| **P1: High** | 17 | Sprint 1 | Blocks valid forging, causes self-orphans, permits remote node stall/exhaustion, or violates consensus bounds. |
| **P2: Medium-High** | 16 | Sprint 2 | Latent derived-state divergence, unchecked protocol limits, media fault corruption, or silent key mismatches. |
| **P3: Medium** | 21 | Sprint 3 | Subsystem resource leaks, decoder leniencies, unpruned governance tables, or operator tooling traps. |
| **P4: Architectural Debt** | 18 | Backlog | Monolithic entry point refactoring, Loom synchronization hygiene, and dead code cleanup. |

---

## Phase 1: Critical Safety & Consensus Blockers (P0)

### [x] K-VRFBIND: Bind Header VRF Verification Key to Pool's Registered VRF Key Hash — FIXED (`fa5481c24`)
- **Severity**: Critical
- **Status**: steps 1, 2, 3 and 5 done. Step 4 is **carved out** — see the scope correction below; it is a
  follow-path rejection policy change belonging to the #156 leadership-enforcement rollout.
- **Files**:
  - [`consensus/src/main/java/com/zw3rk/bean/consensus/HeaderValidator.java:166-170`](file:///Users/angerman/Projects/iohk/cardano-bean/consensus/src/main/java/com/zw3rk/bean/consensus/HeaderValidator.java#L166-L170)
  - [`node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:414-460`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java#L414-L460)
  - [`node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:589-601`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java#L589-L601)
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/PoolDistribution.java:47,64`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/PoolDistribution.java#L47)
- **Root Cause**: `HeaderValidator.verify` verifies the VRF proof against the VRF key carried in the *header* (`d.vrfVkey()`), but never verifies that `Blake2b.hash256(d.vrfVkey())` equals the pool's registered `vrfKeyHash` in the active stake distribution (`VRFKeyWrongVRFKey` clause of Praos).
- **Failure Mode**: Any registered stake pool (or any attacker when `leadership.off=true`) can grind VRF keypairs offline in microseconds to produce a proof winning every single slot, construct a fraudulent chain that out-lengths the honest chain, and `cardano-bean` will follow it while all upstream nodes reject it.
- **Remediation**:
  1. Add `byte[] registeredVrfKeyHash` parameter to `HeaderValidator.verify`.
  2. Before accepting step 3, assert `Arrays.equals(Blake2b.hash256(d.vrfVkey()), registeredVrfKeyHash)`.
  3. In `PeerHeaderValidator` and `HeaderMonitor`, extract `stake.vrfKeyHash()` and thread it to the verification call.
  4. If an issuer is absent from a settled in-force distribution, fail with `VRFKeyUnknown` rather than assigning $\sigma = 0$.
  5. Promote [`Regression_202_peer_header_vrf_key_binding_gap.java`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/test/java/com/zw3rk/bean/node/regression/Regression_202_peer_header_vrf_key_binding_gap.java) from a characterization test to an active rejection test.

---

### [x] L-CERT: Verify Leios Endorser Block Certificates Before Applying to UTxO — FIXED (`964a9fe52` + `ba51f1742`)
- **Severity**: Critical (Leios / Dijkstra)
- **Status**: `964a9fe52` added the verifier; `ba51f1742` closed the fail-open wiring that made it a
  no-op on non-producing followers, and the mirror-image wedge in `verifyCert`. See addendum 4.
  Residual: **L-CERTFOLLOW** (a follower still cannot derive the committee, so it monitors rather
  than verifies).
- **Files**:
  - [`node-app/src/main/java/com/zw3rk/bean/node/EbFoldingBlockSink.java:595, 712, 1253-1254`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/EbFoldingBlockSink.java#L595)
  - [`consensus/src/main/java/com/zw3rk/bean/consensus/leios/EbCertVerifier.java:98`](file:///Users/angerman/Projects/iohk/cardano-bean/consensus/src/main/java/com/zw3rk/bean/consensus/leios/EbCertVerifier.java#L98)
  - [`consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoteTally.java:601`](file:///Users/angerman/Projects/iohk/cardano-bean/consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoteTally.java#L601)
- **Root Cause**: `EbFoldingBlockSink` checks `if (facts != null && facts.certified())` based solely on the boolean field `header.leiosCertified()` in the block header. Neither `EbCertVerifier` nor `LeiosVoteTally.verify` has a production caller.
- **Failure Mode**: Any block producer can forge a Dijkstra block asserting `leios_certified = true` with an empty or invalid certificate. `cardano-bean` will apply the referenced EB's transactions to the live UTxO, creating persistent state divergence and orphaning all subsequent blocks.
- **Remediation**:
  1. In `EbFoldingBlockSink`, decode the `leios_cert` body segment via `DijkstraBlock.leiosCert()`.
  2. Call `EbCertVerifier.verify(...)` (or `LeiosVoteTally.verify(...)`) against the announcing RB hash, the epoch committee, and threshold $\tau$ before invoking `applyCertifiedBlock`.
  3. Reject blocks where `leiosCertified == true` but certificate is missing/invalid, and where `leiosCertified == false` but certificate is present.

---

## Phase 2: High-Severity Forge & Admission Integrity (P1)

### [x] M-ISVALID: Enforce Phase-2 Validity Tag Re-derivation in Mempool & Block Forge — FIXED (`f91ecfea0`)
- **Remediation step 3 corrected.** "Ensure `BlockForge` writes indices into `invalid_transactions`
  only based on local phase-2 script execution failures" cannot be implemented inside `BlockForge`:
  it is an encoder, it has no phase-2 seam, and its `RawTx.valid()` handling is load-bearing for the
  Dijkstra w35/w36 bodies (`Regression_w36_forge_block_transaction_is_valid` round-trips a
  deliberately invalid transaction through `ForgeLoop`). The guarantee was placed at the boundary
  instead: `Mempool.Tx.toRawTx()` — the single choke point `bodyTxs`,
  `ProducerWiring.packForForge` and `ForgeServeMain` all cross — yields no forge input for a
  transaction not locally established valid, so no such `RawTx` can reach the writer. Steps 1 and 2
  are implemented as written, in `admitInternal` and additionally in `add(Tx)`, the other funnel.
- **Blocked test (owner decision).** `ScriptValidityTagTest.standaloneFalseIsRejectedOnlyWhenOwnerGateIsEnabled`
  (`ledger-conway/src/test/.../ScriptValidityTagTest.java:114-128`) asserts that with the owner gate
  CLEARED an `is_valid=false` standalone submission is **Accepted** — the finding itself, written
  down as an expectation. It was left unedited; its name and its first assertion have to change
  together, which is an owner call, not a green-the-build edit.
- **Regressions**: `Regression_m_isvalid_peer_controlled_validity_flag` (ledger-conway, 5 tests),
  `Regression_m_isvalid_forge_never_writes_a_peer_invalid_index` (consensus, 4 tests).
- **Severity**: High
- **Files**:
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:89-95`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java#L89-L95)
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:1802-1813`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java#L1802-L1813)
  - [`consensus/src/main/java/com/zw3rk/bean/consensus/BlockForge.java:97-98, 110-112`](file:///Users/angerman/Projects/iohk/cardano-bean/consensus/src/main/java/com/zw3rk/bean/consensus/BlockForge.java#L97-L98)
- **Root Cause**: `tx.withDerivedValidity(true)` in `Mempool.java` is guarded by `if (scriptPlanEnforce)`, which defaults to `false`. The unverified wire boolean is stored and written directly into `invalid_transactions` during block forging.
- **Failure Mode**: An attacker submits a valid script-free tx with wire flag `is_valid = false`. Bean accepts it without phase-2 evaluation and packs its index into `invalid_transactions`. Stock nodes evaluate the transaction, find it valid, and reject the forged block (`ValidationTagMismatch`), orphaning the block at zero cost to the attacker.
- **Remediation**:
  1. Move `tx.withDerivedValidity(true)` out of `if (scriptPlanEnforce)` and run it unconditionally during admission.
  2. Reject any standalone transaction submission declaring `is_valid = false` on wire.
  3. Ensure `BlockForge` writes indices into `invalid_transactions` only based on local phase-2 script execution failures.

---

### [ ] M-FORGEDEP: Pass Unfiltered Mempool Snapshot to Forge Dependency Classifier
- **Severity**: High
- **Files**:
  - [`node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:412-415, 619, 625`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java#L412-L415)
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ForgeRetention.java:90-95, 124-138`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ForgeRetention.java#L90-L95)
- **Root Cause**: `retainValidAtForgeSlot` filters `forgeSnapshot` (e.g. dropping expired TTLs or EB reservations) before passing it to `packForForgeRechecked`. `ForgeRetention` builds `mempoolIds` from the filtered snapshot, causing children of dropped transactions to be misclassified as "chain-resolvable".
- **Failure Mode**: When parent tx $P$ is dropped due to TTL or EB reservation, child tx $C$ (which spends $P$'s output) is packed into the block. Because $P$ is not on-chain, the block fails validation on all nodes with `BadInputsUTxO`.
- **Remediation**:
  1. Retain the unfiltered `heldSnapshot` in `ProducerWiring`.
  2. Pass the unfiltered snapshot as the reference set to `retainForgeable` so mempool-produced inputs are recognized.
  3. Use the filtered snapshot strictly as candidate selections for packing.

---

### [x] K-KPARAM: Make Consensus Security Parameter $k$ Dynamic from Genesis — FIXED (`cc4e22385`)
- **Correction to remediation step 3**: it says "fall back to 2160 only if network is Mainnet or
  Preprod and genesis is absent", which would fail a Preview boot closed. Preview is a *published*
  Cardano network whose k (432) is as fixed as its magic, and a Preview node is routinely booted
  from a Mithril snapshot with no `--shelley-genesis` — `FullNodeSnapshotBootHarnessTest` pins
  exactly that shape. The implemented rule therefore publishes k for all three public magics
  (mainnet/preprod 2160, preview 432) and fails closed on every other magic, which both fixes
  Preview's 5× bound and leaves no network silently on mainnet's 2160.
- **Also**: `MultiPeerConfig` takes its k from `chainDb.maxRollbackDepth()` rather than re-deriving
  it, so the follower's BAN-vs-re-anchor verdict cannot drift from the bound the store enforces.
- **Residuals**: **K-KPARAM-TOOLS** (`Main`, `LeiosFollowMain`, `ForgeServeMain` have no genesis
  argument and keep mainnet's k) and **K-KPARAM-LSM** (`SnapshotUtxoStores` keeps the default
  2160-layer overlay window — over-retention only).
- **Severity**: High
- **Files**:
  - [`consensus/src/main/java/com/zw3rk/bean/consensus/ConsensusConstants.java:32`](file:///Users/angerman/Projects/iohk/cardano-bean/consensus/src/main/java/com/zw3rk/bean/consensus/ConsensusConstants.java#L32)
  - [`node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:169, 5038, 5585`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java#L5038)
  - [`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:1121-1126`](file:///Users/angerman/Projects/iohk/cardano-bean/storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java#L1121-L1126)
- **Root Cause**: `SECURITY_PARAM_K` is hardcoded to `2160`. On Preview ($k=432$) and magic-164 ($k=108$), the rollback bound is 5x to 20x too loose.
- **Failure Mode**: The node fails to ban peers presenting deep forks ($> k$), permits volatile rollbacks on blocks considered immutable by the network, and sizes fragment buffers incorrectly.
- **Remediation**:
  1. In `FullNodeMain`, read `shelleyGenesis.securityParam()`.
  2. Pass dynamic $k$ to `ChainDb.open`, `MultiPeerConfig`, and candidate fragment trackers.
  3. Fall back to 2160 only if network is Mainnet or Preprod and genesis is absent.

---

### [ ] F-P2MULTI: Wire Phase-2 Script Validation on Multi-Peer Follow Path
- **Severity**: High
- **Files**:
  - [`node-app/src/main/java/com/zw3rk/bean/node/BlockValidator.java:434-447, 642-643`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/BlockValidator.java#L434-L447)
  - [`node-app/src/main/java/com/zw3rk/bean/node/MultiPeerBranchLedgerGate.java:275`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/MultiPeerBranchLedgerGate.java#L275)
  - [`node-app/src/main/java/com/zw3rk/bean/node/EnforcementPosture.java:217-221, 269`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/EnforcementPosture.java#L217-L221)
- **Root Cause**: `MultiPeerBranchLedgerGate` calls `branchDivergencesFromLiveTip`, which invokes Phase-1 validation only (`divergencesInAccountsPass`). Phase-2 validation is never run on `--peers`, yet `EnforcementPosture` prints `phase-2 : follow enforce (halts)`.
- **Failure Mode**: Follower nodes do not validate Plutus scripts on blocks received from peers, silently adopting invalid blocks, while misleading operators into believing full validation is armed.
- **Remediation**:
  1. Add `phase2Divergences` evaluation to `MultiPeerBranchLedgerGate.validate`.
  2. If Phase-2 evaluation is deferred, update `EnforcementPosture` banner to accurately reflect `phase-2 : follow NOT EVALUATED (multi-peer)`.

---

### [ ] L-REFUND: Bound Cross-Transaction Deregistration Refunds
- **Severity**: High
- **Files**:
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:2078-2083, 2183`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java#L2078-L2083)
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:826-833`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java#L826-L833)
- **Root Cause**: `Cert.UnRegStaking` refund equality check only triggers if `registeredInTx.remove(u.stake())` is true (same-tx registration). For existing keys, the declared refund is credited verbatim to `consumed = withdrawals + explicitRefunds`.
- **Failure Mode**: An attacker registers a key for 2 ADA, and in a subsequent transaction declares an `UnRegStaking` certificate with an explicit refund of $10^{15}$ Lovelace. The transaction balances locally, resulting in arbitrary token minting and block adoption failure across the network.
- **Remediation**:
  1. Enforce `refund <= pparams.keyDeposit()` for tag 8 (`UnRegStaking`) and `refund <= pparams.drepDeposit()` for tag 17 (`UnRegDRep`).
  2. Compare against `state.stakeDeposit(cred)` once cross-tx deposit state is linked.

---

### [ ] L-COLW: Require VKey Witnesses for Collateral Inputs by Default
- **Severity**: High
- **Files**:
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/WitnessValidator.java:132-133, 283-288`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/WitnessValidator.java#L132-L133)
- **Root Cause**: `neededKeyInputs` is set to `spentInputs` unless `bootstrapWitnessEnforce` is true (default `false`). Collateral inputs are omitted from required signature verification.
- **Failure Mode**: An attacker crafts a Plutus transaction using another party's UTxO as collateral without their signature. The transaction passes admission and is forged into an invalid block (`MissingVKeyWitnessesUTXOW`).
- **Remediation**:
  1. Unconditionally set `neededKeyInputs = inputs ∪ collateralInputs` in `WitnessValidator`.
  2. Keep `bootstrapWitnessEnforce` strictly for Byron address witness verification rules.

---

### [ ] L-PPFREEZE: Compute Staking Rewards from Frozen Snapshot Parameters
- **Severity**: High
- **Files**:
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:612, 2038-2040`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java#L2038-L2040)
- **Root Cause**: `RewardsCalculator.compute` passes `poolParams`, which is the live, continuously mutated map in `LedgerState`, rather than the parameters frozen at the `go` snapshot boundary.
- **Failure Mode**: If a pool updates its reward account, margin, or pledge in epoch $E$, rewards computed at the $E \to E+1$ boundary use the new parameters instead of the parameters in effect when the stake was taken, resulting in consensus divergence on reward accounts and active stake ($\sigma$).
- **Remediation**:
  1. Include `Map<String, PoolParams> poolParams` in `StakeSnapshot`.
  2. Snapshot pool parameters alongside stake distributions during the epoch boundary rollover.
  3. Pass `snapshots.go().poolParams()` into `RewardsCalculator.compute`.

---

### [ ] P-CTXERR: Signal Context Translation Failures in Plutus V1 ScriptContext
- **Severity**: High
- **Files**:
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptContextBuilder.java:1085-1092, 1144-1147`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptContextBuilder.java#L1085-L1092)
- **Root Cause**: When translating transactions containing inline datums, reference inputs, or Byron addresses to Plutus V1 `ScriptContext`, the builder fabricates placeholder values (zero addresses, null datums) instead of failing.
- **Failure Mode**: Upstream cardano-node rejects transactions with V1 scripts referencing Babbage/Conway features (`InlineDatumsNotSupported`, etc.). `cardano-bean` fabricates dummy context values, evaluates the script, and can forge an invalid block.
- **Remediation**:
  1. Introduce an explicit `ContextError` failure channel in `ScriptContextBuilder`.
  2. Fail translation with `BadTranslation` if V1 scripts encounter inline datums, reference scripts, or Byron addresses.

---

### [ ] P-FORCE: Enforce Builtin Arity and Force Counts Immediately
- **Severity**: High
- **Files**:
  - [`plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java:457-462, 594-605`](file:///Users/angerman/Projects/iohk/cardano-bean/plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java#L457-L462)
- **Root Cause**: Forcing a `BuiltinApp` simply increments force count $f$. Partial application collects arguments without verifying that $f == \text{requiredForces}$. Full validation is deferred until final saturation.
- **Failure Mode**: An unforced or overforced builtin inside an unused lambda parameter (e.g. `[ (lam x 1) (force (builtin addInteger)) ]`) succeeds in `cardano-bean`, whereas the reference Haskell evaluator aborts with `BuiltinTermArgumentExpectedMachineError`.
- **Remediation**:
  1. In `handleReturn`'s `Force` branch, throw immediately if $f \ge \text{requiredForces}(b)$.
  2. In `applyFunToArg`'s `BuiltinApp` branch, throw immediately if $f \ne \text{requiredForces}(b)$ prior to collecting term arguments.

---

### [ ] P-DATACOST: Charge Constant-Cost Data Builtins Without Unbudgeted Subtree Traversal
- **Severity**: High (Liveness / CPU DoS)
- **Files**:
  - [`plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCostModel.java:119-123`](file:///Users/angerman/Projects/iohk/cardano-bean/plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCostModel.java#L119-L123)
  - [`plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/ExMemory.java:109, 189-221`](file:///Users/angerman/Projects/iohk/cardano-bean/plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/ExMemory.java#L189-L221)
- **Root Cause**: `argSizes` eagerly evaluates `ExMemory.memUsage` for all arguments across all builtins, even when the underlying cost model function is `constant_cost`.
- **Failure Mode**: Calling `unConstrData` on a 2 KB nested `Data` object forces recursive CBOR traversal and allocations on every call. Within `maxTxExUnits`, an attacker can trigger minutes of unbudgeted CPU stalling during mempool admission and block following.
- **Remediation**:
  1. Inspect the target `CostingFun` before computing argument sizes; skip memory calculation for arguments whose cost model terms do not read them.
  2. Cache structural memory size directly on `Const.DataValue` upon initial creation.

---

### [ ] D-BVEC: Require Strict Equality on Segregated Conway Body Vector Lengths
- **Severity**: High
- **Files**:
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayBlockBody.java:283-299`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayBlockBody.java#L283-L299)
- **Root Cause**: Segregated block body decoding iterates over `bodies.size()` and pads short witness lists with `EMPTY_WITNESS_SET_BYTES` instead of asserting equal length.
- **Failure Mode**: A block with 2 bodies and 1 witness set decodes successfully in `cardano-bean` (witness set padded with empty bytes), while cardano-node fails with a deserialization error, causing chain divergence.
- **Remediation**:
  1. Enforce `if (bodies.size() != witnessBytes.size()) throw new ValidationException(...)` unconditionally in `ConwayBlockBody.decode`.
  2. Verify that `auxByIndex.keySet()` and `invalid` indices are strictly within `[0, bodies.size())`.

---

### [ ] D-AUX: Validate `auxiliary_data_hash` and Metadata Bounds on the Block Path
- **Severity**: High
- **Files**:
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:127, 185`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java#L127)
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:525-530`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java#L525)
- **Root Cause**: `requireValidMetadata` and `checkAuxiliaryDataHash` are called exclusively in `Mempool.java:4353-4360`. Neither `LedgerValidator` nor `BlockValidator` invokes them on followed blocks.
- **Failure Mode**: A block containing a transaction with a mismatched `auxiliary_data_hash` or oversized metadata is rejected by cardano-node but accepted and applied by `cardano-bean`.
- **Remediation**:
  1. Call `requireValidMetadata(tx.auxiliaryData())` and verify `Blake2b.hash256(tx.auxiliaryData()) == tx.auxDataHash()` in `LedgerValidator.applyBlockTransaction`.

---

### [ ] N-SINK: Bound Inbound Mux Buffers and Refuse Unhandled Mini-Protocols
- **Severity**: High (Memory DoS)
- **Files**:
  - [`network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:75, 459-490`](file:///Users/angerman/Projects/iohk/cardano-bean/network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java#L459-L490)
  - [`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/relay/RelayServer.java:892-895, 1219-1220`](file:///Users/angerman/Projects/iohk/cardano-bean/network-protocols/src/main/java/com/zw3rk/bean/network/protocols/relay/RelayServer.java#L892)
- **Root Cause**: Inbound connections allocate channels on-demand for all `N2N_PROTOCOLS`. Protocols 16 and 17 (`LEIOS_ANNOUNCE`, `LEIOS_BLOCK_NOTIFY`) have 16 MiB reassembly caps but no responder threads, allowing unread buffers to accumulate.
- **Failure Mode**: An inbound connection can park ~119 MiB of unread SDUs across unhandled protocols. Over 256 connections (or reverse-SSH loopback where per-IP caps are waived), this consumes ~30 GB of heap, crashing the node.
- **Remediation**:
  1. Filter allowed mini-protocols on inbound connections strictly to those with registered, running responders.
  2. Drop connections that send SDUs for non-advertised or unhandled protocol IDs.
  3. Impose a strict aggregate unread byte ceiling across all channels on a given bearer.

---

### [ ] N-PROMO: Coordinate Upstream Relay Allowlist Promotion Before Protocol 4 `MsgInit`
- **Severity**: High (Network Liveness)
- **Files**:
  - [`node-diffusion/src/main/java/com/zw3rk/bean/node/relay/RelayUpstreamClient.java:277-283`](file:///Users/angerman/Projects/iohk/cardano-bean/node-diffusion/src/main/java/com/zw3rk/bean/node/relay/RelayUpstreamClient.java#L277-L283)
  - [`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2Client.java:156`](file:///Users/angerman/Projects/iohk/cardano-bean/network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2Client.java#L156)
- **Root Cause**: `RelayUpstreamClient` calls `RelayAuth.respond` and immediately launches `N2nDuplex.start`, which sends `MsgInit` on mini-protocol 4 before the relay has verified the authentication challenge and promoted its allowlist.
- **Failure Mode**: The relay detects an un-promoted protocol SDU, treats it as a protocol violation, and severs the bearer, disrupting block diffusion.
- **Remediation**:
  1. Introduce an explicit authentication acknowledgement message, or delay starting `TxSubmission2Client` until relay-side handshake promotion completes.

---

### [ ] L-VOTEID: Prevent Vote Re-stamping & Bitfield Corruption in Leios Vote Tally
- **Severity**: High (Leios Consensus)
- **Files**:
  - [`consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoteTally.java:239-246, 283-301, 585`](file:///Users/angerman/Projects/iohk/cardano-bean/consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoteTally.java#L283-L301)
- **Root Cause**: When a signature verifies for a seat differing from `voterId`, `resolveSignerSeat` accepts it if stake is within 1% drift. However, `signatures.put(voterId, ...)` records the *claimed* seat in the bitfield while storing the signature of the *actual* signer.
- **Failure Mode**: An attacker re-stamps a peer's vote under an unassigned seat index. The certificate bitfield marks seat $j$ as present while the aggregate signature verifies under seat $p$, causing all network verifiers to reject the generated certificate.
- **Remediation**:
  1. Fail closed on `signerSeat != voterId`; drop recovered votes from certificate construction.
  2. Ensure the certificate bitfield reflects the exact keys included in the aggregate signature.

---

### [ ] L-VFLOOD: Rate-Limit and Deduplicate Leios Vote Verification
- **Severity**: High (CPU DoS)
- **Files**:
  - [`consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoteTally.java:215-216, 288-289`](file:///Users/angerman/Projects/iohk/cardano-bean/consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoteTally.java#L288-L289)
  - [`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosResourceLimits.java:49`](file:///Users/angerman/Projects/iohk/cardano-bean/network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosResourceLimits.java#L49)
- **Root Cause**: `MAX_VOTES_PER_MESSAGE` is 65,536. For each invalid vote, `resolveSignerSeat` scans all committee seats, executing an expensive BLS pairing verify (`BlsVote.verifyDemoVote`) per seat.
- **Failure Mode**: A single junk message can trigger $>7 \times 10^6$ pairing operations on the drain thread while holding the RB monitor, starving consensus voting.
- **Remediation**:
  1. Lower `MAX_VOTES_PER_MESSAGE` to match the actual committee size bound.
  2. Cache failed `(voterId, signatureHash)` tuples to immediately reject duplicate junk votes.
  3. Abort sequential seat scans after a small bounded number of failed attempts per peer.

---

### [ ] L-GOVPARAM: Re-derive Leios Parameters on Enacted Governance Changes
- **Severity**: High (Leios Protocol Invariant)
- **Files**:
  - [`node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:6012-6028`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java#L6012-L6028)
- **Root Cause**: `LeiosParams` are resolved once at boot from the genesis file and never updated when protocol parameter updates enact new Leios settings (e.g. `leiosCommitteeSize`, $\tau$).
- **Failure Mode**: When governance enacts a new committee size, `cardano-bean` continues voting with old seat indices and threshold ratios, failing to reach valid certification.
- **Remediation**:
  1. Re-derive `LeiosParams` from enacted protocol parameters at epoch boundaries during `refreshCommittee`.

---

## Phase 3: Medium-High Correctness & Persistence Deficiencies (P2)

### [ ] L-EXU: Cap Ex-Units Before Calculating Script Fees
- **Severity**: Medium-High
- **Files**:
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:667, 680`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java#L667)
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ProtocolParams.java:397-410`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ProtocolParams.java#L397-L410)
- **Root Cause**: On the block validation path, `requireMinFee` runs before `requireExUnits`. Extreme ex-unit values in redeemers overflow `Ratio.ceilingToLong()` into `ArithmeticException`, which escapes unhandled.
- **Remediation**: Reorder checks so `requireExUnits` runs before `requireMinFee`. Use `Math.addExact` and convert overflow to `ValidationException`.

---

### [ ] L-FEE-DJ: Provide Typed Witness Set to Dijkstra `requireFeeAndSize`
- **Severity**: Medium-High
- **Files**:
  - [`ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:502, 823`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java#L502)
- **Root Cause**: Gate B calls the 2-argument `requireFeeAndSize(conway, size)`, passing `null` for the witness set, causing `txscriptfee` to be evaluated as 0.
- **Remediation**: Switch to the 3-argument overload passing `decoded.witnessSet()`.

---

### [ ] L-ENACT2: Prevent Poisoning and No-Ops in Governance Enactment Retries
- **Severity**: Medium-High
- **Files**:
  - [`node-app/src/main/java/com/zw3rk/bean/node/GovernanceEnactor.java:237-242`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/GovernanceEnactor.java#L237-L242)
  - [`node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:4453-4463`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java#L4453)
- **Root Cause**: `snapshotQueryState.enact(pp)` is updated before downstream consumers (`blockValidator`, `mempool`). If downstream throws, a retry compares `outcome.pparams()` against the already-updated `before` state and no-ops.
- **Remediation**: Stage updates; commit the served N2C query state only after validator and mempool updates succeed.

---

### [ ] L-PRET: Validate Epoch Bounds on Pool Retirement Certificates
- **Severity**: Medium-High
- **Files**:
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:425-426`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java#L425-L426)
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ProtocolParams.java:43-63`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ProtocolParams.java#L43-L63)
- **Root Cause**: `scheduleRetirement` records `p.epoch()` without verifying that `currentEpoch < p.epoch() <= currentEpoch + eMax`.
- **Remediation**: Add `eMax` to `ProtocolParams` and reject out-of-bound retirement epochs in `LedgerValidator`.

---

### [ ] L-RWPP: Refresh Reward Parameters ($\rho, \tau, a_0, n_{opt}$) on Governance Enactment
- **Severity**: Medium-High
- **Files**:
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:1577`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java#L1577)
  - [`node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:3186-3194, 4453-4463`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java#L3186-L3194)
- **Root Cause**: `seedRewardParams` is called only at boot. Enacted parameter changes update validator/mempool pparams but never refresh `rewardParams`.
- **Remediation**: Update `rewardParams` in both enactment sinks so reward and treasury calculations track enacted parameters.

---

### [ ] L-RATFRZ: Synchronize RATIFY DRep Electorate with Active Registrations
- **Severity**: Medium-High
- **Files**:
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/SnapshotGovStateLoader.java:406-407`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/SnapshotGovStateLoader.java#L406-L407)
- **Root Cause**: DReps registered post-snapshot are treated as expired during RATIFY voting tally, distorting approval ratios.
- **Remediation**: Maintain dynamic DRep registration/expiry tracking in `GovernanceTracker`.

---

### [x] L-RSS / RUL-03: Enforce `maxRefScriptSizePerTx` (204,800 Bytes) — FIXED (`22f6c661d`)
- **Severity correction**: filed P2 here; graded **CONSENSUS-CRITICAL** by
  `conformance/catalogue/19-rule-boundaries.md:139-150`. See addendum 3, which also corrects this
  entry's remediation step (it named `requireTransactionCaps`, which has no Conway production
  caller, so following it literally would have produced dead code on mainnet).
- **Residual**: **RUL-81** — Dijkstra's rule is `batchNonDistinctRefScriptsSize` against the
  governance-updatable pparam 35, batch-scoped. Conway's constant is correct there only while bean
  treats pparams 34-37 as defaults.
- **Severity**: Medium-High
- **Files**:
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java)
- **Root Cause**: The 204,800-byte cap on total reference script size per transaction is absent from runtime validator rules.
- **Remediation**: Sum original bytes of all reference scripts in `requireTransactionCaps` and reject if $> 204,800$ (`ConwayTxRefScriptsSizeTooBig`).

---

### [ ] D-BSIZE: Verify Declared `block_body_size` Matches Actual Body Byte Length
- **Severity**: Medium-High
- **Files**:
  - [`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/FetchedBlockVerifier.java:79, 174`](file:///Users/angerman/Projects/iohk/cardano-bean/network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/FetchedBlockVerifier.java#L79)
- **Root Cause**: The verifier compares declared size against `maxBlockBodySize`, but never compares declared size against the actual byte length of the body (`WrongBlockBodySizeBBODY`).
- **Remediation**: In `verifyBodyHash`, assert `expectedHeader.bodySize() == actualBodyBytes.length`.

---

### [ ] D-HDRARITY: Enforce Exact CBOR Array Lengths in Block Headers
- **Severity**: Medium-High
- **Files**:
  - [`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/BlockHeader.java:276-296`](file:///Users/angerman/Projects/iohk/cardano-bean/network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/BlockHeader.java#L276-L296)
- **Root Cause**: `BlockHeader.readPraosFields` discards the array lengths returned by `h.readArrayHeader()`.
- **Remediation**: Enforce exact array lengths (10 fields for Conway header body, 12 for Dijkstra) using `readArrayHeaderExact`.

---

### [ ] D-POP: Check Tag-19 Leios Proof of Possession in Mempool and Block Apply
- **Severity**: Medium-High
- **Files**:
  - [`node-app/src/main/java/com/zw3rk/bean/node/localclient/LedgerHandleTxApplier.java:231`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/localclient/LedgerHandleTxApplier.java#L231)
  - [`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:432-433`](file:///Users/angerman/Projects/iohk/cardano-bean/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java#L432-L433)
- **Root Cause**: The tag-19 PoP verifier is attached only to Gate B via `LedgerHandleTxApplier`. Mempool admission and standard block application store keys unverified.
- **Remediation**: Wire the PoP verifier into `LedgerValidator` and `BlockValidator`.

---

### [ ] L-POPDST: Align PoP Domain Separation Tag to Generation Prototype
- **Severity**: Medium-High
- **Files**:
  - [`crypto/src/main/java/com/zw3rk/bean/crypto/BlsVote.java:537, 549, 596-598`](file:///Users/angerman/Projects/iohk/cardano-bean/crypto/src/main/java/com/zw3rk/bean/crypto/BlsVote.java#L537)
  - [`consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosPopDst.java:70-73`](file:///Users/angerman/Projects/iohk/cardano-bean/consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosPopDst.java#L70-L73)
- **Root Cause**: `ACTIVE_POP_DST` in `BlsVote` defaults to `SIGNING_SUITE`, whereas W36 requires `POP_SUITE`.
- **Remediation**: Deprecate static `ACTIVE_POP_DST`; resolve PoP DST dynamically based on active `LeiosPrototype`.

---

### [ ] L-BODY10S: Bound Block Fetch Wait on Standing Leios Notify Thread
- **Severity**: Medium-High
- **Files**:
  - [`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/LeiosEbFollower.java:1116, 1379`](file:///Users/angerman/Projects/iohk/cardano-bean/network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/LeiosEbFollower.java#L1379)
- **Root Cause**: `fetchBlockOrNull` blocks the notify thread for up to 10 seconds per offer, starving subsequent vote processing.
- **Remediation**: Apply a 1.5-second total deadline to `fetchBlockOrNull` or offload to background worker threads.

---

### [ ] S-IMM-CRC: Verify Block Hash and Body Integrity in Settled Block Store
- **Severity**: Medium-High
- **Files**:
  - [`storage/src/main/java/com/zw3rk/bean/storage/Segment.java:36-37, 581-591`](file:///Users/angerman/Projects/iohk/cardano-bean/storage/src/main/java/com/zw3rk/bean/storage/Segment.java#L36-L37)
  - [`storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java:525-526`](file:///Users/angerman/Projects/iohk/cardano-bean/storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java#L525-L526)
- **Root Cause**: `Segment.read` returns raw block bytes without verifying CRC-32 or validating that $H(\text{header}) == \text{indexHash}$.
- **Remediation**: Verify header hash against index entry on read; add per-record checksums to immutable segments.

---

### [ ] S-IMM-DIRSYNC: Fsync Directory on Immutable Segment Rollover
- **Severity**: Medium-High
- **Files**:
  - [`storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java:253-255`](file:///Users/angerman/Projects/iohk/cardano-bean/storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java#L253-L255)
- **Root Cause**: Creating a new segment does not call `forceDirectory(dir)`. A system crash before directory metadata flushes loses the segment file while `durableTip` has already advanced.
- **Remediation**: Invoke `forceDirectory` immediately after creating each segment file.

---

### [ ] S-IMM-ENOSPC: Truncate Partial Appends on Storage I/O Failures
- **Severity**: Medium-High
- **Files**:
  - [`storage/src/main/java/com/zw3rk/bean/storage/Segment.java:517-554`](file:///Users/angerman/Projects/iohk/cardano-bean/storage/src/main/java/com/zw3rk/bean/storage/Segment.java#L517-L554)
- **Root Cause**: When an `append` operation encounters an `IOException` (e.g. disk full), it rethrows without rolling back `channel.truncate(appendOffset)`.
- **Remediation**: Catch `IOException`, execute `channel.truncate(appendOffset)`, and force metadata update before rethrowing.

---

### [ ] C-KESOC: Validate KES Hot Key Against Operational Certificate on Boot
- **Severity**: Medium-High
- **Files**:
  - [`node-app/src/main/java/com/zw3rk/bean/node/forge/PoolKeys.java:79-105`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/forge/PoolKeys.java#L79-L105)
- **Root Cause**: `PoolKeys.loadFrom` never asserts that `Sum6Kes.verificationKey(kes)` equals `opcert.hotKesVkey()` nor that `opcert.verify(coldKey)` passes.
- **Remediation**: Fail loud on boot if `kes.skey` does not match `opcert.cert` or if the cold key signature fails verification.

---

## Phase 4: Medium & Operational Vulnerabilities (P3)

- [ ] **K-FPARAM**: Read active slot coefficient $f$ from genesis on follow path; eliminate hardcoded $1/20$ in [`FullNodeMain.java:5266`](file:///Users/angerman/Projects/iohk/cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java#L5266).
- [ ] **K-ETASWALLOW**: Rethrow exceptions or halt forge loop when `FromGenesisEpochNonce` fails to fold a block VRF output.
- [ ] **F-SINKROLL**: Wrap `CompositeBlockSink.rollbackTo` in a `try/catch/addSuppressed` loop to ensure trailing sinks are rolled back even if an earlier sink throws.
- [ ] **N-BFPRE**: Check header counts before reading bodies in `BlockFetchServer`; convert `peekBlock` to an index probe to prevent unauthenticated disk exhaustion.
- [ ] **N-ACCLOG**: Rate-limit and aggregate connection rejection logs in `RelayServer` to prevent disk fill from malicious connect floods.
- [ ] **D-IDXRANGE**: Range-check `invalid_transactions` indices against `bodies.size()` in `ConwayBlockBody.java` and `ConwayTx.java`.
- [ ] **D-REFTYPE**: Replace unsafe `(int) sr.readUInt()` casts in `ConwayOutputCodec.java` with `readSmallTag` or `readUInt16Exact`.
- [ ] **D-TXOUT**: Enforce mandatory keys (0 and 1) and reject unknown keys in `ConwayOutputCodec.decodeTxOut` to conform with CDDL.
- [ ] **L-KEYREG1ST**: Update `LeiosKeyRegistrationMain` to parse all pool keys and refuse ambiguous registrations if multiple key files exist.
- [ ] **L-ENVREGEX**: Replace regex parsing in `LeiosOperatorBlsKey` with strict JSON parser to prevent silently ignoring corrupted key files.
- [ ] **L-EBMEM**: Introduce a total byte budget alongside the count bound in `LeiosRelayStore`.
- [ ] **S-EBTX-GROW**: Cap `eb-txs.dat` storage retention independently of general archival history policy.
- [ ] **S-LSM-COMPACT-HEAP**: Stream sorted keys in `LsmUtxoStore.compactOnce` via a count-tolerant `buildSorted` to avoid buffering index records on heap.
- [ ] **S-LSM-TRUNCATE**: Delete obsolete run files before persisting the empty manifest in `LsmUtxoStore.truncate`; never rewind `nextRunSeq`.
- [ ] **S-IMM-FSYNCERR**: Treat segment fsync failures as fatal errors rather than silently clearing dirty flags on retry.
- [ ] **C-KESGEN**: Thread `slotsPerKesPeriod` and `maxKesEvolutions` from genesis instead of relying on mainnet constants.
- [ ] **L-GOVPRUNE**: Prune enacted and expired governance actions in `GovState` so the active proposal set remains bounded.
- [ ] **L-PLEDGE**: Decode pool pledge using unsigned comparison (`Long.compareUnsigned`) in `StakeDelegationCerts.java`.
- [ ] **O-PEERS**: Decouple `/peers` endpoint from the public Prometheus `/metrics` port to avoid unintentional topology leakage.

---

## Phase 5: Architectural Refactoring & Technical Debt (P4)

- [ ] **Decompose `FullNodeMain.java`**:
  - Refactor the 6,441-line god-class into dedicated lifecycle coordinators:
    - `ConsensusCoordinator`: Clock, VRF, KES, and leadership scheduling.
    - `DiffusionCoordinator`: P2P peer discovery, relays, and mux dispatch.
    - `LeiosCoordinator`: Sidecar storage, committee sortition, and EB aggregation.
- [ ] **Virtual Thread Synchronization Hygiene**:
  - Replace `synchronized` blocks protecting I/O and condition waits (e.g. `selectionMonitor` in `MultiPeerFollower`, `awaitBacklogRoom` in `ChainDb`) with `ReentrantLock` and `Condition` to eliminate Loom carrier thread pinning risks.

---

## Addendum — 2026-09-24: register reconciliation and late findings

Added after an independent verification pass over this checklist. Recorded here rather than
silently edited above, so the original register and its corrections both stay readable.

### Accounting corrections to the register above

- **The register claims 74 items and contains 56.** P0/P1/P2 match exactly (2/17/16). P3 claims 21
  and lists 19. **P4 claims 18 and lists 2** — sixteen architectural-debt items are asserted in the
  priority matrix and absent from the body.
- **~50 finding IDs from the source review are absent here.** This checklist is derived from
  `2026-09-21-full-codebase-adversarial-review.md` (same IDs), not independent. Sampling confirms
  the omissions are real findings, not noise: `N-PXSPOOF` (Low-Med, PROXY header label spoofable
  under `--expect-proxy-header`), `M-PACKQ` (Low-Med, `BlockPacker` re-encodes the whole body per
  candidate), `K-GOVGUARD` (Low-Med, `GovernanceTracker` idempotency guard is slot-only).
- **Fix state is dropped.** The source review records `L-GOV` as **FIXED (`7f26c82f2`)** with
  `K-GOVGUARD` as its residual. Neither appears here, so a reader would re-open closed work.

### Scope correction: K-VRFBIND step 4 does not belong to K-VRFBIND

Step 4 as written ("if an issuer is absent from a settled in-force distribution, fail with
`VRFKeyUnknown` rather than assigning σ = 0") is **not** part of the VRF key-binding fix. It is a
follow-path rejection policy change, gated behind `lode/plan/leadership-enforcement-flip.md` — the
#156 rollout, which wedged mainnet for 9.5 days when related σ strictness was last enabled, and
whose node-1 kill-switch does not survive a reboot. The in-tree characterisation test
`Regression_202_peer_header_vrf_key_binding_gap` says so explicitly.

Steps 1–3 and 5 (the binding itself) are safe, self-contained and offline-testable. Step 4 must
stay with the #156 rollout.

### Estimation note: size these by seam, not by diff

K-VRFBIND reads as a three-line assertion. Implementing it touched **40 call sites** — 2 production
seams (`PeerHeaderValidator.HeaderCrypto`, `HeaderMonitor.HeaderCheck`), 2 production accept-all
stubs, 6 named test doubles and 30 test lambdas. `grep` found 16 of them; `compileTestJava` found
the other 24. Items that thread a new value through an interface (`F-P2MULTI`, `K-KPARAM`) should be
sized by counting implementers first.

### New defects — confirmed against source, not in the register above

#### [x] MI-ARCHLINK: `MithrilArchive` extracts through pre-existing directory symlinks — FIXED (`ec6452e2c`)
- **Severity**: High (path traversal on archive extraction) — **destructive, not just an escape**
- **File**: `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilArchive.java:266`
- **Root cause**: `resolveWithinBase` is purely lexical — `base.resolve(name).normalize()` then
  `startsWith(base)`. It never walks intermediate components, so if `targetDir` already contains a
  directory symlink, the resolved path passes the prefix check and extraction escapes through it.
- **Why this one is cheap**: the correct pattern already exists in the same package —
  `MithrilAncillaryVerifier.requireNoLinkedComponent` (`:263`) walks each component of the relative
  path. One extractor is hardened; its sibling is not. This is an inconsistently applied idea, not a
  missing one.
- **Sharpening (found while fixing)**: L-17 had already added a symlink check and its comment claims
  to cover a target that "may itself be (or sit under) a pre-planted symlink" — but the code only
  ever examined the **leaf**. Combined with `Files.deleteIfExists(out)` running *before* the write,
  a planted `base/evil -> /etc` plus entry `evil/passwd` **deletes `/etc/passwd`** whether or not
  the copy then succeeds. The harm is data destruction outside the root, not only a stray write.
- **Remediation**: call the same component walk from `resolveWithinBase` before returning. DONE.
- **Evidence**: `Regression_mi_archlink_extract_through_planted_symlink` — 2 tests, run both ways.
  With the walk removed, `extractTarZst` completes with **no exception** and the victim is
  overwritten; with it, the entry is refused and the victim is byte-identical. The pre-existing
  `MithrilArchiveTest.rejectsPathTraversalEntry` passes in **both** states, which is why this was
  never caught: it tests `../` name escapes, not resolution through a link.

#### [x] MI-STMIDX: `MithrilStmVerifier` omits the lottery index lower bound — FIXED (`af802b4c7`)
- **Severity**: ~~Medium-High~~ → **CRITICAL** (snapshot-bootstrap trust-root bypass)
- **Severity correction**: filed Medium-High by inheriting the reporting team's rating; raising it
  after tracing the call path. Each index is an INDEPENDENT lottery draw and distinct indices each
  count once toward quorum `k`. With no lower bound a party gets ~2^63 draws instead of `m`, so a
  single genuinely registered signer can grind `0, -1, -2, …` offline, keep `k` winners, and pass
  dedup, quorum, Merkle membership and aggregate BLS — all legitimately — forging a certificate for
  a protocol message the committee never certified. `MithrilSnapshotVerification:194` →
  `MithrilCertificateChain.verifyChain` → `MithrilStmVerifier.verify` is the trust root for the
  Mithril snapshot bean bootstraps from (how node-1 was built). `linksTo` pins each AVK back to
  genesis so an AVK cannot be invented — but the attacker only needs to be one of the ~240 signers
  already in it. Bean-only: the real Mithril network rejects such a certificate.
- **File**: `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/mithril/MithrilStmVerifier.java:100`
- **Root cause**: the bound check is `if (index > params.m())` only. Mithril STM lottery indices are
  1-indexed over `1 <= index <= m`, so `index = 0` and negative indices pass and are fed straight
  into `MithrilBlsVerifier.evaluateDenseMapping`.
- **Remediation**: `if (index < 1 || index > params.m()) return false;`

### Mithril signing expectation — corrects the deploy falsifier

node-1 can sign **only** `MithrilStakeDistribution`: `CardanoDatabase` self-skips on a
snapshot-booted node (`MithrilImmutableDigester.requireCovers` throws on `!db.holdsGenesis()`,
surfaced as `CARDANO_DATABASE_UNAVAILABLE`) and `CardanoTransactions` is unimplemented in bean. MSD
is certified once per 5-day epoch and the pool wins its lottery with p ≈ 0.805.

The deploy note in `zw3rk/nixops` originally said a silent epoch 658 falsifies the Mithril key-label
fix. That is wrong and would discard a working fix ~1 time in 5. Corrected in nixops `d0bd0a4`:
a signature at or after 2026-09-26T21:44:51Z confirms; silence through the 659 boundary
(2026-10-01T21:44:51Z) falsifies; silence at 658 alone decides nothing.

Separately, `MithrilImmutableDigester.collect` (`:162, 211-230`) buffers every block from chunk 0 to
`toChunk` in an on-heap `Map<Long, List<ImmutableBlock>>`, cloning bodies — an OOM on any
from-genesis node. Not reachable on node-1 (the `requireCovers` skip fires first), so it is latent
rather than live.

### L-CERT delivered but fail-open — three gaps, verified against `964a9fe52`

The L-CERT branch (`fix/l-cert-verify-eb-certificates`, worktree `.worktrees/lcert`) decodes the
certificate, adds `LeiosCertVerifier` and wires `setCertVerifier` on both fold sinks. The decode and
the verifier are right. The **wiring** is fail-open in three places, so on the node shape L-CERT was
written to defend, the fix is a no-op. All three were read in source, not inferred.

1. **The live verifier returns `true` when there is no producer.**
   `FullNodeMain.java:2313-2320`:
   ```java
   final EbFoldingBlockSink.CertVerifier liveCertVerifier =
       (certBytes, parentAnnounceHash) -> {
         LeiosProducerService lp = leiosProducerRef.get();
         if (lp != null) { return lp.verifyCert(certBytes, parentAnnounceHash); }
         return true;                       // <-- accepts any certificate
       };
   ```
   `leiosProducerRef` is set from `(cfg.leiosProduce() && producerMode) ? build… : null`
   (`:2610-2624`), so it is `null` on **every non-producing follower**. L-CERT's stated failure mode
   is "any block producer can forge a Dijkstra block asserting `leios_certified = true`" — the
   victims are followers, and followers are exactly the configuration that still accepts. Verifying
   a certificate needs the committee and τ, not a forging seat; the committee is derivable on the
   follow path (`followEpochSchedule` already feeds the producer build from it). Fail **closed**:
   with no verifier available, refuse to apply a block claiming `leiosCertified == true`.

2. **The from-genesis replay never sets a verifier.**
   `FromGenesisCertStateReplay.java:164` constructs an `EbFoldingBlockSink` through the 6-arg
   constructor (`EbFoldingBlockSink.java:538`), which defaults to `CertVerifier.ACCEPT_ALL`, and
   never calls `setCertVerifier`. So a forged certified EB anywhere in history is applied unverified
   whenever state is rebuilt from genesis — the path that reconstructs the very state the live check
   would protect.

3. **`ACCEPT_ALL` is the production default.**
   `EbFoldingBlockSink.java:212` `CertVerifier ACCEPT_ALL = (c, h) -> true;`, field default at
   `:415`, and both `setCertVerifier`/constructor coerce `null → ACCEPT_ALL` (`:565`, `:653`). A sink
   nobody wires is silently permissive, which is how (2) happens without a compiler or test signal.
   Invert the default to reject-unless-wired; that turns any future unwired sink into a loud failure
   instead of a silent bypass. This is the same `requireWiredUnderEnforce` discipline recorded as
   N-MED-05 / A-HIGH-14.

**Verdict**: hold the merge. (1) and (2) are each sufficient to leave the Critical finding open, and
"632 + 2638 tests green" does not contradict this — no test asserts the no-producer path rejects.

#### The fix L-CERT should copy is already in the same file

`EbFoldingBlockSink` has a *second* gate — `ClosureValidator` (Gate B, M9.2) — solving the identical
problem correctly. `FullNodeMain.java:1753-1760` states its rule outright:

> Default MONITOR (record the disagreement and fold the certified closure anyway — never wedge,
> WP9); flip to ENFORCE … owner-gated via `-Dcardano.bean.leios.eb.enforce=true` (mirrors the header
> / phase-2 enforce flip). **A ledger-bearing CIP closure never falls back to `ACCEPT_ALL` when its
> live handle is unavailable**: MONITOR records it BODY_ONLY (and still folds it) and ENFORCE parks
> it.

So the tree already distinguishes "cannot check" from "checked and fine", and already has the
owner-gated MONITOR→ENFORCE ladder these flips use. `CertVerifier`'s `return true` collapses that
distinction back into silent acceptance.

**Recommendation** (replaces a bare hold): give `CertVerifier` the same posture as its sibling
rather than inventing one.
- No verifier available ⇒ **not** `true`. Under MONITOR, record a distinct counter on the 🌿 status
  line (the unverifiable-certificate case is operationally different from a verified one and must be
  visible); under ENFORCE, park the CertRB.
- Derive the committee on the follow path so the common case is *verified*, not merely recorded —
  `followEpochSchedule` already supplies the epoch boundaries the producer build consumes.
- Wire `FromGenesisCertStateReplay:164` to the same verifier, and invert the `ACCEPT_ALL` default so
  an unwired sink fails loudly.

A sweep of production source for accept-all verifier defaults (`ACCEPT_ALL`, `ALLOW_ALL`, bare
`-> true` lambdas) found no *other* security gate on a silent-accept default: the remaining hits are
`ClosureValidator.ACCEPT_ALL` (documented pre-M9.2 posture, ladder above), `LiveMetrics`
`ACCEPT_ALL_MAGIC` (a metrics filter), and UPLC cost-model variant arms. `CertVerifier` is the
outlier, not the pattern.

---

## Addendum 2 — 2026-09-24: the omitted findings, enumerated

The first addendum estimated "~50 finding IDs absent". Enumerated now by diffing every finding ID in
`2026-09-21-full-codebase-adversarial-review.md` against this register: **113 IDs in the source
review, 61 here, 56 absent** (a 57th match, `BIP-340`, is a spec citation, not a finding).

### The part that matters: ten High / Med-High findings are OPEN upstream and absent here

From the source review's own "Status of previously reported defects" table (`:709-731`), which is
the authoritative open list. None of these ten appear anywhere in this register, so working the
register to completion would leave every one of them untouched:

| Id | Severity | Upstream status | Anchor given in the review |
|---|---|---|---|
| L-A1 | High | OPEN, re-ranked — "the blocker is wiring, not machinery" | ties to F-P2MULTI; `MultiPeerBranchLedgerGate.java:250-256` |
| L-SDH | High | OPEN | `ConwayTx.java:457` still `skipValue` (body key 11) |
| L-A3 | High | OPEN | `ProducerWiring.java:384-390` unchanged |
| L-SNAP | High | OPEN | `SnapshotLoader` MemPack — explicitly **not re-derived** this pass |
| N-W3 | High | OPEN | network bounds cluster (T6) |
| S-FLUSH | High | OPEN | **plus a new twin** at `SnapshotUtxoLsm.restoreSettled:782-788` |
| P-PEEL | High | OPEN | plutus-uplc |
| A-ERA | High | OPEN | `Era.DIJKSTRA.codecsImplemented=false`; `eraForProtocol` defaults Conway; era discriminants also narrowed off the wire (D-REFTYPE) |
| L-CKPT | High | OPEN (`rewardFeeSnapshot`) | S-4 `byte[]`/`ArrayList` half FIXED; `HashMap` pre-size half OPEN (Low) |
| L-TERM | Med-High | OPEN | — |

`L-SNAP` deserves a flag of its own: it is carried as High **and** listed among the things the review
states it did **not** verify this pass. It is an unknown, not a sized item.

### A severity mismatch on a consensus-critical rule

`RUL-03` (`maxRefScriptSizePerTx`, 204 800 bytes) is graded **CONSENSUS-CRITICAL** by bean's own
conformance catalogue (`conformance/catalogue/19-rule-boundaries.md:139-150`) and the review confirms
it is simply not implemented: `grep -rn "204800\|204_800"` over every `src/main` returns nothing,
`RefScriptsSizeTooBig` exists only in the N2C error codecs, and `totalReferenceScriptsSize` feeds
only the tier fee. A tx referencing > 200 KiB of reference scripts is rejected by the network and
admitted, diffused and packed by bean. It appears in this register once, as **L-RSS at P2**. A
consensus-critical admission divergence is not a P2.

### The register would also cause closed work to be re-opened

Six items are FIXED upstream; what remains open in each case is a *named residual* the register does
not carry. Anyone working from this document alone would re-derive the fix and miss the residual:

| Fixed upstream | Commit | The residual that is actually open |
|---|---|---|
| L-VOTE | `d2e08f133` | — (CORRECT + COMPLETE) |
| L-GOV | `7f26c82f2` | **K-GOVGUARD** (idempotency guard is slot-only) |
| L-GB | `30399b0f1`, `91ade5874` | **L-PARTIAL**, reward overlay |
| L-W35 | `ef54ebd75` | **D-IDXRANGE** (range half) |
| L-SLOT | `91ade5874` | **R-GATEBSLOT** (slot choice) |
| M-BATCH | `281477e7d` | **M-BATCH2** |

Three more are PARTIAL, and the register carries only the successor ID, not the lineage: L-FEE →
`L-FEE-DJ` + `L-EXU`; L-RAT → `L-ENACT2`; N-TXS → `L-BODY10S`. Those three *are* present, so they
need a cross-reference rather than new work.

### Remaining absent IDs, by severity

- **Medium (OPEN, unchanged)**: L-A4r, L-TRACK, N-SDU, P-FLAT, P-EQ, M-GOD2, M-EBTTL, N-HS, S-PRUNE,
  L-NET, L-GOV2 (missing-action half), ARCH-GOD (`FullNodeMain`, 6440 lines), ARCH-DUAL, P-CASECONST,
  P-LISTMEM. P-FLAT was sharpened upstream: a 4096-bit RSA-modulus literal zigzags to 4097 bits and
  is false-rejected by `MAX_NATURAL_BITS`.
- **Low-Med**: D-BODYREQ, L-DISJ, P-ARRLENIENT, R-GATEBSLOT, R-REUSE3X, S-UTXO-STAGE, UTX-22, UTX-32,
  RUL-38, N-PXSPOOF, M-PACKQ, K-GOVGUARD.
- **Low**: C-BATCHACC, C-SCRATCH, N-KA, N-PS, F-DEFERRED, F-TARGETSIZE, F-TICK, L-PARTIAL, O-GAUGE,
  P-VALUEAVAIL.
- **Cluster anchors** (not standalone defects — they name coverage areas): D-ENV, F-SNAPWARN,
  K-COMPOSITE3, K-OBSOLETE.

### Consequence for planning

The P4 "16 missing architectural items" from addendum 1 and these 56 IDs are the same gap seen from
two ends. **This register is a partial view of the source review and should not be used as the work
queue on its own** until the ten High/Med-High items above are folded in and RUL-03/L-RSS is
re-graded. Recommend the source review stay the system of record and this checklist be regenerated
from it, rather than maintained in parallel — the drift here was produced in two days.

---

## Addendum 3 — 2026-09-24: RUL-03 / L-RSS implemented, and a correction to its remediation step

### The remediation step as written would have been dead code

The L-RSS entry says: "Sum original bytes of all reference scripts in `requireTransactionCaps` and
reject if > 204,800". Following that literally produces **a no-op on Conway**.
`LedgerValidator.requireTransactionCaps` has no Conway production caller: it exists only as the
`AdmissionRules` seam created so `ledger-dijkstra` could reach Conway's private rules
(`DijkstraLedgerValidator:1197` is its sole production caller; everything else is tests). Conway's
own per-transaction rule sequences invoke the private rules directly, in their own order, and the
file says why — the rejection order is observable in reject reasons.

This is the same shape as the L-CERT finding above: a correct check installed where nothing calls
it. The difference is that here the register itself would have caused it.

The rule is therefore wired at **all three** sites, which is the discipline the file already
states in two places — *"Adding a rule to this sequence means adding it to the seam too, else the
Dijkstra per-level path drops it."*

1. `applyBlockTransaction` — the block path, on the unconditional side (before the `is_valid`
   split), because RUL-03 is a LEDGER rule that binds regardless of the phase-2 outcome.
2. `applyTransaction` — the admission path, so bean does not admit and then diffuse or pack one.
3. `requireTransactionCaps` — the seam, so the Dijkstra top level keeps it.

### The machinery was already correct; only the comparison was missing

`totalReferenceScriptsSize` already implemented `txNonDistinctRefScriptsSize` exactly — summing
`UtxoEntry.refScriptSize` (the `originalBytes` size) over `inputs ∪ referenceInputs` deduplicated by
`Transaction.Input` and **not** by script hash. It fed only the min-fee surcharge. So this was a
missing comparison, not missing machinery, which is why the diff is small and the test file is not.

Both catalogue traps are pinned by regression rather than left to inspection:
- **FEE-38 (no script-hash dedup)**: one 102 401-byte script on two UTxO entries measures 204 802
  and is rejected. A `Set<ScriptHash>` would measure 102 401, accept, and diffuse a transaction the
  network rejects.
- **TxIn dedup**: an input present in *both* `inputs` and `referenceInputs` counts once. Counting it
  twice would false-reject a legal transaction — the direction that wedges a follower.
- **The bound is inclusive**: exactly 204 800 is accepted. The rule decides acceptance at one byte.

### Dijkstra: correct today, but RUL-81 must replace it

Dijkstra's rule is **RUL-81** — `batchNonDistinctRefScriptsSize` against the governance-updatable
`maxRefScriptSizePerTx` (pparam 35), scoped to the whole batch, not one level. Conway's hardcoded
204 800 is nevertheless correct on the Dijkstra path *today*, because bean reuses Conway's
`ProtocolParams`, which does not model pparams 34–37 and treats the bound at its default — the same
204 800 (`DijkstraLedgerValidator` carries a `// CLAUDE:` marker saying exactly this). When a
Dijkstra parameter type lands, this call must become the governance-driven batch-scoped measure, or
a governance raise above 204 800 turns it into a **false reject on the live magic-164 producer**.
Recorded in source at the call site and tracked here as RUL-81 (open, not in the register).

### Re-grading

L-RSS is listed at **P2**. RUL-03 is graded CONSENSUS-CRITICAL by
`conformance/catalogue/19-rule-boundaries.md:139-150`, and the gap was total — no bound existed
anywhere in `src/main`. It belongs in P1 at the lowest. The severity in this register was inherited
from the summarising pass, not from the catalogue.

---

## Addendum 4 — 2026-09-24: L-CERT fail-open FIXED (`ba51f1742`), and a correction to addendum 2

L-CERT is now closed on `fix/l-cert-verify-eb-certificates` (worktree `.worktrees/lcert`), on top of
the original `964a9fe52`. 422 tests green across every file that touches the fold sink.

### What the fix is

The verdict is **tri-state** (`EbFoldingBlockSink.CertVerdict`): VALID / INVALID / UNVERIFIABLE.
Being unable to check is not a pass and not a fail, and both collapses were live:

| Site | Was | Now |
|---|---|---|
| `FullNodeMain:2313` | `true` when no producer ⇒ silent accept on every follower | `UNVERIFIABLE` |
| `LeiosProducerService.verifyCert` | `false` when no committee ⇒ **hard reject, latent wedge** | `UNVERIFIABLE` |
| `FromGenesisCertStateReplay:164` | inherited accept-all silently | explicit, with rationale + limits |

The second one is **not in the original report** and was found while fixing. A producer at startup,
mid-rotation, or with voting suspended would have rejected every CertRB on the network — the same
missing state as the silent accept, pointed the other way.

UNVERIFIABLE takes the posture the sibling gate already defines (`FullNodeMain:1753-1760`): default
MONITOR — apply the RB **body-only**, do not fold the EB closure on an unchecked certificate, count
it under the new `LeiosClosureDivergence.Kind.UNVERIFIED_CERT` (rides the status line as
`unverified-cert=N`); ENFORCE (`-Dcardano.bean.leios.cert.enforce`) rejects. Rejecting outright
would be the opposite error — a follower that cannot yet verify would wedge, which is the #156 cost.

### Correction to addendum 2: "invert the `ACCEPT_ALL` default" was wrong

Addendum 2 recommended inverting the field default so an unwired sink fails loudly. **I tried that
first and it is the wrong tool**, on evidence:

- It broke **48 tests across ten files** — closure fetch, stalls, the repair queue, Gate B — none of
  which concern certificates. Their failures read *"the closure folded 0 times"*, pointing at the
  closure machinery rather than at the missing wiring.
- There is no clean way to scope it: the 5-arg constructor serves both tests and
  `FromGenesisCertStateReplay`, so it cannot be split by arity.

A runtime default taxes the wrong population with the wrong message. The hazard is narrower — a
*production* site that forgets to wire — so the default stays permissive and that hazard is guarded
at build time by `Regression_lcert_every_production_sink_declares_a_cert_posture`, which fails
naming the file and line. It does not mandate a posture (accept-all is right for the replay); it
mandates that the choice be written down where a reviewer sees it.

**The red run also caught a flaw in that guard**: its predicate matched `setCertVerifier` inside its
own explanatory *comment*, so a file that merely discussed wiring would have satisfied it — a
vacuous check, which is the failure mode this finding is about. It now strips comments, and a second
test pins that the predicate discriminates.

### Verified both ways

With the UNVERIFIABLE branch reverted to accept and the replay's posture removed: **15 tests, 5
failed** — the four UNVERIFIABLE-behaviour tests plus the wiring guard, which correctly named the
unwired site — while all nine original Rule A/B/C tests still passed, so the change is surgical.
Restored: **422 tests, 0 failures**.

One test literal was deliberately widened: the exact-match assertion in
`Regression_certified_eb_closure_wins_over_local_verdict` ("agreement records nothing at all") gains
` unverified-cert=0`. Intent unchanged; it now covers one more counter.

### Residual — new item, not previously tracked

#### [ ] L-CERTFOLLOW: a pure follower cannot derive the Leios committee, so it cannot verify
- **Severity**: High (it is what keeps L-CERT's common case in MONITOR rather than VERIFIED)
- **Files**: `node-app/.../leios/LeiosProducerService.java` (`CommitteeState`, `:827`, `:1878-1906`)
- **Root cause**: committee derivation is entangled with the producer's state machine — local pools,
  generations, per-RB contexts, the eager-rebinding lifecycle. There is no committee source a
  non-producing node can consume.
- **Consequence**: with the fix above, a follower's CertRBs are applied body-only and counted rather
  than folded. Safe, and strictly better than accepting — but it diverges from the canonical ledger
  for every certified EB, so a follower cannot track a Leios chain faithfully until this lands.
- **Remediation**: extract committee derivation from `LeiosProducerService` into a seam the follow
  path can drive (`followEpochSchedule` already supplies the epoch boundaries the producer build
  consumes), then wire it as the `CertVerifier` when no producer exists.
- **Not urgent for magic-164**: darwin-2 runs `--leios-produce` in producer mode, so its
  `leiosProducerRef` is non-null and its certificates verify as before — this change does not alter
  its behaviour.
