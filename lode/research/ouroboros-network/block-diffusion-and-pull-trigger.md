---
type: Research
title: "Block diffusion: how a forged block reaches the network, and what triggers a pull"
---

# Block diffusion: how a forged block reaches the network, and what *exactly* triggers a pull

> Cross-checked against the Haskell reference (`ouroboros-network`, `ouroboros-consensus`) and
> bean's own serving path. Companion to [mini-protocols.md](mini-protocols.md),
> [ADR-0017](../../decisions/0017-unified-n2n-diffusion-layer.md), and the deploy/diffusion
> findings in the project memory `diffusion-deploy-gate`.

## TL;DR

N2N diffusion is **pull-based** — there is no push/broadcast. A producer adds its block to the
ChainDB; its **ChainSync server** then rolls the new *header* forward to every peer that holds an
open `MsgAwaitReply`; each of those peers independently decides — via its **BlockFetch decision
logic** — whether to fetch the *body*. A peer fetches our block **iff our header-chain is
*preferred* over its current chain at decision time** (longer, or equal-length winning the Praos
tiebreak), and only if it had us as an active ChainSync candidate in the first place (which is
driven by *its* peer selection — root/ledger peers by **stake**, not by how many peers we dial).

## The two mini-protocols

| | carries | direction of "agency" |
|---|---|---|
| **ChainSync** (N2N id 2) | block **headers**, + tip | server pushes headers to a client blocked on `MsgRequestNext` |
| **BlockFetch** (N2N id 3) | block **bodies** | client requests a range; server streams `MsgBlock` |

ChainSync tells a peer *what* exists; BlockFetch is the actual download. The "pull" we care about
for diffusion is the **BlockFetch request** — that is the peer committing to our block.

## What exactly triggers a pull — the Haskell reference

`ouroboros-network/.../BlockFetch/Decision.hs :: fetchDecisions` is a filter pipeline (read
bottom-up; `.`-composed). A block is fetched only if it survives **all** stages:

```
filterPlausibleCandidates   ← THE gate: our chain must be PREFERRED over the peer's current chain
  selectForkSuffixes        ← the fork must be within the last k blocks
  filterNotAlreadyFetched
  filterNotAlreadyInFlightWithPeer
  prioritisePeerChains      ← reorder by consensus order + DeltaQ network timing (prefers fast peers)
  filterNotAlreadyInFlightWithOtherPeers
  fetchRequestDecisions     ← final, subject to in-flight byte / concurrency limits
```

The decisive first gate, `plausibleCandidateChain`, is wired
(`ouroboros-consensus/.../MiniProtocol/BlockFetch/ClientInterface.hs`) to **`preferAnchoredCandidate`**
(`ouroboros-consensus/.../Util/AnchoredFragment.hs`) — the Praos chain order:

> a candidate is preferred (`ShouldSwitch`) iff it is **strictly longer** (greater `blockNo`), **or
> equal length and wins the tiebreak** (`SelectView`: VRF/issuer comparison).

**Precondition:** the peer must already run a ChainSync session against us so it *has* our header as
a candidate. A peer only does that if its own peer-governor promoted us to a hot slot — which is
governed by **root peers (its config) + ledger peers (stake-weighted)**. A tiny-stake pool is rarely
selected, so most peers never become candidates to pull from us regardless of how many we dial.

### Why this orphans blocks (the height race)

The gate is evaluated **at fetch-decision time, not at forge time.** Between our `MsgRollForward`
and the peer's decision, if a competing block arrives and advances the peer's current chain to
≥ our `blockNo`, `preferAnchoredCandidate` returns `ShouldNotSwitch` → declined → no pull → orphan.
A pull therefore requires our block to *still be the best tip when the peer gets around to deciding*
— so every millisecond of announce/propagation latency directly costs blocks. This is exactly what
orphaned 3 of bean's 4 epoch-1332 forges (only `4393074` was pulled in its window → adopted).

## How bean announces (our serving path)

bean is pull-based too: a `ChainSyncServer`
(`network-protocols/.../chainsync/ChainSyncServer.java`) runs per connected peer — inbound via
`RelayServer`, outbound via `N2nDuplex` (the duplex `initiatorOnly=false` connections; see ADR-0017
and the handshake duplex flag). Flow once a peer has caught up to our tip:

1. peer sends `MsgRequestNext` → bean replies **`MsgAwaitReply`** and holds the reply open;
2. bean **blocks on the ChainDB tip-change event** until the chain grows (see below);
3. on a forge/adopt, bean sends **`MsgRollForward(header, tip)`**;
4. the peer then BlockFetches the body — logged as `📤` by `LoggingChainReader` (the only direct
   diffusion signal we have).

### Event-driven announce (replaced a 50 ms poll)

Originally `ChainSyncServer.awaitNextHeader` **polled** `reader.nextHeader` every `50 ms` — adding up
to 50 ms of latency to every roll-forward, which is pure loss in the height race. We made it
**event-driven**, matching the Haskell node (whose ChainDB Follower unblocks via STM the instant
chain selection adopts a block — `ouroboros-consensus/.../Storage/ChainDB/Impl/Follower.hs`, read by
`MiniProtocol/ChainSync/Server.hs`):

- `ChainDb` holds a monotone `tipVersion`, bumped under its instance monitor with a `notifyAll()` in
  `addBlock` (every forward append, incl. `switchToFork` re-appends). New `tipVersion()` +
  `awaitTipChange(lastSeenVersion, timeout)` block until the chain grows / db closes / timeout.
- `ChainReader.awaitNextHeader(cursor, timeout)` is the new contract (default = polling fallback for
  in-memory/N2C readers); `ChainDbChainReader` overrides it event-driven (read the version *before*
  the `nextHeader` check to close the missed-wakeup race); `LoggingChainReader` forwards it (so the
  decorator doesn't silently fall back to polling).
- `ChainSyncServer` now blocks on `awaitNextHeader` with a 1 s **liveness re-check** timeout — that
  only bounds how soon a between-blocks peer-disconnect is noticed; it adds **no** latency to the
  announce (the `notifyAll` wakes all parked peers at once). Roll-forward latency: ~50 ms → ~0.

Tests: `ChainDbTest` (version bump / event wake / idle timeout / close releases waiter),
`LoggingChainReaderTest` (forwards the event-driven await), `ChainSyncServerTest` (unchanged
awaitReply→rollForward, now via the await contract).

## "Push on a standing pull" — the exact protocol gate, and why a restart blinds diffusion

The roll-forward is a push the producer can only make **onto a *standing* pull** — never an
unsolicited send. Pinned in the reference (`ouroboros-network` + `ouroboros-consensus`, 2026-06-30):

- **The protocol is consumer-initiated.** `Protocol/ChainSync/Type.hs:104-105` — *"the consumer
  always initiates things and the producer replies."* Enforced by the agency types:
  `StateAgency StIdle = ClientAgency`, `StateAgency (StNext _) = ServerAgency` (`:177-178`). The
  producer (server) sits in `StIdle` with **no agency** and physically cannot transmit a header until
  the consumer sends `MsgRequestNext` and hands it the turn (`:112-113`).
- **The send lives only inside `handleRequestNext`.** `MiniProtocol/ChainSync/Server.hs` — idle wires
  `recvMsgRequestNext = handleRequestNext` (`:113`); the `SendMsgRollForward` is in `sendNext`
  (`:151`), reached only from there. No `RequestNext` outstanding ⇒ no roll-forward.
- **Blocking = park on the chain TVar.** At the head, the server replies `MsgAwaitReply`
  (`Type.hs:119-120`) and calls `ChainDB.followerInstructionBlocking` (`Server.hs:138`), which STM-
  `retry`s on the ChainDB chain (`Storage/ChainDB/Impl/Follower.hs:153-157,430-436`; `Util/STM.hs:76-81`).
  A forge/adopt bumps the TVar → the parked transaction re-runs → `successorBlock` yields the new
  header → the server pushes `MsgRollForward` to the **already-waiting** consumer. (bean mirrors this
  with `ChainDb.tipVersion`/`awaitTipChange` — see *How bean announces* above.)
- **No gossip; forging is just a local write — and we serve EVERY adopted tip, not our forges.**
  `NodeKernel.hs:724,751` — `forgeBlock` then `ChainDB.addBlockAsync`; **no network send**. A forged
  block is not special on the serve path — it merely enters the local ChainDB, from which the
  per-connection Follower serves the whole **selected chain** (`successorBlock` walks it forward,
  every block, ours or a peer's). Delivery is exclusively those per-inbound-connection ChainSync/
  BlockFetch Followers (`Network/NodeToNode.hs:739-764,798-813`). **Zero connected followers ⇒ zero
  diffusion** — the block sits in the local ChainDB until a peer dials, `MsgFindIntersect`s,
  `MsgRequestNext`s, and pulls it. bean's serve path is identical: `ChainSyncServer` over a
  `ChainReader` whose `nextHeader(cursor)` walks the adopted chain forward (forges are tracked, not
  served-specially — the `DiffusionTracker` forge-only scope is a *metric lens*, not a serving limit).

**Consequence — a producer restart blinds diffusion for ~10-20 min.** After a redeploy our downstream
followers (incl. the fly relay) must re-establish a ChainSync session and re-park at our tip before we
have anyone to roll a forged header forward to. While none are parked, `DiffusionTracker` samples
`ready_consumers = 0` at the forge instant (#48) and forges diffuse poorly. Live evidence (preview,
post-`be2ab68e9` restart 2026-06-30): block **4427762** logged `announce_ms = 2805` (the first follower
re-parked 2.8 s after the forge, and we pushed to it then) and **4427790** logged a blank announce +
`n_pulls = 0` (none parked inside the 30 s settle window). Both blocks are fine and on our chain — they
diffuse to every follower that (re)connects; the metric just records that nobody was parked *at the
forge instant*. This is the pull model meeting a cold start, **not** a forge/announce defect. (The
relay's separate `relayTipSlot = -1` is the *origin-intersect* refusal that #33 fixes plus the same
reconnect window — about *where a consumer can start*, not *what we roll forward*.) Operational lesson:
a producer redeploy costs a diffusion dead-zone — an argument for off-box / rolling restarts.

**Paper vs implementation.** The Ouroboros **Praos** security proof models the network as an abstract
**"Delayed Diffuse"** functionality — a diffused message reaches all honest parties within an
adversarial-but-bounded delay Δ (a broadcast abstraction). cardano-node realizes that Δ-bounded
diffuse with the strictly **pull-based** ChainSync/BlockFetch above, chosen for the trustless setting:
a node never accepts unsolicited pushed data, bounding its own inbound exposure (responders run under
`runPeerWithLimits`, `NodeToNode.hs:756-762`). So "isn't the announce a push?" is *yes* at the paper's
abstraction, **push-on-a-standing-pull** on the wire. Sources: [Ouroboros Praos](https://link.springer.com/chapter/10.1007/978-3-319-78375-8_3),
[Ouroboros Network Specification](https://ouroboros-network.cardano.intersectmbo.org/pdfs/network-spec/network-spec.pdf).

## "More peers / 10 pools" — does it help diffusion?

Largely **no**, and the mechanics above say why:

- **Outbound fan-out (us dialing more relays): no.** A remote pulls only if *it* promoted us to hot
  (stake/topology-driven). We already advertise duplex to ~18 relays and have logged **0 outbound
  pulls ever**. More of the same adds peers that also won't pull.
- **Running 10 pools ≠ 10× connections.** It is one node, one chain, one relay address, one governor
  peer set, forging for 10 keys. Pool *count* doesn't multiply connections.
- **What does move the needle: inbound breadth.** Every `📤` we've logged is `inbound:` — peers that
  dial *us*. Total inbound demand is ∝ stake (who selects our pools), so it's stake-gated. Registering
  **distinct** relays (one per pool, on *independent reachable hosts* — not aliases to one tunneled
  box) can raise the inbound connection count (a peer that selects several of our pools opens several
  connections), but it does not raise total stake-weighted selection. Quality (a couple of always-hot,
  low-latency, well-peered relays) beats quantity.

## Public-relay reachability self-check

The inbound funnel is `x.zw3rkpool.com:3001` → `65.108.201.157` (x86_64-linux-1.zw3rk.com), forwarded
to darwin-2's `--listen 3001`. Ad-hoc self-check (from a host *other* than darwin-2): DNS resolves,
TCP 3001 is open, and bean logs fresh `🤝 inbound … handshake OK` lines — so the path is up
end-to-end. The observed pull "dead zones" tracked bean's own restart/catch-up windows (it wasn't
serving its tip), **not** a dropped tunnel.

### Built-in relay self-health check

`RelayHealthCheck` (`node-app/.../relay/`) makes this a first-class, in-node check **for the pools
the node forges for**: for each forged pool it reads the relays that pool currently advertises
on-chain (`LedgerStateTracker.relaysOf` → the live `LedgerState.poolRelays`, updated from followed
pool-registration certs — the *freshest* source, not the snapshot), and probes each: TCP connect →
N2N handshake (reachable? on our magic?) → one ChainSync `findIntersect` on our tip. A relay that
returns `IntersectFound` at our tip **carries our chain** — and because the node dials its *own*
registered address, that round-trips out over the public relay and back to our `RelayServer`, so a
found intersect is an end-to-end proof the public inbound path terminates at *this* node. `FullNodeMain`
runs it on a virtual thread ~1 min after start, then every ~10 min (producer mode only), logging one
`🩺 [relay] <pool> <host:port> ✓ reaches us / ⚠ no-our-tip / ✗ UNREACHABLE` line per relay. Remaining
limitation: inbound peers still all appear as `127.0.0.1` through the forward, so we still can't count
distinct *external* inbound peers — only confirm our own reachability.
