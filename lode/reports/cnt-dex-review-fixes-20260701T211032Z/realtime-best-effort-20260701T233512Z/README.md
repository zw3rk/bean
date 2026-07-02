---
type: Report
title: "CNT/DEX review-fix realtime best-effort capture 20260701T233512Z"
---

# CNT/DEX Review-Fix Realtime Best-Effort Capture 20260701T233512Z

Read-only capture from `https://sentry-api.kalxas.com/v1/stream?network=mainnet`.

This window captured stream frames, but the wrapper attempted to assign zsh's read-only `status`
variable after curl returned. The original curl exit code is therefore unavailable; see
`wrapper-error.txt`. `curl.stderr` is empty, and the stream bytes were hashed after recovery.

Final recovered counts:

- `init_frames=1`
- `update_frames=99`
- `panels_frames=58`
- `pending_order_frames=0`

No organic pending/filled pair was observed, and no trades were created, signed, or submitted.
