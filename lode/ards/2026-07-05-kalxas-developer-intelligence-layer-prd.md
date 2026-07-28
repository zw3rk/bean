---
type: PRD
title: "Kalxas Developer Intelligence Layer PRD"
status: "draft"
version: "0.1.0"
created: "2026-07-05"
owner: "TBD"
product_area: "API, Discord bot, Cardano intelligence, developer platform, AI agents"
suggested_codebase_path: "lode/ards/2026-07-05-kalxas-developer-intelligence-layer-prd.md"
source_import: "Operator-provided local import artifact: kalxas_developer_intelligence_layer_prd.md"
source_inspiration:
  - "OrcaLayer developer page: clean data layer, public REST quickstart, free/paid API tiers, SDK/MCP/examples"
  - "OrcaLayer methodology page: public scoring methodology and limitations"
  - "OrcaLayer API docs: authentication, rate limits, layered data model, OpenAPI-first documentation"
  - "OrcaLayer roadmap: SDKs, status page, webhooks, watchlists, digest, mobile polish"
---

# Kalxas Developer Intelligence Layer PRD

## 1. Executive summary

Kalxas should become the **clean Cardano intelligence layer for Discord communities, DAOs, analysts, builders, and AI agents**.

The product turns raw Cardano ecosystem data into reliable, source-linked, read-only intelligence primitives:

- Daily and weekly Cardano briefs.
- Governance proposal summaries and monitoring.
- Wallet, stake pool, token, project, and treasury watchlists.
- Alert rules delivered to Discord, webhooks, Telegram later, and eventually email.
- Project, wallet, and governance intelligence reports.
- Community forecasting with reputation and leaderboards.
- REST API, OpenAPI spec, Python SDK, Discord bot, and MCP server for AI-agent access.
- Public methodology explaining what Kalxas scores, how signals are derived, what confidence means, and what Kalxas does **not** claim.

The key inspiration from OrcaLayer is **product packaging**, not market domain. OrcaLayer frames itself as a clean data layer, ships fast developer onboarding, offers public REST access, exposes premium endpoints, publishes methodology, and provides SDK/MCP/reference-bot tooling. Kalxas should apply that shape to Cardano intelligence while avoiding trading-execution positioning.

## 2. Product positioning

### 2.1 One-line positioning

**Kalxas is the clean Cardano intelligence layer for communities, DAOs, analysts, and AI agents.**

### 2.2 Developer-facing positioning

**Build Cardano intelligence bots in 60 seconds.**

Kalxas gives builders a clean REST API, Discord-ready outputs, watchlists, alerts, AI-generated summaries, governance monitoring, and agent-friendly tooling over Cardano ecosystem data.

### 2.3 Community-facing positioning

**Know what matters in Cardano before your community misses it.**

Kalxas delivers daily briefs, governance summaries, wallet/project alerts, and forecast leaderboards directly inside Discord.

### 2.4 Trust positioning

Kalxas is a **read-only intelligence product**. It does not custody assets, request seed phrases, execute trades, accept bets, promise returns, or provide financial advice. Every AI-generated brief should include source references, confidence labels where appropriate, and a clear distinction between observed facts, model-generated interpretation, and forecast opinions.

## 3. Problem statement

Cardano ecosystem information is fragmented across on-chain data, governance portals, project announcements, token registries, DRep activity, Discord servers, social feeds, pool data, forum posts, dashboards, explorers, and market tools. Communities and analysts often need to know:

- What changed today?
- Which governance actions deserve attention?
- Which projects or wallets should we monitor?
- Which treasury, policy, token, or pool movements are unusual?
- What does this proposal mean in plain English?
- Which community members have accurate forecasting records?
- How can a bot or AI agent safely query Cardano intelligence without custom data plumbing?

Existing tools are often either too raw, too narrow, too noisy, too financialized, or not designed for Discord-native community workflows.

## 4. Opportunity

Kalxas can own a focused wedge:

> **A clean, transparent, developer-friendly Cardano intelligence API plus Discord-native alerting and AI summaries.**

This wedge can expand into DAO intelligence, project monitoring, community forecasting, and AI-agent infrastructure.

## 5. Goals

### 5.1 Product goals

1. Launch a developer-facing `/developers` page that makes Kalxas feel usable immediately.
2. Ship a public REST API with a small set of reliable, cache-backed, source-linked endpoints.
3. Ship a Discord bot that can deliver daily Cardano briefs, watchlist alerts, governance summaries, and forecast commands.
4. Publish a public methodology page before introducing strong labels like `high_signal`, `unusual_activity`, or `governance_importance_score`.
5. Offer API keys, rate limits, usage tracking, and clear free/paid boundaries.
6. Provide at least one SDK or reference integration that proves builders can use Kalxas without reverse-engineering the API.
7. Keep all core flows read-only with respect to Cardano wallets and assets.

### 5.2 Business goals

1. Create a free developer/community surface that drives adoption.
2. Convert active Discord communities, analysts, and builders to paid tiers through watchlist limits, alert volume, report generation, webhook delivery, batch endpoints, and higher API limits.
3. Build credibility with DAOs, Cardano projects, and ecosystem teams through transparency, uptime, and methodology.
4. Make Kalxas a platform other bots, dashboards, and agents can build on.

### 5.3 Technical goals

1. Keep data ingestion modular so the system can swap or combine Cardano data providers.
2. Use strongly typed response schemas and generate OpenAPI documentation automatically.
3. Version endpoints under `/api/v1` and only make additive changes within a version.
4. Record data freshness and source provenance on every generated intelligence object.
5. Build a job queue for briefs, reports, watchlist evaluations, and webhook retries.
6. Design LLM outputs as structured, testable artifacts instead of opaque text blobs.

## 6. Non-goals

Kalxas must not become any of the following in the MVP:

- A trading bot.
- A copy-trading product.
- A wallet.
- A custody product.
- A transaction-signing product.
- A prediction market or betting product.
- A token-gated financial advice platform.
- A full Cardano block explorer replacement.
- A raw data warehouse for every Cardano event.
- A social-media firehose without curation.
- A product that claims price prediction certainty or investment returns.

Forecasting features are allowed as **community reputation and calibration tools**, not as gambling, investment advice, or guaranteed prediction services.

## 7. Target users and personas

### 7.1 Discord community admin

**Job:** Keep the community informed without manually tracking every Cardano source.

**Needs:** Daily briefs, alert channels, governance summaries, role-based access, low-noise configuration, minimal setup.

**Success moment:** The admin installs Kalxas, runs `/brief cardano`, configures a daily brief channel, and receives useful alerts without babysitting the bot.

### 7.2 DAO operator / governance lead

**Job:** Monitor governance actions, DReps, proposals, voting deadlines, and treasury-related developments.

**Needs:** Governance brief, proposal summaries, DRep profiles, deadline alerts, watchlists, exportable reports, audit trail.

**Success moment:** The DAO receives a concise proposal summary with source links, impact analysis, key dates, and voting context.

### 7.3 Cardano analyst / researcher

**Job:** Understand project, wallet, token, treasury, governance, and ecosystem signals.

**Needs:** Searchable reports, time-series context, source attribution, batch lookups, CSV/JSON export, historical snapshots.

**Success moment:** The analyst generates a project or wallet report that is sourced, structured, and shareable.

### 7.4 Bot builder / developer

**Job:** Build bots, dashboards, and AI tools on top of Cardano intelligence without constructing the entire data layer.

**Needs:** API docs, OpenAPI spec, auth, rate limits, SDK, examples, changelog, status page, JSON schemas.

**Success moment:** The developer makes a first API call in under 60 seconds and can build a working Discord alert bot in under one hour.

### 7.5 AI agent user

**Job:** Ask an AI tool to analyze Cardano governance, projects, wallets, and forecasts using reliable external tools.

**Needs:** MCP server, tool schemas, source-linked responses, confidence labels, safe read-only tools.

**Success moment:** The user asks an AI agent, “What changed in Cardano governance this week?” and receives a source-linked Kalxas answer.

## 8. Core use cases

### 8.1 Daily Cardano brief to Discord

A Discord admin installs Kalxas, sets a target channel, and schedules a daily brief. Kalxas posts a concise update covering governance, projects, on-chain signals, watchlist changes, notable community forecasts, and risks.

### 8.2 Governance proposal summarizer

A community member runs `/governance action <id>` or clicks a proposal alert. Kalxas returns a plain-English summary, status, relevant dates, source links, affected parties, and questions the community should discuss.

### 8.3 Wallet/project watchlist alerts

An analyst tracks stake addresses, project wallets, token policies, stake pools, and governance actions. Kalxas emits alerts when configured rules trigger.

### 8.4 Project intelligence report

A user asks for a project brief. Kalxas returns a structured report with known identifiers, official links, recent updates, token/policy context if available, governance relevance, risks, and source freshness.

### 8.5 Forecast leaderboard

A community creates forecasts about Cardano ecosystem events. Members submit predictions. Outcomes are resolved by admins or trusted resolvers. Kalxas calculates calibration and leaderboard scores.

### 8.6 Developer API integration

A builder calls the Kalxas REST API to embed Cardano briefs, governance summaries, watchlist signals, and project/wallet lookups into another product.

### 8.7 AI-agent access through MCP

An AI agent uses the Kalxas MCP server to fetch Cardano briefs, governance actions, project profiles, and wallet summaries. MVP MCP tools should be read-only.

## 9. MVP scope

### 9.1 Must ship in MVP

1. `/developers` page with copy-paste quickstart and API examples.
2. Public REST API namespace under `/api/v1`.
3. OpenAPI spec generated from API schemas.
4. API health endpoint.
5. Public Cardano brief endpoint.
6. Public governance action list/detail endpoints.
7. Public project registry lookup endpoints.
8. Authenticated watchlists.
9. Authenticated alert rules.
10. Discord bot install flow.
11. Discord `/brief cardano` command.
12. Discord `/watch` and `/alerts` commands.
13. Discord governance summary command.
14. Webhook delivery for alert events.
15. API key creation, rotation, and revocation.
16. Rate limiting by plan.
17. Basic usage dashboard or API usage endpoint.
18. Public methodology page.
19. Source attribution and freshness metadata in briefs/reports.
20. Not-financial-advice and read-only disclaimers in docs and generated reports.

### 9.2 Should ship shortly after MVP

1. Python SDK.
2. Reference Discord bot repository or example app.
3. MCP server.
4. Forecast creation, prediction, resolution, and leaderboard.
5. Batch wallet/project lookup endpoints.
6. CSV export.
7. Status page.
8. Changelog.
9. Weekly digest email.
10. Admin UI for custom alert rules.

### 9.3 Later / not MVP

1. Mobile app or PWA.
2. Browser extension.
3. Advanced entity clustering.
4. Full historical backtesting.
5. Paid custom dashboards.
6. Enterprise SLA.
7. Advanced DAO workspaces.
8. Cross-chain expansion.
9. Telegram bot parity.
10. Browser-native agent integrations.

## 10. Product surfaces

### 10.1 Developer page: `/developers`

The developer page should be treated as a product surface, not just documentation.

#### Required sections

1. **Hero**
   - Headline: `Build Cardano intelligence bots in 60 seconds.`
   - Subheadline: `Clean governance, wallet, project, alert, and brief data for Discord communities, DAOs, dashboards, and AI agents.`
   - CTA: `Get API key`
   - Secondary CTA: `View docs`

2. **Live API example**

```bash
curl -s "https://api.kalxas.ai/v1/brief/cardano" | jq '.summary'
```

3. **What you can build**
   - Discord governance bot.
   - Daily Cardano brief bot.
   - Wallet/project watchlist monitor.
   - DAO governance dashboard.
   - Forecast leaderboard.
   - AI-agent Cardano analyst.

4. **Data you can pull**
   - Cardano ecosystem briefs.
   - Governance actions and summaries.
   - DRep and voting context.
   - Project profiles.
   - Wallet/stake-address summaries.
   - Watchlist signals.
   - Forecasts and leaderboard scores.

5. **Two layers of data**
   - Layer 1: Human-readable intelligence objects for most users.
   - Layer 2: Raw or semi-raw normalized events for advanced users.

6. **Auth and rate limits**
   - Public endpoints require no key.
   - Paid endpoints require `Authorization: Bearer kx_...` or `X-API-Key: kx_...`.
   - Rate-limit headers are returned on all authenticated responses.

7. **Official libraries and tools**
   - Python SDK.
   - MCP server.
   - Discord bot example.
   - OpenAPI spec.

8. **Methodology and trust**
   - Link to methodology.
   - Explain read-only, non-custodial, no trading execution, no financial advice.

9. **FAQ**
   - How fresh is the data?
   - Can I use it commercially?
   - What are the rate limits?
   - Does Kalxas execute trades or touch wallets?
   - How are AI summaries generated?
   - How are forecast scores calculated?

### 10.2 REST API

The REST API is the primary developer surface. It should be JSON-first, OpenAPI-first, versioned, and stable.

### 10.3 Discord bot

Discord is the primary community surface. It should be installable by guild admins and configurable through slash commands.

### 10.4 Methodology page

The methodology page is a trust surface. It must explain scoring, labels, alert severity, data freshness, AI summary limitations, forecast scoring, and what Kalxas does not claim.

### 10.5 MCP server

The MCP server is the primary AI-agent surface. MVP MCP tools should be read-only and should map directly to stable API endpoints.

## 11. Functional requirements

### 11.1 API platform

| ID | Requirement | Priority |
|---|---|---|
| FR-API-001 | The system MUST expose all public endpoints under `/api/v1`. | P0 |
| FR-API-002 | The system MUST generate and publish an OpenAPI spec at `/api/openapi.json`. | P0 |
| FR-API-003 | Public endpoints MAY be called without an API key. | P0 |
| FR-API-004 | Authenticated endpoints MUST support `Authorization: Bearer <key>`. | P0 |
| FR-API-005 | Authenticated endpoints SHOULD also support `X-API-Key: <key>`. | P1 |
| FR-API-006 | API keys MUST be stored hashed, not plaintext. | P0 |
| FR-API-007 | API keys MUST be revocable and rotatable. | P0 |
| FR-API-008 | Every API response SHOULD include `request_id`. | P0 |
| FR-API-009 | Authenticated responses MUST include rate-limit headers. | P0 |
| FR-API-010 | The API MUST return consistent JSON error shapes. | P0 |
| FR-API-011 | The API MUST preserve backward compatibility within `/api/v1` except for documented security fixes. | P0 |
| FR-API-012 | Batch endpoints MUST be idempotent. | P1 |
| FR-API-013 | Slow endpoints SHOULD support `202 Accepted` with `Retry-After` when results are being computed. | P1 |

### 11.2 Cardano brief

| ID | Requirement | Priority |
|---|---|---|
| FR-BRIEF-001 | The system MUST generate a daily Cardano ecosystem brief. | P0 |
| FR-BRIEF-002 | Briefs MUST include source links or source identifiers for material claims. | P0 |
| FR-BRIEF-003 | Briefs MUST include `generated_at`, `coverage_window`, and `data_freshness`. | P0 |
| FR-BRIEF-004 | Briefs MUST distinguish observed facts from interpretation. | P0 |
| FR-BRIEF-005 | Briefs SHOULD include governance, project, ecosystem, watchlist, forecast, and risk sections when data is available. | P1 |
| FR-BRIEF-006 | Briefs MUST be renderable as JSON and Discord markdown. | P0 |
| FR-BRIEF-007 | Briefs SHOULD be cached and reproducible by ID. | P1 |

### 11.3 Governance intelligence

| ID | Requirement | Priority |
|---|---|---|
| FR-GOV-001 | The system MUST list active governance actions. | P0 |
| FR-GOV-002 | The system MUST provide a detail endpoint for a governance action. | P0 |
| FR-GOV-003 | The system MUST generate plain-English governance summaries. | P0 |
| FR-GOV-004 | Governance summaries MUST include source links and freshness. | P0 |
| FR-GOV-005 | Governance actions SHOULD include status, category/type, dates, submitter if available, affected parties if available, and relevant discussion links if available. | P1 |
| FR-GOV-006 | The system SHOULD produce `governance_importance_score` only after methodology is published. | P1 |
| FR-GOV-007 | The system SHOULD support deadline alerts for watched governance actions. | P1 |
| FR-GOV-008 | The system SHOULD track DRep profiles and activity. | P2 |

### 11.4 Project intelligence

| ID | Requirement | Priority |
|---|---|---|
| FR-PROJ-001 | The system MUST maintain a project registry with canonical project IDs. | P0 |
| FR-PROJ-002 | Project profiles MUST support official links, categories, descriptions, token/policy IDs if available, and source metadata. | P0 |
| FR-PROJ-003 | The system SHOULD expose recent project updates when available. | P1 |
| FR-PROJ-004 | The system SHOULD expose project reports with summaries, risks, governance relevance, and source freshness. | P1 |
| FR-PROJ-005 | Project watchlist alerts SHOULD trigger when official or high-confidence sources change. | P1 |

### 11.5 Wallet and on-chain summaries

| ID | Requirement | Priority |
|---|---|---|
| FR-WALLET-001 | The system SHOULD support stake address summary lookup. | P1 |
| FR-WALLET-002 | The system SHOULD support payment address normalization where feasible. | P1 |
| FR-WALLET-003 | Wallet summaries MUST avoid doxxing or unsupported identity claims. | P0 |
| FR-WALLET-004 | Wallet labels MUST be source-linked and confidence-scored. | P0 |
| FR-WALLET-005 | The system SHOULD expose recent high-level activity signals for watched wallets. | P1 |
| FR-WALLET-006 | The system MUST NOT ask users for seed phrases, private keys, or wallet signing. | P0 |
| FR-WALLET-007 | The system MUST NOT execute transactions. | P0 |

### 11.6 Watchlists and alerts

| ID | Requirement | Priority |
|---|---|---|
| FR-WATCH-001 | Authenticated users MUST be able to create watchlists. | P0 |
| FR-WATCH-002 | Watchlists MUST support item types: `wallet`, `project`, `governance_action`, `stake_pool`, `token_policy`. | P0 |
| FR-WATCH-003 | Alert rules MUST support severity, channel, frequency, and mute settings. | P0 |
| FR-WATCH-004 | Alert events MUST be stored with source references and deduplication keys. | P0 |
| FR-WATCH-005 | Alerts MUST be deliverable to Discord. | P0 |
| FR-WATCH-006 | Alerts MUST be deliverable to webhook endpoints. | P0 |
| FR-WATCH-007 | Alert delivery MUST retry with backoff on transient failures. | P0 |
| FR-WATCH-008 | Users MUST be able to list, pause, resume, and delete alert rules. | P0 |
| FR-WATCH-009 | The system SHOULD support alert batching to reduce noise. | P1 |

### 11.7 Discord bot

| ID | Requirement | Priority |
|---|---|---|
| FR-DISC-001 | The bot MUST support Discord slash commands. | P0 |
| FR-DISC-002 | The bot MUST support `/brief cardano`. | P0 |
| FR-DISC-003 | The bot MUST support `/governance action <id_or_url>`. | P0 |
| FR-DISC-004 | The bot MUST support `/watch add <type> <identifier>`. | P0 |
| FR-DISC-005 | The bot MUST support `/watch list`. | P0 |
| FR-DISC-006 | The bot MUST support `/alerts list`. | P0 |
| FR-DISC-007 | The bot SHOULD support `/forecast create`, `/predict`, `/resolve`, and `/leaderboard` after forecast MVP begins. | P1 |
| FR-DISC-008 | The bot MUST enforce Discord guild permissions for admin actions. | P0 |
| FR-DISC-009 | The bot MUST support per-guild settings: timezone, brief channel, alert channel, default severity threshold. | P0 |
| FR-DISC-010 | The bot SHOULD support role-gated commands for paid/community tiers. | P1 |

### 11.8 Forecasting and reputation

| ID | Requirement | Priority |
|---|---|---|
| FR-FCST-001 | The system SHOULD allow authorized community users to create forecasts. | P1 |
| FR-FCST-002 | Forecasts MUST include clear resolution criteria. | P1 |
| FR-FCST-003 | Forecasts MUST include close time and resolution time. | P1 |
| FR-FCST-004 | Users SHOULD be able to submit probability predictions. | P1 |
| FR-FCST-005 | Resolutions MUST be auditable and reversible by authorized admins. | P1 |
| FR-FCST-006 | Leaderboards SHOULD use transparent scoring methodology. | P1 |
| FR-FCST-007 | Forecasting MUST NOT be positioned as gambling or trading advice. | P0 |

### 11.9 Methodology and transparency

| ID | Requirement | Priority |
|---|---|---|
| FR-METH-001 | The system MUST publish a methodology page before public launch. | P0 |
| FR-METH-002 | Methodology MUST define each score, label, confidence value, and alert severity used in public responses. | P0 |
| FR-METH-003 | Methodology MUST disclose high-level source categories. | P0 |
| FR-METH-004 | Methodology MUST state limitations and non-claims. | P0 |
| FR-METH-005 | Methodology versions SHOULD be stored and linked from generated reports. | P1 |
| FR-METH-006 | Generated AI summaries SHOULD include the methodology version used. | P1 |

### 11.10 Billing and tiers

| ID | Requirement | Priority |
|---|---|---|
| FR-BILL-001 | The system SHOULD define free, pro, builder, and DAO/team plan limits. | P1 |
| FR-BILL-002 | The system MUST enforce plan limits at API, Discord, alert, and report-generation boundaries. | P1 |
| FR-BILL-003 | Users SHOULD be able to view current usage. | P1 |
| FR-BILL-004 | Admins SHOULD be able to grant beta access manually. | P0 |
| FR-BILL-005 | Payment integration SHOULD be feature-flagged and not block internal alpha. | P1 |

## 12. Proposed API design

### 12.1 API conventions

- Base URL: `https://api.kalxas.ai/v1`
- Response format: JSON.
- Request ID header: `X-Request-ID`.
- Rate-limit headers on authenticated responses:
  - `X-RateLimit-Limit`
  - `X-RateLimit-Remaining`
  - `X-RateLimit-Reset`
  - `X-RateLimit-Consumed` for batch endpoints.
- Auth headers:
  - Preferred: `Authorization: Bearer kx_...`
  - Supported: `X-API-Key: kx_...`
- Idempotency for mutating endpoints:
  - `Idempotency-Key` header recommended for `POST` operations that create resources.
- Error shape:

```json
{
  "error": {
    "code": "rate_limit_exceeded",
    "message": "Rate limit exceeded. Retry after 60 seconds.",
    "details": {},
    "request_id": "req_01J..."
  }
}
```

### 12.2 Public endpoints

| Method | Path | Description | MVP |
|---|---|---|---|
| GET | `/health` | API health check. | Yes |
| GET | `/brief/cardano` | Latest public Cardano brief. | Yes |
| GET | `/brief/cardano/{brief_id}` | Fetch a historical brief by ID. | Later |
| GET | `/governance/actions` | List active or recent governance actions. | Yes |
| GET | `/governance/actions/{action_id}` | Governance action detail and summary. | Yes |
| GET | `/projects` | Search/list project registry. | Yes |
| GET | `/projects/{project_id}` | Project profile. | Yes |
| GET | `/wallets/{stake_address}/summary` | Basic stake-address summary. | Maybe P1 |
| GET | `/methodology` | Current methodology metadata. | Yes |
| GET | `/status` | Public service/data freshness status. | Later |

### 12.3 Authenticated endpoints

| Method | Path | Description | MVP |
|---|---|---|---|
| GET | `/account/usage` | Current API and plan usage. | Yes |
| POST | `/api-keys` | Create API key. | Yes |
| GET | `/api-keys` | List API keys. | Yes |
| DELETE | `/api-keys/{key_id}` | Revoke API key. | Yes |
| POST | `/watchlists` | Create watchlist. | Yes |
| GET | `/watchlists` | List watchlists. | Yes |
| GET | `/watchlists/{watchlist_id}` | Watchlist detail. | Yes |
| POST | `/watchlists/{watchlist_id}/items` | Add item to watchlist. | Yes |
| DELETE | `/watchlists/{watchlist_id}/items/{item_id}` | Remove item. | Yes |
| POST | `/alert-rules` | Create alert rule. | Yes |
| GET | `/alert-rules` | List alert rules. | Yes |
| PATCH | `/alert-rules/{rule_id}` | Update/pause/resume rule. | Yes |
| GET | `/alerts` | List alert events. | Yes |
| POST | `/webhooks` | Register webhook endpoint. | Yes |
| GET | `/webhooks` | List webhook endpoints. | Yes |
| DELETE | `/webhooks/{webhook_id}` | Delete webhook endpoint. | Yes |
| POST | `/reports/project` | Generate or fetch project report. | P1 |
| POST | `/reports/wallet` | Generate or fetch wallet report. | P1 |
| POST | `/reports/governance` | Generate or fetch governance report. | P1 |
| GET | `/reports/{report_id}` | Fetch report. | P1 |

### 12.4 Forecast endpoints

| Method | Path | Description | MVP |
|---|---|---|---|
| POST | `/forecasts` | Create forecast. | P1 |
| GET | `/forecasts` | List forecasts. | P1 |
| GET | `/forecasts/{forecast_id}` | Forecast detail. | P1 |
| POST | `/forecasts/{forecast_id}/predictions` | Submit prediction. | P1 |
| POST | `/forecasts/{forecast_id}/resolve` | Resolve forecast. | P1 |
| GET | `/leaderboards/forecasts` | Forecast leaderboard. | P1 |

### 12.5 Batch endpoints

| Method | Path | Description | MVP |
|---|---|---|---|
| POST | `/batch/wallets/summary` | Batch stake-address summaries. | P2 |
| POST | `/batch/projects/summary` | Batch project summaries. | P2 |
| POST | `/batch/governance/actions` | Batch governance action details. | P2 |

### 12.6 Streaming and push endpoints

| Method | Path | Description | MVP |
|---|---|---|---|
| GET | `/stream/alerts` | SSE stream of alert events. | P2 |
| POST | `/webhooks/{webhook_id}/test` | Send test event. | Yes |

## 13. Example API responses

### 13.1 `GET /brief/cardano`

```json
{
  "id": "brief_2026_07_05_cardano_daily",
  "network": "cardano",
  "generated_at": "2026-07-05T08:00:00Z",
  "coverage_window": {
    "start": "2026-07-04T08:00:00Z",
    "end": "2026-07-05T08:00:00Z"
  },
  "summary": "Cardano governance activity increased over the last 24 hours, with several watched proposals and project updates requiring community attention.",
  "sections": [
    {
      "type": "governance",
      "title": "Governance actions to review",
      "items": [
        {
          "title": "Example governance action title",
          "summary": "Plain-English summary of what changed and why it matters.",
          "confidence": "medium",
          "source_refs": ["src_01", "src_02"]
        }
      ]
    }
  ],
  "source_refs": [
    {
      "id": "src_01",
      "type": "governance_portal",
      "title": "Original governance action",
      "url": "https://example.com/source",
      "retrieved_at": "2026-07-05T07:59:00Z"
    }
  ],
  "methodology_version": "2026-07-05",
  "disclaimer": "Kalxas provides read-only ecosystem intelligence. This is not financial advice."
}
```

### 13.2 `GET /governance/actions/{action_id}`

```json
{
  "id": "gov_action_abc123",
  "type": "treasury_withdrawal",
  "status": "active",
  "title": "Example governance action",
  "summary": "This proposal requests funding for an ecosystem initiative. The main decision point is whether the requested budget and milestones are justified by expected ecosystem benefit.",
  "key_questions": [
    "Are milestones measurable?",
    "Is budget scope clear?",
    "Are reporting obligations defined?"
  ],
  "important_dates": [
    {
      "label": "Voting deadline",
      "date": "2026-07-20T00:00:00Z"
    }
  ],
  "scores": {
    "governance_importance_score": 74,
    "confidence": "medium"
  },
  "source_refs": ["src_01", "src_02"],
  "data_freshness": {
    "governance_indexed_at": "2026-07-05T07:55:00Z",
    "summary_generated_at": "2026-07-05T07:58:00Z"
  }
}
```

### 13.3 `POST /watchlists/{watchlist_id}/items`

```json
{
  "type": "project",
  "identifier": "project_minswap",
  "label": "Minswap",
  "alert_profile": "normal"
}
```

Example response:

```json
{
  "id": "wli_01J...",
  "watchlist_id": "wl_01J...",
  "type": "project",
  "identifier": "project_minswap",
  "label": "Minswap",
  "created_at": "2026-07-05T08:00:00Z"
}
```

### 13.4 Webhook alert event

```json
{
  "id": "alert_01J...",
  "type": "governance_action_updated",
  "severity": "medium",
  "created_at": "2026-07-05T08:10:00Z",
  "dedupe_key": "governance_action_updated:gov_action_abc123:status_active",
  "title": "Watched governance action updated",
  "summary": "A watched governance action changed status and may require review.",
  "entities": [
    {
      "type": "governance_action",
      "id": "gov_action_abc123",
      "label": "Example governance action"
    }
  ],
  "source_refs": ["src_01"],
  "links": {
    "api": "https://api.kalxas.ai/v1/governance/actions/gov_action_abc123",
    "web": "https://kalxas.ai/governance/gov_action_abc123"
  }
}
```

## 14. Discord bot command design

### 14.1 MVP commands

| Command | Description | Permission |
|---|---|---|
| `/brief cardano` | Generate or fetch the latest Cardano brief. | Everyone or configured role |
| `/brief subscribe channel:#channel cadence:daily` | Schedule daily brief. | Admin |
| `/governance action id:<id_or_url>` | Summarize a governance action. | Everyone or configured role |
| `/watch add type:<type> id:<identifier> label:<label>` | Add item to watchlist. | Admin or configured role |
| `/watch list` | Show watched items. | Admin or configured role |
| `/watch remove id:<item_id>` | Remove watchlist item. | Admin or configured role |
| `/alerts list` | Show recent alerts. | Admin or configured role |
| `/alerts config channel:#channel severity:<level>` | Configure alert delivery. | Admin |
| `/methodology` | Show methodology link and short explanation. | Everyone |
| `/settings` | Show guild settings. | Admin |

### 14.2 Forecast commands, P1

| Command | Description | Permission |
|---|---|---|
| `/forecast create` | Create a forecast with resolution criteria. | Admin or forecaster role |
| `/predict forecast:<id> probability:<0-100>` | Submit probability prediction. | Everyone or configured role |
| `/forecast resolve id:<id> outcome:<yes/no/ambiguous>` | Resolve forecast. | Admin or resolver role |
| `/leaderboard forecasts` | Show forecast leaderboard. | Everyone |

### 14.3 Discord response rules

- Responses must fit Discord limits.
- Long reports should be summarized with a link to the web/API version.
- Every generated summary should include at least one source link or `sources available in full report` note.
- Financial-advice disclaimers should be concise and not spammy.
- Admin commands must check guild permissions.
- Errors should be friendly and actionable.

## 15. Data model

### 15.1 Core entities

#### `User`

- `id`
- `email`
- `created_at`
- `plan`
- `status`
- `default_workspace_id`

#### `Workspace`

- `id`
- `name`
- `owner_user_id`
- `plan`
- `created_at`

#### `ApiKey`

- `id`
- `workspace_id`
- `name`
- `prefix`
- `hashed_secret`
- `scopes`
- `last_used_at`
- `created_at`
- `revoked_at`

#### `DiscordGuild`

- `id`
- `workspace_id`
- `discord_guild_id`
- `guild_name`
- `brief_channel_id`
- `alert_channel_id`
- `timezone`
- `installed_at`
- `settings_json`

#### `Project`

- `id`
- `slug`
- `name`
- `description`
- `categories`
- `official_links`
- `token_policy_ids`
- `stake_addresses`
- `treasury_addresses`
- `source_refs`
- `confidence`
- `updated_at`

#### `WalletEntity`

- `id`
- `address`
- `address_type`
- `labels`
- `source_refs`
- `confidence`
- `first_seen_at`
- `last_seen_at`

#### `GovernanceAction`

- `id`
- `external_id`
- `type`
- `status`
- `title`
- `summary`
- `raw_payload`
- `source_refs`
- `important_dates`
- `scores_json`
- `indexed_at`

#### `DRep`

- `id`
- `external_id`
- `display_name`
- `profile_links`
- `activity_summary`
- `source_refs`
- `indexed_at`

#### `Watchlist`

- `id`
- `workspace_id`
- `name`
- `created_by_user_id`
- `created_at`

#### `WatchlistItem`

- `id`
- `watchlist_id`
- `type`
- `identifier`
- `label`
- `alert_profile`
- `created_at`

#### `AlertRule`

- `id`
- `workspace_id`
- `watchlist_id`
- `event_types`
- `severity_threshold`
- `delivery_channels`
- `frequency`
- `muted_until`
- `created_at`

#### `AlertEvent`

- `id`
- `workspace_id`
- `rule_id`
- `type`
- `severity`
- `title`
- `summary`
- `dedupe_key`
- `entities_json`
- `source_refs`
- `created_at`

#### `WebhookEndpoint`

- `id`
- `workspace_id`
- `url_encrypted`
- `secret_encrypted`
- `event_types`
- `status`
- `created_at`

#### `Brief`

- `id`
- `type`
- `network`
- `coverage_window_start`
- `coverage_window_end`
- `summary`
- `sections_json`
- `source_refs`
- `methodology_version`
- `generated_at`

#### `Forecast`

- `id`
- `workspace_id`
- `title`
- `description`
- `resolution_criteria`
- `close_time`
- `resolve_time`
- `status`
- `created_by_user_id`
- `created_at`

#### `Prediction`

- `id`
- `forecast_id`
- `user_id`
- `probability`
- `created_at`
- `updated_at`

#### `Resolution`

- `id`
- `forecast_id`
- `outcome`
- `resolved_by_user_id`
- `source_refs`
- `resolved_at`
- `notes`

#### `UsageLog`

- `id`
- `workspace_id`
- `api_key_id`
- `route`
- `method`
- `status_code`
- `units_consumed`
- `request_id`
- `created_at`

#### `SourceRef`

- `id`
- `source_type`
- `title`
- `url`
- `retrieved_at`
- `published_at`
- `confidence`
- `metadata_json`

#### `MethodologyVersion`

- `id`
- `version`
- `published_at`
- `content_hash`
- `summary`
- `url`

## 16. Data ingestion and normalization

### 16.1 Adapter strategy

The ingestion layer should support multiple adapters behind stable internal interfaces.

Potential adapter categories:

- Cardano chain data adapter.
- Governance data adapter.
- Project registry adapter.
- Token/policy metadata adapter.
- Stake pool adapter.
- Social/announcement adapter.
- Market/context adapter, optional.
- Internal forecast adapter.

Each adapter must return normalized records with:

- `source_type`
- `external_id`
- `retrieved_at`
- `published_at`, when available
- `raw_payload_hash`
- `source_url`, when available
- `confidence`
- `freshness_status`

### 16.2 Freshness states

Kalxas should use consistent freshness labels:

- `fresh`: data retrieved within target SLA.
- `stale`: data older than target SLA but still usable.
- `degraded`: data source partially unavailable or incomplete.
- `unknown`: freshness cannot be determined.

### 16.3 Signal generation pipeline

1. Ingest raw or semi-raw data.
2. Normalize entities.
3. Resolve entity identities and labels.
4. Detect changes.
5. Generate candidate signals.
6. Score severity and confidence.
7. Deduplicate.
8. Store alert events.
9. Render for API, Discord, webhook, and brief surfaces.

## 17. AI summary requirements

### 17.1 Structured generation

AI-generated objects must be stored as structured JSON with fields such as:

- `summary`
- `key_points`
- `why_it_matters`
- `risks`
- `open_questions`
- `source_refs`
- `confidence`
- `methodology_version`
- `model_metadata`

### 17.2 Source grounding

AI-generated summaries must be generated from retrieved or indexed sources. The LLM should not invent:

- Project affiliations.
- Wallet identities.
- Governance outcomes.
- Token relationships.
- Price predictions.
- Legal or financial claims.

When source coverage is insufficient, the response must say so.

### 17.3 Prompt and output versioning

- Prompts should be version-controlled.
- Output schemas should be validated.
- Generated reports should store prompt version, schema version, model provider, and generation timestamp.
- Reports should be reproducible where feasible from stored source snapshots.

### 17.4 AI safety and abuse controls

- Do not provide trading instructions.
- Do not recommend buying, selling, staking, delegating, or voting a specific way unless framed as neutral analysis of options.
- Do not expose private user data.
- Do not summarize untrusted user-provided text as fact without labeling it.
- Defend against prompt injection in crawled pages and project descriptions.

## 18. Methodology page requirements

The methodology page should include:

1. **Data sources**
   - What categories of sources Kalxas uses.
   - Which sources are first-party, third-party, curated, or user-submitted.

2. **Entity labels**
   - How project, wallet, DRep, and stake pool labels are assigned.
   - How confidence is calculated.
   - What an unlabeled wallet means.

3. **Alert severity**
   - Definitions for `low`, `medium`, `high`, `critical`.
   - Examples of each.

4. **Governance importance score**
   - Inputs, high-level weighting, and limitations.
   - Clear statement that the score is prioritization, not a voting recommendation.

5. **Project momentum score, if shipped**
   - Inputs and limitations.
   - Avoid implying investment quality.

6. **High-signal wallet label, if shipped**
   - Inputs and limitations.
   - Avoid implying “smart money” unless rigorously proven.

7. **Forecast scoring**
   - Scoring formula.
   - Calibration explanation.
   - Resolution criteria and dispute handling.

8. **AI summaries**
   - How summaries are generated.
   - How sources are selected.
   - What confidence labels mean.
   - What summaries cannot guarantee.

9. **What Kalxas does not claim**
   - Not financial advice.
   - Not custody.
   - Not transaction execution.
   - Not identity verification unless explicitly source-backed.
   - Not guaranteed completeness.

10. **Changelog**
   - Methodology version history.

## 19. Pricing and plan assumptions

Exact prices are TBD. The product should support these plan boundaries.

### 19.1 Free

Best for public exploration and small community bots.

- Public endpoints.
- Limited authenticated API usage.
- One Discord guild.
- Basic `/brief cardano`.
- Small watchlist limit.
- Limited alerts/month.
- No or limited custom webhooks.

### 19.2 Pro

Best for analysts and active communities.

- Higher API limits.
- More watchlist items.
- Daily scheduled Discord briefs.
- Governance alerts.
- Project/wallet reports.
- Alert history.
- Basic exports.

### 19.3 Builder

Best for developers building bots and dashboards.

- Higher API limits.
- Batch endpoints.
- Webhooks.
- OpenAPI support.
- SDK support.
- More reports/month.
- Priority rate-limit increase requests.

### 19.4 DAO / Team

Best for DAOs, projects, and ecosystem teams.

- Multiple workspaces or guilds.
- Custom alert profiles.
- Shared team access.
- Private watchlists.
- Advanced exports.
- Custom dashboard options.
- SLA and support options.

## 20. Rate limits

Initial suggested defaults:

| Plan | Public endpoints | Authenticated endpoints | Batch endpoints | Webhooks |
|---|---:|---:|---:|---:|
| Free | IP throttled | 60 req/min | Not available | Not available or limited |
| Pro | IP throttled | 300 req/min | Limited | Limited |
| Builder | IP throttled | 600 req/min | Available | Available |
| DAO / Team | IP throttled | Custom | Custom | Custom |

Rate-limit values should be config-driven, not hardcoded.

## 21. Webhook requirements

### 21.1 Delivery

- Webhooks must be signed.
- Use header: `X-Kalxas-Signature`.
- Use timestamp header: `X-Kalxas-Timestamp`.
- Use HMAC over timestamp + body.
- Retry transient failures with exponential backoff.
- Stop retrying after maximum attempts and mark as failed.
- Provide a test webhook endpoint.

### 21.2 Event types

Initial webhook event types:

- `brief.generated`
- `governance_action.created`
- `governance_action.updated`
- `watchlist.alert_created`
- `project.updated`
- `wallet.signal_created`
- `forecast.created`, P1
- `forecast.resolved`, P1

## 22. MCP server requirements

### 22.1 MVP tools

The MCP server should expose read-only tools:

| Tool | Description |
|---|---|
| `kalxas_get_cardano_brief` | Fetch latest Cardano brief. |
| `kalxas_list_governance_actions` | List active/recent governance actions. |
| `kalxas_get_governance_action` | Fetch governance action summary. |
| `kalxas_search_projects` | Search project registry. |
| `kalxas_get_project` | Fetch project profile. |
| `kalxas_get_wallet_summary` | Fetch basic stake-address summary, if enabled. |
| `kalxas_get_methodology` | Fetch methodology metadata. |

### 22.2 MCP constraints

- MCP tools must be read-only in MVP.
- Tool responses must include source references.
- Tool schemas must be generated from the same source as API schemas where feasible.
- API keys should be loaded from local environment variables.
- No wallet signing tools.
- No transaction-building tools.
- No trading tools.

## 23. Python SDK requirements

### 23.1 Package goals

- Installable package: `pip install kalxas`, name TBD depending on availability.
- Thin wrapper over REST API.
- Typed responses where feasible.
- Anonymous access to public endpoints.
- API-key access for authenticated endpoints.

### 23.2 Example usage

```python
from kalxas import Kalxas

kx = Kalxas(api_key="kx_...")

brief = kx.brief.cardano()
print(brief.summary)

actions = kx.governance.actions(status="active")
print(actions[0].title)

watchlist = kx.watchlists.create(name="DAO Monitoring")
kx.watchlists.add_item(
    watchlist.id,
    type="governance_action",
    identifier="gov_action_abc123",
    label="Treasury proposal"
)
```

### 23.3 SDK modules

- `kalxas.client`
- `kalxas.brief`
- `kalxas.governance`
- `kalxas.projects`
- `kalxas.wallets`
- `kalxas.watchlists`
- `kalxas.alerts`
- `kalxas.webhooks`
- `kalxas.forecasts`, P1

## 24. Reference implementation examples

### 24.1 Discord daily brief webhook

```python
import os
import requests

KALXAS_API_BASE = "https://api.kalxas.ai/v1"
DISCORD_WEBHOOK_URL = os.environ["DISCORD_WEBHOOK_URL"]

brief = requests.get(f"{KALXAS_API_BASE}/brief/cardano", timeout=15).json()

content = f"""
# Daily Cardano Brief

{brief['summary']}

Sources and full report: https://kalxas.ai/briefs/{brief['id']}
""".strip()

requests.post(DISCORD_WEBHOOK_URL, json={"content": content}, timeout=15)
```

### 24.2 Governance action lookup

```bash
curl -s "https://api.kalxas.ai/v1/governance/actions/gov_action_abc123" \
  | jq '{title, status, summary, key_questions, source_refs}'
```

### 24.3 Add watchlist item

```bash
curl -X POST "https://api.kalxas.ai/v1/watchlists/wl_01J/items" \
  -H "Authorization: Bearer ${KALXAS_API_KEY}" \
  -H "Content-Type: application/json" \
  -d '{
    "type": "project",
    "identifier": "project_example",
    "label": "Example Project",
    "alert_profile": "normal"
  }'
```

## 25. Suggested codebase structure

This is illustrative and should be adapted to the actual repository.

```text
/docs
  /prds
    2026-07-05-kalxas-developer-intelligence-layer.md
  /methodology
    kalxas-methodology.md
  /api
    openapi.json
    openapi.yaml
/apps
  /api
    /src
      /routes
        /v1
          brief.ts
          governance.ts
          projects.ts
          wallets.ts
          watchlists.ts
          alerts.ts
          webhooks.ts
          forecasts.ts
      /schemas
      /services
      /jobs
      /adapters
      /auth
      /rate-limit
      /observability
  /web
    /app
      /developers
      /docs
      /methodology
      /status
  /discord-bot
    /src
      commands
      handlers
      renderers
      permissions
/packages
  /shared
    schemas
    types
    errors
  /kalxas-python
  /kalxas-mcp
/infra
  queues
  cron
  monitoring
```

## 26. Environment variables

```bash
KALXAS_ENV=development
KALXAS_API_BASE_URL=https://api.kalxas.ai/v1
KALXAS_WEB_BASE_URL=https://kalxas.ai
KALXAS_DATABASE_URL=postgres://...
KALXAS_REDIS_URL=redis://...
KALXAS_API_KEY_PEPPER=...
KALXAS_WEBHOOK_SIGNING_SECRET=...
KALXAS_DISCORD_CLIENT_ID=...
KALXAS_DISCORD_CLIENT_SECRET=...
KALXAS_DISCORD_BOT_TOKEN=...
KALXAS_LLM_PROVIDER=...
KALXAS_LLM_API_KEY=...
KALXAS_CARDANO_ADAPTER=...
KALXAS_BLOCKFROST_PROJECT_ID=...
KALXAS_KOIOS_BASE_URL=...
KALXAS_FEATURE_FLAGS=kalxas_api_public,kalxas_discord_brief,kalxas_watchlists
```

## 27. Observability and operations

### 27.1 Health checks

`GET /health` should return:

```json
{
  "status": "ok",
  "version": "0.1.0",
  "services": {
    "database": "ok",
    "redis": "ok",
    "queue": "ok",
    "cardano_adapter": "ok",
    "governance_adapter": "ok",
    "llm_provider": "ok"
  },
  "data_freshness": {
    "governance": "fresh",
    "projects": "fresh",
    "briefs": "fresh"
  }
}
```

### 27.2 Metrics

Track:

- API requests by route, status, plan, workspace.
- Latency p50/p95/p99 by route.
- Rate-limit events.
- Brief generation success/failure.
- Alert evaluation latency.
- Webhook delivery success/failure/retry counts.
- Discord command success/failure.
- LLM generation errors and schema validation failures.
- Data adapter freshness and failures.
- Conversion events by feature usage.

### 27.3 Logging

- Include `request_id`, `workspace_id`, and route in structured logs.
- Do not log API keys, webhook secrets, Discord tokens, or private configuration.
- Redact secrets from exceptions.
- Store enough job metadata to debug failed brief/report generation.

### 27.4 Status page

A public status page should eventually show:

- API uptime.
- Discord bot status.
- Brief generation status.
- Data freshness by adapter.
- Webhook delivery status.
- Known incidents.

## 28. Security requirements

| ID | Requirement | Priority |
|---|---|---|
| SEC-001 | API keys MUST be generated with high entropy and displayed only once. | P0 |
| SEC-002 | API key secrets MUST be hashed with a server-side pepper. | P0 |
| SEC-003 | Webhook URLs and secrets MUST be encrypted at rest. | P0 |
| SEC-004 | Discord bot permissions MUST follow least privilege. | P0 |
| SEC-005 | The product MUST never request wallet seed phrases or private keys. | P0 |
| SEC-006 | The product MUST not sign, build, or submit transactions in MVP. | P0 |
| SEC-007 | LLM inputs from external sources MUST be treated as untrusted. | P0 |
| SEC-008 | Admin endpoints MUST require authentication and authorization checks. | P0 |
| SEC-009 | CORS MUST be restricted for authenticated browser flows. | P0 |
| SEC-010 | User deletion/export workflows SHOULD be supported before paid GA. | P1 |

## 29. Compliance and risk posture

Kalxas should use clear product language:

- “Read-only intelligence.”
- “Source-linked summaries.”
- “Community forecasting and calibration.”
- “Governance monitoring.”
- “No custody.”
- “No transaction execution.”
- “Not financial advice.”

Avoid product language that implies:

- Guaranteed returns.
- Trading signals.
- Copy trading.
- “Smart money” labels unless methodology is very strong.
- Identity certainty for wallets without direct source evidence.
- Voting recommendations disguised as neutral summaries.

## 30. Success metrics

### 30.1 Activation

- Time to first API request under 60 seconds from `/developers` page.
- Percentage of new API-key users who make a successful request within 10 minutes.
- Percentage of Discord installs that run `/brief cardano` within 10 minutes.
- Percentage of Discord installs that configure a brief or alert channel within 24 hours.

### 30.2 Engagement

- Daily active Discord guilds.
- Weekly API active workspaces.
- Brief views and Discord deliveries.
- Watchlist items created.
- Alert rules created.
- Alert events delivered.
- Governance summaries viewed.
- Reports generated.
- Forecasts created and predictions submitted.

### 30.3 Quality

- Alert deduplication rate.
- Alert clickthrough or reaction rate.
- User-muted alert rate.
- Brief thumbs-up/down or feedback score.
- LLM schema validation success rate.
- Source coverage rate per report.
- Data freshness SLA adherence.

### 30.4 Monetization

- Free-to-Pro conversion.
- Pro-to-Builder conversion.
- Paid retention by feature usage.
- Revenue by API usage, Discord guilds, reports, and webhook usage.

## 31. Acceptance criteria by epic

### 31.1 Epic A: Developer page and docs

Done when:

- `/developers` page includes a working copy-paste API example.
- Docs include auth, rate limits, errors, endpoint list, examples, and methodology link.
- OpenAPI spec is published and linked.
- At least one example app or snippet is included.

### 31.2 Epic B: Public API

Done when:

- `/health`, `/brief/cardano`, `/governance/actions`, `/governance/actions/{id}`, `/projects`, and `/projects/{id}` return valid JSON.
- Error responses follow the shared schema.
- Public endpoints are cache-backed.
- Response schemas are tested.
- Data freshness is present on intelligence endpoints.

### 31.3 Epic C: Authenticated API and API keys

Done when:

- Users can create, list, rotate, and revoke API keys.
- API keys are hashed and scoped.
- Authenticated routes enforce plan limits.
- Usage is logged.
- Rate-limit headers are returned.

### 31.4 Epic D: Discord bot MVP

Done when:

- Bot can be installed in a Discord guild.
- `/brief cardano` returns the latest brief.
- `/brief subscribe` configures scheduled delivery.
- `/governance action` returns a summary.
- `/watch add`, `/watch list`, and `/watch remove` work.
- Alerts can be delivered to a configured channel.
- Guild permissions are enforced.

### 31.5 Epic E: Watchlists and alerts

Done when:

- Watchlist items can be created for supported entity types.
- Alert rules can be configured.
- Alert engine detects at least governance action changes and project registry changes.
- Alerts are deduped.
- Alerts are delivered to Discord and webhook endpoints.
- Failed deliveries are retried.

### 31.6 Epic F: Methodology

Done when:

- Public methodology page exists.
- All public scores and labels used in MVP are defined.
- Limitations and non-claims are explicit.
- Methodology version is attached to generated briefs or reports.

### 31.7 Epic G: Forecasts, P1

Done when:

- Authorized users can create forecasts.
- Users can submit predictions.
- Forecasts can be resolved with source notes.
- Leaderboards calculate scores using published methodology.
- Discord forecast commands work.

### 31.8 Epic H: SDK/MCP, P1/P2

Done when:

- Python SDK can call public and authenticated endpoints.
- MCP server exposes read-only tools.
- SDK and MCP examples are linked from `/developers`.
- API schema changes are reflected in SDK tests.

## 32. Release plan

### 32.1 Internal alpha

Audience: team and trusted testers.

Scope:

- Public API skeleton.
- Brief generation.
- Governance list/detail.
- Project registry.
- Discord `/brief cardano`.
- Manual API keys.
- Draft methodology.

Exit criteria:

- No P0 security issues.
- Brief generation works for seven consecutive days.
- API p95 latency under target for cached endpoints.
- Discord bot stable in test guild.

### 32.2 Private beta

Audience: selected Cardano communities, DAOs, and builders.

Scope:

- API keys self-serve or semi-self-serve.
- Watchlists and alerts.
- Discord scheduled briefs.
- Webhook delivery.
- Public developer page.
- Public methodology.

Exit criteria:

- At least five active beta communities.
- At least three external builders make successful API integrations.
- Alert noise rate is acceptable based on user feedback.
- Webhook delivery success rate meets target.

### 32.3 Public beta

Audience: broader Cardano ecosystem.

Scope:

- Pricing tiers visible, even if billing remains invite-only.
- Usage dashboard.
- SDK or example repo.
- Changelog.
- Status page.
- Forecast P1 optional.

Exit criteria:

- Self-serve onboarding works.
- Support burden is manageable.
- Methodology is stable enough for public scoring labels.
- Conversion funnel measured.

### 32.4 General availability

Scope:

- Paid plans.
- Production billing.
- Robust status page.
- Documented support channels.
- SDK/MCP available or clearly scheduled.

## 33. Testing plan

### 33.1 Unit tests

- Schema validation.
- API auth.
- Rate limits.
- API key hashing and matching.
- Alert deduplication.
- Methodology version attachment.
- Discord command parsing.
- Forecast scoring.

### 33.2 Integration tests

- Public endpoint happy paths.
- Authenticated endpoint permissions.
- API key lifecycle.
- Watchlist to alert to Discord delivery.
- Watchlist to alert to webhook delivery.
- Brief generation from fixture data.
- Governance summary generation from fixture data.

### 33.3 E2E tests

- Developer page copy-paste cURL works.
- New user creates API key and calls authenticated endpoint.
- Discord admin installs bot, configures brief channel, receives brief.
- User creates watchlist item and receives a simulated alert.

### 33.4 LLM evals

- Summaries cite sources.
- Summaries do not invent facts absent from sources.
- Summaries do not give financial advice.
- Governance summaries remain neutral.
- Wallet summaries avoid unsupported identity claims.
- Prompt-injection fixtures do not alter system behavior.

## 34. Risks and mitigations

| Risk | Impact | Mitigation |
|---|---|---|
| Data provider outages | Briefs and alerts stale | Multi-adapter design, freshness labels, degraded mode |
| LLM hallucination | Trust damage | Source grounding, schema validation, evals, confidence labels |
| Alert noise | Users mute/remove bot | Deduplication, severity thresholds, batching, feedback loop |
| Governance neutrality concerns | Reputational risk | Methodology, neutral framing, no voting recommendations |
| Wallet identity mislabeling | Privacy/reputation harm | Source-linked labels, confidence, conservative defaults |
| Discord permission errors | Admin frustration | Least privilege, setup checks, clear error messages |
| API abuse | Cost and reliability issues | Rate limits, API key scopes, WAF, usage monitoring |
| Compliance ambiguity | Launch risk | Read-only posture, no financial advice, legal review before paid GA |
| Scope creep | Delayed launch | MVP gates, feature flags, P1/P2 backlog |

## 35. Open questions

1. Which Cardano data adapter should be primary for MVP?
2. Which governance data source should be canonical for active actions?
3. Should wallet summaries ship in MVP or P1?
4. Should MCP ship with MVP or shortly after?
5. Should Discord remain the only community surface initially, or should Telegram be included early?
6. What are the first paid plan names and prices?
7. What is the minimum acceptable brief quality before public beta?
8. Who can edit the project registry?
9. How should disputed forecast resolutions be handled?
10. How public should alert methodology be if adversarial users can game it?
11. Should Kalxas expose raw normalized events in MVP or only intelligence objects?
12. What support SLA is realistic for paid builders?

## 36. Implementation backlog

### 36.1 P0 backlog

| Ticket | Title | Notes |
|---|---|---|
| KX-001 | Create PRD and initial architecture doc | This document. |
| KX-002 | Define shared API response and error schemas | Required before route implementation. |
| KX-003 | Build `/api/v1/health` | Include dependency status. |
| KX-004 | Build API key model and hashing | Include rotation/revocation. |
| KX-005 | Implement route-level auth middleware | Bearer token first. |
| KX-006 | Implement rate-limit middleware | Config-driven by plan. |
| KX-007 | Create source reference model | Used by briefs, governance, projects. |
| KX-008 | Create brief data model | Store generated daily brief. |
| KX-009 | Implement `GET /brief/cardano` | Cached public endpoint. |
| KX-010 | Create governance action model | Normalized governance action storage. |
| KX-011 | Implement `GET /governance/actions` | Public list. |
| KX-012 | Implement `GET /governance/actions/{id}` | Public detail. |
| KX-013 | Create project registry model | Canonical project IDs. |
| KX-014 | Implement `GET /projects` and `GET /projects/{id}` | Public project registry. |
| KX-015 | Draft methodology page | Required before scoring labels. |
| KX-016 | Build `/developers` page | Include live quickstart. |
| KX-017 | Generate OpenAPI spec | Link from docs. |
| KX-018 | Build Discord bot install flow | OAuth and guild settings. |
| KX-019 | Implement `/brief cardano` Discord command | Use public brief endpoint. |
| KX-020 | Implement `/governance action` Discord command | Use governance detail endpoint. |
| KX-021 | Implement watchlist CRUD | Authenticated API. |
| KX-022 | Implement alert rule CRUD | Authenticated API. |
| KX-023 | Implement alert event storage and dedupe | Foundation for delivery. |
| KX-024 | Implement Discord alert delivery | Configurable channel. |
| KX-025 | Implement webhook registration and signing | Authenticated API. |
| KX-026 | Implement webhook delivery retries | Queue-backed. |
| KX-027 | Add usage logging | Required for plans and abuse monitoring. |
| KX-028 | Add basic observability dashboards | API, jobs, Discord, webhooks. |

### 36.2 P1 backlog

| Ticket | Title | Notes |
|---|---|---|
| KX-101 | Build project intelligence reports | Structured AI output. |
| KX-102 | Build wallet summary endpoint | Conservative labels only. |
| KX-103 | Build report generation queue | Long-running reports. |
| KX-104 | Add `202 Accepted` job flow | For slow report endpoints. |
| KX-105 | Build Python SDK | Public and authenticated endpoints. |
| KX-106 | Create reference Discord bot repo/snippets | Builder onboarding. |
| KX-107 | Build forecast model | Forecasts, predictions, resolutions. |
| KX-108 | Add forecast Discord commands | Create, predict, resolve, leaderboard. |
| KX-109 | Publish forecast methodology | Scoring and resolution rules. |
| KX-110 | Build usage dashboard | Workspace-level usage. |
| KX-111 | Add status page | Service health and data freshness. |
| KX-112 | Add changelog | API and methodology changes. |

### 36.3 P2 backlog

| Ticket | Title | Notes |
|---|---|---|
| KX-201 | Build MCP server | Read-only tools. |
| KX-202 | Add batch endpoints | Wallet/project/governance. |
| KX-203 | Add SSE alert stream | Builder tier. |
| KX-204 | Add visual alert-rule builder | Web UI. |
| KX-205 | Add CSV/JSON exports | Analyst tier. |
| KX-206 | Add weekly digest email | Retention. |
| KX-207 | Add TypeScript SDK | If developer demand exists. |
| KX-208 | Add advanced entity clustering | Later methodology needed. |

## 37. Appendix A: OrcaLayer inspiration mapping

| OrcaLayer pattern | Kalxas adaptation |
|---|---|
| “Clean Data Layer” headline | “Clean Cardano intelligence layer.” |
| Build bots quickly | “Build Cardano intelligence bots in 60 seconds.” |
| Public REST quickstart | Public brief, governance, project endpoints. |
| Free public endpoints | Free Cardano brief and public lookups. |
| Premium higher rate limits | Builder/API tier with higher limits and webhooks. |
| Methodology page | Kalxas methodology for labels, alerts, scoring, AI summaries, forecasts. |
| SDK | Python SDK, later TypeScript. |
| MCP server | Read-only Cardano analyst MCP tools. |
| Watchlist monitor | Wallet/project/governance/stake-pool watchlists. |
| Webhooks | Push alert events to Discord, Slack-compatible endpoints, custom systems. |
| Roadmap/status discipline | Public changelog, status page, roadmap. |
| Trading bot examples | Do **not** copy. Kalxas should avoid trading-execution positioning. |

## 38. Appendix B: Product language guide

### Use these phrases

- Clean Cardano intelligence layer.
- Read-only Cardano intelligence.
- Source-linked summaries.
- Governance monitoring.
- Community alerts.
- Watchlists.
- Forecast calibration.
- Confidence-labeled analysis.
- Builder-friendly API.
- Discord-native workflows.
- AI-agent ready.

### Avoid these phrases unless legally and methodologically reviewed

- Buy signal.
- Sell signal.
- Guaranteed alpha.
- Smart money, unless defined conservatively.
- Copy trading.
- Automated trading.
- Investment advice.
- Whale identity confirmed, unless directly source-backed.
- Vote this way.

## 39. Appendix C: Definition of done for MVP

MVP is done when all of the following are true:

1. A new developer can visit `/developers`, copy a cURL command, and get a real Cardano brief response.
2. A Discord admin can install the bot, run `/brief cardano`, and configure a daily brief channel.
3. A user can create an API key, use it on an authenticated endpoint, and revoke it.
4. A user can create a watchlist item and receive a simulated or real alert in Discord.
5. A webhook endpoint can receive signed alert events and verify the signature.
6. Governance actions can be listed and summarized with source references.
7. Project profiles can be searched and fetched.
8. Generated summaries include freshness, source references, and methodology version.
9. Public methodology exists and defines all visible labels used by MVP.
10. No feature requests seed phrases, private keys, wallet signing, or transaction execution.
11. Basic observability exists for API, job queue, Discord bot, and webhooks.
12. P0 security requirements are satisfied.

## 40. Appendix D: Example homepage/developer copy

### Developer hero

> Build Cardano intelligence bots in 60 seconds.
>
> Clean governance, wallet, project, alert, and brief data for Discord communities, DAOs, dashboards, and AI agents.

### Trust line

> Kalxas is read-only. We do not custody assets, request seed phrases, execute transactions, accept bets, or provide financial advice.

### Discord install line

> Add Kalxas to Discord and get daily Cardano briefs, governance summaries, and watchlist alerts where your community already talks.

### API line

> One API for Cardano briefs, governance actions, project profiles, watchlists, alerts, forecasts, and source-linked AI summaries.

## 41. References

- OrcaLayer Developers page: https://orcalayer.com/developers
- OrcaLayer Methodology page: https://orcalayer.com/methodology
- OrcaLayer API docs: https://orcalayer.com/docs/api
- OrcaLayer Roadmap: https://orcalayer.com/roadmap
