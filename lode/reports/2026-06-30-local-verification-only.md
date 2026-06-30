---
type: Report
title: "Local verification-only set - 2026-06-30"
---

# Local verification-only set - 2026-06-30

Scope: local helper and Worker verification only. This report does not claim public production
acceptance and does not close public DEX/CNT, mempool, deploy, reload, source-authority, or full-index
gates.

Run id: `20260630T044434Z`

Evidence directory: [`local-verification-only-20260630T044434Z/`](local-verification-only-20260630T044434Z/)

## Result

All 11 requested commands were run. Command status: 11 pass, 0 fail, 0 skipped.

The Worker target reported `tests 264`, `pass 240`, `fail 0`, `skipped 24`.

No command failures were observed.

## Commands

| Status | Exit | Command | Log |
| --- | ---: | --- | --- |
| PASS | 0 | `nix develop --accept-flake-config -c bash scripts/test/wingriders-v2-backfill-load-test.sh` | [`01-wingriders-v2-backfill-load.log`](local-verification-only-20260630T044434Z/logs/01-wingriders-v2-backfill-load.log) |
| PASS | 0 | `nix develop --accept-flake-config -c bash scripts/test/cip26-registry-refresh-test.sh` | [`02-cip26-registry-refresh.log`](local-verification-only-20260630T044434Z/logs/02-cip26-registry-refresh.log) |
| PASS | 0 | `nix develop --accept-flake-config -c bash scripts/test/cip26-cnt-reload-test.sh` | [`03-cip26-cnt-reload.log`](local-verification-only-20260630T044434Z/logs/03-cip26-cnt-reload.log) |
| PASS | 0 | `nix develop --accept-flake-config -c bash scripts/test/cnt-label-audit-test.sh` | [`04-cnt-label-audit.log`](local-verification-only-20260630T044434Z/logs/04-cnt-label-audit.log) |
| PASS | 0 | `nix develop --accept-flake-config -c bash scripts/test/dex-pair-label-audit-test.sh` | [`05-dex-pair-label-audit.log`](local-verification-only-20260630T044434Z/logs/05-dex-pair-label-audit.log) |
| PASS | 0 | `nix develop --accept-flake-config -c bash scripts/test/cip26-public-evidence-test.sh` | [`06-cip26-public-evidence.log`](local-verification-only-20260630T044434Z/logs/06-cip26-public-evidence.log) |
| PASS | 0 | `nix develop --accept-flake-config -c bash scripts/test/dex-cnt-operational-evidence-test.sh` | [`07-dex-cnt-operational-evidence.log`](local-verification-only-20260630T044434Z/logs/07-dex-cnt-operational-evidence.log) |
| PASS | 0 | `nix develop --accept-flake-config -c bash scripts/test/public-dex-cnt-recheck-test.sh` | [`08-public-dex-cnt-recheck.log`](local-verification-only-20260630T044434Z/logs/08-public-dex-cnt-recheck.log) |
| PASS | 0 | `nix develop --accept-flake-config -c bash scripts/test/public-mempool-recheck-test.sh` | [`09-public-mempool-recheck.log`](local-verification-only-20260630T044434Z/logs/09-public-mempool-recheck.log) |
| PASS | 0 | `nix develop --accept-flake-config -c bash scripts/test/pending-order-local-evidence-test.sh` | [`10-pending-order-local-evidence.log`](local-verification-only-20260630T044434Z/logs/10-pending-order-local-evidence.log) |
| PASS | 0 | `nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-test` | [`11-sentry-api-cf-test.log`](local-verification-only-20260630T044434Z/logs/11-sentry-api-cf-test.log) |

The wrapper status file is
[`command-status.tsv`](local-verification-only-20260630T044434Z/command-status.tsv).
