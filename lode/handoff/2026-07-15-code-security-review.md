---
type: Report
title: "Code and security review handoff"
date: 2026-07-15
---

# Code and security review handoff

> **Historical review handoff.** This records the state at reviewed commit `03b266328`. The review
> and remediation branches were subsequently integrated. Do not use the open/closed labels below as
> current code status; use the
> [remediation landing handoff](2026-07-16-remediation-landing.md) and later subject-specific
> handoffs instead.

This is a navigation and pickup note. It does not add capability or closure claims beyond the linked
review evidence.

## Landing state

- Worktree: `/Users/angerman/Projects/iohk/bean-review-20260715`.
- Branch: `review/2026-07-15-code-security`.
- Reviewed source commit: `03b2663282e220e3631571de6c85f2635416630a`.
- Review artifacts are documentation-only; no production source or deployment was changed.
- Nothing was pushed or merged. Record the final review commit here after it is created.

## Read first

1. [Current code/security review](../reports/2026-07-15-code-security-review.md) - current findings,
   evidence, corrected prior conclusions and remediation architecture.
2. [2026-07-03 security audit](../reports/2026-07-03-security-audit/README.md) - historical full
   low-risk catalogue; use its fixed/superseded warnings.
3. [2026-07-13 node/relay/sentry review](../reports/2026-07-13-node-relay-sentry-deep-review.md) -
   historical findings whose subsequent regression-backed fix series is now on master.
4. [Conway fuzzer surface](../research/fuzzing/conway-tx-surface.md) - pinned strict transaction
   construction/rejection catalog.

## Current accepted state

- STATE-01 and POOL-01 are new high-confidence mutation-order/state-invariant defects grounded in
  current source.
- The July 3 Conway strictness, Byron witness, Plutus allocation, coordinator identity, storage,
  Mithril and selected secret-lifecycle findings remain open or partially mitigated as described in
  the current review.
- The July 13 node/relay/sentry headline findings were followed by fixes before the reviewed commit;
  they are not current findings unless a new regression is demonstrated.
- Public-network producer snapshot verification defaults to strict. Non-producer public nodes still
  default to warning-only.
- The full default test/policy gate is not green at the reviewed commit for three separately recorded
  reasons: scheduled tech-debt sweep, stale tx-fuzzer contract, environment-sensitive concurrency
  benchmark.

## Blockers and pickup points

- Do not enable new consensus enforcement based only on this review. Conway fixes need reject-side
  differentials against the pinned node/ledger oracle.
- STATE-01 should start with injected failures after each sink/decode/mutation step. Acceptance is
  chain tip and every state digest unchanged after failure, with clean retry.
- POOL-01 should start with a pure reference model and two regressions: invalid admission cannot evict,
  and an evicted parent cannot remain resolvable in the working overlay.
- CLOUD-01 needs a decision on where Cardano tx ID and block-header hash verification lives in the
  Cloudflare Worker. Do not substitute raw SHA-256 for those identities.
- Existing R2/raw-object contents need an audit/quarantine plan after ingestion verification lands.

## Verification already run

- `make`
- `nix develop -c make verify-rules` (license/trailers pass; scheduled tech-debt stop)
- `nix develop -c make test` (deterministic tx-fuzzer failure)
- isolated `N2nConsumerFuzzTest.adversarialTxsDeliveredInWindowAreNeverAdmitted` rerun (same failure)
- `nix develop -c gradle check -x :tx-fuzzer:test` (bean-index benchmark failure; 1/1682, 3 skipped)
- two isolated `ConcurrentReadBenchmark.readsScaleWithCoresUnlikeTheOldMonitor` runs (same failure)
- `nix develop -c make docs-check` (passed; existing July 13 binary-file warning remains)

## Next safe move

Fix STATE-01 first behind failure-injection tests, then POOL-01 behind a pure-model invariant test.
Keep those patches separate from the broader `StrictCbor` and immutable hash/value-type refactors so
each state correction can be reviewed and landed independently.
