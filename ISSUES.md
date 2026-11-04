# Issues

Problems seen on live nodes. Each entry records what was measured and what is still unknown.
Code-review findings belong in `DEFECTS.md`. Close an entry only after a fix and a measurement that
shows it gone.

## ISS-1: Producer restart replay runs 3.7x slower on an identical restart

Status: open. Seen on node-1 (the zw3rk mainnet producer), 2026-11-04. Deployed cardano-bean is
`1f90b9f19` (zw3rk nixops `be628e6`). The host has 12 vCPUs and 62 GiB RAM, the chain store is on
ZFS, and the JVM runs with `-Xmx24g`.

### What happened

The producer was restarted twice, an hour apart, by two NixOS switches (a nixpkgs bump, then a KES
rotation). Both boots took the same path:

- `fast-restart: reloaded 2160 volatile block(s) from disk`
- `ledger tracker active — fresh-folding the live UTxO from snapshot slot 192842902 (overlay resume would desync σ, #157)`
- `fast-restart (parallel): replaying the local settled chain [slot 192842902 → tip] ... (up to ~459,500 block(s) on disk) across 10 decode thread(s)`

The first boot also logged
`#157 checkpoint at slot 202148812 NOT honoured (η checkpoint 202148837 != checkpoint settled slot 202148812) — falling back to fresh-fold-from-snapshot`.
The second boot logged no `#157 checkpoint` line, and it took the fresh fold too.

The replay is the same work both times: the same snapshot, almost the same block count, and the same
progress slots. The second run was much slower:

| Blocks replayed | Run 1 (PID 2831885) | Run 2 (PID 2844185) | Ratio |
|---|---|---|---|
| 20,224 | 26 s | 2 m 36 s | 6.0x |
| 100,096 | 1 m 38 s | 13 m 51 s | 8.5x |
| 200,192 | 3 m 13 s | 31 m 16 s | 9.7x |
| 300,032 | 6 m 31 s | 59 m 18 s | 9.1x |
| 400,128 | 22 m 15 s | 1 h 53 m 15 s | 5.1x |
| 440,064 | 31 m 30 s | 2 h 14 m 57 s | 4.3x |
| Boot to tip (< 60 s behind) | 41 m 55 s | 2 h 35 m 31 s | 3.7x |

Times count from the `replaying the local settled chain` line (run 1 02:21:53Z, run 2 03:21:45Z).
The last row counts from the first log line of the process (02:19:57Z and 03:19:44Z). Even run 1
slows down as the replay goes on: the first 300k blocks took 6.5 minutes, the next 140k took 25.

While the replay runs, the producer does not forge. Run 2 kept it from forging for 2.6 hours.

### Measured during run 2 (04:14Z, at about 280k blocks)

- **CPU:** one thread does the work. The JVM main thread (`.java-wrapped`) ran at about 98% CPU
  and had used 3,189 s of CPU. Just after the node reached the tip it had used 8,604 s. No
  decode-pool thread (`ForkJoinPool-1-*`) had used more than about 50 s, and `block-producer` had
  used about 79 s.
- **GC:** the three G1 concurrent threads had used about 474 s each. `heap_used` was 8.9–9.2 GiB of
  10.9 GiB committed.
- **IO and memory:** `zpool iostat tank` showed 0 reads in 5 s. `/proc/pressure/io`, `memory` and
  `cpu` were all at 0.00. Load average was 1.6.

So the replay was CPU-bound on the JVM main thread, which is likely the one running the
`ParallelSettledReplay` batch loop (not checked with a thread dump). The parallel decode was not the
limit.

### Not known

- Why run 2 was 4–10 times slower than run 1 for the same blocks. Nothing has been measured that
  separates the runs. One known difference: run 1 started after a process that had run for 13
  days; run 2 started an hour after run 1 ended.
- Which part of the apply step (UTxO, governance, σ tracker) takes the main thread's time.
- Why run 2 logged no `#157 checkpoint` line.

### Next steps

1. Run the next producer restart with `-Dcardano.bean.sync.timers=true`
   (`node-app/src/main/java/com/zw3rk/bean/node/sync/SyncTimers.java`). It reports the replay's
   decode and per-phase apply split. node-1 does not set it today.
2. Restart twice in a row with the timers on, and compare the per-phase split of the two runs.
3. Separately: every restart re-folds ~460k blocks from the Mithril snapshot at slot 192842902
   (2026-07-18), and that count grows by about one block every 20 s. This is the restart cost that
   `lode/plan/157-ledger-checkpoint-resume.md` set out to remove, and the first boot shows the
   checkpoint being refused. See also `lode/research/consensus/fast-restart-rca.md`.

Code: `node-app/src/main/java/com/zw3rk/bean/node/ParallelSettledReplay.java` (the batch loop,
`applyBatch`), called from `SnapshotBoot.java:109`.
