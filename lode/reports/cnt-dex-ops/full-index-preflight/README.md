---
type: Report
title: "CNT/DEX ops full-index preflight"
---

# CNT/DEX ops full-index preflight

Original run ID: `20260701Tfull-index-audits`.

This subdirectory records a fail-closed local preflight for the CNT/DEX full-index-audit lane.

- Matrix: `missing-input-matrix.tsv`
- Lane summary: `lane-summary.tsv`
- Summary properties: `preflight-summary.properties`
- Local command transcripts: `commands/`

The gate validates redacted artifact shape only. It does not run production loads, access secrets, or
claim public coverage.
