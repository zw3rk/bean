---
type: Research
title: "Silently missed leader slots — the #101 adopt-before-forge regression (#104)"
---

# Silently missed leader slots — the #101 adopt-before-forge regression (#104)

**Status:** root-caused + fixed (#104). Sibling of [chain-selection.md](chain-selection.md) and the
fork-forging RCA (memory `forge-on-fork-root-cause`).

## The incident

On Preview, pool **JAVA8** was the predicted leader of slot **115454646** (epoch 1336). No block
came out: the slot is **empty on-chain**, there is **no `forge-metrics.csv` row** for it, and
**no `forged` / `not leading` line** in `node.log`. It vanished with zero signal.

Verified facts that frame the cause:

- **The slot was empty and uncontested.** Koios: slots 115454645–115454648 are all empty; the next
  block is 4407052 at 115454649, by a *different* pool. So nobody took JAVA8's slot — it was simply
  never forged.
- **The node was caught up.** `tip … behind wall-clock 18s, network 0` — `network 0` means level
  with the network; the 18 s is just the natural inter-block gap on Preview (f = 1/20). So this is
  **not** a stale-tip gate skip and **not** a slot battle.
- **Over-prediction is ruled out.** The leadership `.ics` is produced by `LeadershipScheduleEmitter`
  (`node-app/.../LeadershipScheduleEmitter.java`), which computes leadership with
  `BlockForge.evaluateVrf` + `BlockForge.isLeader` using the **same η** (`nonces.forEpoch(cur)`),
  the **same σ** (`tracker.poolDistributionForEpoch` — its own comment: *"identical to the
  producer's sigmaForEpoch"*), the **same f**, and the **same VRF keys** as the live forge
  (`ForgeLoop.forgeSlot`). It predicts *exactly* what the live VRF decides — it cannot over-predict.
  **JAVA8 genuinely was a leader at 115454646.** The miss is real.

## Root cause — two parts that compound

### Trigger: the #101 adopt-before-forge runs a blocking fetch on the forge thread

The fork-choice fix (#101, commit `5dff9153`) added `adoptBestBeforeForge.run()` →
`MultiPeerFollower.adoptBestNow()` → `selectAndMaybeSwitch()` **unconditionally, on every slot, on
the forge thread, inside `mayForge`, before `produce()`** (`ProducerWiring.java`).

`selectAndMaybeSwitch()` is `synchronized(selectionMonitor)` and, when it switches chains, does a
**synchronous BlockFetch (network round-trip) while holding the lock**
(`MultiPeerFollower.java`, `ChainDbReorgExecutor.execute` → `session.fetchRange`). With **20 pools**
each running their own forge thread, plus every peer-flush thread, all contending on that one
monitor every slot, a forge thread can block **>1 s** in `mayForge`.

### Latent: the frozen-clock + consume-on-tick loop leaps over the stalled slot

`ProducerService` snapshots wall-clock **once** at the top of each iteration into a *frozen* clock,
runs `mayForge` (the stall happens here), then `produce(clock)` against that stale clock.
`ForgeService.tick` (`node-app/.../forge/ForgeService.java`) consumes one slot per tick and *only
ever advances*:

```
long slot = slotClock.currentSlot(wallClock);
if (slot <= lastSlot) return empty();   // already handled
lastSlot = slot;                         // ← jumps forward; the gap is never evaluated
```

So a multi-second `mayForge` stall lets wall-clock cross one or more boundaries; the next tick sets
`lastSlot` to the now-current slot and the **intervening slots — possibly a leader slot — are never
evaluated**. For JAVA8: the loop handled the block before (≈115454645), stalled, and resumed at
115454649, **leaping 115454646** with no VRF check and no log.

`#101 is the trigger; the frozen-clock/`lastSlot`-leap is the latent bug.** Net, #101 traded
"occasionally forge on a fork (orphan)" for "occasionally stall and silently miss a slot" — still a
big win (landing 47 % → ~87 %, a miss is a lost block not a bad one), but a real regression.

## The fix (#104)

1. **Adoption off the forge critical path** — `MultiPeerFollower.startSelectionTicker` runs
   `selectAndMaybeSwitch()` on a dedicated thread every `SELECTION_TICK_MILLIS` (200 ms), so the
   adopted tip tracks the best validated chain *continuously* (closing the 1–2 block flush lag #100
   forced #101 to paper over). The BlockFetch + reorg happen **there**, never on a forge thread.
2. **`mayForge` is now a pure in-memory check** — it reads `chainDb.tip()` + `bestCandidateBlockNo`
   (from `registry.candidateTips`) and the `ForgeSyncGate.onBestValidatedChain` height comparison;
   no `adoptBestNow`, no lock-held fetch. So the forge thread can never be stalled past a boundary
   by a chain switch. (`adoptBestNow()` is removed; the `adoptBestBeforeForge` Runnable param is
   dropped from `ProducerWiring.startBlockProducer`.)
3. **Leaps are no longer silent** — `ForgeService.slotsLeaped` counts slots the loop jumped past and
   `tick` logs a `⚠ forge loop leaped …` WARN + exposes `skippedSlots()`. A future miss is
   observable, not invisible. (Regression: `Regression_104_forge_loop_leaped_leader_slot`.)

A leaped slot **cannot be recovered** (its wall-clock has passed); the fix is to *prevent* the leap
(parts 1–2) and *surface* any residual (part 3).

## Cross-refs
- memory `forge-on-fork-root-cause` (the #100/#101 fork-forging RCA this regressed from)
- [chain-selection.md](chain-selection.md), [header-and-forge.md](header-and-forge.md)
- Key code: `ProducerService.java` (frozen clock + mayForge-before-produce), `ProducerWiring.java`
  (the gate), `MultiPeerFollower.java` (`startSelectionTicker`, `selectAndMaybeSwitch`,
  `bestCandidateBlockNo`), `ForgeService.java` (`slotsLeaped`/`skippedSlots`), `ForgeLoop.java`
  (`forgeSlot`), `LeadershipScheduleEmitter.java` (the schedule == live-forge proof).
