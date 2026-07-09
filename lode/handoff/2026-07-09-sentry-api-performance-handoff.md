---
type: Report
title: Sentry API performance deployment handoff
date: 2026-07-09
---

# Sentry API performance deployment handoff

## Landing state

- Workstream: `sentry-api-performance-profile`.
- Performance implementation head before this handoff/report commit: `658d1b47a`
  (`ops: add sentry api performance guard`).
- Local `master` contains the performance implementation through `658d1b47a`.
- Branch/worktree used for implementation: `/Users/angerman/Projects/iohk/bean-sentry-api-performance-profile`.
- Pushed status: not pushed here.
- Production status: not claimed here; requires operator schema/load/deploy/smoke evidence.

## Read first

- Session report:
  [2026-07-09-sentry-api-performance-session](../reports/2026-07-09-sentry-api-performance-session.md).
- Investigation and Cloudflare assessment:
  [2026-07-07-sentry-api-performance-profile](../reports/2026-07-07-sentry-api-performance-profile.md).
- Route SQL:
  `cloud/sentry-api-cf/src/rest.ts`, `cloud/sentry-api-cf/src/panels.ts`.
- ClickHouse schema:
  `config/sentry-clickhouse/schema.sql`.
- Operator scripts:
  `scripts/sentry-public-summary-refresh.sh`,
  `scripts/sentry-api-performance-guard.sh`.

## Accepted state

- The hot list routes now honor `limit` with default `25` and max `100`.
- `/v1/cnt/tokens` reads `sentry.cnt_asset_public_top`.
- `/v1/dex/pairs` reads `sentry.dex_pair_summary`.
- `/v1/dex/pools` reads `sentry.dex_pool_public_top`.
- The Worker expects those summary tables after deployment.
- The summary refresh script can apply schema and materialize the three summary tables.
- The performance guard probes five public routes and enforces 100 ms TTFB / 200 ms total on the second
  request pass by default.

## Operator prompt

Use this prompt for the operator/integrator:

```text
Please integrate and deploy the sentry-api performance work.

Current local implementation head:
- 658d1b47a ops: add sentry api performance guard

Purpose:
- /v1/cnt/tokens honors limit and reads sentry.cnt_asset_public_top
- /v1/dex/pairs honors limit and reads sentry.dex_pair_summary
- /v1/dex/pools honors limit and reads sentry.dex_pool_public_top
- list default is 25, max clamp is 100
- scripts/sentry-public-summary-refresh.sh refreshes the public summary tables
- scripts/sentry-api-performance-guard.sh records route timings and enforces the SLO

Critical deploy ordering:

Do NOT deploy the Worker before the new ClickHouse schema exists and the summary tables are populated.

The Worker now expects these tables:
- sentry.cnt_asset_public_top
- sentry.dex_pair_summary
- sentry.dex_pool_public_top

If the Worker is deployed before those tables exist, /v1/cnt/tokens, /v1/dex/pairs, and /v1/dex/pools can
fail.

Integration check:

  git switch master
  git log --oneline --decorate -5

Confirm master contains:

  658d1b47a ops: add sentry api performance guard
  3a50828ba sentry-api: serve public lists from summary tables
  0c45e6c4f lode: profile sentry api performance

If you are integrating from a branch instead of this already-merged local master, only use a fast-forward:

  git switch master
  git merge --ff-only sentry-api-performance-profile

Apply ClickHouse schema and refresh summary tables before Worker deploy:

  scripts/sentry-public-summary-refresh.sh \
    --network=mainnet \
    --top-limit=1000 \
    --apply-schema \
    -- <clickhouse-client production args>

Verify summary table population:

  SELECT count() FROM sentry.cnt_asset_public_top WHERE network = 'mainnet';
  SELECT count() FROM sentry.dex_pair_summary WHERE network = 'mainnet';
  SELECT count() FROM sentry.dex_pool_public_top WHERE network = 'mainnet';

Expected:
- nonzero rows in all three tables
- cnt_asset_public_top should have at least 100 rows for mainnet
- DEX summary tables should have rows if DEX backfill exists

Deploy the Worker from merged master after the tables are present and populated.

Do not enable Cloudflare Workers Cache in this pass.
- Current assessment says Workers Cache needs Wrangler 4.69.0+.
- The observed dev-shell Wrangler was 4.62.0.
- Beta stealth makes top-level pre-Worker caching unsafe on the current monolithic entrypoint.

Run the production performance guard.

If beta stealth is still enabled:

  PUBLIC_API_AUTH='kalxas:beta' \
  scripts/sentry-api-performance-guard.sh \
    --network=mainnet \
    --api-base=https://sentry-api.kalxas.com

If beta stealth is disabled, omit PUBLIC_API_AUTH.

The guard probes:
- /v1/cnt/tokens?network=mainnet&limit=5
- /v1/cnt/token?...HOSKY...
- /v1/dex/pairs?network=mainnet&limit=5
- /v1/dex/pools?network=mainnet&limit=5
- /v1/dex/trades?network=mainnet&limit=5

Default enforcement:
- second pass only
- max TTFB: 100 ms
- max total: 200 ms

Archive evidence:

  lode/reports/sentry-api-performance-<run-id>/

Preserve:
- route-performance.tsv
- evidence.properties
- response bodies and headers written by the script

Report back:
- final deployed commit
- ClickHouse row counts for the three new tables
- max observed second-pass TTFB
- max observed second-pass total time
- whether every route passed 100 ms TTFB / 200 ms total
- any failing route and its timing row
```

## Pitfalls

- Schema/refresh must precede Worker deploy. The Worker reads the new summary tables directly.
- Do not treat PF-62/PF-63 metadata evidence as performance evidence. That gate used a 5000 ms route budget.
- Do not enable Cloudflare Workers Cache in the same release. Make it a separate rollout after Wrangler
  upgrade and beta-stealth review.
- The performance guard's default enforcement is the reused second request pass, which intentionally
  separates route/edge behavior from this workstation's DNS/TCP/TLS setup cost.
- The refresh script's SQL is shell/script-tested locally, but the final production proof is the operator's
  ClickHouse run plus public route evidence.

## Verification already run

- `make`.
- `make sentry-api-cf-test`.
- `nix develop -c gradle :bean-index:test`.
- Focused Worker tests for panels, CNT/DEX labels, and MCP routes.
- `bash scripts/test/sentry-public-summary-refresh-test.sh`.
- `bash scripts/test/sentry-api-performance-guard-test.sh`.
- `make shellcheck-check`.
- `bash scripts/lode-index.sh`.
- `bash scripts/lode-index.sh --check`.
- `make docs-check`.
- `git diff --check`.

## Next safe move

Operator:

1. Confirm local `master` contains `658d1b47a`.
2. Apply schema and refresh public summaries.
3. Deploy Worker.
4. Run and archive the performance guard.
5. Add the evidence directory to `lode/reports/` or report it back for ingestion.
