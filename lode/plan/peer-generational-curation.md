---
type: Plan
title: "Generational peer curation — nursery → known → trusted (#135)"
status: design (confirm before implementing)
---

# Generational peer curation (#135)

A GC-style tiered peer-management model: peers are born into a **nursery**, earn promotion to
**known** then **trusted** by sustained good service, are **demoted** (not evicted) one level on
degradation, are **evicted** only from the nursery for poor performance, and are **evicted from any
tier immediately** on a fatal (ban) signal. The goal is *hysteresis*: a proven peer survives a
latency blip instead of being churned out, while newcomers (especially #131 peer-sharing discoveries)
are auditioned safely.

## Why — what we have vs what's missing

Today's peer management is **flat + ranked + grace-buffered**, not tiered:

| capability | exists today | file |
|---|---|---|
| delivery/latency ranking | ✅ retain top ~75% by tip-delivery | `p2p/StickyPeers` (`servedAtMillis`) |
| strict-upgrade replacement | ✅ only drop-slow into a proven-faster peer | `sync/AdaptivePeerSelector` |
| grace before acting | ✅ `lagGraceMillis`, `silentMillis`, `minKeep` | `p2p/PeerHealth` (`Verdict`) |
| fatal → evict regardless | ✅ wrong-network ban (instant) | `node/PeerBanPolicy` (#130), `CandidateRegistry.ban` (invalid header) |
| **explicit tiers** | ❌ `Verdict ∈ {HEALTHY, EVICT_LAGGING, EVICT_SILENT}` | — |
| **promotion** on good service | ❌ no upward state | — |
| **demote-before-evict + tier protection** | ❌ any peer directly evictable | — |

`StickyPeers` *approximates* "keep the proven ones" with blind 75% retention, but re-rolls 25% every
cycle regardless of how long a peer has faithfully served — so a trusted long-server can be churned
out by one blip. The generational model replaces that approximation with explicit standing.

## Model

Three tiers, each capacity-bounded (so the follow set stays bounded and stable):

- **nursery** (cap `N`) — new/unproven: ledger-sampled newcomers + #131 peer-sharing discoveries.
  The **only** tier directly evictable for *performance*. A nursery peer with a bad `PeerHealth`
  verdict is evicted.
- **known** (cap `K`) — promoted from nursery after proven delivery. Degradation **demotes** to
  nursery (then it must re-earn its place or be evicted); never directly evicted for a blip.
- **trusted** (cap `T`) — promoted from known after sustained fast, reliable service. Most protected:
  degradation **demotes** to known, never straight to eviction.

### Transitions — a pure function

```
Decision transition(PeerTier current, Signal signal, Dwell dwell)
  // Signal = {goodDelivery(latency), degraded(verdict), fatal(reason)}
```

- **fatal(reason)** → `EVICT` from *any* tier, immediately (wrong-network #130, invalid header/body,
  >k fork). The cross-tier kill switch.
- **degraded** (PeerHealth `EVICT_LAGGING`/`EVICT_SILENT`):
  - nursery → `EVICT`
  - known → `DEMOTE` to nursery
  - trusted → `DEMOTE` to known
- **goodDelivery**, sustained past the per-tier dwell (≥ `promoteAfter` good runs + latency ≤ tier
  bound):
  - nursery → `PROMOTE` to known
  - known → `PROMOTE` to trusted
  - trusted → stay (already top)
- otherwise → `STAY`.

Hysteresis is the point: one bad evaluation costs a trusted peer *one level*, not its slot; one good
run does not instantly promote (dwell/sample-count gate).

### Signals — reuse what exists

- **goodDelivery / latency** — `MultiPeerFollower.servedAtMillis(peer)` (already drives StickyPeers)
  + a delivered-run counter.
- **degraded** — `PeerHealth.classify(...) → Verdict` (already computes `EVICT_LAGGING`/`EVICT_SILENT`
  with grace). In the tier model its "EVICT" verdict means *demote* (except in the nursery).
- **fatal** — `PeerBanPolicy.banOnHandshakeRefusal` (#130) + `CandidateRegistry`'s invalid-header ban.

## Integration

- A per-peer `PeerTierState { tier, goodRuns, lastGoodMillis, enteredTierMillis }`, held in a
  `PeerGenerations` component (or in `MultiPeerFollower`).
- **Retention priority** at reconcile/trim: trusted > known > nursery. When trimming to the
  `--ledger-peers` target, drop **nursery first**, then known, **never trusted** (unless fatal). This
  *subsumes* StickyPeers' 75% retention (now "retain trusted+known, re-roll nursery") and PeerHealth's
  direct eviction (now "nursery-only direct evict; else demote").
- **#131 peer-sharing**: `SharedPeerBlend`'s discovered peers enter the **nursery**; the tier model
  promotes the ones that prove fast, and a fatal/ban (#130) drops the bad ones from any tier — so the
  wider discovered set is curated safely. This is the curation policy the #131 blend feeds.

### Tier capacities (initial, tune empirically)

With a `--ledger-peers 20` target: e.g. `T=6` trusted, `K=8` known, `N=6` nursery. Promotion into a
full tier demotes/evicts the weakest occupant. Exact dwell (`promoteAfter` good runs), latency bounds,
and caps are tuning parameters — start conservative, measure on the live producer.

## TDD

- Pure `PeerTiers.transition(state, signal, dwell)` — `+/-`:
  - promote nursery→known→trusted on sustained good delivery (dwell respected — not instant);
  - degraded demotes one level (trusted→known, known→nursery) — **not** eviction;
  - degraded in nursery → evict;
  - fatal → evict from *every* tier (nursery, known, trusted);
  - hysteresis: a single trusted blip → known, survives (regression for the "churned a proven peer"
    failure mode StickyPeers had).
- Integration: `MultiPeerFollower` curation keeps a trusted peer across a churn cycle that would have
  dropped it under StickyPeers' blind 25% re-roll.

## Open questions (confirm before implementing)

1. Subsume `StickyPeers` + `PeerHealth` outright, or layer the tier model on top initially (lower
   risk, then retire the flat path)?
2. Promotion thresholds + tier caps vs the `--ledger-peers` target — start values above; tune live.
3. Does "trusted" also protect against the eclipse-resistance re-roll (we still want *some* nursery
   churn for discovery)? Yes — re-roll happens **within the nursery**, leaving trusted/known stable.

## Cross-refs

- #130 `PeerBanPolicy` / `WrongNetworkPeerException` — the fatal-evict signal.
- #131 `p2p/SharedPeerBlend` — discovered peers feed the nursery.
- `p2p/StickyPeers`, `p2p/PeerHealth`, `sync/AdaptivePeerSelector` — the machinery this subsumes.
- `lode/plan/peer-fast-eviction.md` — the prior (flat) eviction work this generalizes.
