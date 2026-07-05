---
type: Report
title: "Public mempool route recheck"
---

# Public mempool route recheck

Date: 2026-06-30 KST / 2026-06-29 UTC

## Result

The public mempool route is reachable and schema-validated, but it currently returns zero mainnet
rows. This does not close deterministic mainnet body capture or live pending/filled order proof.

Evidence is archived under:

- [`public-mempool-recheck-20260629T211525Z/`](public-mempool-recheck-20260629T211525Z/)

## Evidence command

```sh
bash scripts/public-mempool-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --run-id=20260629T211525Z
```

The archived 2026-06-29 evidence contains `status.json`, `public-mempool.json`, and
`public-mempool-summary.json`. Current `scripts/public-mempool-recheck.sh` archives `/v1/mempool`,
body fetch lists/samples, and `summary.properties`; it accepts an empty route by default for drift
checks and has fail-closed flags `--require-rows` and `--require-body`. It does **not** accept
`--max-age-seconds` and does not fetch `/v1/status`; use the public DEX/CNT or operational evidence
scripts when Worker status metadata is needed.

## Public status

`/v1/status` reported Worker version `0.1.0+220462deb1f7`, git SHA
`220462deb1f71741458cdcc3059b05b0a7d7da18`, and deployed-at
`2026-06-29T13:12:20Z`.

## Mempool summary

`/v1/mempool?network=mainnet` returned `[]`.

The validated summary recorded:

- `row_count=0`
- `body_rows=0`
- `id_only_rows=0`
- no freshest `last_seen`

## Open gates

- Deterministic mainnet mempool body capture still requires the controlled-node feed, inbound sentry
  logs, ClickHouse `tx_id_seen`/`tx_body_seen` counts, raw-object keys, coordinator body fetch proof,
  and public rows with body availability.
- Live pending/filled DEX order proof still requires real mainnet pending-order stream frames, decoded
  intent, consumed-output reconciliation, and browser/UI evidence.
