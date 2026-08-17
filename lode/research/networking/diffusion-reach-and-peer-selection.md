---
type: Research
title: "Diffusion reach — what peer-selection favours, and where bean stands"
---

# Diffusion reach — what peer-selection favours, and where bean stands

Why ~40–58% of our forged blocks orphan, what actually drives it, and how bean's peer-selection
compares to the cardano-node (Haskell) criteria. Companion to the light-relay-design research
note (not retained in this repository) and the ouroboros-network governor digest
[../ouroboros-network/peer-selection-governor.md](../ouroboros-network/peer-selection-governor.md).

## 1. The losses are NOT producer-link-bound (measured 2026-06-29)
We assumed the producer's uplink was the diffusion bottleneck. Measurements say otherwise:

- **Blocks are small.** Preview blocks are near-empty (hundreds of bytes – a few KB). Bandwidth is
  not the limit, even serving every follower.
- **The tunnel is ~40 ms, not intercontinental.** `bean → x` over WireGuard = **40 ms** RTT; bean is
  well-connected (6–18 ms to anycast DNS). The producer is not on a slow/distant link.
- **The relay host is not closer to peers than bean.** For a sampled peer: `bean→peer ≈ 112 ms`,
  `x→peer ≈ 125 ms`. x (Hetzner) is *not* a latency win over bean for reaching peers.
- **`n_pulls ≈ 1.8` of 29 connected consumers** pull each forged block — but most of the 29 aren't
  building on our chain as their best, so they never fetch it regardless of how fast we serve.

So the bottleneck is **reach** — *how many nodes select us and build on our block fast enough to
win the race* — not the producer's bandwidth (small blocks) or latency (40 ms tunnel, x no closer).
A relay buys at most the ~40 ms tunnel hop + fan-out (only matters for big blocks) + real peer IPs;
it is a third-order fix, not the lever. (Honest caveat already in light-relay-design.md §7.3.)

## 2. What cardano-node peer-selection actually favours
Two **separate** mechanisms, two **different** metrics (source: ouroboros-network, verified in the
governor digest):

### (a) Whether peers even *meet* you (cold/known set) → STAKE
`LedgerPeers.hs` fills the known set by **stake-weighted sampling** of `[(PoolStake, relays)]`: draw
a **pool ∝ its relative stake**, then a relay uniformly within it. Two refinements:
- **`AllLedgerPeers`: apply `sqrt` to each stake** before normalising — flattens the curve so small
  pools are sampled *more* than pure-linear (but still stake-ranked).
- **`BigLedgerPeers`: raw stake**, keeping the pools that make up the **top 90%** of stake
  (`bigLedgerPeerQuota = 0.9`) — a separate, always-present "backbone" set.

→ **Higher stake ⇒ sampled by more nodes ⇒ connected by more nodes.** This is the first-order reach
lever. (+ **local roots** = configured/trusted peers, always kept; + **peer-sharing** gossip.)

### (b) Whether a connected peer keeps you *hot* (active = pulled-from) → UPSTREAMYNESS + FETCHYNESS
Among `active ⊆ established ⊆ known` (relay targets active 20 / established 30 / known 150), when a
hot peer must be demoted, `policyPickHotPeersToDemote` picks the **worst by
`upstreamyness + fetchynessBlocks`**:
- **`upstreamyness`** — how often the peer is **first to deliver a new block/header** (ahead of your
  other peers). "Is this a fresh source of chain?"
- **`fetchynessBlocks`** — how many blocks you actually `BlockFetch`'d from it (real contribution).

The **churn** loop (`Churn.hs`, ~55 min deadline cadence) lowers then restores a target, forcing
re-selection — eclipse resistance, keeps the hot set meritocratic. Flaky peers (connection failures,
the "tepid" flag) are also deprioritised.

### Lever ranking for OUR reach
1. **Stake (#42)** — first-order: how many nodes sample/connect to us. We are low-stake → few
   followers → a forged block can't spread wide however fast we serve it.
2. **Upstreamyness** — second-order: for the peers that connect, we stay hot (and get pulled) only
   if we deliver new blocks **first**. This is the *one* reach gain a well-connected relay (#58)
   actually buys — first-to-deliver more often ⇒ kept hot by more peers.
3. **Producer link** — third-order: the ~40 ms tunnel. Real but small.

Note the **direction**: (a) and (b) are what *other* nodes apply to *us*; we can only move our
**stake** (#42) and our **delivery speed/first-ness** (relay #58 / forge-spin #43-45). We cannot
change other nodes' selection logic.

## 3. Where bean stands (audit of our peer-selection vs the above)
bean's governor selects *our outbound* peers — same criteria, applied by us. Status:

| Aspect | cardano-node | bean | gap |
|---|---|---|---|
| Discovery sampling | stake-weighted, **`sqrt`-flatten** (All) + **big-ledger top-90%** | stake-weighted, **linear** (`LedgerPeerSource`/`GovernorPeerProvider`, oversample→take), excludes own pool | **no sqrt-flatten, no big-ledger trio** — bean under-favours small pools vs upstream |
| Hot-peer ranking | `upstreamyness + fetchynessBlocks` | single `quality` = **freshness ≫ RTT ≫ recency** (`ShadowGovernor`, lexicographic) | bean **collapses + proxies** the upstream metric (acknowledged in `PeerMetrics.java`); does **not** track real upstreamyness (first-to-deliver count) or fetchyness (fetch bytes); **adds RTT** (upstream doesn't use it) |
| Live policy | full governor live | **connect-all + health-evict** live; the target-based governor is **SHADOW-only (#50)** | bean's live selection is simpler than its own governor |

Cites: `node-app/.../node/p2p/LedgerPeerSource.java` (`(relativeStake=Rational(stake), relays)`,
excludes own pool), `GovernorPeerProvider.java` ("stake-weighted, oversample→take to target"),
`ShadowGovernor.java` (freshness primary, RTT secondary, recency tertiary →
`PeerSelectionPolicy.byQuality`), `network-protocols/.../peerselection/PeerMetrics.java` (its doc
*explicitly* says it "collapses the upstream's `upstreamyness + fetchynessBlocks` … into a single
`quality(peer)`").

## 4. Implications
- **The dominant diffusion lever is #42 (stake)** — it's what makes *other* nodes sample and connect
  to us. The 3 unstaked-on-preprod pools (BEAN4/BEAN6/JAVA5, e298) are a concrete instance.
- **#58 relay** is worth it for the *one* reach gain it touches (upstreamyness — be first-to-deliver
  via a well-connected serve point) + real IPs + big-block fan-out. It is NOT the silver bullet; do
  not over-scope its expected landed-rate impact.
- **#50/#59 governor** is a *documented approximation* of cardano-node, shadow-only. Fold the faithful
  moves into #59: **big-ledger peers**, **`sqrt`-flatten** sampling, and **real upstreamyness/fetchyness**
  (replacing the freshness/RTT/recency proxy). One of these — big-ledger peering — is **not** secondary;
  see §5.
- Right-size expectations: serving faster (relay, forge-spin) + the WG transport help us *win the window
  for the followers we have*; they do not, by themselves, grow the follower set.

## 5. Where to focus — stake is impractical, so chase the non-stake reach levers
Stake (#42) is the first-order reach lever **but practically very hard** (~1M ADA × 20 pools), so it is
**deprioritised, not blocked on**. The actionable, stake-free path to better diffusion, in priority order:

1. **Reach the backbone directly — big-ledger peering (#59) + fast delivery (relay #58).** The key
   insight: a small pool can't have *many* followers, but it can connect its relay to the **top-90%-stake
   backbone** (the well-connected core every node maintains via `activeBig`/`establishedBig`). Then a
   forged block enters the core **directly**, propagates through it fast, and reaches the next block
   producer in the window — **winning the race despite low stake**. The same link keeps us *receiving*
   fresh blocks fast → higher upstreamyness → kept hot + gossiped (peer-sharing) → more followers over
   time, stake-free. bean has **no** big-ledger set today (linear sampling) — this is the highest-value
   non-stake change.
2. **Be a consistently-first deliverer (upstreamyness).** Relay (#58) + forge-spin (#43-45) + well-chosen
   peers (#59). First-to-deliver keeps us in others' hot sets and grows our peer-sharing footprint — the
   only stake-free way the follower set grows.
3. **Transport/serving polish** — WG (#62, done), per-IP cap (#63), the ~40 ms tunnel. Real but small.

Honest ceiling: without stake, absolute reach stays below a high-stake pool's — but **backbone peering +
fast first-delivery let a small pool win a far larger share of its races** than its raw follower count
suggests, because what wins is *the block reaching the fast-propagating core within the window*, not the
size of the direct follower set.
