---
type: Research
title: "Light fan-out relay for a NAT'd producer — design spec"
---

# Light fan-out relay for a NAT'd producer — design spec

> **What this is.** A design spec (not code) for a **light, datacenter-resident fan-out
> relay** that sits where `x.zw3rkpool.com` (65.108.201.157) sits today and gives the
> cardano-bean block producer on the NAT'd `darwin-2` host real block diffusion — *without*
> being a full node. bean is already "producer + relay in one"; the box at `x` is its
> **datacenter amplifier**, solving the NAT + single-tunnel + constrained-uplink problem,
> **not** a replacement for bean's own relay function.
>
> **Bottom line up front.** The relay can be *very* light — no ledger, no validation, no
> chain selection, no full history, no block production — but it **cannot be a pure byte
> forwarder**. To fan out (upload each block to `x` once, serve N peers from `x`'s uplink)
> it **must terminate ChainSync + BlockFetch** and serve them from a small buffered window.
> That window need only cover the rollback horizon (`k` headers) plus a recent-body cache —
> tens of MB, not the GBs of a full node. The lowest-effort realization is a
> **`bean --relay-mode`** flag that reuses bean's existing duplex N2N stack
> (`RelayServer` + `N2nResponders` + the `ChainReader` seam) behind a new bounded
> window/cache reader; estimated **~1–2 weeks**.

> **Status — IMPLEMENTED (#58).** Option (a) is built and tested: `WindowedChainReader`
> (header ring + body LRU + on-demand refetch hook), `RelayFollower` (single-upstream
> pipelined follow, no fork choice/ledger/validation), `RelayTxForwarder` (inbound-tx
> conduit), composed by `RelayService` / `RelayMain` — all in `node-app/.../node/relay/`.
> Run with `bean --relay-mode` / `make relay RELAY_UPSTREAM=…`. Tests prove a downstream
> peer chain-syncs + block-fetches **from the relay** (fan-out) byte-exact and an inbound tx
> reaches the upstream; the relay loads **no native crypto** (it validates nothing). Deploy +
> cutover: the [light-relay-deploy runbook](../../runbooks/light-relay-deploy.md) (the live
> cutover at x is owner-gated).

---

## 1. Problem statement — why the pure forwarder fails

### 1.1 Topology today (facts)

- The bean **block producer** runs on `darwin-2`, **behind NAT** (cannot accept inbound
  connections; constrained / residential-class uplink).
- To be publicly reachable it runs an outbound **reverse SSH forward**:
  `ssh -N -R 0.0.0.0:3001:127.0.0.1:3001 beanrelay@x86_64-linux-1.zw3rk.com` (and `:3002`
  for preprod).
- `x86_64-linux-1.zw3rk.com` (= `x.zw3rkpool.com`, `65.108.201.157`, a Hetzner-class
  datacenter host) is a **pure TCP forwarder — it runs no cardano-node**. It listens
  publicly on `:3001` and tunnels every public dial into bean masked as `127.0.0.1`.
  ~23 public peers connect this way.

### 1.2 The four failures of the forwarder, and why each one is real

A reverse-SSH/TCP forwarder is an **L4 byte pipe**: every public peer's TCP stream is
spliced byte-for-byte to bean's loopback. It moves bytes; it understands nothing. The
consequences:

| # | Failure | Mechanism |
|---|---------|-----------|
| **(a)** | **No fan-out** | Each of the ~23 peers runs its *own* BlockFetch against bean. bean therefore uploads each block body **~23×**, every copy crossing the **one** SSH tunnel up bean's constrained uplink. The forwarder amplifies nothing — it is a 1:1 splice per connection. |
| **(b)** | **Single-channel head-of-line blocking** | All ~23 forwarded connections ride **one** SSH session over **one** TCP connection. SSH multiplexes logical channels over a single ordered byte stream, so one slow/lossy channel (or TCP loss + retransmit) stalls bytes for *all* peers behind it — classic HOL blocking. The producer's announce of a fresh block queues behind unrelated traffic. |
| **(c)** | **Tunnel RTT on every exchange** | Every header announce (`MsgRollForward`) and every body fetch (`MsgBlock`) makes the full `peer → x → SSH tunnel → darwin-2` round trip. The tunnel hop's RTT is added to every diffusion-critical message. |
| **(d)** | **Observability-blind** | Because every peer is spliced to loopback, **every inbound peer appears to bean as `127.0.0.1`** (project memory: *Producer relay topology*). bean cannot identify, count, or rank external peers by source IP; `RelayHealthCheck` can confirm reachability but not distinguish distinct externals. |

### 1.3 Why this costs blocks (the measured impact)

- bean's Preview producer lands **~58%** of forged blocks; **~80% of orphans are
  diffusion-race** — propagation-bound, **not** VRF luck
  ([forge-adopt-latency.md](../performance/forge-adopt-latency.md) §5–6; project memory
  *adoption-latency soak MEASURED*).
- Post-Vasil Praos resolves equal-length forks with **raw-header leader-VRF** under a
  **`RestrictedVRFTiebreaker` of Δ = 5 slots**
  ([chain-order-tiebreak.md](../consensus/chain-order-tiebreak.md)): inside Δ the smaller
  VRF wins (a fair "slot/height battle, luck loss"); **beyond Δ the VRF tiebreak is
  disabled and first-seen wins** — a pure **propagation race**. A small pool gets *no*
  tiebreak help past 5 slots, so a propagation loss past Δ is **irrecoverable**.
- The diffusion deadline is tight: a forged block should reach the next block producer in
  **~1 s**; the network target is **95% of blocks within 3 s (soft) / within 5 s (hard,
  for Praos security)** — the reference being cardano-node's
  `blockfetchclient_blockdelay_cdf` metric (1s/3s/5s CDF; cardano-node PR #2476).
- N2N diffusion is **pull-based**: a peer fetches our block **iff our header chain is still
  *preferred* (longer, or equal-length winning the tiebreak) at *its* fetch-decision time**
  ([block-diffusion-and-pull-trigger.md](../ouroboros-network/block-diffusion-and-pull-trigger.md)).
  Every millisecond of announce/upload latency widens the window in which a competitor's
  block advances the peer's chain to ≥ ours and our block is declined → orphaned.

So the bottleneck is **bandwidth + latency on the upload path**, and the forwarder makes
both worse: it serializes ~23× the bytes through one tunnel and adds the tunnel RTT to
every message. **Fan-out is the only thing that fixes this class of loss.**

### 1.4 The user's question, answered up front

> *Could the box at `x` be a "light relay" that "doesn't serve the chain, or serves chains
> only via pass-through" — as light as possible while still helping?*

A relay that **serves the chain only via pass-through (a pure L4 proxy)** is exactly the
forwarder we have, and **cannot fan out** (§2). To amplify, `x` must **terminate** the
chain-diffusion mini-protocols and serve them from a buffer. The good news: the buffer can
be tiny (§2.2), and bean already contains the machinery to serve it (§3, §8).

---

## 2. The fan-out requirement — a proof, and the minimum viable state

### 2.1 Why pass-through-without-serving cannot amplify

Fan-out means: bean uploads each block **once** to `x`; `x` then serves that block to all N
public peers from its **datacenter uplink**. For `x` to "serve a block to a peer," it must
speak the protocol the peer is asking in. The two diffusion mini-protocols are **stateful,
per-consumer pull streams**, not a broadcast feed:

- **ChainSync (N2N id 2)** is a *cursor stream*. Each consumer first negotiates an
  intersection with **`MsgFindIntersect`** over a list of points *it* offers; the server
  positions a **per-consumer cursor** at the agreed point, replies `MsgIntersectFound`,
  then streams `MsgRollForward(header)` / `MsgRollBackward(point)` **forward from that
  consumer's cursor**, blocking on `MsgAwaitReply` at the tip. Two consumers that connected
  at different times sit at **different cursor positions** and request `MsgRequestNext` at
  **different rates**.
- **BlockFetch (N2N id 3)** is a *per-consumer range request*. A consumer sends
  `MsgRequestRange(from, to)` for a span *it* chose (driven by *its* fork-choice decision);
  the server streams `MsgBlock` for exactly that range (the range is **inclusive**, bodies
  `#6.24(bstr .cbor block)`-wrapped). Different consumers request different ranges at
  different times.

In bean's own code this per-consumer state is concrete and already correct: the ChainSync
responder holds its cursor as **per-connection instance fields** —
`Point cursor = Point.ORIGIN; boolean rollbackPending;`
(`network-protocols/.../chainsync/ChainSyncResponder.java:67-68`) — set on `FindIntersect`,
then advanced by streaming `RollBackward`-then-`RollForward` via `reader.findIntersect()` /
`reader.nextHeader(cursor)` / `reader.awaitNextHeader(...)`. The BlockFetch responder reads a
range with `reader.block(range.from())` then walks forward `reader.nextHeader(cursor)` /
`reader.block(cursor)` (`BlockFetchServer.java:81-103`). Both read **only** through the
`ChainReader` seam — so N consumers at N cursors are served independently from one shared
window.

Because every consumer has its **own cursor, its own range requests, and its own rate**, a
single upstream byte stream **cannot be blindly multicast** to all of them — there is no
one stream that is simultaneously correct for a consumer at the tip, a consumer 50 blocks
back, and a consumer re-intersecting after a rollback. To answer each consumer's *next*
request, the relay must be able to **look up "the header after cursor X"** and **"the body
at point Y"** for arbitrary recent X, Y. That requires **holding the recent chain in a
buffer and serving each consumer out of it** — i.e. *terminating* the protocol.

A pure L4 proxy holds **no** such buffer: it can only splice one consumer's byte stream to
one upstream byte stream. N consumers ⇒ N upstream streams ⇒ **N× upload**, which is the
forwarder. **∴ a relay that does not serve the chain cannot fan out.** ∎

> Pressure-test — *"a tip-only relay that buffers just the last few blocks and serves only
> caught-up peers."* This is genuinely lighter and **is** a valid fan-out relay, because it
> still **terminates** ChainSync/BlockFetch — it just bounds the window aggressively (§2.2,
> §6). It fans out the **announce + recent bodies** (the diffusion-critical path) to peers
> at/near the tip. Its only loss of generality: a peer that falls behind the window, or a
> rollback deeper than the window, must be handled by re-intersect / on-demand upstream
> fetch / drop (§6). So the lightest *useful* relay is "terminate the protocols over a
> small window," **not** "don't serve the chain." The window floor is set next.

### 2.2 The minimum viable state

The relay holds exactly two bounded structures, both derived solely from its single
upstream (bean):

1. **A recent-header window** — a contiguous suffix of the chain's **headers** (with their
   points), long enough to (a) answer `MsgFindIntersect` for any consumer that is within
   the rollback horizon, and (b) re-serve a `MsgRollBackward` for any rollback the upstream
   can legitimately perform. **The floor is the security parameter `k`** — the maximum
   rollback depth — so a consumer that intersects anywhere a real upstream might roll back
   to is served from memory.
   - `k = 2160` blocks on **preprod / mainnet**; `k = 432` on **Preview**
     (`GenesisVrfReplay.java:73`). Headers are small (a Conway header is on the order of ~1
     KB), so even `k = 2160` headers is a few MB.
   - Recommended window: **`k` + a margin** (e.g. `k + a few hundred`) so a peer that
     briefly lagged still finds an intersection without a forced re-sync.

2. **A recent-body LRU cache** — block **bodies** keyed by point, for `MsgRequestRange`.
   Diffusion fetches cluster at the tip, so a modest cache (e.g. the **last few hundred to
   ~k blocks** of bodies, an LRU eviction) serves essentially all diffusion traffic from
   `x`'s memory. A body-cache **miss** (a consumer fetching an unusually old range) is
   handled by an **on-demand upstream fetch** from bean (§6), so the cache size trades
   memory against upstream-fetch frequency — it is *not* a correctness bound.

> **bean already has a bounded recent-block window decoupled from the ledger.** `ChainDb`
> (`storage/.../ChainDb.java`) is *not* backed by the ledger or a UTxO: it holds its recent
> chain as an in-memory `ArrayDeque<StoredBlock> recent` (+ `recentByHash` / `recentByNumber`
> indices), **capped at `k`** — the oldest block settles into the on-disk `ImmutableDb` once
> it goes deeper than `k`. A `StoredBlock` is `(blockNo, slotNo, hash, header, body)` — header
> **and** body, byte-verbatim. So the relay's "window" is structurally what `ChainDb.recent`
> already is; the relay variant simply (a) drops the on-disk settle (keep an LRU instead), and
> (b) relaxes ingest (no fork-choice/validation gate — §8). This is why the new code is small.

**Sizing rationale.** Bodies dominate bytes. With Conway `maxBlockBodySize ≈ 90 KB` and a
~k-deep body cache, the resident body cache is on the order of `k × ~tens-of-KB` — for
Preview (`k = 432`) **single-digit MB to low-tens-of-MB**; for mainnet (`k = 2160`) **low
hundreds of MB** if one caches the full `k`, but diffusion only needs the *recent* tail, so
a few-hundred-block cache (**~tens of MB**) suffices and misses fall back to bean. Compare a
full-node relay: the whole UTxO + ImmutableDB + ledger state = **many GB**.

### 2.3 What the relay explicitly does NOT do

To stay light and to be **safe by construction** (§5), the relay deliberately omits:

- **No ledger state** — no UTxO, no stake/reward/governance tracking.
- **No phase-1 or phase-2 validation** — it does not check witnesses, scripts, or value
  conservation. It serves bytes its **single trusted upstream** already produced/validated.
- **No chain selection / fork choice** — it follows **exactly one** upstream (bean) and
  mirrors bean's selected chain. It never compares candidate chains from multiple peers.
- **No full history / on-disk block store** — only the bounded in-memory window + LRU. It
  is **not** an `ImmutableDb`; it persists nothing across restart (re-syncs the window from
  bean on boot, seconds of catch-up).
- **No block production** — no KES/VRF keys, no forge loop, no mempool *ownership*. (It may
  *relay* inbound txs to bean; §5.)

This omission list is also the **#52 safety argument** (§5) and the **footprint argument**
(§10).

---

## 3. Functional spec — mini-protocols, roles, sizing

The relay is **two composed halves** sharing one in-memory `WindowedChainReader`:

### 3.1 As a CLIENT to its single upstream (bean) — the "follow" half

One outbound connection to bean. The relay runs the **initiator** side of:

- **Handshake (id 0)** — negotiate N2N version (~v14) + network magic (Preview 2 / Preprod
  1 / Mainnet 764824073). `diffusionMode = InitiatorAndResponder` if the relay also serves
  back over this connection (topology (i), §4); `InitiatorOnly` is acceptable if not.
- **ChainSync (id 2) initiator** — follow bean's tip: process `MsgRollForward(header)` →
  append the header to the window; `MsgRollBackward(point)` → truncate the window to
  `point`. **Pipeline** `MsgRequestNext` to stay glued to bean's tip with minimal latency
  (the relay must lag bean by as little as possible — it is on the critical diffusion path).
- **BlockFetch (id 3) initiator** — fetch the body for each newly-announced header into the
  LRU cache (eager, so a downstream consumer's fetch hits cache); and **on-demand** fetch a
  body for a downstream range that missed the cache.
- **KeepAlive (id 8) initiator** — liveness toward bean.

The relay does **not** run a TxSubmission2 *consumer* against bean for its own mempool
(it has none); it runs a TxSubmission2 *provider* to **push inbound peer txs up to bean**
(§5).

### 3.2 As a SERVER to public peers — the "fan-out" half

The relay's listening socket binds `x`'s **real public IP:3001** (and `:3002` for preprod)
directly — **no SSH tunnel** (§4). Per accepted connection it muxes the socket and runs the
**responder** side of:

- **Handshake (id 0) responder** — accept the highest mutually-supported version whose
  magic matches; refuse otherwise.
- **ChainSync (id 2) responder** — `MsgFindIntersect` against the **window**; per-consumer
  cursor; stream `MsgRollForward`/`MsgRollBackward`; hold `MsgAwaitReply` at the tip and
  **event-wake** the instant the window grows (so a fresh block is announced with ~0
  added latency — bean already does this; §6).
- **BlockFetch (id 3) responder** — `MsgRequestRange` served from the **body LRU**; a miss
  triggers an on-demand upstream fetch (§6).
- **KeepAlive (id 8) responder** — answer peer probes so they don't drop us.
- **PeerSharing (id 10) responder** *(optional)* — answer peer-discovery requests
  (advertise other relays). Useful for being a "good citizen" relay; not required for
  fan-out.
- **TxSubmission2 (id 4) inbound** *(recommended)* — accept the **peer's** txs and forward
  them up to bean for mempool admission (the relay never validates; bean does). This keeps
  the public-facing node useful for tx submitters and preserves the existing inbound-tx
  path.

**Hardening for untrusted inbound (load-bearing — a public relay faces the open network).**
The relay's listener is exposed to arbitrary peers, so it must adopt the DoS-resilience
limits from `RelayServer` /
[network-resilience-and-hardening.md](../ouroboros-network/network-resilience-and-hardening.md) —
most of which **bean already implements** and the relay reuses for free: per-mini-protocol
**ingress byte caps** (ChainSync ~462 KB, BlockFetch ~9.9–22 MiB, TxSub2 ~721 KB, KeepAlive
~1.4 KB, PeerSharing 5760 B — `MuxChannel.ingressCapFor`); **connection limits** (global cap
**256**, per-exact-IP cap **32** — but note the IP cap must **exempt loopback** under
topology (ii)'s tunnel, where peers appear as `127.0.0.1`); **SDU/handshake timeouts** (10 s
handshake / 30 s post / ~135 s steady); a **CBOR nesting-depth cap**; and the TxSubmission2
window (`maxUnacked=10`). The relay should **not** cap the intersect-points count (bean
deliberately skips this — interop false-reject risk; the ChainSync ingress cap already bounds
that message). Under topology (i) the relay sees **real peer IPs**, so the per-IP cap is fully
effective (an eclipse/DoS lever the tunnel currently defeats).

### 3.3 Window / cache sizing (recap)

| Structure | Floor | Recommended | Resident size (order of) |
|---|---|---|---|
| Header window | `k` (Preview 432 / mainnet 2160) | `k + margin` | a few MB |
| Body LRU | recent tail | few-hundred … `k` blocks | tens of MB (miss → upstream fetch) |

---

## 4. Connection topology under NAT — analysis + recommendation

Two viable topologies. Both add **exactly one hop** between a public peer and bean — the
*same* hop count as the forwarder today (peer → x → bean), so neither is worse on hops;
they differ in who dials and whether the SSH tunnel survives.

### (i) bean dials OUT to the relay and serves its chain over that duplex connection — **RECOMMENDED**

bean already serves responder protocols on an **outbound** mux (the duplex `N2nDuplex`
bundle, [ADR-0017](../../decisions/0017-unified-n2n-diffusion-layer.md)). So:

- bean (on NAT'd darwin-2) **dials out** to the relay at `x` (TCP to `x:<relay-upstream-port>`).
- Over that single duplex connection, the relay runs its **ChainSync/BlockFetch
  initiators** (following bean — bean serves its chain back over the outbound connection),
  and bean runs the **TxSubmission2 consumer** (pulling inbound-peer txs the relay
  forwards).
- **No reverse SSH tunnel is needed at all.** bean's outbound TCP traverses NAT cleanly;
  the relay never needs to reach *into* bean.
- Public peers reach the **relay directly** at `x`'s real IP `65.108.201.157:3001` — a
  datacenter host with a fast, unconstrained uplink. The relay fans out from there.
- **Inbound txs** flow: peer → relay (TxSubmission2 inbound) → relay forwards up the duplex
  connection (TxSubmission2 provider) → bean's mempool consumer → admitted/validated by
  bean.

**Why this is best:** it eliminates the SSH tunnel (removing failures (b) HOL and (c)
extra-RTT-on-a-shared-channel at the SSH layer), it is the topology bean's stack was
*built* for (ADR-0017), and the single bean↔relay link carries each block **once** (fan-out
math, §7). The relay's listening socket sees **real peer IPs** (failure (d) fixed).

### (ii) the relay reaches bean through the existing reverse SSH tunnel

Keep the `ssh -R` forward; the relay process on `x` dials `127.0.0.1:3001` (the tunnel
endpoint) as its single upstream, and listens for public peers on a *different* public port.

- **Pro:** zero change on darwin-2's outbound wiring; reuses the proven tunnel.
- **Con:** retains the **one SSH channel** between relay and bean — but now it carries only
  the **single** relay↔bean stream (1× block), not ~23× — so HOL on that link is far less
  pressured, and the *fan-out* still happens at `x`. Still, topology (i) removes the SSH
  layer entirely for strictly less risk.

**Recommendation: topology (i).** bean dials out, the relay follows over the duplex
connection and fans out from `x`'s public IP. Fall back to (ii) only if running a
bean-initiated outbound to a non-cardano-node listener proves operationally awkward (it
should not — the relay *is* a cardano-node-compatible responder).

```
        ┌─────────────── x (65.108.201.157, datacenter) ───────────────┐
public  │   bean --relay-mode                                          │
peers ──┼──▶ :3001  ChainSync/BlockFetch responders  ◀── fan-out ──┐   │
(~23,   │      (served from WindowedChainReader: k-header window     │  │
 real   │       + body LRU)                                          │  │
 IPs)   │                                                            │  │
        │   one duplex link  ◀───────────────────────────────────┐  │  │
        └────────────────────────────────────────────────────────┼──┼──┘
                                                                   │  │
                       bean dials OUT (NAT-clean, no SSH tunnel)   │  │
        ┌──────────────── darwin-2 (NAT'd producer) ──────────────┘  │
        │   bean: forge + select chain + ledger + mempool            │
        │   serves its chain back over the outbound duplex ──────────┘
        └────────────────────────────────────────────────────────────┘
```

---

## 5. Trust model + #52 safety

The relay is **immune by construction** to the incident-#52 class of bug
([postmortem 2026-06-29](../../postmortem/2026-06-29-preview-follows-cross-network-chain.md)):
a Preview producer adopted the **Preprod** chain on catch-up because *longest-chain fork
choice across peer-discovered candidates* will follow any sufficiently long header chain a
connected peer serves, and nothing asserted the adopted chain **descends from our own
genesis** (cross-testnet pool-key reuse let the foreign Praos crypto pass).

The relay cannot hit this because it has **no fork choice and no peer-discovered chain
adoption**:

| The relay **trusts** | The relay **never trusts / never does** |
|---|---|
| Exactly **one pinned upstream** (bean), reached over the configured link. Whatever bean's selected chain is, the relay mirrors. | It **never** adopts a chain from a public peer. Public peers are *consumers* — they pull *from* the relay; the relay never runs ChainSync/BlockFetch *initiators against them* and never compares their chains. |
| Bytes bean already produced/validated (headers + bodies), served verbatim. | It runs **no fork choice** — there is nothing to "switch to." With one upstream there is exactly one chain. |
| | It does **no validation** of what it serves (bean did). Serving wrong bytes can only happen if **bean** is wrong — the relay adds no new trust root. |

**Inbound txs** are the one thing flowing *up*: a peer's tx is forwarded to bean, where the
**mempool admits/validates** it. The relay does not validate or hold authoritative mempool
state — it is a conduit. A malicious tx is bean's to reject, exactly as today.

**Net:** the relay's attack surface is a strict **subset** of bean's, and the specific
#52 vector (foreign-chain adoption via fork choice) is **structurally absent**. The single
pinned upstream is the whole security story.

---

## 6. Correctness edge cases

1. **Per-consumer ChainSync cursor served from the window.** Each consumer's cursor is held
   per-connection (it is the responder's local state, as the `ChainReader` contract already
   models — `nextHeader(cursor)` / `awaitNextHeader(cursor, timeout)`). N consumers at N
   positions are served independently from the one shared window.
2. **Rollback propagation.** When bean rolls back (the relay's upstream ChainSync gets
   `MsgRollBackward(point)`), the relay truncates its window to `point` and **propagates the
   rollback** to each downstream consumer whose cursor is now ahead of `point` (their next
   `MsgRequestNext` yields `MsgRollBackward`). **The window must cover ≥ the max rollback
   depth `k`** so any legitimate rollback target is still in the window; this is precisely
   why the window floor is `k` (§2.2).
3. **A consumer that falls behind the window.** If a slow consumer's cursor would point
   *before* the window's anchor (it lagged > window depth), the relay can no longer serve it
   incrementally. Options: **(a)** on its next `MsgFindIntersect` it simply won't find an
   intersection within the window → it must re-intersect at the window anchor and re-sync
   forward; **(b)** force a re-intersect / drop the laggard. Since the window ≥ `k` and `k`
   is the consensus rollback bound, a *healthy* peer is never beyond it; only a stalled peer
   is, and dropping it is correct (it should reconnect and catch up from a deeper source).
4. **BlockFetch body cache MISS → on-demand upstream fetch.** If a consumer requests a range
   whose bodies are not in the LRU (an unusually old fetch), the relay **fetches those
   bodies from bean on demand** (its upstream BlockFetch initiator) and serves them through.
   This bounds memory without losing correctness — the relay can always answer for anything
   bean still has within `k`.
5. **Header announced before its body is cached (pipelining at the tip).** To minimize tip
   lag, the relay pipelines: it appends a newly-announced header to the window (so it can
   *announce* immediately to downstream consumers) and fetches the body concurrently. If a
   consumer's `MsgRequestRange` for that block arrives before the body lands, the relay
   blocks that fetch until the body arrives (a sub-tip-latency wait) — never serves a
   partial/wrong body. The eager prefetch (§3.1) makes this window small.
6. **Upstream (bean) disconnect / restart.** The relay's window goes stale; it stops
   advancing. It should keep serving its (now-frozen) window to existing consumers
   (harmless — they just see no new blocks) while it **reconnects** to bean and resumes the
   ChainSync follow, re-anchoring the window. No persistence needed; the window rebuilds in
   seconds.
7. **Window not yet `k`-deep on cold start.** Right after boot the relay has only a short
   suffix. Until it has buffered ≥ `k` (or `min(k, chain-from-bean)`), a consumer
   intersecting deep simply won't find an intersection and re-syncs from the window anchor —
   correct, just briefly less convenient.
8. **The relay is non-archival → it MUST refuse origin-only sync** (the ADR-0020
   correctness rule). A consumer that offers *only* `Point.ORIGIN` for `MsgFindIntersect`
   must get `IntersectNotFound`, **not** the relay's oldest buffered block served as
   "the block after origin" — that would hand the consumer a chain with a **broken
   `prevHash`** link. bean already enforces exactly this: `ChainDbChainReader.findIntersect`
   offers `Point.ORIGIN` only when `chainDb.holdsGenesis()`
   ([ADR-0020](../../decisions/0020-history-truncation.md)). The relay's windowed reader
   inherits the rule: it serves only from its retention horizon forward, and a far-behind
   peer must fetch genesis-onward history from a full/archival node, not from the relay.

---

## 7. Bandwidth + latency analysis

### 7.1 The fan-out math

Let `B` = block body size (Conway up to ~90 KB; typically far smaller) and `N` = number of
public consumers (~23 today).

- **Today (forwarder):** bean uploads **`N × B`** per block, all of it up bean's constrained
  uplink **through the one SSH tunnel**. Each consumer's BlockFetch terminates at bean.
- **With the light relay:** bean uploads **`1 × B`** per block to the relay (over the single
  bean↔relay link). The relay then serves **`N × B`** — but **from `x`'s datacenter
  uplink**, which is fast and unconstrained. bean's constrained uplink carries **`1 × B`**,
  not `N × B` — a **~N× reduction** (~23× today) on the bottleneck link.

So the relay moves the `N×` amplification from bean's bad uplink to `x`'s good one. That is
the entire point.

### 7.2 Latency

- **Per-fetch tunnel crossing eliminated.** Today every body fetch crosses the SSH tunnel
  to darwin-2. With the relay, a downstream BlockFetch is served from **`x`'s local cache**
  — no tunnel hop, no darwin-2 round trip. Only the relay's *own* (single, eager) fetch from
  bean crosses the link, and it is prefetched off the announce, not on the consumer's
  critical path.
- **Announce latency.** The relay must lag bean's tip minimally: pipelined ChainSync +
  event-driven roll-forward (§6.5; bean already does ~0-latency event-wake announces,
  [block-diffusion-and-pull-trigger.md](../ouroboros-network/block-diffusion-and-pull-trigger.md)
  §"Event-driven announce"). The added latency vs the forwarder is **one extra
  store-and-forward at `x`** (header in, header out) — sub-millisecond on a datacenter host
  — in exchange for removing the HOL + per-fetch-tunnel-RTT penalties.
- **Hop count: unchanged** (peer → x → bean), so no extra propagation hop vs today.

### 7.3 Honest assessment of the orphan-rate impact

**What fan-out *does* fix:** the upload-bandwidth bottleneck and the SSH HOL/RTT penalties —
which the data says are the dominant orphan cause (**~80% of orphans are diffusion-race**,
and the lever is **propagation**, not VRF, [forge-adopt-latency.md](../performance/forge-adopt-latency.md)
§6–7; project memory *adoption-latency soak MEASURED*). Serving N peers from a fast
datacenter uplink instead of one throttled tunnel should let more peers fetch a fresh block
**inside the ~1 s / Δ=5-slot window**, directly raising the share of forges that win the
height race. The plausible target is to move from ~58% toward the ~89% goal — *to the extent
the loss is diffusion*.

**What fan-out does *not* fix (caveats):**

- If a loss is bean's **forge latency** (block bytes not ready in time), the relay can't
  help — but bean's forge is already ~7 ms ([forge-adopt-latency.md](../performance/forge-adopt-latency.md)
  §3), so this is not the binding constraint.
- **Inbound demand is stake-gated.** A peer pulls from us only if *its* peer-governor
  promoted us to "hot," which is driven by **stake-weighted ledger-peer selection**, not by
  how reachable we are ([block-diffusion-and-pull-trigger.md](../ouroboros-network/block-diffusion-and-pull-trigger.md)
  §"More peers"). The relay makes us **faster and higher-capacity** for the peers that *do*
  select us; it does not increase how many select us. (A well-peered, always-hot,
  low-latency relay is exactly the "quality over quantity" lever that doc endorses.)
- **Propagation past Δ=5 is still first-seen.** The relay shrinks the window in which we
  lose, but cannot win a race we've already lost by > 5 slots; it reduces the *frequency* of
  such losses, not their finality.
- The relay adds a (tiny) store-and-forward; it must stay glued to bean's tip or it becomes
  the new bottleneck. Pipelining + eager prefetch + event-wake keep this sub-ms.

**KPI to measure it by.** The ~1 s / 3 s / 5 s targets above are the *network* reference
(cardano-node's `blockfetchclient_blockdelay` CDF). bean has no such metric of its own; its
direct diffusion signals are the `📤` BlockFetch-pull log (`LoggingChainReader`) and a
locli-style block-propagation CDF ("fraction of peers that fetched each forged block within
Δt of forge"). The relay's effectiveness should be tracked as **the share of bean's forged
blocks that land on the canonical chain (Koios)** — moving from the measured ~58% toward the
~89% achievable ceiling — plus the relay's own tip-lag-vs-bean and per-peer pull timings (now
attributable to real IPs).

---

## 8. Implementation options compared

### (a) `bean --relay-mode` — reuse bean's mux + protocol stack behind a bounded window — **RECOMMENDED**

bean **already contains every protocol piece** the relay needs; relay mode is a
**composition + one new `ChainReader`**, not new protocol code. There is even a **working
precedent for a lightweight, non-validating, serve-only N2N process**: the `bean-sentry`
family (`SentryInbound`) constructs `new RelayServer(port, magic, new EmptyChainReader(),
consumer)` — a relay server backed by a **ledger-free `ChainReader`** (`EmptyChainReader`
serves no chain; `sentry-protocol/.../EmptyChainReader.java`). The light relay is exactly
that shape, with `EmptyChainReader` swapped for a *live* windowed reader. Concretely:

**Reused as-is:**

- The **duplex `Mux`** (`network-mux`) — initiator + responder mini-protocols on one bearer.
- **`RelayServer`** (`network-protocols/.../relay/RelayServer.java`) — the inbound accept
  loop: `ServerSocket`, per-connection `Mux`, `HandshakeServer`, then ChainSync/BlockFetch
  (+ optional TxSubmission2 consumer) **served from a `ChainReader`**. Its constructor is
  literally `RelayServer(int port, long magic, ChainReader reader, …)` — **parameterized
  exactly on the seam the relay needs**. Already proven over real TCP (`RelayTcpTest`).
- **`N2nResponders` / `N2nDuplex`** (`node-app/.../relay/`) — the duplex serve-on-outbound
  bundle (ADR-0017) for topology (i): start the responder bundle on the connection bean
  dials out, so the relay follows bean over it.
- **`ChainSyncServer`, `BlockFetchServer`, `KeepAliveServer`, `TxSubmission2Server`,
  `HandshakeServer`** (`network-protocols`) — all responder impls already exist and are
  proven.
- **`ChainSyncClient`, `BlockFetchClient`, `Handshake` initiator, `KeepAliveClient`,
  `TxSubmission2Client` (provider)** — for the upstream-follow + tx-forward half.
- The **`ChainReader` interface** (`network-protocols/.../ChainReader.java`) — *the* seam:
  `tip()`, `findIntersect(points)`, `nextHeader(cursor)`, `block(point)`, `blockRange(from,
  to)`, **event-driven `awaitNextHeader(cursor, timeout)`**, plus diffusion-timing hooks.
  This is precisely the per-consumer-cursor + range-request + tip-follow surface §2.1
  proves the relay must have.

**New (the only genuinely new code — small):**

1. **A relay window + `ChainReader` over it.** Either a *relaxed* `ChainDb` variant or a
   fresh small ring keyed by hash+blockNo, exposing the `ChainReader` surface. It differs
   from today's `ChainDb`/`ChainDbChainReader` in exactly two ways: it **relaxes ingest**
   (today `ChainDb.addBlock` requires strict `prevHash`-links-tip + validated blocks; the
   relay ingests whatever its single trusted upstream sends, header+body, with minimal
   checks) and it **caps with an LRU** instead of settling to disk (plus on-demand upstream
   refetch on a body-cache miss). It must satisfy the `ChainReader` thread-safety contract
   (concurrent reads from many serving virtual threads) — `ChainDb` already does. Reuse
   `ChainDbChainReader`'s event-driven `awaitNextHeader` (over a `tipVersion` bump +
   `notifyAll`) so the tip-follow announces with ~0 added latency.
2. **A single-upstream follow loop, no fork choice.** Use the lightweight `NodeFollower.follow`
   shape (`NodeFollower.java:172` — ChainSync→BlockFetch→`addBlock`→tip-bump-wakes-consumers,
   pipelined at `PIPELINE_DEPTH=100`), **not** `MultiPeerFollower` (which drags in
   `MultiPeerSelection` / `CandidateRegistry` / `ReorgCoordinator` / `PeerHeaderValidator`).
   Strip the ledger/UTxO sink (`BlockSink`) and header validation — the relay validates
   nothing. **Critical correctness detail to preserve from `NodeFollower`:** the pipelined
   `AwaitReply` accounting (a tip-reaching request must stay counted in-flight).
3. **A `RelayMain` / `--relay-mode` entrypoint** — wire: the single-upstream follow into the
   relay window + `RelayServer` (public listener) over that reader + the inbound-tx → bean
   provider, under topology (i) (bean dials out; the relay runs `N2nDuplex` *initiators* over
   that link). Mirrors `FullNodeMain`'s `--listen` wiring (FullNodeMain.java:465–483)
   **minus** ledger/forge/snapshot. The `RelayServer(port, magic, ChainReader, TxConsumer)`
   overload is the exact constructor to call (as `SentryInbound`/`ForgeServeMain` already do).

**Effort:** **~1–2 weeks** (the bulk is the relaxed window + its eviction/refetch logic +
tests, all sized by `ChainDb`/`SentryInbound` as templates; the rest is assembly of proven,
live-tested parts). **Risk: low** — every protocol path (mux, all five responders+initiators,
duplex serve-on-outbound, handshake) is already tested against real cardano-nodes
(`RelayTcpTest`, `N2nDuplexTest`), and a ledger-free serve-only relay already runs in
`bean-sentry`; the new surface is one in-memory reader + one main. **Footprint:** tens of MB
(§10). **Bonus:** keeps the relay on the *same* codebase/version as the producer (one
toolchain, one set of byte-proven wire-format fixes, deployable via the existing
self-contained `make dist` bundle), and gives **real peer IPs** in the relay's logs.

### (b) A new minimal relay in Rust/Go

Write a fresh light relay (e.g. on `pallas`/`gouroboros`) implementing Handshake +
ChainSync/BlockFetch responder + a windowed buffer.

- **Pro:** independent codebase; potentially a smaller static binary; language choice.
- **Con:** **re-implements** the exact mini-protocol + mux + wire-format surface bean already
  has proven byte-correct against stock nodes (a large fraction of bean's network work). New
  bugs, new fixtures, a second toolchain to deploy at `x`. **Effort: weeks–months**; **risk:
  medium–high** (wire-format correctness is the hard part, and bean already paid it).

### (c) Off-the-shelf

- **Stock cardano-node relay** — the heavy baseline: full ledger, full storage (GBs), full
  P2P governor. It *would* fan out correctly, but it is exactly the full node we are trying
  to avoid at `x` — high footprint, and a second implementation to operate. (It would
  *also* be #52-safe via its own genesis/network gating, but at full cost.)
- **A community "light relay"** — there is **no** widely-used, production "light windowed
  relay" daemon in the Cardano ecosystem today; relays are run as full `cardano-node`s (or,
  experimentally, alternative full nodes like Amaru/Dingo). Tools like `pallas` provide the
  protocol *libraries* to build one (≈ option (b)), not a turnkey relay. So "off-the-shelf
  light relay" effectively reduces to option (b).

**Recommendation: option (a), `bean --relay-mode`.** It reuses the proven, byte-correct N2N
stack; the only new code is a bounded in-memory `ChainReader`; it is the cheapest and
lowest-risk path; and it keeps producer and relay on one codebase.

---

## 9. Comparison table

| Property | Pure TCP forwarder (today) | Per-conn L4 proxy (haproxy/socat) | **Light windowed relay (this proposal)** | Full-node relay (stock cardano-node) |
|---|---|---|---|---|
| **Fan-out** (1× upload, N× serve) | ❌ N× upload through one tunnel | ❌ still N upstream streams = N× upload | ✅ 1× to relay, N× from datacenter uplink | ✅ |
| **Head-of-line blocking** | ❌ all peers share one SSH/TCP channel | ⚠ per-conn TCP to bean, but still N streams up the constrained link | ✅ each peer independent at `x`; one link to bean | ✅ |
| **Per-fetch tunnel RTT** | ❌ every fetch crosses tunnel to darwin-2 | ❌ every fetch reaches bean | ✅ bodies served from `x` cache | ✅ |
| **Observability (real peer IPs)** | ❌ all `127.0.0.1` | ❌/⚠ proxy may rewrite source | ✅ relay sees real peer IPs | ✅ |
| **State / footprint** | none (bytes) — tiny | none — tiny | **window (≥k headers) + body LRU ≈ tens of MB** | UTxO + ImmutableDB + ledger ≈ **many GB** |
| **#52 (foreign-chain) safety** | ✅ (forwards only) | ✅ (forwards only) | ✅ **single pinned upstream, no fork choice** | ✅ (own genesis/network gating) |
| **Validates what it serves** | no (bean did) | no (bean did) | no (bean did) — adds no trust root | yes (redundant here) |
| **Implements consensus/ledger** | no | no | **no** | yes |
| **Effort to deploy at `x`** | done (≈0) | low (config) | **~1–2 wks (reuse bean stack)** | medium (operate a full node) + GBs sync |
| **Fixes bean's diffusion-race orphans** | ❌ (the cause) | ❌ | ✅ (the fix for the diffusion-bound share) | ✅ (overkill) |

---

## 10. Footprint, deployment, observability at `x`

### 10.1 Footprint

| Resource | Light relay | Full-node relay (for contrast) |
|---|---|---|
| **Memory** | header window (few MB) + body LRU (tens of MB) + JVM/virtual-thread overhead → **well under ~1 GB** | several GB (ledger + indices) |
| **Disk** | **~0** (no persistence; window re-synced on boot). Optional small log. | tens of GB+ (ImmutableDB + ledger snapshots) |
| **CPU** | light — CBOR framing/mux + memory lookups; **no crypto verification, no ledger** | heavy (validation, fork choice) |
| **Network** | 1× block in (from bean), N× out (datacenter uplink) | full P2P + serving |

The relay is a small, mostly-I/O JVM process (virtual threads per peer, as bean already
runs them — ~8 vthreads/peer, cheap; ADR-0017 §Consequences).

### 10.2 Deployment & coexistence with the SSH forward

- **Topology (i) (recommended):** deploy `bean --relay-mode` at `x` listening on the real
  public `:3001`/`:3002`. **Retire the `ssh -R` forward** — bean dials out to the relay
  directly, so the tunnel is no longer needed for reachability. (Keep the SSH *host access*
  for ops; drop the `-R` port-forward.)
- **Topology (ii) (fallback):** keep the `ssh -R` forward; the relay dials `127.0.0.1:3001`
  as upstream and listens for the public on a separate port. The forward then carries only
  the single relay↔bean stream.
- **Pool relay registration.** The pools currently advertise `x.zw3rkpool.com:3001` on-chain
  — that address is **unchanged**; it now resolves to the **relay** (which actually serves
  the chain) instead of a forwarder. `RelayHealthCheck`
  ([block-diffusion-and-pull-trigger.md](../ouroboros-network/block-diffusion-and-pull-trigger.md)
  §"Built-in relay self-health check") still validates that the advertised relay carries our
  tip — and now it genuinely does (terminates ChainSync at our tip from the window).
- **Config (sketch):** `--relay-mode`, `--upstream <bean-host:port>` (or `--upstream-dial-out`
  for topology (i)), `--listen <public-port>`, `--network <preview|preprod|mainnet>`,
  `--window-headers <k+margin>`, `--body-cache-blocks <n>`. Network magic + `k` derive from
  `--network`.

### 10.3 Observability gain

Because public peers now connect to the relay's **own listening socket** (not a loopback
splice), the relay logs **real peer source IPs** — finally enabling per-peer diffusion
accounting (who pulls, how fast, churn) that the forwarder made impossible (failure (d)).
This directly feeds the `📤`/diffusion metrics and the `#76` peer-stickiness work
([forge-adopt-latency.md](../performance/forge-adopt-latency.md) §6).

---

## 11. Open questions, risks, recommendation

### Recommendation

Build **option (a): `bean --relay-mode`** — a `WindowedChainReader` (header ring ≥ `k` +
body LRU, fed by an upstream ChainSync/BlockFetch follow of bean) plugged into the existing,
byte-proven `RelayServer` + `N2nResponders` stack — deployed at `x` under **topology (i)**
(bean dials out; the relay follows over the duplex link and fans out from `x`'s public IP;
**retire the reverse SSH `-R` forward**). **Effort ≈ 1–2 weeks, low risk** (the only new
surface is one in-memory reader; every protocol path is already tested against stock
cardano-nodes). It is bean's **datacenter amplifier**, not a replacement for bean's own
relay role.

### Top open questions

1. **Eager body prefetch vs lag.** Should the relay eagerly BlockFetch *every* announced
   body into the LRU (lowest downstream latency, more bean→relay bandwidth), or fetch
   lazily on first downstream demand (less bandwidth, a one-time miss latency per block)?
   Eager is almost certainly right on the diffusion-critical tail; confirm the cache depth
   and whether to prefetch only the last few blocks.
2. **Window depth vs memory on mainnet.** Preview (`k=432`) is trivially cheap. For mainnet
   (`k=2160`) the **header** window is still cheap (~MB), but a full-`k` **body** cache is
   low-hundreds-of-MB. Is a few-hundred-block body cache (tens of MB) + on-demand upstream
   refetch on deeper misses acceptable, or do we want the full `k` resident? (Affects the
   ~1 GB footprint claim on mainnet.)
3. **Topology (i) acceptance by the relay's downstream peers.** bean dialing out and serving
   over the duplex link is proven for bean↔peer; confirm the relay-as-follower over that
   same outbound link (relay runs initiators, bean runs responders) behaves under bean
   restarts and that the public listener is unaffected by an upstream blip (§6.6). Also:
   should the relay run a **second** upstream to bean for redundancy, or is one link with
   fast reconnect sufficient (a second link reintroduces a fork-choice-like "which upstream"
   question — keep it single to preserve §5 simplicity)?

### Risks

- **The relay becomes the new bottleneck if it lags bean's tip.** Mitigation: pipelined
  ChainSync, eager prefetch, event-wake announces; monitor relay-vs-bean tip lag.
- **Single upstream = single point of diffusion.** If bean is down, the relay serves a
  frozen window (harmless) but the producer isn't producing anyway. Acceptable; fast
  reconnect required.
- **Operating a JVM at `x`.** One more process to run at the datacenter host; mitigated by
  the existing `make dist` self-contained bundle (project memory *Deployable bundle: make
  dist* — jars + crypto dylibs + JDK + launcher, no nix needed) and the tiny footprint.

### Non-duplication note

This spec **composes** existing, documented mechanisms — it does not re-derive them. The
duplex serve-on-outbound design is [ADR-0017](../../decisions/0017-unified-n2n-diffusion-layer.md)
+ [n2n-multipeer-diffusion.md](../../plan/n2n-multipeer-diffusion.md); the relay-serving path
+ `ChainReader` seam is [chaindb-and-relay.md](../storage/chaindb-and-relay.md); the
diffusion/pull mechanics are [block-diffusion-and-pull-trigger.md](../ouroboros-network/block-diffusion-and-pull-trigger.md);
the Δ=5 tiebreak is [chain-order-tiebreak.md](../consensus/chain-order-tiebreak.md); the
measured orphan profile is [forge-adopt-latency.md](../performance/forge-adopt-latency.md).
The #52-safety argument links [postmortem 2026-06-29](../../postmortem/2026-06-29-preview-follows-cross-network-chain.md).

---

## Sources

- bean code — **mux / protocols (reuse as-is):** `network-mux/.../{Mux,SduHeader,MuxChannel}.java`
  (duplex `channel`/`responderChannel`, N2N ids {0,2,3,4,8,10}, ingress caps),
  `network-protocols/.../ChainReader.java` (the serve seam: `findIntersect`/`nextHeader`/
  `block`/`awaitNextHeader`/`blockRange`),
  `network-protocols/.../{chainsync/ChainSyncServer+ChainSyncResponder (cursor at :67-68),
  blockfetch/BlockFetchServer (range read :81-103),keepalive/KeepAliveServer,
  txsubmission2/TxSubmission2Server,peersharing/PeerSharingServer,handshake/HandshakeServer}.java`,
  `network-protocols/.../relay/RelayServer.java` (inbound accept + dispatch + hardening; ctor
  `(port,magic,ChainReader,TxConsumer)` at :179),
  `node-app/.../relay/{N2nDuplex,N2nResponders}.java` (duplex serve-on-outbound, ADR-0017),
  `node-app/.../relay/ChainDbChainReader.java` (event-driven `awaitNextHeader`),
  `node-app/.../node/{NodeFollower (single-peer follow, PIPELINE_DEPTH=100 :287),
  MultiPeerFollower (`diffusionMode=false` handshake field :157),FullNodeMain (`--listen`
  wiring :465–483)}.java`, `node-app/.../node/forge/ForgeServeMain.java:181`.
- bean code — **lightweight serve-only precedent + window:** `bean-sentry`'s
  `SentryInbound.java:79` (`new RelayServer(..., new EmptyChainReader(), ...)`),
  `sentry-protocol/.../EmptyChainReader.java`, `storage/.../ChainDb.java` (in-memory
  `ArrayDeque<StoredBlock> recent` capped at `k`; `addBlock`/`tipVersion`/`awaitTipChange`/
  `recentCheckpoints`/`holdsGenesis`), `storage/.../ImmutableDb.java` (`StoredBlock` record),
  `consensus/.../GenesisVrfReplay.java:73` (k = 432 Preview / 2160 preprod+mainnet).
- lode: [ADR-0017](../../decisions/0017-unified-n2n-diffusion-layer.md) (duplex N2N bundle),
  [ADR-0020](../../decisions/0020-history-truncation.md) (pruned non-archival relay; refuse
  origin-only sync), [chaindb-and-relay.md](../storage/chaindb-and-relay.md),
  [block-diffusion-and-pull-trigger.md](../ouroboros-network/block-diffusion-and-pull-trigger.md),
  [chain-order-tiebreak.md](../consensus/chain-order-tiebreak.md),
  [forge-adopt-latency.md](../performance/forge-adopt-latency.md),
  [handshake.md](../ouroboros-network/handshake.md),
  [mini-protocols.md](../ouroboros-network/mini-protocols.md),
  [network-resilience-and-hardening.md](../ouroboros-network/network-resilience-and-hardening.md)
  (DoS-limit table), [peer-selection-governor.md](../ouroboros-network/peer-selection-governor.md),
  [n2n-multipeer-diffusion.md](../../plan/n2n-multipeer-diffusion.md),
  [postmortem 2026-06-29 (#52)](../../postmortem/2026-06-29-preview-follows-cross-network-chain.md).
- External: ouroboros-network P2P / outbound governor (hot/warm/cold, valency) — Cardano
  Docs P2P networking; cardano-node `blockfetchclient_blockdelay` CDF metric (1s/3s/5s; 95%
  within 3s soft / 5s hard for Praos security) — cardano-node PR #2476.
