---
type: Research
title: "The recurring 150s ChainSync stall — RCA (#136)"
---

# The recurring 150s keepalive-masked ChainSync stall (#136)

**Status:** RCA done (2026-06-23); **fix implemented** (`MultiPeerFollower.stallResponse`, gate the
#69 watchdog's `forceReconnectAll` on a peer being genuinely ahead — see *Fix* below). Pre-existing
— NOT caused by #129/#130/#131 (the prior bundle `e953af68`, without peer-sharing, had the identical
~2-stalls-per-45-min run).

## Symptom

On the live Preview producer the multi-peer follow tip freezes **>150 s** with ~18 peers, recovered
only by the #69 `FollowStallWatchdog` forcing a reconnect (`[multipeer] STALL: tip frozen >150s …`).
Recurs ~2× per 45-min run. During the freeze, forge slots produce **zero-pull / forge-on-fork
orphans** (verified on cbf95f97: 4410133 gap=93 0-pull, 4410139 0-pull; reorgs to depth 32) — the
dominant fixable driver of the 0/5 landing in that window.

## What it is NOT

- **Not #129/#130/#131** — `e953af68` (no peer-sharing) stalled identically.
- **Not a single stalled best-peer + slow selection switch** — the decisive evidence below shows
  *no* peer was delivering new blocks, not one stuck peer the selection failed to switch off.

## Decisive evidence

At the stall, the per-peer ChainSync-initiator (`cs.i`) idle ages at the watchdog's teardown were
**mixed**: 2 peers fresh (`cs.i @ ~3.5 s`, i.e. responsive — sending `AwaitReply` = "nothing new")
and ~16 idle 36–62 s (bean blocked in `requestNext` waiting for a `RollForward` that never came).
Combined with `network 0` (bean caught up to *its* peers), this means: **none of bean's ~18 peers
had a fresh block to give for 150 s.** The watchdog's own doc already acknowledges it fires on a
quiet network ("a genuine network-wide quiet stretch … also fires … acceptable").

Given 2 stalls in 45 min (a genuine 150 s Preview block-gap is rare: ~e^-7.5 ≈ 0.05%/window) the
likely cause is a **poor cold-restart peer set** — peers that are themselves behind/slow and don't
relay the network's fresh blocks promptly — not a quiet network.

## Why it produces 0-pull orphans (the coupling)

`FollowStallWatchdog` → `MultiPeerFollower.forceReconnectAll()` closes **every** live session,
including the **outbound duplex connections bean diffuses through**. So a forge right after the
watchdog fires lands with **0 pulls** (no peers to serve it) → born-orphan on a losing fork. And the
#68 caught-up gate doesn't save it: bean was "caught up to its (poor) peers" (`network 0`), so #68
let it forge while it was actually behind the *real* network. Stall + blunt recovery + poor peers ⇒
the zero-pull orphans.

## Fix (implemented — corrected after a live wedge)

**Prefer preserving diffusion on a quiet stall, but never preserve *forever*.**
`MultiPeerFollower.stallResponse(ourTipBlockNo, candidateTipBlockNos, consecutiveQuietStalls)`
(pure, unit-tested) returns one of three:

- `RECONNECT_PEER_AHEAD` — some peer's candidate tip is **beyond** our tip: a real fetch-stall
  (blocks we should be pulling but are stuck on; #125-adjacent). Blunt `forceReconnectAll()`.
- `PRESERVE_DIFFUSION` — **every** peer caught up to us **and** this is the *first* quiet window. A
  blanket reconnect would get nothing new and tear down the **outbound diffusion duplexes**
  (`N2nDuplex` per connection) → a forge right after lands 0-pull. So hold the diffusion surface and
  let a transient quiet stall self-recover via a fresh peer (live: <100 s).
- `RECONNECT_ESCALATED` — every peer caught up to us **but the freeze has survived
  `STALL_PRESERVE_QUIET_WINDOWS` (=1) windows**. The never-wedge fallback (see below). `forceReconnectAll()`.

The caller counts consecutive watchdog fires on the same frozen tip (the #69 watchdog fires once per
`STALL_RECOVERY_MILLIS` window) and resets the count when the tip advances.

### The wedge this first got wrong (d650e668, live — fixed)

The first cut returned only `RECONNECT`/`PRESERVE_DIFFUSION` and preserved **indefinitely** while no
peer was ahead. That **wedged the live producer**: a quiet stall persisted, the top-up brought **no
fresh peers** (`[multipeer] churn: +0 -N → following 16 peer(s); start=[]`), so no peer ever
surfaced a higher tip to flip it to reconnect — and because preserve never reconnects, the node sat
**stuck >30 min at one tip** (missed its forge). The self-healing premise ("fresh peers will
arrive") is false when the peer supplier is exhausted. The `forceReconnectAll()` path never had this
failure mode (it always re-intersects). Correction: bound preserve to the first window, then fall
back to `forceReconnectAll()` — recovering the **never-wedge guarantee** while keeping the no-churn
benefit for the *transient* quiet stalls (which recovered in <100 s, well inside one window).
Escalation only fires while the node is already stuck/behind, where the #46/#68 sync gate would skip
a forge anyway — so the fallback reconnect does **not** reintroduce the 0-pull-orphan it avoided.

Why not the originally-staged "surgical per-peer reconnect"? An ultrathink showed the signal it
needs — last *ChainSync-wire* activity — isn't cleanly available (`requestNext` transparently waits
through `AwaitReply`), so it can't tell a healthy-quiet peer from a wedged one.

Regression: `Regression_136_quiet_stall_preserves_diffusion` — first window ⇒ `PRESERVE_DIFFUSION`,
**persistent quiet stall ⇒ `RECONNECT_ESCALATED` (never wedges)**, peer ahead ⇒
`RECONNECT_PEER_AHEAD`. Unit: `MultiPeerStallResponseTest`.

**Still the root, separately:** peer quality — bean's cold-start peers don't reflect the real
network tip, so #68 can mis-read "caught up." That's the #131 (discovery) + #76/#88 (delivery-ranked
stickiness / fast-evict) + #135 (generational tiers) workstream. This fix removes the *damage* the
stall does (the diffusion-destroying recovery); it does not by itself make the peer set good.

## Cross-refs
- `node-app/.../MultiPeerFollower.java` — `forceReconnectAll`, `followDynamic` watchdog tick,
  `lastServedAtMillis`.
- `node-app/.../FollowStallWatchdog.java` — the #69 tip-frozen detector (150 s).
- [forge-on-fork-stall.md](forge-on-fork-stall.md) (the #124/#125 lock stalls — distinct, bounded),
  memory `forge-leap-rca-darwin2-memory`.
