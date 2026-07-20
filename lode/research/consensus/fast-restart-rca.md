---
type: Report
title: "Fast-restart RCA — eliminating the producer restart re-fold (settled residue [part 1] + volatile window [part 2])"
date: 2026-07-20
---

# Fast-restart RCA — eliminating the ~28-minute producer restart re-fold

## Symptom (live evidence — ZW3RK mainnet producer, node-1, 2026-07-20)

Every producer restart, bean spends ~28 minutes catching up because it
**network-re-follows the whole post-snapshot residue** (~80 k–127 k slots) at
~23 slots/s instead of resuming near the tip. Boot log:

```
↻ ledger tracker active — fresh-folding the live UTxO from snapshot slot 192838212 (overlay resume would desync σ, #157)
⚠ UTxO overlay point (192838212) lags the chain-store tip (192918233) by 80021 slot(s) — a long re-follow lies ahead (possibly a divergent restart).
↻ #78 resume: seeding per-peer Praos validators from the nonce checkpoint at slot 192918233 (epoch 644) — no snapshot re-derivation
⚠️ [reorg] sink applied point (192838212) trails the adoption ancestor (192918233) but no local chain window could be applied — the derived views may lag until a resume realign (WP11)
```

The `#78` nonce/header checkpoint **already resumes near the tip** (slot
192918233). Only the **UTxO + σ fold path** re-does the entire residue — and it
re-does it over the **network**, even though the settled residue is already on
local disk.

## The architectural principle we are steering toward

Settled history (blocks `> k` in the past, `k = 2160`) is **immutable** → it can
**always** be folded fast (local replay, no reorg risk). Only the last `k` blocks
(the volatile window) need stepwise, reorg-safe folding. A restart should
**fast-fold `[resume, tip−k]` from local settled history** and **stepwise-fold only
`[tip−k, tip]`** from the network. Today bean stepwise-network-re-follows the
*whole* residue — that is the bug.

---

## The three proven root causes (cited to code)

### RC1 — #157: the overlay resume is disabled because σ (ledger state) is not persisted

`OverlayResumePolicy.decide` (`node-app/.../node/OverlayResumePolicy.java`)
returns `FRESH_FOLD_FROM_SNAPSHOT` whenever a **ledger state tracker is active**
(the producer / leadership / σ path) and the overlay checkpoint is ahead of the
snapshot. `FullNodeMain.java:531-557` then calls `snapshotUtxo.reset(basePoint)`
— discarding the near-tip UTxO overlay checkpoint and re-seeding the UTxO at the
**snapshot** slot.

**Why the overlay resume desyncs σ.** The off-heap UTxO overlay (ADR-0022) *is*
persisted (checkpoint near the tip). The **ledger state tracker** — the
delegation/reward maps and the σ mark/set/go snapshots that leadership reads — is
**snapshot-seeded and fold-advanced, and is NOT persisted**
(`OverlayResumePolicy` javadoc; `LedgerStateTracker`). Resuming the UTxO overlay
*ahead* of the snapshot while σ stays frozen at the snapshot epoch is exactly the
#149 wedge: a mid-history active-stake change (Preview epoch 1334, active_stake
3.10 B → 1.669 B, Koios-confirmed) is missing from σ, so a canonical block's pool
σ-fraction is ~2× wrong, its leader threshold halves, and bean false-rejects a
canonical block on leadership and bans every peer
(`Regression_157_resume_sigma_desync`).

**Is #157 truly unresumable, or fixable?** It is **fixable** — the σ state is not
intrinsically unresumable. Two options:
- **(a) persist σ too** so the overlay + σ resume together → near-instant restart.
  This means serializing the *entire* ledger state (delegation/reward maps,
  mark/set/go σ snapshots, pot balances, pool params, governance) to a new on-disk
  format, and keeping that format byte-exact with the code that computes σ — heavy
  and drift-prone.
- **(b) re-fold both together from LOCAL disk** (the fix chosen). #157's desync is
  *structurally impossible* once the UTxO and σ advance together; the only defect
  is that the re-fold runs over the **network** instead of the **local settled
  chain we already hold**. Re-folding from disk keeps the #157 invariant (UTxO + σ
  advance in lockstep) and gets ~all the speed of (a) with none of the new
  serialization surface. So #157 is **not** the thing to "fix" — it is already
  correct; the cost it imposes (a full re-fold) just needs to run at disk speed.

### RC2 — WP11: no local chain window can be applied because the sink's resume point (the snapshot block) is not stored

`ReorgCoordinator.healUnappliedLocalBlocks` (`ReorgCoordinator.java:174-209`)
tries to fast-forward the sink from the local `ChainDb` by walking
`chainDb.next(sink.appliedPoint().hash())`. On a snapshot-boot restart the sink's
applied point **is the snapshot point** (192838212). But the snapshot block is
**never stored** in the chain store — bean bootstraps from a Mithril snapshot, so
the chain store's *first* block is the one *after* the snapshot (192838213). Thus
`chainDb.next(snapshotHash)` resolves the snapshot's block-number via
`blockNumberOf` → miss → empty → the heal walk cannot start → "**no local chain
window could be applied**".

This is the same root as the single-peer follow re-fetch:
`NodeFollower.follow` computes `start = resumeStart(chainDbTip, overlayApplied,
fallbackStart)` = the **earlier** of the chain-store tip and the sink's applied
point (`NodeFollower.java:453-473`). With the sink reset to the snapshot, `start =
snapshot`, so `findIntersect(snapshot)` makes the peer serve `[snapshot, tip]`
**over the wire** — re-fetching blocks bean already holds locally. That network
re-fetch + full phase-1 validation is the ~23 slots/s, ~28-minute catch-up.

### RC3 — ImmutableDB is ~21 MB, but the settled residue **is** persisted (hypothesis refuted)

The task hypothesis was "settled chain is NOT persisted to ImmutableDB". **Reading
the code refutes it.** `ChainDb`'s async settler (`ChainDb.java:429-556`,
APPEND-THEN-REMOVE) settles every block `> k` deep into the `ImmutableDb`, and the
close-drain persists the whole beyond-`k` backlog on shutdown
(`ChainDb.java:465-476`). Two independent boot-log facts prove the residue is on
disk:
- The `#78` checkpoint at slot 192918233 is **honoured**, and
  `resumableCheckpoint` (`FullNodeMain.java:2772-2791`) honours a non-retrievable
  checkpoint **only** when `checkpoint.slot ≤ chainDb.settledTip().slot`. So
  `settledTip = immutable.tip() ≥ 192918233`.
- `chainDb.tip()` on a fresh restart returns `immutable.tip()` (the volatile
  fragment is empty — re-folded from the snapshot on restart), and the log reports
  it as 192918233.

So the ImmutableDB holds a **contiguous** `[snapshot+1, settledTip]` chain — ~4000
mainnet blocks ≈ **21 MB** (the whole post-snapshot residue). "~21 MB" is
"near-empty" only relative to a *full* mainnet node (~150 GB): bean bootstraps
near-tip from a Mithril snapshot, so it only ever holds `[snapshot, tip]`. **The
settled chain IS persisted. The defect is that the restart re-fetches it from the
network instead of replaying it from the local disk it already holds.**

---

## The fix — replay the local settled chain into the sink on restart

Add a boot-time **local settled-chain replay** for the snapshot path — the direct
analog of the from-genesis `FromGenesisCertStateReplay` (#117), which already
replays the local `ChainDb` through the `LedgerStateTracker` on a snapshot-less
node. The snapshot path never had it, because the UTxO overlay is *reset* (RC1),
so *both* the UTxO and σ need re-folding (from-genesis only re-folds σ; its UTxO
overlay is durable and resumed).

`SettledSinkReplay.rebuild(chainDb, followSink, resumeFrom)`:

- Runs after the follow sink is composed and **before** the network follow starts,
  on the snapshot path, when the sink lags the settled tip.
- Walks the local `ChainDb` (`next(null)` → `atNumber(n+1)`) from the block after
  `resumeFrom` (the snapshot) to the tip, folding each block through the composed
  **core state sink** (UTxO → governance → enactors → σ tracker) via the ordinary
  `applyBlock`. On a fresh restart the volatile fragment is empty, so the chain
  store *is* the settled `[snapshot, tip−k]` residue — the fast-fold half of the
  principle; the last `k` (not on disk) is left to the stepwise follow.
- **Fold-only** (the local blocks are already settled/validated — no re-validation),
  **idempotent per point** (each sink skips a block `≤` its current point —
  `SnapshotUtxoLsm.java:369-372`, `LedgerStateTracker`), **memory-bounded** (the
  UTxO sink auto-flushes settled layers into runs, `SnapshotUtxoLsm.java:376-400`;
  the tracker journal is capped at `k`).
- Feeds the **core** state sink, not the observer-wrapped follow sink, so a boot
  replay of historical blocks does not emit spurious forge-adoption verdicts or
  Leios announcement voting contexts.

After the replay, the sink's applied point is the settled tip. The follow's
`resumeStart` then returns the settled tip, so `findIntersect(settledTip)` fetches
only the small `(settledTip, network-tip]` tail (the `k` volatile window +
downtime) — no network re-fetch of the settled residue.

**σ/η correctness.** The replay advances the UTxO and σ **together** through the
same composed sink, in chain order — byte-identical to the fold the network
re-follow would perform, just sourced from local disk. This preserves the #157
invariant by construction (the UTxO can never be ahead of σ), and it reuses the
existing σ mark/set/go + `#78` nonce checkpoint machinery unchanged. The `#78`
header/nonce path already resumes at the settled tip; the replay simply brings the
UTxO/σ sink to the same point, so the follow advances both from an aligned start.

### Relationship to TURBO residue (parallel work — do not edit)

`TurboResidueBoot` (opt-in `BEAN_TURBO_RESIDUE=1`, being corrected on a separate
`turbo-*` branch) bulk-fetches + batch-verifies the residue **from peers** — the
right tool when the residue is **not** local (a genuinely stale snapshot /
from-genesis). This fix is complementary: it handles the residue that **is** local
(the normal restart). `SettledSinkReplay` runs before the turbo/follow block; when
both are enabled it advances the sink first, and turbo's `[S, T−k]` fold then
no-ops via the same idempotency guard. This fix does not modify any
`node-app/.../node/sync/` turbo file.

## Operational impact

| | Before | After |
|---|---|---|
| Restart catch-up source | network re-fetch `[snapshot, tip]` | local disk replay `[snapshot, tip−k]` |
| Rate | ~23 slots/s (network + phase-1) | disk-speed fold (fold-only) |
| ~28-min residue re-follow | every restart | eliminated; only the `k`-block volatile tail is fetched |
| σ/η correctness | correct (fresh fold) | correct (same fold, local source) — #157 invariant preserved |

---

# Part 2 — the last-`k` VOLATILE window resume (the residual ~36-min cost)

*Follow-up to #18 (Part 1). Live evidence: ZW3RK mainnet producer node-1,
2026-07-20, master `587366549` with #18.*

## Symptom — Part 1 fixed the settled residue; the volatile window remained on the network

With #18 live, the boot log shows `SettledSinkReplay` engaging correctly:

```
↻ fast-restart: replaying the local settled chain [slot 192838212 → tip] into the live UTxO/σ (4385 blocks on disk) — no network re-follow of the settled residue
```

Yet the restart still took **~36 min**. Measured: after the settled replay the
CHAIN-STORE tip was `192936446` (the immutable/settled tip = `live − k`), while the
LIVE tip was `~192983582` — a **~47 k-slot gap** = the last **`k = 2160` blocks**
(~12 h of mainnet chain). That window was **network-re-followed** at ~20 slots/s
(`[multipeer] adopted run via relay-3 → tip block … at slot …`) — the dominant
residual restart cost. #18 stops the sink at the immutable tip and hands the whole
volatile window to the network follow.

## Proven root cause — the volatile fragment is IN-MEMORY only, discarded on close

Cited to code (not speculation):

1. **The chain store's volatile fragment is not persisted.**
   `ChainDb.recent` is an in-memory `ArrayDeque<StoredBlock>`. The async settler
   drains only blocks **> `k`** deep into the `ImmutableDb`; the close-drain
   (`ChainDb.settleLoop`, "keep draining until `recent.size() <= k`") deliberately
   leaves the ≤`k` fragment volatile and the javadoc said it is "re-folded from the
   snapshot on restart". So on shutdown the last `k` blocks are **dropped**, never
   written to disk.

2. **⇒ the chain-store tip on restart = the immutable (settled) tip.** On reopen
   `recent` is empty, so `ChainDb.tip()` falls through to `immutable.tip()`
   (= `live − k`). `recentCheckpoints` (the ChainSync `findIntersect` offer) then
   only reach the settled tip, so a peer's intersection lands at `live − k` and it
   serves the entire `(live − k, live]` window as **new** blocks — full re-fetch +
   phase-1 validation. And `SettledSinkReplay`, walking the unified `ChainDb` read
   API (`next(null)` → `atNumber(n+1)`), reaches only the settled tip because that
   is all that is on disk — so `NodeFollower.resumeStart` (= earlier of chain-store
   tip and sink applied point) resolves to `live − k`.

3. **The volatile blocks are NOT on disk — a persistence gap** (this is the fix
   point). They were valid, already-adopted local blocks; only the discard-on-close
   made the follow re-fetch them.

## Fix — persist + reload the volatile fragment (everything else is existing machinery)

The fix is a **storage-layer** change; the consensus/follow path is untouched
because it already extends automatically once the volatile blocks are on disk:

- **`VolatileFragmentStore`** (new, `storage`): an atomic (temp→`ATOMIC_MOVE`),
  self-describing sidecar codec for the ≤`k` fragment — `MAGIC/VERSION`, the
  `anchorHash` (the settled tip it links onto), then the blocks. A corrupt/truncated
  file decodes to `Optional.empty()` (never throws).
- **`ChainDb`** gains a nullable `volatileFragmentFile`. `close()` persists the
  settled-down ≤`k` fragment (after the settler join — `recent` is then quiescent);
  the constructor **reloads** it (before the settler starts) **iff** it is
  self-consistent AND `anchorHash == immutable.tip().hash()` AND block-number
  contiguous with `settledTip + 1` AND ≤`k`. Any failure ⇒ `recent` stays empty
  (degrade to the network re-follow — a slower restart, never a wrong chain).
  `FullNodeMain` wires `db/<net>/volatile-fragment` (honors `--db-dir`).

Once `recent` is reloaded, the rest is **unchanged, existing** behaviour:

- `ChainDb.tip()`/`recentCheckpoints` span the **volatile tip**, so `findIntersect`
  anchors there and the peer serves only blocks minted during downtime.
- `SettledSinkReplay` (Part 1) walks the whole store, so it now folds the settled
  residue **and** the reloaded volatile window into the core UTxO/σ sink — advancing
  it to the volatile tip at disk speed. **This is the extension of #18's replay
  window from `immutable-tip` to `volatile-tip`.** No `SettledSinkReplay` code
  change — only its javadoc, which previously assumed an empty fragment.
- `resumeFor` = `min(chainDbTip, overlayApplied)` = **volatile tip** for both, so
  the follow fetches only `(volatile-tip, network-tip]`.

## σ / η safety — the seed floor stays at the settled tip

The multi-peer per-peer validators (`PeerHeaderValidator`) are seeded at
`seedPoint` and fast-forward their η through **local** on-chain headers up to each
peer's intersection (`MultiPeerFollower.fastForwardToAnchor` →
`trustedHeaderStream(chainDb::next, seedHash, anchorHash)`). On the snapshot path
`seedPoint` is the **#78 nonce checkpoint at the settled tip** — a durable,
never-rolled-back point. This fix **does not move the seed**: with the volatile
window reloaded, the validator fast-forwards its η from the settled-tip seed through
the reloaded volatile headers (from **local disk**, no network) up to the volatile
tip, exactly the fold a continuously-running node performed — **byte-identical η**.
Because the seed floor stays at the settled tip, the seed remains a valid reorg
floor: any legitimate reorg is < `k` deep (Ouroboros common prefix), hence **above**
the settled tip, so it is fast-forwardable and reconcilable exactly as before.

## Reorg-during-downtime safety

The reloaded volatile chain is the chain bean **held** at shutdown; it is a resume
point, not a claim of canonicity. If the network reorged into the last-`k` window
while bean was down, the follow heals it with the **existing** path:
`findIntersect` (over `recentCheckpoints`, which span the volatile fragment) returns
the deepest **common** ancestor — in `[settled-tip, volatile-tip]`, above the seed
floor — the per-peer validator fast-forwards to it from the settled-tip seed, and
`ReorgCoordinator` rolls the chain **and** the sink back to it and switches to the
peer's branch (rolling η back via `PeerHeaderValidator.rollbackTo`'s bounded
undo-log). A roll deeper than `k` (below the settled tip) is still refused — the
reload never widens the accepted-rollback set (verified:
`ChainDbVolatileResumeTest.aReloadedFragmentReorgsFromTheDiskResumedTip`).

## Test evidence

- `ChainDbVolatileResumeTest` (`storage`): the ≤`k` fragment survives close/reopen
  byte-exactly and the tip resumes at the **volatile** tip; a stale (non-anchoring)
  sidecar, a corrupt sidecar, and the no-sidecar case all fall back safely to the
  settled tip; a reorg into the reloaded window rolls back correctly with the settled
  tip as the floor.
- `Regression_fast_restart_volatile_window_resumed_from_disk` (`node-app`): after a
  real close/reopen with the sidecar, `SettledSinkReplay` folds **all four** local
  blocks (settled + volatile) and the sink reaches the volatile tip **byte-identical**
  to a continuously-folding control node; `resumeFor` flips from the snapshot to the
  **volatile tip**. The paired control (no sidecar) folds only the settled 2 and stops
  at the settled tip — pinning the sidecar as the load-bearing difference.
- `nix develop -c gradle :storage:check :node-app:check` — green.

## Operational impact (Part 2)

| | #18 alone (Part 1) | + Part 2 (this) |
|---|---|---|
| Restart catch-up of the last `k` | network re-fetch `(tip−k, tip]` (~20 slots/s ⇒ ~36 min) | local disk replay + fold; only downtime blocks fetched |
| Chain-store tip on restart | settled tip (`live − k`) | **volatile (pre-restart) tip** (`~live`) |
| Sink applied tip after boot replay | settled tip | **volatile tip** (SettledSinkReplay window extended) |
| σ/η | correct to settled tip; volatile window re-derived over network | correct to volatile tip, byte-identical, from local disk |
| Expected restart time | ~36 min | **minutes** (only genuinely-new blocks from the network) |

**Crash-safety scope.** Persistence is on clean `close()` (the `node-shutdown`
hook, SIGTERM). A `SIGKILL`/OOM-kill skips it ⇒ the reload finds no/stale sidecar
and degrades to the network re-follow (the pre-fix behaviour — no regression).
Incremental crash-safe persistence of the fragment is a possible future robustness
enhancement.
