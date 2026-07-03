---
type: Report
title: "Relay/sentry audit handoff"
date: 2026-07-03
---

# Relay/sentry audit handoff

Use this file to page the audit state back into context. It is a navigation and pickup note, not a
new capability claim.

## Landing state

- Worktree: `/Users/angerman/Projects/iohk/bean-relay-sentry-audit`
- Branch: `audit/relay-sentry-20260703`
- Base commit at worktree creation: `54ff6bc5e55cabf0cfa0fd84411a66af09abd0f6`
- Scope: static code/security audit of relay, mux, sentry protocol/agent, Cloudflare coordinator/API,
  and Fly deployment config.
- No production systems, secrets, Fly state, or Cloudflare deployment state were queried.
- No code fixes were applied in this audit pass; only lode documentation was added.

## Read first

1. [Relay and sentry code/security audit - 2026-07-03](../reports/2026-07-03-relay-sentry-code-security-audit.md)
   - full finding catalogue and prioritized fix plan.
2. [CLAUDE.md](../../CLAUDE.md) - repository operating rules, branch rules, and lode conventions.
3. [Runbook - feed the bean-sentry mempool](../runbooks/sentry-mempool-feed.md) - production sentry
   fleet/coordinator/R2 body path.
4. [CNT/DEX review-fix handoff - 2026-07-02](2026-07-02-cnt-dex.md) - current sentry/CNT/DEX
   production evidence constraints.

## Current accepted state

- The audit has identified code-grounded defects and design risks; it does not prove production
  exploitability or current deployment misconfiguration.
- Highest-priority confirmed issues are:
  - Cloudflare coordinator fail-open behavior when `AUTH_TOKEN` is absent.
  - Missing block body identity verification in relay and sentry fetch paths.
  - Forward reanchor can strand retained downstream cursors across a gap while advertising a higher
    tip.
  - `PeerSelectionOutbound` demotion/reactivation lifecycle risk.
  - Pre-auth and uncapped producer upstream-listener surface.
  - Optimistic body refs that can outlive failed async storage.
  - Mux scanner/transport hardening gaps.
- `RelayServer` already contains useful patterns to reuse: connection caps, per-IP caps, IPv6 /64
  grouping, PROXY protocol identity recovery, per-peer violation attribution, and mux-close
  supervision for responder threads.

## Blockers and pickup points

- Production impact needs operator evidence before claiming live exposure:
  - Cloudflare Worker secret/deploy state for `coordinator.kalxas.com`.
  - Fly machine process-group inventory for `bean-relays`.
  - Sentry body drop counters and R2 miss samples for `raw/<network>/<kind>/<id>`.
- The audit did not run the full Gradle suite. Fix work should add focused regression tests first,
  then run the relevant module suites.
- Do not change relay topology or production setup while fixing code. The near-term goal is to make
  existing relays stay hot and serve correct bytes, not to replace the deployment model.

## Verification already run

- `make` at repo start, per `CLAUDE.md`, to list targets.
- Static code inspection with `rg`, `sed`, and `nl` across relay, mux, sentry, coordinator, and
  Cloudflare/Fly config.
- Subagent narrow passes:
  - mux hardening pass returned six mux findings.
  - Cloudflare/Fly pass returned six cloud findings.
  - gpt-5.5 relay verifier added the reanchor-gap, hard-fork era-gate, and cold-refetch latency
    findings.
  - two broad explorer passes overran output limits and were closed without usable findings.

## Next safe move

Start a fix branch from this audit branch or fresh `master`, then implement in this order:

1. Cloudflare coordinator fail-closed secret handling.
2. Shared verified block-body helper wired through relay and sentry body fetch paths.
3. `WindowedChainReader` forward-reanchor gap handling.
4. `PeerSelectionOutbound` lifecycle regression and fix.
5. Upstream-listener pre-auth protocol gating and connection caps.
6. Truthful body storage events/refs and shutdown drain behavior.
7. Mux scanner/bearer/framing hardening.
8. Shared relay era-capability gate plus cold swarm body refetch latency bounds.

After each batch, run focused module tests plus `bash scripts/lode-index.sh --check`, then update this
handoff if any findings are accepted, deferred, or disproven.
