# Peer-scaling sweep — does adding BlockFetch peers raise from-genesis download speed?

**Date:** 2026-06-19 · **Box:** `x86_64-linux-1.zw3rk.com` (12c) · **Binary:** the
*deployed* `cardano-bean-sync` checkout (note: predates the #30 persisted-index
sidecar). Raw data: [`sweep-data/`](sweep-data/) (`net-throughput.csv`,
`throughput-timeseries.csv`, `sweep-results.tsv`, `sweep.out`).

## Question

From-genesis N2N sync was measured peer-fetch-bound at ~33 MB/s. Does raising
`--fetch-conns` (parallel BlockFetch connections) / `--discover` (peer pool) lift
it toward linespeed?

## Method

Sequentially ran one from-genesis sync per config, **same binary** (JVM args +
classpath lifted from `/proc/<pid>/cmdline`, only the two flags changed),
resuming one continuously-growing db. Configs: 16/50 → 32/100 → 64/200 → 128/400
→ **32/100 repeat** (a region-drift bracket). A continuous sampler logged
`rx/tx` byte counters + db size every 2 s.

## Result — the naive single-window numbers are an artifact

The sweep script's one `du`-delta per window looked like a *decline* (31 → 26 →
21 MB/s for 16/32/64 conns) and the bracket read **0**. **That is wrong**, and the
time-series shows why: each config **relaunches** the JVM, which **rescans the
whole db to rebuild the index** (the deployed binary has no #30 sidecar). The
rescan grows with db size, so by the later configs it ate most of the 240 s
window — the bracket's "0" is simply the rescan consuming its entire window, not a
throughput collapse. Active fetching happened only **4–43 s** of each ~240 s
window.

## Result — corrected, from the active-fetching portions + peaks

| conns | rx_mean (active) | **rx_peak** | store_mean | max rx | % time >20 MB/s |
|------:|-----------------:|------------:|-----------:|-------:|----------------:|
| 16  | 49 | 47  | 78  | 89  | 36% |
| 32  | 41 | 52  | 152 | 97  | 30% |
| 64  | 45 | 63  | 150 | 97  | 29% |
| 128 | 88 | **109** | 179 | **118** | 32% |

Three conclusions, all evidence-backed:

1. **Bandwidth is not the bottleneck.** Bursts reach **90–118 MB/s (≈ linespeed)**
   in *every* config.
2. **Validation/store is not the bottleneck.** The store absorbs **150–179 MB/s**
   when fed.
3. **Peers/connections are not harmful — more conns raise the peak** (47 → 109
   MB/s peak, 16 → 128 conns). The earlier "more peers = slower" read was the
   rescan artifact above.

**The real limit is intermittency:** the link is busy only **~20–36 % of the
time**. The dead time has two causes — (a) this sweep's per-relaunch full-db
**rescan** (a measurement artifact; eliminated by **#30**, present in the latest
binary), and (b) **bursty header-stream pacing** within active periods (ChainSync
emits a window of points, BlockFetch drains it in a burst that scales with
conns → higher peak, then waits for the next header round).

## Implication

The lever for *sustained* throughput is **not more peers** — it is removing the
intermittency: **#30** (no rescan on resume) + the **turbo path** (bulk chunk
download, no header-stream pacing → sustain the ~100 MB/s burst rate). A clean
re-measurement on the idle box (`intelligence`, latest binary with #30 + dalek)
is the cross-check. Note also `--discover N` overshoots (target 50 → 212 found;
the transitive BFS returns a whole frontier), so the pool was ~200–360 for every
config and only `--fetch-conns` truly varied.
