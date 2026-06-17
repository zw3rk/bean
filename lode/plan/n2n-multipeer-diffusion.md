---
type: Plan
title: "N2N multi-peer + block/mempool diffusion — scope, design, plan"
---

# N2N multi-peer + block/mempool diffusion — scope, design, plan

Status: **implemented** (Stages 0/1 + Stage 3 inbound shipped; architecture recorded in
[../decisions/0017-unified-n2n-diffusion-layer.md](../decisions/0017-unified-n2n-diffusion-layer.md)).
Owner: producer/consensus stream. Relates to G6 (chain selection + multi-peer) in
[block-producer-readiness.md](block-producer-readiness.md).

**Done:**
- **Stage 0** ✓ — `NodeFollower` runs the duplex bundle on its outbound connection
  (`N2nDuplex`); forged blocks diffuse to the upstream relay behind NAT.
- **Stage 1** ✓ — extracted the bundle into `N2nDuplex`; `MultiPeerFollower.tcpFactory`
  starts it on every peer connection (multi-peer follow **with** diffusion), sharing one
  `ChainDb` + `Mempool`. Praos fork choice (`MultiPeerSelection`) was already in place.
  Tests: `N2nDuplexTest`, `N2nRespondersTest` (loopback `Mux` — a peer syncs our chain +
  fetches our tip block).
- **Stage 2** ≈ — peer governor is the *flat* stake-weighted ledger-peer set
  (`GovernorPeerProvider`) + dynamic churn + reconnect/ban/bounds in `MultiPeerFollower`.
  The ouroboros-network hot/warm/cold **tiering** is a deliberate simplification (ADR-0017).
- **Stage 3 inbound** ✓ — `FullNodeMain --listen <port>` runs `RelayServer` so the network
  can dial us (paired with the `x.zw3rkpool.com:3001` forward) and sync our chain.

**Deferred as optional (ADR-0017):** following inbound peers (vs only serving them); the
PeerSharing mini-protocol (ledger peers already cover discovery).

**Deploy/validate (operational, pending):** redeploy the diffusing build to darwin-2 with
`--ledger-peers` (multi-peer diffusion) + `--listen 3001`, gated on the σ-fix forge
validation and the inbound tunnel coming up. KPI: the share of forged blocks that land on
the canonical chain (Koios).

---

## 1. The gap (why this matters)

bean's production node (`FullNodeMain` → `NodeFollower`) makes **one outbound
connection** to a single upstream relay and on it runs only the **initiator** roles:
`ChainSyncClient` (follow), `BlockFetchClient` (fetch), `KeepAliveClient`, and a
`TxSubmission2Client` **provider** (push our mempool). It runs **no responders** on that
connection. Consequences, both confirmed live:

- **Forged blocks do not diffuse.** A block bean forges is added to its `ChainDb` but is
  never *served* to any peer (no `ChainSyncServer`/`BlockFetchServer` on the connection,
  no inbound listener). On 2026-06-16 BEAN1 forged a valid block at slot 114954827; the
  canonical chain's block 4387560 was a *different* pool's, and Koios never saw bean's
  hash. It was first diagnosed as a "lost height battle" — it was worse: **the block never
  reached the network at all.**
- **Single point of diffusion + fork choice.** One peer ⇒ one chain source, one tx sink.
  No redundancy on relay drop; no cross-peer Praos fork choice.

The **mempool** *does* diffuse (the `TxSubmission2` provider on the one connection — M4.5
proved a submitted tx reaches the chain), so the gap is specifically **block diffusion**
and **multi-peer**.

A proper producer must **serve its selected chain to peers** (so forged blocks propagate)
and do so over **several peers** (reach + redundancy + robust fork choice).

---

## 2. Current state — the pieces already exist (just unwired)

| Piece | Where | Role |
|---|---|---|
| Duplex `Mux` | `network-mux` | `channel()` = initiator (M=0), `responderChannel()` = responder (M=1); both multiplex on one bearer. ✓ duplex-ready |
| `ChainSyncClient`/`Server` | `network-protocols/chainsync` | follow a peer / serve our chain |
| `BlockFetchClient`/`Server` | `network-protocols/blockfetch` | fetch bodies / serve bodies |
| `TxSubmission2Client`(provider)/`Server`(consumer) | `network-protocols/txsubmission2` | push our mempool / pull peer's txs |
| `KeepAliveClient`/`Server` | `network-protocols/keepalive` | liveness both ways |
| `Handshake` client + server | `network-protocols/handshake` | version negotiation (initiator dials, responder accepts) |
| `ChainDbChainReader` | `node-app/relay` | serve the `ChainDb` selected chain to the responders |
| `MempoolTxProvider` / `MempoolTxConsumer` | `node-app/relay` | mempool ⇄ TxSubmission2 |
| `NodeFollower` | `node-app` | **outbound, initiator-only** + tx-provider (single peer) |
| `MultiPeerFollower` | `node-app` | **outbound, initiator-only**, multi-peer + Praos fork choice (`ChainSelection`/`MultiPeerSelection`); **no diffusion at all** (not even tx) |
| `RelayServer` | `node-app/relay` | **inbound listener**, responder-only (serves chain + consumes tx); used only by `ForgeServeMain` (devnet) |
| `GovernorPeerProvider` | `node-app` | ledger-peer source (stake-weighted, DNS-resolved relays) |

**The fragmentation:** initiator roles (follow + tx-push) live in the followers; responder
roles (serve chain + tx-consume) live in `RelayServer`; and **no single connection runs
both**. The duplex is the missing composition.

---

## 3. Reference (ouroboros-network diffusion) — what "proper" means

A Cardano node's diffusion layer is, per peer, **one duplex connection** running the full
N2N mini-protocol bundle in **both directions** simultaneously:

- our **initiators** vs the peer's responders: ChainSync, BlockFetch, TxSubmission2,
  KeepAlive (and PeerSharing);
- the peer's initiators vs **our responders**: the same set.

A single `Handshake` (initiator on the dialer, responder on the accepter) negotiates the
version for the **whole** connection; both directions then run on that mux — there is **no
second handshake per direction**. Above the connections sit:

- **Connection Manager** — one connection per peer (dedup outbound vs inbound to the same
  peer), lifecycle, reuse for both directions.
- **P2P Governor (peer selection)** — cold→warm→hot promotion/demotion against target
  counts, churn; peer sources = local roots (config) + **ledger peers** (stake-weighted) +
  **peer sharing**.
- **Inbound governor** — peers that dial us (for a publicly reachable relay).
- **Block-fetch decision logic** — which peer to fetch each block from (best chain, no
  duplicate in-flight, bounded concurrency).

bean already has analogues of several of these (`MultiPeerSelection` ≈ fork choice +
selection, `GovernorPeerProvider` ≈ ledger peers, the mux ≈ per-connection). The duplex
composition and the connection manager are the missing spine.

---

## 4. Target design — one diffusion layer, a duplex `Peer`

Converge the three paths (`NodeFollower`, `MultiPeerFollower`, `RelayServer`) onto **one**
diffusion layer built from a single per-connection abstraction.

```
                ┌──────────────────────  DiffusionLayer  ──────────────────────┐
                │  selected chain  ←  ChainSelection (Praos fork choice)        │
                │      ▲  ChainDb (write: fork choice; read: responders + forge)│
   peer set ←── │  PeerGovernor                       shared Mempool            │
 (roots+ledger) │      │                                   ▲                    │
                │      ▼                                    │                    │
                │   Peer A      Peer B      Peer C  …  (N duplex connections)    │
                └──────────────────────────────────────────────────────────────┘
        Producer forges on ChainDb tip → responders announce it to every Peer.
```

### 4.1 The `Peer` (duplex connection) — the keystone

One TCP connection ⇒ one `Mux` ⇒ run the **full bundle** on virtual threads:

- **Initiator side** (`mux.channel(id)`): `ChainSyncClient` (feed this peer's candidate
  fragment to fork choice), `BlockFetchClient` (fetch selected blocks), `KeepAliveClient`,
  `TxSubmission2Client`+`MempoolTxProvider` (push our mempool).
- **Responder side** (`mux.responderChannel(id)`): `ChainSyncServer`+`ChainDbChainReader`
  (serve our selected chain — *this is what diffuses forged blocks*), `BlockFetchServer`
  (serve bodies), `KeepAliveServer`, `TxSubmission2Server`+`MempoolTxConsumer` (pull this
  peer's txs into the shared mempool).

Direction-agnostic: an **outbound** `Peer` dials + `HandshakeClient`; an **inbound** `Peer`
(from `RelayServer`'s accept loop) `HandshakeServer.respond`s. After the handshake, both
run the identical bundle. This is the single composition that `NodeFollower` (initiators
only) and `RelayServer` (responders only) each implement *half* of today.

### 4.2 Shared state (already exists, now shared across peers)

- **`ChainDb`** — the one selected chain. Written by fork choice (the best of the peers'
  candidate fragments) and by the **forge** (our own blocks); read by **every** peer's
  responders (so a forged block is announced to all) and by the producer (forge on tip).
- **`Mempool`** — one mempool; every peer's provider pushes from it, every peer's consumer
  admits into it (dedup via `hasTx`). N2C submissions feed the same mempool.

### 4.3 Fork choice + block-fetch across peers

Reuse `ChainSelection`/`MultiPeerSelection` (already on master, G6 partial): each peer's
ChainSyncClient maintains a `CandidateFragment`; the selector picks the best (longest
`BlockNo`, then the VRF/opcert tiebreak), drives `ChainDb` to it (with bounded rollback),
and a **block-fetch decision** assigns each missing block to one peer (prefer the announcer,
avoid duplicate in-flight, bound concurrency). The selected tip is what the responders
serve and the producer forges on — closing the loop with G7 + the `HeaderMonitor`/`G3`.

---

## 5. Hard problems + decisions

1. **Will the upstream actually sync *from* us?** Diffusion only works if peers run *their*
   ChainSync against *our* responders. A public relay may not promote an unknown inbound
   peer to "hot." Mitigations, in order: (a) connect to **many** peers — some will; (b)
   advertise the pool's **registered relay address** on-chain so nodes dial us (inbound);
   (c) prefer well-known/IOG relays + the pool's own relays. **Decision:** treat reach as
   probabilistic; maximize it with multi-peer + a registered, reachable relay. Measure it
   (do forged blocks land on the canonical chain?).
2. **NAT.** The outbound duplex needs no inbound reachability — the peer syncs us over the
   *same* TCP connection we dialed. So **Stage 0 works behind NAT** (darwin-2). Inbound
   (`RelayServer`) needs a public address/port-forward — deferred, optional.
3. **One handshake, both directions.** Confirmed by `Mux` semantics + the protocol: do
   **not** add a second handshake on the responder side of an outbound connection.
4. **Connection dedup / churn / DoS.** One connection per peer; backoff + reconnect;
   bounded peer count; reuse `RelayServer`'s slow-loris/handshake-timeout guards; bound
   in-flight BlockFetch + TxSubmission per peer.
5. **Resource cost.** N peers × (≈8 virtual threads) — virtual threads make this cheap, but
   bound N and the per-peer buffers.
6. **Fork-choice ↔ diffusion ↔ forge consistency.** The selected `ChainDb` tip is the
   single source of truth for *all three* (serve, follow, forge). A reorg must roll the
   responders' readers too (the `ChainReader` already tracks `ChainDb`).

---

## 6. Staged plan (smallest-useful-first; each stage independently shippable)

**Stage 0 — duplex the single outbound connection (the keystone; fixes diffusion now).**
In `NodeFollower`, after the handshake, also start the **responder** bundle on the same
mux: `ChainSyncServer` + `BlockFetchServer` over `new ChainDbChainReader(chainDb)`,
`KeepAliveServer`, and `TxSubmission2Server` + `MempoolTxConsumer(mempool)`. ~30–50 lines;
all parts already exist (the mux, the servers, the reader, the consumer). Result: bean's
forged block is announced to its upstream relay over the existing connection — block
diffusion behind NAT, single-peer. *This alone makes BEAN-pool forges diffusible.*

**Stage 1 — unify into a duplex `Peer` + multi-peer.** Extract the Stage-0 bundle into a
`Peer` class (initiator + responder, direction-agnostic). Run **N** outbound `Peer`s
sharing one `ChainDb` + `Mempool`; wire `ChainSelection` across their candidate fragments
(fold `MultiPeerFollower`'s fork choice in) and add the block-fetch decision. Retire the
NodeFollower/MultiPeerFollower split. Result: multi-peer follow **with** full diffusion.

**Stage 2 — peer governor + resilience.** Peer sources (local roots + `GovernorPeerProvider`
ledger peers), target hot-peer count, promotion/demotion + churn, per-peer reconnect/backoff,
connection dedup, in-flight bounds. Result: a self-maintaining peer set.

**Stage 3 (optional) — inbound + peer sharing.** Fold `RelayServer`'s accept loop into the
diffusion layer as inbound `Peer`s (also *follow* them, not just serve), behind a
`--listen` flag for a publicly reachable relay; add the PeerSharing mini-protocol. Result:
a full relay.

---

## 7. Tests + gates (rule 0/4/8 — write first)

- **Stage 0:** (+) a `Mux` loopback duplex test — an initiator client syncs the chain a
  responder serves while the responder also consumes the initiator's txs; (+) a **two-node
  live gate** (the M3.5 inverse): bean dials a stock `cardano-node`, forges, and the stock
  node **adopts bean's block over the outbound duplex** — the definitive diffusion proof;
  (−) malformed/duplicate fetch requests, peer-at-our-tip await, reorg rolls the reader.
- **Stage 1:** (+) 3-node fork-choice + diffusion (bean + 2 peers; a block injected at one
  peer reaches the other through bean); (−) conflicting candidate chains, a peer feeding a
  worse/invalid chain, duplicate block-fetch suppression.
- **Stage 2:** reconnect/backoff on drop (the Preprod no-reconnect stall is the regression);
  churn keeps the target hot count; dedup.
- **Stage 3:** inbound accept + bidirectional sync; peer-sharing.
- **Cross-cutting metric:** the share of bean's forged blocks that land on the canonical
  chain (Koios) — the real diffusion KPI, tracked across stages.

---

## 8. Risks + open questions

- Reach is **not guaranteed by code alone** (§5.1) — it depends on peers syncing from us; a
  registered, reachable relay + many peers is the operational complement.
- `ChainSyncServer`/`BlockFetchServer` must support **tip-following** (block-await + push on
  new tip) for live diffusion — verify against the live gate (devnet M3.5 exercised it
  inbound; the outbound duplex is the new surface).
- Block-fetch decision policy starts simple (fetch from the announcer); a smarter policy
  (latency/in-flight aware) is a later refinement.
- Warrants an **ADR** to record the unified-diffusion-layer architecture decision once
  Stage 0/1 shape is confirmed.

---

## 9. Live results (Preview, 2026-06-17/18) — the whole pipeline works; reach is the ceiling

A multi-session live push took a producing BEAN pool from "forged blocks never reach the
network" to "forged blocks reach real peers but lose the propagation race." Every layer of
the diffusion pipeline now works; what remains is **not code** — it is stake/reach.

**Fixes landed (each its own commit + tests):**
- **Producer η under multi-peer.** `--producer` + `--ledger-peers` silently forged nothing:
  the producer's live η came from the shared `HeaderMonitor`, which `followMultiPeer` never
  fed → η null at the live epoch → every slot skipped (BEAN6's predicted slot 115024658 was
  missed at lag 0). Fix: the multi-peer follow publishes the **selected chain's** η (the
  winning rollback-correct `PeerHeaderValidator`'s) to a `LiveEpochNonce` the producer reads
  in place of the monitor. Self-maintained η is NOT a substitute (folds only our own blocks →
  forks on a multi-producer chain). Validated live: BEAN8 then forged its exact predicted slot.
- **Block-diffusion logging** (`LoggingChainReader`, wrapped per connection on inbound
  `RelayServer` + outbound `N2nDuplex`). BlockFetch is pull-based, so a peer calling
  `block()` is the concrete diffusion signal — without it we were blind. It immediately
  revealed the next two problems.
- **Inbound handshake handling.** The `x.zw3rkpool.com:3001 → darwin-2` reverse-SSH tunnel
  IS live and delivering inbound peers, but a port-probe's first SDU decodes to an unassigned
  mini-protocol (e.g. `0x2F31` = `"/1"` of an HTTP line) → `MuxException` that propagated
  **uncaught**, drowning real signal. The handshake itself was fine (a real peer completed it
  at v14). Fix: catch it; quiet *known* junk (first SDU unassigned, `sdus==0`) at the mux.
- **Loopback-aware per-IP cap.** The tunnel terminates every peer on `127.0.0.1`, so the
  per-IP eclipse cap (32) throttled our whole inbound surface. Loopback is now bounded only by
  the global cap; external IPs keep the eclipse guard. Inbound handshakes then climbed
  1 → 14 → 26 → 40 → 56+.
- **Self-loop.** The governor stake-weighted-samples ledger-pool relays, **including our own
  pools** (all registered `x.zw3rkpool.com:3001` → the tunnel's public IP → back to us). So
  bean dialed itself. Fix: exclude our own pool ids (Blake2b-224 of each producer cold key)
  from the ledger sample. After this, inbound handshakes are all *genuine external* peers.

**Proven:** real external peers DO pull our forged blocks (`📤 [diffuse] … is pulling our
chain`). First time `block-pulls > 0`.

**The ceiling — every forge still orphans on reach:**

| forge | our slot | canonical winner | forged-block pulls |
|---|---|---|---|
| BEAN8 4391167 | …677 | competitor +1 slot | 3 |
| BEAN2 4391467 | …445 | competitor +8 | 0 |
| BEAN10 4391787 | …375 | competitor +30 | 3 |

BEAN10's block existed **30 slots before** the competitor's at the same height and still lost
— proof it barely propagated. Two compounding causes: (1) at ~1M ADA/pool, stake-weighted
sampling means few of the network's nodes ever ChainSync from us; (2) the diffusion window is
short — once our *own* multi-peer fork choice sees the (wider-propagated) competitor block it
reorgs away from our forged tip, so `RelayServer` stops serving it.

**Remaining levers (operational, not code):**
1. **Consolidate stake** onto 1–2 pools — the decisive lever (more sampling + chain-selection
   preference).
2. **Breadth** — a few well-connected relays peering with us directly (deterministic
   downstreams that always relay our blocks).
