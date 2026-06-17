---
type: ADR
title: "ADR-0017: Unified N2N diffusion layer — the duplex `N2nDuplex` bundle"
---

# ADR-0017: Unified N2N diffusion layer — the duplex `N2nDuplex` bundle

- **Status:** Accepted (Stage 0/1 shipped — plan
  [../plan/n2n-multipeer-diffusion.md](../plan/n2n-multipeer-diffusion.md) §8 called
  for this ADR "once Stage 0/1 shape is confirmed")
- **Date:** 2026-06-17
- **Related:** [ADR-0009](0009-extract-consensus-module.md) (the `consensus` module
  that owns fork choice — `ChainSelection`/`MultiPeerSelection`),
  [../plan/n2n-multipeer-diffusion.md](../plan/n2n-multipeer-diffusion.md) (scope +
  staged plan), [../research/crypto/praos-nonce.md](../research/crypto/praos-nonce.md)

## Context

cardano-bean forged valid blocks (M3.5 proven: a stock node adopts them
byte-for-byte) but a Preview forge (block 4387560, slot 114954827) was **orphaned**.
Root cause was *not* a height-battle loss — `FullNodeMain` ran **no responders**, so
a forged block never diffused: Koios never saw it. N2N block propagation is
**pull-based** (ChainSync/BlockFetch are consumer-driven); a node cannot "push" a
block. A peer learns our block only by running *its* ChainSync against *our*
ChainSyncServer. We had the server (`RelayServer`, M3.5-proven inbound) and the
follow client (`NodeFollower`), but each was **half** of a connection:

- `NodeFollower` — initiators only (follow + push mempool); served nothing.
- `RelayServer` — responders only (serve chain + consume txs); followed nothing.
- `MultiPeerFollower` — N initiators + Praos fork choice; served nothing.

A Cardano connection is **full-duplex**: one handshake, then both ends may run the
full mini-protocol bundle in *both* directions over the same `Mux`. So an outbound
connection we dial can also serve our chain back to the upstream — **diffusion
behind NAT, no inbound listener** — and an inbound connection can also be followed.

## Decision

Converge the three paths onto **one** per-connection diffusion bundle, `N2nDuplex`
(in `node-app/.../node/relay/`), started identically regardless of who dialed:

- **Responder half** (`N2nResponders`): `ChainSyncServer` + `BlockFetchServer` over a
  `ChainDbChainReader` (serve our selected chain — *this is what diffuses forged
  blocks*), `KeepAliveServer`, `TxSubmission2Server` + `MempoolTxConsumer` (pull the
  peer's txs into the shared mempool).
- **Provider initiator** (`TxSubmission2Client` + `MempoolTxProvider`): push our
  mempool to the peer, so an N2C-submitted tx reaches the network.

The peer's own ChainSync/BlockFetch **initiators** (which feed fork choice) are owned
by the follow loop, not `N2nDuplex` — the bundle is only the diffusion (serve + push)
half. Each part runs on its own virtual thread and ends when the mux closes.

Wiring per the staged plan (each stage independently shippable):

- **Stage 0** — `NodeFollower` (the default single-peer path) starts `N2nDuplex` on
  its outbound connection. *This alone makes BEAN-pool forges diffusible behind NAT.*
- **Stage 1** — `MultiPeerFollower.tcpFactory` gains a diffusing overload that starts
  the **same** `N2nDuplex` on every one of the N outbound connections, all sharing one
  `ChainDb` + `Mempool`. Praos fork choice across the peers' candidate fragments was
  already in place (`MultiPeerSelection` + `CandidateRegistry`); diffusion is now
  layered on. Result: multi-peer follow **with** full block/mempool diffusion —
  maximising reach (§5.1: connect to many peers, some will sync from us).
- **Stage 3 inbound** — `FullNodeMain --listen <port>` runs `RelayServer`'s accept
  loop so the network can dial us (paired with a public forward — the
  `x.zw3rkpool.com` tunnel — for NAT traversal) and sync our chain.

Shared state is the single source of truth for all three concerns: the selected
`ChainDb` tip is what the responders **serve**, what the follow **adopts**, and what
the producer **forges** on; the one `Mempool` is pushed by every provider, admitted
by every consumer, and fed by N2C submissions.

## Consequences

- **Forged blocks diffuse** over the existing outbound connection(s) without any
  inbound reachability — the NAT-friendly path (darwin-2). Reach stays *probabilistic*
  (§5.1): it depends on peers promoting us to "hot" and syncing from us. The
  operational complement is many peers (`--ledger-peers`) + a registered, reachable
  relay (the pools advertise `x.zw3rkpool.com:3001`). The KPI is the share of our
  forged blocks that land on the canonical chain (Koios).
- **One tested composition** instead of three half-implementations. `NodeFollower`'s
  two inline blocks collapse to a single `N2nDuplex.start`; `MultiPeerFollower` reuses
  it. Unit-tested on a loopback `Mux` pair (`N2nDuplexTest`, `N2nRespondersTest`): a
  real `ChainSyncClient`/`BlockFetchClient` syncs our chain and fetches our tip block.
- **Resource cost**: N peers × ~8 virtual threads — cheap on the JVM's virtual
  threads; bounded by `maxPeers` and the per-connection buffers.
- **Reorg consistency**: a fork-choice switch rolls the `ChainDb`; the responders'
  `ChainDbChainReader` reads the live tip, so they serve the switched chain
  automatically.

## Deliberate simplifications (not done; revisit if needed)

- **Peer governor tiering** (hot/warm/cold promotion/demotion) — bean uses a *flat*
  followed set of `targetCount` stake-weighted ledger peers with churn
  (`GovernorPeerProvider` + `MultiPeerFollower`'s reconcile), not the full
  ouroboros-network 3-tier governor. Adequate for a handful of pools; the tiering is
  over-engineering at this scale.
- **Following inbound peers** — `--listen` peers are *served* (diffusion out), not
  folded into the fork-choice follow set. A producer follows its own upstream relays;
  adopting chains from unauthenticated inbound peers is a relay feature (and a mild
  eclipse surface) deferred until bean acts as a pure relay.
- **PeerSharing mini-protocol** — peer discovery is covered by ledger peers
  (`LedgerPeerDiscovery`); PeerSharing is a separate protocol deferred as optional
  (plan Stage 3) for marginal added discovery.
