---
type: Report
title: "Public evidence refresh - 2026-06-30"
---

# Public evidence refresh - 2026-06-30

Scope: no-secret public route and source-authority refresh for the DEX/CNT goal. This does not close
production reload, deploy, deterministic mempool, live pending/filled, source-authority, full-index,
or final landing gates.

## Run

- Run id: `20260630T004942Z`
- Branch: `work/cnt-dex-followups`
- Public API base: `https://sentry-api.kalxas.com`

Commands:

```sh
scripts/public-dex-cnt-recheck.sh \
  --run-id=20260630T004942Z \
  --out-dir=lode/reports/public-dex-cnt-recheck-20260630T004942Z

scripts/public-mempool-recheck.sh \
  --run-id=20260630T004942Z \
  --out-dir=lode/reports/public-mempool-recheck-20260630T004942Z

scripts/source-authority-recheck.sh \
  --run-id=20260630T004942Z \
  --out-dir=lode/reports/source-authority-recheck-20260630T004942Z
```

## Result

- DEX/CNT public evidence still passes for the current production set.
- Public row DEX set remains `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`; `WINGRIDERS_V2` is still
  implemented-only until per-DEX production evidence passes.
- Top-CNT/CIP-26 evidence still labels the reported mainnet asset as `HOSKY`, with `cip26_rows=80`
  in the sampled `/v1/cnt/tokens` response.
- DEX pair-label audit passed for sampled pools, pairs, volume, trades, and order-book route shapes;
  it still reports `shortened_raw_fallbacks=25`, which remain acceptable only as explicit fallback
  labels unless future protocol metadata can replace them.
- Public mempool remains empty: `rows=0`, `body_rows=0`, `freshest_last_seen=""`.
- Source-authority snapshots refreshed. Splash/Spectrum public pool discovery still includes
  unresolved families (`cfmm:v2`, `cfmm:v4`, `stable:v1`, `weighted:v1`) without source-to-deployed
  closure, and VyFinance public rows remain mutable app/API discovery rather than durable authority.

## Artifacts

- `lode/reports/public-dex-cnt-recheck-20260630T004942Z/`
- `lode/reports/public-mempool-recheck-20260630T004942Z/`
- `lode/reports/source-authority-recheck-20260630T004942Z/`

## Gates Still Open

- WingRiders production coverage.
- Recurring CNT/CIP-26 production reload health.
- Worker/static deploy evidence.
- Deterministic mainnet mempool body capture.
- Live pending/filled DEX-order proof.
- Full-index residual audits and real-vector discovery.
- Splash/Spectrum and VyFinance source-authority closure.
- Final fast-forward-only landing.
