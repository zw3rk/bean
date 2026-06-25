---
type: Postmortem
title: "Postmortem: a node restart silently dropped post-snapshot UTxOs from `query utxo`"
---

# Postmortem: a node restart silently dropped post-snapshot UTxOs from `query utxo`

- **Date:** 2026-06-12
- **Severity:** High (user-facing data *appeared* lost; funds were never at risk)
- **Status:** Mitigated (clean re-sync restored the view); fix + safeguards landed (see Action items)
- **Components:** `node-app` (`NodeFollower`, `FullNodeMain`, `SnapshotUtxo` overlay), surfaced through `bean-wallet`

## Summary

After restarting the full node a few times with `make node` **without wiping** the
chaindb, the node's `query utxo` (N2C `GetUTxOByAddress`) returned only the user's
**pre-snapshot** UTxOs (4 of ~30). Every UTxO created **after** the snapshot point
but **before** the chaindb's resume point vanished from the node's view. The
bean-wallet faithfully displayed what the node returned, so it showed only 4 UTxOs,
a balance "stuck in the past", and the rest as untagged "unknown / to you" cards —
which read as lost transactions.

No funds were lost. The UTxOs were unspent on-chain the whole time (verified
independently via Koios) and present in the wallet's local history index (21 txs /
42 known values). It was a **node view bug**, not a wallet regression and not chain
loss.

## Impact

- The wallet showed 4 of ~30 current UTxOs and an understated balance.
- Coin-control / send attempts were rejected `input not found in UTxO` (the mempool
  validates against the same incomplete overlay).
- High user anxiety ("were they lost from the Preview network?").
- Hours of diagnosis, prolonged by repeated node/wallet restarts.

## Background: how `query utxo` is served

The node answers `query utxo` from two layers (`SnapshotUtxo`):

1. a **base snapshot** — a frozen Mithril UTxO table at a fixed chain point
   (this incident: slot **114,475,124**);
2. a **live overlay** — post-snapshot `created`/`spent` diffs, applied block-by-block
   as the node follows the chain, so post-snapshot activity shows up.

A UTxO created after the snapshot lives only in the overlay. The user's ~25 self-send
UTxOs (block **4369987**, slot ~114,502,xxx) were all post-snapshot → overlay-only.

## Root cause

`NodeFollower.follow` resumes the chain-follow from the **chaindb tip**, and only
falls back to the snapshot/overlay point when the chaindb is empty:

```java
Point start = chainDb.tip()
    .map(b -> Point.at(b.slotNo(), b.hash()))
    .orElse(fallbackStart != null ? fallbackStart : Point.ORIGIN);
```

The follow loop applies each rolled-forward block to **both** the chaindb (block
storage) **and** the overlay (UTxO state). These two are assumed to advance in
lock-step — but on restart their resume points can **diverge**:

- The overlay (`SnapshotUtxo`) reloads its on-disk checkpoint. If the checkpoint was
  built on a **different snapshot base** (this session re-fetched the snapshot with
  `make snapshot`), it is **discarded** and the overlay resets to the snapshot base.
- The chaindb, however, still has its volatile fragment from the previous run, so its
  **tip is well past the snapshot base** (~slot 114,503,007 here).
- `FullNodeMain`'s resume-alignment only runs when the overlay has *advanced past
  base*; with the overlay sitting **at** base it is skipped, and the follow starts
  from the chaindb tip.

Net effect: the follow starts at the chaindb tip (~114,503,007) while the overlay is
at base (114,475,124). The blocks **between** the two — including block 4369987 — are
**never applied to the overlay**. Their outputs are absent from `created`, so
`GetUTxOByAddress` returns only base-snapshot UTxOs. The overlay has a permanent gap
until a clean rebuild.

The trigger was operational: restarting `make node` **without** `rm -rf
node-app/db/preview`, especially after re-fetching the snapshot (which invalidates the
saved overlay checkpoint but not the chaindb).

## Detection & diagnosis

1. Cross-checked the "missing" UTxOs against **Koios** (independent Preview index):
   all unspent on-chain → ruled out loss.
2. Loaded the wallet's history index directly: 21 txs / 42 known, intact → ruled out
   wallet data loss.
3. Added instrumentation:
   - `ChainFollower`: logs the index path + preloaded tx/known counts (load was fine).
   - `SyncEngine`: logs `queried N addresses, node returned M UTxOs, matched M` — this
     showed `node returned 4` for 120 (and later 1200) queried addresses, isolating
     the fault to the **node**, not the wallet's address derivation.
4. Confirmed the wallet *recognised* the missing UTxOs as ours (`inKnown=true`) at
   addresses it queries → the node simply wasn't returning them → the node's UTxO view
   was incomplete.
5. Tied the missing UTxOs (block 4369987) to the resume window: the observed catch-up
   on the broken restarts began at ~114,503,007, *past* that block.

### Wrong turns (so we don't repeat them)

- First guessed it was a **stale wallet view** during catch-up — wrong; it was
  systematic.
- Then guessed the **BIP44 address gap of 20** was too small and widened it to 200.
  The query still returned 4 → the gap was never the cause (the user's funds sit on
  3 low-index addresses). Reverted.
- Spent too long reasoning instead of querying the node's actual state earlier.

## Resolution

Wiped the chaindb + overlay (`rm -rf node-app/db/preview`) and **cold-started from the
snapshot base**, so the follow began at slot 114,475,136 (≈ base) and re-applied
**every** block — including 4369987 — into a fresh, complete overlay. After catch-up,
`query utxo` returned all **30** UTxOs (`sync: ... node returned 30, matched 30`) and
the correct per-account balances; the wallet showed everything.

## Action items / safeguards

- [x] **Resume from the overlay's point, never ahead of it.** Done — `NodeFollower`
      now resumes from `resumeStart(chainDbTip, overlayPoint)`, the EARLIER (by slot)
      of the chain store's tip and the overlay's resume point, so the follow never
      starts ahead of the overlay. A behind overlay is caught up by re-following from
      its point: block application is idempotent on the overlay and `ChainDb.addBlock`
      rejects blocks the store already holds. The overlay (the UTxO state `query utxo`
      serves) is the authority for the resume point.
- [x] **Startup invariant warning:** done — when the overlay is behind the chain store
      at resume, the follow logs a loud stderr warning (and re-follows to catch up)
      rather than silently serving a partial view.
- [x] **Regression test:** done — `Regression_node_resume_overlay_gap` pins the
      contract (store ahead + overlay at base resumes from the overlay point; the
      aligned / empty-store / no-overlay / overlay-ahead edges hold).
- [ ] **Invalidate the chaindb when the snapshot base changes.** *(follow-up; not
      required for correctness now.)* A new `make snapshot` should force a
      chaindb/overlay rebuild rather than resuming a chaindb anchored to a different
      snapshot. With the resume fix the overlay (`query utxo`) is already correct in
      this case — but the chain store can be left with a stale, bypassed fragment that
      only self-heals once the follow passes its tip. Cleaning it up eagerly would
      avoid the one-off re-follow.

## Addendum (2026-06-25): the INVERSE divergence — overlay AHEAD of the chain store (#74/#75)

The 2026-06-12 fix handles the overlay *behind* the chain store. A live magic-164 node
hit the **mirror image**: the overlay's persisted point (slot 2341791) ran ~45k slots
*ahead* of the durable chain-store tip (slot 2296694) — the chain store's volatile (<k)
fragment above its durable tip was lost on a (clean exit) restart while the overlay
checkpoint had persisted further. `resumeStart` already returns the *earlier* point (the
chain store), so the follow correctly re-fetched the window `(2296694, 2341791]` — but
`SnapshotUtxoLsm.apply`'s idempotency guard (`point.slot() <= currentPoint -> skip`)
**silently skipped re-applying every block in that window**, because the overlay's
`currentPoint` was already at the ahead value. A real 10,000-ADA funding UTxO created in
the window was never (re-)added to the overlay and was permanently missing from
`query utxo`, though a stock cardano-node at the same tip showed it.

- [x] **Realign the overlay on resume (#74).** `SnapshotUtxoLsm.realignTo(resumePoint)`
      rewinds the overlay's applied point back to the resume point (drops the volatile
      layers above it; never advances forward) so the re-followed window is genuinely
      re-applied (LSM puts/tombstones are idempotent). `NodeFollower.follow` calls it on
      resume whenever the overlay point exceeds the chain-store tip. Regression:
      `Regression_overlay_resume_gap_skips_window` (red→green: the window UTxO is absent
      under the skip, present after realign + re-apply).
- [x] **Re-sync-needed detector (#75).** `UtxoOverlayHealth.check(overlaySlot,
      chainStoreSlot)` reports the no-gap invariant (overlay ≤ chain-store tip), flagging
      `AHEAD` (the violation) and `FAR_BEHIND`. Surfaced on the follow startup banner, in
      `FullNodeMain`'s startup check, and on demand via `make utxo-health DB_DIR=<dir>`
      (`UtxoHealthMain` — exits non-zero on a violation). The follower auto-heals the
      `AHEAD` case in place (realign + re-apply); no wipe/re-sync is required.

## Lessons

- The UTxO **overlay and the chaindb are two persisted views of the same chain
  position** — they must never resume from different points. Treat the UTxO state as
  the source of truth for resumption.
- A "follower" node's `query utxo` can be *silently* wrong (missing, not erroring).
  Cross-check against an independent index (Koios) early when data looks missing, and
  instrument the actual query result counts.
- `make node` resume must be safe; "wipe for a clean re-sync" is a workaround, not a
  guarantee. See [[node-writes-under-node-app-db]] and the related submit-vs-query
  divergence [[n2c-mempool-overlay-divergence]].
