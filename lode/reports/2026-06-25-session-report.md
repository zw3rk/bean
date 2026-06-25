---
type: Report
title: "Session report — 2026-06-25"
---

# Session report — 2026-06-25

Worktree `swift-soaring-phoenix` (branch `worktree-swift-soaring-phoenix`); all work **integrated to
`master` @ `f05b99a9`** by rebase + fast-forward (linear, no merge commit). Three arcs.

## 1. Sentry fly OOM — resolved + proven in prod
The fly sentry sensors (256 MB Firecracker microVMs ≈ 207 MiB usable; kernel kill at java-rss ~150)
were OOMing. Root-caused + fixed across three layers (master, deployed):
- **`-Xmx64m` + free-ratios** (committed-but-empty SerialGC heap was the climb; `MaxRAMPercentage`
  is silently ignored on a VM this small).
- **jemalloc preload** — returns the glibc native `[heap]` (~30 MiB, malloc-retained) to the OS.
- **`MemoryGovernor`** (new, `sentry-agent`) — dynamic connection scaling: sheds the per-network active
  peer target 10→floor 3 across RSS watermarks (shed 62%/floor 70%, restore <56%; down-fast/up-slow),
  restoring when RSS recovers. Floor never 0 (discovery pool kept wide, seeds are permanent roots).
  Made `PeerSelectionLoop.targets` volatile + `PeerSelectionOutbound.setActiveTarget`. **Proven live:**
  ams spiked 141 MiB → shed 8→4/net → restored to 10 at 105; no OOM since; RSS bounded ~127–131.
- Also redeployed the `block_body_size` end-to-end capture (master had it; the fleet redeploy completed
  it — fresh blocks show real sizes).
Memory: `sentry-fly-microvm-oom`.

## 2. Mempool capture — diagnosed (inbound-dependent)
"How well do we capture the mempool?" — tx-submission2 is **directional (the dialer pushes its
mempool)**, so capture needs **inbound** peers dialing the sentry. Per-net: **preview** healthy
(`in=1–6`), **mainnet** a trickle (`in=1–2`; the sentry is 1-of-3 A-records in `relays.zw3rkpool.com`),
**preprod `in=0` everywhere** — root cause: its relay `x.zw3rkpool.com:3002` is a **single host, not a
round-robin including the sentry anycast** (a relay-DNS gap, not a bug). Fix = add the sentry anycast to
the preprod relay path on :3002. Memory: `sentry-mempool-capture-inbound`.

## 3. CNT + DEX analytics — built, tested, integrated (the /goal)
"Can we get CNT/DEX info — which tokens, trades, volume, price — from what we capture?" → **yes**;
Cardano's eUTxO makes it a **decode** problem (price IS the pool reserve ratio; intent IS the order
datum — no event logs), so it's a per-DEX datum/registry layer over data we already fold. Planned
(`lode/plan/bean-cnt-dex-analytics.md`), decided (**ADR-0028**), researched
(`lode/research/dex/{minswap,differential-harness}.md`), then a 21-task `/goal` delivered it all (TDD,
crosscheck + commit per task):
- **P0** token entity+metadata (CIP-25/26/68 + `Cip26Cache`), leaderboard (`QueryIndex.mintedAssets`).
- **P1** `DexRegistry`/`DexDef` (Minswap v1/v2), pool decoder, rollback-aware `DexPoolTracker`, `DexApi`.
- **P2** `Swaps` (net-delta), `DexTradeTracker` (volume; a rollback bug found+fixed+regressed), `Ohlc`.
- **P3** ClickHouse `dex_*`/`cnt_*` schema, `DexCntEnricher` (block→rows), cf-worker `/v1/dex/*`+`/v1/cnt/*`,
  observatory panels.
- **P4** `PendingOrderDetector` + `PendingOrders` (mempool overlay logic).
- **P5/XC** `Arbitrage`, golden-vector harness, ADR.
**Verification:** full `:bean-index:test` green; cf-worker `node --test` 24/24.

## Integration note
A concurrent session (observatory-enrichment) advanced master, touching the same 4 cf-worker/observatory
files. The rebase auto-merged `panels.ts`/`worker.ts`/`panels.test.ts` (additive) and I hand-resolved
`index.html` by **union** (kept their tx-detail/script-registry/mempool work + added my DEX/CNT panels +
`loadDex`; dropped pools/sensors panels they had retired). Re-verified post-rebase, then ff'd.

See the hand-off: `2026-06-25-cnt-dex-handoff.md`.
