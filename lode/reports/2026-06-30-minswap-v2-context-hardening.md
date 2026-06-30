---
type: Report
title: "Minswap V2 pool-context hardening - 2026-06-30"
---

# Minswap V2 pool-context hardening - 2026-06-30

## Scope

This is a local bean-index hardening slice. It does not claim the production pending-intent path is
deployed or evidenced.

## Changes

- Minswap V2 pool identity now requires the shared `MSP` pool NFT plus exactly one non-system
  authen-policy LP asset. The old value-only `MSP` fallback no longer creates a synthetic pool id.
- Address-aware Minswap V2 pool decoding now rejects pool-looking values unless the output payment
  credential is the known V2 pool script credential.
- The QueryIndex-backed Minswap V2 pool-pair resolver now filters both snapshot enumeration and
  per-LP resolution candidates by that pool credential, so wrong-address impostors cannot create
  false current pairs or false ambiguity.
- Synthetic V2 fixtures in pool-tracker, export, resolver-route, and decoder tests now use the real
  pool credential when they intentionally model a genuine Minswap V2 pool.

## Verification

```sh
nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test \
  --tests com.zw3rk.bean.index.dex.MinswapPoolDecoderTest \
  --tests com.zw3rk.bean.index.dex.MinswapV2QueryIndexPoolPairResolverTest \
  --tests com.zw3rk.bean.index.dex.DexRegistryTest \
  --tests com.zw3rk.bean.index.dex.DexPoolTrackerTest \
  --tests com.zw3rk.bean.index.dex.DexCntEnricherTest \
  --tests com.zw3rk.bean.index.http.RichHttpServerTest \
  --rerun-tasks
```

Result: passed.

## Remaining Open Gate

Production Minswap V2 pending-intent decode remains open until the deployed ingest bundle is
configured with the bean-index pool-pair snapshot URL, cache freshness is proven on mainnet, and real
decoded pending plus filled/reconciled evidence is archived.
