---
type: Report
title: "Pending-order local evidence bundle - 2026-06-30"
---

# Pending-order local evidence bundle - 2026-06-30

Date: 2026-06-30 KST / 2026-06-29 UTC

## Result

The deterministic local pending-order evidence path produced a durable artifact bundle:

[`pending-order-local-20260629T181421Z/`](pending-order-local-20260629T181421Z/)

This is synthetic local evidence only. It proves the packaging and validation contract for captured
body bytes, coordinator body fetches, pending/filled stream frames, browser replay, and Minswap V2
decoded pending-intent artifacts. It does not close the live mainnet deterministic mempool or
pending/filled proof gates.

## Summary

The bundle records:

- `network=mainnet`
- `coordinator_fetches=2`
- `pending_order_posts=2`
- `stream_source=local_sse`
- `stream_frames=2`
- `decoded_intents=2`
- `pending_seen=true`
- `filled_seen=true`
- `minswap_v2_pending_seen=true`
- `minswap_v2_decoded_intents=1`

Key artifacts:

- `tx-body-seen.jsonl`
- `coordinator-fetches.tsv`
- `pending-order-posts.jsonl`
- `stream-frames.txt`
- `browser-ui-replay.log`
- `minswap-v2-pending-order-post.jsonl`
- `minswap-v2-pool-pairs.json`
- `production-evidence-checklist.md`

## Verification

Commands run:

```sh
nix develop --accept-flake-config -c bash scripts/pending-order-local-evidence.sh \
  --run-id=20260629T181421Z

bash scripts/test/pending-order-local-evidence-test.sh
```

The generated bundle checks passed, and the wrapper regression suite passed. The remaining production
acceptance work still requires a controlled mainnet node feed, real captured body bytes, public body
availability, one decoded live pending order, one consumed-output filled/reconciled event, public
stream frames, and browser evidence.
