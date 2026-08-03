---
type: Report
title: "Consensus and release-readiness defect review"
date: 2026-08-03
source_commit: 872fb72fe4c6d6ccf83f1c17fa54c98822c5cbf0
source_branch: master
---

# Consensus and release-readiness defect review

## Executive summary

The reviewed patch is **not ready for release, publication, or production adoption**. The review
identified **51 actionable defects: 22 P1, 27 P2, and 2 P3**. The passing `make policy-check` and
`make check` results do not offset that conclusion: several findings show that those gates either do
not exercise the promised condition or treat missing evidence as success.

The highest-risk defects can:

- ratify Conway governance actions one epoch early or change the proposal order after restart;
- change or reject validator-observable Plutus data during snapshot restore;
- accept protocol-version-invalid certificates or malformed Dijkstra bodies;
- install turbo-fetched blocks that were not requested, or leave nonce, ChainDb, and UTxO at
  different points after a partial failure;
- restore the wrong epoch nonce or DRep/committee state and then make consensus decisions from it;
- replay length-preserving storage corruption as canonical ledger history;
- forge from a mempool view that is not bound to the adopted ledger point;
- exhaust heap through an allegedly bounded Mithril response; and
- falsely emit release, cold-resolution, settled-writer, or checkpoint-soak success.

The defects are not isolated edge cases. They cluster around five architectural weaknesses:

1. **Persistence loses consensus-relevant representation.** Map order, duplicate entries, byte-string
   chunking, proposal order, option presence, epoch-start snapshots, and per-transaction slot
   bindings are collapsed into less expressive Java structures.
2. **Cross-component updates are described as atomic but are sequential.** Turbo updates nonce,
   ChainDb, and UTxO without a shared commit/rollback boundary; storage publication similarly relies
   on rename without completing the durability protocol.
3. **Fail-closed paths are not actually fail-closed.** Missing repository resolution, empty soak
   work, absent shadow crossings, unreadable diagnostics input, extra indefinite-array fields, and
   failed peer probes can all be accepted or reported as healthy.
4. **Restart state is reconstructed from the wrong temporal view.** Live DRep state is seeded from
   an epoch-start snapshot, governance ratification uses the current proposal set rather than the
   frozen set, and retained history is folded before the saved nonce is loaded.
5. **Tests prove local round trips and happy paths, not external invariants.** A mirrored malformed
   encoder/decoder can self-roundtrip; a quorum test that receives only responders cannot reason
   about configured non-responders; and a clean soak report does not establish that its decisive
   transition was exercised.

## Scope and evidence

This report analyzes the reviewer output against the current worktree at branch `master`, commit
`872fb72fe4c6d6ccf83f1c17fa54c98822c5cbf0`. It is a source-and-test audit, not a fresh release
certification. Independent subsystem inspection substantiated the implementation mechanism behind
all 51 findings. The reviewer reported that `make policy-check` and the full `make check` suite pass;
those commands were not rerun for this report because the issue is missing or incorrect negative
coverage rather than an existing failing check. This report did not publish artifacts, deploy
software, access credentials, or perform live-system work.

Local inspection confirmed the implementation mechanisms described by the findings. Where the
finding compares Bean behavior with Cardano ledger or protocol semantics, the required upstream
behavior is taken from the review and should be locked down with authoritative fixture or
differential tests as part of remediation.

### Finding distribution

| Area | P1 | P2 | P3 | Total | Principal consequence |
|---|---:|---:|---:|---:|---|
| Release, build, and boundary gates | 3 | 3 | 0 | 6 | A cut can be mislabeled or falsely certified |
| Ledger, governance, and canonical decoding | 9 | 3 | 0 | 12 | Accepted ledger state can diverge across nodes/restarts |
| Adoption, synchronization, forging, and live state | 6 | 5 | 0 | 11 | Arbitrary or partially applied chain state; invalid forging |
| Storage integrity and lifecycle | 1 | 5 | 0 | 6 | Corrupt or non-durable restart state; resource exhaustion |
| Secrets and bounded external I/O | 1 | 3 | 0 | 4 | Heap exhaustion or recoverable signing material |
| Peer and diffusion liveness | 0 | 4 | 0 | 4 | Quorum/diffusion behavior degrades silently |
| Diagnostics and release evidence | 2 | 3 | 0 | 5 | A broken transition can be reported clean |
| Benchmarks and fixtures | 0 | 1 | 2 | 3 | Misleading performance result and leaked resources |
| **Total** | **22** | **27** | **2** | **51** | — |

In this report, **P1** means release-blocking correctness, security, or certification failure;
**P2** means an important integrity, durability, liveness, or measurement defect that requires
resolution or explicit acceptance before release; and **P3** means a localized defect with limited
systemic impact. Priority is not an implementation order: some P2 gate and persistence fixes should
land before later P1 verification can be trusted.

## Release decision

**Decision: reject the patch in its current form.** Do not treat `READY_ZW3RK_NODE_ONLY`, a successful
empty-cache invocation, a clean checkpoint soak, or a staged distribution as acceptance evidence
until the corresponding gate defects are fixed and their negative controls pass.

The minimum safe response is:

1. keep publication and deployment blocked;
2. add a failing regression test for every P1 and every consensus/storage-sensitive P2 before or
   with its fix;
3. correct the ledger and decoder invariants before producing new checkpoints or snapshots;
4. correct restart/turbo atomicity before enabling accelerated sync in an accepted build;
5. repair the release gates and rerun them with deliberate negative fixtures; and
6. require cross-restart and fault-injection evidence, not only ordinary unit-suite success.

## Detailed findings

### A. Release, build, and repository-boundary gates

#### RG-01 — Restore system properties to forked JVMs (P1)

**Evidence.** `buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts:41-43` configures only
`maxHeapSize`, reading the new `zw3rk.test.maxHeap` property. It does not forward the retained
supported prefixes (`cardano.bean.`, `bean.`, `devnet.`, `pluc.`, `onchain.`, `preview.`, `sentry.`,
`staking.`, and `soak.`) to `Test` or `JavaExec`, and it no longer honors the retained
`cardano.bean.test.maxHeap` name.

**Impact.** Opt-in tests can silently skip while Gradle itself sees the flag, and forked node tasks
can use default protocol or runtime settings. A green suite can therefore describe a different
configuration from the one the operator requested.

**Required correction.** Forward the explicitly supported property namespaces into every forked
`Test` and `JavaExec` task, and retain the documented heap-property alias. Keep the allowlist narrow
enough that unrelated Gradle/JVM secrets or machine-local properties are not copied implicitly.

**Regression proof.** Add a forked probe test and JavaExec fixture that assert one representative
property from every supported prefix arrives byte-for-byte; add positive tests for both heap names
and a negative test showing an unrelated property is not forwarded.

#### RG-02 — Resolve the supplied repository during cold checks (P1)

**Evidence.** `Makefile:71-73` runs `clean check` in the multi-project source build. Retained Bean
dependencies remain Gradle project dependencies, so this invocation can succeed even when
`ZW3RK_ARTIFACT_REPOSITORY_URI` names a repository that does not exist.

**Impact.** `cut-cold-check` claims exact, empty-cache artifact resolution without proving that any
retained Bean artifact can be resolved from the supplied immutable repository.

**Required correction.** Add an isolated consumer-resolution phase that has no project substitution
path, requests the exact cut coordinates from only the supplied repository, and verifies the
repository ledger/checksums before running the source suite. A nonexistent or incomplete repository
must fail before success is printed.

**Regression proof.** Run the cold target against (a) a nonexistent repository, (b) a repository
missing one retained artifact, (c) an artifact with a wrong checksum, and (d) the complete staged
repository, each with a fresh absent `GRADLE_USER_HOME`. Only (d) may pass.

#### RG-03 — Reject forbidden source trees in `policy-check` (P1)

**Evidence.** `Makefile:31-34` scans a fixed list of Gradle/configuration files. It does not enumerate
top-level source projects and does not consume
`config/architecture/zw3rk-node-runtime-forbidden-projects.txt`. A new `bean-wallet/` or
`sentry-agent/` tree can therefore remain invisible while `READY_ZW3RK_NODE_ONLY` is emitted.

**Impact.** The repository's principal materialization-boundary gate can certify a tree that violates
the explicit zw3rk node-only ownership boundary.

**Required correction.** Make the authoritative forbidden-project inventory part of
`policy-check`, validate that it is present/sorted/unique, and fail on any matching directory,
included project, source package, or publication coordinate. Also compare discovered top-level
project trees with the retained allowlist so a novel owner project cannot bypass a name-only list.

**Regression proof.** Add shell fixtures for `bean-wallet/`, `sentry-agent/`, a forbidden included
project, a forbidden un-included directory, and an unknown project-like source tree. Preserve a
positive retained-only fixture that emits `READY_ZW3RK_NODE_ONLY`.

#### RG-04 — Bind publication versions to the checked-out commit (P2)

**Evidence.** `build.gradle.kts:19-22` falls back from commit-checked `beanCutSha` to the consumer-side
`ZW3RK_ARTIFACT_VERSION`. Direct `cut04PublishLocalArtifacts` execution can therefore label current
HEAD bytes with an older immutable coordinate.

**Impact.** Immutable coordinates can cease to identify immutable source, defeating provenance,
dependency verification, and reproducibility.

**Required correction.** Require the commit-bound producer property for every publication task and
derive the version exclusively from the verified checked-out commit. Reserve
`ZW3RK_ARTIFACT_VERSION` for consuming already-published artifacts.

**Regression proof.** Publication configuration must fail when `beanCutSha` is absent, malformed, or
different from HEAD, including when `ZW3RK_ARTIFACT_VERSION` is otherwise valid. It must succeed only
with the full current commit and publish under its derived 12-hex version.

#### RG-05 — Build distribution JARs with the advertised cut version (P2)

**Evidence.** `scripts/stage-local-node-distribution.sh:128-130` invokes `:node-app:installDist`
without `-PbeanCutSha`. The generated launcher/provenance can advertise the requested cut while the
first-party JARs are `0.0.0-unpublished`, or an ambient consumer version can label them as a
different cut.

**Impact.** The distribution is internally inconsistent and cannot provide commit-bound artifact
provenance.

**Required correction.** Resolve the exact source commit once, pass it explicitly as
`-PbeanCutSha=<full HEAD>` to `installDist`, and prevent ambient consumer variables from selecting a
producer version. Verify every first-party JAR manifest/name against the distribution provenance.

**Regression proof.** Stage with no ambient version and with a deliberately conflicting ambient
version. Both must produce only the HEAD-derived cut version; a requested non-HEAD source SHA must
fail.

#### RG-06 — Read the producer entry point from the manifest (P2)

**Evidence.** `scripts/stage-local-node-distribution.sh:232-237` hardcodes
`com.zw3rk.bean.node.FullNodeMain` for `run-node` and the default path despite the introduced
`Bean-Producer-Main-Class` manifest attribute.

**Impact.** A legitimate entry-point move can leave a distribution that stages successfully but
fails at launch with `ClassNotFoundException`.

**Required correction.** Extract and validate the manifest attribute during staging, write the
resolved value into the launcher, and fail staging when it is absent, duplicated, malformed, or
refers to no class in the closure.

**Regression proof.** Stage a fixture whose producer class differs from the historical name and
prove the launcher uses it; add missing/duplicate/nonexistent manifest-class negative cases.

### B. Ledger, governance, and canonical decoding

#### LG-01 — Ratify only the frozen epoch-start proposal set (P1)

**Evidence.** `LedgerAccountingGovernanceState.enact` passes the live `govState` directly to
`GovernanceEnactment.enactForEpoch` at
`ledger-conway/.../api/LedgerAccountingGovernanceState.java:381-382`. Snapshot bootstrap also does
not retain the pulser's `psProposals` view: `SnapshotGovStateLoader.java:137` skips that field. The
current `LedgerAccountingGovernanceStateTest.java:127` scenario expects a proposal tabled in E to
enact entering E+1, so the existing test embeds the timing that the finding disputes.

**Impact.** A proposal or vote arriving during epoch E can be considered at the E→E+1 boundary,
one epoch earlier than the epoch-start-frozen Conway ratification model. Live execution and resumed
execution can both diverge from peers.

**Required correction.** Store a distinct epoch-start governance proposal/vote snapshot, ratify only
that frozen view at the next boundary, and advance the frozen view after boundary processing.
Bootstrap it from the snapshot's `psProposals` rather than reconstructing it from current
`govState`.

**Regression proof.** Table and vote during E and assert non-enactment entering E+1 and earliest
eligibility entering E+2. Run the same timeline uninterrupted and with a snapshot/checkpoint restart
mid-epoch; the enacted IDs and protocol bytes must match. Correct the existing E+1 expectation only
after pinning the rule to the authoritative deployed ledger semantics.

#### LG-02 — Preserve Plutus map order and duplicate entries (P1)

**Evidence.** `LedgerSnapshotCodec.canonicalItem` sorts map entries by encoded key and throws on a
duplicate at `ledger-conway/.../api/LedgerSnapshotCodec.java:805-808`.

**Impact.** Plutus `Data.Map` is an ordered list of pairs whose order and multiplicity are observable
to validators. Restore can change valid datum semantics or reject a valid datum.

**Required correction.** Do not model Plutus maps as unique-key semantic CBOR maps during snapshot
normalization. Preserve their pair sequence and duplicates exactly, or retain the validated original
Plutus-data bytes if that is the safer persistence boundary.

**Regression proof.** Round-trip an out-of-order map, a duplicate-key map, and nested combinations;
assert pair-for-pair equality and identical validator input after restore. Include both definite and
indefinite source encodings where accepted.

#### LG-03 — Preserve Plutus chunking for large byte strings (P1)

**Evidence.** `LedgerSnapshotCodec.java:766-767` uses `readByteString()` to concatenate chunks and
`writeBytes()` to emit a single definite byte string.

**Impact.** Large Plutus byte leaves can be reconstructed in a form rejected by the upstream Plutus
decoder, even though the original datum was valid.

**Required correction.** Preserve the original valid chunk structure, or deliberately re-encode
large leaves using the required indefinite representation with chunks no larger than 64 bytes. Do
not use generic CBOR byte-string canonicalization for Plutus data.

**Regression proof.** Cover 0, 64, 65, 128, and 129-byte leaves, nested leaves, and adversarial source
chunk boundaries. Validate restored bytes with the upstream-compatible Plutus decoder, not only
Bean's reader.

#### LG-04 — Preserve current DRep state when restoring snapshots (P1)

**Evidence.** `LedgerAccountingGovernanceState.fromSnapshot` seeds live expiry and registration from
`snapshot.dRepExpiry()` and related epoch-start snapshot fields at lines 230-236 rather than from
the current `VState.vsDReps` plus its dormant-epoch counter. `SnapshotGovStateLoader.java:340`
skips the current VState DRep field, and the snapshot model has no dormant-epoch count.

**Impact.** Mid-epoch registration/update and dormant-epoch adjustments can disappear or receive the
wrong expiry. Subsequent distributions can omit an active DRep or count an expired one.

**Required correction.** Extend the loader/state model to carry the current VState DRep registry,
expiry values, and dormant counter separately from epoch-start pulser data. Restore live state from
that current view and use the frozen view only where the ledger rule requires it.

**Regression proof.** Snapshot after mid-epoch registration, update, and unregistration; snapshot
after one and multiple dormant epochs; then compare uninterrupted and resumed DRep registration,
expiry, and distribution at each later boundary.

#### LG-05 — Refresh DRep expiry on every activity transition (P1)

**Evidence.** `LedgerAccountingGovernanceState.java:333-345` refreshes expiry only for registration
and removes it for unregistration. A registered DRep vote and `UpdateDRep` do not refresh expiry,
and dormant-epoch adjustment is not represented in this transition. `UpdateDRep` is decoded by
`ConwayTx` but is omitted from `DelegationCerts` and the ledger event projection, so this is also an
event-model gap rather than only a missed branch in the expiry map.

**Impact.** An active DRep can lose voting power early, changing governance thresholds and enacted
actions.

**Required correction.** Centralize DRep activity handling and apply the ledger's refresh rule to
registration, update, and DRep voting; incorporate dormant-epoch compensation exactly once at the
appropriate boundary.

**Regression proof.** For each activity type, start just before expiry, perform the activity, and
assert the new expiry/distribution across the next boundaries. Add no-activity and repeated dormant
epoch controls to prevent over-refresh.

#### LG-06 — Preserve an elected empty committee on restore (P1)

**Evidence.** `LedgerAccountingGovernanceState.fromSnapshot` sets `committeePresent` from
`!snapshot.committeeMembers().isEmpty()` at lines 229-231. This cannot distinguish an absent
committee from an elected committee with zero members.

**Impact.** Restart changes the no-confidence threshold branch and can produce a different
ratification result.

**Required correction.** Carry committee option presence explicitly through snapshot parsing and
state construction; member-map emptiness must not encode `SNothing` versus `SJust`.

**Regression proof.** Restore `SNothing`, `SJust Committee {members = {}}`, and a non-empty committee;
assert presence, threshold selection, and no-confidence outcomes remain distinct.

#### LG-07 — Preserve governance proposal order through checkpoints (P1)

**Evidence.** `GovStateCheckpointCodec.writeTabledMap` sorts proposal IDs at
`ledger-conway/.../governance/GovStateCheckpointCodec.java:144-150`, while decode reconstructs map
state in a `HashMap` at line 397. `GovernanceEnactment` iterates the resulting
proposal order while evolving parameters and delaying actions.

**Impact.** A restart can change which simultaneously eligible proposals enact and what protocol
state later proposals observe.

**Required correction.** Make chain order an explicit checkpoint field, preferably a sequence of
strict `[id, procedure]` entries, and restore into an insertion-ordered representation. Sorting may
be used for sets only where order is semantically irrelevant.

**Regression proof.** Table two or more proposals whose chain order is the reverse of ID order and
whose effects/delays interact. Compare uninterrupted enactment with encode/decode/restart parity.

#### LG-08 — Reject Leios pool keys before protocol version 12 (P1)

**Evidence.** `ConwayTx.java:590-595` unconditionally calls
`PoolParameters.readOptionalLeiosKey(r)` when scanning pool-registration certificates; no protocol
major is consulted before consuming the optional field. The same unconditional consumption appears
in `PoolParameters.java:174` and `StakeDelegationCerts.java:477`, while the relevant block caller has
the protocol major available.

**Impact.** On a pre-Dijkstra tip Bean can accept and diffuse or forge a certificate that Conway
peers reject, while also shifting the parse of every following pool field.

**Required correction.** Thread the active protocol major/era through every pool-certificate decoder
and through mempool admission. Permit the field only for protocol major 12 or later and reject,
rather than skip, an extra pre-12 field.

**Regression proof.** Use otherwise identical pool-registration certificates: pre-12 without key
must pass, pre-12 with key must fail, and v12 with/without the optional key must parse with every
later field unchanged.

#### LG-09 — Reject extra fields in indefinite Dijkstra bodies (P1)

**Evidence.** `DijkstraNonSegregatedBody.canonicalize` reads four fields and then ignores the result
of `r.tryReadBreak()` at `network-protocols/.../DijkstraNonSegregatedBody.java:228-230`. A fifth
field is silently left behind while the first four are reserialized.

**Impact.** A malformed five-field indefinite body can canonicalize to the same committed preimage
as a valid four-field body and be accepted despite violating the protocol CDDL.

**Required correction.** Structurally validate the body before accepting either the verbatim or
canonical hash candidate. For indefinite outer arrays, require the break immediately after field
four and require end-of-input after the break. Treat any extra item, missing break, or trailing bytes
as invalid/fail-closed rather than canonicalizing it.

**Regression proof.** Cover exactly four fields, five fields, missing break, early break, and trailing
data for both body-hash candidates. Only the exact four-field shape may canonicalize.

#### LG-10 — Bound checkpoint collections before allocation (P2)

**Evidence.** `GovStateCheckpointCodec.java:451-453` and similar readers use an untrusted CBOR count
in `new HashSet<>(Math.max(16, (int) (n * 2)))` without a format maximum, remaining-input bound, or
overflow-safe capacity calculation.

**Impact.** A corrupt checkpoint can cause multi-gigabyte allocation or `OutOfMemoryError` before
ordinary decode error handling can reject it.

**Required correction.** Centralize collection-count validation: require a nonnegative count no
larger than a format maximum and no larger than the minimum entries possible in the remaining input;
then convert and compute capacity with checked arithmetic and a cap. Apply an aggregate nested-item
budget as well as a per-container limit.

**Regression proof.** Feed counts near `Long.MAX_VALUE`, `Integer.MAX_VALUE`, the configured maximum,
and one beyond it with tiny payloads. All invalid cases must fail with a bounded decode exception and
stable memory use.

#### LG-11 — Wrap committee members in CBOR pairs (P2)

**Evidence.** `GovStateCheckpointCodec.writeCommitteeMember` at lines 260-262 emits a credential and
epoch as sibling values without a two-item array. The enclosing collection counts members, not
values, and the mirrored reader accommodates the same malformed framing.

**Impact.** Self-roundtrips can pass while generic CBOR validation or a future independent decoder
interprets a different structure or over-reads its container.

**Required correction.** Emit every committee member as a strict two-element array and make the
decoder require that shape. If persisted malformed checkpoints already exist, add an explicit,
versioned migration path rather than silently accepting ambiguity in the current format.

**Regression proof.** Validate the encoded tree with an independent/generic CBOR parser, assert
container counts at every level, and round-trip multiple added members. Add a versioned legacy
fixture if migration is required.

#### LG-12 — Republish local-origin-only mempool changes (P2)

**Evidence.** The duplicate-admission path at `Mempool.java:832-838` adds the transaction ID to
`localOriginIds` and bumps `changeVersion`, but `refreshForgeSnapshot()` is guarded by
`contentVersion`. Because accepted membership did not change, the lock-free
`cachedLocalOriginIds` view is not republished.

**Impact.** A relayed transaction later submitted locally remains classified as relayed by the
lock-free provider and is withheld in relaxed mode until an unrelated membership change.

**Required correction.** Give diffusion-eligibility metadata its own publication version or bump a
shared snapshot version whenever `localOriginIds` changes; refresh the immutable cache before the
top-level operation returns.

**Regression proof.** Prime the cache with a relayed transaction, resubmit the same bytes locally,
and assert immediate lock-free visibility/diffusion with no intervening add/remove. Preserve an
idempotent second local submission control.

### C. Adoption, synchronization, forging, and live ledger state

#### SF-01 — Load the saved nonce before refolding retained history (P1)

**Evidence.** `FullNodeMain.java:3360-3366` creates a genesis checkpointer, advances it over retained
ChainDb history, and only then reads `PraosNonceCheckpoint` from the same path.

**Impact.** If pruning removed genesis, the first retained non-genesis block is treated as a root and
the valid checkpoint can be overwritten with a suffix-only nonce. Peers then reject otherwise
canonical headers.

**Required correction.** Read and validate the saved checkpoint first. Seed the checkpointer from
that exact point/state and fold only the suffix after it; use genesis only when history genuinely
starts at genesis and no valid saved checkpoint exists. Never overwrite a usable checkpoint before
selection completes.

**Regression proof.** Restart without a ledger snapshot after pruning genesis, with a valid saved
nonce before the retained window. Compare the resumed nonce/epoch/op-cert state to a full fold and
assert the checkpoint is not rewritten from a false root.

#### SF-02 — Bind turbo-fetched blocks to requested points (P1)

**Evidence.** `FromGenesisSync.java:749-769` checks only that BlockFetch returned the requested count.
It does not compare each decoded block's slot and header hash with the corresponding
`current.points()` entry.

**Impact.** A malicious or faulty peer can return the expected number of different, self-linked
blocks and install an arbitrary chain after a trusted snapshot.

**Required correction.** Decode minimal identity from every returned block and compare `(slot,
headerHash)` position-by-position with the requested points before any block enters the residue
store. Penalize/retry on the first mismatch.

**Regression proof.** Cover correct range, same-count substituted range, permutation, duplicate,
wrong slot, wrong hash, and correct endpoints with a wrong middle block. All mismatch cases must
leave storage and ledger state unchanged.

#### SF-03 — Commit turbo state changes atomically (P1)

**Evidence.** `ResidueLedgerStore.java:176-205` mutates nonce first, then calls `chainDb.addBlock`, then
applies UTxO. If append returns false or UTxO throws, earlier state is already advanced and there is
no rollback. Comments acknowledge the partially folded nonce but rely on the follower to recover.

**Impact.** Turbo can leave nonce, ChainDb, and UTxO at different points. Because the failure is
swallowed at handoff and the follower resumes from ChainDb tip, it can skip state that never reached
UTxO or carry a nonce from a rejected block.

**Required correction.** Introduce an explicit batch transaction or stage all three effects in
rollback-capable shadow state and publish a single adopted point only after every effect succeeds.
At minimum, each component needs a checkpoint/rollback token and failures must restore all three
before control returns to the follower.

**Regression proof.** Inject failure before nonce fold, on ChainDb refusal, during UTxO apply, and
after each staged step. After every failure assert identical point/hash/nonce/UTxO to the pre-block
state, then prove serial follower recovery consumes the block exactly once.

#### SF-04 — Count configured peers when deciding turbo quorum (P1)

**Evidence.** `SettledResidueSpan.quorumTip(Collection<Tip>)` filters to concrete responders and uses
`concrete.size()/2` at `SettledResidueSpan.java:97-109`. The method has no configured-peer count, so
two failed probes out of three reduce the majority requirement to the only respondent.

**Impact.** One peer can dictate a supposedly settled boundary, defeating the trust basis for turbo
catch-up.

**Required correction.** Pass the configured/eligible peer count into quorum selection and require
`floor(configuredPeers/2)+1` concrete responses supporting the boundary. If that quorum is not
available, return empty and hand off to serial validated synchronization.

**Regression proof.** For three configured peers, test 3/3, 2/3, 1/3, and 0/3 responses; only at least
two concrete compatible responses may produce a boundary. Repeat with even peer counts and origin
responses. The existing single-concrete-responder expectation must be replaced once the configured
population is part of the API.

#### SF-05 — Bind forge snapshots to the adopted ledger point (P1)

**Evidence.** `ProducerWiring.java:253-272` reads `mempool.forgeSnapshot()` lock-free. Adoption can
update live UTxO before mempool prune/revalidation publishes its next cache, and the forging path has
no later phase-1 revalidation against the selected ledger point.

**Impact.** A block or EB can include a transaction already confirmed or newly invalid at the
adopted point and will be rejected by peers.

**Required correction.** Publish an atomic forge view containing both the adopted ledger point and
the transaction snapshot after prune/revalidation completes. The producer must require that its
ledger snapshot and mempool snapshot have the same point/version, or perform final phase-1
revalidation before assembly.

**Regression proof.** Pause adoption between UTxO update and mempool publication while forging; the
producer must wait, retry, or select an empty/validated set. Cover confirmed, conflicting, expired,
and parameter-invalid transactions.

#### SF-06 — Preserve every slot binding for repeated EB hashes (P1)

**Evidence.** `LeiosProducerService.java:629-646` stores one `Long` in
`announceSlotByEbHash`. Announcing identical EB content at a later slot overwrites the earlier
binding, causing a CertRB for the earlier slot to reject an otherwise-held closure.

**Impact.** The node falls back to body-only folding and can leave local UTxO and sigma incomplete.

**Required correction.** Model the identity/binding as `(announceSlot, ebHash)` or retain a bounded
set of announce slots per hash. Eviction must be based on the Leios closure/equivocation horizon, not
on the latest occurrence alone.

**Regression proof.** Announce the same hash at A and B, then resolve CertRBs for A and B in both
orders. Both valid bindings must resolve until their independent retention windows expire.

#### SF-07 — Preserve each transaction's confirming slot (P2)

**Evidence.** `MempoolPruneBlockSink.java:209-218` unions all confirmed transaction IDs in a reorg
batch and retains only `pendingMaxSlot`; `endReorgBatch` records every drained transaction at that
maximum slot.

**Impact.** A rollback between the real confirming slots can re-admit a transaction whose confirming
block remains canonical, allowing relaxed diffusion or forging of an invalid transaction.

**Required correction.** Accumulate `txId -> confirmingSlot` (and resolve duplicates deterministically)
or prune per slot group at batch end. Preserve the earliest/latest semantics that exactly match the
rollback ledger rule rather than assigning a batch-wide slot.

**Regression proof.** Confirm A at S1 and B at S2 in one batch, roll back to a point between S1 and
S2, and assert only B is eligible for re-admission. Cover the same transaction observed more than
once.

#### SF-08 — Require local-fork provenance before shorter re-anchors (P2)

**Evidence.** `consensus/.../MultiPeerSelection.java:284-286` uses a delivery drought as the
condition allowing an ENFORCE-mode re-anchor to a shorter peer chain. A drought does not prove that
the current suffix was locally forged.

**Impact.** A later-slot but shorter valid peer fork can roll back a longer network-delivered chain,
enabling regression or repeated fork churn.

**Required correction.** Track provenance for the adopted suffix and allow the exceptional shorter
re-anchor only when the rollback removes a locally forged, non-network-confirmed suffix under the
intended policy. Otherwise preserve normal chain-length/security ordering.

**Regression proof.** Distinguish locally forged and network-delivered suffixes under the same
drought timing. Only the former may take the exceptional shorter re-anchor; repeated competing peer
tips must not induce churn.

#### SF-09 — Publish the winning nonce after stale re-anchors (P2)

**Evidence.** The stale re-anchor success path at `MultiPeerFollower.java:4139-4143` publishes the
new ChainDb tip but does not copy the winning peer validator's nonce snapshot into
`LiveEpochNonce`, unlike the normal adoption path.

**Impact.** Near an epoch boundary, the producer can evaluate leadership or forge using the nonce of
the abandoned fork.

**Required correction.** Consolidate all successful adoption/re-anchor paths behind one commit
routine that updates ChainDb, ledger state, validator state, live nonce, tip publication, and
mempool coordination in a defined order.

**Regression proof.** Force a stale shorter re-anchor across or near an epoch boundary and assert the
published nonce equals the winning peer's snapshot before any producer callback can observe the new
tip.

#### SF-10 — Move vote-ledger writes off the vote pulse (P2)

**Evidence.** `LeiosVoteLedger.java:712-713` performs filesystem existence/size/append work while the
vote ledger lock is held on the sole vote-pulse thread.

**Impact.** Slow storage can block follow accounting through the remaining voting window and cause
avoidable missed votes.

**Required correction.** Finalize an immutable row/event under the ledger lock, enqueue it to a
bounded single-writer persistence worker, and release the pulse immediately. Define overload and
shutdown durability behavior explicitly.

**Regression proof.** Use a deliberately blocking/slow writer and assert vote-pulse cadence and
follow accounting remain within deadline; verify ordered, exactly-once rows after the writer
recovers and on shutdown.

#### SF-11 — Run staking projections under the tracker lock (P2)

**Evidence.** `ChainNodeQueryState.java:129-131` obtains the mutable `LedgerState` from
`LedgerStateTracker` and performs projections after the tracker's monitor has been released.

**Impact.** Concurrent follow mutation can yield mixed-point query results or
`ConcurrentModificationException`.

**Required correction.** Add tracker APIs that execute the complete projection under its lock, or
publish an immutable point-tagged snapshot and project from that. Returning a mutable internal
ledger reference cannot be the synchronization boundary.

**Regression proof.** Repeatedly mutate stake/pool state while issuing each local-state projection;
assert every response is internally point-consistent and no concurrent iteration failure occurs.

### D. Storage integrity, durability, and lifecycle

#### ST-01 — Validate volatile records before replay (P1)

**Evidence.** `VolatileFragmentStore.read` at
`storage/.../VolatileFragmentStore.java:124-152` validates framing and length but directly constructs
`StoredBlock(blockNo, slotNo, hash, header, body)`. It has no checksum and does not recompute the
header hash or verify that the body is committed by the decoded header.

**Impact.** Length-preserving corruption can retain plausible framing, numbers, and stored hash while
changing the bytes that are replayed into UTxO. The node can then advertise/intersect at the old tip,
so normal synchronization may not repair the divergent ledger state.

**Required correction.** Add a per-record integrity commitment and, on read, perform the same
header/body identity and linkage validation required at network admission, using the existing
era-aware verifier. Treat any mismatch as a corrupt sidecar and replay none of it. A format version
bump is appropriate if a checksum is added.

**Regression proof.** Flip one byte independently in header, body, stored hash, slot, block number,
record length, and checksum while keeping total file length constant. Every mutation must be rejected
before any block is returned or folded; an untouched sidecar must replay identically.

#### ST-02 — Claim settled-writer roots atomically (P2)

**Evidence.** `SettledBlockWriter.create` checks `Files.exists` and then constructs `ImmutableDb` at
`storage/.../api/SettledBlockWriter.java:39-45`. Two callers can pass the check before either creates
the path, and the facade retains no exclusive OS lock.

**Impact.** Concurrent writers can interleave segment offsets/index publication and silently corrupt
the settled store.

**Required correction.** Claim the root with an atomic `CREATE_NEW` operation and retain an exclusive
file lock for the full writer lifetime. Define ownership and cleanup for a failed constructor without
opening an existing store for mutation.

**Regression proof.** Race many creators on the same absent root behind a barrier. Exactly one may
succeed, all others must fail deterministically, and the winner's store must reopen cleanly after
concurrent append attempts are denied.

#### ST-03 — Fsync the volatile sidecar before returning (P2)

**Evidence.** `VolatileFragmentStore.java:103-115` uses `Files.write` followed by rename. Despite the
method comment promising fsync, neither the temporary file nor the parent directory is forced.

**Impact.** After a clean close and power loss, the file or rename can disappear/revert, violating the
documented durability guarantee and forcing a full volatile-window refetch.

**Required correction.** Write through a `FileChannel`, force file contents and metadata, atomically
rename where supported, and fsync the containing directory. Define the fallback behavior on
filesystems without atomic rename/directory fsync without claiming a guarantee they cannot provide.

**Regression proof.** Add a filesystem-operation seam and assert operation order: write → file force
→ rename → directory force. Inject failure at each step and verify the previous valid sidecar remains
the only visible complete version.

#### ST-04 — Stream volatile fragments within a memory budget (P2)

**Evidence.** `VolatileFragmentStore.write` materializes the full file in a
`ByteArrayOutputStream`, clones it via `toByteArray`, and passes it to `Files.write`; read uses
`Files.readAllBytes` at lines 89-130 while the blocks already exist in memory.

**Impact.** A protocol-sized volatile window can require hundreds of megabytes of transient heap and
abort node open/close with `OutOfMemoryError`.

**Required correction.** Stream records directly to/from a bounded buffered channel, enforce both
per-record and aggregate byte/count limits, and avoid retaining duplicate body arrays. Integrate the
checksum/durability work from ST-01/ST-03 into the streaming format.

**Regression proof.** Persist and load a near-limit synthetic window under a constrained heap while
measuring bounded peak memory. Add oversized count, record, and aggregate-length rejection cases
that fail before allocation.

#### ST-05 — Reject slots the settled reader cannot reopen (P2)

**Evidence.** `SettledBlockWriter.append` at lines 49-57 validates the hash length and byte arrays but
does not reject a negative `slot`, although the paired scanner classifies negative slots as corrupt.

**Impact.** The public writer can create a store its public reader refuses to open.

**Required correction.** Share record-domain validation between writer and reader and reject negative
slot/block constraints before mutating storage.

**Regression proof.** Assert negative slots and any invalid block-number boundary fail without
changing file length/index state; minimum valid zero values must round-trip.

#### ST-06 — Close bootstrap runs when manifest publication fails (P2)

**Evidence.** `LsmUtxoStore.bootstrapSorted` at `storage/.../LsmUtxoStore.java:334-363` creates and
maps `run0`, constructs a store, and calls `persistManifest`. Its catch releases only the directory
lock; it does not close the run/store if manifest publication throws.

**Impact.** Repeated failures leak arenas/mappings, can exhaust address space, and can prevent staging
cleanup or retry on platforms that pin mapped files.

**Required correction.** Transfer resource ownership explicitly: retain the new run in a local
close-on-failure scope until the fully constructed store is successfully returned. On any manifest
failure, close the store/run first, then release the lock, preserving suppressed cleanup failures.

**Regression proof.** Inject manifest write/force/rename failures after mapping run0. Assert the arena,
mapping, channels, and lock are closed and the staging files can be deleted immediately; repeat in a
loop to detect descriptor/mapping growth.

### E. Secrets and bounded external I/O

#### SC-01 — Enforce aggregator response limits while streaming (P1)

**Evidence.** `HttpSignerAggregatorClient.send` uses
`HttpResponse.BodyHandlers.ofString` at `node-app/.../mithril/HttpSignerAggregatorClient.java:145-147`.
The GET path checks Java string length only after the complete body has been buffered; POST and error
responses bypass the 8 MiB check.

**Impact.** A hostile or malfunctioning Mithril aggregator can exhaust node heap with a large,
chunked, POST, or error response despite the documented limit.

**Required correction.** Use a bounded streaming body subscriber/input stream for every method and
status. Reject oversized `Content-Length` early when present and enforce an exact byte counter while
reading when absent or deceptive. Limit captured error snippets independently.

**Regression proof.** Serve exact-limit, limit+1, very large, chunked, false-content-length, POST
success, and non-2xx bodies. Peak buffering must remain bounded and all over-limit variants must
abort the subscription/connection.

#### SC-02 — Wipe native BLS key-generation buffers (P2)

**Evidence.** `Bls12381.java:610-616` leaves input key material, the native secret scalar, and the
serialized scalar in arena/caller buffers when key generation returns. Closing a foreign-memory
arena releases memory but does not guarantee zeroization; analogous VRF paths already wipe their
secret buffers.

**Impact.** A core dump or native-memory disclosure can recover signing material after generation.

**Required correction.** Follow the established VRF zeroization pattern and wipe every Java and
native buffer holding IKM/scalars in `finally`, including exceptional paths. Continue to use the
existing vetted BLS implementation; no new cryptographic primitive is required.

**Regression proof.** Introduce a test seam around native allocation/serialization so success and
injected-failure paths can assert all secret segments/arrays are overwritten before scope close.

#### SC-03 — Create Mithril key files with mode 0600 atomically (P2)

**Evidence.** `MithrilSignerKeyStore.java:127-128` writes the temporary secret-key file and restricts
permissions afterward. Under a permissive umask there is a window in which another local user can
read it.

**Impact.** Epoch signing keys can be disclosed on a multi-user host before chmod closes the window.

**Required correction.** Create the temporary file with `CREATE_NEW` and owner-only POSIX attributes
in the creation syscall, refuse symlinks/existing paths, then write through the already-secure file
descriptor. Define a secure fail-closed behavior for non-POSIX filesystems.

**Regression proof.** Observe permissions immediately at the create/write seam, test a permissive
umask, preexisting file, symlink, and concurrent creator, and assert no secret bytes are written
unless owner-only permissions are already in force.

#### SC-04 — Fsync Mithril keys before registration proceeds (P2)

**Evidence.** `MithrilSignerKeyStore.java:127-130` uses `Files.write` and rename without forcing the
temporary key file or containing directory despite documenting a file-and-directory fsync guarantee.

**Impact.** Power loss after aggregator registration but before storage reaches stable media can
remove the epoch key. Restart may generate a different key after registration has closed.

**Required correction.** Use the durable publication sequence from ST-03: securely create, write,
force file, rename, force directory, and only then make the key available for registration.

**Regression proof.** Verify operation ordering through an injectable filesystem seam and simulate
failure at every step. Registration must never be invoked until file and directory durability steps
have succeeded.

### F. Peer and diffusion liveness

#### ND-01 — Wake the peer-selection runner after job completion (P2)

**Evidence.** Completed dial/activation/retry/demotion jobs enqueue state changes around
`PeerSelectionRuntime.java:400`, but do not signal/unpark the runner that may be waiting for its full
idle duration.

**Impact.** Each dependent transition can incur an avoidable idle interval; dial followed by
activation can take roughly two intervals and leave the node below target.

**Required correction.** Route every completion enqueue through one method that atomically publishes
the result and signals/unparks the runner. The runner must re-check work under the same wakeup
protocol to avoid lost signals.

**Regression proof.** Use a long configured idle duration, complete jobs immediately, and assert the
runner processes each result within a short deterministic bound. Include completion-before-park and
completion-during-park races.

#### ND-02 — Apply the supplied shedding gate in `N2nDuplex` (P2)

**Evidence.** The five-argument overload at `node-diffusion/.../relay/N2nDuplex.java:93-96` passes an
ordinary `TxProvider` directly even when `shedding` is true. The behavior works only if callers
manually pre-wrap the provider. Current multi-peer production wiring does construct a gated
`MempoolTxProvider`, which masks the defect there, but the public overload's documented contract
remains false for ordinary providers and other callers.

**Impact.** The public liveness-control contract is ignored and the node continues announcing
transactions during shedding.

**Required correction.** Apply the gate inside the overload, in exactly one place, so every caller
receives consistent behavior. Avoid double wrapping by making the internal construction path
explicit, and preserve delegated `changeVersion`/`awaitChange` behavior so disabling announcements
does not break wakeup semantics.

**Regression proof.** Pass an ordinary nonempty provider with shedding false/true and assert normal
announcements versus none; cover dynamic gate transitions and the other overloads.

#### ND-03 — Reconnect when transaction forwarding fails (P2)

**Evidence.** At `N2nFollowSessions.java:162-164`, an exception in the TxSubmission2 forwarding task
ends that task without closing the mux or notifying the session owner while ChainSync/KeepAlive can
remain healthy.

**Impact.** Transaction forwarding stays permanently dead on an apparently live session, potentially
stranding locally submitted transactions.

**Required correction.** Treat failure of any required mini-protocol as session failure: report the
cause, close/cancel the mux and sibling tasks, and let the owner reconnect with normal backoff.

**Regression proof.** Inject malformed TxSubmission2 input while ChainSync and KeepAlive continue;
assert mux closure, sibling cancellation, owner notification, and a replacement session. Preserve
clean task cancellation semantics during ordinary shutdown.

#### ND-04 — Accept legacy fleet-health rows during upgrades (P2)

**Evidence.** `N2nPeerHealth.java:220-222` requires exactly 12 TSV fields and silently drops the
previous 10-field row format.

**Impact.** During a rolling upgrade, lag/fork gates operate on an incomplete fleet and can report
agreement while omitting a divergent older relay.

**Required correction.** Parse both the documented legacy 10-field and current 12-field schemas,
supplying explicit conservative defaults for new fields. Reject unknown/truncated forms visibly and
instrument legacy-row use until the compatibility window closes.

Legacy rows have no tip hash, so they can contribute to lag and availability calculations but cannot
by themselves prove or disprove a same-height hash fork; the aggregation policy must retain that
uncertainty.

**Regression proof.** Golden-test 10-field and 12-field rows, malformed counts, empty optional fields,
and mixed-version aggregation. Both supported versions must contribute to fleet quorum/gates.

### G. Diagnostics and release evidence

#### DG-01 — Fail the settled-writer check when nothing is written (P1)

**Evidence.** `RealDbSoakRunner.java:395-400` handles an empty `advance.writtenSlot()` by emitting
`sigmaMatch=true`, `governanceMatch=true`, and returning a successful result without loading or
comparing a checkpoint.

**Impact.** A fold gap, nonce mismatch, exhausted budget, or swallowed exception can produce `CLEAN`
from a scratch run that proved nothing.

**Required correction.** Model `PASS`, `FAIL`, and `INCONCLUSIVE/NOT_EXERCISED` explicitly. An empty
write must never synthesize equality; for a release gate it should fail unless the caller deliberately
accepts an inconclusive outcome under a separate policy.

**Regression proof.** Force every empty-advance cause and assert a non-clean verdict with the cause
reported. The success case must load a checkpoint written at a concrete slot and compare both sigma
and governance bytes.

#### DG-02 — Require the checkpoint soak to exercise a shadow (P1)

**Evidence.** `LedgerCheckpointSoakEngine.SoakReport.clean()` at lines 225-227 checks only
`totalDivergences()==0`; it does not require any shadow spawn/crossing. `shadowMax=0`, no epoch
boundary, or no later boundary after restore can all be clean.

**Impact.** The soak can certify the TRUST transition without exercising the later boundary that
reveals incorrect incremental-stake rederivation.

**Required correction.** Define minimum coverage for a clean gate: at least one restored shadow must
cross a later epoch boundary (and any required tip comparison must occur). Report insufficient span
or disabled shadows as not exercised, never clean.

**Regression proof.** Add zero-shadow, zero-boundary, single-final-boundary, and successful later
crossing cases. Only the last may be clean; retain the existing deliberately broken rederivation
fixture as a negative control.

#### DG-03 — Open real-db soak inputs read-only and bounded (P2)

**Evidence.** `RealDbSoakRunner.java:144-145` constructs writable `ImmutableDb` for a diagnostic
source even though a bounded `openReadOnly` API exists.

**Impact.** The diagnostic can migrate/reindex/rewrite the caller's database, scan beyond requested
limits, fail on a read-only mount, or mutate evidence on close.

**Required correction.** Use the bounded read-only facade for all source access and keep scratch
outputs in the dedicated work directory. Thread block/byte limits through the open/scan path, not
only the later fold.

**Regression proof.** Run against a read-only mount and against a stale/missing index fixture; assert
no source path metadata/content changes and exact adherence to configured block/byte limits.

#### DG-04 — Keep UTxO inspection read-only (P2)

**Evidence.** `UtxoDiagnostics.java:187-188` also opens the inspected immutable database with the
writable constructor despite documenting read-only inspection.

**Impact.** Inspection can mutate/reindex source evidence and fails unnecessarily on legitimate
read-only storage.

**Required correction.** Use the read-only API and keep any derived indexes/state ephemeral or in an
explicit caller-owned scratch location.

**Regression proof.** Snapshot file metadata/hashes before and after inspection on writable and
read-only mounts, including a stale-index fixture. They must remain byte-for-byte unchanged.

#### DG-05 — Report diagnostics input failures as unhealthy (P2)

**Evidence.** Around `UtxoDiagnostics.java:172-173`, corrupt overlay points or immutable-open failures
are converted to absent slots, and `check()` treats absence as `OK`.

**Impact.** An unreadable input can hide the exact overlay-ahead invariant violation the diagnostic
is meant to detect.

**Required correction.** Preserve the distinction between `ABSENT`, `UNREADABLE/CORRUPT`, and
`PRESENT`. Only a genuinely absent optional input may follow an absence policy; read/parse/open
failure must be unhealthy or explicitly inconclusive with an error.

**Regression proof.** Test absent overlay, corrupt overlay, unreadable immutable store, valid aligned
state, and valid overlay-ahead state. No I/O or decode failure may produce `OK`.

### H. Benchmark validity and fixture lifecycle

#### BM-01 — Compare contention phases from identical fixtures (P2)

**Evidence.** `MempoolContentionMain.java:84-92` runs the baseline first, then reuses the enlarged
mempool and a later suffix of a finite transaction workload for the contended phase.

**Impact.** The reported latency ratio conflates contention with mempool size/workload position, and
workload exhaustion can yield a zero-sample phase.

**Required correction.** Construct independent, equivalently seeded fixtures and identical replayable
transaction sequences for each phase, with warmup separated from measurement. Require a positive
sample count before computing a ratio.

**Regression proof.** Assert equal initial mempool size/state, equal transaction IDs/order, equal
configured operation counts, and nonzero samples for both phases. A zero-sample run must fail rather
than print a ratio.

#### BM-02 — Read adopt passes after joining the worker (P3)

**Evidence.** `MempoolContentionMain.java:155-158` reads the adopt-pass counter before joining the
worker. The worker can complete `revalidate()` and increment after the read.

**Impact.** The benchmark undercounts by one and can report zero for a one-pass run.

**Required correction.** Signal stop, join the worker, propagate worker failure, and only then read
the final counter.

**Regression proof.** Hold the worker inside its last revalidation until the deadline, release it,
and assert the joined result includes that pass exactly once.

#### BM-03 — Clean up benchmark fixtures after construction failure (P3)

**Evidence.** `MempoolBenchFixture.java:152-153` can throw after creating/mapping a temporary LSM but
before returning a `Fixture`; the construction path has no owner that closes the store and deletes
the tree on every failure.

**Impact.** Failed setup leaks mappings, directory locks, and potentially large temporary trees. The
admission-count failure closes the store but still leaves its directory.

**Required correction.** Use a close-on-failure construction scope and transfer ownership only when
the complete fixture is returned. Cleanup must close mappings/locks before recursively deleting the
known temporary root.

**Regression proof.** Inject failures at put, flush, transaction creation, admission, and final count
validation. After each, assert no open descriptors/locks and no temporary directory remains.

## Why the existing gates stayed green

The green checks are compatible with these defects for concrete reasons:

- `policy-check` examines selected configuration files rather than the full materialized source-tree
  boundary.
- `cut-cold-check` builds the source composite, allowing project dependencies to bypass the supplied
  artifact repository.
- Forked tests do not necessarily receive the properties that would enable opt-in or alternate-mode
  coverage.
- `LedgerAccountingGovernanceStateTest.java:127` currently expects the same E→E+1 enactment timing
  the review identifies as wrong, so this is one case where a green test protects the defect rather
  than merely omitting an edge case.
- Several checkpoint tests compare decoded maps for equality, which cannot detect loss of proposal
  insertion order.
- A malformed checkpoint encoder and its mirrored decoder can self-roundtrip without an independent
  CBOR structural oracle.
- Plutus snapshot tests do not cover ordered duplicate-key maps and >64-byte chunk preservation
  through an upstream-compatible decoder.
- Turbo tests cover short fetches and link failures but not same-count point substitution and failure
  after each of the three live-state mutations.
- Quorum tests pass only the responding tips to an API that has no configured-peer count; the absent
  responses are unrepresentable. The current one-concrete-responder case therefore protects the
  responder-majority rule rather than the configured-peer-majority rule.
- Soak verdict tests establish divergence counting but do not require decisive coverage before
  `clean()`.
- Durability comments are not tested through an operation-order/fault-injection seam, so `Files.write`
  plus rename looks sufficient in normal unit runs.
- HTTP response tests do not measure bytes while streaming across all methods and statuses.
- Concurrency tests do not pause execution at the specific adoption/cache, create/open, or
  completion/park race windows.

This is a test-design problem as much as an implementation problem. Merely adding more happy-path
roundtrips will reproduce the same false confidence.

## Remediation plan

### Phase 0 — Contain and make the gates honest

Keep publication/deployment blocked. Repair RG-01 through RG-03 and DG-01/DG-02 first so subsequent
test and soak results mean what they claim. Add explicit `NOT_EXERCISED`/`INCONCLUSIVE` states rather
than encoding missing evidence as booleans.

### Phase 1 — Lock down authoritative invariants with failing tests

Before implementation changes, add small red tests for:

- frozen epoch-start governance and uninterrupted-versus-restart parity;
- Plutus ordered/duplicate maps and large byte-string leaves;
- proposal ordering, empty committee presence, and current DRep/dormant state;
- pre-v12 pool-registration rejection and exact four-field Dijkstra bodies;
- point-by-point turbo fetch identity, configured-peer quorum, and three-way rollback;
- nonce resume from a pruned retained window;
- length-preserving sidecar corruption;
- forge-view/adopted-point coordination; and
- bounded streaming of all Mithril responses.

Each regression needs a negative case that reproduces the current failure and a positive case that
protects intended behavior, following the repository's TDD rule.

### Phase 2 — Repair ledger and restart semantics

Treat LG-01 through LG-09 and SF-01 as one consensus workstream. Introduce explicit types for:

- frozen versus live governance state;
- current versus epoch-start DRep state;
- committee presence independent of member count;
- chain-order proposal sequences; and
- Plutus data representations that retain ordered pairs, multiplicity, and chunking.

Do not patch these by adding incidental booleans/maps at call sites; the current defects exist because
the model permits semantically distinct states to collapse.

### Phase 3 — Establish an adoption transaction boundary

Resolve SF-02 through SF-06 and SF-09 together. A safe design needs a point-tagged adoption unit that
validates fetched identities, stages nonce/ChainDb/UTxO changes, commits them together, publishes the
winning nonce, and only then publishes a same-point forge/mempool view. The follower must never infer
recovery from whichever component happened to advance furthest.

### Phase 4 — Harden persisted state and secrets

Version the volatile format if necessary and implement streaming checksummed records with full
header/body verification and durable publication. Reuse a shared durable-file primitive for the
volatile sidecar and Mithril keys, parameterized by secure creation mode. Close every partially
constructed mapped resource on failure.

### Phase 5 — Liveness, diagnostics, and performance follow-through

Repair peer wakeup/session failure, read-only diagnostics, query locking, vote-ledger persistence,
and benchmark isolation. These should not be allowed to expand the P1 changes into broad refactors;
each has a narrow test seam and can land as a semantic commit.

## Recommended commit sequence

Make each group independently reviewable and recoverable:

1. gate negative controls and forked-property propagation;
2. Plutus snapshot representation fixes;
3. governance frozen/current state and checkpoint order;
4. protocol-version and Dijkstra shape rejection;
5. turbo identity/quorum validation;
6. atomic adoption and nonce resume/publication;
7. forge/mempool point binding and EB/confirming-slot identities;
8. volatile integrity/streaming/durability and settled-writer locking;
9. Mithril response/key hardening and BLS zeroization;
10. diagnostics evidence/read-only fixes;
11. diffusion/liveness/concurrency fixes; and
12. benchmark validity and fixture cleanup.

Avoid a single 51-finding commit. The consensus-sensitive groups need their own clean context review
and uninterrupted-versus-restart parity evidence.

## Verification and acceptance criteria

The patch should not be reconsidered until all of the following are true.

### Required test evidence

- Every finding above has a targeted regression with one current-failure case and one valid control,
  unless a test seam genuinely cannot exist and that exception is documented.
- Governance outcomes and protocol bytes match across uninterrupted execution, ledger snapshot
  restore, and governance checkpoint restore.
- Plutus datum fixtures survive snapshot restore with pair order, duplicates, and large-leaf chunking
  accepted by an upstream-compatible decoder.
- Turbo fault injection proves nonce, ChainDb, UTxO, live nonce, and forge view remain at one point
  after every failure boundary.
- Storage fault injection proves corruption rejection, bounded memory, exclusive writer ownership,
  resource cleanup, and the required fsync sequence.
- Diagnostics cannot report clean when no checkpoint was written, no shadow crossed, or input was
  unreadable.
- Network liveness tests cover lost-wakeup and mini-protocol failure races with deterministic timing,
  not wall-clock sleeps alone.

### Required project commands

Run through the repository driver in the Nix environment:

```sh
nix develop -c make policy-check
nix develop -c make check
```

Then run `cut-cold-check` with a fresh absent `GRADLE_USER_HOME` against both the valid staged
repository and every required negative repository fixture. A deliberately nonexistent repository
must fail. The valid run must demonstrate external resolution of each retained first-party
coordinate, not merely execute `clean check` in the source composite.

Stage and verify a node distribution with no ambient artifact version and with a conflicting ambient
consumer version. Inspect the distribution to prove:

- every first-party JAR uses the HEAD-derived immutable cut version;
- provenance, launcher, and JAR versions agree;
- the producer main class came from the manifest; and
- forbidden-project and runtime-closure checks still fail closed.

### Final review criteria

- No P1 remains open.
- Consensus/storage-sensitive P2 findings are closed before release; lower-risk liveness/benchmark P2
  deferrals require an explicit owner and written acceptance, not silent omission.
- A fresh-context code review examines the final semantic diff and the new negative controls.
- The readiness marker is emitted only by a gate that examines the complete materialized boundary.
- Legal readiness remains the separately defined `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`; this report
  does not certify it.

## Conclusion

The patch combines real functionality with insufficiently expressive state models and insufficiently
adversarial release evidence. The central risk is **state equivalence**: live versus frozen,
present-empty versus absent, ordered pairs versus maps, requested points versus same-count blocks,
and one adopted point versus three independently mutated stores. In each case the implementation
collapses states that the ledger, protocol, or recovery model keeps distinct.

The correct disposition is to reject the current patch, fix the gates that produce false confidence,
then remediate the consensus and restart invariants in small TDD-driven commits. A future green build
is meaningful only when its negative controls prove that invalid repositories, malformed encodings,
missing soak coverage, corrupted records, failed peers, and partial adoption all fail closed.
