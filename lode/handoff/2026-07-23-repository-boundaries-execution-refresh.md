---
type: Report
title: "Repository-boundary execution plan refresh — 2026-07-23"
date: 2026-07-23
---

# Repository-boundary execution plan refresh — handoff

> **Superseded ownership target:** the measurements and hot-lane findings remain useful, but the
> two-repository end state below was replaced later on 2026-07-23 by the
> [three-owner boundary](../reports/2026-07-23-three-owner-repository-boundary.md). Read the updated
> execution plan and the
> [three-owner handoff](2026-07-23-three-owner-repository-boundary.md) before issuing packages.

## Landing state

- The historical execution-plan change was rebased and fast-forwarded into local `master` as
  `f1c8a654ed6c90f700f51cbd8fd29efe382b7ec7`.
- The current-state report and refreshed execution plan were committed as
  `c7a14703805850c51269928abd5b19738443c689` and fast-forwarded into local `master`.
- Review basis for the refresh: accepted local master
  `f1c8a654ed6c90f700f51cbd8fd29efe382b7ec7`, compared with the historical plan basis
  `5125dc37b1b1904009671eeb511501b117078354`.
- Scope was tracked source/build/workflow/config/documentation state. No production, test, build,
  deployment, credential, live-service, artifact, remote-repository, release, or infrastructure state
  changed.
- The old plan worktree and its merged branch/transient backup were deleted. The refresh worktree is
  disposable after this handoff lands. Nothing was pushed.

## Read first

1. [Current-state refresh report](../reports/2026-07-23-repository-boundaries-current-state-refresh.md)
2. [Refreshed execution plan](../plan/2026-07-18-repository-boundaries-and-lean-execution.md)
3. [Repository-boundary architecture report](../reports/2026-07-17-repository-boundaries-and-lean-architecture.md)
4. [Historical execution-plan handoff](2026-07-18-repository-boundaries-execution-plan.md)
5. [CNT/DEX handoff](2026-07-02-cnt-dex.md)

## Accepted state represented by these documents

- The broad source boundary is unchanged: Cardano Bean retains correctness core, node, producer,
  relay, wallet for now, and core verification/tooling; the initial Kalxas repository owns bean-index,
  the sentry family, coordinator/API Workers, ClickHouse product contracts, Kalxas deployment
  definitions, and product documentation.
- A direct source move is still blocked on supported immutable core artifacts, explicit ownership and
  API decisions, reverse-edge removal/disposition, repository-local builds, and executable
  dual-repository compatibility.
- The audit basis contains 29 Gradle projects, but the dependency-direction checker classifies only 19;
  `from-genesis-indexer` and all nine sentry projects remain invisible to that gate.
- The candidate Kalxas JVM production surface currently imports 142 distinct retained core types; this
  is inventory evidence, not an accepted public API.
- `bean-commons` is now load-bearing through node-app's `SentryChainClient` use of `BoundedJson`; it is
  no longer an unused-placeholder removal candidate and is not automatically an exported API.
- Retained Cardano Bean code now consumes Kalxas `GET /v1/chain` for passive fork/adoption evidence.
  D-11 requires an owner to retain that client/tools behind a hard provider/consumer compatibility
  contract, or move the sentry-specific passive tools with Kalxas while retaining active N2N tooling.
- Replay/resume/checkpoint/Mithril/fork/follow/Mempool/relay/Leios paths are a hot correctness lane.
  Structural packages in that lane require a fresh base, complete characterization, and an explicit
  quiet-window decision.
- Wallet remains in Cardano Bean. Its balance/rewards/exact-fee/flood expansion increases later product
  and tooling-separation pressure but does not establish an independent release/security lifecycle.

## Blockers and pickup points

The plan is proposed, not blanket authorization to dispatch packages or perform a source cut.

1. Appoint the owner/coordinator and record a fresh literal accepted `BASE_SHA` plus exclusive lane
   leases; do not reuse either historical SHA as an execution default.
2. Run PKG-00B at that base and reconcile its exact counts with the refresh report.
3. Accept D-10 before PKG-01, D-08 before compatibility characterization, and D-11 before deciding the
   passive `/v1/chain` client/tool disposition.
4. Begin with bounded architecture-control and characterization work: PKG-01, PKG-03, and PKG-04 when
   their decisions and lanes are available; PKG-03B follows for the accepted D-11 disposition.
5. Keep PKG-10, PKG-13A, PKG-14, LEAN-01, and LEAN-04 blocked until their live core paths are quiet and
   their current regression closure is recorded.
6. Do not create the Kalxas remote, publish artifacts, move/remove source, or change deployment
   authority without the plan's explicit owner gates.

D-01A/B, D-02A/B, and D-03 through D-11 remain non-delegable owner decisions. D-01B and D-02B require
the later evidence-producing packages and must not be accepted prematurely.

## Verification

Verified for the refreshed documentation content:

    git diff --check master...HEAD
    bash scripts/lode-index.sh --check
    nix develop --accept-flake-config -c make docs-check

The diff and generated-index checks are green. The repository-wide documentation gate remains red with
exactly the existing unrelated baseline:

- missing `lode/handoff/2026-07-15-remediation-implementation-handoff.md`;
- missing `lode/reports/2026-07-15-code-security-review.md`;
- missing OKF frontmatter in `lode/research/consensus/follow-stall-all-peers-wedge.md`.

Do not advance `.tech-debt-baseline` or disguise those failures as part of split-plan work.

## Next safe move

Treat the current-state report and refreshed plan as the governing preparation documents. The next
safe implementation move is coordinator setup plus PKG-00B and the decisions needed for the first
bounded train. Re-audit the base and leased paths immediately before issuing any package; the current
metrics are evidence from `f1c8a654e`, not permanent constants.
