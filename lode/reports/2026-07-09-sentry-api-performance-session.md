---
type: Report
title: Sentry API performance optimization session report
date: 2026-07-09
---

# Sentry API performance optimization session report

## Landing state

- Workstream: `sentry-api-performance-profile`.
- Implementation branch/worktree: `/Users/angerman/Projects/iohk/bean-sentry-api-performance-profile`.
- Performance implementation head before this report: `658d1b47a` (`ops: add sentry api performance guard`).
- Local `master` contains the performance implementation through `658d1b47a`.
- Follow-up handoff: [2026-07-09-sentry-api-performance-handoff](../handoff/2026-07-09-sentry-api-performance-handoff.md).
- Detailed investigation report: [2026-07-07-sentry-api-performance-profile](2026-07-07-sentry-api-performance-profile.md).

## What changed

The sentry API hot public list routes now have real bounded list sizes and read small precomputed public
summary tables instead of running expensive request-time ranking/grouping over the full CNT/DEX tables.

Source-grounded changes:

- `/v1/cnt/tokens`, `/v1/dex/pairs`, and `/v1/dex/pools` share `PUBLIC_LIST_DEFAULT_LIMIT = 25` and
  `PUBLIC_LIST_MAX_LIMIT = 100`: `cloud/sentry-api-cf/src/rest.ts:50`.
- The route layer parses and clamps `limit`: `cloud/sentry-api-cf/src/rest.ts:83`.
- DEX pair/pool routes thread the bounded limit into SQL builders: `cloud/sentry-api-cf/src/rest.ts:189`.
- CNT token list route threads the bounded limit into `cntTokensSql`: `cloud/sentry-api-cf/src/rest.ts:242`.
- `/v1/dex/pools` reads `sentry.dex_pool_public_top FINAL` ordered by precomputed rank:
  `cloud/sentry-api-cf/src/panels.ts:235`.
- `/v1/dex/pairs` reads `sentry.dex_pair_summary FINAL` ordered by precomputed rank:
  `cloud/sentry-api-cf/src/panels.ts:275`.
- `/v1/cnt/tokens` reads `sentry.cnt_asset_public_top FINAL` and keeps list metadata compact:
  `cloud/sentry-api-cf/src/panels.ts:370`.
- New ClickHouse summary tables are defined at `config/sentry-clickhouse/schema.sql:482`,
  `config/sentry-clickhouse/schema.sql:506`, and `config/sentry-clickhouse/schema.sql:586`.
- `scripts/sentry-public-summary-refresh.sh` applies the schema when requested and refreshes the three
  public summary tables from current ClickHouse state.
- `scripts/sentry-api-performance-guard.sh` records first/second request timings and enforces the route SLO
  on the configured pass.

## Why it changed

The previous PF-62/PF-63 production evidence proved metadata correctness and deployment readiness, not the
new latency SLO. The archived route budget was 5000 ms, and the observed max route latency was 1317 ms in
`lode/reports/projection-foundation-metadata-20260707T020120Z/evidence.properties`.

The new user-level target is:

- target: no public route above 100 ms.
- hard requirement: public routes below 200 ms.

The baseline investigation showed that list requests such as `limit=5` still returned large payloads on
the old route shape. The implemented fix makes the probes honest, reduces default payload size, and moves
the expensive ranking/grouping work into an operator refresh step.

## Cloudflare Workers Cache assessment

Cloudflare Workers Cache was researched from official Cloudflare documentation and release material and is
documented in [2026-07-07-sentry-api-performance-profile](2026-07-07-sentry-api-performance-profile.md).

Accepted conclusion:

- Workers Cache can help hot GET/HEAD traffic because hits return before Worker execution.
- It is not a substitute for bounded SQL and small payloads; cold misses still need to be cheap.
- Do not enable Workers Cache while `BETA_STEALTH = "on"` on the same monolithic Worker entrypoint.
- Do not enable Workers Cache in this release; observed Wrangler in the dev shell was `4.62.0`, below the
  `4.69.0+` requirement noted in the Cloudflare assessment.

## Verification run

The implementation was verified before it was fast-forwarded to local `master`:

- `make` for the project menu.
- `make sentry-api-cf-test`.
- `nix develop -c gradle :bean-index:test`.
- Focused Worker route tests for `panels`, `worker-cnt-dex-label`, and `mcp`.
- `bash scripts/test/sentry-public-summary-refresh-test.sh`.
- `bash scripts/test/sentry-api-performance-guard-test.sh`.
- `make shellcheck-check`.
- `bash scripts/lode-index.sh`.
- `bash scripts/lode-index.sh --check`.
- `make docs-check`.
- `git diff --check`.

After rebasing onto the then-current local `master`, the focused Worker route tests, script tests, and
`git diff --check` were rerun successfully.

## Operator state

The code is merged locally, but production performance evidence is still operator-gated.

The deploy order matters:

1. Fast-forward merge is already complete for the performance implementation in local `master`.
2. Apply `config/sentry-clickhouse/schema.sql` in production/staging ClickHouse.
3. Refresh public summaries with `scripts/sentry-public-summary-refresh.sh`.
4. Deploy the Worker only after the three summary tables exist and are populated.
5. Run `scripts/sentry-api-performance-guard.sh` and archive its evidence under `lode/reports/`.

The handoff has the exact operator prompt and pitfalls:
[2026-07-09-sentry-api-performance-handoff](../handoff/2026-07-09-sentry-api-performance-handoff.md).

## Remaining work

- Operator: apply schema, refresh public summaries, deploy Worker, and run the performance guard against
  production.
- Record the generated `route-performance.tsv` and `evidence.properties` under `lode/reports/`.
- Only after beta stealth and Wrangler version are resolved, plan a separate Workers Cache rollout.
- Optional follow-up: add coarse `Server-Timing` for Worker misses so ClickHouse elapsed time can be
  separated from edge/network latency without exposing SQL text.
