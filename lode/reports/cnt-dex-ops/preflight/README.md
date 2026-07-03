---
type: Report
title: "CNT/DEX ops preflight and operator evidence"
---

# CNT/DEX ops preflight and operator evidence

Original run ID: `20260630T235808Z`.

This subdirectory records a fail-closed local preflight for the CNT/DEX remaining-work lanes and the
operator evidence bundle captured with it.

- Matrix: `missing-input-matrix.tsv`
- Lane summary: `lane-summary.tsv`
- Summary properties: `preflight-summary.properties`
- Local command transcripts: `commands/`
- Operator evidence: `operator-bundle/`
- Public mempool recheck: `public-mempool-recheck/`

The gate validates redacted artifact shape only. It does not run production loads, access secrets, or
claim public coverage.
