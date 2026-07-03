---
type: Report
title: "Collector/R2 mempool evidence state"
---

# Collector/R2 mempool evidence state

This bundle keeps internal collector/R2 body-capture evidence separate from public
`/v1/mempool` row evidence.

- Internal body capture: available from `clickhouse-mempool-counts.tsv`, `coordinator-r2-proof.txt`,
  and `tx-body-samples.tsv`.
- Public body-backed rows: blocked for this bundle because `public-mempool-evidence.json` is `[]`.
- Raw body payloads are intentionally not committed here; keep status, byte count, SHA-256 digest, tx
  id, and fetch timestamp instead.
