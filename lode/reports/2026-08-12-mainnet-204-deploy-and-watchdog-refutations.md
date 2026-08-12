---
type: Report
title: "2026-08-12 — mainnet #204 deploy, and four watchdog/observability refutations"
---

# node-1: #204 deployed, and what turned out not to be broken

> **Outcome.** node-1 moved `a3b97000c` → `413557e22` on 2026-08-12T06:15:34Z. ~30 min of frozen
> tip (the documented #45 cold fold), no crash, no rollback. The defect that cost 100% of epoch 648
> is fixed and live, 4d5h before the next elected slot.

## Why this deploy existed

At σ = 0.00008551, node-1 gets **~1 elected slot per 5-day epoch**. Epoch 648 had exactly one —
slot 194624121 — and the block it produced (13782439) was rejected by every stock node. So the
defect did not cost "a block"; it cost the epoch.

Root cause (`e82aa4ed9`): bean ported cardano-ledger's `drainAccounts` but not the verifier upstream
documents as mandatory before calling it, `withdrawalsThatDoNotDrainAccounts`. Value conservation
cannot substitute — `requireValueConservation` adds the tx-**declared** withdrawal to the consumed
side, so a withdrawal short of the live balance is self-consistent and always balances. The failure
is state-dependent: valid when admitted, invalid once anything credits the account.

Timing corroborates independently: a tx admitted ~17s before the epoch 648 boundary (21:44:51Z) sat
held ~14h15m; 21:44:51 + 14h15m = 11:59:51, and we forged at 12:00:12.

**Next elected slot: 195402301 = 2026-08-17T12:09:52Z.** Confirmed twice — from
`leadership-649.ics` pre-deploy, and by the new build recomputing it after catch-up.

## An orphan and an invalid block look identical from inside your own node

An independent investigation concluded 13782439 was a **diffusion failure**: a competitor built on
*our* parent 33s later, and our relays did pull our block. That is wrong as a mechanism, and the way
it is wrong is worth keeping.

Peers that reject a block go on building on its parent. From inside our node that is indistinguishable
from losing a reorg race — the log says `ORPHANED (reorg depth 6)` either way. Our own logs cannot
separate "nobody saw it" from "everybody rejected it". The investigation never checked validity and
said so; the deciding evidence was the RCA in `54eadaa97` plus the 14h15m timing match.

**Rule:** to call an orphan a diffusion problem you must show the block was *valid*. Absent that,
invalidity is the more parsimonious explanation, because it predicts the competitor building on your
parent, which a pure propagation failure does not require.

## Four "problems" that were measurement artifacts

Every one of these was reported as a defect and survived scrutiny as a measurement error.

### #49 — the all-peers ChainSync "wedge" does not exist

`MultiPeerFollower`: `expectedBlocksInWindow = activeSlotsPerSecond * (STALL_RECOVERY_MILLIS/1000)`
= `0.05 * 150` = **7.5**, tested against `QUIET_IMPLAUSIBLE_EXPECTED_BLOCKS = 7.0`. On mainnet
`7.5 >= 7.0` is a **constant**, so the escalation branch is unconditional and the #136 preserve-first
path is unreachable. The doc comment concedes "~2×/day, each costing one cheap reconnect" — the
error is the word *cheap*.

Runtime evidence over 27 events / 8 days, checked against the canonical chain: 26/27 had **contiguous**
block heights across the frozen window (real gaps 154–217s), and the next block was minted **1–64s
after** the stall fired — it did not exist yet. Mux counters agreed: `cs.i r1135/s581`, `r > s`, no
`AWAIT` ⇒ ChainSync had no outstanding request and was correctly parked in `MsgAwaitReply`.

Base-rate error: `(1−f)^150 ≈ 4.5e-4` is *per gap*, but mainnet has ~4300 gaps/day ⇒ ~2/day expected
by chance. The predicate is also applied to a window **selected for being empty**, so "0 blocks seen"
carries no information.

Also retracted: the "each wedge costs an expired transaction" claim is unsupported (7/29 expiries near
a stall, median overshoot 1 slot; the mechanism is universal — every node loses those when the chain
jumps at gap close).

### #48 — the liveness watchdog is 75s, not 150s, and fires ~110/day by arithmetic

`LIVENESS_STALL_WINDOW_MILLIS = 75_000` (no override on the box — checked unit Environment,
`JAVA_TOOL_OPTIONS`, launch script, `/proc/<pid>/cmdline`). The "152s" in the sample line is a
**second consecutive re-fire**; across 442 fires the durations cluster at multiples of ~76s.

Empirical gaps from 28,552 adopted-block runs: mean 20.209s; `P(gap≥75s) = 0.02494` observed vs
`e^(−75/20.209) = 0.02445` modelled. Expected fires with a non-empty mempool:
`Σ floor(gap/75) = 738` over 6.678 days = **110.5/day** — right on the observed 93–102/day plateau.

**A bare timer cannot work here.** Budget vs threshold: 3/day ≈ 159s, 1/day ≈ 171s, 0.5/day ≈ 177s.
A defensible ~1/day needs ~170s, which is *above* the 90s motivating incident (#23). No elapsed-time
threshold is simultaneously fast enough to catch that and quiet enough under ordinary variance.

**The "doubling" was not real.** 54/day and 103/day are the same recovery ramp sampled twice: a
rolling 24h window ending Aug 11 18:00 = 103; one ending Aug 8 08:00–09:00 (mid-ramp) = 51–56. No
window in 12 days shows a stable ~54/day.

### #52 — the leadership iCal was never missing

`--leadership-ical` is a directory + sibling-name **anchor**, not an output path:
`icalOut.resolveSibling("leadership-" + epoch + ".ics")`. `leadership-next.ics` has never existed
since `5d7c92512` (2026-06-18). Files `leadership-643.ics` … `leadership-649.ics` were present all
along. Two errors produced the false alarm:

1. `ls -la <dir> | head -8` truncated before the `leadership-*` entries (they sort after `forge-*`)
   — while the same output showed the directory mtime as `Aug 10 21:47`, exactly matching
   `leadership-649.ics`. The contradicting evidence was on screen and was not followed.
2. The schedule logs **once per epoch transition**, and mainnet epochs are 5 days. A 24h grep
   mid-epoch legitimately sees nothing.

### The forge rate was never 1.57/day

`grep -c forged` counted a startup banner: `📡 N2N relay listening … (forged blocks diffuse to
whoever dials us)`. Actual: **2 blocks Aug 5–12**, not 11. Everything built on 1.57/day — including a
Poisson argument about a "quiet day" — was answering a question that did not exist. The real rate is
~1 elected slot per 5-day epoch, and the schedule states it exactly, so no inference was needed.

## Two traps caught before they reached mainnet

**`make check` is dishonest by default.**
```make
check:
	$(GRADLE) --no-daemon --max-workers=1 --dependency-verification strict check
```
No `--rerun-tasks`, no `--no-build-cache`. It reported `BUILD SUCCESSFUL`, exit 0, in **3m09s** having
executed **13 of 90** tasks (6 from cache, 71 up-to-date) and written **zero** JUnit XML. The real
gate — same flags plus forced re-execution — was **90/90 executed, 0 from cache, 6968 tests, 0
failures, 0 errors**, from 1037 XML files written after deleting all prior results, in 5m54s.
**Every green this target has produced carries the same caveat.**

**`installDist` silently ships untraceable jars.** `build.gradle.kts:19-22` falls back to version
`0.0.0-unpublished` unless given `-PbeanCutSha=$(git rev-parse HEAD)`. The refresh instructions in
the nixops package omitted it. Shipping that destroys the ability to identify the deployed commit
from the box — which is exactly how node-1's running revision was established today when notes and
memory disagreed. Instructions fixed in the same commit.

## What the deploy actually cost

| | |
|---|---|
| restart | 2026-08-12T06:15:34Z |
| volatile sidecar | **resumed** — 2160 blocks reloaded, all accepted by the new `validateRecoveredVolatileBlock` |
| #157 checkpoint | **declined** — `overlay frontier 192842902 != settled slot 194903745` |
| cold fold | 102,589 blocks, ~53 blocks/sec sustained, **~26 min** |
| caught up | 06:46, `tip 194950845 (behind 3s, network 0)` |
| collateral | 2 expired mempool txs |

The nine storage-recovery commits were the deploy's main unknown. Assessed from source beforehand:
`validateRecoveredVolatileBlock` is a **predicate returning false**, wired as a filter into ChainDb's
volatile-fragment recovery — a failing record is *discarded*, not fatal. So the worst case was a cold
fold, not a boot loop. That held.

**The forge gate correctly refuses to forge while behind**
(`not leading slot … catching up before forging`). So a restart overlapping an elected slot loses
that slot outright — which is why this shipped 5 days early rather than on the 16th. Deploying near
the slot makes the deploy itself the risk to the block it protects.

## Open

- **The fix is unproven.** 75 targeted regression tests pass; only the Aug 17 slot verifies it.
- **A 50.5h transaction blackout** (Aug 5 18:11 → Aug 7 20:43): `tx.i` stuck at `r1/s1` — the initial
  handshake — simultaneously on all three relays, across connections lasting minutes to 5.1h, cleared
  with no restart. Peer count, host load and gap distribution were flat throughout. Cause
  **not established**; needs relay-side TxSubmission2-responder logs. It self-resolved, so it can
  recur — and an election inside one produces an empty block.
- **Mempool revalidates once per replayed block** during a cold fold (~33/sec rising to ~76/sec;
  every pass `full=true`). Mechanism **confirmed** — the rate collapsed to 0.43/sec the instant the
  replay ended. Provenance **not attributed**: `906b9cd7c` and the `MempoolPruneBlockSink` wiring are
  suspects, but this may be long-standing behaviour never observed. Check before blaming #204.

## Method notes

- **A single aggregate hides its own shape.** "103/day vs 54/day" was one ramp; "0 blocks in 24h" was
  a banner miscount; "the files are all from Jul 19" was a truncated listing. In each case the
  per-item series or the untruncated output settled it immediately.
- **Never pipe `ls` through `head` when the conclusion is "the file is absent."**
- **Exit 0 from a build tool means "the tool had nothing to do,"** not "the code is good." Count the
  tests that executed, from XML, after deleting the old XML.
- **Convergence between independent agents is not proof.** Two agents agreed the watchdogs misfire
  and that was well-evidenced; a third's confident mechanism for the orphan was wrong. Weight claims
  by whether they rest on runtime observation or on code-reading.
