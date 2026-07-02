---
type: Report
title: "CNT/DEX review-fix realtime best-effort capture 20260701T235401Z"
---

# CNT/DEX Review-Fix Realtime Best-Effort Capture 20260701T235401Z

Read-only supplemental capture from `https://sentry-api.kalxas.com/v1/stream?network=mainnet`.

The capture exited with status `0` after the server closed the SSE stream before the configured
1800-second timeout. `curl.stderr` is empty.

Final counts:

- `init_frames=1`
- `update_frames=144`
- `panels_frames=65`
- `pending_order_frames=0`

No organic pending/filled pair was observed, and no trades were created, signed, or submitted.
