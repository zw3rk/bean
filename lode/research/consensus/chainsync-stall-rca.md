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

## Fix (implemented)

**Gate the blunt recovery on a peer being genuinely ahead of us** — RCA fix-direction 2, the
simplest correct lever. `MultiPeerFollower.stallResponse(ourTipBlockNo, candidateTipBlockNos)`
(pure, unit-tested) returns:

- `RECONNECT` — some peer's candidate tip is **beyond** our tip: a real fetch-stall (blocks we
  should be pulling but are stuck on; #125-adjacent). Keep the existing `forceReconnectAll()` — no
  recovery regression.
- `PRESERVE_DIFFUSION` — **every** connected peer is caught up to us (the common case: quiet network
  / poor cold-restart peer set). A blanket reconnect would get nothing new and tear down the
  **outbound diffusion duplexes** (`N2nDuplex` per connection) → a forge right after lands 0-pull.
  So *don't* reconnect: hold the diffusion surface and let the periodic ledger-peer reconcile + #88
  health-evict bring **fresh** peers. Whichever finally shows a higher tip flips the next tick to
  `RECONNECT` and recovers — self-healing, one reconcile-cycle slower, but diffusion stays up.

Why not the originally-staged "surgical per-peer reconnect" (reconnect only the stale `cs.i`
connections)? An ultrathink showed the signal it needs — last *ChainSync-wire* activity — isn't
cleanly available at the `MultiPeerFollower` level (`requestNext` transparently waits through
`AwaitReply`, so a requestNext-return stamp can't tell a healthy-quiet peer from a wedged one), and
crucially it can't distinguish a *newly-connected-but-empty* peer from an *actively-delivering* one.
The peer-ahead gate needs **no** new mux plumbing, uses signals already in hand
(`registry.candidateTips()` vs our tip), is strictly *more conservative* than the blunt recovery
(can't worsen diffusion), and directly removes the self-inflicted 0-pull coupling. The #125 bound
already neutralised the *one-hung-peer-holds-`selectionMonitor`* case, so the residual stalls are
exactly the no-peer-ahead case this gate targets.

Regression: `Regression_136_quiet_stall_preserves_diffusion` (all-caught-up ⇒ `PRESERVE_DIFFUSION`;
a fresh peer ahead ⇒ `RECONNECT`). Unit: `MultiPeerStallResponseTest`.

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
