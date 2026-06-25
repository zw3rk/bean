---
type: Plan
title: "bean-sentry — deploy-agent handoff (remaining operator steps, 2026-06-25)"
---

# bean-sentry — deploy-agent handoff

Single executable list of what's **already live** vs what the **deploy agent must still do**, after the
2026-06-24/25 session (fly OOM fix, mainnet peer discovery, config-drift, Koios retirement, self-healing
anchor archive). Code + docs are on `master`; the items below need on-box / infra access (👤). Companion
detail: [bean-sentry-deploy.md](bean-sentry-deploy.md) · runbook
[bean-sentry-indexer-box.md](../runbooks/bean-sentry-indexer-box.md).

## Already done (do NOT redo)

- **fly edge fleet (`bean-sentry-preview`, 12 regions):** deployed + verified this session —
  - microVM OOM fixed (`-Xmx64m` + `MinHeapFreeRatio=5`/`MaxHeapFreeRatio=20`; `MemoryWatch` MemTotal
    fallback + 65 % RSS trip). RSS 150 → ~100–129, no OOM.
  - mainnet peer discovery fixed (`expandSeeds` → all A/AAAA records; v6 egress confirmed). All 12 at
    `mainnet 10/10`.
  These shipped via `make sentry-fly-deploy` (4 deploys); **no further fly deploy is required** for them.
- **bean-index self-healing anchor archive** (reconcile + outage-proof subscriber) and **`pool-dim.mjs`
  anchor-only** — merged to `master`; they take effect when the idx instances run the new build with the
  flags below.

## Remaining — deploy agent (👤)

### A. idx box (Box B) — enable the authoritative anchor archive (retires Koios) — ✅ DONE 2026-06-25

> **Deployed + verified end-to-end.** All 3 idx indexers run the anchor archive over a **private
> Hetzner vSwitch** (VLAN 4000; ClickHouse reachable at `10.0.40.1:8123`, writer `sentry_anchor` via
> agenix secret) — off the public net, free internal LAN. `sentry.metadata_anchor` seeded 646 preview
> / 433 preprod / 2875 mainnet pool anchors. Box A's `sentry-pool-dim` service was **cut over from
> inline-Koios to a local anchor-only join** (`metadata_source=onchain_anchor`, `koios=0` by
> construction; CH 24.3 needs `LIMIT 1 BY`, not `argMax`, in the join). `/v1/pools` tickers now
> populate on **all 3 networks incl. preview** (Koios never served preview). Gotcha logged: a
> ClickHouse `listen_host` override REPLACES the implicit localhost default — list 127.0.0.1/::1
> explicitly. The original plan text follows.

This is the real remaining work. In `zw3rk/infra`'s bean-index module, add to **all three** instances
(preview / preprod / mainnet — currently likely only preview, if any):

```
--anchor-archive-clickhouse=http://box-a.vswitch:8123   # Box A ClickHouse over the private vSwitch
--anchor-archive-db=sentry --anchor-archive-user=<writer> --anchor-archive-password=<secret>
--anchor-blob-dir=/srv/bean-index/<net>/anchor-blobs    # swap for R2 in prod
--anchor-reconcile-interval-sec=3600                    # hourly full re-push (self-heal; 0 disables)
```

Each instance needs its per-network **snapshot dir** (`state` file) so pre-snapshot pools backfill from
PState (the seed step logs `seeded N pool metadata anchors from snapshot`).

**Verify (on Box A ClickHouse):**
```sql
SELECT network, count() FROM sentry.metadata_anchor
WHERE anchor_kind='pool' AND hash_verified='OK' GROUP BY network;   -- ≈ registered-pool counts per net
```
Then run the ticker refresh and confirm it's self-contained:
```
ROPASS=<sentry_ro> node config/sentry-clickhouse/pool-dim.mjs > pool_dim.jsonl   # stderr should show koios=0
clickhouse-client --query "INSERT INTO sentry.pool_dim FORMAT JSONEachRow" < pool_dim.jsonl
```
Success = `/v1/pools` tickers populate and `koios=0` (no external dependency). `USE_KOIOS=1` is a manual
emergency override only — do not rely on it. **Rollback:** drop the flags; the archive simply stops (the
existing rows remain).

### B. fly edge — config-drift cleanup (low urgency, optional)

`SENTRY_COLLECTOR_URL` is now declared in `fly.toml [env]` (commit `c1394eb5`) but is **not yet on the
live machines** (they still read it from a fly *secret*; events flow fine). To make `[env]` the single
source of truth:
1. `make sentry-fly-deploy` (any time — pushes the `[env]` value; no behaviour change), then
2. `fly secrets unset SENTRY_COLLECTOR_URL -a bean-sentry-preview` (removes the redundant shadowing secret).

Order matters: deploy first so `[env]` is the live backstop **before** unsetting the secret. The
`SENTRY_COLLECTOR_TOKEN` secret stays.

## Also outstanding (not a deploy step — code bug)

- **`/v1/chain` → 502 timeout** — **FIXED** on the observatory branch (2026-06-25). Root cause was not
  the spine query but `chainForksSql`: it selected the large `block_hashes` arrays while sorting all of
  a network's `fork_branch` rows (mainnet ~61k) by a non-key column → ~18 s → the 8 s client timeout.
  The fix drops `block_hashes` from the chain's fork query (the fork-tree panel keeps the per-block
  detail) → ~1 s; all three networks load fast. Lands when that branch integrates to `master`.

## Acceptance

- idx: all three bean-index instances run with `--anchor-archive-clickhouse`; `metadata_anchor` pool
  coverage ≈ registered counts on all 3 networks; `pool-dim.mjs` reports `koios=0`; `/v1/pools` tickers
  populated; a ClickHouse blip does not stall indexing (the reconcile re-converges).
- fly: `[env]`-sourced `SENTRY_COLLECTOR_URL`, redundant secret removed; events still reach ClickHouse.
