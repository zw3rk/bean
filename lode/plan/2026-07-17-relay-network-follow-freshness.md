---
type: Report
title: "Plan — relay served-window freshness (preview diffusion): add a network follow"
date: 2026-07-17
---

# Plan — relay served-window freshness (preview diffusion) — FOR REVIEW

## 1. RCA (settled, evidence-backed)

The fly relay's served window is filled **only** by the producer's forge-triggered block-push
(`RelayBlockPushFeed` = `ForgeLoop.BlockPushSink`) + swarm gossip of the same. `RelayBootstrapDialer`
is **serve-only by design** (`RelayBootstrapDialer.java:52-53`: "NEVER write bean's window … no
follow/initiator ChainSync here") — the bootstrap dial is PeerSharing discovery, **not a network
follow**. So:

- **The window advances only when bean forges+pushes.** Between forges it is frozen at bean's last
  block; on each forge it jumps to the fresh tip — a sawtooth. Evidence (2026-07-17 soak vs Hetzner
  at-tip): preview tip pinned at `117611144` for ~9 min (gap 1027→1478 slots, 17→24 min) then jumped
  to `117612721` (gap 6) at the next forge. All 6 machines internally synced (not a per-machine/backhaul
  spread); sentry `137.66.56.242` serves EMPTY (excluded).
- **The window lacks the canonical chain context.** It holds bean's chain, not the network's. A next
  leader at the fresh canonical tip cannot `findIntersect` a window that only holds bean's frozen
  blocks → cannot roll forward to bean's freshly-forged block → **LATER-SLOT orphan** (15/23 preview,
  landing 32.4% vs ~91% ceiling). Even at the fresh forge-moment, the reanchor jump (`117611144`→
  `117612721`) is a fork jump off bean's old block, not a linear extension of the canonical tip.

## 2. Goal / success criterion

Per-machine probes show the served preview tip within a few slots of wall-clock **sustained** (0
stale/empty windows across a soak); producer-side `RelayHealthCheck` carries-our-tip rate rises from
~9% toward the Hetzner baseline; preview LATER-SLOT orphan share drops in the validated
`forge-adoption-ledger-preview.csv`; stable-window landing moves 32% → ~91% ceiling.

## 3. Design — add a relay-side network follow that keeps the window's canonical context fresh

**Core idea:** the relay must serve a chain a real network leader can intersect. That means the
window needs the **canonical chain, kept fresh**, with **bean's forged blocks presented on top** so
a leader can roll forward to them. Today it has only the latter.

Add an **initiator ChainSync + BlockFetch follow** of the network (the bootstrap peer the relay
already dials, and/or the PeerSharing-discovered peers) that writes the canonical chain into the
`WindowedChainReader`. This flips `RelayBootstrapDialer`'s "serve-only" for the follow path (or adds a
dedicated `RelayNetworkFollower`), gated per-net by the existing `bootstrap=` spec.

### Window writers after the change (coordination is the hard part)
The one `WindowedChainReader` would then have three writers — this coordination is the crux to get right:
1. **Network follow (NEW):** advances the window along the canonical chain (`addBlock`), keeping it
   fresh between forges. Provides the intersect context leaders need.
2. **Block-push (existing):** bean's forged block B. If B extends the current (now-fresh canonical)
   tip → clean `addBlock`. If the canonical chain has moved past B's parent → a **shallow reanchor to
   B** (present bean's fork so a leader can roll forward to it and fork-choose). The leader's fork
   choice — not the relay — decides B vs the competing block; the relay's only job is to *deliver* B
   with context, fast.
3. **Swarm (existing):** sibling header-gossip; unchanged, but now gossiping a fresh window.

### #52 / trust boundary
- **Outbound serve:** the relay following + relaying the network chain to consumers is normal relay
  behaviour (consumers validate what they adopt). This does **not** violate #52.
- **Inbound (producer pull):** unchanged — the producer still validates whatever it pulls from the
  swarm. #52's "never serve an unvalidated chain as canonical *to the producer*" stays intact because
  the producer's validation is independent of what the relay follows.
- The relay stays crypto-free; it never fork-chooses — it presents bean's preferred chain (canonical
  context + bean's forged blocks) and the consuming leader decides.

### Interaction with #33 / RELAY-16 (rollback authority)
- The network follow becomes a legitimate window writer that does `addBlock` and, on a real network
  rollback, `rollbackTo(point)` (bounded, in-window — never ORIGIN). This must be reconciled with the
  existing "producer feed = sole rollback authority" `FollowPolicy` and the RELAY-16 note. Likely: the
  network follow uses the bounded in-window rollback (allowed for non-origin) and never the ORIGIN
  wipe; the block-push keeps its reanchor authority for bean's forks.

## 4. Phased implementation (each phase independently verifiable)

- **Phase 0 — spike/measure:** confirm on ONE canary machine that a bootstrap initiator-ChainSync
  follow keeps the window fresh (per-machine probe: served tip ≈ Hetzner) without destabilising the
  block-push. De-risks the coordination before fleet code.
- **Phase 1 — network follow keeps the window fresh (canonical context).** Add `RelayNetworkFollower`
  (initiator ChainSync+BlockFetch of the bootstrap), writing the window. TDD: a follow fills the
  window to a peer's tip; coexists with block-push (bean's block still lands as tip). Verify
  per-machine freshness (0 stale). This alone should let leaders *intersect* the relay.
- **Phase 2 — coherent bean's-fork presentation.** Ensure the block-push reanchors to bean's B onto
  the fresh window when it forks, and the follow doesn't immediately overwrite it before it diffuses.
  Rollback-authority reconciliation. TDD the follow⇄push interleaving.
- **Phase 3 — verify diffusion end-to-end.** Producer-side carries-our-tip rate ↑; LATER-SLOT orphan
  share ↓ in the tracker CSV. Sustained per-machine freshness soak.

## 5. Risks / open questions (for your review)

1. **Fork presentation vs fork choice.** The relay presenting bean's fork only *offers* it; landing
   still needs B to reach the leader before the competing block (timing) and win the leader's fork
   choice. Freshness is necessary but may not be *sufficient* to hit 91% — some LATER-SLOT loss is
   raw propagation latency. Phase 1 measures how much freshness alone recovers.
2. **Follow⇄push coordination.** Two writers advancing the same window (canonical follow + bean's
   forks) can race/thrash (reanchor churn — the R-FANOUT/RELAY-16 family). Needs careful authority +
   the bounded-rollback rules. This is the main engineering risk.
3. **Load on the 256 MB tier.** A full initiator ChainSync+BlockFetch follow per net (preview, preprod,
   leios) adds CPU/heap/bandwidth. Must confirm it fits (the tier is currently ~90–133 MB of 256 MB).
   Header-only follow may suffice for the *context* (bodies via the existing on-demand path).
4. **Which peer to follow.** One bootstrap is a single point; PeerSharing-discovered peers add
   resilience but also the DIFF-1/warm-but-never-fetch class. Start with the bootstrap, widen if needed.
5. **Is this the intended architecture?** This reverses the explicit "window filled by producer only"
   design. If the owner intends the relay to serve *only* bean's validated chain (never the followed
   network), then diffusion can't be fixed relay-side and the answer is elsewhere (e.g. producer
   pushes its whole followed chain — but that's producer-side, off-limits here).

## 6. Verification method (reusable)
- Per-machine `RelayFleetHealthMain` on each of the 6 machines (localhost :3001/:3002/:3003), served
  tip vs Hetzner at-tip reference, sustained (≥15 min soak), cs.i vs bf.i split. Exclude sentry.
- Producer-side: grep `RelayHealthCheck`/`carries our tip`/`IntersectNotFound` on darwin-2 (read-only,
  never restart the producer).
- Tracker: `forge-adoption-ledger-preview.csv` LATER-SLOT orphan share (validated trustworthy).

## 7. Rollout
- Canary ONE fly machine (Phase 0/1), per-machine verify, then roll the fleet. Tag every deploy.
- Never touch the producers or the sentry-DNS decision (owner-gated).
