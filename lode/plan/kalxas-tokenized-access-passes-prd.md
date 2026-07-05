---
type: PRD
title: "Kalxas tokenized access passes - Cardano-native credentials for bounded intelligence access"
status: draft
created: 2026-07-02
product_area: "Monetization, API, growth, Cardano-native distribution"
owners:
  - kalxas
source: "Operator-provided local import artifact: kalxas-tokenized-access-passes-prd.md"
---

# Kalxas tokenized access passes - Cardano-native credentials for bounded intelligence access

## 1. Summary

Kalxas should explore a Cardano-native monetization model where NFTs function as **tokenized access credentials** for paid Kalxas products, including API credits, intelligence reports, monitoring, alerts, beta endpoints, builder access, and partner-sponsored access.

The core idea is not to sell speculative collectibles or unlimited lifetime access. The stronger model is to use NFTs as portable, verifiable membership credentials that map to clearly defined server-side entitlements.

> **Recommended framing:** Kalxas Passes are tokenized memberships for API credits, intelligence reports, monitoring, and builder access.

This should be treated as an optional layer on top of Kalxas's core monetization model: subscriptions, usage-based API credits, enterprise data licensing, and paid intelligence products.

## 1.1 Relationship to Existing PRDs

This PRD extends the monetization and entitlement model already described in:

- [Kalxas Telegram intelligence bot PRD](kalxas-telegram-intelligence-bot-prd.md)
- [bean-index Datalog interface PRD](bean-index-datalog-interface-prd.md)
- [`kalxr` R interface PRD](bean-index-r-interface-prd.md)

The pass model must mesh with those plans as follows:

- Telegram remains the discovery, alerting, support, and Stars-payment surface
  for Telegram-native digital goods. A Telegram bot may recognize NFT-pass
  entitlements, but it should not sell crypto/NFT access products inside
  Telegram bot flows. In-Telegram digital goods stay on Telegram Stars.
- Tokenized passes are one entitlement source among several: Stars
  subscriptions, paid report purchases, fiat invoices, manual B2B grants,
  sponsored programs, and API contracts all grant through the same account/org
  entitlement service.
- Passes can unlock API credits, report credits, monitoring slots, private
  channels, beta flags, or dashboard/API access, but they must not unlock raw,
  unbounded Datalog queries. Datalog access remains recipe-based, guarded, and
  metered as specified in the Datalog PRD.
- Passes can support builder and analyst workflows that later consume `kalxr`
  reports, notebooks, exports, or API examples, but the R package itself remains
  a read-only client. Holding a pass should affect credentials and quotas, not
  the safety model of `kalxr`.
- The reusable implementation unit is the entitlement/credit ledger, not the
  NFT. NFT ownership is an input to entitlement resolution; server-side
  authorization remains the source of truth.

## 1.2 Critical Integration Decision

Proceed only as an optional, bounded access experiment after the core
entitlement service exists.

The first useful version is a small **Kalxas Genesis Builder Pass** pilot:
50-150 annual passes, explicit monthly credits, explicit report/monitoring
allowances, explicit commercial terms, and no lifetime unlimited access.

Do not make tokenized passes the main monetization path. They are a
Cardano-native distribution and prepaid-access layer that should sit beside:

- free discovery;
- Telegram Stars subscriptions and one-time reports;
- usage-based API credits;
- analyst exports and dashboards;
- enterprise invoices and contracts.

## 2. Problem

Kalxas needs a monetization path that fits its Cardano-native audience while preserving long-term infrastructure margins.

The platform may eventually serve several paying user types:

- Cardano builders who need intelligence APIs.
- Project teams that need dashboards, wallet/project monitoring, holder analytics, and alerts.
- DAOs and communities that need shared intelligence access.
- Analysts and power users who want deeper wallet/entity/project reports.
- Ecosystem sponsors who want to fund access for builders.
- Enterprise partners who need custom data access, SLAs, and bulk exports.

Traditional SaaS subscriptions will work for some of these users, but Kalxas can also use Cardano-native access credentials to improve distribution, early revenue, community alignment, and partner-led growth.

## 3. Opportunity

A tokenized pass model could give Kalxas a differentiated go-to-market strategy:

- Users already familiar with Cardano wallets can authenticate and prove eligibility on-chain.
- Passes can be sold, gifted, airdropped, or sponsored.
- Pass ownership can unlock API limits, reports, alerts, private channels, or beta access.
- Passes can create early community identity without requiring Kalxas to launch a token.
- Project sponsors can fund access for selected builders or communities.
- Kalxas can create scarce, high-signal early cohorts while still enforcing quotas and expiration server-side.

The model is especially relevant because Kalxas itself is an on-chain intelligence platform. Token-gated access feels native to the product category rather than bolted on.

## 4. Product Hypothesis

If Kalxas offers a limited tokenized access pass with clearly defined utility, quota, duration, and commercial terms, then Cardano builders, project teams, and power users will be willing to pay for early access because the pass provides concrete utility: API credits, intelligence reports, monitoring, alerts, and beta access.

The highest-value version is a **hybrid SaaS + usage-credit + NFT membership model**, not a one-time NFT sale with indefinite service obligations.

## 5. Goals

### Product Goals

- Validate willingness to pay for Kalxas intelligence products.
- Build an early cohort of high-signal Cardano builders and project teams.
- Package Kalxas API access in a Cardano-native way.
- Enable prepaid access to reports, alerts, dashboards, and API credits.
- Support partner-sponsored access programs.
- Create a clear entitlement system that can support both NFT and non-NFT customers.

### Business Goals

- Generate early revenue before full enterprise sales motion is mature.
- Reduce customer acquisition friction inside the Cardano ecosystem.
- Create a monetization bridge between free users and enterprise contracts.
- Preserve long-term margins through credit-based usage limits.
- Avoid indefinite infrastructure liability.

### Technical Goals

- Verify Cardano wallet ownership.
- Verify pass NFT ownership by policy ID and asset ID.
- Map pass ownership to account-level entitlements.
- Issue server-side API keys independent of the NFT itself.
- Enforce usage limits, credits, and endpoint permissions through Kalxas infrastructure.
- Support transfer, expiration, renewal, and revocation rules.

## 6. Non-Goals

Kalxas Tokenized Access Passes should not be positioned as:

- A speculative investment product.
- Equity, profit share, revenue share, or governance rights.
- A replacement for subscriptions, invoices, enterprise contracts, or fiat payment options.
- Unlimited lifetime access to Kalxas infrastructure.
- A promise that secondary market value will increase.
- The only way to access Kalxas.
- A substitute for strong API key security, rate limiting, billing, or account management.

## 7. Target Users

### 7.1 Cardano Builder

A developer building apps, dashboards, bots, wallets, analytics tools, trading tools, or community products on Cardano.

Primary needs:

- Higher API limits.
- Reliable wallet, asset, policy, and project intelligence endpoints.
- Access to beta APIs.
- Clear commercial usage terms.
- Usage-based pricing that does not require enterprise negotiation.

### 7.2 Project Team

A Cardano project, NFT collection, DeFi protocol, or ecosystem organization.

Primary needs:

- Project monitoring.
- Holder analytics.
- Wallet and treasury visibility.
- Risk and anomaly alerts.
- Custom dashboards.
- Exportable reports.

### 7.3 DAO or Community

A community that wants shared access to intelligence tools.

Primary needs:

- Multi-user access.
- Shared dashboards.
- Treasury and governance monitoring.
- Sponsored or group access.
- Reports that can be shared with members.

### 7.4 Analyst or Power User

An advanced user who wants deeper intelligence than the free product provides.

Primary needs:

- Deep wallet reports.
- Entity scoring.
- Asset/project monitoring.
- Alerts.
- Exportable intelligence.

### 7.5 Ecosystem Sponsor

A project, DAO, grant program, or partner that wants to sponsor access for builders.

Primary needs:

- Bulk issuance or sponsored passes.
- Branding or attribution.
- Usage visibility.
- Limited liability and clear expiration.

### 7.6 Enterprise Partner

A serious commercial customer that needs reliability, contracts, and support.

Primary needs:

- Custom data feeds.
- SLAs.
- Invoices and contracts.
- Dedicated support.
- Compliance-friendly access.

NFT passes should be optional for this segment.

## 8. Product Concept

A Kalxas Pass is a Cardano NFT that acts as a proof-of-access credential. The NFT itself does not directly call the API. Instead, Kalxas verifies pass ownership and maps it to an account, organization, or workspace.

High-level flow:

1. User obtains a Kalxas Pass through mint, purchase, gift, airdrop, sponsor program, or manual issuance.
2. User signs into Kalxas.
3. User connects a Cardano wallet.
4. Kalxas verifies wallet ownership through a signed challenge.
5. Kalxas checks whether the wallet holds an eligible pass NFT.
6. Kalxas maps the pass to an entitlement tier.
7. Kalxas issues API keys, dashboard access, report credits, monitoring slots, or other benefits.
8. Kalxas enforces quota, credits, rate limits, expiration, and abuse rules server-side.

Important principle:

> The NFT is the credential. The backend owns the entitlement logic.

## 9. Recommended MVP

The recommended first implementation is a small, application-based pilot called the **Kalxas Genesis Builder Pass**.

### 9.1 Kalxas Genesis Builder Pass

Purpose: validate whether Cardano builders and project teams will pay for tokenized Kalxas access.

Suggested structure:

- Limited cohort: 50-150 passes.
- Duration: 12 months of defined benefits.
- Entitlement: monthly Kalxas Credits, higher rate limits, beta API access, limited reports, and private feedback channel.
- Renewal: renewal discount after the first year.
- Transferability: allowed, but entitlement follows the NFT only after the new holder links and verifies their wallet.
- Commercial use: permitted only if explicitly included in the pass terms.
- Overages: billed separately or require upgrade.
- Messaging: utility/access focused, not investment focused.

### 9.2 MVP Benefits

Example benefits for internal planning:

- One Kalxas workspace.
- One connected organization.
- Monthly Kalxas Credit allowance.
- Higher API rate limits than the free tier.
- Access to selected beta endpoints.
- A limited number of advanced wallet/project reports per month.
- Monitoring slots for wallets, policies, projects, or assets.
- Private builder feedback channel.
- Renewal discount after 12 months.

These benefits should be finalized only after cost modeling and legal review.

## 10. Pass Types to Consider

### 10.1 Genesis Builder Pass

Best for early pilot.

Use case:

- Early API users.
- Cardano builders.
- Project teams testing Kalxas endpoints.

Suggested benefits:

- 12-month access.
- Monthly API credits.
- Higher rate limits.
- Beta API endpoints.
- Builder support channel.
- Renewal discount.

Avoid:

- Lifetime unlimited API access.
- Undefined "high limits."
- Open-ended infrastructure promises.

### 10.2 Founder Pass

Best for early community identity and long-term loyalty.

Use case:

- Early supporters.
- High-signal Cardano ecosystem users.
- Strategic partners.

Suggested benefits:

- Permanent founder badge/status.
- Ongoing discount on paid plans.
- Priority beta access.
- Optional small monthly credit allowance.
- Founder-only updates or demos.

Avoid:

- Lifetime unlimited API usage.
- Revenue share.
- Investment-like messaging.

### 10.3 Report Credit Pass

Best for concrete, margin-controlled monetization.

Use case:

- Users who want specific reports rather than subscriptions.
- Projects that need one-time intelligence deliverables.
- DAOs that want treasury or project analysis.

Possible products:

- One deep-dive project report.
- Ten wallet intelligence reports.
- One DAO treasury risk review.
- 100 monitored addresses for 30 days.
- One custom project dashboard setup.

This is likely the easiest pass type to price because it maps directly to a known deliverable.

### 10.4 Sponsored Ecosystem Pass

Best for partner-led growth.

Use case:

- A project, DAO, or fund sponsors Kalxas access for selected builders.

Example:

> "Project X sponsors 100 Kalxas Intelligence Passes for Cardano builders."

Suggested benefits:

- Sponsored access period.
- Sponsor attribution.
- Builder activation metrics.
- Limited and defined quotas.

### 10.5 Enterprise License Badge

Best as an optional on-chain credential for strategic partners.

Use case:

- Enterprise customers who want public proof of partnership or access status.

Important:

- Enterprise billing should still use contracts, invoices, SLAs, and custom account management.
- The badge should not replace legal agreements.

## 11. Entitlement Model

The pass should unlock account-level entitlements. Entitlements should be stored and enforced inside Kalxas, not hardcoded into the NFT metadata.

| Entitlement | Description | Recommended Enforcement |
|---|---|---|
| Workspace access | Enables a Kalxas workspace or organization | Account service |
| API access | Allows API key creation | API gateway |
| API credits | Monthly usage allowance | Credit ledger |
| Rate limits | Requests per second / burst limits | API gateway |
| Endpoint access | Enables specific premium endpoints | Authorization service |
| Report credits | Allows advanced reports | Report service |
| Monitoring slots | Number of wallets/projects/assets tracked | Monitoring service |
| Alert limits | Number of alert rules or notifications | Alert service |
| Beta access | Access to experimental features | Feature flags |
| Renewal discount | Discount for future paid plans | Billing system |
| Support access | Private support or builder channel | CRM/community tooling |

## 12. Credit-Based Usage Model

Kalxas should use credits instead of raw API calls because different intelligence operations have different costs.

A simple address lookup may be cheap. A wallet clustering query, entity graph query, historical export, project risk score, or deep report may be expensive.

### 12.1 Example Credit Pricing

Internal planning example only:

| Operation | Example Credit Cost |
|---|---:|
| Address balance lookup | 1 credit |
| Asset or policy metadata lookup | 2 credits |
| Wallet activity summary | 10 credits |
| Project holder summary | 15 credits |
| Risk or entity score | 25 credits |
| Alert evaluation | 25 credits |
| Historical graph query | 100+ credits |
| Bulk export | Custom / separately priced |
| Custom report generation | Custom / separately priced |

### 12.2 Benefits of Credits

- Better margin control.
- Easier endpoint-level pricing.
- More flexible than API-call limits.
- Supports both subscription and prepaid models.
- Allows sponsored credits.
- Makes expensive intelligence features easier to meter.

## 13. Functional Requirements

### 13.1 Wallet Authentication

Kalxas must allow users to connect a Cardano wallet and prove ownership through message signing.

Requirements:

- Generate a unique challenge per login/link attempt.
- Verify signed challenge server-side.
- Support common Cardano wallets.
- Allow multiple wallets per account.
- Allow one wallet to be linked to only one active account unless explicitly permitted.

### 13.2 NFT Ownership Verification

Kalxas must verify whether a linked wallet owns an eligible Kalxas Pass.

Requirements:

- Check pass ownership by policy ID and asset name/token ID.
- Support multiple pass types.
- Support snapshots and real-time ownership checks.
- Cache ownership checks to reduce infrastructure load.
- Re-check ownership on a defined interval and during sensitive operations.

### 13.3 Entitlement Resolution

Kalxas must map pass ownership to product entitlements.

Requirements:

- Maintain a pass type registry.
- Map each pass type to an entitlement package.
- Allow entitlement versioning.
- Support manual overrides for support and enterprise cases.
- Support expiration dates.
- Support renewal flows.

### 13.4 API Key Management

Kalxas must issue API keys at the account or organization level.

Requirements:

- API keys should never be derived directly from the NFT.
- Users should be able to create, rotate, and revoke API keys.
- API keys should inherit account/org entitlements.
- API usage should be tracked by key, account, organization, endpoint, and pass type.

### 13.5 Rate Limits and Credits

Kalxas must enforce usage limits server-side.

Requirements:

- Enforce requests-per-second limits.
- Enforce burst limits.
- Enforce monthly credit allowance.
- Enforce endpoint permissions.
- Support overage behavior: block, throttle, or bill.
- Show remaining usage in dashboard.
- Reset monthly allowances predictably.

### 13.6 Transfer Handling

If passes are transferable, Kalxas must define what happens when a pass moves wallets.

Requirements:

- Detect transfer during periodic ownership refresh.
- Remove or downgrade entitlement from the previous holder if they no longer hold the pass.
- Allow the new holder to claim entitlement after wallet verification.
- Prevent simultaneous entitlement use by old and new holders.
- Define grace period, if any.

### 13.7 Expiration and Renewal

Kalxas must support time-boxed benefits.

Requirements:

- Store entitlement start and end dates.
- Notify users before expiration.
- Support renewal through subscription, invoice, crypto payment, or new pass issuance.
- Downgrade expired accounts safely.
- Preserve historical usage data after expiration.

### 13.8 Reports and Monitoring

Passes may unlock report credits and monitoring slots.

Requirements:

- Track report credit balances.
- Track monitoring slot usage.
- Prevent users from exceeding active monitoring limits.
- Allow users to remove monitored entities to free slots.
- Define which report types are included.

### 13.9 Admin Tooling

Kalxas must provide internal tools for managing pass users.

Requirements:

- View pass holders.
- View wallet/account mappings.
- View entitlement status.
- View API usage and credit balances.
- Apply manual overrides.
- Revoke abusive access.
- Grant support credits.
- Export cohort analytics.

### 13.10 Abuse and Security Controls

Kalxas must protect against credential abuse and excessive infrastructure load.

Requirements:

- Rate limit by API key, account, organization, wallet, and IP where appropriate.
- Detect suspicious usage patterns.
- Allow emergency suspension.
- Prevent API key sharing where feasible.
- Add terms allowing Kalxas to restrict abusive usage.
- Keep API keys server-side and never expose provider secrets.

## 14. Non-Functional Requirements

### 14.1 Reliability

- Ownership checks should be resilient to temporary Cardano provider/indexer outages.
- Cached entitlements should have clear TTLs.
- API access should not fail unnecessarily because of short-lived chain query failures.

### 14.2 Scalability

- Entitlement checks should not run on every API request.
- API gateway should use cached entitlement state.
- Credit deductions should be efficient and auditable.

### 14.3 Observability

Kalxas should track:

- Pass ownership checks.
- Entitlement changes.
- API usage by endpoint.
- Credit consumption.
- Error rates.
- Throttling events.
- Conversion and retention by pass cohort.

### 14.4 Compliance and Legal Review

Before launch, Kalxas should review:

- Consumer protection language.
- Terms of service.
- Refund policy.
- Commercial usage rights.
- Tax treatment.
- Whether messaging creates investment expectations.
- Data licensing restrictions.
- Secondary market and royalty assumptions.

## 15. User Stories

### Builder

As a Cardano builder, I want to hold a Kalxas Builder Pass so that I can access higher API limits and beta endpoints without negotiating an enterprise contract.

Acceptance criteria:

- Builder can connect wallet.
- Builder can verify pass ownership.
- Builder can create an API key.
- Builder can see usage and remaining credits.
- Builder receives clear errors when limits are reached.

### Project Team

As a project team, I want a Kalxas pass that gives me monitoring slots and report credits so that I can track my project, holders, and risk signals.

Acceptance criteria:

- Team can create a workspace.
- Team can add monitored wallets, policies, or assets.
- Team can generate included reports.
- Team can see remaining monitoring slots and report credits.

### DAO / Community

As a DAO, I want sponsored or shared Kalxas access so that multiple contributors can monitor treasury and ecosystem activity.

Acceptance criteria:

- DAO can receive sponsored access.
- DAO can invite team members.
- Usage is tracked at organization level.
- Admin can manage seats and access.

### Sponsor

As an ecosystem sponsor, I want to sponsor Kalxas passes for builders so that I can support useful Cardano development and measure activation.

Acceptance criteria:

- Sponsor can fund a batch of passes or access codes.
- Sponsor receives aggregate activation metrics.
- Sponsored users receive defined benefits for a defined period.

### Kalxas Admin

As a Kalxas admin, I want to manage pass entitlements so that I can support users, prevent abuse, and understand pass economics.

Acceptance criteria:

- Admin can view pass-linked accounts.
- Admin can see usage by pass type.
- Admin can apply overrides.
- Admin can revoke abusive users.
- Admin can export cohort metrics.

## 16. Technical Architecture

### 16.1 High-Level Flow

```text
Cardano Wallet
    -> Wallet Signature Verification
        -> NFT Ownership Verifier
            -> Entitlement Service
                -> Account / Organization Workspace
                    -> API Key Service
                        -> API Gateway
                            -> Kalxas Intelligence APIs
                                -> Credit Ledger + Usage Analytics
```

### 16.2 Core Components

| Component | Responsibility |
|---|---|
| Wallet Auth Service | Verifies wallet ownership through signed challenges |
| NFT Ownership Verifier | Checks pass ownership by policy ID / asset ID |
| Pass Registry | Defines valid pass types and metadata |
| Entitlement Service | Maps pass ownership to product permissions |
| Account/Org Service | Associates users, wallets, passes, and teams |
| API Key Service | Issues and manages API keys |
| API Gateway | Enforces rate limits, endpoint permissions, and credits |
| Credit Ledger | Tracks monthly and prepaid credit usage |
| Billing Service | Handles subscriptions, renewals, overages, and invoices |
| Admin Console | Supports operations, overrides, and abuse management |
| Analytics Pipeline | Tracks conversion, retention, usage, and margins |

### 16.3 Suggested Data Model

```text
PassType
- id
- name
- policy_id
- asset_selector
- entitlement_package_id
- duration_days
- transferable
- active

PassInstance
- id
- pass_type_id
- asset_id
- current_wallet
- claimed_account_id
- claimed_org_id
- first_claimed_at
- last_verified_at
- status

EntitlementPackage
- id
- name
- api_credit_allowance_monthly
- rate_limit_rps
- burst_limit
- enabled_endpoints
- report_credits_monthly
- monitoring_slots
- alert_limit
- beta_access
- renewal_discount

AccountEntitlement
- id
- account_id
- org_id
- source_type
- source_id
- entitlement_package_id
- starts_at
- expires_at
- status

CreditLedger
- id
- account_id
- org_id
- period_start
- period_end
- credits_granted
- credits_used
- credits_remaining
- source
```

## 17. Pass Lifecycle

### 17.1 Issuance

Passes may be issued through:

- Public mint.
- Application-based mint.
- Manual airdrop.
- Partner-sponsored allocation.
- Direct sale.
- Enterprise issuance.

For the first MVP, an application-based mint or manual allocation is recommended to keep the cohort high-signal.

### 17.2 Claim

- User logs into Kalxas.
- User connects wallet.
- User signs challenge.
- Kalxas verifies pass ownership.
- User claims pass benefits to an account or organization.

### 17.3 Active Use

- User creates API key.
- User consumes credits.
- User generates reports.
- User configures monitoring and alerts.
- Kalxas tracks usage, limits, and margin.

### 17.4 Transfer

- Pass moves to another wallet.
- Kalxas detects ownership change.
- Prior account is downgraded after grace period or immediate refresh.
- New holder can claim benefits.

### 17.5 Expiration

- Time-boxed entitlements expire.
- User receives renewal reminders.
- Account is downgraded if not renewed.
- NFT may remain as badge/status even after utility period ends.

### 17.6 Renewal

Possible renewal mechanisms:

- Credit card subscription.
- Crypto payment.
- Invoice.
- New annual pass.
- Renewal discount unlocked by existing pass.

## 18. Pricing and Packaging Considerations

Final pricing should be determined after cost modeling. The first pass should prioritize learning and high-signal adoption over maximum revenue.

### 18.1 Pricing Inputs

Kalxas should estimate:

- Cost per endpoint class.
- Average credits consumed by expected users.
- Storage/indexing cost.
- Alert processing cost.
- Support cost.
- Report generation cost.
- Gross margin target.
- Price of comparable data/API tools.
- Willingness to pay from interviews.

### 18.2 Packaging Rules

Recommended rules:

- Do not sell unlimited access.
- Do not sell undefined "high limits."
- Use monthly credits.
- Separate cheap lookups from expensive intelligence operations.
- Reserve bulk exports and custom reports for higher tiers.
- Make commercial usage explicit.
- Keep fiat subscription available.
- Allow overages only after billing support exists.

## 19. Risks and Mitigations

| Risk | Description | Mitigation |
|---|---|---|
| Lifetime liability | One-time sale creates permanent service cost | Use annual benefits, credits, and renewals |
| Infrastructure abuse | Users consume expensive endpoints heavily | Credit model, rate limits, endpoint pricing |
| Legal / compliance risk | Pass could be misunderstood as investment | Utility-focused language, legal review, no appreciation promises |
| Enterprise friction | Serious customers may not want NFT access | Keep subscriptions, invoices, and contracts available |
| Wallet loss | User loses access to pass wallet | Define recovery policy; consider account-level grace/manual review |
| Transfer confusion | Access follows NFT unexpectedly | Clear transfer rules and dashboard status |
| Secondary market expectations | Users expect resale value or royalties | Do not depend on secondary royalties; avoid speculative messaging |
| Entitlement rigidity | NFT metadata locks in bad benefits | Keep entitlement logic server-side and versioned |
| Provider/indexer outage | Ownership checks fail temporarily | Cache entitlement state and use graceful degradation |
| Margin risk | Included credits cost more than pass revenue | Start small, monitor usage, revise future cohorts |
| Reputation risk | Users dislike benefit changes | Make duration, limits, and renewal terms explicit |

## 20. Success Metrics

### Activation

- Number of passes claimed.
- Claim rate after mint/issuance.
- Percentage of pass holders who create API keys.
- Percentage of pass holders who generate reports or configure monitoring.

### Usage

- API requests by endpoint.
- Credits consumed per account.
- Credits consumed per pass type.
- Monitoring slots used.
- Reports generated.
- Alert rules created.

### Revenue

- Initial pass revenue.
- Renewal revenue.
- Subscription conversion from pass holders.
- Overage revenue.
- Sponsored access revenue.
- Enterprise leads sourced from pass users.

### Retention

- Monthly active pass holders.
- API retention by cohort.
- Renewal rate.
- Conversion to paid subscription or enterprise tier.

### Economics

- Gross margin by pass type.
- Infrastructure cost per pass holder.
- Support cost per pass holder.
- Average revenue per pass holder.
- Credit burn rate vs. allowance.

### Growth

- Number of builders using Kalxas in shipped products.
- Number of partner-sponsored passes.
- Referral or invite conversion.
- Public case studies from pass holders.

## 21. MVP Acceptance Criteria

The MVP should not launch until these conditions are met:

- Kalxas can verify Cardano wallet ownership.
- Kalxas can verify ownership of pass NFTs by policy ID and asset ID.
- Kalxas can map a pass to an account or organization entitlement.
- Kalxas can issue, rotate, and revoke API keys.
- Kalxas can enforce rate limits and monthly credits.
- Kalxas can show usage and remaining credits to users.
- Kalxas can downgrade expired or transferred passes.
- Kalxas can manually override entitlements for support cases.
- Kalxas has clear terms for duration, transferability, commercial use, expiration, and abuse.
- Kalxas has basic analytics for usage, cost, and conversion.

## 22. Open Questions

### Product

- What is the first pass type: Builder Pass, Founder Pass, Report Pass, or Sponsored Pass?
- Should the first cohort be application-based, public mint, invite-only, or manually allocated?
- How many passes should exist in the first cohort?
- Which benefits are included in the first 12 months?
- Should benefits attach to an individual account or an organization workspace?
- Should pass holders get access to private Discord/Telegram/Slack channels?

### Pricing

- What should the first pass cost?
- Should pricing be in ADA, stablecoin, fiat, or multiple options?
- What is the target gross margin?
- How many monthly credits can be safely included?
- Will overages be available at launch?
- What is the renewal price?

### Legal / Terms

- How should commercial API usage be defined?
- Are pass benefits transferable with the NFT?
- Is there a grace period after transfer?
- What happens if a user loses their wallet?
- What benefits, if any, remain after expiration?
- What disclaimers are required to avoid investment-like interpretation?

### Technical

- Which wallet connectors should be supported first?
- Which Cardano data source should be used for ownership verification?
- How often should ownership be refreshed?
- Should entitlements be checked on login, API key creation, API request, or scheduled interval?
- How should multiple passes in one wallet be handled?
- How should organization-level access work if the pass is held by one admin wallet?

### Go-to-Market

- Which Cardano builders should be invited to the first cohort?
- Should strategic projects receive free or discounted passes?
- Should sponsors be able to fund access for others?
- What case studies would validate this model?
- What public messaging best emphasizes utility without speculation?

## 23. Rollout Plan

### Phase 0 - Validation

- Interview 10-20 Cardano builders, project teams, analysts, and DAO operators.
- Validate which benefits they would pay for.
- Estimate endpoint costs and report-generation costs.
- Draft pass terms and commercial usage language.
- Decide whether to launch with annual access, report credits, or sponsored access first.

### Phase 1 - Internal Prototype

- Build wallet signature verification.
- Build pass ownership checker.
- Build entitlement service.
- Build credit ledger.
- Connect entitlements to API gateway.
- Add admin tools for manual overrides.
- Test with internal wallets and test pass assets.

### Phase 2 - Private Genesis Cohort

- Issue 50-150 Genesis Builder Passes.
- Prioritize high-signal builders and project teams.
- Provide defined 12-month benefits.
- Monitor usage, support needs, and infrastructure cost.
- Collect feedback on API endpoints, dashboards, reports, and pricing.

### Phase 3 - Public Monetization

- Launch paid subscriptions and/or public passes based on pilot data.
- Add renewal flows.
- Add overage billing.
- Add report credit packs.
- Publish clear pricing and terms.

### Phase 4 - Sponsored and Enterprise Programs

- Enable partner-sponsored passes.
- Create enterprise license badges as optional credentials.
- Package custom dashboards, data feeds, and SLAs separately from NFT access.

## 24. Critical Review

### What Fits

Tokenized access passes fit Kalxas better than a speculative token because they
map directly to concrete utility: credits, reports, monitoring slots, beta
access, API keys, and sponsored builder access. The model is especially natural
for a Cardano-native intelligence platform because pass ownership can be
verified using the same read-only chain intelligence substrate the product is
already building.

The concept also meshes with the Telegram bot PRD if the bot treats passes as
an entitlement source, not as the place where NFT sales happen. Telegram remains
the Stars-native payment and alert surface. Pass issuance and wallet linking
remain a separate web/wallet flow.

### What Must Be Tightened

The product should not launch before Kalxas has a real entitlement service,
credit ledger, API-key service, and support override path. Without those pieces,
the NFT would be carrying product promises the infrastructure cannot safely
enforce.

The first cohort should be application-based or manually allocated, not a broad
public mint. A small cohort protects support capacity, allows usage/cost
measurement, and avoids speculative-market pressure before the commercial terms
are proven.

The pass must not promise permanent or unlimited infrastructure. Founder status
can be permanent; utility allowances should be time-boxed, quota-bounded, and
renewable.

### Hard Constraints

- No investment, profit-share, governance, or appreciation framing.
- No unlimited lifetime API/report/alert access.
- No pass metadata that hardcodes benefits too tightly to revise future cohorts.
- No Telegram bot sale flow for crypto/NFT access products.
- No bypass around Datalog query guards, API rate limits, report budgets, or
  abuse controls.
- No enterprise replacement: serious customers still need contracts, invoices,
  SLAs, and support.

### Verdict

Keep this as future work and prepare it as a pilot once entitlement plumbing is
already needed for the Telegram bot, API keys, Team contracts, and analyst
plans. The strongest launch candidate is the Genesis Builder Pass: 50-150
annual, credit-based credentials for high-signal builders and project teams.

## 25. Recommended Decision

Kalxas should add tokenized access passes to the future work list as a promising monetization and growth experiment.

Recommended first version:

> **Kalxas Genesis Builder Pass:** a limited, annual, credit-based NFT access pass for early Cardano builders and project teams.

Key constraints:

- Annual benefits, not lifetime unlimited access.
- Credit-based usage, not raw unlimited API calls.
- Server-side entitlement enforcement.
- Explicit commercial terms.
- Fiat and enterprise billing remain available.
- Small cohort first, then expand based on usage and margin data.

## 26. Future Work List Entry

```markdown
- [ ] Explore Kalxas Tokenized Access Passes
  - Idea: Use Cardano NFTs as tokenized access credentials for Kalxas API credits, intelligence reports, monitoring, beta access, and sponsored builder access.
  - Recommended MVP: Limited Genesis Builder Pass cohort with 12-month benefits, monthly credits, higher API limits, report credits, and beta API access.
  - Key constraint: Avoid lifetime unlimited access; enforce all benefits server-side through credits, rate limits, expiration, and commercial terms.
  - Status: Future Work / Idea
```

## 27. Notes

This concept should be evaluated as a monetization layer, not as the entire Kalxas business model. The most durable model remains:

- Free tier for discovery.
- Pro subscription for analysts and teams.
- Usage-based API credits for builders.
- Enterprise data licensing for serious customers.
- Optional tokenized passes for Cardano-native distribution, early cohorts, prepaid access, and sponsor programs.
