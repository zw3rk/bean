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
- `ssh-*-check.*` and `ssh-root-check-fixed.txt`: SSH access evidence. The default local SSH agent
  refused the key, but direct key use with `IdentityAgent=none` succeeds for both the operator and
  root access paths.
- `remote-service-state-before.txt` and `remote-preview-cmdline-before.txt`: redacted remote
  snapshot service state before cutover.
- `remote-disk-and-paths-before.txt`: remote disk and data-path state before generating the preview
  bean ImmutableDB and LSM generation.
- `remote-precutover-verdict.properties`: machine-readable verdicts for SSH, sudo, active service,
  snapshot-mode, and disk checks.
