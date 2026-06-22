---
type: Research
title: "RCA — from-genesis sync tail-wedge (collectUnit blocks at the tip)"
---

# RCA — from-genesis sync tail-wedge

- **Status:** **RESOLVED** (2026-06-22). Root-caused (code + differential evidence + live
  thread-dump) and **fixed** — see *Resolution* below.
- **Subject:** the WIP `FromGenesisSync` (turbo-p2p adaptive sync) wedges at the chain **tail** on an
  **unbounded** (to-tip) sync, on **both** Preview and mainnet — bulk completes fast, then the last
  unit never lands and it never prints `[from-genesis] done:`. Measured timing in
  [from-genesis-sync-timing.md](from-genesis-sync-timing.md).
- **Scope:** line numbers are the uncommitted WIP `node-app/.../sync/FromGenesisSync.java` (the
  `AdaptivePeerPool`/`AdaptivePeerSelector`/`PeerScoreboard` branch) + `network-protocols/.../chainsync/ChainSyncClient.java` (on master, unchanged).

## Symptom

At the tip: `[sync-mon] 0 blk/s … inFlight=N/N` frozen, load → ~0, repeated `mux … Socket closed`,
and the WIP's own `[WEDGE]` dump shows the converged dead state:

```
[WEDGE] nextSeq=4404 inAssigned=false inReady=false inHedged=false
        | assigned=0 ready=0 unitQueue=0 hedged=0 | … totalUnits=-1
        | RCA producedSeq=4404 gap(prod-next)=0 storedBlocks=4404000
```

i.e. **everything before `nextSeq` is stored** (`storedBlocks = nextSeq·unitSize`), the final unit
`nextSeq` is in **no** collection (assigned/ready/unitQueue/hedged all empty), and **`totalUnits=-1`**.

## Root cause — `collectUnit` does not stop draining at the tip

`FromGenesisSync` is a producer→consumer pipeline: a single **header** thread streams ordered points
into units and offers them; **fetch workers** BlockFetch the bodies; a **consumer** stores units
in-order by `nextSeq`. The header builds each unit with `collectUnit` (FromGenesisSync.java:884):

```java
for (; sent < depth; sent++) cs.sendRequestNext();      // prime `depth` pipelined RequestNext
while (received < sent) {
  ChainSyncMessage m = cs.receiveNext();                // BLOCKING channel.receive
  received++;
  if (m instanceof RollForward rf) { pts.add(...); /* top up to keep ~depth in flight */ }
  else { tip = true; }                                  // AwaitReply / RollBackward — but no break!
}
return pts;
```

`ChainSyncClient.receiveNext()` (ChainSyncClient.java:98) is a **blocking** `channel.receive` that
returns the message **verbatim** — including `MsgAwaitReply`, which is an *intermediate* reply ("the
request reached the tip; its final Roll\* follows on the next receive"; see its Javadoc at :92-96).

At the true tip the header has ~`depth` `RequestNext`s pipelined. The peer answers the available
blocks with `RollForward`, then returns `MsgAwaitReply` once caught up. `collectUnit`'s `else` branch
sets `tip=true` **but neither breaks nor stops the drain** — so `while (received < sent)` keeps
calling `receiveNext()` for the remaining outstanding pipelined requests. In chain-sync `MustReply`
state the peer sends nothing more until it has a **new block** to push, so **`receiveNext()` blocks**.
The `sync-header` thread parks inside `collectUnit` (holding one `inFlight` permit) and **never
returns the partial final unit**.

### Why that wedges the whole sync

1. The header is parked in `collectUnit`, so the producer loop (192-266) never exits → its `finally`
   (271-277) that sets **`totalUnits[0] = seq` (274)** never runs → `totalUnits` stays `-1`.
2. The consumer's wait loop (467-509) has exactly one clean-completion exit:
   `totalUnits >= 0 && nextSeq >= totalUnits`. With `totalUnits = -1` forever and the final unit
   `nextSeq` never produced/deposited, it waits indefinitely (`lock.wait(1000)`), so it stops
   releasing `inFlight` permits (523) — the converged wedge the `[WEDGE]` dump captured.
3. The consumer's straggler-hedge re-issue (479-481) can't help: it re-issues only if
   `assigned.get(nextSeq) != null`, but `nextSeq` was never produced, so it is not in `assigned`.

So the wedge is a **producer stall**, not a lost/dropped unit: the head-of-line unit is the one the
header is blocked trying to build.

## Why bounded runs DON'T wedge (the differential proof)

A `--max N` run exits the producer loop via the guard `seq * unitSize < maxBlocks` (192) **before**
ever reaching the tip-await, so the `finally` runs and `totalUnits` is set → clean completion. This is
borne out: a bounded 6,000,000-block mainnet run printed
`[from-genesis] done: stored=6000000 … storeTip=6000000` and `BOUNDED EXIT`. The bug is reachable
only when the header actually hits the peer's tip — i.e. unbounded/to-tip syncs.

## Why both networks

It is a tip-only **control-flow** bug in `collectUnit` (pipelined chain-sync drain), independent of
peer set or chain — so Preview (4 IOG relays) and mainnet (180-peer pinned list) wedge identically.
The frequent `Socket closed` at the tail is a *symptom amplifier* (a dropped header peer makes the
blocked `receiveNext()` never return at all), not the cause.

## Resolution (applied)

`collectUnit`'s drain loop now **breaks at the tip**: on the first non-RollForward reply
(`MsgAwaitReply`/`RollBackward`) it returns the points gathered so far instead of looping
`while (received < sent)` to drain the orphaned pipelined requests the peer won't answer. The
partial/empty unit then signals the tip to the producer, which breaks (`pts.isEmpty()` /
`pts.size() < unitSize`) → its `finally` sets `totalUnits` → the consumer's `totalUnits >= 0`
exit fires → clean completion. The orphaned pipelined requests are harmless: the header offers a
short/empty unit, the producer breaks, and the mux is **closed on exit**, so their (never-arriving)
replies are never read — no channel reuse, no reset needed.

To make the tip-drain control flow unit-testable (`ChainSyncClient` is `final`), it was extracted
into a `public static collectUnit(ChainSyncSource, n, pipeline, toPoint)` over a minimal
`ChainSyncSource` seam (matching the `fetchedAllBlocks`/`acceptDeposit` testing pattern); the
production caller is a one-line adapter.

- **Fix:** `FromGenesisSync.collectUnit` — break the drain at the tip (commit `6b33af90`).
- **Tests (red→green, rule 9):** `Regression_from_genesis_tail_wedge` (commit `ae7747a9`, red →
  `6b33af90`, green) — a scripted `ChainSyncSource` that throws if read past the tip (models the
  never-answered `MustReply`): `tipAwaitReplyReturnsPartialWithoutDrainingOrphans` (the core
  regression), `emptyUnitWhenTipImmediately`, `rollBackwardAlsoStopsTheDrain` (the three that fail
  pre-fix), and `fullUnitWhenNoTipNeverOverReads` (positive: full unit, no over-read).
- **End-to-end (verified, both networks):** unbounded from-genesis syncs built from the fix complete
  cleanly at the tip (no wedge) — the completion the unbounded runs never reached before:
  - **Preview:** `[from-genesis] done: stored=4405861 in 478.9s … chainLinkViol=0 witnessViol=0` →
    `OK`, exit 0. (4.4M `stored` = all-eras block height; bean-index folds the ~2.06M Conway-only
    subset — consistent.)
  - **Mainnet:** `[from-genesis] done: stored=13581128 in 3492.3s … chainLinkViol=0 witnessViol=0`
    → `OK`, exit 0 — reaching the same tip (~13.58M blocks) where the unbounded mainnet run
    previously wedged for ~13 h with no `done:`. Run from the patched in-progress sync tree, so it
    also confirms the fix in that tree's context.

(An alternative header-stall watchdog setting `totalUnits = producedSeq` on no-progress would also
break the deadlock, but the correct fix is in `collectUnit`'s tip handling, as applied.)

## Evidence

- Code: `FromGenesisSync.collectUnit` :884-908 (drain `while (received < sent)`, `else` sets `tip`
  without break) + `ChainSyncClient.receiveNext` :98-100 (blocking) + Javadoc :92-96 (`AwaitReply`
  intermediate, "drains at the tip") + producer `finally` :271-277 + consumer exit :467-512.
- `[WEDGE]` dump: `producedSeq == nextSeq`, gap 0, all collections empty, `totalUnits = -1`.
- Differential: bounded `--max 6000000` mainnet run → clean `done:` / `BOUNDED EXIT` (turbo.log);
  unbounded Preview & mainnet → tail-wedge.
- **Live virtual-thread dump (the definitive "where").** `sync-header` is a virtual thread
  (`Thread.ofVirtual()`, :187), so a standard `jstack`/`Thread.print` omits it when it is unmounted
  on a blocking receive — it only shows the **consumer** parked at `FromGenesisSync.run:506`
  (`lock.wait`). A Loom dump (`jcmd <pid> Thread.dump_to_file`) on the live reproduction caught it
  exactly as predicted:

  ```
  #102 "sync-header" virtual WAITING
      at java.lang.VirtualThread.park(VirtualThread.java:742)
      - parking to wait for java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject
      at com.zw3rk.bean.network.mux.MuxChannel.receive(MuxChannel.java:150)
      at com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient.receiveNext(ChainSyncClient.java:99)
      at com.zw3rk.bean.node.sync.FromGenesisSync.collectUnit(FromGenesisSync.java:894)
      at com.zw3rk.bean.node.sync.FromGenesisSync.lambda$run$0(FromGenesisSync.java:198)
      at java.lang.VirtualThread.run(VirtualThread.java:460)
  ```

  i.e. the header is parked in `collectUnit`'s drain `receiveNext()` (:894) → `channel.receive`
  (:99) → `MuxChannel.receive` (:150), blocked on a condition awaiting the next SDU the peer won't
  send. (Captured during a transient mid-sync stall — the parked frame is identical to the terminal
  wedge; only whether a block ever arrives to unblock it differs.) The consumer was concurrently
  parked at `FromGenesisSync.run:506` (`lock.wait`). Together: producer blocked in `collectUnit`,
  consumer waiting on the unit it will never produce.
