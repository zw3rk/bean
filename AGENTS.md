# AGENTS.md - cardano-bean

Read [CLAUDE.md](CLAUDE.md) first; it is the full project guidance. This file exists so agents that
look for `AGENTS.md` do not miss the same operational facts.

## Handoff documents

For high-context, cross-session, blocked, or operator-evidence work, create or update
`lode/handoff/YYYY-MM-DD-<topic>.md` and link it from the relevant final report, plan, or runbook.
Follow the handoff format in [CLAUDE.md](CLAUDE.md): landing state, read-first links, accepted state,
blockers/pickup points, verification, and next safe move. Handoffs are navigation notes, not new
capability claims.

## Sentry/CNT/DEX memory

For CNT/DEX mempool or pending-order work, start with:

- [CNT/DEX review-fix handoff - 2026-07-02](lode/handoff/2026-07-02-cnt-dex.md)
- [Runbook - feed the bean-sentry mempool](lode/runbooks/sentry-mempool-feed.md)
- [CNT/DEX remaining work packages - 2026-07-01](lode/reports/2026-07-01-cnt-dex-remaining-work-packages.md)
- [bean-cnt-dex-analytics](lode/plan/bean-cnt-dex-analytics.md)

The production mempool body path is the distributed sentry fleet plus Cloudflare coordinator/R2:
sentries accept inbound TxSubmission2, emit `tx_id_seen` / `tx_body_seen`, claim/upload bodies via
`coordinator.kalxas.com`, store R2 keys `raw/<network>/<kind>/<idhex>`, and public `/v1/mempool`
reads ClickHouse rows with `have_body`.

Do not treat `cardano-node` as a missing production dependency for collection. A controlled
`cardano-node` is only a deterministic single-peer harness when fleet evidence is unavailable. The
preferred production evidence input is `SENTRY_COLLECTOR_R2_EVIDENCE`; legacy aliases are
`SENTRY_MEMPOOL_FLEET_EVIDENCE` and `SENTRY_FLEET_MEMPOOL_EVIDENCE`.

Source anchors: `SentryInbound`, `CapturingTxConsumer`, `BodyCaptureCoordinator`,
`HttpCoordinatorClient`, `cloud/coordinator-cf/src/worker.ts`, `BodyKeys`, and
`cloud/sentry-api-cf/src/panels.ts`.
