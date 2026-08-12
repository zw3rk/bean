---
type: Handoff
title: "Adversarial review remediation — critical review and work plan"
date: 2026-08-10
source_report: lode/reports/2026-08-10-adversarial-defensive-code-review.md
base_commit: 54eadaa97bb7bc87c98b92ee7d93ce72d347ff7d
base_branch: fix/204-incomplete-withdrawal-drain
readiness: READY_ZW3RK_NODE_ONLY
---

# Adversarial review remediation — critical review and work plan

Owner instruction: implement the findings of `2026-08-10-adversarial-defensive-code-review.md`
properly, using multiple subagents. This document is the critical review that must shape that
work. **Read it before starting. It overrides a naive "fix all 21 findings" reading.**

## Hard constraints

- **No push. No deploy. No credentials. No live-system access.** Local commits only.
- **Bean is the live mainnet block producer.** Every change that can *reject* something the node
  currently accepts is a production risk. Enforcement flips stay **default-OFF / owner-gated**.
- **TDD, per repo rules:** every finding gets a failing negative regression *and* a positive case
  proving valid traffic still passes, before or with the fix.
- **Never weaken or delete an existing test** to make a change pass. If a test looks wrong, stop
  and report.
- **Teeth-check every fix**: delete the fix, observe the negative test fail, restore, observe green.
  Report both outcomes. A fix without a demonstrated failing state is not done.

## Critical review of the report

The report is careful and its High findings are real. Three qualifications change the work.

### 1. Do NOT implement M-06 / M-07 as feature work

M-06 (Dijkstra normal paths are Conway-shaped) and M-07 (Dijkstra CBOR strictness) are **staged
capability gaps, not current defects**. `Era.DIJKSTRA.codecsImplemented=false` and `LeiosSpecPin`
limits authority to the Musashi prototype, which is a *moving* spec. Building Dijkstra-native
admission/block decode now is a large speculative rewrite against a target that changes under us,
and it is not reachable as a mainnet defect today.

**Correct minimal action:** make the capability flip fail closed. Add a guard test that fails if
`codecsImplemented` flips to `true` while normal-path admission/block decode still routes through
`ConwayTx`. Record the deferral rationale. That converts a silent future footgun into a blocking
gate, at a fraction of the cost and risk. Do not attempt the codec work.

### 2. The fail-closed findings carry real liveness risk — this is the #204 lesson

H-03, H-05, H-06 and H-09 all say "fail closed where state is unavailable". That is the right
*direction*, but note what just happened on this branch: wiring `setRewardAccounts` fail-closed
without wiring every construction site turned every Leios EB withdrawal into a PARK/BODY_ONLY.
A correctness fix became a liveness regression, and it was only caught by review.

**Required order for each of these, no exceptions:**

1. Wire the state at **every** construction site first.
2. Add a **liveness regression** proving valid traffic still passes (a valid pool registration
   still admits; a valid vote still admits; historical blocks still validate).
3. Add a test that pins the **construction site itself**, so a future edit that drops the wiring
   fails. `Regression_204_leios_eb_closure_account_pass#fullNodeMainConstructsTheGateWithTheLiveAccountView`
   is the pattern.
4. Only then make the missing-state path fail closed.

H-03 in particular is the *same defect shape as #204*: `LedgerValidator.setCertState` has zero
production callers, exactly as `setRewardAccounts` had. `BlockValidator.divergences` now wires
rewards and still does not wire cert state, four lines apart. Fix it the same way. (Note
`setCertStateSource` is a different method feeding monitor-only governance checks — do not confuse
them.)

### 3. H-06 must go through the EXISTING differential harness, not a fresh enforcement path

`RejectDifferentialHarness` / `StrictBlockVectorCheckIT` / `StrictDonationHarnessIT` already exist,
and a prior strict check (input-index as uint16) was found **spec-unsound** against cardano-ledger
— the real `TxIn` index is `Word64`. Promoting these checks blind will wedge the node on settled
history.

**Required:** source-verify each strict check against pinned cardano-ledger before enforcing; run
the settled-history differential and prove **zero false-rejects**; land the live gate default-OFF
behind an enforce flag. Do not enable enforcement in this work.

### 4. Sequencing trap: M-08 before M-04

M-04 (self-forge loses the next led slot) is my own change's cost, and the obvious fix — local
self-adoption — **un-masks M-08** (two local pools appending a same-slot parent/child chain),
which exact-tip gating currently hides. Fix M-08 first (increasing-slot check at the `ChainDb`
boundary, stop after the first successful forge per slot), then M-04. Doing M-04 alone introduces
a chain-store defect.

### 5. Severity note

H-01 and H-02 are arguably the most urgent normal-path items: single-peer is the **default**
configuration, H-02 is remotely triggerable heap exhaustion that fires *before* any `k` check, and
H-01 adopts unvalidated branches. Prioritise H-02 (small, high value) then H-01.

## Work tracks — partition by file ownership

Subagents **must not share a working tree**. Use `isolation: "worktree"` per track. We already hit
a collision this week from two agents mutating `Mempool.java` concurrently. Tracks are partitioned
so no two touch the same production file.

| Track | Findings | Owns |
|---|---|---|
| **A — storage durability** | H-07, H-08, M-01, M-02, L-02, L-03 | `storage/`, plus `consensus/.../utxo/SnapshotUtxoLsm.java` for L-02 only |
| **B — single-peer reorg** | H-02 then H-01 | `SinglePeerForkReorg`, `NodeFollower` fork path, `ChainDb.switchToFork` |
| **C — consensus validation** | H-03, H-04, H-05 | `LedgerValidator`, `Mempool`, `BlockValidator` — **serialize internally, one file owner** |
| **D — strict wire checks** | H-06 (harness + default-OFF gate only) | `Strict*Check`, `RejectDifferentialHarness`, admission boundary |
| **E — Leios** | H-09, H-10 | `node-app/.../leios/`, `LedgerHandleTxApplier` |
| **F — forge/mempool availability** | M-08 then M-04, M-05, M-03, L-01 | `ProducerWiring`, `ProducerService`, `ChainDb.addBlockLocked`, `LedgerStateTracker` |
| **G — deferral guards** | M-06, M-07 | guard tests + rationale only, **no codec work** |

Track C is the highest-conflict area (all three findings touch `LedgerValidator` + `Mempool`). Run
its three findings **sequentially in one worktree**, not in parallel.

Tracks A, B, D, E, F, G are mutually independent and may run concurrently.

## Per-track notes

- **H-04** — define **one** common read-input set (spending ∪ reference) and use it in admission,
  full/incremental rebuild, eviction replay, and `retainForgeable`. Four divergent copies is how
  this was missed; do not add a fifth.
- **H-09** — separate synthetic demo payloads from ledger-bearing operation. Require live base,
  pparams and networkId for the latter; treat an undecodable ledger entry as park/reject. Keep the
  MONITOR default. The bare `new LedgerHandleTxApplier(announceSlot)` at
  `LeiosEbValidatingGate.java:225` is the site.
- **H-10** — make announcement construction non-destructive: reserve rather than remove, remove
  only at the commit/certification point, requeue on abort. Also raise the 4,096-entry drained
  buffer, which is smaller than one supported 13,888-reference EB.
- **M-03** — do not gate follow. Gate σ-dependent *forging and admission* once the census is
  non-clean, until a deterministic re-fold completes.
- **M-05** — derive the count from the immutable snapshot, route telemetry asynchronously. The
  forge must never take the mempool monitor (T22).

## Verification required per track

```
nix develop -c gradle <module>:test --tests '<the new regressions>'      # focused, must be green
nix develop -c gradle <module>:test --tests '<the new regressions>'      # after teeth mutation, must FAIL
timeout 3000 nix develop -c make check                                    # full, must be green
```

Use `--rerun-tasks` for the final full run; a cached `BUILD SUCCESSFUL in 9s` is not evidence.
Format only edited files. Leave no `TEETH-CHECK` markers. Commit per track, coherently. **No push.**

## Reporting

Report per track: findings addressed, exact commands, focused + teeth + full outcomes, and
anything deferred with its rationale. Flag immediately — do not work around — if a fix would
require weakening a test, if a strict check disagrees with pinned cardano-ledger, or if a
fail-closed change would reject traffic the network accepts.
