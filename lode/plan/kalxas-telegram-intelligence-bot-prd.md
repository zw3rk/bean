---
type: PRD
title: "kalxas Telegram intelligence bot - Stars monetization and alert delivery"
status: draft
created: 2026-07-01
owners:
  - kalxas
---

# kalxas Telegram intelligence bot - Stars monetization and alert delivery

## Decision

Build a Telegram bot as the fastest distribution, payment, alerting, and
entitlement surface for the Kalxas/Cardano read-only intelligence platform.

The bot must monetize access to information, not custody, swaps, signing,
transaction submission, wallet permissions, or investment advice.

Product split:

- Telegram bot: distribution, payments, private-channel access, alerts,
  report delivery, usage limits, support, and entitlement gates.
- Intelligence platform: chain data, indexes, scoring, entity labels, reports,
  APIs, exports, and compute-heavy analysis.

The strongest framing is not "a Telegram bot that sells Cardano alerts." It is
"a Cardano intelligence network where Telegram is the fastest interface for
discovery, alerts, payments, and daily retention."

## Current Local Grounding

The repo already has a read-only public sentry API in
`cloud/sentry-api-cf/src/worker.ts`. It serves ClickHouse-backed observatory
routes such as `/v1/chain`, `/v1/mempool`, `/v1/tx-validation`, `/v1/dex/*`,
`/v1/cnt/*`, and `/mcp`, and it is explicitly positioned as a read-only edge
facade over sentry/indexer data.

There is already one Telegram integration, but only for operator alerting:
`cloud/sentry-api-cf/src/worker.ts` posts deep-validator reject alerts to a
configured chat when `TELEGRAM_BOT_TOKEN` and `TELEGRAM_CHAT_ID` are set. That
path is best-effort, one-way, and not an end-user bot.

There is no current module for:

- Telegram webhook ingestion.
- User identity and entitlement storage.
- Telegram Stars invoices.
- Subscription lifecycle.
- Paid report delivery.
- Per-user watchlists.
- User-facing support/refund workflow.

The bot should therefore be a new product/service layer that consumes the
existing APIs and future intelligence surfaces. It should not be implemented
inside the live indexer hot path.

Recommended initial location:

```text
cloud/telegram-intel-bot-cf/
```

Alternative if Cloudflare Worker limits become awkward for report scheduling:

```text
services/telegram-intel-bot/
```

with the Worker kept as the Telegram webhook edge and a backend worker handling
reports and alert fanout.

## External Platform Facts Reviewed

Reviewed on 2026-07-01 against official Telegram documentation:

- Telegram's digital goods/services path for bots and mini apps is Telegram
  Stars, using currency tag `XTR`.
- The required payment flow is invoice -> `pre_checkout_query` ->
  `answerPreCheckoutQuery` -> `successful_payment` -> store
  `telegram_payment_charge_id` -> deliver the digital service.
- `pre_checkout_query` must be answered quickly; the official guide states the
  bot has 10 seconds before Telegram cancels the transaction.
- `successful_payment` includes `subscription_expiration_date`, `is_recurring`,
  `is_first_recurring`, `invoice_payload`, and
  `telegram_payment_charge_id` for recurring payments.
- The Bot API exposes `getStarTransactions`, `refundStarPayment`, and
  `editUserStarSubscription`.
- Subscription support for Stars currently uses Telegram subscription invoices;
  the Bot API changelog records 30-day Stars subscriptions and a 10,000 Stars
  cap per subscription period.
- Bots selling digital goods must support payment issue handling, including
  `/paysupport`; refunds are handled through `refundStarPayment`.
- Bot Star proceeds, refunds, chargebacks, affiliate commissions, paid
  broadcast costs, VAT, app-store/payment-provider fees, and regional effects
  must not be modeled as a fixed universal USD conversion.
- Telegram paid broadcasts can raise bot send throughput above the default
  broadcast limit, but each paid broadcast message consumes Stars from the bot
  balance. This must be treated as delivery cost, not free infrastructure.

References:

- Telegram Bot Payments API for Digital Goods and Services:
  <https://core.telegram.org/bots/payments-stars>
- Telegram Bot API:
  <https://core.telegram.org/bots/api>
- Telegram Bot API changelog:
  <https://core.telegram.org/bots/api-changelog>
- Telegram BotNews:
  <https://t.me/s/botnews>

## Product Thesis

Users will pay for timely, explainable, actionable chain intelligence when it is
delivered where they already coordinate: Telegram.

The product should not sell generic "data access" first. It should sell
packaged intelligence primitives:

- Real-time watchlists.
- Wallet/entity reports.
- Token/policy/NFT concentration reports.
- Treasury monitors.
- Whale/risk alerts.
- API/webhook access.
- Exportable evidence.

The bot should be used to create habit and urgency. The data engine should
remain independently useful through web/API/R/Datalog interfaces.

## Goals

- Launch a Telegram-native freemium funnel for Cardano intelligence.
- Sell subscriptions and one-time reports using Telegram Stars for in-Telegram
  digital goods.
- Gate paid commands, alert slots, exports, private channels, API keys, and
  reports through a durable entitlement store.
- Keep all product behavior read-only and non-custodial.
- Convert teaser intelligence into watchlists, reports, and paid tiers.
- Provide a path from consumer users to Analyst and Team/B2B plans.
- Track contribution margin by command, tier, report type, and alert delivery
  cost.

## Non-Goals

- No custody.
- No seed phrase/private-key handling.
- No wallet connection requirement.
- No transaction signing or submission.
- No swap/trade execution.
- No "copy this whale" trading product.
- No guaranteed alpha, guaranteed profit, or investment advice.
- No crypto payments inside Telegram for digital goods.
- No raw SQL or unbounded query access from Telegram commands.
- No dependency on Telegram for the core data platform.

## Positioning

Use:

- "Read-only on-chain intelligence."
- "No seed phrases."
- "No private keys."
- "No custody."
- "No trade execution."
- "No wallet permissions."
- "Public blockchain data plus proprietary analytics."
- "Not financial advice."

Avoid:

- "Guaranteed alpha."
- "Buy/sell signals."
- "Copy this whale."
- "Guaranteed profit."
- "Insider intelligence."
- "Investment advice."

Safer public copy:

> Kalxas helps users monitor Cardano chain activity, understand wallet and
> entity behavior, and receive real-time intelligence alerts from public
> blockchain data.

## Personas

### Casual Cardano User

Wants quick answers and interesting daily intelligence. Likely starts free,
occasionally buys a one-time report, and may convert to Pro after watchlist
habit forms.

### Active Cardano User

Tracks wallets, stake keys, policies, tokens, NFT collections, pools, and large
movements. Primary Pro subscriber.

### Trader / Researcher / NFT or Project Analyst

Needs historical lookback, exports, holder concentration, entity labels,
advanced filters, and report generation. Primary Analyst subscriber.

### Project / DAO / Treasury Operator

Needs treasury monitoring, holder analytics, governance/delegation monitoring,
private alert groups, weekly reports, and API/webhook delivery. Primary Team
customer.

### Builder / Integrator

Wants small API/webhook access from a known intelligence source. Starts through
Telegram, graduates to API licensing.

## Product Layers

### Free Layer

Purpose: acquisition, habit, and proof of value.

Commands:

- `/start`
- `/pricing`
- `/brief`
- `/wallet <address_or_stake_key>`
- `/asset <asset_id>`
- `/policy <policy_id>`
- `/top`
- `/whales`
- `/terms`
- `/paysupport`

Limits:

- 5 lookups per day.
- Delayed or cached data where appropriate.
- No persistent watchlists.
- No exports.
- No real-time alerts.
- Summary-only reports.

Free responses should include one contextual paid action:

- "Unlock full wallet cluster analysis."
- "Add this policy ID to a watchlist."
- "Get real-time whale alerts."
- "Export the report."
- "Track this treasury."

### Pro Layer

Purpose: recurring consumer revenue.

Features:

- 25 watchlist items.
- Real-time Telegram alerts.
- Wallet and stake-key monitoring.
- Token/policy monitoring.
- Whale movement alerts.
- Daily personalized brief.
- 250 lookups per day.
- Basic paid report discounts or monthly report credits.

Target pricing:

- Start around the equivalent of USD 19-49/month.
- Express actual in-bot prices in Stars, not USD.
- Keep Star prices configurable because net proceeds and regional purchase
  economics vary.

### Analyst Layer

Purpose: high-ARPU power-user revenue.

Features:

- 250+ watchlist items.
- Advanced wallet/entity reports.
- Holder concentration reports.
- NFT/project intelligence.
- CSV/PDF exports.
- Historical lookback.
- Alert filtering.
- Priority report generation.
- API-lite access.

Target pricing:

- Equivalent of USD 99-199/month.
- Respect the Stars subscription-period cap. If the desired price exceeds the
  cap or if invoice complexity becomes high, sell Analyst through web/B2B
  billing and grant Telegram entitlement from the backend.

### Team / Desk Layer

Purpose: B2B revenue and customer proof.

Features:

- Multi-seat access.
- Shared watchlists.
- Private Telegram group integration.
- API/webhook access.
- Custom labeling.
- Treasury monitoring.
- Weekly intelligence report.
- SLA/support.
- Custom dashboards.

Billing:

- Monthly or annual invoice outside Telegram for contracts.
- Telegram bot grants seats, private-channel access, and support workflow.
- Do not attempt to force large B2B contracts into the Stars subscription cap.

## Revenue Streams

### A. Monthly Subscriptions

Primary recurring revenue.

Initial packaging:

| Tier | Customer | Product |
| --- | --- | --- |
| Free | Casual users | Daily brief, limited lookups, delayed alerts |
| Pro | Active Cardano users | Watchlists, real-time alerts, deeper reports |
| Analyst | Researchers and project analysts | Historical analysis, exports, labels |
| Team / Desk | Projects, DAOs, funds, tooling companies | Shared monitoring, API/webhooks, support |

Implementation rule:

- Launch only Free + Pro + one Analyst tier at first.
- Keep tiers in a server-side product catalog so pricing can change without a
  code deploy.

### B. Usage-Based Paid Reports

Good for non-subscribers and naturally compute-heavy work.

Report SKUs:

- Deep wallet intelligence report.
- Project holder concentration report.
- NFT collection risk report.
- Treasury movement report.
- Whale/entity report.
- Token launch forensic report.
- 90-day historical activity export.

Example flow:

```text
User: /wallet addr1...
Bot: Basic summary is free.
     Full report includes funding history, related wallets, token exposure,
     large counterparties, risk flags, and 90-day behavior.
     [Unlock report]
```

The report is generated only after `successful_payment` or an active plan with
available report credits.

### C. Alert Credits

Useful where infrastructure cost scales with usage.

Credit SKUs:

- 10 alert slots.
- 50 alert slots.
- 500 webhook events.
- 1,000 API lookups.
- Premium real-time delivery.

Rules:

- Subscriptions include baseline quotas.
- Credits extend quotas without changing tier.
- Expiration and rollover must be explicit in `/pricing` and `/terms`.

### D. B2B Intelligence/API Licensing

Likely highest lifetime value.

Products:

- Project intelligence package.
- Treasury dashboard.
- Holder segmentation.
- Governance/delegation monitoring.
- Custom risk feed.
- White-label Telegram intelligence bot.
- API export subscription.

Example package:

```text
$1,000/month target:
holder analytics, treasury alerts, whale tracking,
weekly report, API/webhooks, and private Telegram bot/group access.
```

Telegram is the demo, alert, and support interface; the contract value comes
from the intelligence platform.

### E. Optional Cardano-Native Access Passes

The Telegram bot should recognize future tokenized pass entitlements from
[Kalxas tokenized access passes](kalxas-tokenized-access-passes-prd.md), but it
should not sell crypto/NFT access products inside Telegram bot flows.

Rules:

- In-Telegram digital goods stay on Telegram Stars and `XTR`.
- NFT/pass minting, purchase, sponsorship, or transfer flows happen through a
  separate web/wallet flow with explicit terms.
- The bot can show pass status, explain included credits, deliver alerts, grant
  private-channel access, and route support after the backend entitlement
  service has verified pass ownership.
- A tokenized pass is only one entitlement source. Stars subscriptions, paid
  reports, fiat invoices, enterprise contracts, manual support grants, and
  sponsored passes must all resolve through the same server-side entitlement
  and credit ledger.
- Pass ownership must not bypass Telegram bot command limits, Datalog query
  guards, report cost controls, or API rate limits.

## High-Converting Paid Products

### Wallet Intelligence Report

Promise:

> Explain this wallet: what it is, what it interacts with, and what changed.

Includes:

- Funding source.
- Activity timeline.
- Counterparties.
- Token/NFT exposure.
- Known labels.
- Related addresses.
- Suspicious behavior indicators.
- Recent changes.

### Project Holder Intelligence

For Cardano tokens and NFT collections.

Includes:

- Top holders.
- Concentration.
- New/old holders.
- Whale changes.
- Distribution shifts.
- Exchange/DEX exposure.
- Mint/burn activity.
- Wallet cohort behavior.

### Treasury Monitor

For DAOs and projects.

Includes:

- Incoming/outgoing treasury movement.
- Counterparty summaries.
- Large transfers.
- Stablecoin/ADA/token balance changes.
- Weekly digest.
- Telegram alert channel.

### Whale/Risk Alerts

For traders and researchers.

Includes:

- Large ADA movement.
- Token whale buy/sell movement, carefully worded as observed movement rather
  than trade recommendation.
- NFT sweep alerts.
- Wallet cluster changes.
- Suspicious minting.
- Sudden holder concentration changes.

### API/Webhook Access

For builders.

Example endpoints or products:

- `/wallet-score`
- `/asset-risk`
- `/holder-distribution`
- `/whale-events`
- `/policy-activity`
- `/treasury-alerts`

## Bot UX

The bot should feel like a command center, not a generic chat assistant.

Commands:

```text
/start
/pricing
/brief
/wallet <address_or_stake_key>
/asset <asset_id>
/policy <policy_id>
/watch <address_or_policy_or_asset>
/unwatch <item>
/alerts
/report <wallet_or_policy>
/treasury <project>
/whales
/api
/terms
/paysupport
```

Inline buttons:

- Unlock full report.
- Add to watchlist.
- Upgrade to Pro.
- Buy alert credits.
- Export CSV.
- Open API docs.
- Contact support.

Interaction rules:

- Every paid action must show price, deliverable, and entitlement effect before
  invoice creation.
- Every report must state data freshness, lookback, and completeness caveats.
- Every alert setup must state trigger conditions and delivery guarantees.
- Avoid natural-language ambiguity around investment advice.

## Telegram Payment Flow

### Subscription Purchase

1. User sends `/pricing` or taps an upgrade prompt.
2. Bot renders plan cards.
3. User selects Pro or Analyst.
4. Bot creates a Stars invoice with currency `XTR` and a signed payload:

```json
{
  "kind": "subscription",
  "sku": "pro_monthly",
  "telegram_user_id": 123456789,
  "nonce": "..."
}
```

5. Telegram sends `pre_checkout_query`.
6. Bot verifies payload, SKU, current product price, and user eligibility.
7. Bot approves using `answerPreCheckoutQuery`.
8. Telegram sends `successful_payment`.
9. Backend idempotently stores the payment and charge id.
10. Backend creates or extends entitlement.
11. Bot confirms the plan, quota, expiration, and next useful action.

### One-Time Report Purchase

1. User requests a report.
2. Bot shows free teaser and paid report scope.
3. User pays Stars invoice.
4. `successful_payment` creates a report job.
5. Report worker generates summary, evidence links, CSV/PDF if enabled.
6. Bot sends the report or a private access link.
7. Report artifact is stored with an expiry and audit metadata.

### Refund Flow

1. User runs `/paysupport`.
2. Bot opens a support flow with purchase selector.
3. Operator or automated policy marks refund approved/denied.
4. Backend calls `refundStarPayment` for approved refunds.
5. Entitlement is reduced or canceled according to terms.
6. Star ledger sync observes the refund transaction.

## Entitlement Model

Every premium command checks entitlement before doing expensive work.

Core entitlement fields:

| Field | Example |
| --- | --- |
| telegram_user_id | `123456789` |
| plan | `pro` |
| status | `active` |
| current_period_end | `2026-08-01T00:00:00Z` |
| max_watchlists | `25` |
| max_queries_per_day | `250` |
| report_credits | `1` |
| alert_credits | `100` |
| source | `telegram_stars` |
| charge_id | Telegram payment charge ID |

Checks for `/watch addr1...`:

- Is the user known?
- Is the plan active?
- Does the plan allow wallet alerts?
- Is the watchlist below limit?
- Is the target valid?
- Is the target already watched?
- Has the user hit a rate limit?

## Data Model

Do not store entitlements in ClickHouse. ClickHouse is analytics/event storage,
not the source of truth for paid access.

Recommended transactional store:

- Cloudflare D1 for MVP if the bot is a Cloudflare Worker.
- PostgreSQL if Team/B2B and support operations require richer back-office
  workflows.

Tables:

```text
telegram_users
  telegram_user_id primary key
  username
  first_seen_at
  last_seen_at
  locale
  status

products
  sku primary key
  kind
  title
  stars_price
  subscription_period_seconds
  active
  plan_grant_json

invoices
  invoice_id primary key
  telegram_user_id
  sku
  payload
  stars_amount
  status
  created_at
  expires_at

payments
  telegram_payment_charge_id primary key
  telegram_user_id
  sku
  invoice_payload
  stars_amount
  status
  successful_payment_json
  paid_at

entitlements
  telegram_user_id
  plan
  status
  current_period_start
  current_period_end
  quota_json
  source
  updated_at

usage_counters
  telegram_user_id
  day
  command
  count
  estimated_cost_units

watchlists
  id primary key
  telegram_user_id
  target_type
  target_id
  filters_json
  status
  created_at

alert_events
  id primary key
  watchlist_id
  trigger_key
  event_hash
  delivered_at
  delivery_status
  telegram_message_id

report_jobs
  id primary key
  telegram_user_id
  report_type
  target
  status
  cost_estimate_json
  artifact_uri
  created_at
  completed_at

star_ledger
  transaction_id primary key
  amount
  nanostar_amount
  source_json
  receiver_json
  transaction_at
```

## Architecture

### Components

```text
Telegram
  -> bot webhook Worker
  -> entitlement DB
  -> product catalog
  -> report queue
  -> alert scheduler/matcher
  -> Kalxas sentry API / indexer APIs / ClickHouse read-only
  -> R2 report artifacts
  -> Telegram message delivery
```

### Bot Webhook Worker

Responsibilities:

- Verify webhook secret.
- Parse Telegram updates.
- Route commands and callback queries.
- Create invoices.
- Answer pre-checkout queries within Telegram's deadline.
- Persist `successful_payment` idempotently.
- Check entitlements before premium commands.
- Enqueue report jobs.
- Enqueue alert/watchlist mutations.
- Provide `/terms`, `/support`, and `/paysupport`.

### Report Worker

Responsibilities:

- Execute bounded report recipes.
- Call existing read-only APIs and future Datalog recipes.
- Generate Markdown summary.
- Optionally generate CSV/PDF artifact.
- Store artifacts in R2 with expiry.
- Send completed report to Telegram.

### Alert Matcher

Responsibilities:

- Poll or subscribe to sentry/indexer events.
- Match watchlist targets.
- Deduplicate by event hash and watchlist id.
- Apply user filters and tier limits.
- Send alerts respecting Telegram limits and user quiet hours.
- Track delivery cost including paid broadcasts if enabled.

### Admin/Support Console

MVP can be CLI or protected endpoint.

Required actions:

- Look up user and plan.
- Grant/revoke entitlement.
- Issue refund.
- Mark support ticket status.
- Replay failed delivery.
- Inspect invoice/payment payload.
- Export revenue metrics.

## Data Sources

Initial surfaces:

- `cloud/sentry-api-cf` REST endpoints for chain, mempool, validation, DEX, CNT,
  pools, diffusion, forks, and block/tx detail.
- Read-only ClickHouse for internal report workers where REST cannot express the
  needed query.
- `bean-index` Rich/Kupo/Ogmios/UtxoRPC surfaces for local/private deployments.

Future surfaces:

- Guarded Datalog recipes from
  `lode/plan/bean-index-datalog-interface-prd.md`.
- `kalxr` report notebooks and analyst workflows from
  `lode/plan/bean-index-r-interface-prd.md`.

## Launch Packaging

### Free

- Daily Cardano brief.
- Limited wallet/token/policy lookup.
- Top whale moves.
- Delayed teaser alerts.
- Public intelligence channel.

### Pro

- Watchlists.
- Real-time Telegram alerts.
- Wallet/stake-key/token/policy monitoring.
- Whale alerts.
- Daily personalized brief.
- Higher lookup limit.

### Analyst

- Larger watchlists.
- Advanced wallet/entity reports.
- Holder concentration.
- NFT/project intelligence.
- Historical lookback.
- CSV/PDF exports.
- Priority queue.
- API-lite.

### Team / Desk

- Shared watchlists.
- Private group integration.
- API/webhooks.
- Custom labels.
- Treasury monitoring.
- Weekly intelligence reports.
- SLA/support.

## Metrics

Product metrics:

- Free users.
- Activated users.
- Free-to-paid conversion.
- Paid subscribers.
- One-time report purchases.
- Watchlists created.
- Alerts delivered.
- Commands used by tier.
- Report teaser conversion.
- Churn.
- Refund rate.
- Support tickets per 100 payments.

Revenue metrics:

- Gross Stars received.
- Refunds.
- Chargebacks observed through Star ledger.
- Affiliate payouts.
- Paid broadcast Stars spent.
- Estimated infrastructure cost.
- Estimated LLM/report-generation cost.
- Contribution margin by tier.
- Contribution margin by report SKU.
- API/webhook revenue.

Do not hardcode one universal USD conversion. Store Stars as the accounting
primitive and compute fiat-equivalent reporting with an explicit dated
conversion source.

## Compliance and Trust Requirements

Required before live payments:

- `/terms` command.
- `/paysupport` command.
- Refund policy.
- Privacy policy.
- No-custody/no-key/no-trading positioning in onboarding.
- Explicit "not financial advice" copy in reports.
- Payment support process that tells users Telegram support cannot resolve
  purchases made through the bot.
- Durable payment backups.
- Idempotent payment fulfillment.
- Audit log for entitlement changes.

Forbidden copy:

- Guaranteed profit.
- Guaranteed alpha.
- Buy/sell recommendations.
- Insider information.
- Certainty around entity identity when labels are inferred.

## Security Requirements

- Store Telegram bot token only as a secret.
- Use webhook secret path or Telegram secret token verification.
- Never log full bot token or invoice payload secrets.
- Sign invoice payloads with HMAC or equivalent.
- Idempotently process `successful_payment` by
  `telegram_payment_charge_id`.
- Require product catalog price match at pre-checkout.
- Reject stale or unknown invoice payloads.
- Rate-limit free and paid commands.
- Keep raw SQL unavailable to Telegram users.
- Redact user identifiers in public logs.
- Separate support/admin privileges from bot runtime token.

## Query Cost Controls

Every command must have a cost class:

- Free cached lookup.
- Free bounded live lookup.
- Paid bounded report.
- Analyst deep report.
- Team/custom report.

Rules:

- Free commands must not trigger large scans.
- Paid reports must show estimated delivery time.
- Expensive jobs must go through a queue.
- Alerts must be deduplicated before delivery.
- Report generation must cap lookback, rows, artifacts, and LLM tokens.
- Team custom work must be scoped outside the Telegram command path.

## Critical Review

### What Makes Sense

The proposed model is directionally strong because it monetizes the exact thing
the platform can defensibly provide: timely read-only intelligence. Telegram
adds distribution, daily retention, payments, shareability, and alert delivery
without requiring wallet trust.

Paid reports are especially good early because they align user value with
compute cost. Subscriptions are the retention engine. Team/API licensing is
likely the largest long-term revenue, but it should be validated after consumer
and analyst workflows prove which intelligence primitives users actually value.

### What Needs Tightening

Do not over-index on Telegram Stars as the whole business model. Stars are the
right path for in-Telegram digital goods, but Team/Desk contracts, enterprise
API, and custom monitoring should stay billable outside Telegram with Telegram
entitlements granted by the backend.

Do not sell "signals." Sell monitoring, explainability, risk context, and
evidence. The difference matters for user trust, liability, and brand quality.

Do not make a conversational AI bot the first product. Start with deterministic
commands, structured report templates, and explainable data provenance. AI
summaries can sit on top of generated evidence once report data is trustworthy.

Do not let paid users create arbitrary expensive queries. The Datalog PRD's
guarded-query model and saved recipes are the right future fit.

### Main Risks

- Telegram platform dependency and changing Stars economics.
- Regional price/net-proceeds variance.
- Refund/chargeback edge cases reducing entitlement/accounting accuracy.
- User expectation that alerts imply trade advice.
- Alert spam, quiet-hour violations, and Telegram delivery limits.
- Query costs exceeding subscription revenue for heavy users.
- Entity labels being inferred and misunderstood as confirmed identity.
- Public reports leaking sensitive operational conclusions about projects before
  labels are verified.
- LLM summary hallucination if summaries are not evidence-grounded.

### Product Verdict

Proceed, but start narrow:

1. Free brief and bounded lookups.
2. One-time paid wallet/token reports.
3. Pro watchlists and real-time alerts.
4. Analyst exports and historical reports.
5. Team/B2B packages after the first repeatable paid use cases are proven.

The first release should prove willingness to pay for intelligence, not build
every monetization path at once.

## Implementation Plan

### Phase 0 - Legal, Copy, and Product Catalog

Deliverables:

- `/terms` text.
- `/paysupport` flow.
- Refund policy.
- Privacy policy.
- Product catalog schema.
- No-custody/not-financial-advice copy.
- Initial SKUs: `pro_monthly`, `wallet_report`, `policy_report`.

Acceptance:

- Payment flow cannot go live without terms/support/refunds.
- Product copy contains no guaranteed-profit or buy/sell language.

### Phase 1 - Bot Shell and Free Commands

Deliverables:

- New bot service skeleton.
- Telegram webhook verification.
- `/start`, `/pricing`, `/brief`, `/wallet`, `/asset`, `/policy`,
  `/terms`, `/paysupport`.
- Free usage counters.
- Calls to existing public sentry/indexer APIs.

Acceptance:

- Bot can serve bounded free lookups without paid infrastructure.
- Free user limits are enforced.
- Teaser prompts point to inactive payment buttons until Phase 2.

### Phase 2 - Stars Payments and Entitlements

Deliverables:

- `sendInvoice` integration with `XTR`.
- `pre_checkout_query` verification and approval.
- Idempotent `successful_payment` processing.
- Entitlement table.
- Payment ledger.
- Refund support via `refundStarPayment`.
- Star transaction sync via `getStarTransactions`.

Acceptance:

- Test environment payment creates entitlement.
- Duplicate `successful_payment` does not double-grant.
- Refund removes or adjusts entitlement according to policy.
- Unknown/stale payloads are rejected.

### Phase 3 - Paid Reports

Deliverables:

- Report queue.
- Wallet report.
- Policy/token holder report.
- Report artifact storage.
- Report status messages.
- Report cost metrics.

Acceptance:

- Paid report purchase generates exactly one report job.
- Report includes data freshness and caveats.
- Failed report can be retried or refunded.

### Phase 4 - Pro Watchlists and Alerts

Deliverables:

- Watchlist CRUD.
- Alert matcher.
- Deduplication.
- Quiet hours.
- Real-time vs delayed alert distinction.
- Personalized daily brief.

Acceptance:

- Pro users can add up to plan limit.
- Free users are prompted to upgrade.
- Alerts are deduped and rate-limited.
- Delivery failures are visible to support.

### Phase 5 - Analyst Tier

Deliverables:

- Larger quotas.
- CSV/PDF exports.
- Historical reports.
- Advanced filters.
- API-lite keys.

Acceptance:

- Analyst features have separate quotas and cost tracking.
- Exports are generated asynchronously and expire.
- API-lite keys can be revoked independently of Telegram account deletion.

### Phase 6 - Team/B2B

Deliverables:

- Manual contract entitlements.
- Multi-seat model.
- Shared watchlists.
- Private group/channel integration.
- Webhook/API packages.
- Weekly report automation.

Acceptance:

- Team entitlement can be granted outside Stars.
- Seat removal revokes access.
- Shared watchlists preserve audit trail.

## Test Strategy

Unit tests:

- Telegram update parsing.
- Command routing.
- Product catalog validation.
- Invoice payload signing/verification.
- Entitlement checks.
- Quota accounting.
- Refund logic.

Integration tests:

- `pre_checkout_query` -> approval.
- `successful_payment` -> entitlement.
- Duplicate payment update idempotence.
- Report job creation.
- Watchlist limit enforcement.
- Alert deduplication.

Operational tests:

- Webhook secret rejection.
- Bot token redaction.
- Paid report timeout/retry.
- Star transaction reconciliation.
- `/paysupport` operator workflow.

Live-gated tests:

- Telegram Stars test environment invoice.
- Refund in test environment.
- Private channel/group access grant.

## Open Questions

- Should the MVP bot be a Cloudflare Worker with D1, or should entitlement state
  start in Postgres to simplify support/admin workflows?
- Which API surface should serve wallet/entity reports first: existing REST,
  internal ClickHouse, or saved Datalog recipes once available?
- Should Pro include one monthly report credit, or should paid reports remain
  separate until cost data is known?
- What is the initial Star price for Pro after testing actual regional purchase
  behavior and net proceeds?
- Which reports are safest to ship first without overclaiming entity identity?
- Should the public channel be manually curated at first or generated from a
  scheduled brief job?

## First Release Scope

Ship:

- Public intelligence channel.
- Bot onboarding.
- `/brief`, `/wallet`, `/asset`, `/policy`, `/pricing`, `/terms`,
  `/paysupport`.
- Stars one-time paid wallet report.
- Pro monthly subscription for 25 watchlist slots and real-time alerts.
- Entitlement, payment, refund, and support ledger.

Defer:

- Analyst exports.
- API-lite.
- B2B contracts.
- White-label bots.
- Free-form AI chat.
- Arbitrary rule queries.
