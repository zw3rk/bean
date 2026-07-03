---
type: Report
title: "KleioScan investigation and Kalxas capability comparison"
date: 2026-07-03
---

# KleioScan investigation and Kalxas capability comparison

## Summary

KleioScan is a small, live Cardano explorer at <https://www.kleioscan.com/> with one important
differentiator: it already exposes the public Leios prototype testnet in a polished, Leios-specific
explorer view. The strongest public attribution is the official Ouroboros Leios testnet documentation,
which says KleioScan is "an early Leios testnet explorer built by Kostas Dermentzis" and links to
<https://github.com/kderme>. Kostas Dermentzis' public GitHub profile lists Athens, and Cardano
development updates identify him as a Cardano DB-Sync software engineer. The domain registration is
privacy-redacted but has Athens/GR registrant geography and was registered through Cloudflare on
2026-06-22.

Kalxas already offers more than KleioScan in market intelligence and network observability: multi-region
sentry coverage, propagation/fork/double-spend views, dry-run validator rejects, public mempool rows,
captured block-body decoding, CNT token analytics, DEX pools/pairs/volume/trades/OHLC/orderbook fills,
and a public read-only MCP endpoint. Kalxas does not currently expose a public Leios Worker network or
the KleioScan-style Leios dashboards. The repo has bean-index Leios APIs and a cardanoscan-compatible
surface, but I could not prove a public `kalxas.rest` or `kalxas.com` deployment from this environment;
only `sentry-api.kalxas.com` and `sentry.kalxas.com` resolved.

Bottom line: for "KleioScan parity", the main missing Kalxas pieces are not CNT/DEX or observatory
capabilities. They are a public Leios explorer surface, protocol-parameter/governance/pool explorer pages
on the public product, and the Leios analytics that KleioScan has made visible: EB certification/skip
classification, Leios throughput, EB transaction sourcing, validity headroom, spend locality, and tight
transaction-dependency graphs.

## Evidence collected

Date of live checks: 2026-07-03 around 05:28-05:33 UTC.

Public sources:

- Official Leios testnet docs: <https://leios.cardano-scaling.org/docs/testnet/getting-started/>
- KleioScan: <https://www.kleioscan.com/>
- Kostas Dermentzis GitHub profile: <https://github.com/kderme>
- Cardano DB-Sync update identifying Kostas Dermentzis as a DB-Sync software engineer:
  <https://updates.cardano.intersectmbo.org/2024-11-04-db-sync/>

Local repo sources:

- [Koios parity report](2026-06-29-koios-kalxas-parity.md)
- [Koios parity roadmap](../plan/koios-parity-roadmap.md)
- [Kalxas MCP endpoint report](2026-07-01-kalxas-mcp-endpoint.md)
- [Kalxas TapTools-plus roadmap](../plan/kalxas-taptools-plus-roadmap.md)
- [ADR-0033 cardanoscan-compatible surface](../decisions/0033-cardanoscan-compat-surface.md)
- [bean-index Leios-ready plan](../plan/bean-index-leios-ready.md)
- [Worker REST dispatcher](../../cloud/sentry-api-cf/src/rest.ts)
- [Worker MCP surface](../../cloud/sentry-api-cf/src/mcp.ts)

## Who runs KleioScan?

Best-supported answer: KleioScan is built by Kostas Dermentzis (`github.com/kderme`).

Evidence:

- The official Leios testnet docs explicitly introduce KleioScan as an early Leios testnet explorer
  built by Kostas Dermentzis.
- `github.com/kderme` identifies the account as Kostas Dermentzis and lists Athens.
- Cardano DB-Sync updates identify Kostas Dermentzis as a Cardano DB-Sync software engineer.
- WHOIS for `kleioscan.com` is privacy-redacted, but the registrant geography says Athens, GR; the
  domain was created on 2026-06-22, registrar Cloudflare, nameservers `clara.ns.cloudflare.com` and
  `kip.ns.cloudflare.com`.
- The app footer says it is built on `cardano-db-sync`, which fits the author's DB-Sync background.

What I could not prove:

- I did not find a public KleioScan source repo in the public `kderme` GitHub repositories via the GitHub
  API. That does not disprove public source elsewhere, but no obvious public `kleio` / `kleioscan` repo
  was exposed by the account.
- I could not prove the service is operated by IOG/Intersect. The Leios docs endorse/link it as a useful
  early explorer, but the domain is private-redacted and Cloudflare-fronted.

## KleioScan architecture and public surface

The app is a static vanilla JS frontend:

- `GET /` returns a small HTML shell with `/styles.css` and `/app.js`.
- `/app.js` is unbundled and uses only same-origin `fetch`.
- HTTP security headers are strict enough for a small read-only app: CSP `connect-src 'self'`,
  `frame-ancestors 'none'`, HSTS, no external scripts.
- The same-origin API is rooted at `/api`.
- Response headers show Cloudflare fronting and a simple rate limit: `x-ratelimit-limit: 300`.

Live networks exposed by `GET /api/networks`:

| id | label | Leios | live in probe |
|---|---|---:|---:|
| `mainnet` | Mainnet | no | yes |
| `preprod` | Preprod | no | yes |
| `preview` | Preview | no | yes |
| `leios` | Leios | yes | yes |

The footer explicitly says `Kleio - built on cardano-db-sync`.

## KleioScan API and UI capabilities

The UI calls these route families:

- Network/tip: `/api/networks`, `/api/{net}/tip`
- Blocks: `/api/{net}/blocks`, `/api/{net}/blocks/{blockNoOrHash}`,
  `/api/{net}/blocks/{blockNoOrHash}/txs`
- Transactions: `/api/{net}/txs`, `/api/{net}/txs/{hash}`
- Pools: `/api/{net}/pools`, `/api/{net}/pools/{poolId}`,
  `/api/{net}/pools/{poolId}/blocks`, `/api/{net}/pools/{poolId}/delegators`
- Rewards: `/api/{net}/rewards`
- Governance: `/api/{net}/governance`
- Protocol params: `/api/{net}/params`, `/api/{net}/params/cost-models`
- Analytics: `/api/{net}/validity`, `/api/{net}/spend-locality`, `/api/{net}/analytics-status`,
  `/api/{net}/txdep`
- Leios-only: `/api/{net}/leios/summary`, `/api/{net}/leios/blocks`,
  `/api/{net}/leios/throughput`, `/api/{net}/eb-sourcing`

Observed public examples:

- Mainnet tip at probe: block `13628663`, slot `191490294`, epoch `640`, time
  `2026-07-03T05:29:45Z`.
- Leios tip at probe: block `130865`, slot `3043782`, epoch `35`, time `2026-07-03T05:29:42Z`.
- Mainnet pools endpoint returned registered pools with active stake, stake share, pledge, margin,
  fixed cost, delegator counts, voting power, epoch/lifetime block counts.
- Mainnet governance endpoint returned governance actions with proposal tx, action type, deposit,
  proposed epoch, anchor URL, and status.
- Mainnet protocol params endpoint returned current Conway params and governance thresholds.
- Mainnet cost models endpoint returned Plutus V1/V2/V3 parameter counts.

Observed weakness:

- `GET /api/mainnet/rewards` returned `{"error":"internal_error"}` during the probe. The UI has a
  rewards page, but mainnet rewards were not healthy at this moment.

## KleioScan Leios-specific capability

This is the part Kalxas does not publicly match today.

KleioScan models:

- Leios certificate presence on blocks: `has_leios_cert`
- Endorser-block announcement hash and byte size: `eb_announcement_hash`, `eb_announcement_size`
- Inclusion classification: if the next block has a Leios cert, the announced EB is shown as included;
  if the next block has no cert, it is shown as skipped; otherwise pending.
- Leios summary over a recent window.
- Throughput stats for the Leios testnet.
- EB transaction sourcing histograms.
- Validity interval analytics.
- Spend-locality analytics.
- Tight transaction dependency graph analytics.

Leios examples observed:

- `/api/leios/leios/summary`: 2,000-block window, 14.9% cert blocks, 507 EB announcements,
  296 certified, 211 skipped, average EB announcement size 60,721 bytes.
- `/api/leios/leios/throughput`: 130,101 blocks, 14,111,243 txs, 4,418 max txs in one block,
  average 4.69 TPS, peak 91.07 TPS.
- `/api/leios/leios/blocks?limit=3`: returned blocks with cert/EB announcement markers and the
  `next_has_cert` inclusion flag.
- `/api/leios/eb-sourcing`: returned EB input-age buckets.
- `/api/leios/txdep`: returned an available tight dependency graph with 7,047 components, 93,251 nodes,
  87,899 edges, largest component 18,267 txs, and max longest path 2,575.

## What KleioScan does not appear to offer

From the visible frontend and API probes, KleioScan does not expose:

- DEX/CNT market analytics.
- Pending mempool transaction capture.
- Multi-sensor propagation and diffusion data.
- Fork tree / fork resolution / double-spend classification.
- Dry-run validator reject intelligence.
- Raw block-body R2/coordinator-style body archive or decoded-by-CBOR API for arbitrary captured bodies.
- Public MCP.
- Address/account/asset explorer pages in the visible UI. Transaction detail shows input/output
  addresses, but there is no visible address route or asset route in the frontend router.
- A documented public OpenAPI/SDK surface. The JSON API is simple and useful, but appears app-internal.

## Kalxas public Worker capability

Public endpoint proven during the probe: `https://sentry-api.kalxas.com` and alias
`https://sentry.kalxas.com`.

Public status at probe:

- Service: `bean-sentry-api`
- Worker version: `0.1.0+9f19cd9138b3.danogo-next-alpha`
- Git SHA: `9f19cd9138b3ec854130597923e71703c7727517`
- Deployed at: `2026-07-01T05:02:57Z`
- Public DEX rows: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`, `WINGRIDERS_V2`

Public networks:

| network | sensors | probe status |
|---|---:|---|
| `mainnet` | 12 | live |
| `preprod` | 12 | live |
| `preview` | 12 | live |

The public Worker did not list `leios`.

Worker route families in `cloud/sentry-api-cf/src/rest.ts`:

- Service: `/v1/health`, `/v1/status`
- Network observatory: `/v1/networks`, `/v1/sensors`, `/v1/chain`, `/v1/propagation`,
  `/v1/diffusion`, `/v1/forks`, `/v1/fork-tree`, `/v1/double-spends`
- Pools/scripts/validation panels: `/v1/pools`, `/v1/scripts`, `/v1/validation`,
  `/v1/tx-validation`
- Mempool: `/v1/mempool`
- DEX: `/v1/dex/coverage`, `/v1/dex/pools`, `/v1/dex/pairs`, `/v1/dex/volume`,
  `/v1/dex/trades`, `/v1/dex/ohlc`, `/v1/dex/orderbook/fills`
- CNT: `/v1/cnt/tokens`, `/v1/cnt/token`
- Captured bodies and tx placement: `/v1/block-contents`, `/v1/tx-detail`,
  `/v1/blocks/{hash}`, `/v1/tx/{txId}`

Observed public examples:

- `/v1/chain?network=mainnet&minutes=10` returned 25 recent blocks, 200 fork rows, and a tip block
  with 11 sensors and body size 86,365 bytes.
- `/v1/propagation?network=mainnet` returned a current block's per-sensor first-seen offsets across
  `iad`, `sjc`, `fra`, `ams`, `lhr`, `ord`, `gru`, `nrt`, `bom`, `sin`, `syd`, `jnb`.
- `/v1/diffusion?network=mainnet` returned 165 blocks with p50 701.9 ms, p90 1441.8 ms,
  p99 8988.7 ms.
- `/v1/double-spends?network=mainnet` returned 584 total, 583 fork-contention, 1 adversarial.
- `/v1/tx-validation?network=mainnet` returned dry-run rejects, all 37 mainnet examples in the probe
  classified as unresolved inputs.
- `/v1/block-contents?network=mainnet&hash=...` decoded a captured block body into era, body size,
  tx count, and per-tx input/output/fee/script/datum/redeemer summaries.
- `/v1/mempool?network=mainnet` returned `[]` during the probe, but the route exists and is wired to
  the sentry fleet/ClickHouse path.

## Kalxas public MCP capability

The repo and report show a public read-only MCP endpoint at:

- `https://sentry-api.kalxas.com/mcp`
- `https://sentry.kalxas.com/mcp`

The MCP surface exposes read-only tools for status, route passthrough, network overview, chain window,
fork intelligence, tx validation, mempool, block contents, tx lookup/detail, DEX analytics, CNT analytics,
and scripts. It explicitly excludes transaction submission, transaction evaluation, raw SQL, streaming
paths, ingest, pending-order POSTs, and coordinator write paths.

KleioScan has no comparable MCP surface.

## Kalxas repo-implemented but not public-proven in this probe

The Kalxas/Cardano Bean repo has more chain-explorer machinery than the public Worker alone:

- The Koios parity roadmap says combined stack coverage is 81/102 Koios endpoints, with feasible backlog
  cleared or formally out-of-substrate/out-of-scope.
- bean-index serves Kupo, Ogmios, UtxoRPC, and Rich entity surfaces.
- ADR-0033 says a cardanoscan-compatible `CardanoscanHttpServer` is accepted and implemented, including
  ledger accounting in the indexer for pool/reward/epoch/network accounting.
- The Leios-ready bean-index plan has `queryLeios/*` Ogmios methods and Rich `/leios/*` routes for
  EB rows, EB detail, votes, tx refs, voter participation, RB certs, and status. It also documents
  runtime wiring behind `--leios`.

Public caveat:

- `kalxas.com` and `kalxas.rest` did not resolve from this environment during the probe.
- Therefore, I classify these as repo-implemented/local-stack capabilities, not publicly reachable
  Kalxas product capabilities, unless the operator supplies another public hostname.

## Feature comparison

| Capability | KleioScan | Kalxas public Worker | Kalxas repo/local stack |
|---|---|---|---|
| Mainnet/preprod/preview live views | Yes | Yes | Yes |
| Public Leios testnet view | Yes | No | Leios index/API exists behind bean-index `--leios` |
| Latest blocks/txs UI | Yes | Partial via `/v1/chain`, tx lookup/body decode; not same explorer UI | Yes via bean-index/cardanoscan surfaces |
| Block detail | Yes | Partial: captured body + diffusion, if body captured | Yes |
| Tx detail | Yes | Partial: tx placement and tx detail by block hash + index | Yes |
| Address/account explorer | Not visible | No public Worker address/account routes | Yes via Kupo/Rich/cardanoscan plans/surfaces |
| Asset/token explorer | No general explorer; no CNT pages | Yes for CNT token analytics | Yes via Rich/Kupo/cardanoscan |
| Pool list/detail/delegators | Yes | Partial `/v1/pools` observatory/producer view | Yes via Rich/cardanoscan |
| Rewards | UI route exists; mainnet returned internal error | No public Worker equivalent | Ledger accounting implemented for cardanoscan surface |
| Governance actions | Yes | No public Worker equivalent | Yes via Rich/cardanoscan |
| Protocol params/cost models | Yes | No public Worker equivalent | Yes via node/Ogmios/cardanoscan paths |
| Validity headroom analytics | Yes | No public Worker equivalent | Not the same public surface |
| Spend locality analytics | Yes | No public Worker equivalent | Not the same public surface |
| Tx dependency graph analytics | Yes, Leios available | No public Worker equivalent | Not the same public surface |
| EB inclusion/skip dashboard | Yes | No public Worker equivalent | Lower-level Leios data APIs exist |
| Leios throughput dashboard | Yes | No public Worker equivalent | Not public-proven |
| EB sourcing analytics | Yes | No public Worker equivalent | Not public-proven |
| Mempool | No | Yes route/fleet path; empty in probe | Yes |
| Multi-sensor propagation/diffusion | No | Yes | Yes |
| Fork/double-spend intelligence | No | Yes | Yes |
| Dry-run validator rejects | No | Yes | Yes |
| DEX pools/pairs/trades/volume/OHLC | No | Yes | Yes |
| CNT token leaderboard/detail | No | Yes | Yes |
| Public MCP | No | Yes | Yes |
| Static undocumented JSON API | Yes | REST plus MCP; OpenAPI product not complete | Multiple protocol surfaces |

## Practical answer: how much of KleioScan does Kalxas already offer?

Already public in Kalxas:

- Recent chain-window block view, but in an observatory/fleet shape rather than a generic explorer shape.
- Tx lookup and block-body/tx-detail decoding for captured blocks, but not KleioScan's simple db-sync
  block/tx detail contract.
- Stronger network health: sensors, propagation, diffusion, fork tree, double-spend classifications.
- Mempool and dry-run validator intelligence, which KleioScan does not offer.
- DEX/CNT market intelligence, which KleioScan does not offer.
- MCP access, which KleioScan does not offer.

Implemented in the repo but not public-proven from this check:

- General explorer surfaces that cover a large share of Koios/Cardanoscan-style chain data.
- Pool/governance/address/account/asset surfaces through bean-index.
- Cardanoscan-compatible route shapes.
- Lower-level Leios index routes for EBs, votes, tx refs, RB certs, and status.

Missing from public Kalxas relative to KleioScan:

- A public Leios network in the Worker/product.
- A polished Leios explorer dashboard with:
  - EB announcement/certification included/skipped/pending status.
  - LeiosCert block table.
  - Leios throughput stats and live TPS.
  - EB sourcing.
  - Tight tx dependency graph analytics.
- Public protocol-parameter and cost-model pages.
- Public governance action pages on the Worker.
- Public pool-detail/delegator pages in the same easy explorer shape.
- Public validity-headroom and spend-locality histograms.
- A simple block/tx explorer UX for users who do not care about the sentry fleet details.

## Recommendations

If the goal is "answer KleioScan with Kalxas", do not copy cardano-db-sync. Kalxas already has a richer
capture/indexing architecture. Copy the product surface and selected analytics:

1. **Public Leios product slice.** Add `leios` as a public Kalxas network only after the Leios ingestion
   path is operationally live. Front the bean-index Leios APIs or mirror their aggregates into the Worker.
2. **Kleio-compatible Leios dashboard.** Start with:
   - latest Leios blocks,
   - EB announced / certified / skipped,
   - throughput,
   - EB sourcing,
   - tx dependency graph headline stats.
3. **Expose existing chain-explorer stack publicly.** Either bring up the cardanoscan-compatible surface
   behind a resolvable hostname or clearly document the live endpoint. Right now `kalxas.rest` did not
   resolve in this probe.
4. **Add public chain analytics that KleioScan has and Kalxas lacks.** Validity headroom and spend
   locality are cheap to explain and directly relevant to Leios.
5. **Keep Kalxas differentiation explicit.** The Kalxas advantage is not a prettier DB-Sync explorer;
   it is the combination of sentry-fleet observability, mempool/body capture, validator reject evidence,
   and market intelligence.

## Repro commands

KleioScan:

```bash
curl -sS https://www.kleioscan.com/api/networks | jq .
curl -sS https://www.kleioscan.com/api/mainnet/tip | jq .
curl -sS 'https://www.kleioscan.com/api/mainnet/blocks?limit=2' | jq .
curl -sS 'https://www.kleioscan.com/api/mainnet/pools?limit=2' | jq .
curl -sS 'https://www.kleioscan.com/api/mainnet/governance?limit=2' | jq .
curl -sS https://www.kleioscan.com/api/leios/leios/summary | jq .
curl -sS https://www.kleioscan.com/api/leios/leios/throughput | jq .
curl -sS 'https://www.kleioscan.com/api/leios/leios/blocks?limit=3' | jq .
curl -sS https://www.kleioscan.com/api/leios/txdep | jq .
```

Kalxas:

```bash
curl -sS https://sentry-api.kalxas.com/v1/status | jq .
curl -sS https://sentry-api.kalxas.com/v1/networks | jq .
curl -sS 'https://sentry-api.kalxas.com/v1/chain?network=mainnet&minutes=10' | jq .
curl -sS 'https://sentry-api.kalxas.com/v1/propagation?network=mainnet' | jq .
curl -sS 'https://sentry-api.kalxas.com/v1/diffusion?network=mainnet' | jq .
curl -sS 'https://sentry-api.kalxas.com/v1/double-spends?network=mainnet' | jq .
curl -sS 'https://sentry-api.kalxas.com/v1/tx-validation?network=mainnet' | jq .
curl -sS 'https://sentry-api.kalxas.com/v1/dex/coverage?network=mainnet' | jq .
curl -sS 'https://sentry-api.kalxas.com/v1/cnt/tokens?network=mainnet' | jq '.[0:3]'
```
