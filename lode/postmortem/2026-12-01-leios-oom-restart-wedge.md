---
type: Postmortem
title: "Postmortem: Leios producer OOM, then a restart wedge that refused the network's branch (2026-12-01)"
---

# Postmortem: Leios producer OOM, then a restart wedge that refused the network's branch

- **Date:** 2026-12-01 (OOM ~13:13Z; recovered 23:07Z)
- **Severity:** high for the Leios testnet (magic-164). Our 20 pools produced no blocks, votes or EBs for ~10 h.
- **Status:** Fixed in `7c444e15d` (on master); verified on the live producer. Five follow-ups open (see Action items).
- **Components:** `node-app` boot path (`SnapshotBoot`, `SettledSinkReplay`, `ParallelSettledReplay`, `FinishStage`, `DeepReanchorRederive`); the block producer's forge gate; `LeiosEbReuseSet` / per-EB maps (allocation churn).
- **Host:** darwin-2, Leios JVM, magic-164. The preview and preprod JVMs on the same box were not affected.

## Summary

The Leios producer ran out of heap at ~13:13Z. The supervisor restarted it. During that boot the producer forged a block on the stale settled tip *before* the boot replay ran. That forge moved the live UTxO sink past the replay window. The replay then skipped every window block on its slot idempotency guard and recorded no ancestor checkpoints. The ledger gate could not judge any peer branch, because the state at their common ancestor was not retained. It refused them all (`REFUSING adoption`), and the node stayed frozen while peers moved ahead.

A planned deploy restart at 13:52Z hit the same wedge and forged four more private blocks. The owner stopped Leios at 20:38Z. Fix `7c444e15d` landed at ~21:05Z. The restart on it finished its replay at 23:02Z, rolled back to the ancestor, adopted the network's branch, and reached tip +0 at 23:07Z.

The OOM was only the trigger. The wedge is the defect.

## Impact

- Leios offline ~13:13Z to 23:07Z (~10 h). No blocks, votes or EBs from our 20 pools in that window. The JVM was up and wedged from 13:34Z to 20:38Z, then off until 21:08Z, then booting until 23:02Z.
- Eight private-fork blocks (171901–171908) were forged on the stale tip and orphaned at 23:02:47Z.
- No consensus integrity breach. The ledger gate refused every branch it could not validate. That refusal was correct behaviour; the wedge was the cost of an unrecoverable local state.
- preview and preprod were not touched (at tip +0 on `598ce66f1` throughout).

## Timeline (UTC, 2026-12-01)

- 06:31 JVM 44398 starts on bundle `87900e062` (`-Xmx6g`, `notify.diag=true`). The previous bundle `c38e89443` ran for days without `notify.diag`.
- 13:11:03 / 13:12:44 Deep reconcile. `[reconcile-timer] phases total=42523.6 … rollbackTo=21337.7 … apply=21184.2 (blocks=1 perBlockPrune=2059.4)`, then `total=33194.9 … rollbackTo=26788.5 … apply=6404.6 (blocks=1 perBlockPrune=2154.7)`. The reconcile re-folds slots 3849016→3849117. GC takes ~30 s of each ~35 s window (worker report).
- 13:13:02 Last periodic `perf` line of the old JVM: `heap=6127MiB slot=3849117`.
- 13:13:22 Last forge-gate line of the old JVM: tip block 172008 is behind a validated peer chain at block 172012, so it skips the slot.
- ~13:13 `java.lang.OutOfMemoryError: Java heap space` (`DEPLOY.md`; heap dump `java_pid44398.hprof`, 2.49 GB). The exact time of the error is not in the 12:50–13:50Z excerpt; it falls between 13:13:22 and 13:13:58.
- 13:13:58 Supervisor 44154 relaunches the same `87900e062` bundle as PID 83821.
- 13:14:07 `↻ fast-restart: volatile-fragment sidecar does not anchor onto the settled or verified bootstrap parent (stale/swapped store) — discarding it; the last-k window will be re-followed from the network`. The settled tip is slot 3846409 (our block 171900).
- 13:15:21 `reopened durable UTxO overlay (checkpoint slot 3846392) lags the chain store (tip slot 3846409)`. CertState rebuild starts (`171901 block(s)`).
- 13:34:10 `✓ from-genesis: CertState rebuilt from 171901 local block(s) in 1129.2 s`.
- 13:34:16.407 `🛡 partition forge-veto: mode=monitor …` is armed.
- 13:34:16.535 `[forge-veto monitor] leader slot 3850456: tip 4047 slots behind wall-clock (lag=4047 threshold=180 p_no_block=7.038e-91 peer_tip_ahead=false) — would FORGE (forging anyway)`.
- 13:34:16.591 `forged block 171901 at slot 3850456 … hash a065a565…`. The tip was ~67 min stale. The replay had not started.
- 13:34:19.004 `fast-restart: replaying the local settled chain [slot 3846392 → tip] … (up to 171901 block(s) on disk)`.
- 13:34:19.010 `✓ fast-restart: advanced the live UTxO/σ by 3 local settled block(s) to slot 3850456`. The replay skipped the window.
- 13:34:23 First `⚠ multi-peer branch NOT ledger-validated (REFUSING adoption …): the ledger state at ancestor slot 3846409 is not retained`. 774 such lines in the 12:50–13:50Z excerpt.
- 13:35:19 / 13:35:49 `📶 sync: tip blk 171901 slot 3850456 … best peer blk 171964 (+63)`, then `blk 172028 (+127)`; `+0 blk/30s`, `held=22`, then `held=32`, `NOT ADVANCING`.
- 13:46:16 A planned `598ce66f1` Leios restart script aborts in its pre-check without changing anything (`DEPLOY.md`).
- 13:51–13:52:04 The operator swaps the supervisor script and TERMs 83821. JVM 87613 starts on `598ce66f1`.
- 14:18–14:24 JVM 87613 forges 171904–171907 during its boot replay. The replay finishes at 14:28:36. The node freezes at block 171908, slot 3853759, with the same ancestor (3846409).
- 14:34 The wedge repeat is recorded in `grok/TODO.md`. Tails at 16:59 and 18:26 show the same signature (best peer +120, held 19→32, `NOT ADVANCING`).
- 18:37 Worker RCA and fix `7c444e15d` done. Opus review: two passes, no blockers remain.
- ~20:37 Owner answer: "Stop Leios until fixed". Supervisor 87267 and JVM 87613 stopped 20:38. (The first kill hit a zsh word-split slip; the supervisor was stopped separately.)
- ~21:05 Gate green (24336 tests); fix pushed.
- 21:08 Supervisor script from `ops/leios-7c444e15d` installed; JVM 21199 starts on `7c444e15d` (`--forge-veto monitor`, `notify.diag=true`).
- 21:27:42 CertState rebuilt.
- 21:27–23:02 Boot replay from slot 552458 (the whole chain), ~20k blocks per ~14 min, with ~450 EB closure fetches/min. 0 forges during boot.
- 23:02:31 `✓ fast-restart: advanced the live UTxO/σ by 146491 local settled block(s) to slot 3853759`.
- 23:02:47 `[reorg] rollback depth=7350 (tip slot 3853759 → ancestor slot 3846409), +21 new block(s)`.
- 23:02:48 `[multipeer] adopted run via … → tip block 171921 at slot 3846790 (run #1)`. Further runs follow; tip block 172092 at run #4.
- 23:07 At tip +0, block 173462 (`grok/TODO.md`). Boot took 1 h 54 min.

## Root cause

Two faults combined.

1. **Boot forges before state restoration completes.** The producer started at 13:34:16Z, before the settled-chain replay. It forged on the settled tip (slot 3846409, wall-clock lag 4047 slots). Monitor-mode forge veto does not block: it logged `would FORGE (forging anyway)`. Nothing else stopped the forge. The same happened in the second boot, which forged four blocks during its replay.
2. **The replay assumed the sink was at the resume point.** `SettledSinkReplay` / `ParallelSettledReplay` skip a block whose slot is at or below the sink's slot (the slot idempotency guard). The forged block had already advanced the sink to slot 3850456. The replay saw the whole window as already applied, skipped it, and recorded no ancestor checkpoints. With no retained state at ancestor slot 3846409, the gate held every peer fork forever. The forge gate would not extend a chain that was behind the network. The tip never moved.

The chain was restated, not continued: block 172008 at slot 3849117 before the crash, block 171901 at slot 3850456 after. The block number went down because the settled prefix (171900 = 172008 − k, k = 108) was followed by our own late forge.

## The OOM

The OOM was allocation churn in a deep reconcile. It was not a retained leak. Numbers from the heap dump `java_pid44398.hprof` (worker report `leiosoom-REPORT.md`):

- 45,712,135 objects. Only 4,035,832 of 53,527,418 graph nodes (7.5 %) are reachable from roots; ~92 % are garbage.
- 40,468,548 dead `ConcurrentHashMap$Node` objects (1.29 GB). Only ~315 live `ConcurrentHashMap` instances. The dead nodes are dropped per-EB and per-offer maps (~1,660 nodes/s over 6.7 h) the collector never caught up with.
- Live set is small: `LedgerStateTracker` retains 55.2 MB in total (ledger state, ChainDb, mempool, EbTxStore).
- The reconcile timers above show the VM spent ~30 s of each ~35 s window in GC and still lost. A deep reconcile re-fold allocated faster than G1 could reclaim an old generation packed with garbage.

`notify.diag` is exonerated, so keep the flag on:

- `majSilent=0` in every `notify-pipe` line of the 12:50–13:50Z excerpt, so the majority-silent alarm and its `dumpThreads` path never ran.
- Its direct footprint is bounded and tiny (12 `Link` counter objects, one first-notification string per link). No `notify`, `PipelineStats` or vote-buffer class appears among the retained dominators (< ~1 MB).
- The missing 5+ GB is unreachable churn. A diagnostics flag cannot produce that.

The garbage cannot be attributed to a single allocator (the maps are dead). The churn verdict rests on dump composition and the GC timers, not on one smoking structure.

## The fix: `7c444e15d`

Commit message: `fix(leiosoom): repair jumped-ahead sink before the boot replay window`. Eight files, 957 insertions.

- `repairJumpedSink` (serial and parallel replay, in `SettledSinkReplay`): roll a jumped-ahead sink, or a same-slot sink with a different hash, back to the resume point. The window then re-folds with its diffs and checkpoints. Validation is never skipped.
- `SnapshotBoot` holds the adoption ordering lock across the whole rebuild (serial, parallel, from-genesis), so a live forge cannot interleave a second jump. The forge's `adoptLocal` stalls until the boot replay ends.
- Fail closed: a repaired walk that ends below its pre-repair point halts with `NodeFatal` instead of serving a silently wrong ledger. Unrepaired walks keep the graceful stop-and-resume.

Tests (red before the fix, green after):

- `Regression_restart_wedge_ancestor_handle` 4/4. A tip fork is judged VALID; a same-slot sibling repairs; a fork below the checkpoint stays `STATE_UNAVAILABLE` and is refused; a forward extension is VALID. Two fail on unfixed code.
- `Regression_boot_replay_lock_and_shortfall` 5/5. The lock is held during repair and walk and then released; no lock without a coordinator; a repaired shortfall halts through a recording `NodeFatal` halter (serial and parallel); an unrepaired stop stays graceful.
- Existing suites stayed green, among them `ReplayMonitorGapTest` (extended), `ParallelSettledReplayTest`, `GenesisOverlayResumeTest`, `OverlayResumePolicyTest`, `AdoptStuckWatchdogTest`, `ChainDbReorgExecutorTest`. Full gate green at 24336 tests.
- Opus review, two passes. Pass 1 found one blocker (forge race, now the lock) and fail-open and fixture issues. Pass 2: no blockers; the E21 lock order is sound.

Verified live on JVM 21199: 0 boot forges, the rollback to the ancestor at 23:02:47Z, adoption of the network branch, tip +0 at 23:07Z.

No hot-path change: the repair and lock run only at boot. No Temurin/GraalVM measurement was taken.

## What went well

- The ledger gate failed closed. No invalid or unjudged branch was adopted, and no state was corrupted.
- The worker produced a heap analysis and a fix with regression tests the same day.
- The owner's "stop Leios until fixed" avoided forging more private blocks (none after 14:29Z; fork depth stayed 8 blocks, below k = 108).

## What went badly

- The first restart's outcome was not read before the planned deploy restart. At 13:48Z the JVM was already off tip. The 13:52Z restart repeated the wedge and added four orphaned blocks.
- The wedge stayed up ~7 h (13:34–20:38Z) while the unwedging decision waited on the owner.
- The first kill command hit the zsh word-split slip (unquoted variable); the supervisor had to be stopped separately. Verify kills with `ps`.

## Action items

Open (each needs an owner and a check):

1. **Boot-time forge.** Find out why a leader slot was forged at 13:34:16Z with the tip 4047 slots behind wall-clock. The monitor-mode veto logged `would FORGE (forging anyway)`. Decide whether the stale-tip backstop should refuse or defer a forge until the boot replay has finished.
2. **Sidecar anchor.** Find out why the volatile-fragment sidecar did not anchor after the crash (`stale/swapped store`), which forced the last-k window to be re-followed.
3. **Replay length.** Find out why the `7c444e15d` boot replayed from slot 552458 (the whole chain, 1 h 54 min) instead of the last-k window. The earlier `598ce66f1` boot replayed 20k blocks in ~1.5 min; the fixed boot ran 20k blocks in ~14 min with ~450 EB closure fetches/min. Check whether the repair walk or the EB fetches cause it.
4. **Map churn.** Locate the per-EB and per-offer map churn (dead `ConcurrentHashMap$Node`). A deep reconcile can OOM again at `-Xmx6g`. Until fixed, watch heap and `[reconcile-timer] gc=` instead of removing `notify.diag`.
5. **Veto mode.** `--forge-veto monitor` does not protect boot. Decide whether boot needs its own non-monitor gate.
6. Clean-boot check of the repair path on the next darwin-2 restart (no wedge expected, the repair log line should appear only when a jump is detected).

Done: fix `7c444e15d`; regression tests; live verification; Leios restarted on the fixed bundle.

## Lessons

- A restart path must not forge before the node is at the tip and its replay is complete. A veto that only logs gives no protection in that window.
- A replay that skips work on an idempotency guard must check the guard's assumption (the sink is at the resume point) and repair or fail, not skip silently.
- Before a planned restart, read the outcome of the previous restart. This deploy repeated an unknown wedge.
- Verify a kill with `ps`; do not trust the command's exit.

## Evidence

- Worker RCA: `bean-agent-work/claude/wave-1122/muse/leiosoom-REPORT.md` (heap dump numbers, review verdicts).
- Log excerpt 12:50–13:50Z: `wave-1122/deploy-d2/all3-598ce66f1/leios-oom-wedge/node-1250-1350.log.gz`.
- Deploy records: `wave-1122/deploy-d2/all3-598ce66f1/DEPLOY.md`, `wave-1122/deploy-d2/leios-7c444e15d/watch-21199.log`.
- Ops log: `bean-agent-work/grok/TODO.md`, entries 2026-12-01 13:13Z–23:55Z.
- Recovery lines 23:02–23:03Z: live `node.log` on darwin-2.
