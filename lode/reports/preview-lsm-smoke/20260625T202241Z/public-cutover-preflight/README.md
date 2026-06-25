---
type: Report
title: "Preview public cutover preflight evidence"
---

# Preview Public Cutover Preflight

Date: 2026-06-25 UTC

This directory records non-mutating preflight evidence for the preview public LSM cutover.

Evidence captured:

- `clean-worktree-status.txt` and `clean-worktree-log.txt`: clean detached external infra worktree
  at `bd12677`.
- `preview-lsm-service-eval.json`: evaluated preview service environment for the default LSM
  backend.
- `preview-snapshot-service-eval.json`: evaluated preview service environment when rollback mode is
  forced to `snapshot`.
- `generated-launcher.txt`: generated launcher script proving the LSM path uses
  `--backend="$BEAN_BACKEND" --lsm-dir="$BEAN_LSM_DIR" --immutabledb="$BEAN_IMMUTABLEDB"` and the
  snapshot path uses `--backend=snapshot --snapshot=...`.
- `generated-command-verdict.properties`: machine-readable verdicts for the generated backend flag
  checks.
- `public-health-before-cutover.txt`: public preview `/health` response before cutover.
- `ssh-*-check.*`: current SSH access check results. These failed with exit `255` because the local
  SSH agent refused the key, so operator-access and remote-service-state todos remain open.
