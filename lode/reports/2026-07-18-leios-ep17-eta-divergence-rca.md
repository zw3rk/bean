---
type: Report
title: "RCA #198 — leios/Musashi ep17 η divergence: 0 adopted forges since the 16→17 boundary"
date: 2026-07-18
---

# RCA #198 — leios ep17 η divergence (0/212 forged blocks adopted since slot 1468800)

## Signature (verified)

- `~/bean/leios/forge-adoption-ledger-leios.csv`, rows `slot ≥ 1468800 ∧ forged=true`:
  **212 orphaned / 218 pending / 0 adopted** (grown from the owner's 187/193/0 snapshot; the
  wipeout is total and ongoing). Pre-boundary epoch 16 landed normally (`adopted` rows throughout).
- The network is healthy: the node keeps adopting the other SPOs' chain (1584 `adopted run`s in the
  current run) — and, decisively, **bean's own enforce-mode per-peer header validation accepts the
  network's epoch-17 headers** (zero `HEADER_CRYPTO` violations), which requires the *correct* η₁₇
  for the VRF-certificate check. So bean-the-validator knows the right η₁₇ while
  bean-the-producer forged with a different one.

## η verdict

| value | source |
|---|---|
| η₁₅ = `9e0555e6c6cb5368c034cc06ad493850a5f11160263791a5613aa5b0cbd20e01` | boot rebuild print, 2026-07-17 07:2xZ (`✓ from-genesis: epoch nonce η rebuilt from 55684 block(s) — epoch 15`) |
| η₁₆ = `dbea010ac40cb13b7fc3f1dc64ba01dae811f5800c570067a43d462d343fb3af` | `📅 epoch 16 leadership inputs` @ liveSlot 1409309 — **network-accepted** (bean landed blocks all epoch 16) |
| η₁₇ (bean, forged with) = `f3615e0ddf568a93bbda1f4327af07350855c8d87271a940803f6740baedd859` | `📅 epoch 17 leadership inputs` @ liveSlot 1468854 — the emitter reads the SAME `FromGenesisEpochNonce` instance the producer forges with (`FullNodeMain` 2165/2257/2316) |
| η₁₇ (canonical, refolded) = `484323453b75d8e38596ae7044ef7b2e345d87181c37da55053f7b5bd11bb592` | offline `etaRefold` harness: the production fold over a copy of the node's settled ChainDb (58286 blocks, tip slot 1421667) + **1812 hash-contiguity-verified headers streamed via ChainSync from the operator-trusted seed** `leios-node.play.dev.cardano.org:3001` (the volatile ~k window is not on disk), crossing the boundary at the canonical first-ep17 block (slot 1468836), stop-slot 1470000; harness validated by reproducing η₁₄, η₁₅ **and** η₁₆ byte-exactly against the node's own logged values |

Bean's η₁₇ `f3615e0d…` ≠ canonical η₁₇ `48432345…` — **proven divergence**. Every epoch-17 VRF
proof bean computed is invalid against the network's η₁₇ ⇒ each forge is rejected and a sibling is
built — the observed 100% boundary-exact wipeout, while bean stays self-consistent.

σ cross-check (ruled out): ep16 schedule = 1255 leader slots, ep17 = 1365, both ≈30 % of the 4320
expected active slots — stake unchanged (~1 M/pool, 18 of 20 pools seated). A σ drift flips
*marginal* elections; it cannot orphan 212/212 across 18 pools starting exactly at a boundary.

## Root cause (file:line, as-deployed bundle 0343bb7e2)

The from-genesis producer's η engine `FromGenesisEpochNonce` was **forward-only**:

- `rollbackTo` was a **no-op** (`node-app/.../FromGenesisEpochNonce.java`, old lines 147-151), and
- `applyBlock` **skipped any block at or before `lastFoldedSlot`** (the re-delivery idempotency
  guard, old line 108).

Its class doc argued this was safe because the η forged with is frozen ⌈4k/f⌉ before the boundary,
"far deeper than any reorg", and the still-evolving candidate "is never forged with nor published".
That premise is wrong: **the still-evolving candidate becomes the next epoch's η when it freezes.**
A reorg *inside the candidate window* (before the freeze slot) therefore corrupts the *next*
epoch's η two ways at once:

1. the **losing branch's already-folded VRF contributions are never unwound** (no-op rollback), and
2. the **winning branch's blocks at slots ≤ the losing tip are silently dropped** by the guard.

The multi-peer follow drives sinks through `ReorgCoordinator.reorg` (`ReorgCoordinator.java:112`
`sink.rollbackTo(ancestor)` → per-block `sink.applyBlock`), so every branch switch with
overlapping slot ranges misfolds. (Bean's own forged blocks are *not* folded at forge time — the
forge appends without a sink, `ReorgCoordinator.java:102-109` WP11 — they only enter the fold via
the heal when the network builds on them, i.e. when canonical; the corruption vector is the branch
switches, for which the 63 orphaned own forges in the window are both trigger and correlate.)

Meanwhile each peer's `PeerHeaderValidator` **is** rollback-correct (bounded undo-log,
`PeerHeaderValidator.java:349-377`) — which is exactly why validation kept accepting the canonical
chain while the producer diverged.

## Why epoch 17, not earlier

The **boot rebuild** (`FromGenesisEpochNonce.rebuild`, called at every start, `FullNodeMain:1096`)
refolds the *canonical* local chain, cleaning any accumulated misfolds. Timeline:

- η₁₆'s candidate window [1296000, 1347840) was fully covered by boot rebuilds + **catch-up
  refetch of settled canonical history** (the node's store tip froze at slot 1334300 ≈ Jul 16
  10:38Z; the 2026-07-17 07:25Z boot rebuilt from it and re-fetched the rest from the network) —
  no *live* reorgs inside the window ⇒ η₁₆ correct ⇒ epoch 16 landed.
- η₁₇'s candidate window is [1382400, 1434240). The same boot covered it only up to ≈ slot
  1409309; the remaining **[1409309, 1434240) was followed live with no further restart**, and in
  that stretch the log shows **14 `[reorg] rollback` events with ancestors inside the window**
  (incl. `depth=488 tip=1434248 anc=1433760` straddling the freeze slot itself) and **63
  forged-then-orphaned own blocks** (ledger). ⇒ η₁₇ corrupted at the 1434240 freeze; the boundary
  flip at 1468800 exposed it.

## Fix (branch `fix/leios-ep17-eta-divergence`)

- `c0e8bb51f` — RED regression
  `Regression_198_leios_ep17_eta_reorg_candidate_window` (reorg + overlapping-slot branch
  re-apply inside the candidate window ⇒ η must equal the winning chain's straight-line fold).
- `5c035da41` — the fix: `FromGenesisEpochNonce` now keeps a bounded undo-log (2k+16 steps; the
  `PeerHeaderValidator` pattern) via new `GenesisVrfReplay.State`/`state()`/`restore()`;
  `rollbackTo` restores the state at the ancestor and rewinds the idempotency cursor; a
  deeper-than-history rollback (only the LF-2 trusted-seed re-anchor) refolds the already-switched
  local chain. **Test-semantics change (owner-flagged):** `SyntheticLeiosEtaReorgFoldTest`'s
  `rollbackToIsAForwardOnlyNoOp` pinned the defective no-op and was rewritten to the
  rollback-correct contract.
- `d34075d58` — the `etaRefold` RCA harness
  (`gradle :node-ops-tools:etaRefold -PetaRefoldArgs="--immutable <dirCopy> --shelley-genesis <file>"`).
- Green: `:node-app:test` (full, incl. the M9.2/#131/#197 suites), `:consensus:test`.

## Epoch-18 exposure

η₁₈ = candidate frozen at slot **1520640** (2026-07-18 14:24Z) ⭒ lastEpochBlock. The unfixed
running node keeps misfolding on every in-window reorg (they run ~1/20 min), so its η₁₈ will
almost certainly be corrupt too — **without the fix the wipeout repeats every epoch**. A restart
*after* a window's freeze recovers that epoch (the boot rebuild refolds canonical history), but
the next epoch's window re-corrupts: restarts are a per-epoch stopgap, not a fix.

## Recovery (owner-executed)

1. Review + integrate `fix/leios-ep17-eta-divergence` (3 commits) to master (rebase + ff), build a
   bundle, rsync to darwin-2 (wait for full rsync), tag the deploy.
2. Restart **only** the leios producer (unique marker `--target …:164`). The boot rebuild then
   prints `✓ from-genesis: epoch nonce η rebuilt … epoch 17 η=<canonical>` — verify it equals the
   harness's refolded η₁₇ above.
3. Watch the ledger: forged rows should flip to `adopted` within the first few landed forges.
4. Stopgap only if the bundle cannot ship: restarting the *current* bundle also restores a
   canonical η₁₇ (bean lands again for the rest of ep17), but η₁₈ will re-corrupt from any
   in-window reorg after the restart and before 1520640 — and every later epoch likewise.

## Same-class exposure elsewhere (not fixed here)

`HeaderMonitor` (single-peer + snapshot path — preview/preprod producers) has the same
forward-only guard (`HeaderMonitor.java:290`) and no rollback; the single-peer relay follow
re-delivers sibling windows after a rollback the same way. Preview/preprod land blocks, so their
live η has evidently stayed correct so far (lower reorg exposure through a single relay; snapshot
reseeds at boot), but the defect class is present — follow-up issue recommended.
