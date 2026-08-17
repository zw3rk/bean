---
type: Report
title: "Pre-merge review — the seven BEAN-ADR-20260817 remediation branches"
date: 2026-08-17
status: decision
audience: coordinator and owner
base: fix/pooltool-test-api-key @ 63df46d67
---

# Pre-merge review — the seven `BEAN-ADR-20260817-*` remediation branches

The catalogue recorded these branches as themselves unreviewed ("review at merge time"). This is that
gate. Read-only review; every branch diffed against its merge-base, several conclusions
**mutation-verified** by executing the shell suite against hand-built mutants.

**Do not merge on the strength of "it merges cleanly."** My own earlier check — six of seven merge
clean — was true only **pairwise against HEAD**, not against each other. Two of the worst problems
below are invisible to that check.

## Verdicts

| # | Branch | Verdict |
|---|---|---|
| 1 | `fix/adr-20260817-tx-ingest-bearer-collapse` | **DO NOT MERGE** |
| 2 | `fix/adr-20260817-genesis-snapshot` | SAFE TO MERGE — 2 operational preconditions |
| 3 | `fix/adr-20260817-watchdogs` | **SAFE TO MERGE** |
| 4 | `fix/adr-20260817-metrics-evidence` | MERGE WITH FIXES |
| 5 | `fix/adr-20260817-leios-bls-cbor` | MERGE WITH FIXES |
| 6 | `fix/adr-20260817-ops-supervisor` | MERGE WITH FIXES |
| 7 | `fix/leios-w32-epoch-schedule-from-genesis` | **DROP THE BRANCH** |

## The two findings that would have caused real damage

### Branch 7 is a duplicate, and the obvious resolution silently reverts BEAN-ADR-20260817-18

`957fd8277` has the **same subject and the same author date** as `8a19231de`, which is **already an
ancestor of master**. Master's `followEpochSchedule` javadoc carries branch 7's entire commit-message
body verbatim. Branch 7 contributes nothing.

It conflicts in `FullNodeMain.java` because it holds the *pre-extraction* inline ternary while HEAD
holds the extracted seam `followEpochSchedule(fromGenesisSeed != null, shelleyGenesis, network)`.
Taking branch 7's side — the mechanical choice, since it looks like the newer, more detailed change —
re-inlines the ternary, **removes the only call to `followEpochSchedule`**, and therefore silently
reverts -18 while leaving branch 2's guard method and its five passing tests in the tree as dead code.
**The suite would still be green.** Drop the branch; record that `8a19231de` supersedes it.

### Branch 1 is red, and its own fix reopens the wedge it exists to bound

1. **The branch does not compile-and-pass as landed.** `-01` removes `channel.mux().close()` in favour
   of an opt-in `onDead` Runnable that **no production call site supplies** (both `RelayServer:773` and
   `N2nResponders:161` use the 4-arg form, so `onDead` is the no-op default). But
   `Regression_txsub2_ingest_idle_deadline.java:172` is untouched by the branch and still asserts the
   removed behaviour via `awaitClosed(wedged.serverMux, 20_000)`. Nothing closes that mux any more →
   the assertion fails.
2. **`-02` makes `-03`'s hard backstop structurally unreachable.** `deadIngest` now exempts never-fed
   sessions, but `isMostIdle()` was **not** updated to skip them. A never-fed session's
   `lastLivenessNanos()` stays frozen at `openedNanos`, so it is always "more idle" than any
   fed-then-wedged session — and post-fix such a session never ends, so it stays in `live` forever.
   The 2 h backstop can therefore never fire while any older never-fed session is live: the 50.5 h
   wedge the feature exists to bound, reopened on exactly the topology `-02` documents (a bean relay
   accepting our dial never sends MsgInit). Fix: rank only `everFed()` sessions in `isMostIdle()`.
   No test covers it — both backstop tests feed every session first.
3. `claimBackstop`'s `Math.max(1L, now)` **permanently disables** the backstop on a JVM where
   `System.nanoTime()` is negative (permitted by spec): every later `now - last` is hugely negative.
4. With `onDead` unwired, a dead ingest session has **no recovery at all** — ingest from that peer is
   gone for the life of the connection, and its only trace is the metric that `-09` (branch 4) makes
   present-at-zero. **So branch 4 must land before or with branch 1.**

## Cross-branch conflicts the pairwise-vs-HEAD check missed

- **C1 tx-ingest × metrics-evidence — the dangerous one.** Both fix the duplicate-label problem with
  **mutually incompatible designs**: branch 1 suffixes collisions in `samples()`; branch 4 makes
  `Sample` a 5-field record and aggregates in `MetricsServer`. `TxSubmission2Server.java`
  **auto-merges**, which is worse than conflicting — it hides the incompatibility until compile time.
  Resolution: take branch 4's `TxIngestActivity` wholesale, **discard branch 1's `samples()` dedup**
  (branch 4's aggregation subsumes it, and `#seq` suffixing would defeat that aggregation and mint an
  unbounded series per collision, partly re-creating -22), then re-apply branch 1's `everFed()`,
  `claimHardBackstop`, `claimBackstop`, `lastBackstopNanos` by hand. Keep branch 1's
  `captureLabel(peer)`. Third-order: once both land, never-fed sessions are permanent so their
  `idleNanos()` climbs forever on a healthy producer, making `MetricsServer`'s documented alert
  (`max(bean_txsub2_ingest_idle_seconds)`) permanently true — the operator expression must become
  conditional on `bean_txsub2_ingest_offers_total > 0`, and the javadoc must say so.
- **C2 tx-ingest × ops-supervisor.** No textual conflict, but the merged tree would ship a supervisor
  pinned to bundle `549411804`, which exists only on branch 1 and contains none of branches 2-6 — while
  branch 6's `-28` README documents the pin as `9816c8b1a`. Drop `d0e1bc8e4` and pin post-merge.
- **C3 metrics-evidence × ops-supervisor.** Trivial `.PHONY` union, but both add a shell suite to the
  `check`/`policy-check` critical path (~35 s and two new failure surfaces). Decide the wiring once.
- **C4** genesis-snapshot × leios-bls-cbor: genuinely independent.

## Required fixes on the merge-with-fixes branches

- **-24** re-opens its own fail-open: `xargs -0 awk … | head -1` takes only the **first** batch's
  totals, so failures in every later batch are silently discarded once the tree exceeds `ARG_MAX`.
  bean runs ~6873 tests. Sum across invocations, or fail when >1 totals line appears.
- **-22** `stableLabel` strips **any** trailing port, including the load-bearing **listen** port, so on
  a relay JVM serving all networks `:3000`/`:3003` collapse together and per-network attribution is
  lost (detection survives; attribution does not).
- **-11** `kill -0` is the only liveness test on a PID file that survives reboot, when low PIDs are
  recycled → a post-reboot PID collision is a **permanent producer outage**, and the new README tells
  operators not to delete the file. Also require `ps -o command=` to match. Separately, the stale
  takeover has a **mutation-verified double-claim TOCTOU** (`rm -f` is unconditional); use `mkdir`.
- **-27** the structural half is genuinely fixed with a real background watcher, but the `acted` guard
  can **permanently silence** it, contradicting its own comment.
- **-28** is docs-only and **factually wrong**: it asserts no tag points at `9816c8b1a`, but
  `deploy/darwin2-leios/20260817T073327Z` already does, and its copy-paste recipe tags the wrong
  bundle once branch 1 merges.
- **-21** is correct, but its fail-closed **wiring** is grep-only: two unambiguously fail-open mutants
  (dropping the `continue`; a second `rm -rf` in the `else`) pass the entire suite with zero failures.
- **-10** closed at boot, but the refresher keeps a **stale w32 committee indefinitely** on repeated
  join failure with no bounded retry — still voting under superseded seat semantics. Neither -10
  decision point is tested.
- **-23** yields "Leios production disabled with a log line", not the fatal the finding asked for.

## Branch 2's two operational preconditions (OWNER DECISION NEEDED)

1. The `-05` fix bumps the cache token to `shelley-genesis-v2`, which **invalidates every published
   genesis generation** — the next boot of every from-genesis node does a cold re-fold. Branch 1's own
   supervisor comment says this "needs its own window."
2. `-18` fails closed, which **permanently forecloses mainnet/preprod from-genesis boot**. The original
   report rated that reachability PLAUSIBLE, not confirmed. Needs owner confirmation that no such
   workflow is intended. (The fix is otherwise the right one: routing the follow path to `forNetwork`
   instead would reinstate the schedule skew `8a19231de` removed.)

## Findings NOT genuinely closed

- **Not fixed:** `-08` (deliberately rejected — the decision is sound and evidenced against the RCA
  primary source, but the no-spares variant retains 240 s detection vs the old 75 s); `-28` (above).
- **Fixed but introduces a new fail-open:** `-01`, `-02`/`-03`, `-11`, `-24`, `-27`.
- **Partially closed, residual named:** `-10`, `-13` (relocated correctly with no new ledger-conway
  module edge; the encode boundary still accepts any 48 bytes), `-14` (docs-only, an option the report
  offered), `-16` (label half superseded by -22), `-17`, `-20`, `-22`, `-23`.
- **Cleanly closed:** `-04`, `-05`, `-06`, `-07`, `-09`, `-12`, `-15`, `-18`, `-19`, `-21`, `-25`, `-26`.

## Test integrity — the two named defects are still open

- `Regression_197_mainnet_quiet_stall_not_a_constant.falsePositiveBudgetIsThreeOrdersOfMagnitudeSmaller`
  is **not repaired on any of the seven branches** (no branch touches the file); it remains pure local
  arithmetic referencing no bean symbol. **Branch 3 adds a second instance of the same class**
  (`Regression_ADR08…noBareThresholdSatisfiesBothConstraints`, whose `t == 150_000L` iteration asserts
  nothing).
- `Regression_23_liveness_watchdog`'s false comment is corrected honestly, but every `livenessTick`
  call still passes `OUR_TIP=100/PEER_TIP=103`, so the statistical arm is still never exercised there
  and the one added assertion is non-discriminating. The `-07` filter *is* properly pinned in the
  sibling `Regression_ADR07…` file.
- **The largest single gap remains open on every branch:** the #197 caller wiring
  (`expectedBlocksInFrozenWindow(consecutiveQuietStalls, …)` at `MultiPeerFollower:1990`) is unpinned —
  all stall tests call the pure functions directly, so reverting the caller leaves the suite green.
