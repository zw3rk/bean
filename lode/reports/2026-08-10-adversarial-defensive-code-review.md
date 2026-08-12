---
type: Report
title: "Adversarial defensive code review"
date: 2026-08-10
source_commit: 54eadaa97bb7bc87c98b92ee7d93ce72d347ff7d
source_branch: fix/204-incomplete-withdrawal-drain
baseline_commit: 438b86fbe4f71b0f2a77567a5eb46a0c8544479c
baseline_branch: master
readiness: READY_ZW3RK_NODE_ONLY
legal_readiness: READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY
---

# Adversarial defensive code review

## Executive summary

No Critical defect was found. The review identified **ten High-severity defects: eight in
normal/default node, single-peer, Conway-validation, and storage paths, plus two conditional on
Leios operation**. It also identified several Medium/Low availability, staged-capability, and
persistence-hardening issues.

The current `#204` withdrawal-drain work appears sound. Its atomic reward-account snapshots,
sequential overlays, fail-closed missing-state behavior, exact-tip readiness, rollback restoration,
and packed-subset rechecks materially strengthen the node. The High findings are predominantly
older behavior or validation work that the repository explicitly records as deferred.

The most consequential normal-path findings are:

- the default single-peer fork-switch path adopts candidate branches without Praos header or ledger
  validation and retains competing branch bodies without an effective cumulative bound;
- pool-registration transactions skip ADA conservation because no live production validator wires
  `CertState`;
- reference-input existence and packed-subset dependencies are not validated;
- state-dependent governance, strict CBOR, and script-integrity rejects remain outside live
  admission/follow/forge verdicts;
- deferred fsync does not cover a segment after rollover; and
- writable immutable recovery accepts missing or corrupt middle segments and can advertise the
  retained suffix as the tip.

The two Leios-conditional High findings are:

- Gate B can fold or eventually bypass a closure that was not fully decoded and validated under
  production parameters; and
- Endorser-Block transactions are removed from the mempool before the announcing Ranking Block
  commits.

This was a defensive, repository-local review. It did not access live systems, credentials, or
third-party targets; run exploit traffic; publish; deploy; push; or modify source/tests. The only
post-review repository change is this report.

## Scope and method

The review covered repository-local source, tests, and relevant history at
`54eadaa97bb7bc87c98b92ee7d93ce72d347ff7d`, six commits ahead of the recorded `master` baseline
`438b86fbe4f71b0f2a77567a5eb46a0c8544479c`.

Three cleared-context independent reviewers examined:

1. mempool admission/eviction/revalidation, forging, exact-tip readiness, self-adoption, reorgs,
   concurrency, and observability;
2. Conway/Dijkstra validation, ledger overlays, epoch/reward/withdrawal behavior, governance, and
   untrusted decoding; and
3. immutable/volatile storage, crash recovery, LSM UTxO integrity, rollback, and persistence races.

The primary reviewer then re-opened and reconciled the highest-impact call paths. In particular,
the Dijkstra finding was downgraded from a current High defect to a Medium staged-capability gap
after checking the repository's explicit `codecsImplemented=false` contract. The single-peer reorg
bypass and storage findings survived independent challenge unchanged.

Severity means:

- **Critical:** direct catastrophic compromise or consensus failure with broad, immediate reach.
- **High:** network-invalid forging/adoption, remotely triggerable resource exhaustion, material
  durability/recovery corruption, or an equivalent release-blocking invariant failure.
- **Medium:** important conditional correctness, availability, or persistence weakness with a
  narrower trigger or staged feature boundary.
- **Low:** local hardening or limited operational defect.

## High findings — normal/default paths (8)

### H-01 — Single-peer fork adoption bypasses consensus and ledger validation

**Status:** Confirmed. High confidence.

**Reachability.** This is the supported default single-peer path when `--peers` is unset; multi-peer
following is experimental and off by default.

**Evidence.** Normal blocks invoke `HeaderMonitor.check` and `BlockValidator` in
`node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java:971-986`. Non-linking fork blocks
instead go directly to `forkReorg.offer` at `NodeFollower.java:998-1002`. The bypass is explicitly
documented at
`node-app/src/main/java/com/zw3rk/bean/node/SinglePeerForkReorg.java:79-84`.

The earlier BlockFetch gate checks decoding, requested point/header identity, header fields, and
body hash only (`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/FetchedBlockVerifier.java:56-93`).
It does not verify KES, VRF, operational certificates, leadership, transaction phase 1/2, protocol
limits, or sequential nonce state. `ChainDb.switchToFork` checks ancestor depth and hash linkage,
but not those consensus/ledger rules
(`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:1001-1032`).

**Failure scenario.** The configured upstream supplies a hash-consistent fork containing an invalid
VRF/KES/opcert, an inflated block number, or invalid transactions. `SinglePeerForkReorg.decide` uses
the candidate block number for preference, and the branch is committed/replayed without either
validator. Even an honest reorg leaves `HeaderMonitor`'s nonce fold missing the adopted candidate
headers, so subsequent header validation and snapshot-path production can use stale nonce state.

**Affected invariant.** Every canonical block must be validated sequentially against the exact
candidate-parent consensus and ledger state before adoption.

**Test gap.** Reorg tests cover switching, depth, duplicates, and rollback, but not invalid candidate
headers/transactions or post-switch nonce continuity.

**Minimal remediation.** Build forkable candidate-state header, UTxO, reward, certificate, and
governance overlays from the common ancestor; validate the full branch before `switchToFork`; refuse
the switch when candidate-state validation is unavailable.

### H-02 — Single-peer competing-branch retention is cumulatively unbounded

**Status:** Confirmed remote-availability defect. High confidence.

**Reachability.** Same default single-peer fork path as H-01.

**Evidence.** The branch is an unbounded `ArrayList<ForkBlock>` at
`node-app/src/main/java/com/zw3rk/bean/node/SinglePeerForkReorg.java:111-115`. `offer` can anchor
against any block found by `ChainDb.get`, including retained immutable history
(`SinglePeerForkReorg.java:196-228`; `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:1138-1145`).
The rollback-depth check happens only after the branch becomes preferred and a switch is attempted.
Each retained `ForkBlock` keeps cloned block bytes; the per-message MUX ceiling is not a cumulative
branch ceiling.

**Failure scenario.** A peer anchors far behind the tip and streams a branch whose claimed height
does not yet beat the current tip. Full block bodies accumulate without reaching the later `k`
rejection. This can exhaust heap well before the candidate becomes preferred.

**Affected invariant.** Retention of untrusted competing-chain data must be bounded by rollback
depth and cumulative bytes before allocation/retention.

**Test gap.** The too-deep regression reaches rejection only after preference; it does not require a
pre-append `k` or byte bound.

**Minimal remediation.** Reject/reset immediately when branch depth exceeds `k`; impose a cumulative
block/byte ceiling before retaining each `ForkBlock`.

### H-03 — Pool-registration transactions bypass ADA conservation

**Status:** Confirmed consensus-validation defect. High confidence.

**Reachability.** Live Conway mempool admission, forge selection, and followed-block validation.

**Evidence.** `LedgerValidator.requireValueConservation` returns after native-asset checks whenever a
transaction contains a pool registration and either `CertState` or protocol parameters are absent
(`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:1535-1545`).
Mempool validators are constructed without `setCertState`
(`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:871-881`), as are followed-
block validators (`node-app/src/main/java/com/zw3rk/bean/node/BlockValidator.java:218-230`). A
repository-wide production search found no `setCertState` call; production `certStateSource` is used
only by monitor-only governance checks.

**Failure scenario.** A correctly witnessed pool-registration transaction spends an existing input
but creates outputs/fees that do not conserve ADA. Asset conservation still runs, but ADA equality
does not. The mempool can admit and forge a block that peers reject as value-not-conserved.

**Affected invariant.** Every transaction must conserve value, including the correct first-pool
deposit and zero deposit for re-registration.

**Test gap.** Unit tests prove the correct result only after manually injecting `CertState`; the
unwired carve-out is explicitly accepted in
`ledger-conway/src/test/java/com/zw3rk/bean/ledger/conway/LedgerValidatorTest.java:195-258`.

**Minimal remediation.** Require an atomic parent-state `CertState` in live admission/block
validation, with a sequential overlay for several registrations in one pass; otherwise fail closed.

### H-04 — Reference-input existence and forge dependencies are omitted

**Status:** Confirmed consensus-validation defect. High confidence.

**Reachability.** Live Conway admission, incremental revalidation, and forge packed-subset checks.

**Evidence.** `LedgerValidator.requireInputs` checks only spending inputs
(`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:1066-1088`). The
reference-script fee code explicitly calls a missing reference input a separate concern but treats it
as size zero (`LedgerValidator.java:605-632`). Incremental mempool revalidation checks only
`transaction().inputs()` (`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:1766-1805`),
as does the packed-subset dependency gate (`Mempool.java:2145-2207`).

**Failure scenario.** A key-spend transaction carries a nonexistent reference input, or references
an output made by a held transaction that the block packer omits. It can pass admission/revalidation
and be signed into a block with an unresolved read dependency.

**Affected invariant.** Spending and reference inputs must resolve in the progressive UTxO view;
mempool-produced read dependencies must be present in the selected block subset.

**Test gap.** Existing reference-input tests exercise Plutus script resolution, not missing
non-script reference inputs, adopted-tip invalidation, or packed-subset dependency removal.

**Minimal remediation.** Define one common read-input set (spending plus reference inputs) and use it
for admission, full/incremental rebuild, eviction replay, and `retainForgeable`.

### H-05 — Stateful governance rejects remain forgeable

**Status:** Confirmed consensus-validation defect. High confidence.

**Reachability.** Live Conway mempool and forge paths; followed blocks only monitor some subrules.

**Evidence.** Default `LedgerValidator` constructors install an empty governance resolver
(`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:133-177`).
`requireDisallowedVoters` explicitly defers votes on unresolved actions and does not judge
`GovActionsDoNotExist` (`LedgerValidator.java:901-934`). The mempool's validator factory supplies no
governance state (`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:866-881`).
Unknown-action and proposal-return-account checks are always monitor-only/fail-open in
`node-app/src/main/java/com/zw3rk/bean/node/BlockValidator.java:326-364,419-430`.

**Failure scenario.** An SPO votes on a known TreasuryWithdrawals/NewConstitution action, or any
voter targets an unknown action. Mempool resolution returns empty, so the transaction is admitted
and forged even though peers reject it as `DisallowedVoters` or `GovActionsDoNotExist`.

**Affected invariant.** Governance validation must use the exact parent governance/certificate state
before admission and signing.

**Test gap.** Tests prove rejection only with an explicitly injected resolver and deliberately assert
that unresolved votes apply; monitor tests never connect their divergence to forge eligibility.

**Minimal remediation.** Provide an atomic `GovState`/`CertState` snapshot plus sequential pass-local
overlay to mempool/forge rechecks; fail closed where completeness cannot be established.

### H-06 — Proven raw-wire and script-integrity rejects are outside live verdicts

**Status:** Confirmed family of accept-what-the-network-rejects defects. High confidence.

**Reachability.** Live Conway admission/follow/forge paths call the lenient decoders directly. The
owner-neutral public projection API enforces some of these checks, but the live node bypasses it.

**Evidence.** The repository already contains focused strict readers that document and test the
network/Bean divergence, but they are not live gates:

- parallel block-vector cardinality and index range:
  `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/StrictBlockVectorCheck.java:25-64`;
- malformed/unknown reference scripts being discarded and charged size zero:
  `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/StrictRefScriptCheck.java:27-49`;
- duplicate multiasset keys being merged:
  `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/StrictMapDuplicateKeyCheck.java:28-58`;
- signed-64 mint quantity bounds:
  `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/StrictMintQuantityCheck.java:27-39`;
- positive donation and exact standalone-envelope arity:
  `StrictDonationCheck.java:26-58` and `StrictTxArityCheck.java:23-60`.

Live block decoding pads a missing witness tail and ignores stray indices
(`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayBlockBody.java:167-184`). Live
transaction decoding skips `script_data_hash`
(`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:346-397`). The startup
deferred-rule list confirms that the live script-integrity match is not implemented
(`node-app/src/main/java/com/zw3rk/bean/node/DeferredRules.java:43-66`).

**Failure scenario.** A transaction with zero donation, duplicate asset keys, an out-of-range mint,
malformed reference script, or incorrect script integrity hash is normalized/accepted and can be
forged even though the network decoder/ledger rejects the original bytes. A malicious producer can
also supply a body-vector shape Bean normalizes but peers reject.

**Affected invariant.** Wire-level reject decisions must run before validity-relevant representation
is normalized or discarded.

**Test gap.** Crafted negatives and settled-history differential tests prove the individual reject
conditions, but deliberately assert monitor-only behavior rather than end-to-end local-submission,
follow, and forge rejection.

**Minimal remediation.** Promote the proven strict checks into the raw admission/follow boundary.
Retain original redeemer/datum bytes and active cost-model language views to enforce
`script_data_hash` before admission/signing.

### H-07 — Deferred fsync does not cover a sealed immutable segment

**Status:** Confirmed durability defect. High confidence.

**Reachability.** Production settlement uses segmented immutable storage and deferred background
fsync; the trigger is segment rollover followed by an unclean host/filesystem failure.

**Evidence.** Rollover changes `active` without forcing the old segment
(`storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java:241-247`). `ImmutableDb.sync`
forces only the new `active` channel (`ImmutableDb.java:253-257`). Production settlement appends with
`fsync=false` and records a sync debt
(`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:580-600`), then treats one later sync
as paying that debt (`ChainDb.java:709-735`).

**Failure scenario.** Segment N receives deferred appends, rolls to N+1, and the syncer forces only
N+1. A power loss can retain newer data while losing or tearing the preceding sealed segment.

**Affected invariant.** A successful coalesced sync must force every file that received deferred
writes.

**Test gap.** Deferred-fsync tests use one unlimited segment or clean close; none records which
segment channels were forced across rollover.

**Minimal remediation.** Track all dirty segments and force them in `sync`, or force a dirty segment
before sealing. Add a per-segment force test seam and rollover regression.

### H-08 — Writable recovery accepts gaps and corrupt sealed segments

**Status:** Confirmed recovery-integrity defect. High confidence.

**Reachability.** Production writable startup when the index is absent/rejected and segments are
rescanned. Corruption/loss is local, but the resulting advertised chain state is production-visible.

**Evidence.** Writable recovery selects lenient scanning
(`storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java:180-199`). Segment-id,
block-number, and slot continuity checks are guarded by `strict`
(`ImmutableDb.java:574-638`). `Segment.scan` treats malformed bytes as a recoverable tail and sets
`appendOffset` at the last complete record even for a non-final segment
(`storage/src/main/java/com/zw3rk/bean/storage/Segment.java:193-252`).

**Dynamic proof.** A bounded temporary-directory harness created one-block segments 0, 1, and 2,
deleted segment 1 and the index, then reopened writable. The reopened store reported segments 0 and
2, size 2, tip block 2, no block 1, and a readable block 2.

**Failure scenario.** Power loss, bit rot, or accidental loss of a middle segment yields a
discontinuous retained chain that opens and advertises its later tip. `ChainDb.atNumber` returns the
hole; boot replay can silently stop walking at it.

**Affected invariant.** Retained immutable history must be a contiguous prefix-to-tip chain. Only an
intentionally pruned leading prefix and a torn final active tail are recoverable.

**Test gap.** Strict read-only tests reject gaps. Writable recovery covers oldest-prefix pruning, not
middle gaps or corruption in a sealed segment.

**Minimal remediation.** Enforce continuity during writable recovery; allow lenient truncation only
in the highest segment. Fail closed or discard the entire suffix from the first invalid sealed
segment under an explicit recovery policy.

## High findings — Leios-conditional paths (2)

### H-09 — Gate B can fold or eventually bypass an incompletely validated closure

**Status:** Confirmed. High severity when Leios ledger-bearing closure folding is enabled.

**Reachability.** Requires `cfg.leiosWire() != NONE`. Full validation also depends on a live
`MultiForkUtxoSink`; otherwise the production wiring selects `ACCEPT_ALL`.

**Evidence.** `LeiosEbValidatingGate` returns `FOLD` when no live base exists
(`node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosEbValidatingGate.java:214-225`). It
constructs the bare `LedgerHandleTxApplier`, whose constructor disables fee, size, min-UTxO, and
network checks (`node-app/src/main/java/com/zw3rk/bean/node/localclient/LedgerHandleTxApplier.java:74-105`).
Defined decode failures are skipped while the remainder still returns `FOLD`
(`LeiosEbValidatingGate.java:239-287`). Production defaults Gate B to MONITOR
(`node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:2161-2198`). Even ENFORCE
eventually degrades to a body-only fold after its park window
(`node-app/src/main/java/com/zw3rk/bean/node/EbFoldingBlockSink.java:622-668`). At/below the
durable settled frontier, Gate B is bypassed entirely (`EbFoldingBlockSink.java:383-431`).

**Failure scenario.** A certified EB transaction has insufficient fees, an undersized output, or a
wrong network ID, or Bean cannot decode a genuine closure entry. Bare validation can accept it; the
decode-skip/body-only paths can continue with UTxO/CertState/σ that differs from the canonical
closure state.

**Affected invariant.** A certified ledger-bearing closure must be fully decoded and phase-1
validated atomically under the actual parameters before any effects commit.

**Test gap.** Tests pin the current skip/body-only/fallback behavior. No production-profile test
requires full phase-1 rules and all-or-nothing closure semantics.

**Minimal remediation.** Separate synthetic demo payloads from ledger-bearing operation; require a
live base, protocol parameters, and network ID in the latter; treat every undecodable ledger entry
as park/reject; do not automatically degrade correctness enforcement to body-only.

### H-10 — Endorser-Block transactions are removed before the announcing block commits

**Status:** Confirmed. High severity when Dijkstra Leios announcement forging is active.

**Reachability.** Requires Dijkstra forging with the Leios header/announcement path; ordinary Conway
forging removes transactions only in the post-append `onForged` callback.

**Evidence.** The Leios announcement source runs during body construction, before final body-size
validation, signing, and `ChainDb.addBlock`
(`consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java:895-923`). The forge can still
fail body-size validation (`ForgeLoop.java:991-997`) or lose the append race (`ForgeLoop.java:1104-1115`).
`LeiosProducerNotifier.forgeFrom` publishes the EB and immediately calls `mempool.remove`
(`node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerNotifier.java:86-129`). The
no-slot overload records the removal against `effectiveSlot`, not necessarily the prospective
announcing block slot.

**Failure scenario.** EB overflow transactions are removed, then body-size/signing/`TIP_MOVED`
prevents the Ranking Block from committing. No canonical block confirms or announces them. Even
after a successful announcement, non-certification can strand them while the Ranking Block remains
canonical, so rollback restoration does not fire.

**Affected invariant.** Destructive mempool removal must follow committed confirmation or have an
explicit abort/expiry requeue lifecycle.

**Test gap.** The existing regression pins successful early drain, not `BLOCK_TOO_LARGE`,
`TIP_MOVED`, signing failure, or a canonical-but-never-certified EB.

**Minimal remediation.** Make announcement construction non-destructive. Reserve transactions to
prevent duplicate packing; remove only on the chosen commit/certification point; requeue on abort or
deadline. The 4,096-entry drained buffer is also smaller than one supported 13,888-reference EB.

## Medium findings and staged release blockers

### M-01 — Bloom corruption can hide or resurrect UTxOs

**Status:** Confirmed local persistence-integrity defect.

`UtxoRun.open` validates structural lengths but does not checksum/cross-bind `.idx`, `.dat`, and
`.bloom` (`storage/src/main/java/com/zw3rk/bean/storage/UtxoRun.java:553-589`). A negative Bloom
answer bypasses the authoritative index (`UtxoRun.java:670-680`). A bounded reproduction zeroed a
parse-valid Bloom bit array; the exact existing key changed from `Present` to `Absent` after reopen.
Hiding a tombstone can fall through to older/base data and resurrect a spent output.

**Invariant/test gap/remediation.** Bloom filters may have false positives, never false negatives.
Tests cover round trips and truncated headers, not parse-valid bit corruption or cross-file
integrity. Checksum and cross-bind the three run files; until verified, confirm Bloom-negative
answers against the index.

### M-02 — Volatile-fragment restart data is unauthenticated and read before useful bounds

**Status:** Confirmed local persistence/resource defect.

The sidecar contains no checksum or linkage and its writer claims fsync while using `Files.write`
plus rename only
(`storage/src/main/java/com/zw3rk/bean/storage/VolatileFragmentStore.java:81-115`). The reader
performs `Files.readAllBytes` before count/field validation (`VolatileFragmentStore.java:118-170`).
`ChainDb` validates anchor, block-number continuity, and `count <= k`, but not claimed hash length,
slot order, header/body identity, parent linkage, or trailing bytes
(`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:1399-1447`). A local final-body-byte
mutation was accepted while retaining the original claimed tip hash.

**Invariant/test gap/remediation.** Fast restart must restore the exact authenticated suffix or
discard it. Existing tests cover wrong magic/truncation, not mutation, oversized input, trailing
bytes, or linkage. Stream within `k` and protocol size limits; checksum the artifact/records; verify
identity/linkage/EOF; force the temporary file and parent directory around rename.

### M-03 — σ fold failures permanently poison safety-sensitive state while production continues

**Status:** Confirmed fail-open posture; trigger is conditional on an accepted body reaching a
decoder/apply gap.

`LedgerStateTracker` defaults fold enforcement off
(`consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:104-110`). A
fold exception is counted and dropped, with effects never retried
(`LedgerStateTracker.java:331-441`). `SigmaFoldCensus` accurately describes missing delegations,
registrations, rewards, withdrawals, UTxO stake, and fees
(`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/SigmaFoldCensus.java:21-57`). Production
periodically logs the census but does not gate forging or state-dependent admission.

**Failure scenario/invariant.** Follow advances while leadership distribution and reward-account
validation continue from permanently incomplete state. State used for leadership/admission must
match the selected chain point.

**Test gap/remediation.** Tests prove counting/logging/opt-in enforcement, not quarantine or rebuild.
Keep follow live if required, but disable σ-dependent forging/admission once the census is non-clean
until a deterministic re-fold completes.

### M-04 — Self-forging loses subsequent led slots until follow/reorg healing

**Status:** Confirmed and explicitly documented availability limitation.

`ProducerWiring.composeMempoolReadiness` documents that `ForgeLoop` advances `ChainDb`, while
`onForged` drains transactions but does not apply the forged block to UTxO/reward/prune sinks
(`node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:250-286`). The regression
explicitly asserts that the next led slot is skipped until the block reaches those sinks
(`node-app/src/test/java/com/zw3rk/bean/node/Regression_204_forge_mempool_readiness.java:210-243`).

**Failure scenario/invariant.** Consecutive leadership, or an isolated node without prompt peer
echo, loses the next slot because readiness still names the parent. A self-appended block and its
derived state should advance atomically.

**Test gap/remediation.** The negative behavior is pinned; there is no positive local-self-adoption
test. Serialize self-forged blocks through the same sink coordinator immediately after append, then
publish exact-tip readiness.

### M-05 — The production forge read re-enters the mempool monitor and performs blocking I/O

**Status:** Confirmed availability defect.

The body supplier calls synchronized `mempool.size()` before the lock-free snapshot and performs
synchronous `System.out.printf` work before returning transactions
(`node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:1453-1506`;
`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:2280-2282`). Direct API
tests prove `forgeSnapshot` stays available while `size` blocks, but no test invokes the production
supplier under contention.

**Failure scenario/invariant/remediation.** Admission or phase-2 validation holds the mempool monitor
after leadership is known, or a slow `PrintStream` stalls body construction, losing the slot. Derive
the count from the immutable snapshot/published scalar and route telemetry asynchronously.

### M-06 — Dijkstra normal paths are Conway-shaped

**Status:** Confirmed staged capability gap today; High release blocker before Dijkstra codec support
is declared complete.

Normal mempool decode always uses `ConwayTx.decodeTransaction`
(`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:134-149`). At a Dijkstra
tip, admission merely rewrites the standalone envelope to three elements (`Mempool.java:1025-1048`).
Non-segregated Dijkstra Ranking Block bodies are projected through `ConwayTx.decodeBody`
(`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayBlockBody.java:225-246`). The
actual `DijkstraTx`/`DijkstraLedgerValidator` production use is confined to the Leios EB handle
applier.

This is Medium today because `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/era/Era.java:96-104`
declares `DIJKSTRA.codecsImplemented=false`, and
`ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/LeiosSpecPin.java:71-78` limits
authority to the Musashi prototype. It remains reachable through admission/forge and must block any
capability flip.

Tests for Dijkstra-native guards/subtransactions/direct deposits/account intervals stay inside
`ledger-dijkstra` or the EB applier; production-path Dijkstra tests use Conway-shaped bodies.
Dispatch raw admission/block decode by active era and preserve/apply the Dijkstra representation
before declaring the codec supported.

### M-07 — Dijkstra-specific CBOR permits duplicates and malformed credentials

**Status:** Confirmed staged-parser defect; part of the Dijkstra release blocker.

`ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTx.java:217-288` stores
Dijkstra fields in `Optional` variables, so duplicate keys 14/23/24/25/26 overwrite earlier values.
Credential decoders in `DijkstraGuards`, `RequiredTopLevelGuards`, and `AccountBalanceIntervals`
ignore exact arity, map any discriminant other than 1 to a key credential, and do not consistently
reject duplicate map/set elements. `DirectDeposits` also does not reject duplicate map keys.

Tests cover valid features and level-forbidden keys, but not duplicate novel keys, invalid
discriminants, credential arity, duplicate map/set elements, or full consumption. Use a
duplicate-rejecting original-body traversal, exact arity/discriminant checks, ordered-set uniqueness,
and EOF checks before support is enabled.

### M-08 — Multiple local pools can append a same-slot parent/child chain

**Status:** Confirmed conditional production path; current armed exact-tip gating indirectly
mitigates it.

`ProducerService.produceAll` and scheduled production invoke every elected pool serially
(`node-app/src/main/java/com/zw3rk/bean/node/forge/ProducerService.java:1287-1354`). Each
`ForgeLoop` reads the current shared tip. `ChainDb.addBlockLocked` validates only `prevHash`, not that
the child slot is strictly later
(`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:337-368`). Other state components
reject or skip non-increasing slots.

With an absent/relaxed/unarmed mempool, pool A can append at slot S and pool B then append a child at
the same S. Current exact-tip readiness usually suppresses B because A has not been self-adopted;
local self-adoption would expose the underlying store/orchestration bug unless it is fixed too.

Add an increasing-slot check at the `ChainDb` boundary and, for the linear local-store design, stop
after the first successful forge per slot while recording other elected pools as suppressed.

## Low findings

### L-01 — Relayed-to-local origin upgrade is not republished to lock-free readers

A duplicate local submission adds the held transaction ID to `localOriginIds` and bumps
`changeVersion` (`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:1049-1056`).
`refreshForgeSnapshot` returns on an unchanged `contentVersion` before republishing the cached origin
set (`Mempool.java:2232-2240`). Relaxed diffusion wakes but continues withholding the transaction
until an unrelated structural mutation. Include origin eligibility in snapshot versioning and test
immediate relayed-to-local serving.

### L-02 — Malformed UTxO checkpoint can abort or exhaust startup

Checkpoint discovery follows symlinks, loading uses unbounded `Files.readAllBytes`, schema/version/
cardinality/EOF are not fully validated, and parsing catches only `IOException`
(`consensus/src/main/java/com/zw3rk/bean/consensus/utxo/SnapshotUtxoLsm.java:939-988`). Cap the small file,
use no-follow regular-file checks, validate the exact schema/hash length/EOF, catch decoder failures,
and force file/directory rename durability.

### L-03 — `RawUtxoStore.open` retains unchecked disk arithmetic

Disk `count` is not rejected when negative and `HEADER_BYTES + count * RECORD_BYTES` is unchecked
(`storage/src/main/java/com/zw3rk/bean/storage/RawUtxoStore.java:183-207`). An overflow can pass
the size test and later drive out-of-bounds mmap access. Mirror `UtxoRun`'s nonnegative and
`Math.multiplyExact`/`addExact` checks plus whole-open arena cleanup.

## Strong areas

- **Withdrawal/reward handling on the reviewed branch.** `LedgerValidator` fails closed without an
  account view, distinguishes missing from incomplete withdrawals, and validates lookup coverage.
  `RewardAccountView` batches atomically and applies sequential effects. Block, mempool, forge, and
  EB passes pin one instant and overlay earlier accepted transactions. No branch-specific `#204`
  withdrawal defect was found.
- **Mempool state transitions.** Admission is validate-before-commit, rejected candidates do not
  evict valid entries, and structural removal rebuilds the working overlay. Exact-tip readiness
  compares slot and hash and publishes after reconciliation.
- **Direct lock-free APIs.** Immutable copy-on-write forge/provider snapshots and the dedicated
  change condition are sound in their direct APIs; the production composition issue is isolated in
  M-05.
- **Reorg recovery.** `ReorgCoordinator` checks storage switching before sink mutation, batches
  mempool pruning, and attempts to restore chain/sinks to the last fully applied point if a sink
  fails.
- **Storage hardening already present.** Strict read-only immutable scanning, current `UtxoRun`
  header arithmetic, manifest bounds, mmap lifecycle/reclamation, durable-tip-bounded folding,
  deep-reanchor fencing, and poison-on-settlement-failure materially reduce prior failure classes.
- **Untrusted-input and bootstrap improvements.** MUX recursive scanning is depth-capped; Mithril
  downloads/extraction have time/byte/entry bounds; snapshot producer policy is fail-closed by
  default on public networks.
- **Honest operational posture.** Header/phase-1 enforcement defaults on, and startup prints the
  known deferred-rule set rather than claiming every decoded rule is enforced.

## Rejected hypotheses and false positives

- **No `pendingSync` lost-update race.** Synchronized `ImmutableDb.append`/`sync` serialize the
  suspected append-versus-force interaction. The actual defect is force coverage across segments.
- **No exact-tip publication-before-revalidation bug.** Prune/rebuild paths refresh state before
  publishing the volatile exact point; rollback batching remains fail-closed.
- **No mempool/change-condition lock inversion.** The observed lock order is one-way; waiters take
  only the dedicated change lock.
- **Previously reported MUX depth and Mithril extraction issues are fixed.** MUX has a depth cap and
  Mithril archive/download code has explicit streaming/time/byte/entry limits.
- **`LeiosCertificate.decode` count allocation is dormant.** The decoder still trusts list counts
  too early, but current production paths preserve raw legacy certificate bytes and do not call it.
  It is latent hardening, not a confirmed remote path.
- **Dijkstra normal-path mismatch is not a current mainnet High.** The capability contract still
  declares Dijkstra codecs incomplete. It becomes a High release blocker before that flag flips.
- **No current `#204` withdrawal regression was found.** The negative self-forge readiness test is
  an acknowledged self-adoption availability cost, not a withdrawal-account correctness failure.

## History observations

- The pool-registration carve-out was introduced before the reviewed branch and later augmented
  with optional `CertState`, but production wiring never adopted it.
- The single-peer reorg bypass was introduced with explicit comments describing it as a residual,
  rather than being introduced by the current `#204` commits.
- The Leios pre-commit drain likewise predates the reviewed branch and documents the assumption that
  peers re-diffuse transactions after non-certification.
- The strict CBOR readers and deferred-rule banner already contain much of the proof needed for
  enforcement; the remaining defect is live-path integration.
- The reviewed branch's six commits primarily close withdrawal-account snapshot, pass-local overlay,
  forge subset, and exact-tip readiness gaps. Those changes were compared with their callers and
  regressions and did not create the findings above.

## Verification performed

All verification was bounded, local, non-destructive, and run through the repository's Make/Nix/
Gradle drivers. No tests were weakened.

```text
timeout 120s make policy-check
PASS
READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY
READY_ZW3RK_NODE_ONLY

timeout 1200s make check
BUILD SUCCESSFUL in 9s
90 actionable tasks: 1 executed, 3 from cache, 86 up-to-date
```

Independent targeted suites:

```text
timeout 240s nix develop -c gradle --no-daemon --max-workers=1 \
  --dependency-verification strict \
  :ledger-conway:test :ledger-dijkstra:test :consensus:test \
  --tests '*Regression_204*' --tests '*LedgerStateTrackerTest*'
BUILD SUCCESSFUL in 9s

timeout 240s nix develop -c gradle --no-daemon --max-workers=1 \
  --dependency-verification strict :node-app:test \
  --tests 'com.zw3rk.bean.node.forge.ProducerServiceTest' \
  --tests 'com.zw3rk.bean.node.Regression_204_forge_mempool_readiness' \
  --tests 'com.zw3rk.bean.node.relay.MempoolTxProviderLockFreeServeTest'
BUILD SUCCESSFUL in 15s

timeout 240s nix develop -c gradle --no-daemon --max-workers=1 \
  --dependency-verification strict :ledger-conway:test \
  --tests 'com.zw3rk.bean.ledger.conway.MempoolTest' \
  --tests 'com.zw3rk.bean.ledger.conway.MempoolLockFreeSnapshotTest' \
  --tests 'com.zw3rk.bean.ledger.conway.regression.Regression_leios_empty_forge_readmit_on_rollback' \
  --tests 'com.zw3rk.bean.ledger.conway.regression.Regression_204_pass_local_account_overlay'
BUILD SUCCESSFUL in 19s

timeout 180s nix develop -c gradle --no-daemon --max-workers=1 \
  --dependency-verification strict :storage:test \
  --tests ImmutableDbTest --tests ChainDbDeferredFsyncTest \
  --tests VolatileFragmentStoreTest
BUILD SUCCESSFUL in 14s

timeout 180s nix develop -c gradle --no-daemon --max-workers=1 \
  --dependency-verification strict :storage:test \
  --tests RollbackUtxoStoreTest --tests RollbackUtxoStoreSupportTest \
  --tests Regression_lowlvl3_deep_rollback_settler_race \
  --tests Regression_lowlvl7_close_synchronized_vs_append
BUILD SUCCESSFUL in 17s
```

The ordinary `check` lifecycle did not run the integration-test source sets, and several modules
reported `propertyTest NO-SOURCE`. No power-loss injection, long soak, race detector, live-network,
or deployment verification was performed.

## Residual production risks

- The default single-peer architecture still places exceptional trust in one upstream even after
  straight-line validation; fork switching is the clearest current breach of that boundary.
- Several consensus rules have proven strict implementations but remain monitor-only or unwired.
- Power-loss/rename/directory-force behavior lacks systematic fault injection.
- σ correctness still depends on every accepted body being decodable by the best-effort fold; the
  census provides honest detection but not containment.
- Exact-tip safety currently trades away consecutive self-led slots until local self-adoption is
  implemented.
- Dijkstra/Leios code is deliberately staged against a moving prototype. Its current capability
  flags must not be promoted without closing M-06/M-07 and the Leios High findings.

## Handoff

This report is findings-only. It does not authorize or begin remediation. For each accepted defect,
the smallest safe next phase is to add a negative failing regression plus the corresponding positive
case before or with the fix, preserve existing tests, and verify the exact end-to-end production
path—not only the focused helper.
