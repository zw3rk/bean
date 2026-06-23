---
type: Research
title: "The recurring 150s ChainSync stall — RCA (#136)"
---

# The recurring 150s keepalive-masked ChainSync stall (#136)

**Status:** RCA done (2026-06-23), fix staged. Pre-existing — NOT caused by #129/#130/#131 (the
prior bundle `e953af68`, without peer-sharing, had the identical ~2-stalls-per-45-min run).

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

## Fix directions

1. **Surgical recovery (targeted).** On a stall, reconnect only the *stale* peers (no ChainSync
   activity for N s) and **preserve the responsive peers + the diffusion duplexes**, instead of
   `forceReconnectAll()`. Needs a per-peer "last ChainSync message received" timestamp bean doesn't
   currently expose (the `cs.i` age lives in the mux) — add it, or approximate via a per-peer
   header-arrival stamp in `runPeer`. Reduces the diffusion-disrupting churn that makes the orphans.
2. **Don't churn when nothing is fetchable.** Distinguish "a peer has a higher tip I can't fetch"
   (real stall → reconnect, the #125 case, now bounded) from "all my peers are caught up to me"
   (quiet/poor → top up with *fresh* peers, don't tear down the working set).
3. **Peer quality (the root).** The deeper cause is the poor cold-start peer set — bean's peers
   don't reflect the real network tip, so #68 mis-reads "caught up." This is the #131 (discovery) +
   #76/#88 (delivery-ranked stickiness / fast-evict) + #135 (generational tiers) workstream.

The targeted, lowest-risk first step is (1)+(2): make the recovery preserve the diffusion surface
and only replace the non-delivering peers — TDD a pure "which sessions to reconnect" decision, then
wire it. Its own bundle/deploy.

## Cross-refs
- `node-app/.../MultiPeerFollower.java` — `forceReconnectAll`, `followDynamic` watchdog tick,
  `lastServedAtMillis`.
- `node-app/.../FollowStallWatchdog.java` — the #69 tip-frozen detector (150 s).
- [forge-on-fork-stall.md](forge-on-fork-stall.md) (the #124/#125 lock stalls — distinct, bounded),
  memory `forge-leap-rca-darwin2-memory`.
