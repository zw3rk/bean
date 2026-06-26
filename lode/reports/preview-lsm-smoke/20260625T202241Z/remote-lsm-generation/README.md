---
type: Report
title: "Preview remote LSM generation evidence"
---

# Preview Remote LSM Generation

Date: 2026-06-26 UTC

This directory records evidence for the remote preview LSM generation published at
`/srv/bean-index/lsm/preview/current`.

Evidence captured:

- `preview-bundle-build.command.properties` and `preview-bundle-build.log.tail`: remote Linux
  bundle build command and log tail for the backend-capable `bean-index` bundle.
- `preview-lsm-build.command.properties` and `preview-lsm-build.log.tail`: exact LSM build command,
  fold progress, compaction, and final index summary.
- `preview-lsm-generation-verification.txt`: `current` symlink, manifest, projection manifest,
  projection file hashes, generation files, and disk evidence.
- `preview-lsm-verdict.properties`: machine-readable verdicts for `current`, network/schema,
  tip equality, projection file presence, and projection SHA-256 checks.
- `files.txt`: artifact index for this evidence directory.
