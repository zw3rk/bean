---
type: Report
title: "Consensus readiness implementation aggregate — rev 2"
date: 2026-08-03
implementation_baseline: fe73329e6e80c02c42e0e3147ea37bdaaf44b255
source_report: "lode/reports/2026-08-03-consensus-readiness-review.md"
independent_review: "lode/reports/2026-08-03-consensus-readiness-review-opus-5.md"
status: ACTIONABLE_REV2
release_decision: DO_NOT_CUT_OR_DISTRIBUTE
---

# Consensus readiness implementation aggregate — rev 2

## Purpose and decision

This is the single implementation index synthesized from the original 51-finding readiness review
and the independent Claude Opus 5 audit. It supersedes neither document as evidence; it resolves
their differences into an actionable backlog.

**Tree-scoped decision:** do not cut, publish, or distribute the Bean tree represented by baseline
`fe73329e6e80c02c42e0e3147ea37bdaaf44b255` until the release-blocking items and their required
proofs below are complete. The earlier phrase “reject the patch” was imprecise: no base-to-head patch
range was identified, and this aggregate does not claim that every defect was introduced by one
patch.

The 51 findings reconcile as follows:

| Disposition | Count | Meaning |
|---|---:|---|
| **IMPLEMENT NOW** | 41 | Locally demonstrable defect with sufficiently clear scope and correction |
| **VALIDATE FIRST, THEN IMPLEMENT** | 10 | Defect mechanism exists, but runtime reachability or upstream ledger semantics must be pinned first |
| **Total** | **51** | Every original finding appears exactly once below |

The 41-item lane consists of the 37 findings Opus explicitly accepted unchanged, plus RG-01 and the
corrected actionable forms of LG-08, LG-10, and BM-01. The validation-first lane is LG-01 through
LG-06, SF-06 through SF-08, and ND-04.

No item is silently discarded. “Validate first” is a bounded prerequisite, not a deferral or an
acceptance of the current behavior.

## Corrections incorporated from the Opus audit

1. The decision is now scoped to a concrete tree, not an unidentified patch.
2. Every item has a runtime/consumer lane: node runtime, published API, diagnostics, storage,
   diffusion, release tooling, or benchmark.
3. LG-08 is correctly described as pre-v12 **leniency**; the optional-field peek does not shift a
   valid legacy certificate's later fields.
4. LG-10's memory regression uses the dangerous allocation band, not only overflow values that
   collapse to a small capacity.
5. SF-08 is narrowed to a network-delivered suffix that predates the delivery drought; the drought
   clock is acknowledged as indirect provenance.
6. RG-03 distinguishes committed-tree policy from the observed on-disk working tree, where forbidden
   source directories already exist untracked/ignored.
7. Upstream-dependent claims are visibly marked and must be validated against the deployed
   cardano-ledger/Plutus semantics before their final severity or implementation is accepted.

## Implementation rules

- Use TDD for every item: reproduce the current failure, then add the valid control, then fix.
- Do not change an existing test expectation until the disputed rule is pinned to an authoritative
  source. This applies particularly to LG-01 and SF-04.
- Preserve consumer boundaries. Published accounting APIs can require fixes without implying that
  the current node runtime reaches the same class.
- Version persisted formats when meaning or framing changes. Do not silently reinterpret old
  governance checkpoints or volatile sidecars.
- For cross-component adoption, prove point equality across nonce, ChainDb, UTxO, live nonce, and
  forge view after both success and injected failure.
- A gate may report `PASS`, `FAIL`, or `NOT_EXERCISED/INCONCLUSIVE`; missing evidence must never be
  encoded as success.

## Wave 0 — Make evidence and release gates honest

These items land first because later green results depend on them.

| ID | Pri | Lane | Implementation | Required proof |
|---|---|---|---|---|
| RG-01 | P1 | Release tooling | Restore the retained property-prefix forwarding to forked `Test` and `JavaExec`; honor `cardano.bean.test.maxHeap`, with the newer alias only as a secondary compatibility name. | A forked test and JavaExec see one sentinel for every supported prefix and both heap names; an unrelated property is not forwarded. |
| RG-02 | P1 | Release tooling | Add an external cut-probe configuration/task with no project-substitution path. Resolve every retained first-party coordinate from only `ZW3RK_ARTIFACT_REPOSITORY_URI` before `clean check`. | Fresh-cache nonexistent, incomplete, and wrong-checksum repositories fail; the complete immutable family succeeds and proves repository verification ran. |
| RG-03 | P1 | Repository boundary | Define the readiness boundary explicitly. Reject forbidden projects in the committed tree and reject forbidden on-disk source trees for a materialization-ready working tree, using the authoritative sorted inventory. Do not print readiness on either failure. | Positive retained-only fixture; negative tracked, untracked, ignored, and symlinked `bean-wallet`/`sentry-agent` fixtures. Document why the current mixed working tree cannot itself claim materialization readiness. |
| DG-01 | P1 | Diagnostics | Replace the synthetic `true/true` result for an empty settled-writer advance with an explicit `NOT_WRITTEN`/non-clean outcome; update the result invariant that currently forbids empty-plus-false. | Fold gap, nonce mismatch, scan-budget exhaustion, no settlement, and injected failure all return non-clean; success requires a concrete written slot and loaded byte comparison. |
| DG-02 | P1 | Diagnostics | Reject `shadowMax < 1` for a trust-gating soak and require at least one restored shadow to cross a later boundary before `clean()` can be true. | Zero shadows, zero boundaries, and only a final restore are non-clean/not-exercised; a later crossing can pass; broken rederivation remains a failing control. |

## Wave 1 — Bind versions, distributions, and checkpoint framing

| ID | Pri | Lane | Implementation | Required proof |
|---|---|---|---|---|
| RG-04 | P2 | Publication tooling | Require exact-HEAD `beanCutSha` on lifecycle and leaf publication tasks; never derive producer publication coordinates from `ZW3RK_ARTIFACT_VERSION`. | Direct publication without the property, with an old environment version, or with non-HEAD SHA fails; exact HEAD succeeds. |
| RG-05 | P2 | Distribution tooling | Pass `-PbeanCutSha="$SOURCE_SHA"` to `installDist` and ignore ambient consumer-version variables for producer staging. | Bundle contains only HEAD-derived first-party JAR versions under absent and conflicting ambient versions. |
| RG-06 | P2 | Distribution tooling | Locate exactly one node-app JAR, read `Bean-Producer-Main-Class`, verify the class entry exists, and generate both default and `run-node` launcher paths from it. | Relocated valid main class launches; missing, duplicate, malformed, or nonexistent manifest values fail staging. |
| LG-07 | P1 | Governance checkpoint | Preserve the current live proposal sequence explicitly in a versioned checkpoint and restore it into an ordered representation. Separately validate whether upstream priority/previous-pointer ordering requires a stronger invariant than insertion order. | Chain order opposite ID order survives restart and yields restart parity for interacting/delaying actions; an upstream-order fixture decides the final authoritative order. |
| LG-08 | P1 | Ledger decoding | Thread the adopted protocol major through every pool-registration certificate decoder and reject the optional Leios key below version 12 while permitting it at 12+. Preserve the existing peek-based disambiguation; the defect is acceptance leniency, not shifted parsing. | Extend `Regression_w30_pool_params_leios_key` through transaction, stake-delegation, mempool, and block-follow paths: identical field present at v11 fails, at v12 succeeds, and all following pool fields remain identical. |
| LG-09 | P1 | Network decoding | Validate the exact four-field Dijkstra body before accepting either verbatim or canonical hash candidates; require the immediate break and end-of-input for indefinite arrays. | Exact four-field body passes; fifth field, early/missing break, missing field, and trailing bytes fail under both hash-candidate paths. |
| LG-10 | P2 | Governance checkpoint | Add checked per-container and aggregate decode budgets before allocation/capacity arithmetic. | Dangerous counts in the roughly `10^7`–`10^9` band, including about `2·10^8`, fail without large allocation; overflow extremes also fail; exact configured limit succeeds. |
| LG-11 | P2 | Governance checkpoint | Bump the existing format version and encode each committee member as a strict two-element CBOR array; reject malformed current-version framing and define explicit legacy handling. | Independent generic CBOR traversal sees exact container lengths; multiple members round-trip; unwrapped current-version members fail. |

## Wave 2 — Synchronization and adoption correctness

| ID | Pri | Lane | Implementation | Required proof |
|---|---|---|---|---|
| SF-01 | P1 | Node restart | Load and validate the saved nonce checkpoint before any retained-history fold. Resume only after its exact point; use genesis seeding only for proven origin-contiguous history and never overwrite a valid checkpoint during selection. | Restart after genesis/prefix pruning matches a full-history nonce/epoch/op-cert reference and preserves the saved checkpoint. |
| SF-02 | P1 | Turbo sync | Compare every returned block's era-aware `(slot, header hash)` to the requested point at the same index before deposit. | Same-count substitution at first, middle, or last position; permutation; duplicate; wrong slot/hash all fail without state mutation. |
| SF-03 | P1 | Turbo adoption | Stage or make rollback-capable the nonce, ChainDb, and UTxO update; publish the adopted point only after all three commit. | Failure at nonce fold, ChainDb refusal/throw, and UTxO apply restores every component to the previous point; retry applies exactly once. |
| SF-04 | P1 | Turbo quorum | Carry configured eligible-peer count/identities into planning and require `floor(configuredPeers/2)+1` concrete confirmations; otherwise fall back to serial validation. | 3/1 fails, 3/2 may pass only at a jointly supported point, and four peers require three; origin/nonresponse does not reduce the denominator. |
| SF-05 | P1 | Forging | Publish a point-tagged forge view only after adoption's UTxO update and mempool prune/revalidation complete; forge only when ledger and mempool points/versions match. | Latch between UTxO change and mempool publication: forge waits/retries/returns no set; after publication only valid survivors are forgeable. |
| SF-09 | P2 | Re-anchor adoption | Consolidate normal and stale-re-anchor success through one post-adoption routine that publishes the winning peer nonce before the new tip is observable. | Forks with distinct nonce snapshots re-anchor near a boundary; `LiveEpochNonce` matches the winner before producer observation. |
| SF-10 | P2 | Leios vote ledger | Finalize immutable vote rows under lock and persist through a bounded ordered single-writer queue with defined overload, failure, shutdown, and flush behavior. | A blocked filesystem sink does not stall vote/follow accounting; recovery and shutdown preserve ordered exactly-once rows. |
| SF-11 | P2 | Local-state queries | Provide tracker-scoped projection or an immutable point-tagged snapshot for both `ChainNodeQueryState` and the identical `SnapshotNodeQueryState` path. | Concurrent follow mutation yields wholly old or wholly new point-consistent responses, never mixed state or concurrent modification. |

## Wave 3 — Storage integrity, durability, and secrets

| ID | Pri | Lane | Implementation | Required proof |
|---|---|---|---|---|
| ST-01 | P1 | Volatile storage | Version the sidecar as needed, add integrity commitments, and validate each record through the existing era-aware header/body verifier before returning any replayable block. | Length-preserving flips in header, body, stored hash, numbers, length, or checksum reject the entire sidecar before replay. |
| ST-02 | P2 | Settled storage | Atomically create/claim the root and retain an exclusive OS lock for the full writer lifetime. | Barrier-raced creators yield exactly one winner; all losing writers fail and cannot append. |
| ST-03 | P2 | Volatile storage | Write through a channel, force the temporary file, rename, then force the containing directory; document fail-closed platform fallback behavior. | Fault-injected filesystem seam verifies write → file force → rename → directory force and preserves the previous valid sidecar at every interruption. |
| ST-04 | P2 | Volatile storage | Stream read/write with per-record and aggregate budgets; eliminate full-file and `toByteArray` clones; integrate incremental integrity verification. | Near-limit legal window completes under constrained heap; oversized count/record/aggregate values fail before allocation. |
| ST-05 | P2 | Settled storage | Share record-domain validation between writer and reader and reject negative slot/block values before mutation. | Invalid values leave an empty reopenable store; zero/minimum valid values round-trip. |
| ST-06 | P2 | LSM UTxO | Keep the initial run/store in a close-on-failure ownership scope until manifest publication succeeds; close mapping/arena before releasing the lock and deleting staging artifacts. | Injected manifest write/force/rename failure leaves no mapping, descriptor, lock, or undeletable tree across repeated attempts. |
| SC-02 | P2 | Cryptography | Apply the established VRF-style `finally` zeroization to native IKM, scalar, and serialized-secret buffers on success and every native failure path. | Instrumented native buffer seam observes all secret buffers zeroed; existing golden key output remains unchanged. |
| SC-03 | P2 | Mithril keys | Create temporary secret-key files atomically with `CREATE_NEW` and owner-only attributes before writing; fail closed on supported POSIX systems if secure creation cannot be established. | Permissive umask, preexisting path, symlink, and concurrent creator never expose/write secret bytes before 0600 is in force. |
| SC-04 | P2 | Mithril keys | Securely write, force the file, rename, force the directory, and only then expose the key to registration. | Registration cannot occur before both durability forces; every injected failure remains non-registered and recoverable. |
| SC-01 | P1 | Mithril HTTP | Replace `BodyHandlers.ofString` with a capped streaming subscriber/input path for every method and status; enforce byte count even for chunked/deceptive responses and bound error snippets. | Exact-limit succeeds; limit+1, large chunked GET/POST, false length, and non-2xx bodies abort with bounded memory. |

## Wave 4 — Mempool, diffusion, diagnostics, and benchmarks

| ID | Pri | Lane | Implementation | Required proof |
|---|---|---|---|---|
| LG-12 | P2 | Mempool diffusion | Treat local-origin classification as published snapshot content: bump the appropriate version and republish `cachedLocalOriginIds` when relay→local upgrade succeeds. | Prime relay-only cache, resubmit locally, and observe immediate relaxed-mode offering with unchanged membership/size. |
| ND-01 | P2 | Peer selection | Route every job completion/cancellation through a result-enqueue path that unparks the runner without a lost-wakeup race. | Immediate dial, activation, retry, and demotion results are processed well below a multi-second idle interval, including completion-before-park. |
| ND-02 | P2 | Diffusion | Apply shedding inside the public five-argument `N2nDuplex` overload for ordinary providers while preserving delegated change/wait semantics; avoid double wrapping. | False→true→false gate suppresses/restores announcements and keeps `changeVersion`/`awaitChange` functional. |
| ND-03 | P2 | Diffusion session | Treat abnormal TxSubmission2 forwarding termination as whole-session failure: mark closed, close mux, cancel siblings, notify owner, and reconnect with normal backoff. | Malformed TxSubmission2 while ChainSync/KeepAlive remain healthy closes the mux and invokes reconnect; normal shutdown is clean. |
| DG-03 | P2 | Diagnostics | Open real database sources with bounded `ImmutableDb.openReadOnly` and pass the record limit into source construction/scanning. | Read-only missing/stale-index tree is not modified; record scan obeys the requested maximum. |
| DG-04 | P2 | Diagnostics | Use bounded read-only access for UTxO inspection and keep any derived state outside the source tree. | Writable and read-only fixtures have identical hashes/metadata before and after inspection. |
| DG-05 | P2 | Diagnostics | Preserve `ABSENT` separately from `UNREADABLE/CORRUPT`; only genuine optional absence may be healthy. | Corrupt overlay and unreadable immutable store are non-OK; absent cold-start inputs retain the documented absence policy. |
| BM-01 | P2 | Benchmark | Use independent equivalently seeded fixtures and identical replayable workloads for baseline/contended phases; require positive samples before printing ratios. Move the existing exhaustion guard before output. | Equal starting depth/first IDs/operation counts, nonzero samples, and explicit failure for zero-duration or exhausted phases. |
| BM-02 | P3 | Benchmark | Stop and join the adopt worker, propagate worker failure, then read the final pass counter. | A final pass completing between stop signal and join is counted exactly once. |
| BM-03 | P3 | Benchmark fixture | Use close-on-failure ownership transfer for temp store/tree construction; close mappings/locks before deleting the known temp root. | Failure at put, flush, tx construction, admission, and final validation leaves no directory, mapping, descriptor, or lock. |

## Validate first, then implement — upstream semantics or reachability required

These ten findings retain their original IDs. The cited implementation mechanism exists, but the
final correction and severity must be based on the named validation, not inference.

| ID | Original pri | Lane | Validation required | Implementation after validation |
|---|---|---|---|---|
| LG-01 | P1 | Node runtime + published accounting API | Pin the deployed Conway pulser/RATIFY timing and compare the node-wired `GovernanceEnactor` with the non-node `LedgerAccountingGovernanceState`; establish E+1 versus E+2 with authoritative cardano-ledger fixtures. | Fix both reachable consumers separately: preserve/ratify the frozen proposal set in the accounting API and correct the node enactor's boundary lifecycle if the authoritative timeline confirms it. Persist both live and frozen state where restart applies. |
| LG-02 | P1 provisional | Published snapshot API | Confirm the published API consumer and the deployed Plutus `Data.Map` byte/semantic contract; distinguish loud duplicate rejection from silent order normalization. | Use a dedicated Plutus-data representation or validated raw bytes that preserve pair order and multiplicity; regrade node-release impact separately from API correctness. |
| LG-03 | P1 provisional | Published snapshot API | Pin accepted large-byte-string encoding/chunking against the deployed upstream Plutus decoder and confirm consumer reachability. | Preserve validated original datum bytes or re-encode with the authoritative indefinite ≤64-byte chunk rule; prove at 64/65/128/129 boundaries upstream. |
| LG-04 | P1 provisional | Node loader + published accounting API | Split reachability: `SnapshotGovStateLoader` is node-wired, while `LedgerAccountingGovernanceState.fromSnapshot` is not. Pin `VState.vsDReps` and dormant-counter semantics from cardano-ledger. | Decode current VState DReps/dormancy in the loader; seed live accounting state from the current view and frozen ratification from pulser state. Test node bootstrap and API resume independently. |
| LG-05 | P1 provisional | Published accounting API | Port, do not infer, the authoritative DRep activity set and actual-expiry/dormant-epoch formula; confirm whether node runtime has an equivalent independent path. | Add missing UpdateDRep/vote projections and centralized expiry/dormancy transitions exactly as specified; cover DRep versus SPO/committee activity. |
| LG-06 | P1 provisional | Node loader + published accounting API | Confirm absent versus `SJust` empty-committee semantics and split loader reachability from non-node state restoration. | Preserve explicit StrictMaybe presence in the snapshot model and propagate it separately through node bootstrap and API checkpoints. |
| SF-06 | P1 provisional | Leios runtime | Establish that identical EB content/hash can validly be announced at multiple slots; determine whether announce slot participates in EB identity. | If reachable, retain a bounded slot set per hash or key by `(slot, hash)` and test A/B lookup and independent expiry. If impossible by identity, close the finding with the authoritative proof instead of adding state. |
| SF-07 | P2 | Mempool rollback | Pin the authoritative rollback/re-admission rule for transactions confirmed at different slots and confirm that the stored drain slot is the deciding field. | Preserve `txId → actual confirming slot` or slot groups while retaining one final revalidation; prove rollback between S1/S2 re-admits only the correct transaction. |
| SF-08 | P2 | Consensus selection | Reproduce only the residual case: a network-delivered suffix adopted before the drought window, followed by quiet time and a shorter fresher candidate. Account for all four existing conjunctive guards and the delivery clock's indirect provenance. | If reproducible and contrary to policy, add rollback-aware local/network provenance for the discarded suffix/common ancestor; uncertain provenance fails closed. Do not replace the existing guards with a broader heuristic. |
| ND-04 | P2 | Diffusion compatibility | Confirm the rolling-upgrade contract with the out-of-boundary legacy producer in `relay-app`/`relay-runtime`, including how hash-less 10-field rows may participate in lag but not same-height fork proof. | Accept documented 10/12-field schemas with conservative missing-hash semantics, reject all other arities visibly, and use cross-repository golden fixtures without reintroducing owner source here. |

## Delivery order and dependencies

1. **Evidence gates:** RG-01/02/03 and DG-01/02.
2. **Immutable provenance and framing:** RG-04/05/06 and LG-07/09/10/11.
3. **Restart and turbo:** SF-01/02/03/04/05/09.
4. **Persistence and security:** ST-01 through ST-06 and SC-01 through SC-04.
5. **Live liveness/concurrency:** LG-12, SF-10/11, ND-01/02/03.
6. **Read-only diagnostics and benchmark validity:** DG-03/04/05 and BM-01/02/03.
7. **Parallel bounded validation track:** LG-01 through LG-06, SF-06/07/08, ND-04. Promote
   each to an implementation wave as soon as its named oracle/reachability test is complete.

LG-01/LG-04/LG-06 should be designed together because they separate node bootstrap, frozen pulser
state, and published accounting state. ST-01/ST-03/ST-04 should share one versioned streaming
sidecar design. SF-02/SF-03/SF-05/SF-09 should share one point-tagged adoption transaction model.

## Acceptance gate

The tree may be reconsidered for a cut only when:

- all IMPLEMENT NOW P1 items pass their negative and positive proofs;
- every VALIDATE FIRST item has an authoritative decision, recorded severity, consumer lane, and
  either an implemented fix or a documented proof that the hypothesized state is unreachable;
- all consensus/storage-sensitive P2 items are closed or explicitly accepted by the responsible
  owner with evidence;
- `policy-check` fails on both tracked and materialized forbidden-tree fixtures and emits readiness
  only for the defined clean boundary;
- `cut-cold-check` demonstrably fails on a nonexistent repository and resolves the complete external
  artifact family from a fresh cache;
- uninterrupted, snapshot-resumed, and checkpoint-resumed governance/nonce results agree at the
  same points;
- turbo failure injection proves atomic state across nonce, ChainDb, UTxO, live nonce, and forge
  view;
- storage fault injection proves integrity rejection, bounded memory, exclusive ownership,
  cleanup, and required durability operation ordering;
- diagnostics cannot report clean when no decisive work was performed or input was unreadable; and
- a fresh-context final review checks the implementation diff and the negative controls.

Until then, `READY_ZW3RK_NODE_ONLY` from the current Makefile is not sufficient release evidence.
