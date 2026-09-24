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

### [ ] K-VRFBIND: Bind Header VRF Verification Key to Pool's Registered VRF Key Hash
- **Severity**: Critical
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

### [ ] L-CERT: Verify Leios Endorser Block Certificates Before Applying to UTxO
- **Severity**: Critical (Leios / Dijkstra)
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

### [ ] M-ISVALID: Enforce Phase-2 Validity Tag Re-derivation in Mempool & Block Forge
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

### [ ] K-KPARAM: Make Consensus Security Parameter $k$ Dynamic from Genesis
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

### [ ] L-RSS: Enforce `maxRefScriptSizePerTx` (204,800 Bytes)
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

#### [ ] MI-ARCHLINK: `MithrilArchive` extracts through pre-existing directory symlinks
- **Severity**: High (path traversal on archive extraction)
- **File**: `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilArchive.java:266`
- **Root cause**: `resolveWithinBase` is purely lexical — `base.resolve(name).normalize()` then
  `startsWith(base)`. It never walks intermediate components, so if `targetDir` already contains a
  directory symlink, the resolved path passes the prefix check and extraction escapes through it.
- **Why this one is cheap**: the correct pattern already exists in the same package —
  `MithrilAncillaryVerifier.requireNoLinkedComponent` (`:263`) walks each component of the relative
  path. One extractor is hardened; its sibling is not. This is an inconsistently applied idea, not a
  missing one.
- **Remediation**: call the same component walk from `resolveWithinBase` before returning.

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
