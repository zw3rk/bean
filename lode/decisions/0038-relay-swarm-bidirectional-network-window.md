---
type: ADR
title: "ADR-0038: Relay swarm is a bidirectional network window, not a one-way fan-out"
---

# ADR-0038: Relay swarm is a bidirectional network window, not a one-way fan-out

- **Status:** Proposed
- **Date:** 2026-07-06
- **Related:** [ADR-0017](0017-unified-n2n-diffusion-layer.md) (the duplex serve-on-outbound bearer
  this builds on), [ADR-0020](0020-history-truncation.md) (non-archival relay window), the design +
  sequenced plan in [lode/plan/relay-swarm-bidirectional-rework.md](../plan/relay-swarm-bidirectional-rework.md),
  the [#52 postmortem](../postmortem/2026-06-29-preview-follows-cross-network-chain.md), the
  [:4002 backhaul-stall RCA](../reports/2026-07-03-relay-4002-backhaul-stall-rca.md); tasks **#93**
  (two-way flow umbrella), **SW-1 = #171** (backhaul robustness), **SW-2 = #172** (trusted push),
  **#90/#91** (ingress self-recovery / swarm re-anchor, landed).

## Context

The `bean-relays` fly swarm (`node-app/.../node/relay/`, `bean --relay-mode`) was implemented **one-way**:
each machine follows exactly one upstream into a single `WindowedChainReader`
(`RelayService.java:327`), validates nothing, and fans that window out — its own Javadoc: *"the window
mirrors exactly one upstream (bean) … Downstream peers are pure consumers."* `RelayFollower` follows
bean; the **producer** reads the wider network directly (`--peers`/`--ledger-peers`). So the swarm is a
one-way megaphone: blocks flow OUT (bean → ingress → swarm → public peers) but nothing flows IN (the
network's blocks/mempool never enter the swarm, and the producer cannot read the network *through* it).

This is a **drift** from the intended design, and it keeps getting rediscovered and lost: task **#93**
sat pending, `cloud/relay-fly/README.md` and an arch-principle memory both state the two-way intent,
but there is **no ADR** — so each session re-derives it. The one-way build also causes concrete live
failures, captured 2026-07-06 (see the design doc §1):

- **One-way, live.** The only outbound dial (`RelayBootstrapDialer`, #89) is **serve-only** — it
  PeerSharing-advertises bean's address and never runs an initiator follow against the peer
  (`RelayBootstrapDialer.java:346-348`). No path reads an external chain into the swarm.
- **Frozen-stale, live.** The producer's anycast dial feeds ONE machine; non-fed machines follow a
  sibling. When a feed froze, `sjc/iad/nrt` stranded **~1165 blocks** behind the fed `fra` machine,
  all reporting `Δ=0` — "current relative to their frozen upstream" — so the #91 re-anchor never fired
  and the `⚠ PARKED` heartbeat (pure forward-progress, no absolute-lag reference) could not tell
  "frozen-stale" from "quiet chain." They did not recover.

## Decision

**The relay swarm SHALL be the producer's BIDIRECTIONAL window into the public Cardano network**, not a
one-way fan-out. Concretely, the swarm:

1. **peers with and READS external pools/relays** (a validated in-direction), so the producer can read
   the network's most-recent tips/blocks **through** the swarm;
2. **serves bean's canonical (validated) chain to the public** and **carries bean's forged blocks** out
   (the existing out-direction);
3. **firewall corollary:** a fully-firewalled pool (no inbound) reads the network externally via the
   swarm AND writes its blocks to the swarm — the swarm is the pool's **dialable bidirectional proxy**.

The only privileged thing about pool↔swarm is the **authenticated (relay-auth) channel with PUSH**;
everything else the swarm does is ordinary un-privileged network peering.

### Non-negotiable constraints

1. **The producer knows exactly ONE opaque anycast endpoint and MUST NEVER learn the fleet exists** —
   no per-machine addressing, no fly/WireGuard-per-machine coupling (rejected by the owner **twice**).
   Reaching all machines and staying current is the **swarm's** job; the anycast single-feed (one
   machine fed directly) is **by design**.
2. **The swarm MUST validate external reads before serving them as canonical** — it must **NEVER**
   serve an unvalidated external chain as bean's. This is the [#52](../postmortem/2026-06-29-preview-follows-cross-network-chain.md)
   wrong-chain incident (a Preview relay/producer adopted a slot-126.9M **cross-network Preprod** chain
   because fork-choice lacked a genesis-descent check and reused pool keys passed Praos). **Trust
   boundary:** external reads are **UNVALIDATED candidate data the PRODUCER validates**
   (genesis-descent + Praos); the swarm keeps them in a *separate network-candidate view* that is never
   served to the public and never merged into the canonical window on the relay's own authority. The
   swarm serves **only bean's validated canonical chain** to the public; a candidate becomes canonical
   only after bean validates it and re-feeds it down the trusted channel.

## Consequences

- **Enables the firewall/NAT scenario** — a fully-firewalled pool participates with no inbound, over
  one outbound authenticated duplex (write its blocks + read a validated network view), realizing the
  duplex bearer of [ADR-0017](0017-unified-n2n-diffusion-layer.md).
- **Enables resilience** — once every machine reads the network independently, a single-feed freeze can
  no longer strand a region; the internal producer-feed becomes one input among many (the deep fix for
  the frozen-stale bug above). GAP 1 (bidirectional read) and GAP 2 (backhaul robustness) are the same
  fix viewed twice.
- **Removes the one-way #52-safety-by-construction** and replaces it with an **explicit trust
  boundary** (two views: canonical served window vs unvalidated network-candidate view) that the
  implementation MUST enforce — the #52 foreign-genesis vector must be a red-first regression on the
  pull-back path.
- **Requires** the sequenced work in [the design doc](../plan/relay-swarm-bidirectional-rework.md):
  **SW-1 (#171)** wall-clock staleness + leading-tip gossip + directed re-anchor (backhaul robustness,
  land first), **SW-2 (#172)** forge-time authenticated block PUSH (first-hop latency), and the
  **bidirectional-read core (#93)** — the network-candidate view, bounded external reads, and the
  validated pull-back arrow — landed as one coherent change behind the trust boundary. Builds on the
  landed **#90** (ingress self-recovery) and **#91** (swarm `reanchorAhead`).
- **The relay stays crypto-free** — it still validates nothing itself; all validation stays with bean.
  The change is *what the swarm reads and how the two views are kept separate*, not the relay's trust
  root.
