---
type: Research
title: "Forge-on-fork orphans + deep reorgs — the fetch-under-selectionMonitor stall (#125)"
---

# Forge-on-fork orphans + deep reorgs — the fetch-under-lock stall (#125)

**Status:** root-caused + proven (2026-06-22). Fix staged (#127, bound the reorg fetch budget).
Supersedes the "mayForge gate / low stake" framing in memory `forge-on-fork-root-cause` and is the
same root cause as the #124 forge-loop leaps.

## Symptom

On the live Preview producer, forged blocks **intermittently orphan** — classified `height_battle`
(a different block wins bean's height). Same epoch, back to back: BEAN8 4408398 **orphan**, JAVA2
4408424 **orphan**, JAVA2 4408617 **land**, BEAN8 4408684 **land**. Alongside the orphans, the node
log shows **deep chain reorgs** — depths of 18, 28, 35, **79** slots — where a healthy node reorgs
1–2 blocks. And the #124 forge-loop leap detector fires constantly (740→1060+ WARNs, 1–81 slots).

## Proof — the reorg depth *equals the stall duration*, capped at the mux timeout

The decisive evidence: every `[reorg]` depth equals its slot span, and **every one is ≤ the 60 s
outbound mux read timeout** (`OUTBOUND_READ_TIMEOUT_MILLIS = 60_000`, `MultiPeerFollower.java`):

```
[reorg] rollback depth=18 (tip slot 115490168 → ancestor slot 115490150), +1 new block(s)   # 18s
[reorg] rollback depth=28 (tip slot 115485941 → ancestor slot 115485913), +1 new block(s)   # 28s
[reorg] rollback depth=35 (tip slot 115483133 → ancestor slot 115483098), +1 new block(s)   # 35s
[reorg] rollback depth=79 (tip slot 115484845 → ancestor slot 115484766), +1 new block(s)   # 79s
```

`depth == tip_slot − ancestor_slot` in every line, and all ≤ ~77 s. A reorg that is *exactly as
deep as the chain was frozen* is the signature of an adopted tip that stopped advancing for that
long, then snapped forward. The orphan that triggered this (BEAN8 4408398 @ slot **115490168**) has
a `depth=18` reorg **at its own tip slot** and `forge-diffusion`: `announce_ms` empty, **n_pulls=0**
— the block was never announced/served because it was born on a losing fork that was rolled back
immediately (the 0 pulls are a *consequence*, not a separate propagation bug).

A `jstack` of the live producer (pid 7789) showed **0 BLOCKED platform threads** and all 20
`block-producer` threads `TIMED_WAITING (sleeping)`. That is **not** a refutation: the selection
ticker is a *virtual* thread, and a virtual thread blocked on I/O **unmounts** from its carrier, so
it is invisible to a default `jstack`. The absence of a blocked platform thread is exactly what a
virtual-thread fetch stall looks like.

## Mechanism

`MultiPeerFollower.selectAndMaybeSwitch()` is the single cross-peer chain-switch decision and is
`synchronized (selectionMonitor)` so only one switch happens at a time. **The blocking network fetch
runs inside that lock:**

```
void selectAndMaybeSwitch() {
  synchronized (selectionMonitor) {
    … pick winner + fragment + session …
    ChainDbReorgExecutor executor = new ChainDbReorgExecutor(chainDb, coordinator, branchBuilderFor(session));
    ChainSelection.Outcome outcome = executor.execute(fragment.anchorHash(), fragment.headers());  // ← fetch in here
  }
}
```

`executor.execute` → `branchBuilder.build(suffix)` (`ChainDbReorgExecutor.java:99`) →
`session.fetchRange(...)` (`MultiPeerFollower.branchBuilderFor`, MPF:940) — a **blocking BlockFetch
read** bounded only by the **60 s mux read timeout**. So when the chosen peer is slow or dead, the
fetch hangs up to 60 s **while holding `selectionMonitor`**. For that whole window:

- No other `selectAndMaybeSwitch` pass can run (the 200 ms selection ticker #106 and every peer
  flush block on the monitor), so bean's **adopted tip freezes**.
- The network keeps advancing. Bean is now on a stale/fork tip.
- If a leader slot falls in the window, the producer forges on that stale tip → a **born-orphan**
  on the losing fork (height_battle, 0 pulls).
- The forge loop's per-slot `mayForge`/tick also stalls against the frozen chain state → the #124
  **leaps**.
- When the fetch finally returns (or times out at 60 s), the ticker adopts the now-much-newer chain
  in one step → a **reorg exactly as deep as the stall lasted**.

This is why it is **intermittent**: it only bites when (a) a peer fetch hangs *and* (b) a leader
slot lands in the freeze. Most forges land; the unlucky ones orphan.

### Relation to #101 / #104

#101 added an adopt-before-forge that masked the orphan but stalled the forge thread (missed slots,
the JAVA8 case). #104 moved adoption to the continuous selection ticker (#106) off the forge path —
correct — but the ticker itself **inherits the same fetch-under-lock stall**, so the orphans (and
now leaps) persist. The real defect was never the `mayForge` gate; it is the blocking fetch holding
the selection lock.

## Fix

The lock exists to serialize the *chain mutation* (`coordinator.reorg`), **not** the network fetch.
Two levels:

1. **Bound the reorg fetch (this cycle, #127).** Run `session.fetchRange` with a hard time budget
   (`REORG_FETCH_BUDGET_MILLIS`, ~4 s ≪ 60 s); on timeout return empty → `CANNOT_FETCH` → no switch
   this tick, retry next. `selectionMonitor` is then held ≤ the budget, so the freeze window — and
   thus reorg depth and the orphan probability — shrinks ~15×. Low risk (no lock-structure change;
   a healthy fetch completes in < 1 s). The abandoned read finishes on its own virtual thread and is
   discarded.
2. **Lift the fetch entirely out of the lock (follow-up).** Plan under the lock, fetch the bodies
   *outside* it, then re-validate + apply under the lock. Eliminates the freeze completely but needs
   careful re-validation (the chain may change during the fetch) — a heavier, concurrency-sensitive
   change deferred to its own cycle.

## Cross-refs
- memory `forge-on-fork-root-cause` (now: the fetch-under-lock stall is the real cause)
- [forge-missed-slots.md](forge-missed-slots.md) (#104/#124 leaps — same root)
- Key code: `MultiPeerFollower.selectAndMaybeSwitch` / `branchBuilderFor` / `OUTBOUND_READ_TIMEOUT_MILLIS`,
  `ChainDbReorgExecutor.execute`, `ForgeService.slotsLeaped`.
