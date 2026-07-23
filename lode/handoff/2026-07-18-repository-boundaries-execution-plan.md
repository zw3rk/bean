---
type: Report
title: "Repository-boundary execution plan — 2026-07-18"
date: 2026-07-18
---

# Repository-boundary execution plan — handoff

> **2026-07-23 landing update:** this documentation branch was rebased and fast-forwarded into local
> `master` as `f1c8a654ed6c90f700f51cbd8fd29efe382b7ec7`; the merged worktree, feature branch, and transient
> prerebase backup were deleted. The plan was then re-audited at that integrated tip. Read the
> [current-state refresh](../reports/2026-07-23-repository-boundaries-current-state-refresh.md) and
> [the newer refresh handoff](2026-07-23-repository-boundaries-execution-refresh.md) before issuing
> packages. Nothing was pushed.

## Landing state

- Branch: `plan/architecture-execution-2026-07-18`.
- Worktree: `/Users/angerman/Projects/iohk/bean-architecture-execution-plan`.
- Base and reviewed master: `5125dc37b1b1904009671eeb511501b117078354`.
- Scope: reconcile the existing architecture report against recent master and create an execution-grade
  plan for multiple Codex Spark agents.
- No production/test/build/deployment code, live service, infrastructure, secret, remote repository,
  release, tag, or deployment was changed.
- This branch is documentation-only and is not merged or pushed by this handoff.

## Read first

1. [Multi-agent execution plan](../plan/2026-07-18-repository-boundaries-and-lean-execution.md)
2. [Updated repository-boundary report](../reports/2026-07-17-repository-boundaries-and-lean-architecture.md)
3. [Original architecture-review handoff](2026-07-17-repository-boundaries-and-lean-architecture.md)
4. [Kalxas platform state of the union](../reports/2026-07-03-kalxas-platform-state-of-the-union.md)
5. [CNT/DEX handoff](2026-07-02-cnt-dex.md)

## Accepted state represented by these documents

- Recent master changes do require a report update, but do not change the extraction verdict, proposed
  Kalxas path set, or hard source-cut gates.
- The broad Kalxas extraction remains a sensible target only after explicit boundary, artifact,
  reverse-dependency, repository-local build, and dual-repository compatibility gates.
- Relay remains with Cardano Bean. Its lean in-repo distribution must preserve deployed network-follow,
  shared-window freshness, reanchor, rollback, and Fly configuration.
- Wallet remains in Cardano Bean for this cut. The new headless CLI makes a later product split more
  credible and increases the value of a supported shared N2C facade, but does not supply an independent
  release/update/security lifecycle.
- Core/node/relay correctness paths are currently a hot lane because recent nonce, follow, and Leios
  work plus the deployed #199 forge-drain/bookkeeping fix are active. Structural Spark work in that
  lane must wait for an explicit freeze.
- The plan distinguishes hard source-cut gates from later deployment-authority gates and removes the
  prior ambiguity about whether full bean-index modularization or all sentry/data hardening blocks a
  source-only ownership cut.
- A local Maven rehearsal alone is insufficient: the hard gate now includes owner-authorized immutable
  publication to the approved durable repository, clean-machine retrieval, all-configuration source-
  dependency closure, and durable dual-repository workflow definitions before old source is removed.

## Blockers and pickup points

The first implementation train requires coordinator setup plus the named decision inputs; it is not
yet safe to issue every package blindly:

1. Name the owner/coordinator and accept the decisions that apply to the next package.
2. Supply a fresh accepted `BASE_SHA`; never reuse the plan's historical SHA silently.
3. Create the coordination handoff and record explicit lane leases.
4. Accept D-10's all-module classification before requiring PKG-01 to make the current graph green.
5. Accept D-08's exact compatibility baseline or first-release bootstrap rule before PKG-03/PKG-04.
6. Run PKG-00B if a fresh reproducible baseline dossier does not already exist.
7. Then start PKG-01 dependency truth, PKG-03 wallet HTTP characterization, and PKG-04 sentry wire
   characterization in three separate worktrees. PKG-02 waits for the tooling/root lane and a free
   implementation slot.
8. Require the exact evidence-return template and have the coordinator reproduce red/green evidence
   before any ff-only merge.

Owner decisions D-01A/B, D-02A/B, and D-03 through D-10 are non-delegable. D-01B and D-02B remain
blocked until their producing packages return reviewed evidence. A Spark agent must return evidence and stop when
one is needed. Publishing, remote creation, the actual source cut, and all deployment packages remain
owner/operator actions.

## Verification

Run from this branch/worktree:

    git diff --check
    bash scripts/lode-index.sh --check
    nix develop --accept-flake-config -c make docs-check

Known baseline for the repository-wide documentation gate before these changes:

- missing `lode/handoff/2026-07-15-remediation-implementation-handoff.md`;
- missing `lode/reports/2026-07-15-code-security-review.md`;
- missing OKF frontmatter in `lode/research/consensus/follow-stall-all-peers-wedge.md`.

These unrelated active-workstream failures must be reported separately from regressions in this
documentation branch. Do not advance `.tech-debt-baseline` merely to make the broader gate green; the
overdue debt sweep is separate work.

## Next safe move

Review and accept this documentation branch. If it is accepted, ff-merge it into a clean local master.
Then appoint the coordinator, refresh `BASE_SHA`, record D/lease state, and issue only the three first
train packages named above. Do not create the Kalxas remote, move source, publish artifacts, or deploy
anything at that point.
