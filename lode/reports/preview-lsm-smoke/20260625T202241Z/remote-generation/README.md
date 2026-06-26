---
type: Report
title: "Preview remote ImmutableDB generation evidence"
---

# Preview Remote ImmutableDB Generation

Date: 2026-06-26 UTC

This directory records completion evidence for the remote preview bean `ImmutableDb` at
`/srv/bean-index/fg/preview-fg.db`.

Evidence captured:

- `preview-fg-sync.command.properties`: exact from-genesis command used to build the remote store.
- `preview-fg-sync.log.tail`: sync monitor tail and final completion lines.
- `preview-fg-db-verification.txt`: process, completion, directory layout, segment count, chunk check,
  and disk evidence.
- `preview-fg-verdict.properties`: machine-readable verdicts for successful sync, zero validation
  violations, and bean segment-store layout.
- `files.txt`: artifact index for this evidence directory.
