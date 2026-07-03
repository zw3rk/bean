---
type: PRD
title: "Kalxas event-agent platform - signals, playbooks, and handled intelligence"
status: draft
created: 2026-07-03
product_area: "Agentic intelligence, alerting, automation, monetization"
owners:
  - kalxas
---

# Kalxas event-agent platform - signals, playbooks, and handled intelligence

## Decision

Build a Kalxas product layer where typed chain and market events start
bounded intelligence agents. The product should not be "generic agents for
everything." It should be:

> Kalxas turns Cardano events into handled intelligence.

TabTabTab's useful idea is not only background coding agents. The stronger
pattern is an event source, a meta-agent, durable jobs, isolated workers,
human-in-the-loop modes, and receipts. Kalxas already has the rare part
TabTabTab has to ask users to wire up: a live event source with chain,
mempool, DEX, CNT, fork, validation, and pool context.

The Kalxas version should therefore be a vertical event-agent product:

- Kalxas detects a signal.
- A playbook decides whether it matters.
- A bounded agent gathers context and keeps watching until the condition is
  resolved.
- The user receives a Telegram/email/webhook/report/API action with evidence.
- Every output links back to source events, queries, chain point, and
  confidence.

## External Source Review

Reviewed on 2026-07-03:

- TabTabTab site and docs: <https://tabtabtab.ai/> and
  <https://tabtabtab.ai/docs.md>.
- TabTabTab agent-readable summary: <https://tabtabtab.ai/llms.txt>.
- TabTabTab Chrome Web Store publisher page:
  <https://chromewebstore.google.com/publisher/tabtabtab-inc/u705095b8510b632204ffcbd88d7e6a90>.

Observed TabTabTab primitives:

- work starts from webhooks, schedules, Slack, direct chat, and product events;
- a meta-agent routes work, dispatches workers, and tracks jobs;
- workers run in isolated worktrees or sessions;
- durable jobs keep re-checking until an end state is reached;
- users can run supervised or unattended modes;
- outputs come back as pull requests with receipts such as traces, previews,
  and browser evidence;
- secrets are injected without exposing raw values to the agent;
- CLI and docs exist mostly for automation and agent interoperability.

The Kalxas product should borrow the operating model, not the exact coding
agent surface.

## Relationship to Existing Kalxas Plans

This PRD extends:

- [Kalxas Telegram intelligence bot PRD](kalxas-telegram-intelligence-bot-prd.md)
  for distribution, payments, alerts, reports, and support.
- [Kalxas tokenized access passes PRD](kalxas-tokenized-access-passes-prd.md)
  for optional credits, monitoring slots, report credits, and builder access.
- [Kalxas TapTools-plus roadmap](kalxas-taptools-plus-roadmap.md) for the
  market-data and wallet-intelligence feature surface.
- [bean-index Datalog interface PRD](bean-index-datalog-interface-prd.md) for
  saved recipes, guarded queries, and alert definitions.
- [bean-cnt-dex-analytics](bean-cnt-dex-analytics.md) for CNT/DEX events,
  pending orders, and mempool body evidence.
- [bean-sentry intelligence platform](bean-sentry-intelligence-platform.md) for
  the sentry fleet, ClickHouse event store, public API, and observatory.

Critical boundary: this must remain read-only and non-custodial. Agents may
investigate, explain, notify, draft, export, file issues, or open internal
pull requests. They must not construct, sign, submit, route, or optimize user
transactions.

## Product Thesis

The market does not need another alert bot that dumps raw events. The
opportunity is stateful, explainable, event-driven intelligence.

Most Cardano users do not want to poll dashboards or write queries. They want:

- "Tell me when something important happens."
- "Explain why it matters."
- "Keep watching until it resolves."
- "Give me evidence I can trust."
- "Deliver it where my team already works."

Kalxas can make the chain feel like an event bus with agents attached.

## Product Primitives

### Signal

A typed, source-backed event emitted by Kalxas infrastructure.

Examples:

- `chain.block.fork_seen`
- `chain.tx.validation_reject`
- `mempool.tx.body_seen`
- `dex.order.pending`
- `dex.order.filled`
- `dex.pool.liquidity_drop`
- `cnt.asset.new_policy`
- `wallet.flow.large_transfer`
- `governance.proposal.created`
- `pool.performance.propagation_anomaly`
- `kalxas.data.coverage_regression`

Signals must carry enough provenance to retrieve source rows and evidence:
network, event id, first seen time, chain point, source table/API, raw ids,
decoder versions, confidence labels, and relevant body keys.

### Playbook

A user's configured event-to-action workflow. A playbook includes:

- trigger predicate;
- context recipe;
- dedupe/debounce policy;
- durable end condition;
- action list;
- delivery policy;
- budget and entitlement caps;
- human approval mode.

Playbooks should start as templates, not a public free-form agent prompt box.

### Run

One execution of a playbook for one signal or correlated signal group. A run
has a state machine:

- `queued`
- `triaging`
- `watching`
- `awaiting_human`
- `delivered`
- `resolved`
- `failed`
- `cancelled`

Durable runs are the key product leap. A pending DEX order is not "done" when
the first mempool event arrives. It is done when the order fills, expires,
disappears, rolls back, or remains unresolved past a configured horizon.

### Agent

A bounded worker that turns source facts into an output. The agent should not
decide whether it is allowed to run. Deterministic planning, quotas, and
entitlements decide first; the agent works only inside the allowed envelope.

Agent types:

- **Briefing agent:** summarizes a signal with evidence.
- **Investigation agent:** joins chain facts, DEX state, wallet context, and
  related entities into a report.
- **Watch agent:** schedules follow-up checks until an end condition.
- **Triage agent:** classifies severity and decides whether a human should see
  it now, in a digest, or not at all.
- **Operator agent:** opens an internal issue/PR when Kalxas data quality or
  adapter coverage regresses.

### Action

A side effect produced after a run. Actions are capability-scoped and
auditable.

Early actions:

- Telegram message/thread.
- Email digest.
- Signed webhook callback.
- In-app saved event.
- Report link.
- CSV/JSON export.

Later actions:

- Slack/Discord message.
- GitHub issue or PR for internal Kalxas work.
- Linear/Jira ticket.
- PagerDuty/Opsgenie for operator-grade incidents.
- Google Sheets row append.
- R/Notebook artifact.
- API key/credit grant through the entitlement service.

### Receipt

The evidence bundle that makes background agents safe. Every delivered output
should link to a receipt containing:

- source signal ids;
- raw tx/block/body ids and R2 keys where applicable;
- query plan/recipe version;
- chain point and data freshness;
- decoded rows and confidence labels;
- action destinations and timestamps;
- agent transcript or concise trace;
- model/tool version;
- human approvals, if any.

For Kalxas, receipts are more important than "agent reasoning." The user
should be able to verify the output from chain facts.

## What Actions Should Kalxas Support?

Use a staged action model.

### Tier 0 - Deliver Intelligence

These should ship first because they are easy to reason about and monetize.

| Action | Why it matters | Notes |
|---|---|---|
| Telegram thread | Fastest retention and paid alert surface | Reuse the Telegram bot product plan. |
| Email digest | Works for teams and less urgent updates | Use for daily/weekly summaries, not hot mempool events. |
| Webhook callback | Makes Kalxas useful to builders | Must be signed, idempotent, and retryable. |
| Report link | Turns noisy events into a shareable artifact | Store receipt/report in R2 or product storage. |
| In-app event inbox | Lets users triage without losing context | Required once alerts become frequent. |

### Tier 1 - Integrate With Team Workflows

| Action | Use case |
|---|---|
| Slack/Discord | Project teams and DAOs coordinate there. |
| GitHub issue | Builder teams can turn protocol/data findings into backlog. |
| Linear/Jira | Enterprise/team workflow. |
| CSV/JSON export | Analysts and bots can ingest event runs. |
| Google Sheets append | Simple operations teams still live in sheets. |

### Tier 2 - Produce Artifacts

| Action | Use case |
|---|---|
| Wallet/entity dossier | Paid one-off report or Analyst credit. |
| Token/policy concentration report | Project due diligence and holder analytics. |
| Incident autopsy | Fork, double-spend, validation reject, exploit-like movement. |
| Daily personalized brief | Habit-forming Pro feature. |
| R notebook / Quarto report | Analyst and builder tier. |

### Tier 3 - Internal Agentic Maintenance

These are powerful, but should remain internal or enterprise-supervised.

| Action | Use case |
|---|---|
| Open adapter research package | Unknown script/pool/protocol activity crosses threshold. |
| Open decoder PR | A new DEX/NFT/lending adapter has enough fixtures. |
| Open data-quality PR | Raw labels, CIP-26 drift, coverage regression, or route bug. |
| Trigger backfill checklist | Operator-supervised only. |

This is where TabTabTab's coding-agent model directly translates: Kalxas
events can trigger internal code/research agents that improve Kalxas itself.
The public user sees a richer product later; the internal team gets event-driven
maintenance.

## Candidate Event Sources

### Already Grounded In The Repo

| Source | Existing surface | Product signal |
|---|---|---|
| Sentry block stream | `/v1/stream`, `ChainHubDO` | fork, rollback, propagation, chain lag |
| Mempool capture | `/v1/mempool`, `tx_id_seen`, `tx_body_seen`, `have_body` | pending tx, observed-unconfirmed tx, body availability |
| Pending DEX order overlay | `/v1/stream/pending-order` | pending/fill reconciliation watch runs |
| Deep-validator rejects | `tx-validation` routes and Telegram operator cron | suspicious/rejected tx alerts |
| DEX/CNT tables | `/v1/dex/*`, `/v1/cnt/*` | liquidity, volume, new pools, large trades, token concentration |
| Pool dimension data | `pool_dim`, `/v1/pools` | pool-attributed forks and performance alerts |
| bean-index facts | Rich HTTP, future Bean Query | wallet, asset, policy, datum, script, governance recipes |
| API health/status | `/v1/status`, coverage routes | internal data-quality and coverage regression agents |

### High-Value New Signals

| Signal | Trigger example | Why users pay |
|---|---|---|
| Large pending DEX order | order size or price impact over threshold | Real-time DeFi awareness without dashboard polling. |
| Pending order resolved | filled/cancelled/expired/rolled back | Closes the loop; not just a raw alert. |
| Treasury movement | watched stake/address/policy sends above threshold | Project/DAO monitoring. |
| Holder concentration shift | top holder bucket changes sharply | Project and analyst intelligence. |
| Liquidity cliff | DEX pool liquidity drops by N percent | Risk monitoring. |
| New protocol candidate | unknown script accumulates repeatable TVL/activity | Builder/operator edge. |
| Metadata drift | CIP-26/CIP-68 or ticker/name changes | Project monitoring and data-quality. |
| Fork with pool context | competing branches attributed to pools/sensors | SPO and network intelligence. |
| Validation anomaly | repeated rejects by script/policy/wallet cluster | Risk and protocol monitoring. |
| Governance event | proposal/vote/delegation changes for watchlist | DAO and SPO users. |

## Example Playbooks

### 1. Mempool Order Watch

User intent:

> Tell me when a pending order for this token is large enough to move the pool,
> then keep watching until it fills or disappears.

Flow:

1. `dex.order.pending` signal arrives.
2. Trigger filters by network, DEX, token/policy, size, and price impact.
3. Agent fetches pool state, recent trades, pending body, and route confidence.
4. Telegram thread posts the initial alert.
5. Durable watch re-checks for fill, spend, rollback, or expiry.
6. Thread updates with final status and receipt.

Paid value: real-time, stateful, source-backed DeFi monitoring.

### 2. Treasury Sentinel

User intent:

> Watch this project's treasury and tell our private group when something
> material happens.

Flow:

1. User saves public addresses/stake keys/policies.
2. Signals include large outgoing transfers, new inbound concentration,
   governance actions, liquidity moves, and metadata updates.
3. Agent groups events into a concise private-channel thread.
4. Weekly digest summarizes all material changes with exports.

Paid value: team monitoring without custody or wallet connection.

### 3. Fork Autopsy

User intent:

> When the network forks in a meaningful way, explain which pools/sensors saw
> what and what happened to transactions on the losing side.

Flow:

1. `chain.block.fork_seen` signal arrives.
2. Agent joins fork branches, pool attribution, sensor spread, winner/loser
   outcome, and affected tx ids.
3. Output is a public/private incident page plus Telegram summary.

Paid value: unique sentry-derived network intelligence.

### 4. Protocol Birth Detector

User intent:

> Tell us when a new Cardano protocol appears to be attracting activity before
> dashboards know how to decode it.

Flow:

1. Unknown script credential accumulates repeated UTxOs/trades/metadata.
2. Agent clusters examples and produces a candidate protocol dossier.
3. Internal mode opens a research issue with fixtures.
4. Later internal agent can open a decoder PR, gated by tests and review.

Paid value: Kalxas becomes early to new protocols, and customers can sponsor
adapter coverage.

### 5. Data Quality Agent

User intent:

> Keep Kalxas trustworthy.

Flow:

1. Coverage, route, label, or freshness regression appears.
2. Agent opens an internal issue with failing public evidence commands.
3. If the fix is mechanical, a coding agent opens a PR with tests.
4. Human merges/deploys; the original run closes when public evidence passes.

Paid value: not user-facing at first, but it compounds product quality.

## Product UX

### Telegram First

Telegram should be the first user-facing action surface because the existing
bot PRD already covers payments, entitlements, private-channel delivery, and
support. It also fits the "reply in thread to steer the run" model.

Core Telegram commands:

- `/watch wallet <address_or_stake>`
- `/watch asset <policy.asset>`
- `/watch dex <pair_or_policy>`
- `/watch pool <pool_id>`
- `/watch governance <drep_or_proposal>`
- `/playbooks`
- `/runs`
- `/brief`
- `/explain <tx_or_run_id>`
- `/receipt <run_id>`

### Web/API Second

The web product should add:

- event inbox;
- playbook builder;
- watchlist management;
- receipts and reports;
- action destination setup;
- quota and entitlement view.

Builder APIs:

- `GET /v1/signals/catalog`
- `POST /v1/playbooks`
- `GET /v1/runs`
- `GET /v1/runs/:id`
- `GET /v1/runs/:id/receipt`
- `POST /v1/webhooks/:id/test`

### Email As Digest, Not Hot Path

Email is valuable for daily briefs, weekly reports, invoices, and enterprise
audit trails. It is a weaker first hot-alert channel because deliverability,
latency, and inbox overload work against real-time event handling.

## Architecture

### Split The Hot Path From The Agent Path

Do not put agent execution inside the existing sentry API hot path.

Recommended shape:

```text
Kalxas sources
  sentry stream / ClickHouse / bean-index / mempool / status
        |
        v
Signal normalizer
  typed event ids, dedupe keys, source pointers, confidence
        |
        v
Playbook matcher
  deterministic filters, entitlements, budgets, debounce
        |
        v
Run queue
  durable state, retry, watch schedules
        |
        v
Agent runner
  bounded recipes + LLM/tool calls + receipts
        |
        v
Action adapters
  Telegram, email, webhook, reports, issues, PRs
```

The signal normalizer and playbook matcher should be deterministic. The agent
only sees a narrowed, authorized task.

### Suggested Repo Shape

First user-facing implementation can extend the Telegram bot service:

```text
cloud/telegram-intel-bot-cf/
```

But the durable run and agent logic should be separable:

```text
cloud/kalxas-signal-agent-cf/      # API edge, playbooks, webhooks, Telegram bridge if CF fits
services/kalxas-agent-runner/      # slower jobs, reports, LLM calls, durable watches
```

If Cloudflare Worker limits are awkward for long-running investigation or
report generation, keep Cloudflare as the webhook/action edge and run the
agent runner as a JVM/Node service near ClickHouse. The existing
`cloud/sentry-api-cf` Worker should remain a read-only public/API surface, not
the product automation engine.

### State Stores

Minimum product state:

- account/user/org;
- watchlist selectors;
- playbook definitions;
- action destinations;
- entitlement capabilities and quotas;
- run state;
- receipt object pointers;
- delivery log;
- webhook idempotency keys;
- human approval decisions.

Receipts and large reports should go to object storage. Run metadata should go
to a queryable operational store. Source truth remains ClickHouse/R2/bean-index,
not the agent transcript.

### Playbook Definition Sketch

```json
{
  "name": "large-pending-dex-order",
  "trigger": {
    "signal": "dex.order.pending",
    "network": "mainnet",
    "where": {
      "asset": "policy.asset",
      "estimated_price_impact_bps": { "gte": 75 },
      "confidence": { "gte": "medium" }
    }
  },
  "context": [
    "dex.pending_order_context",
    "dex.pool_depth",
    "wallet.counterparty_summary",
    "recent_trades_1h"
  ],
  "durable_until": "filled_or_expired_or_2h",
  "actions": [
    { "type": "telegram.thread", "destination": "team-alerts" },
    { "type": "receipt.store" }
  ],
  "mode": "autopilot",
  "budget": {
    "max_query_ms": 5000,
    "max_followups": 24,
    "max_agent_tokens": "tier_default"
  }
}
```

## Agent Modes

| Mode | Behavior | Default audience |
|---|---|---|
| Notify-only | Deterministic alert, no LLM summary | Free/low-cost alerts. |
| Draft | Agent prepares output but waits for approval | Teams and sensitive reports. |
| Autopilot | Agent delivers within strict playbook limits | Pro/Analyst routine monitoring. |
| Operator-supervised | Internal actions can open issues/PRs but not deploy | Kalxas maintenance. |

Avoid naming the user-facing mode "yolo." Use "Autopilot" for product copy and
keep the safety model explicit.

## Guardrails

### Product Safety

- No custody, private keys, wallet signing, transaction building, transaction
  submission, swap execution, copy-trading, or investment advice.
- All trading-adjacent outputs are read-only observations with confidence and
  provenance.
- Free users can receive delayed/cached intelligence where real-time delivery
  has MEV or cost sensitivity.
- Paid real-time intelligence must still avoid prescriptive buy/sell copy.

### Agent Safety

- Treat on-chain metadata, website content, token names, and social text as
  untrusted data. Escape it and never allow it to become instructions.
- Agents cannot call arbitrary URLs by default; actions are allowlisted.
- Secrets are injected only into action adapters and never placed in model
  context.
- Every agent run has a budget, timeout, retry policy, and idempotency key.
- Webhook callbacks must be signed and replay-protected.
- Human approval is required for internal PRs that change production code,
  backfills, deploys, billing changes, refunds, or entitlement overrides.

### Query Safety

- Use saved recipes and allowlisted SQL/builders before free-form queries.
- Every recipe needs indexed anchors, limits, explain output, freshness, and
  chain point.
- Entitlements grant recipe access and quota; they do not relax query safety.

## Monetization

Event agents fit the existing Kalxas monetization plans.

### Free

- 3-5 watchlist items.
- Delayed or cached alerts.
- Daily brief.
- Summary-only receipts.
- Limited `/explain` commands.

### Pro

- Real-time Telegram alerts.
- 25-50 watchlist items.
- Mempool and DEX playbooks.
- Daily personalized brief.
- Basic durable watches.
- Monthly report credits.

### Analyst

- More watchlist items.
- Advanced wallet/entity/policy reports.
- CSV/JSON exports.
- Webhook actions.
- Higher query and report budgets.
- Longer durable watches.

### Team

- Shared watchlists.
- Private Telegram/Slack/Discord channels.
- Webhooks and API callbacks.
- Incident dossiers.
- Entitlement admin.
- Audit trail and receipts.

### Builder / Enterprise

- Custom playbooks.
- Protocol discovery.
- Adapter sponsorship.
- Higher rate limits.
- Data licensing and SLA.
- Internal issue/PR generation for sponsored adapters, still human-reviewed.

Tokenized passes can grant credits, watch slots, report credits, private
channels, beta playbooks, or builder access. They should not grant unlimited
agent runs or unbounded query access.

## MVP

### MVP 0 - Internal Signal Runner

Goal: prove the run model without user accounts.

- Consume a small set of existing signals:
  - deep-validator rejects;
  - pending DEX order overlay;
  - public route/status regression;
  - raw-label/CIP-26 quality regression.
- Create run records and receipts.
- Deliver to one internal Telegram chat.
- Add idempotency and dedupe.

Success: Kalxas operators receive fewer raw alerts and more handled
investigations.

### MVP 1 - Telegram Watchlists

Goal: user-facing paid alert loop.

- Implement Telegram commands for watchlists and playbook templates.
- Start with wallet/address, asset/policy, DEX pending order, and daily brief.
- Store entitlements, watchlist slots, and delivery logs.
- Use deterministic summaries first; agent summary only for report/detail.

Success: users save watchlists and rely on Telegram for daily/real-time
monitoring.

### MVP 2 - Receipts And Reports

Goal: make agentic output trustable.

- Generate receipt pages for every delivered run.
- Add wallet/policy/token/pending-order report templates.
- Attach source ids, query plans, freshness, and confidence.
- Add `/receipt <run_id>` and `/explain <tx_or_run_id>`.

Success: users can verify alerts without re-running the investigation.

### MVP 3 - Webhooks And Team Actions

Goal: make Kalxas useful to builders and teams.

- Add signed outgoing webhooks.
- Add email digest.
- Add shared team destinations.
- Add run API.
- Add failure/retry visibility.

Success: external systems can use Kalxas as a Cardano event source.

### MVP 4 - Internal Adapter Agents

Goal: make Kalxas improve itself from its own events.

- Unknown protocol/script threshold triggers a research package.
- Data-quality regression opens an issue.
- Mechanical fix candidates can open PRs in a feature worktree with tests and
  receipts.

Success: protocol coverage and data quality improve from observed chain
events.

## First Playbook Catalog

Ship curated templates before a general builder.

| Template | Trigger | Output |
|---|---|---|
| Large wallet movement | watched address/stake sends or receives over threshold | Telegram alert + receipt |
| Asset whale movement | token holder moves over threshold | alert + holder context |
| Pending DEX order | pending order for watched asset/pair | thread with follow-up until resolved |
| Liquidity cliff | pool liquidity changes sharply | alert + pool/trade context |
| New pair | watched asset appears in a new pool | alert + pool details |
| Token concentration shift | holder distribution changes | daily/weekly report |
| Treasury sentinel | watched treasury material movement | team thread + weekly digest |
| Governance watch | proposal/vote/delegation event | digest or alert |
| Fork watch | meaningful fork with pool context | incident summary |
| Validation anomaly | repeated rejects by script/policy/wallet cluster | risk/investigation report |
| Data freshness watch | Kalxas route/status/coverage regression | internal operator alert |
| Unknown protocol candidate | unknown scripts with repeat activity | internal research package |

## Why This Is Defensible

Generic agent platforms compete on workflow glue. Kalxas should not compete
there first.

Kalxas has differentiated input:

- sentry fleet observations;
- mempool body capture;
- pending-order overlays;
- ClickHouse history;
- bean-index facts;
- Cardano-specific DEX/CNT decoders;
- pool/fork/propagation intelligence;
- evidence and provenance.

The product moat is not "we can send Telegram messages." It is "Kalxas knows
what happened on Cardano, can keep watching until it resolves, and can prove
the answer."

## Open Questions

- Which signals are safe and valuable enough for real-time paid delivery versus
  delayed/digest delivery?
- Should the first user-facing playbooks run entirely from Cloudflare, or does
  report generation need a long-running runner immediately?
- What is the minimum receipt shape users trust?
- How should watchlist privacy be stored and exposed to support staff?
- How much agent summarization is useful before users prefer deterministic
  templates?
- Should Slack/Discord come before email for team workflows?
- Should protocol adapter sponsorship be sold as a Builder/Enterprise add-on
  or kept internal until the workflow is reliable?

## Next Safe Move

Build MVP 0 as an internal signal runner:

1. Define a minimal `Signal`, `Playbook`, `Run`, `Receipt`, and `Action` JSON
   contract.
2. Start with one existing production event: deep-validator reject alerting or
   pending-order overlay.
3. Replace the current one-way Telegram operator alert with a run record and
   receipt-backed message.
4. Keep all user-facing monetization out of the first patch.
5. After one week of internal runs, promote the best two playbooks to the
   Telegram bot MVP.
