---
type: Plan
title: "Phase 5 — Chain selection + multi-peer: step-by-step plan"
---

# Phase 5 — Chain selection + multi-peer: step-by-step plan

> Status: plan (2026-06-14). Implements Phase 5 of
> [block-producer-readiness.md](block-producer-readiness.md). Goal: bean follows
> **multiple peers**, runs its **own Praos fork choice** over their candidate
> chains (never blindly extending one peer's chain), and **reorgs** to the best
> chain — the safety + liveness prerequisite for a producer that must not forge on
> a minority or adversarial fork.

## 0. Where we are / what this changes

Today (`NodeFollower`): a **single** peer; on `RollForward` bean **eagerly fetches
the body** and applies it; on `RollBackward` it rolls back. The peer does the fork
choice — bean trusts it completely. `ChainDb` holds **one linear chain** (immutable
+ a ≤k volatile fragment) with `addBlock` (links to tip) / `rollbackTo(hash)` /
`findIntersect` — there is **no candidate-chain comparison**.

This phase adds: a per-peer **validated header fragment** (candidate), a pure
**Praos chain-order comparator**, a **reorg** operation that drives `ChainDb` +
every `BlockSink` to a common ancestor and re-applies the chosen chain, and a
**multi-peer** follow loop with peer lifecycle (reconnect, bound, ban). It does
**not** attempt Ouroboros **Genesis** density selection (bean bootstraps from a
trusted snapshot, so Praos longest-chain bounded by k suffices) nor full **P2P
peer discovery** (start with a static configured relay set; ledger/P2P peers are a
later track).

## The Praos chain order (the rule we must implement exactly)

From `ouroboros-consensus` `Ouroboros.Consensus.Protocol.Praos.Common`
(`ChainOrder (PraosChainSelectView c)`). **Step A1 confirms each clause + the
exact field derivations against the source — do not implement from this summary
alone.** A chain's tip carries a `SelectView`:
`(chainLength = BlockNo, slotNo, issuer = cold/issuer vkey, issueNo = opcert
counter, tieBreakVRF = the block's leader-VRF tiebreak value)`. `preferCandidate
ours cand`:

1. **Longest chain.** Strictly greater tip `BlockNo` wins. (Praos is
   longest-chain, *not* density.)
2. **Tie (equal `BlockNo`):**
   - **2a. Same issuer** (same cold vkey): prefer the **higher `issueNo`**
     (operational-cert number) — the opcert-rotation / self-issue case.
   - **2b. Different issuer:** prefer the **lower `tieBreakVRF`**, but only when
     the tips are within a bounded slot distance (`RestrictedVRFTiebreaker
     maxDist`); beyond it the chains are **incomparable** → do **not** switch
     (keep ours). [A1: confirm Cardano uses Restricted, the `maxDist`, and the
     exact `tieBreakVRF` derivation from the header VRF.]
3. **k-bounded.** Never switch to a chain that forks **more than k** blocks behind
   the current tip (rollback ≤ k). A deeper fork is impossible under honest Praos
   → reject + suspect the peer. (`ChainDb` already refuses rollback into the
   settled chain, which encodes this.)

Only **validated** chains are compared: each candidate's headers are
Praos-validated (Phase 2 machinery — `HeaderValidator`/`HeaderMonitor`) before it
can win selection, and the chosen chain's **bodies** are ledger-validated before
final adoption. So Phase 5 leans on Phase 2 header validation for candidate
trust.

---

## Stage A — Fork choice, pure (no networking)

### A1. Research + REVIEW (rule 11)
- **Goal:** the exact Praos `ChainOrder` + `SelectView`, sourced and reconciled.
- **Do:** two independent passes (the `Praos.Common` `ChainOrder` instance; the
  `tieBreakVRF` derivation in `Praos`/`Praos.Header`; `VRFTiebreakerFlavor` +
  `maxDist`; how `ChainDB` folds `preferCandidate` to pick the best of N
  candidates; the k-bound / `MaxRollback`). Fetch from upstream GitHub master
  (not the stale local checkout — see [[ground-in-upstream-github]]).
- **Output:** `lode/research/consensus/chain-selection.md` + `REVIEW.md`.
- **Done:** the three clauses above confirmed verbatim, with citations.

### A2. `SelectView` extraction from a header
- **Goal:** pull `(blockNo, slotNo, issuer, issueNo, tieBreakVRF)` from a Conway
  header.
- **Touches:** `BlockHeader` (network-protocols) — it already gives `blockNo`,
  `slot`, and (just added) `issuerPoolId`. Add `issueNo` (opcert counter — header_body
  field 8, which `HeaderMonitor` already reads) and `tieBreakVRF` (from the VRF
  field). A new `record SelectView(...)` in `consensus`.
- **Tests:** build headers (mirror `BlockHeaderTest`) varying each field; assert
  extraction. Negative: malformed/short headers.
- **Note:** `issuer` identity for clause 2a can be the cold-vkey hash
  (`issuerPoolId`) — same hash ⟺ same issuer.

### A3. The `ChainOrder` comparator (pure)
- **Goal:** `boolean preferCandidate(SelectView ours, SelectView cand, Config)`
  implementing clauses 1/2a/2b (+ the restricted-VRF window).
- **Touches:** new `consensus/.../ChainOrder.java` (pure; no I/O).
- **Tests:** **jqwik property tests** for the order laws — irreflexive
  (`!preferCandidate(x, x)`), asymmetric (not both `prefer(x,y)` and
  `prefer(y,x)`), transitivity of the strict order **where comparable**, and that
  the "incomparable" (VRF-window) case never prefers. Unit tests: each clause in
  isolation (longer wins; equal+same-issuer→higher opcert; equal+diff-issuer→lower
  VRF within window; outside window→no switch; k-bound rejection).
- **Risk:** getting 2b wrong silently follows minority forks → orphaned blocks.
  Pinned by A1 + the F2 cross-check vs cardano-node.
- **Dependencies:** A1, A2.

---

## Stage B — Reorg execution (storage + ledger sinks)

### B1. `ChainDb.switchToFork(commonAncestorHash, List<Block> newBlocks)`
- **Goal:** atomically replace the volatile suffix after a common ancestor with an
  alternative branch.
- **Touches:** `ChainDb` (storage). Today: `addBlock` (linear) + `rollbackTo`. Add
  `switchToFork`: verify `commonAncestorHash` is in the volatile fragment (within
  k of tip; else reject — >k reorg); **snapshot the displaced suffix**;
  `rollbackTo(commonAncestor)`; `addBlock` each `newBlock`; **on any failure,
  restore the displaced suffix** (so a bad fork never leaves a truncated chain).
- **Model choice:** keep `ChainDb` a **single linear chain** — candidate branches
  live header-only outside it (Stage C); a switch re-fetches the winning branch's
  bodies. This avoids a block-tree in storage (re-fetch on switch is rare and
  cheap). Document the trade-off.
- **Tests:** synthetic competing chains (extend, then switch to a longer/preferred
  fork sharing an ancestor); switch-then-switch-back; reject a fork past the
  settled tip; restore-on-failure (a `newBlock` that fails to link).

### B2. Reorg coordinator across the `BlockSink`s
- **Goal:** one operation that rolls **all** stateful consumers back to the common
  ancestor and re-applies the new chain, keeping `ChainDb` + ledger state
  consistent.
- **Touches:** `NodeFollower`'s sink wiring / a new `ReorgCoordinator`. The sinks:
  `SnapshotUtxo` (overlay undo ✓), `LedgerStateTracker` (precise per-block undo ✓,
  plan item 4), `GovernanceTracker` (**imprecise** forward-only undo — see its
  Javadoc), the enactors. Sequence: `sink.rollbackTo(ancestor)` for each, then
  feed the new blocks through `applyBlock` (the existing follow-apply path).
- **Gap to close:** `GovernanceTracker` lacks precise rollback. Either give it the
  same bounded inverse-log treatment (mirror `LedgerStateTracker`), or re-derive
  its small state from a checkpoint on a reorg. **Pick one in B2** — a reorg must
  not silently corrupt governance state.
- **Tests:** apply chain X (with certs/governance/stake), reorg to chain Y sharing
  an ancestor, assert every sink's state equals "as if Y were applied from the
  ancestor" (the precise-undo round-trip, extended across sinks).
- **Dependencies:** B1; item 4 (done).

---

## Stage C — Candidate fragments + header-first follow (single peer)

### C1. A validated header-fragment abstraction
- **Goal:** a per-peer `CandidateFragment`: an anchored, bounded (≤ ~k) sequence of
  **Praos-validated** headers with its tip `SelectView`, maintained from a peer's
  ChainSync stream (extend on `RollForward`, truncate on `RollBackward`).
- **Touches:** new `consensus`/`node-app` type; consumes `ChainSyncClient`
  (`requestNext` → `RollForward`/`RollBackward`) + `HeaderValidator`/`HeaderMonitor`
  (validate each header before admitting it to the fragment).
- **Tests:** drive a fragment with a scripted RollForward/RollBackward sequence;
  assert the fragment + tip SelectView track it; an invalid header is rejected (not
  admitted).

### C2. Restructure the follow loop: header-first, fetch-on-select
- **Goal:** stop eager per-block body fetch; instead build the candidate fragment
  from headers, run selection, and BlockFetch **only the selected chain's** missing
  bodies, then apply.
- **Touches:** `NodeFollower` (the big restructure — coordinate; it is also touched
  by the M5 worktree). Split `persistRolledForwardBlock` into: (i) admit header to
  fragment + validate; (ii) when the fragment's tip is selected, fetch bodies for
  the gap (`BlockFetchClient.fetchRange`) + ledger-validate + `addBlock`/sink.
- **Tests:** an integration test against a synthetic/recorded peer: headers stream
  in, bodies fetched only for the adopted chain, tip reached.
- **Risk:** invasive to the shared follow loop; do behind a flag and keep the
  single-linear-peer path working until E lands.

---

## Stage D — Single-peer own fork choice

### D1. `ChainSelection` for one peer
- **Goal:** bean compares the peer's candidate tip against its own chain via the A3
  comparator and **only switches when the candidate is genuinely preferred** —
  so a single (possibly adversarial) peer cannot walk bean onto a worse/minority
  chain by sending `RollBackward` + a shorter fork.
- **Touches:** new `ChainSelection` (consensus/node-app) holding the current tip
  SelectView (`ChainDb.tip()`) + the candidate fragment (C1); on candidate change,
  `preferCandidate` → if preferred, `ReorgCoordinator` (B2) to the candidate.
- **Tests:** peer offers a longer chain → switch; peer offers an equal-length
  worse-VRF fork → **no switch**; peer offers a shorter chain → **no switch**; peer
  offers a fork past k → reject + flag the peer.
- **Dependencies:** A, B, C.
- **Value:** even single-peer, this is a real safety upgrade over "trust the peer."

---

## Stage E — Multi-peer

### E1. Per-peer ChainSync clients + candidate registry
- **Goal:** N peers, each its own mux + `ChainSyncClient` on a virtual thread,
  each maintaining a `CandidateFragment` (C1); a thread-safe `CandidateRegistry`
  (peerId → fragment).
- **Touches:** generalize `NodeFollower` into a `MultiPeerFollower` driving a set
  of peer sessions; reuse the existing handshake/mux/clients per peer.
- **Tests:** two scripted peers → two candidates tracked independently.

### E2. Chain selection across all candidates
- **Goal:** pick the best of {current chain} ∪ {all candidates} by folding
  `preferCandidate` (A1 confirms the fold); when the winner ≠ current, reorg (B2)
  to it.
- **Touches:** `ChainSelection` extended to N candidates; runs on any candidate
  change.
- **Tests:** peer A longer than peer B and current → select A; A and B equal length
  → VRF tiebreak picks the right one; the winner changes as peers advance.

### E3. BlockFetch decision logic
- **Goal:** for the selected chain, fetch each missing body from **a peer that has
  it**, without duplicate fetches; if a peer can't serve a block, try another.
- **Touches:** a `BlockFetchDecision` over the registry + `BlockFetchClient` per
  peer. Start simple (fetch the selected suffix from the winning peer; fall back to
  others); bound in-flight fetches (cf. N2N-2 batch caps).
- **Tests:** selected chain spans blocks only some peers have → fetched from the
  right peers; a peer that 404s a block → refetched elsewhere.

### E4. Peer lifecycle
- **Goal:** connect to a configured relay set; **reconnect with backoff** (fixes the
  Preprod no-reconnect stall — see [[preprod-vanrossem-soak-findings]]); **bound**
  concurrent peers (cf. MUX-7); **ban/disconnect** a peer that serves an invalid
  header (Praos-invalid), a body that fails validation, or a fork past k — drop its
  candidate and stop fetching from it.
- **Touches:** the `MultiPeerFollower` peer table + a small `PeerScore`/ban set;
  idle/keepalive timeouts (cf. MUX-3).
- **Tests:** peer drop → reconnect resumes; an adversarial peer (bad header) →
  banned, its candidate removed, selection unaffected; bounded peer count enforced.
- **Out of scope (note):** ledger/P2P peer discovery, topology, peer churn —
  static configured peers first.

---

## Stage F — Verification harness (woven through, not last)

- **F1 (with A3):** comparator property/unit tests (order laws + each clause).
- **F2 (the decisive gate, with D/E):** **fork-choice differential** — construct
  competing chains (synthetic forks + replayed real reorg windows from Preview/
  Preprod) and assert **bean selects the same tip as a stock cardano-node** on the
  same inputs. New `make fork-choice-diff`. This is what catches a wrong tiebreak.
- **F3 (with E):** **multi-peer soak** — bean follows ≥2 peers across a deliberate
  peer drop and a real reorg window; survives, reconnects, never wedges, tip
  matches the oracle (extends `make soak`).
- **F4 (with E4):** **adversarial corpus** — a peer offering an invalid header, a
  valid-but-shorter/worse chain, a >k fork, or a valid header with an invalid body;
  assert bean rejects/doesn't-switch and bans the peer. Port expected-reject vectors
  where available.

---

## Dependencies & sequencing

```
A1 → A2 → A3            (pure fork choice; start here, lowest risk)
A3 + B1 → B2           (reorg execution; needs item 4 ✓, GovernanceTracker undo gap)
A,B + C1 → C2          (header-first follow; invasive, coordinate on NodeFollower)
A,B,C → D1             (single-peer own fork choice — a shippable safety milestone)
D → E1 → E2 → E3 → E4  (multi-peer)
F1‖A3, F2‖D, F3/F4‖E   (verification alongside)
```

Cross-cutting prerequisites: **Phase 2 header validation** (validated candidates —
its `HeaderValidator`/`HeaderMonitor` are reused per peer; enforce-mode strengthens
candidate trust); **precise ledger rollback** (item 4 ✓ for `LedgerStateTracker` +
`SnapshotUtxo`; **`GovernanceTracker` still needs it — closed in B2**).

## Risks (ranked)

1. **Wrong tiebreak (2b).** Silently follows minority forks → orphans. Mitigate:
   A1 source-grounding + F2 cross-check vs cardano-node; never ship D/E without F2
   green.
2. **Reorg state corruption.** A sink left inconsistent after a switch. Mitigate:
   B2 round-trip tests across *all* sinks; close the `GovernanceTracker` undo gap;
   `switchToFork` restore-on-failure (B1).
3. **`NodeFollower` restructure (C2)** collides with concurrent worktrees and the
   live ledger-state wiring. Mitigate: flag-gated path; keep single-peer working
   until E.
4. **Multi-peer concurrency.** Shared selection state across per-peer virtual
   threads. Mitigate: confine selection to one monitor; candidates are immutable
   snapshots handed to it.
5. **Scope creep into P2P/Genesis.** Explicitly out: static peers + Praos
   longest-chain only.

## Definition of done

Multi-peer follow with own Praos fork choice: bean tracks N peers, selects the best
validated chain by the confirmed Praos order (k-bounded), reorgs all state
consistently, reconnects/bans peers — and **F2 (same tip as cardano-node on
competing chains) + F3 (multi-peer soak across a drop + reorg) are green**.

---

## Implementation status (2026-06-14)

All components are implemented, unit/property/end-to-end tested, and integrated to `master`:

| Stage | What | Where |
|---|---|---|
| A1 | Praos `ChainOrder` research, 2 reconciled passes | `lode/research/consensus/{chain-selection,REVIEW}.md` |
| A2 | `SelectView` + `BlockHeader` tiebreak fields (issuer, VRF output, opcert) | `consensus/SelectView`, `network-protocols/BlockHeader` |
| A3 | `ChainOrder` comparator + `VrfTiebreakerFlavor` (CONWAY=Restricted 5) | `consensus/ChainOrder` |
| B1 | `ChainDb.switchToFork` (atomic, restore-on-failure, refuses >k) | `storage/ChainDb` |
| B2 | `ReorgCoordinator` + **GovernanceTracker precise rollback** (gap closed) | `node-app/ReorgCoordinator`, `GovernanceTracker` |
| C1 | `CandidateFragment` (validated header window) | `consensus/CandidateFragment` |
| C2 | `HeaderFirstFollow` (per-peer header-first event handler, fetch-on-select) | `node-app/HeaderFirstFollow` |
| D1 | `ChainSelection` + `ChainDbReorgExecutor` (own fork choice; true-common-ancestor) | `node-app/ChainSelection`, `ChainDbReorgExecutor` |
| E1/E4 | `CandidateRegistry` (peer fragments + ban/bound) | `node-app/CandidateRegistry` |
| E2 | `MultiPeerSelection` (cross-candidate fold) | `consensus/MultiPeerSelection` |
| E1–E4 | `MultiPeerFollower` (orchestration + `tcpFactory`) | `node-app/MultiPeerFollower` |
| F1 | comparator order-law properties | `ChainOrderProperties` |
| F4 | adversarial corpus, end-to-end | `node-app/AdversarialFollowTest` |
| F2 leg 1 | spec-derived fork-choice differential | `make fork-choice-diff` |
| validator | per-peer enforce-mode, rollback-able header validator | `node-app/PeerHeaderValidator` |
| live wiring | `--peers` runs `MultiPeerFollower` (per-peer validators seeded from the snapshot) | `node-app/FullNodeMain` |

**Per-peer validator (the live-wiring blocker) — done.** `PeerHeaderValidator` is the enforce-mode,
per-candidate, rollback-able header validator the multi-peer follow needed: each peer evolves its
own Praos nonce/opcert state along its candidate, rejects invalid headers (vs `HeaderMonitor`'s
log-only), and rewinds in lock-step with its fragment on a RollBackward (the reason a shared
`HeaderMonitor` could not serve). `MultiPeerFollower` takes a per-peer validator factory and
fast-forwards each to its anchor; `FullNodeMain --peers host:port,...` wires it live behind an
off-by-default flag (requires `--snapshot` for the validator seed). `NodeFollower` stays the default.

**Owner-gated remainder** (needs a running/prebuilt cardano-node + network — the M6-soak gating):

- **F2 leg 2** — live differential vs a stock cardano-node on replayed real reorgs
  ([lode/runbooks/fork-choice-differential.md](../runbooks/fork-choice-differential.md)).
- **F3** — the multi-peer soak across a deliberate peer drop + a real reorg (extends `make soak`),
  the gate before `--peers` (and N2N mempool diffusion on that path) becomes the default.
