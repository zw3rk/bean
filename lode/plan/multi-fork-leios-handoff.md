---
type: Plan
title: "Handoff — multi-fork ledger (L2.3 C1–C2) + Leios speculative handles (L2.4 D0–D5)"
---

# Handoff: multi-fork ledger (C1–C2) + Leios speculative handles (D0–D5)

For the **leios team**. Two coupled work streams that share one substrate
([ADR-0023](../decisions/0023-l2-versioned-ledger-handles.md) L2). The L2 **core +
all the infrastructure** these depend on is **done and on master** — do not
rebuild it. This doc lists the precise remaining tasks, their dependencies, and
the seams to build against.

Why one handoff: **C1–C2 is Leios-coupled.** It is net-negative for honest Praos
(eager all-candidate application is continuous work that only pays off with
frequent forks), and it wires the *same* `MultiForkUtxo` the Leios D-tasks wire.
Doing C1–C2 and D0–D5 as one package avoids a standalone Praos regression and a
double integration.

---

## 0. Foundation already on master (build on this; do not redo)

| Component | Path | What it gives you |
|---|---|---|
| `LedgerHandle` | `storage/.../LedgerHandle.java` | Immutable diff-layer chain over a `SettledStore`: `base`, `apply(diffs,slot)`, `lookup`/`get`, `foldThrough(settledSlot)` (settle+re-anchor), `truncateTo(slot)` (rollback=drop layers), `dropSettledPrefix(slot)` (re-anchor without re-settling), `volatileNet()`. O(1) fork = retain the reference. |
| `OverlayLayer` | `storage/.../OverlayLayer.java` | One block's immutable `{UtxoKey → Present|Tombstone}` diff + parent pointer. |
| `SettledStore` / `SnapshotUtxoLsm.SnapshotSettled` | `storage/.../SettledStore.java`, `consensus/.../SnapshotUtxoLsm.java` | The base+overlay fall-through a handle reads through (overlay runs over the immutable snapshot base). |
| `MultiForkUtxo` | `storage/.../MultiForkUtxo.java` | **The per-candidate ledger.** `fork(parent,child)` = O(1) CoW; `apply(forkId,diff,slot)`; `adopt(forkId)` = O(1) switch; `prune`; `foldThrough(minCommonSlot)` (settle once + re-anchor the rest); `selected()`. Single-writer; publish `selected()` to the live view. |
| `UtxoBlockDiff` | `node-app/.../localclient/UtxoBlockDiff.java` | Pure `of(ConwayBlockBody) → Map<UtxoKey,UtxoLookup>` (created→Present(rawTxOut), spent→Tombstone, is_valid/Babbage collateral handled). |
| `SnapshotUtxoLsm` | `node-app/.../localclient/SnapshotUtxoLsm.java` | The live UTxO. Its <k window IS a `LedgerHandle` chain (B1–B4). **Seams for you:** `settledBacking()` (the shared `SettledStore` to root forks on) and `adoptHandle(LedgerHandle)` (publish a selected fork as the live query view — O(1) switch). |
| `LsmUtxoStore.BaseFloor` | `storage/.../LsmUtxoStore.java` | Compaction keeps base-shadowing tombstones (the resurrection bug fix). |
| `LeiosEbApplicator<S>` | `consensus/.../leios/LeiosEbApplicator.java` (**on `leios-m8`**) | The CIP-0164 §9 dual-state EB applicator, **generic over `S`** + a `TxApplier<S>`, with the work-reuse set. Designed so `S = LedgerHandle` drops in without a rewrite. |

**Gates already green (your regression net):** `SnapshotUtxoLsmDifferentialTest`
(engine vs reference, B5), `MultiForkUtxoTest` (fork/adopt/foldThrough + a 1500-op
differential, C4), `LedgerHandleTest`, `Regression_overlay_compaction_keeps_base_tombstones`.

---

## Stream A — C1–C2: wire multi-fork into the follow path

**Goal:** the follower owns a `MultiForkUtxo`, builds a handle per live candidate,
and adopts the winner on each selection (O(1) switch instead of rollback-replay).

### Architecture facts (confirmed by reading the code — read before designing)

- Follow path: `MultiPeerFollower` → `ChainDbReorgExecutor` → `ReorgCoordinator`
  → a **composite `BlockSink`** (`followSink`, built at `FullNodeMain.java:764`,
  which **includes `snapshotUtxo`**). `new ReorgCoordinator(chainDb, followSink)`
  at `FullNodeMain.java:1133`; `new MultiPeerFollower(...)` at `:1131`.
- `ReorgCoordinator.reorg(ancestor, branch)` does `sink.rollbackTo(ancestor)` then
  per-block `sink.applyBlock(...)` over the winning branch, with σ-drift-#35
  failure handling that rolls **chain + all sinks** back to block i−1 on a
  mid-branch throw. Keep that invariant.
- The fetch/apply flow is **single-selected-chain**: `branchBuilderFor` builds only
  the *winning* branch's `ForkBlock`s. Eager all-candidate means a **fetch-policy
  change** (fetch every live candidate fragment's bodies), not just an apply change.
- **Hard constraint:** `adoptHandle` (sets `head`) and the B1–B4 path (`head` +
  `volatilePoints`, used by `applyBlock`/`rollbackTo`/the fold) **cannot coexist on
  one node** — `adoptHandle` does not maintain `volatilePoints`. So the multi-peer
  UTxO must be **fully follower-driven via `MultiForkUtxo` + `adoptHandle`**, and
  `SnapshotUtxoLsm` must **leave the coordinator's composite sink**. This is the
  "single large swap," not an incremental graft.

### Tasks

| # | Task | Depends on | Test |
|---|---|---|---|
| **A1** | Remove `SnapshotUtxoLsm` from the composite `followSink`. The follower owns `MultiForkUtxo(snapshotUtxo.settledBacking(), mainId)`; after the coordinator advances the *other* sinks for a block, the follower applies `UtxoBlockDiff.of(block)` to the selected fork and `snapshotUtxo.adoptHandle(forks.selected())`. Mirror reorgs (`forks` rollback = re-fork at the ancestor) **in lock-step** with the coordinator, preserving the σ-drift-#35 failure rollback. | Foundation | The selected-chain UTxO is byte-identical to today's (run the existing follower ITs + a new "selected-fork == coordinator chain" check). |
| **A2** | Eager per-candidate: fetch every live candidate fragment's bodies and `forks.apply(candidateId, …)` to its fork as they arrive (a fetch-policy change in `MultiPeerFollower`). Add per-candidate phase-1 body validation. | A1 | A scripted multi-peer test: two candidates built concurrently; both forks' views correct. |
| **A3** | Selection adopts the winner (`forks.adopt(winnerId)` + `adoptHandle`) — O(1); `forks.prune` losers; `forks.foldThrough(minCommonSettledSlot)` to bound memory (anchor = the min-common point across live forks). | A2 | Memory-bound test (N forks → bounded layers); reorg-equivalence (switch == rollback-replay) — extend `MultiForkUtxoTest`. |
| **A4** ★ | Live `--peers` fork-choice soak: 0 false reorgs / 0 UTxO divergence vs a stock node over ≥N epochs. **Owner-gated** (like the enforce/diffusion flips). | A1–A3 | Synthesize first (replay settled history + injected reorgs through the multi-handle path); reserve the live run for the residue. |

**Risk:** `MultiPeerFollower` is 1206 lines, concurrency-critical, with a history
of wedge/orphan incidents (`forge-orphan-wedge-cascade`, `forge-leap-rca`). A1 is
the dangerous step; gate it hard and land it behind a soak, not a deadline.

---

## Stream D — L2.4: Leios speculative handles (CIP-0164)

**Goal:** bind the Leios EB applicator to real `LedgerHandle`s — pipelined IB/EB
application over duplicated handles, the dual ledger state as two handles.

| # | Task | Depends on | Note |
|---|---|---|---|
| **D0** | Rebase `leios-m8` onto current master (it is well behind — picks up L2.1/L2.2, the UTxO retire, B1–B4, `MultiForkUtxo`). | — | Keep the backup branches (see memory `leios-branch-rebase`). |
| **D1** | Bind `LeiosEbApplicator<S>` with `S = LedgerHandle`: `TxApplier<LedgerHandle>` = validate a tx against the handle view + `handle.apply(txDiff)` (reuse `UtxoBlockDiff` for the per-tx diff). | D0, **`ledger-dijkstra`** | **EXTERNALLY BLOCKED:** needs the byte-exact Dijkstra phase-1 validator, which does not exist yet (gated on the **M7 CDDL freeze**). This is the gate on the whole D-line. |
| **D2** | Dual ledger state = two handles: `baseStateFor` returns the certified-EB handle (CertRB) or the predecessor handle (TxRB), both `MultiForkUtxo.fork`'d from the common base. | D1 | Test vs leios-m8's existing abstract-`S` CIP-0164 §9 semantics. |
| **D3** | Pipelined IB/EB: one speculative `fork` per in-flight IB/EB; on certification the RB `adopt`s the certified fork; abandoned EBs' forks are `prune`d. Map the work-reuse set to handle-extension (txs already in the parent's layers aren't re-applied). | D1 | — |
| **D4** | Bound speculative-handle memory: `foldThrough` + abandoned-line reclamation; heap-bound at ≥1000 TPS. | D3 | — |
| **D5** ★ | Equivalence gate: pipelined-over-handles == sequential; CIP-0164 §9 conformance. | D3, D4 | Gate: the Leios milestone (M9.x). |

---

## Dependency graph

```
foundation (on master) ─┬─▶ A1 ─▶ A2 ─▶ A3 ─▶ A4★            (Stream A: follower wiring)
                        │
                        └─▶ D0 ─▶ D1 ─┬─▶ D2                 (Stream D: Leios)
                              │       └─▶ D3 ─▶ D4 ─▶ D5★
                              │
                   ledger-dijkstra (M7 CDDL freeze) ─▶ D1   ← external blocker, gates the D-line
```

**Sequencing recommendation:** do **D0** now (rebase, unblocks everything else and
keeps leios-m8 current). Hold **D1+** until `ledger-dijkstra` lands. Do **A1–A3**
whenever there is follow-path bandwidth (it does not need `ledger-dijkstra`), but
land **A1** behind the **A4** soak — it is the riskiest change in the node. A and
D share `MultiForkUtxo`, so a developer doing both keeps one mental model.

## Where the bodies are buried (quick map for whoever picks this up)

- `FullNodeMain.java:764` — `followSink` composition (remove the UTxO sink here for A1).
- `FullNodeMain.java:1131-1133` — `MultiPeerFollower` + `ReorgCoordinator` wiring.
- `ReorgCoordinator.java:66-120` — `reorg()` + the σ-drift-#35 failure rollback you must preserve.
- `MultiPeerFollower.java` ~`branchBuilderFor` / `ChainDbReorgExecutor` — the single-chain fetch to generalise for A2.
- `consensus/.../leios/LeiosEbApplicator.java` (leios-m8) — the `S`/`TxApplier` seam for D1.
