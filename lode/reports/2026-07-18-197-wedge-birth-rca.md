---
type: Report
title: "#197 all-peers ChainSync wedge — birth mechanism RCA (carrier capture by Mempool.awaitChange monitor waits)"
date: 2026-07-18
---

# #197 all-peers ChainSync wedge — birth mechanism RCA

**Verdict: the wedge is a virtual-thread scheduler capture.** All 8 ForkJoinPool carriers get
pinned by `tx-diffuse` virtual threads stuck *mounted* in a timed `Object.wait` inside
`Mempool.awaitChange` (the TxSubmission2 diffusion poll), so no other virtual thread in the
process — including every peer's `mux-ingress` socket reader — can be scheduled. All 20 peers'
`cs.i` stop together because the single shared scheduler stops, not because 20 connections fail.
Recovery requires the platform-thread watchdog reconnect (platform threads are unaffected), which
matches the observed "recovers only via reconnect".

Fixed on `fix/197-wedge-birth` by moving the mempool change-signal off the monitor onto a
`ReentrantLock`/`Condition` (LockSupport park). Regression:
`ledger-conway/src/test/java/com/zw3rk/bean/ledger/conway/regression/Regression_197_awaitchange_carrier_pinning.java`.

## Evidence (captured in the act, darwin-2 preprod producer, 2026-07-18)

Three independent wedge events in ~26 minutes (matches the known ~3.6/h rate), each with the same
signature:

| artifact | time (UTC) | signature |
|---|---|---|
| `/tmp/freeze_dumps.txt` (plain `Thread.print`, 2 dumps 20 s apart) | 12:12:01 + 12:12:21 | 7 carriers `Carrying virtual thread`, mounted stacks all at `Mempool.awaitChange(Mempool.java:1728)` |
| `/tmp/freeze_dumps2.txt` (plain, 2 dumps) | ~12:19 | 8 carriers, same stacks (`- locked <…> (a …Mempool)` + `Object.wait`) |
| `/tmp/vdump_1_a.json` + `/tmp/vdump_1_b.json` (JSON `Thread.dump_to_file`, 20 s apart, freeze age 95 s) | 12:38:03 + 12:38:23 | full picture below |

JSON dump facts (274 threads; **identical** across both dumps — a stable capture, not a transient):

- **All 8 `ForkJoinPool-1-worker-*` carriers** are mounted (`"carrier"` field) by 8 `tx-diffuse`
  virtual threads, each `TIMED_WAITING` in
  `Object.wait0 → Object.wait(Object.java:382) → Mempool.awaitChange(Mempool.java:1728) →
  MempoolTxProvider.awaitChange(:165) → TxSubmission2Client.announce(:225) → run(:158) →
  N2nDuplex.lambda$start$1(:90)`. The carriers themselves are `TIMED_WAITING` with top frame
  `Continuation.run` — i.e. blocked *inside* the mounted continuation (the pinned-wait fallback).
  Same 8 tids on the same 8 carriers in both dumps.
- **30 `mux-ingress` virtual threads are `RUNNABLE` but unmounted** (ready queue, starved), frozen
  continuations parked at `VirtualThread.parkNanos → … → StreamBearer.readFully(StreamBearer.java:46)`
  — the demux readers for every peer. Bytes sit in socket buffers; nobody can run to read them.
- All consume threads (`peer-*` ×20 at `MultiPeerFollower` pipelinedReceive, `serve-chainsync`/
  `serve-blockfetch`/`serve-keepalive`/`serve-txsub` ×21 each) are `WAITING` in
  `MuxChannel.receive(MuxChannel.java:235)` — normal parks that can never be signalled because
  `mux-ingress` never runs. This is the previously-RCA'd "all consume threads parked in
  `MuxChannel.receive`" symptom — downstream of the capture, not the cause.
- 13 more `tx-diffuse` waiters sit in the *same* `Object.wait` **unmounted** (12 `TIMED_WAITING` +
  1 `RUNNABLE`-starved) — proof that the same call site usually unmounts fine and the pinning is
  environmental, not unconditional.
- All platform machinery is healthy: `VirtualThread-unblocker`, `Read-Poller`, `Write-Poller`
  normal; **zero** blocked platform threads (why the earlier plain `Thread.print` looked clean:
  post-JEP-491 unmounted vthreads are invisible there).

## The birth mechanism

1. **Steady state:** on a quiet mempool each of the ~21 peer links holds a blocking
   `RequestTxIds` reply open, re-checking every 200 ms
   (`TxSubmission2Client.announce`, `MEMPOOL_RECHECK = 200 ms`,
   `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2Client.java:51,225`).
   Each cycle ends in `Mempool.awaitChange` → `synchronized` + `wait(≤200 ms)` on the **one global
   Mempool monitor** — ~105 timed monitor-waits per second, permanently.
2. **The JDK primitive:** for a virtual thread, `Object.wait` unmounts only if the JEP 491
   preempt-freeze succeeds (`ObjectMonitor::wait` → `Continuation::try_preempt`; jdk25u
   `objectMonitor.cpp` ~line 1769). On failure it falls back to blocking the **carrier** inside the
   VM (`_ParkEvent->park(millis)`) — with **no ForkJoinPool compensation** (unlike
   `VirtualThread.parkNanos`'s pinned fallback, this park is invisible to the scheduler). JEP 444/491
   explicitly do not compensate for pinning.
3. **Capture:** when preempt-freeze fails for ≥8 of the ~21 waiters in the same window, all 8
   carriers are pinned. The freeze is self-sustaining: a pinned waiter wakes *on its carrier*,
   re-loops (`isOpen → changeVersion → entriesFrom → awaitChange`) and re-waits without ever
   passing an unmount point, so the carrier is never handed back. Every runnable virtual thread
   (mux readers first) starves; ChainSync freezes on all peers within the capture window (~0.5 s).
4. **Recovery:** only platform threads still run (`main` in `MultiPeerFollower.follow`), so the
   watchdog reconnect tears down the links → `tx-diffuse` loops exit → carriers free → node thaws.
   Hence "recovers only via reconnect", and the stable ~3.6/h across bundles (the code shape has
   been constant; the trigger is environmental).

### What remains UNVERIFIED

- **Why `Continuation::try_preempt` fails persistently for those 8 threads** (while 13 siblings
  unmount) is not observable from thread dumps. The JDK's own fallback comment names OOM-during
  -freeze ("the previous preempt attempt failed due to OOM", `objectMonitor.cpp` ~1959); other
  candidates: `freeze_pinned_cs` (continuation critical section), transient `state != RUNNING`.
  **How to verify:** a JFR recording on the producer — `jdk.VirtualThreadPinned` events record the
  op ("Object.wait") and the freeze-failure reason — or `-Xlog:continuations+preempt=trace`.
  Not run: darwin-2 was read-only for this RCA.
- The exact sustain dynamics (whether pinning re-fails on every 200 ms retry or carriers trickle)
  — same instrumentation would answer it.
- The fix removes the hazard **class** regardless of the trigger: `Condition.awaitNanos` parks via
  LockSupport, the designed virtual-thread yield point — the same production dumps show every
  LockSupport-based park in the process (mux queues, socket reads, sleeps; thousands/s) unmounting
  cleanly while only the `Object.wait` preempt path pinned. Worst case a pinned *park* is bounded
  and JFR-visible, and never enters the VM's uncompensated monitor-wait fallback.

## The fix

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java`:

- `changeVersion` → `volatile`; `changeVersion()` is a lock-free capture read.
- New `bumpChangeVersion()` (version++ + `Condition.signalAll` under a dedicated `changeLock`)
  replaces the three `changeVersion++; notifyAll()` sites. Lock order monitor → `changeLock`,
  never reversed.
- `awaitChange` re-implemented on `changeLock`/`Condition.awaitNanos`; **not** `synchronized`; it
  never touches the Mempool monitor. Interrupt semantics preserved (flag restored, prompt return).

No-missed-wakeup contract unchanged: version is bumped and signalled under `changeLock`; waiters
re-check the volatile version under the same lock before parking.

## Same-class hazards (follow-up, not in this fix)

Monitor-waits on paths that run on many virtual threads — same disease, different faces:

- `storage/.../ChainDb.java` `awaitTipChange`/`awaitSettle` (`wait()` at :286/:378/:511) — the
  `serve-chainsync` population (21 threads on the producer; 1 was waiting there in the capture).
- `node-app/.../relay/RelayTxForwarder.java` (:117/:166) — the relay JVM's TxProvider (same
  announce loop shape as Mempool; candidate contributor to relay-side stalls).
- `node-app/.../relay/RelayBlockPushFeed.java`, `node-app/.../relay/WindowedChainReader.java` —
  relay serving paths.
- `node-app/.../leios/LeiosFollow.java` (`lock.wait(200)` at :162) — the leios follow poll.
- `node-app/.../sync/FromGenesisSync.java`, `TurboChunkSync.java` (`lock.wait(1000)`).

Recommendation: migrate these to the same Condition pattern (or a small shared change-signal
utility), highest-population first.

### Sweep outcome (2026-07-19, branch `fix/197-same-class-sweep`)

A whole-tree grep + per-site caller trace resolved every flagged site (and one the list missed).
Each conversion follows the proven Mempool pattern (volatile state + dedicated
`ReentrantLock`/`Condition` + `awaitNanos`; wake/timeout/interrupt semantics preserved) and is
pinned by a `Regression_197_*_carrier_pinning` test asserting no `Object.wait` frame on the parked
vthread:

| site | vthread-reachable? | outcome |
|---|---|---|
| `ChainDb.awaitTipChange` | yes (serve-chainsync) | already converted pre-sweep (PERF-15 tip condition) |
| `ChainDb.awaitBacklogRoom` (addBlock valve) | yes (follow/adoption vthreads) | **converted** — parks off-monitor on `settleLock`/`settleProgressed`, version-paired |
| `ChainDb.awaitSettleQuiescent` (#183 deep re-anchor fence) | yes (ReorgCoordinator on follow vthreads) | **converted** — settler pause taken under the monitor first, wait off-monitor |
| `ChainDb.awaitSettled` | public API (test barrier today) | **converted** — off-monitor `Thread.sleep(1)` re-poll, same cadence |
| `ChainDb.settleLoop` wait | no — dedicated `chaindb-settler` PLATFORM thread | skipped (documented in code) |
| `RelayTxForwarder.awaitChange` | yes (upstream tx-diffuse vthread, exact Mempool shape) | **converted** |
| `RelayBlockPushFeed.awaitNext` | yes (relay push-client vthreads) | **converted** |
| `WindowedChainReader.awaitTipChange` | yes (every downstream serve-chainsync vthread — highest population in the fan-out JVM) | **converted** (PERF-15-style tip condition) |
| `LeiosFollow.OfferQueue.takeFreshest` | yes (`leios-fetch` vthread, 200 ms poll) | **converted** |
| `FromGenesisSync` store-stage `lock.wait(1000)` | no — `FromGenesisSyncMain` main / `fg-sync-writer` platform thread; vthread workers only `notifyAll` | skipped, platform-only constraint documented at the wait site |
| `TurboChunkSync` `lock.wait(1000)` | no — `TurboChunkSyncMain` main (platform) | skipped, documented |
| `InMemoryBlockStore.awaitBlockByHeight` (bean-index; **not on the original list**) | yes (one vthread per Ogmios WS firehose connection) | **converted** |

After the sweep, `grep -rn 'wait(' */src/main` shows the only remaining `Object.wait` sites are the
three platform-thread-only ones above. Suites green: `:storage:check`, `:ledger-conway:check`,
`:network-protocols:check`, `:node-app:check` (bean-index's `ConcurrentReadBenchmark` scaling
assert fails on the darwin dev box both with and without the sweep — pre-existing environmental,
unrelated).

## Expected effect

The wedge froze the producer 16–25 % of wall time (~3.6/h × minutes-long until watchdog reconnect)
— the dominant preprod landing-rate lever. Removing the birth mechanism should reclaim that
directly; verify post-deploy via the freeze detector (no `adopted run via` stalls ≥90 s) and the
landing-rate CSVs.

## Provenance

- Dumps + armer scripts archived from darwin-2 `/tmp` (read-only) during this RCA:
  `vdump_1_a.json`, `vdump_1_b.json`, `freeze4_index.txt`, `freeze_dumps.txt`, `freeze_dumps2.txt`,
  `freeze_catch*.sh`, `tipstats.txt`. Deployed bundle `cardano-bean-b3ed99e8c` (JDK 25.0.3+9-LTS,
  `-Xmx3g`, default LM_LIGHTWEIGHT, no JVMTI agent); line numbers above cite commit `b3ed99e8c`.
- JDK sources cited: openjdk/jdk25u `src/hotspot/share/runtime/objectMonitor.cpp`
  (`ObjectMonitor::wait` virtual-thread path + pinned fallback), `continuation.cpp`
  (`Continuation::try_preempt`), `continuationFreezeThaw.cpp` (`freeze_internal`, failure results),
  `java.base/java/lang/VirtualThread.java` (`parkOnCarrierThread`), `Object.java:382`.
