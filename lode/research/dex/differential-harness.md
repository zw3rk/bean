---
type: Research
title: "DEX decoder — golden vectors & differential oracle"
---

# DEX decoder — golden vectors & differential oracle

How we verify the DEX pool/trade decoders ([../../plan/bean-cnt-dex-analytics.md](../../plan/bean-cnt-dex-analytics.md) §7,
[../../decisions/0028-dex-cnt-analytics-architecture.md](../../decisions/0028-dex-cnt-analytics-architecture.md)).

## Golden vectors (offline, always run)
`DexGoldenVectorsTest` is the extensible table: each vector is a pool UTxO (value + coin + inline
datum) with its expected decode, run through the live `DexRegistry`. The seed rows are
**schema-derived** (built to the documented Minswap layouts in [minswap.md](minswap.md)); they exercise
V1 (constant-fee, ADA pair) and V2 (fee-from-datum) end-to-end. **Append real on-chain captures as
new rows** — that is the gold standard (rule 3, port real vectors).

### Capturing a real pool vector
1. Pick a live Minswap pool (e.g. via the Minswap UI / Cardanoscan), note its UTxO `txhash#ix`.
2. Resolve that UTxO from a node bean follows — `cardano-cli query utxo --tx-in <ref> --out-file`,
   or bean's own `query utxo` / Kupo surface — to get the value (assets + coin) and the inline datum.
3. Add a `Vector` row: the `MultiAsset` value (policy/name → qty), the coin, the inline-datum bytes,
   and the **expected** decode (pool id, reserveA/B, fee) cross-checked against the Minswap API or
   TapTools for that pool. Adversarial rows too: old-version datum, non-pool UTxO at a pool address,
   partial/expired batches.

## Differential vs an external oracle (gated; operator runs live)
A live cross-check compares bean's decoded **price/reserves/volume** against an external oracle —
the **Minswap API**, **TapTools**, or **DexHunter** for a sample of pools/windows, and on-chain
**Charli3/Orcfax** price datums. This needs network + (sometimes) API keys, so it is **opt-in** and
operator-run, not part of the default suite (the same pattern as `make pluc-diff`/`onchain-diff`):

- Reserves/price: bean's `DexApi /dex/pool/{id}` vs the oracle's pool reserves (exact) and spot price
  (within a documented rounding tolerance, after decimal adjustment).
- Volume: bean's `/dex/volume` per pair/window vs the oracle's reported volume (tolerance: bean
  counts net-per-block deltas, so within-block intra-batch detail differs — compare windowed totals).
- Reconciliation: the sentry/ClickHouse numbers (P3) must match bean-index's authoritative numbers
  (bean-index is the oracle for the dashboard).

Tolerances + exact run commands are finalised when the operator wires the oracle endpoint; until then
the offline golden table is the gate, and real captures are appended as they are collected.
