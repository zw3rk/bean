---
type: Report
title: "CNT/DEX ops evidence bundle"
date: 2026-07-01
---

# CNT/DEX ops evidence bundle

This directory consolidates the CNT/DEX ops evidence that was previously split across three
timestamped report directories. The source artifacts are preserved under descriptive subdirectories
so the lode report list has one stable entry while operators can still trace each run.

## Contents

- [Preflight and operator evidence](preflight/README.md) - original run
  `cnt-dex-ops-20260630T235808Z`. Contains the main lane matrix, command transcripts, operator
  bundle, collector/R2 evidence, realtime captures, public mempool recheck, and public route/source
  evidence.
- [Full-index preflight](full-index-preflight/README.md) - original run
  `cnt-dex-ops-20260701Tfull-index-audits`. Contains the redacted lane preflight matrix and local
  command transcripts for the full-index-audit lane.
- [Splash/Spectrum bounded consumed-order audit](splash-spectrum-bounded/README.md) - original run
  `cnt-dex-ops-20260701T094025Z`. Contains the bounded positive chain evidence for one consumed
  Splash/Spectrum order.

## Acceptance boundary

This bundle is evidence, not a broader public-coverage claim. The preflight artifacts validate
redacted artifact shape and local command outcomes. The Splash/Spectrum audit is bounded and stopped
after satisfying positive evidence requirements. Use the sub-report READMEs for each run's specific
acceptance notes and limitations.
