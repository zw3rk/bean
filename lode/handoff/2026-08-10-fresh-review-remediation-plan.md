---
type: Handoff
title: "Fresh adversarial review — critical review and remediation plan"
date: 2026-08-10
source_report: lode/reports/2026-08-10-fresh-adversarial-defensive-code-review.md
base_branch: fix/204-incomplete-withdrawal-drain
base_head: 233c1f1ca1d487d37ea8d2d867b814b59fe1bd91
readiness: READY_ZW3RK_NODE_ONLY
---

# Fresh review — critical review and remediation plan

Owner instruction: implement the fresh review findings using multiple subagents. This document is
the critical review that shapes that work and **overrides a naive "fix all 28" reading**.

## Hard constraints (unchanged)

- **No push. No deploy. No credentials. No live systems.** Local commits only.
- **Bean is the live mainnet block producer.** Any change that rejects what the node currently
  accepts is a production risk. Enforcement stays **default-OFF / owner-gated**.
- TDD: failing negative + positive liveness case per finding, before or with the fix.
- **Teeth-check every fix**: delete it, observe the negative fail, restore, observe green.
- Never weaken or delete an existing test. Stop and report instead.
- Per-track **git worktrees**. No two tracks share a production file.

## BLOCKING PRECONDITION — do this before any new remediation

`make check` is **red**, and has been across two consecutive reviews. The previous tranche of 20
commits therefore has **no green full-suite result**. Adding 28 more findings on top of unverified
work compounds risk instead of reducing it.

**Track 0 (do first, alone):**

1. Resolve the failing fixtures — at minimum `Regression_genesis_rebuild_reconnect_no_rewind` —
   to a green `make check --rerun-tasks`.
2. Prove for each failure whether it is a stale synthetic fixture **or** a real defect in the
   storage-recovery rewrite that landed hours ago (Track A, `8d6d3f606`). Do not assume the former.
   The failing test covers a resume path; Track A rewrote what a writable reopen accepts. That
   adjacency must be excluded by evidence, not by characterisation.
3. **Owner decision required**: the fresh handoff says the synthetic checkpoint/fast-restart
   positive fixtures must not change without separate authorization. If the green suite requires
   changing them, STOP and report — do not change them. That is the owner's call, not ours.

No tranche below starts until Track 0 is green or explicitly waived by the owner.

## What NOT to do in this pass

**Do not implement the optional-feature findings yet**: ADR-11 (Leios retention), ADR-13, ADR-19,
ADR-20, ADR-21, ADR-22 (Mithril signer/snapshot tools), ADR-14 (Byron from-genesis replay), ADR-24
(default-off ledger checkpoint), ADR-25, ADR-26. They are real but sit behind flags or tools that
are not in the production default path. Record them; do not spend this pass on them.

**Two exceptions to raise with the owner rather than defer silently:**

- **ADR-12 — Mithril signer period-0 KES copy defeats forward erasure.** This is a key-lifetime
  issue. Forward erasure is the property that limits damage from a key compromise. If the Mithril
  signer is ever run with real pool keys, this outranks most of the High list. Ask the owner
  whether the signer is in use before deferring it.
- **ADR-14 — Byron from-genesis replay mutates without witness/value/OBFT enforcement.** Deferring
  is fine, but it interacts with ADR-04 (see below).

## Critical notes on the tranche-1 findings

### ADR-04 (bootstrap witnesses) — highest false-reject risk in the set

Bootstrap/Byron addresses legitimately exist on mainnet, and `Addresses.paymentCredentialOf`
deliberately returns `null` for them (header bit 7), which is exactly why they currently need no
witness. "Fail closed on bootstrap inputs" without correct Byron witness semantics will reject
historical blocks and **wedge the node on its own chain**.

Required: implement real bootstrap-witness verification, prove it against **settled history**
(differential, zero false-rejects) before enforcing, and land it default-OFF. Coordinate with
ADR-14 — the same Byron semantics gap underlies both. If Byron witness support is not being
implemented now, ADR-04 must fail closed only behind a flag that is off by default.

### ADR-03 (child block-number succession) — overlaps work that just landed

Track B's H-01/H-02 fork-adoption work landed hours ago and is unverified (red suite). ADR-03 says
the **normal forward** path omits `child.blockNo == parent.blockNo + 1`. Build the single
contextual chain-extension predicate the report recommends and route **both** the forward and fork
paths through it — do not add a second, divergent check beside Track B's. One predicate, both
callers, or this recurs.

### ADR-16 / ADR-17 — overlap Track A's storage rewrite

ADR-16 (appended-but-unforced published as settled) and ADR-17 (same-size sidecar/segment
corruption trusted) sit directly on the code Track A just rewrote for H-07/H-08. Do these in the
**same** worktree as any Track 0 storage work, sequentially. Two agents in that file will collide.

### ADR-05/06/07 — one plan, not three patches

The report is right that these share a root: no authoritative script-purpose/redeemer/datum plan.
Build the single plan and derive all three checks from it. Three independent patches will disagree.

### ADR-09 — acceptance-changing, therefore default-OFF + differential

Primary decoders accepting consensus-invalid shapes is real, but tightening a decoder changes what
the node accepts. Same rule as the previous pass: source-verify against pinned cardano-ledger, run
the settled-history differential, prove zero false-rejects, land default-OFF. Reuse
`RejectDifferentialHarness`; do not build a parallel enforcement path.

## Tracks (after Track 0 is green)

| Track | Findings | Owns |
|---|---|---|
| **0 — green suite** | failing fixtures | whatever the failures touch; **blocking** |
| **1 — chain extension** | ADR-03 | one contextual predicate + both call sites |
| **2 — script completeness** | ADR-05, ADR-06, ADR-07 | ledger script-purpose plan |
| **3 — ledger arithmetic/decode** | ADR-08, ADR-18, ADR-09 (default-OFF) | ExUnits, collateral, decoders |
| **4 — bootstrap witnesses** | ADR-04 (+ADR-14 posture) | Byron witness semantics, default-OFF |
| **5 — snapshot identity** | ADR-01, ADR-02, ADR-15 | Mithril verify + snapshot generation |
| **6 — storage durability** | ADR-10, ADR-16, ADR-17 | **same worktree as Track 0 storage work** |
| **7 — peer/misc** | ADR-23, ADR-27, ADR-28 | bounds, peer isolation, readiness |

Tracks 1–7 are otherwise independent and may run concurrently, subject to the Track 0 gate and the
Track 6 serialization above.

## Adopt the report's simplifications

The report's "safest simplifications" are the right shape and should be the design, not a follow-up:
one contextual chain-extension predicate; one script-purpose/redeemer/datum plan; one
content-addressed snapshot generation; one secure-directory LSM persistence path; one bounded
durable atomic-blob helper; one bounded HTTP/redirect helper. Prefer deleting duplicate logic over
adding a sixth copy — the previous pass's H-04 existed precisely because one rule had four
divergent implementations.

## Verification

```
nix develop -c gradle <module>:test --tests '<new regressions>'   # green
<teeth mutation>                                                   # must FAIL
timeout 3000 nix develop -c make check --rerun-tasks               # uncached, green
```

A cached `BUILD SUCCESSFUL in 9s` is not evidence. Format only edited files. No `TEETH-CHECK`
markers left. Commit per track. **No push.**

## Report back

Per track: findings addressed, exact commands, focused + teeth + full outcomes, deferrals with
rationale. Stop and report — do not work around — if a fix needs an existing test weakened, if a
strict check disagrees with pinned cardano-ledger, or if a change would reject traffic the network
accepts.
