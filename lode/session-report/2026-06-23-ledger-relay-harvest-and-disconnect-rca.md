---
type: Report
title: "Session report — history-truncation verification, ledger-relay harvest, peer scorecards, and the disconnect RCA (handshake exonerated)"
---

# Session report — ledger-relay harvest + disconnect RCA (2026-06-22 → 06-23)

## Objective

Continue the from-genesis line: (1) **live-verify history truncation** on a real full-mainnet
from-genesis sync; (2) build **ledger-relay harvesting** so the trustless sync seeds peers from the
chain's own pool relays, and answer whether we keep **latency + throughput peer scorecards**; (3)
root-cause the suspicious `bearer read failed after 0/8 bytes` drop log — *is our handshake/keep-alive
wrong?* — with the discipline that nothing ships on faith.

## What shipped (all ff-merged to master, linear)

### 1. History truncation (ADR-0020) — live-verified on full mainnet from-genesis

Configurable retention + chunked `ImmutableDb` + frontier pruning, verified end-to-end on a real
genesis→tip mainnet sync: disk stayed **bounded across every era** (Byron ~2.2 G → Byron/Shelley
density cliff → oscillating in the script eras), and the final clean run landed at **1.6 G / 41
prunes** with **0 chain-link / 0 witness violations**. The earlier inferred "it bounds disk" is now
observed at scale.

### 2. Ledger-relay harvest + the missing latency scorecard

- **`LedgerPeerHarvest`** — the from-genesis fold already decodes every `Cert.PoolRegister`'s relays
  but discarded them; a gated Phase-0 pass in `MultiEraReplay` now surfaces them to a sink, parsed to
  dialable peers (skip SRV/IPv6-hex) and added to the `AdaptivePeerPool`. **No ledger-conway change.**
  Verified live — **1700 on-chain pool relays** added in the final run.
- **Latency scorecard (Q4).** We *did* keep a throughput scorecard (`PeerScoreboard`), but **not
  latency** — now added: an EWMA connect-RTT so an un-fetched peer is auditioned by proximity
  (low-RTT/closer first), always below any peer that has delivered bytes. (Live-follow keeps
  `PeerMetrics` + already harvests relays via `LedgerState`/`--ledger-peers`.)
- **`openBestPeer` cap** (`MAX_OPEN_ATTEMPTS_PER_PASS=24`) — the harvest can grow the candidate pool to
  thousands (many stale), so one reconnect can't grind a dead tail; sticky workers keep fetching.

### 3. Keep-alive probes immediately + the mux `,AWAIT` marker

- **Keep-alive** (`b1c2bc17`): the probe loop slept 20 s before its first probe — extracted a testable
  `keepAliveLoop` that probes at t=0 then loops (matching the sentry). Hygiene; not the cause (below).
- **`,AWAIT`** (`3c2cb657`): on master's per-channel drop summary, append `,AWAIT` when a channel sent
  more than it received (an unanswered request outstanding at the drop).

### 4. Disconnect RCA documented

`lode/research/genesis-sync/disconnect-rca.md` (`68bce771`) — the from-genesis counterpart to the
sibling sentry `connection-reset-rca.md`.

## The RCA — "is our handshake/keep-alive wrong?" → no (proven)

The bare `bearer read failed after 0/8 bytes` is just the mux's per-drop log of a remote (or local)
close, emitted for *every* teardown. We ruled our side out by evidence, then proved the cause with the
teardown instrumentation:

| question | evidence | verdict |
|---|---|---|
| handshake broken? | `hs.i r1/s1` completes on every connection; GBs served; 0 refusals | **no** |
| keep-alive failing? | `ka.i r8/s8@1233ms` — echoes *received* ~1 s before close | **no** |
| cut off mid-fetch? | **~0** `cs`/`bf` AWAIT across thousands of teardowns; `cs.i r40000/s5` healthy | **no** |
| then what? | startup `ps.i …,AWAIT` PeerSharing (mostly `terminated LOCAL` — *we* close one-shot discovery); steady-state fetch connections serve GBs then `terminated PEER` with nothing outstanding | **discovery churn + peer governor rotation** |

Reconfirmed on the final integrated run: **fetch-channel AWAIT = 2, PeerSharing AWAIT = 28**.

## Honest record

- **Retracted my own claim twice.** "turboSync uses an HTTP mirror" was wrong — both from-genesis paths
  are **N2N; the peers are the CDN**, so slow = a bad peer draw, not transport/CPU. And "pool relays are
  firewalled / won't serve us" was an over-simplification — many *do* serve GBs; they close via their
  own governor.
- **The harvest's from-genesis yield is limited** — many registered pool relays accept-then-close (don't
  serve arbitrary fetches), so it adds candidates but few *fast usable* ones; genuinely more valuable on
  live-follow. Built as asked, with the honest caveat recorded.
- **Master had independently built the same mux drop diagnostics** (`707a9f4c`, for the sentry RCA) —
  discovered at integration. Per the owner's choice we **kept master's** (it also has local-vs-peer
  attribution ours lacked) and ported only our `,AWAIT` marker; our redundant commit was dropped.
- **A flaky-test scare, cleared rigorously:** `MuxLoopbackTest.concurrentChannelsDoNotMangleMessages`
  failed under suite load — measured **1/8 at baseline vs 1/6 with our change** (statistically equal); a
  pre-existing teardown-vs-receive race, not introduced here. (We did move our timestamp writes *after*
  the lock/signal so they can't delay a receiver's wake-up.)
- **The grind's `NoClassDefFoundError`** was a recompile-during-run artifact (we rebuilt `build/classes`
  under a live JVM), **not a code bug** — built-then-ran thereafter.

## Where we are now

- **Integrated to master** (ff-merge, linear). Several master-advance races from a concurrent session
  were handled by rebasing each time. **Not pushed** (origin is outward-facing).
- A clean from-genesis run validates the whole stack together: bounded disk + 1700 harvested relays +
  immediate keep-alive + the proven-benign disconnect behavior, **0 violations**, 2185 blk/s avg (8799
  peak — a good peer draw this run).
- **Todo lists complete** (relay-harvest T1–T7, keep-alive/RCA K1–K8, report R1).

## Lessons

- An alarming-looking *transport* log needs the mux to name **who closed** and **what was outstanding**
  before any conclusion — instrumentation turned every inference here into evidence.
- "Investigate, don't speculate" earned its keep again: the handshake/keep-alive hypotheses were both
  *disproven* by the enriched log, and two of my own framings were retracted in the record.
- Check master before building infrastructure — the mux drop diagnostics already existed there.
