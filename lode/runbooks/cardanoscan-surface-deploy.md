---
type: Runbook
title: "Runbook: deploy the cardanoscan-compat surface (kalxas.com / kalxas.rest)"
---

# Runbook — cardanoscan-compat surface (kalxas.com / kalxas.rest)

Deploys the `CardanoscanHttpServer` (ADR-0033) that mirrors cardanoscan.io over bean-index. It runs
inside the same `bean-index` process as the Rich/Kupo/Ogmios/UtxoRPC servers — no separate service.

## 1. Run it

The server starts automatically with `bean-index` on port **1444** (override `--cardanoscan-port`).
Per network, alongside the existing surfaces:

```
bean-index --network=preview  --snapshot=<conway-snapshot-dir> --immutabledb=<node-immutable> \
           --cardanoscan-port=1444 --rich-port=1443 --bind-host=127.0.0.1
```

- `--snapshot` is what seeds the **ledger-accounting projection** (rewards / σ / ada-pots). Without a
  snapshot the accounting-derived fields (pool live/active stake + saturation, reward balances,
  network reserves/treasury, epoch σ) are null-stubbed; the registry + UTxO fields still serve.
- One process per network → `{net}.idx.kalxas.com:1444`.

## 2. Reverse proxy

- **kalxas.rest** → the REST surface. Route `kalxas.rest/api/v1/*` to `{net}.idx.kalxas.com:1444`
  (pick the net by host or a path prefix, e.g. `preview.kalxas.rest`, `mainnet.kalxas.rest`).
- **kalxas.com** (web paths) → the same server serves `/block/:x`, `/transaction/:x`, `/address/:x`,
  `/pool/:x`, `/token/:x`, `/stakeKey/:x`, `/drep/:x`, `/govAction/:x`, `/epoch/:x`. Proxy those to
  `:1444` (or let the observatory SPA consume them).

Caddyfile sketch:

```
mainnet.kalxas.rest {
    reverse_proxy /api/v1/* mainnet.idx.kalxas.com:1444
}
```

## 3. Smoke test (post-deploy)

```
curl -s :1444/api/v1/health                     # {"status":"ok"}
curl -s :1444/api/v1/_meta/stubs | jq .          # the honest null-stubbed field registry
curl -s ":1444/block/<hashOrHeight>"             # block detail
curl -s ":1444/api/v1/pool?poolId=<pool1…>"      # pool: registry + activeStake + saturation
curl -s :1444/api/v1/network/state               # reserves / treasury / circulatingSupply (real if seeded)
```

Cross-check the non-stubbed fields against `preview.cardanoscan.io` for the same entities.

## 4. Scaling

Stateless reads over the local index → run N `bean-index` replicas per network behind the proxy.
Later, front the fleet with the Cloudflare Worker (`cloud/sentry-api-cf`) as an edge cache
(block/tx bodies are immutable → cache hard; entity reads short-TTL). See ADR-0033.

## 5. What's real vs stubbed

Real: block/tx detail, address, asset/token, pool registry + live/active stake + saturation,
reward-account delegation + balance, governance proposals/votes/DReps, network ada-pots, epoch σ.
Stubbed (see `/api/v1/_meta/stubs`): reward *history* + per-epoch aggregates (need the reward-update +
snapshot-retention pass), deep Praos header crypto, `scriptDataHash`, tx metadata, block timestamp,
DRep voting power, committee state.
