---
type: Report
title: "CNT/DEX ops preflight review_fix_bundle"
---

# CNT/DEX ops preflight review_fix_bundle

This directory records a fail-closed local preflight for the CNT/DEX remaining-work lanes.

- Matrix: `missing-input-matrix.tsv`
- Lane summary: `lane-summary.tsv`
- Summary properties: `preflight-summary.properties`
- Local command transcripts: `commands/`

The gate validates redacted artifact shape only. It does not run production loads, access secrets, or
claim public coverage.
