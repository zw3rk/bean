---
type: Research
title: "Peer-scaling sweep — does adding BlockFetch peers raise from-genesis download speed?"
---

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

## Validation-only baseline — the compute ceiling (idle box)

To separate compute from network, replayed the full Mithril-verified mainnet
immutable (8811 chunks, 214 GB) with **no network** on the idle box
(`intelligence`, 8c/62 GB; latest binary — sharded fold + ed25519-dalek batch +
the #30 index sidecar). `genesisReplay`, 44 GB heap.

**Result: full genesis→tip validation in 1383 s (~23 min)** — 88,773 tx/s,
121.8 M txs (2.40 M Byron + 119.41 M segwit), 11.14 M live UTxO at tip, **0
violations** (deposit/witness/conservation) across every era. That is
214 GB / 1383 s ≈ **155 MB/s of validated chain** on 8 cores — *faster* than the
~40 min reference, and above the ~100 MB/s link.

### The two numbers together

| path | throughput | bound by |
|------|-----------|----------|
| validation only (disk → validate, no network) | **~155 MB/s** (23 min full) | nothing yet — scales with cores |
| network from-genesis (the sweep) | bursts ~100 MB/s, **~25 % duty ⇒ ~25–40 MB/s sustained** | intermittency (per-relaunch rescan + header pacing) |

Compute is **not** the bottleneck — it runs at ~1.5× the link. The from-genesis
*network* sync is held back purely by intermittency, exactly the levers #30 (no
rescan on resume) and the turbo path (no header-stream pacing) target. Closing
that gap lets the network sync approach the ~100 MB/s link, and the compute
baseline shows validation keeps up beyond that.
