---
type: Plan
title: "bean-sentry — lightweight Cardano network-capture agent (design + staged gates)"
---

# bean-sentry — lightweight Cardano network-capture agent

Status: **implemented** (the lightweight edge agent, S0–S6 below, is built + tested —
modules `sentry-event`, `sentry-spool`, `sentry-protocol`, `sentry-agent`; run it with
`make sentry`). Owner: networking stream.
Scope of *this* document: the **lightweight edge agent** — the cheap, non-validating
capture peer we deploy on many edge nodes. The central collection/analytics pipeline
and all deployment economics are deliberately split out into the companion
[bean-sentry-infrastructure.md](bean-sentry-infrastructure.md).

> **Implementation note (built):** one deviation from §6's sketch — the event model is
> encoded with bean's own **CBOR** codec, not protobuf, so the edge stays within the four
> modules §2 promises (no new runtime dep). Tx-body capture is **decode-tolerant** (a
> malformed/adversarial tx is still captured, never thrown on); follower tests run over a
> real localhost socket (piped streams break when a short-lived writer thread exits). The
> default uploader (`LocalDirUploader`) ships to `events.jsonl` + content-addressed raw
> files so the agent is runnable with no central service; wire-format gateway uploaders
> are the infra doc's concern.

> One-line thesis, grounded in the code below: **a bean-sentry edge agent is a
> capturing *subset* of the diffusion bundle bean already runs on every outbound
> connection** ([`N2nDuplex`](../../node-diffusion/src/main/java/com/zw3rk/bean/node/relay/N2nDuplex.java) /
> [`N2nResponders`](../../node-diffusion/src/main/java/com/zw3rk/bean/node/relay/N2nResponders.java)) —
> swap the mempool-backed consumer for a *capturing* one, drop the mempool *provider*
> (so it never propagates), drop the ledger/chain-DB, and ship timestamped
> observations instead of admitting state.

---

## 0. What it is, and what it is not

bean-sentry observes Cardano's node-to-node (N2N) network from many vantage points so
we can measure **transaction diffusion**, **block propagation**, **forks/rollbacks**,
and (probabilistically, never as fact) **first-public-relay origin**. The edge agent's
entire job is:

```text
Connect out to Cardano peers (outbound only, NAT-friendly).
Negotiate the N2N handshake as InitiatorAndResponder (so peers PUSH txs to us).
Pull the peer's offered txids and (by policy) tx bodies   → tx_id_seen / tx_body_seen
Follow the peer's headers (chain-sync)                    → block_header_seen / rollback
Fetch selected block bodies (block-fetch, by policy)      → block_body_seen
Timestamp everything at the wire, precisely.
Spool to local disk; batch-upload to central; survive collector outages.
NEVER re-advertise, serve, or re-submit what it captured (non-propagation).
```

It is **not** a relay and **not** a validator. By default it holds **no ledger, no
UTxO, no chain database, no mempool, no block production, no script engine**. Validity
and canonical-chain meaning are *central enrichment* (a real bean full node), kept
strictly separate from capture. This separation is the scientific core:

| Layer | Question it answers | Where |
|---|---|---|
| **Observation** | "What did peer P show sensor S, and exactly when?" | edge agent (this doc) |
| **Validation** | "Did a reference bean node accept/reject tx X at tip H?" | central (infra doc) |
| **Conclusion** | "What do diffusion/origin/fork analytics infer?" | central (infra doc) |

A central node's *rejection* means "rejected by this validator under this ledger view
at this tip," never "invalid everywhere." The edge never conflates the two.

**No edge validation — by design, not by omission.** The edge never decides whether a
tx is valid and never filters on validity. The primary use case is **network
intelligence**: we want to capture *every* transaction that floods the network —
including malformed, conflicting, expired, double-spending, and outright **adversarial**
ones — so we can later trace **where a bad transaction first entered the public relay
mesh** and how it diffused. A tx a validator would reject is exactly the kind this
system exists to observe. Validity is therefore a *central label* attached to a captured
observation — never a gate on capture, and never computed at the edge.

**Coverage is best-effort, not complete — and that is accepted.** tx-submission is
pull-based with a bounded offer window, so a sentry observes only what its peers *offer*
it; we will never be guaranteed to see every transaction, only as many as we are served.
An adversary can also offer a tx to some peers but not to any of ours. The mitigation is
**wide, provider/ASN-diverse peer fan-out** ([infra §7](bean-sentry-infrastructure.md)),
and every diffusion/origin figure is reported as a *sample* with its coverage caveats —
a first-seen time is an **upper bound** on when a peer knew a tx, never proof of origin.

---

## 1. Why this is cheap to build: the reuse map (grounded in source)

bean already speaks every protocol the sentry needs, and — crucially — already runs
the *tx-pulling, header-following* halves on **connections it dials out**. The sentry
reuses these verbatim and removes the heavy halves.

### 1.1 The keystone: capture is the responder/consumer half of a duplex bean already runs

A Cardano N2N connection is **full-duplex**: one handshake, then *both* ends may run
the full mini-protocol bundle in *both* directions over the same TCP connection
([ADR-0017](../decisions/0017-unified-n2n-diffusion-layer.md)). bean exploits this so a
producer behind NAT diffuses blocks over an *outbound* connection with no inbound
listener. The same property is what lets a sentry **capture** over outbound
connections:

- [`N2nDuplex.start(mux, reader, transactions)`](../../node-diffusion/src/main/java/com/zw3rk/bean/node/relay/N2nDuplex.java)
  — "Direction-agnostic: started identically on an **outbound** connection we dialed
  (the peer pulls our chain over the same TCP connection — NAT-friendly, no inbound
  listener needed)." It starts (a) a mempool **provider** initiator that *pushes* our
  txs, and (b) the **responder bundle**.
- [`N2nResponders.start(...)`](../../node-diffusion/src/main/java/com/zw3rk/bean/node/relay/N2nResponders.java)
  starts `ChainSyncServer` + `BlockFetchServer` (serve our chain), `KeepAliveServer`,
  and **`TxSubmission2Server` + `MempoolTxConsumer`** — the half that *pulls the peer's
  txs into our mempool*.

The sentry runs a **capturing variant of the responder consumer** and **omits the
provider** entirely (see §3). Everything else it needs (chain-sync/block-fetch
*initiators* to follow + fetch) bean already drives in
[`NodeFollower.follow(...)`](../../node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java).

### 1.2 tx-submission is pull-based; the consumer (responder) is the capture seam

TxSubmission2 (mux id 4) is consumer-driven: the **responder** *requests* txids and
bodies; the **initiator** *offers* them. So to capture diffusing transactions the
sentry must run the **responder/consumer** role, which only happens if the handshake
negotiated **InitiatorAndResponder**.

The consumer loop already does exactly what we want, with a clean injection point:

- [`TxSubmission2Server.run()`](../../network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2Server.java)
  — awaits the provider's `MsgInit`, then each round requests a window of txids
  (`MAX_UNACKED = 10`, matching cardano-node's `txSubmissionMaxUnacked`), and for each
  announced txid calls `consumer.hasTx(txId)`; for those it does not "have," it sends
  `RequestTxs` and calls `consumer.receive(tx)` per body. It already enforces the N2N-5
  window/over-reply protocol guards.
- The seam: [`TxConsumer`](../../network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxConsumer.java)
  is a 2-method interface — `boolean hasTx(byte[] txId)` and `void receive(byte[] tx)`.
  [`MempoolTxConsumer`](../../node-app/src/main/java/com/zw3rk/bean/node/relay/MempoolTxConsumer.java)
  is a **14-line** class. The sentry's `CapturingTxConsumer` is a direct mirror (§3.1).

> `hasTx` is invoked **once per announced txid** (the protocol dedup hook), so it is
> also the natural place to emit `tx_id_seen`. Its return value *is* the body-fetch
> policy: return `true` to skip the body (ids-only / already-spooled), `false` to pull
> it.

### 1.3 The complete reuse table

| Capability | Reused from bean | Path | Sentry change |
|---|---|---|---|
| TCP dial + mux | `Mux.connectTcp` / `mux.channel` / `mux.responderChannel` | `network-mux/.../Mux.java` | none |
| SDU framing, mux ids | `MiniProtocolId`, `SduHeader` | `network-mux/.../` | none (HANDSHAKE=0, CHAIN_SYNC=2, BLOCK_FETCH=3, TX_SUBMISSION2=4, KEEP_ALIVE=8, PEER_SHARING=10) |
| N2N handshake | `HandshakeClient.negotiate(ch, magic, initiatorOnly=false)` | `network-protocols/.../handshake/` | call with `initiatorOnly=false` (InitiatorAndResponder) |
| Keep-alive | `KeepAliveClient` / `KeepAliveServer` | `.../keepalive/` | none (periodic probe like `NodeFollower.periodicKeepAlive`) |
| **tx capture** | `TxSubmission2Server` + `TxConsumer` | `.../txsubmission2/` | new `CapturingTxConsumer` |
| header follow | `ChainSyncClient` (findIntersect / requestNext / pipelined) | `.../chainsync/` | drive it for observation, no chain DB |
| body fetch | `BlockFetchClient.fetchRange` | `.../blockfetch/` | policy-gated, no validation/adoption |
| header decode | `BlockHeader.decode` → `headerHash/prevHash/slot/blockNo/bodyHash/isConway` | `.../chainsync/BlockHeader.java` | read-only |
| block view + body hash | `BlockView.decode` → `headerHash/computedBodyHash/raw/bodySegments` | `.../blockfetch/BlockView.java` | edge integrity check (no ledger dep) |
| "serve nothing" responders | `ChainSyncServer`/`BlockFetchServer` over an **empty** `ChainReader` | `.../ChainReader.java` | new `EmptyChainReader` (§3.2) |

**Stripped from the edge build entirely:** ledger rules, UTxO DB, `Mempool`, Plutus/CEK,
block production, consensus/fork-choice, `ChainDb`/`VolatileDb`/`storage`, Mithril,
db-sync, wallet — i.e. everything `node-app` pulls in beyond the network stack.

---

## 2. Module & dependency design — the "lightweight" decision

This is the decision that makes the edge truly cheap. `network-protocols` depends only
on `cbor`, `network-mux`, and `crypto` — **it has no ledger dependency**
(`network-protocols/build.gradle.kts`). `BlockHeader` and `BlockView` (including
`computedBodyHash`) live there. Therefore:

> **The edge agent depends only on `cbor` + `crypto` + `network-mux` + `network-protocols`.
> It never links the ledger.**

Structural *ledger* decode — extracting the tx-id list from a block body
([`ConwayBlockBody`](../../ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayBlockBody.java)),
computing a Cardano tx-id (blake2b-256 of the tx **body**, via
[`ConwayTx.txId(bodyBytes)`](../../ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java)) —
lives in `ledger-conway`. The edge **does not need it**: it ships *raw bytes + content
hashes*, and the central enricher (which can be a full bean node) does the structural
decode. This is not a compromise; it is the "capture first, classify later" principle
made concrete:

| Field | Computed where | Cost / dependency |
|---|---|---|
| `tx_id` (announced) | edge — comes straight off the wire (`ReplyTxIds`) | free |
| `tx_cbor_sha256` (content hash of raw tx) | edge — `MessageDigest`, JDK only | trivial |
| `hash_verified` (blake2b(body) == announced txid) | **central** by default — a *label*, never a filter; an edge flag is a 5-line `cbor`+`crypto` helper (`CborReader.readRawItem` + `Blake2b.hash256`, both already edge deps, byte-identical to `ConwayTx.txId`) | cheap either way |
| `block_hash`, header fields, `computed body hash` | edge — `BlockHeader`/`BlockView`, no ledger dep | cheap |
| `block_cbor_sha256` (content hash of raw block) | edge — `MessageDigest` | trivial |
| `tx_ids[]` inside a block body | **central** enricher — `ConwayBlockBody.decode` | needs `ledger-conway` |

Proposed Gradle modules (added incrementally, like every other bean module in
`settings.gradle.kts`):

```text
sentry-protocol      depends on :network-protocols (→ :cbor :network-mux :crypto). No ledger.
                     Holds CapturingTxConsumer, EmptyChainReader, the sentry follow loop.
sentry-event         protobuf event model + serializers (no bean deps).
sentry-spool         append-only bounded local spool (no bean deps).
sentry-agent         the executable edge binary: config, peer set, wiring, uploader client.
```

Runtime footprint target (per the design intent — cheap, mass-deployable):

```text
1 vCPU · 512 MB–1 GB RAM · ~10 GB disk
outbound TCP to Cardano peers · outbound HTTPS/gRPC to collector
no inbound port (default) · no DB server · no local Kafka/ClickHouse
packaged as a jlink runtime image + container/systemd unit; starts fast, bounded memory.
```

---

## 3. The three small new pieces (everything else is reuse)

### 3.1 `CapturingTxConsumer` — the capture seam (mirror of `MempoolTxConsumer`)

```java
// sentry-protocol. Mirrors MempoolTxConsumer, but observes instead of admitting.
public final class CapturingTxConsumer implements TxConsumer {
  private final SeenCache seen;          // bounded txid -> firstSeen, with TTL (the "seenpool")
  private final SentryEventSink sink;    // spool-backed, non-blocking
  private final CapturePolicy policy;    // ids-only | bodies-new-local | bodies-sampled | ...
  private final PeerContext peer;        // connection_id, peer_id_hmac, region/asn

  @Override public boolean hasTx(byte[] txId) {
    boolean firstHere = seen.recordAnnouncement(txId);     // dedup + first-seen
    sink.publish(txIdSeen(peer, txId, /*announced size from ReplyTxIds*/, nowWall(), nowMono()));
    // Return TRUE to skip the body (don't request). bodies-new-local: request only if unseen body.
    return !policy.shouldFetchBody(txId, firstHere);
  }

  @Override public void receive(byte[] tx) {              // inner standalone Conway tx CBOR
    byte[] sha = sha256(tx);                              // content hash of raw bytes (JDK only)
    String ref = sink.publishRawObject(RawKind.TX, sha, tx);   // spool raw bytes verbatim
    sink.publish(txBodySeen(peer, /*announced txId*/, sha, tx.length, ref, nowWall()));
    // NO decode. NO validation. NO filtering. NO mempool.admit. NO re-provide. Capture only.
    // Never throws: malformed/adversarial bytes are spooled like any other (that is the point).
  }
}
```

Note the **non-contamination** invariant baked into the type: there is no path from
`receive` back onto the wire. Contrast `MempoolTxConsumer.receive` which calls
`mempool.admit(tx)` (validate + hold + later re-diffuse). The sentry has no mempool and
no provider, so a captured tx physically cannot be re-emitted.

**Capture is exhaustive and decode-tolerant.** `receive` spools the *raw* bytes and never
decodes, validates, or filters — so a malformed, truncated, conflicting, or adversarial
tx is captured exactly like a valid one (those are the transactions whose origin we most
want to trace, §0). It must **never throw** on bad input: a thrown exception would abort
the `TxSubmission2Server` loop and tear the connection down (mux is all-or-nothing),
dropping both ongoing capture *and* the adversarial sample. Any structural status is a
later *central* label (`decode_status`), never an edge gate. The same applies to
`tx_id_seen`: it is emitted for **every** announced txid (the per-announcement `hasTx`
hook), so the dedup that the body-fetch policy performs never suppresses an *observation*
— it only avoids re-downloading a *body*.

### 3.2 `EmptyChainReader` — answer the peer's initiators without serving a chain

Because we negotiate InitiatorAndResponder, the peer may run *its* ChainSync/BlockFetch
initiators against *our* responders. We have no chain, but we must answer correctly so
the peer keeps us as a healthy connection. [`ChainReader`](../../network-protocols/src/main/java/com/zw3rk/bean/network/protocols/ChainReader.java)
is small — an empty implementation reports an origin tip, finds no intersection, serves
no blocks, and blocks `awaitNextHeader` until timeout:

```java
public final class EmptyChainReader implements ChainReader {
  public Tip tip() { return new Tip(Point.ORIGIN, 0); }
  public Optional<Point> findIntersect(List<Point> pts) { return Optional.empty(); }
  public Optional<ServedHeader> nextHeader(Point cursor) { return Optional.empty(); }
  public Optional<byte[]> block(Point point) { return Optional.empty(); }
  // awaitNextHeader uses the interface default (polls nextHeader → always empty → times out).
}
```

> **Decision: serve-minimal** (not serve-nothing). We run the real
> `ChainSyncServer`/`BlockFetchServer` over `EmptyChainReader`. Serve-nothing leaves the
> peer's ChainSync/BlockFetch initiators unanswered until they hit their response
> timeout; the mux is all-or-nothing, so the peer then tears the whole bearer down —
> killing tx capture and forcing reconnect churn (bean's mux is a single ingress thread
> with per-channel reassembly buffers, `MiniProtocolId`/`MuxChannel.ingressCapFor`; an
> undrained responder channel is actively harmful, not merely impolite). Serve-minimal
> keeps every responder channel drained and answers correctly (intersect-not-found /
> RollBackward-to-origin / `MsgAwaitReply` long-poll; BlockFetch `NoBlocks`), so no
> protocol error occurs.
>
> The residual risk is **policy, not protocol**: a peer's peer-selection governor may
> demote us hot→warm for never delivering blocks (which stops tx pushes on that link).
> We measure it directly — per-peer **hot-duration**, demotion, and disconnect rate.
>
> **Future enhancement, gated on measured demotion — `ProxyChainReader`.** If demotion
> proves frequent, a sentry serves a *real, bounded, recent* chain window instead of an
> empty one — streamed from the **central bean node**, which already follows the network
> and already serves whole followed blocks over **N2C `LocalChainSync`** (mux id 5,
> shipped M4.4). The sentry consumes that stream, caches a small recent window (not the
> full chain — it stays lightweight), and re-serves it over its N2N
> `ChainSyncServer`/`BlockFetchServer`. It now delivers real headers/blocks, so peers
> keep it hot. This serves *blocks the network already has* — it does **not** propagate
> transactions, so the tx-diffusion/origin signal is untouched (the contamination rule
> is tx-specific, §4.3). Do not build it pre-emptively.

### 3.3 `SentryFollower` — the per-connection capture loop (trimmed `NodeFollower`)

A capturing trim of [`NodeFollower.follow`](../../node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java):
same dial → handshake → keep-alive → pipelined chain-sync skeleton, but with
observation in place of storage/validation/adoption.

```text
SentryFollower.run(peer, magic, policy, sink):
  Mux mux = Mux.connectTcp(peer.host, peer.port, timeout)
  HandshakeClient.negotiate(mux.channel(HANDSHAKE), magic, /*initiatorOnly=*/ false)  // MUST be false
  emit peer_handshake_complete(negotiatedVersion, ...)
  start virtual thread: periodic KeepAliveClient.probe  (stay healthy through long captures)

  // Capturing responder bundle (the capture half). NO provider initiator (non-propagation).
  start ChainSyncServer(mux.responderChannel(CHAIN_SYNC),  new EmptyChainReader())
  start BlockFetchServer(mux.responderChannel(BLOCK_FETCH), new EmptyChainReader())
  start KeepAliveServer(mux.responderChannel(KEEP_ALIVE))
  start TxSubmission2Server(mux.responderChannel(TX_SUBMISSION2), new CapturingTxConsumer(...))  // ← tx capture

  // Header-follow initiator (the header-capture half).
  ChainSyncClient cs = new ChainSyncClient(mux.channel(CHAIN_SYNC))
  BlockFetchClient bf = new BlockFetchClient(mux.channel(BLOCK_FETCH))
  cs.findIntersect([ peerTip | central-anchor | ORIGIN ])     // position at the live edge, not genesis
  loop while running:
     msg = cs.requestNext()            // (pipelined variant available: sendRequestNext/receiveNext)
     on RollForward h:  BlockHeader bh = BlockHeader.decode(h.header())
                        emit block_header_seen(bh.headerHash, bh.prevHash, bh.slot, bh.blockNo, bh.bodyHash, peer)
                        if blockPolicy.shouldFetch(bh):  raw = bf.fetchRange(point(bh), point(bh))[0]
                                                         BlockView v = BlockView.decode(raw)  // edge integrity, no ledger dep
                                                         sha = sha256(raw); ref = sink.publishRawObject(BLOCK, sha, raw)
                                                         emit block_body_seen(bh.headerHash, sha, v.bodyHashOk, raw.length, ref, peer)
     on RollBackward p: emit peer_chain_rollback(p, prevTip, peer)
  on disconnect: emit peer_disconnected; reconnect with backoff (mirrors NodeFollower)
```

No `ChainDb`, no `BlockSink`, no `BlockValidator`, no `HeaderMonitor`, no batching for
storage — just observe-and-emit. A bounded per-peer recent-header ring buffer + the
seen-cache are the *only* state.

---

## 4. Capture policies (cost & contamination control)

### 4.1 Body-fetch policy (drives `CapturingTxConsumer.hasTx` return value)

```text
ids-only          : hasTx always returns true → never request bodies. (cheapest)
bodies-new-local  : request body iff this sensor hasn't spooled it yet. (default)
bodies-sampled    : request iff hash(txid) ∈ sample window. (statistical bodies)
bodies-aggressive : request every announced body, subject to rate limits. (regional only)
```

### 4.2 Block-body fetch policy (drives `SentryFollower` block-fetch)

```text
headers-only      : never fetch bodies. (light-id)
body-first-peer   : fetch each new block from the first peer to announce it. (light-body default)
body-all-competing: also fetch competing-branch bodies in the recent fork window. (fork capture)
body-aggressive   : fetch every body learned, rate-limited. (regional)
```

### 4.3 Non-propagation (safety-critical, enforced in code not just config)

The default agent MUST NOT become a transaction accelerator:

```text
do NOT start TxSubmission2Client / MempoolTxProvider (no tx push)   ← simply not wired
do NOT advertise/serve captured txs (EmptyChainReader serves nothing, no mempool to draw from)
do NOT re-submit captured txs anywhere
respond minimally/empty to a peer's inventory requests
```

An opt-in, clearly-labelled `relay-partner-mode` may later serve data for consenting
partners, but it is a separate profile, never the default.

> The non-propagation rule is **transaction-specific** — it protects the diffusion/origin
> signal we measure. Serving recent *blocks* (the future `ProxyChainReader`, §3.2) does
> not propagate transactions and does not distort that signal, so it is permitted under
> measured demotion. Capturing remains exhaustive (incl. invalid/adversarial txs, §0);
> non-propagation governs only what we *emit*, never what we *observe*.

---

## 5. Edge profiles (cost tiers; lightweight-first)

We ship the lightweight profiles first; `full-backed` is a *separate, later* deployment
that pairs the agent with a real bean node and is **not** part of this milestone set.

```text
light-id      : ids-only + headers-only. Maximal coverage, minimal bandwidth (<5 GB/mo).
light-body    : bodies-new-local + body-first-peer + body-all-competing. THE DEFAULT (10–50 GB/mo).
regional-body : bodies-aggressive + body-aggressive, bigger spool. A few per region (50–300 GB/mo).
full-backed   : agent + local bean node for accept/reject calibration. Separate profile, infra doc.
```

---

## 6. Event model (edge → central)

A single protobuf envelope; payloads are a `oneof`. (Full schema is shared with the
central pipeline — see [infra doc §event model](bean-sentry-infrastructure.md).) The
edge-relevant essentials:

```protobuf
message SentryEvent {
  uint32 schema_version = 1;
  string event_id = 2;            // uuid, idempotency key
  string sensor_id = 3;
  string sensor_boot_id = 4;
  uint64 event_seq = 5;           // per-sensor monotonic, gap-detectable
  string event_kind = 6;
  uint64 observed_at_unix_nanos = 7;       // cross-sensor comparison (± clock_error)
  uint64 observed_at_monotonic_nanos = 8;  // same-sensor ordering
  uint32 clock_error_bound_micros = 9;
  string connection_id = 10;
  string peer_id_hmac = 11;       // HMAC(daily_secret, ip:port:magic) — never raw IP by default
  string peer_hmac_key_id = 12;
  string network = 13;            // the network TAG (analytics partition key): preview/preprod/mainnet/leios/…
  uint64 network_magic = 14;      // the handshake magic (the protocol id)
  string capture_profile = 15; string agent_version = 16;
  oneof payload {
    TxIdSeen tx_id_seen = 100; TxBodySeen tx_body_seen = 101;
    BlockHeaderSeen block_header_seen = 102; BlockBodySeen block_body_seen = 103;
    PeerEvent peer_event = 104; ChainRollback chain_rollback = 105; SensorHealth sensor_health = 106;
  }
}
```

Raw tx/block CBOR is stored **once by content hash** and referenced (`raw_object_key`);
events never inline large payloads.

**Multi-network by design.** The fleet can collect from *any* network at once — the three
well-known ones plus leios, devnets, or any future tag. An agent's network is a free-form
**tag** (the partition key) paired with its handshake **magic** (`network` config; for a custom
network set `network.magic` too — `Network.resolve`). Every event is stamped with both, so a
single shared central store keeps networks cleanly separated: ClickHouse partitions/sorts by
`network`, and the fork-tracker keeps a **separate block DAG per network tag** (blocks from
different networks must never share a tree). The implemented envelope is CBOR, not protobuf
(`SentryEventCodec`; the deviation is recorded in the infra doc) — the field set above is the
contract either way.

### 6.1 Local edge state (small, bounded)

```text
seen-cache      : txid -> (firstSeen, firstPeer), TTL ~ hours.       (dedup + first-seen)
tx-body-cache   : txid -> (sha256, size, spool-ref), until upload-ack.
header-ring     : per-peer recent headers (fork window only).
peer-state      : connection_id/peer_hmac -> protocol counters, current tip.
spool           : append-only segments on disk (see §6.2).
```

### 6.2 Spool + backpressure (never block the protocol thread on upload)

```text
protocol thread  → enqueue to a bounded in-memory queue → return immediately
spool writer     → drains queue → append-only segments, per-event checksum, zstd
uploader         → batches segments → gRPC/mTLS → durable ack → delete acked segments

Under pressure (queue full), drop in this order, NEVER dropping ids/headers first:
  9 debug logs → 8 raw block CBOR → 7 raw tx CBOR → 6 block_body meta → 5 tx_body meta
  → 4 rollback → 3 block_header_seen → 2 tx_id_seen → 1 peer events
Emit sensor_degraded; reduce body-request rate; shed low-value peers if needed.
```

This mirrors bean's own "capture timestamps before scheduling noise, survive the
collector outage via local spool" intent and keeps the agent honest under load.

---

## 7. Time discipline (diffusion is mostly a clock problem)

```text
chrony with multiple sources; report ntp offset + error bound every ~10 s in SensorHealth.
Every event carries: observed_at_unix_nanos, observed_at_monotonic_nanos, clock_error_bound_micros.
Timestamp at the EARLIEST honest point: when the mini-protocol message is decoded
  (TxConsumer.hasTx / receive, ChainSyncClient reply) — not after analytics-side joins.
Analytics rule: if two sensors' times overlap within their error bounds, order is "uncertain".
```

The mux SDU header carries a sender-side transmission-time field
([`SduHeader`](../../network-mux/src/main/java/com/zw3rk/bean/network/mux/SduHeader.java),
lower 32 bits of a monotonic µs clock) — store it as a **diagnostic only**, never as
comparable wall-clock.

---

## 8. Staged build plan with passing gates

Each stage is independently shippable and gated like every other bean milestone:
**red→green, positive + negative tests, and (from S2) a live cross-check against a
stock node or a bean full node.** A stage is not "done" until its gate is green.

> **Status — all stages S0–S6 implemented + tested** (deterministic loopback/real-socket
> tests in `sentry-*/src/test`). The one gate deferred to a live network is the S2 *live*
> cross-check (overlap with a stock node's mempool) and S3's Koios/bean tip cross-check —
> these belong in `integrationTest` against a reachable relay; the deterministic
> equivalents (capture every offered tx incl. malformed; capture the real Conway-block
> fixture with a verified body hash) are green in CI.

### S0 — Skeleton: event schema + spool + uploader stub (no network)
**Deliver:** `sentry-event` protobuf + serializers; `sentry-spool` append-only segments;
a stub uploader; `SentryEventSink` (spool-backed) + non-blocking enqueue.
**Gate:**
- A synthetic producer publishes 10⁶ `tx_id_seen` through the sink; all land in the
  spool, are uploaded by the stub, and acked segments are deleted.
- (−) crash mid-write → on restart the spool recovers, no torn record (checksums catch it).
- (−) spool at capacity → drop order obeys §6.2 (ids/headers preserved; raw bodies shed first).

### S1 — Connect: outbound handshake (InitiatorAndResponder) + keep-alive
**Deliver:** `SentryFollower` connect path reusing `Mux.connectTcp` + `HandshakeClient` +
`KeepAliveClient`; `peer_handshake_complete` / `peer_disconnected` events; reconnect backoff.
**Gate:**
- Against **live Preview**, the agent completes the N2N handshake advertising
  `initiatorOnly=false`, round-trips keep-alive, and stays connected ≥ 5 min across
  periodic probes (mirrors `NodeFollower.periodicKeepAlive`).
- Assert the negotiated `VersionData` is InitiatorAndResponder (so peers will push txs).
- (−) wrong network magic → handshake refused, clean error, reconnect loop intact.

### S2 — **Tx capture** (the headline; the highest-value milestone)
**Deliver:** `CapturingTxConsumer`; wire `TxSubmission2Server` on the responder channel;
`EmptyChainReader` + `ChainSyncServer`/`BlockFetchServer`/`KeepAliveServer` so the duplex
is healthy; `bodies-new-local` body policy; raw-tx spooling.
**Gate:**
- Against live Preview/mainnet, the agent emits `tx_id_seen` for announced txids and (by
  policy) `tx_body_seen` with raw CBOR spooled.
- **Cross-check:** run a bean full node (or `cardano-cli query tx-mempool`) on the same
  network; the set of txids the sentry captures over a window must substantially overlap
  what the network is diffusing (we expect the sentry to see a *superset* incl.
  dropped/expired txs — so overlap, not equality).
- **Non-contamination gate (enforced test):** with a scripted peer, prove the agent
  (a) never sends `RequestTxs` beyond policy, (b) never sends `ReplyTxIds`/`ReplyTxs`
  (no provider), (c) opens no inbound service, (d) re-submits nothing. This test is a
  permanent regression guard.

### S3 — Header capture (chain-sync follow, no chain DB)
**Deliver:** the `SentryFollower` chain-sync follow loop (`findIntersect` at the live
edge + `requestNext`); `block_header_seen` + `peer_chain_rollback`; per-peer header ring.
**Gate:**
- Following N≥3 peers, emit `block_header_seen` whose `block_hash/slot/block_no` match a
  bean full node (or Koios) for the same tip; capture ≥1 real `peer_chain_rollback`
  (or a synthetic-peer rollback in tests).
- Assert **no** `ChainDb`/`storage`/`ledger` symbol is referenced by `sentry-agent`
  (a build-time dependency-fence test — proves the "no ledger" claim §2).

### S4 — Block-body capture (block-fetch by policy)
**Deliver:** policy-gated `BlockFetchClient.fetchRange`; `BlockView.decode` edge
integrity check (`computedBodyHash == header.bodyHash`, no ledger dep); raw-block spool;
`block_body_seen`.
**Gate:**
- `body-first-peer` fetches bodies; `block_body_seen` carries `block_cbor_sha256` + an
  edge-verified body-hash flag; central can retrieve the raw block by key and decode it
  (tx-id extraction is central, §2).
- (−) a peer serving a body that mis-hashes its header is flagged (`bodyHashOk=false`),
  not silently trusted.

### S5 — Central handoff (real uploader; bridges to the infra doc)
**Deliver:** gRPC/mTLS `bean-sentry-ingest` client; batched protobuf + raw-object upload;
durable ack + per-sensor sequence; offline-survival via spool.
**Gate:**
- One real edge node ships to one central ingest; events land in the store; raw objects
  land in object storage; killing the collector for N minutes loses **zero** events
  (spool replays on recovery).

### S6 — Small fleet + politeness + central peer assignment
**Deliver:** signed config bundle (`sensor_id`, profile, peer list, rate/connection
budgets); connection-budget + back-off enforcement; 3–5 nodes across distinct providers.
**Gate:**
- The fleet holds K outbound peers each from a central/static list, respects per-peer
  budgets, backs off on errors/timeouts, and a basic diffusion waterfall is visible
  centrally for the same tx across ≥3 vantage points.

> `full-backed` calibration sensors and the full analytics surface (fork tracker,
> validator adapter, diffusion percentiles, dashboards) are **out of scope here** and
> live in the [infrastructure doc](bean-sentry-infrastructure.md).

---

## 9. Decisions & remaining open questions

**Decided:**

1. **Serve-minimal** (§3.2). Run real chain responders over `EmptyChainReader`; measure
   per-peer hot-duration/demotion. If demotion is frequent, add `ProxyChainReader` —
   serve a bounded recent chain streamed from the central bean's N2C `LocalChainSync`
   (mux id 5). *Block* proxying only, never tx propagation; not built pre-emptively.
2. **No edge validation; central txid verification.** The edge never validates or filters
   — we capture *all* txs, including adversarial ones, for origin tracing (§0). The
   consumer is decode-tolerant and never throws (§3.1). `hash_verified` is a central
   *label* by default; an edge verifier is a cheap 5-line `cbor`+`crypto` flag
   (`readRawItem`+`Blake2b`) to enable only if the measured mismatch rate warrants early
   detection. Verification never drops a tx — a mismatch is itself an intelligence signal.

3. **Peer discovery — P2P via PeerSharing (implemented).** The agent seeds a `PeerPool`
   from the configured bootstrap peers, then **discovers more sentry-peers over the
   network**: the follower advertises PeerSharing in the handshake (`peerSharing=1`) and,
   when the peer also enables it, periodically requests addresses over the PeerSharing
   mini-protocol (mux id 10), feeding them back into the pool; a governor maintains up to
   `target.peers` concurrent followers, so a single seed bootstraps a whole follow set. It
   answers peers' own address requests with an empty list (serve-minimal). Central
   allocation (infra doc) remains the option for *diversity control* (avoiding the whole
   fleet hammering the same relays) — layered on top, not instead of, P2P discovery.

**Still open:**

4. **Codec extraction (nice-to-have).** If we ever want block-tx-id extraction at the
   edge without `ledger-conway`, extract the structural CBOR decoders into a codec leaf.
   Not needed for the lightweight MVP (central does it).

---

## 10. Testing strategy

- **Protocol (positive + negative):** golden CBOR fixtures for handshake / tx-submission /
  chain-sync / block-fetch (port from bean's existing vectors + `cddl/specs` conformance;
  `testkit`'s `CddlSupport` is available); mux frame round-trips; tx-submission
  state-machine + window-guard tests (reuse the N2N-5 guards already in
  `TxSubmission2Server`).
- **Fault:** collector offline, spool full, clock skew, peer disconnect storm, malformed
  CBOR, oversized tx, version mismatch, slow peer, body-request timeout, disk-write fail.
- **Non-contamination (permanent regression, §8/S2):** the agent never re-advertises,
  serves, or re-submits; opens no unexpected inbound service.
- **Load:** synthetic peers at high txid rate + body bursts; assert bounded memory,
  spool backpressure ordering, and no event loss up to the configured drop policy.

---

## 11. Grounding (files read to write this design)

`network-mux/.../{Mux,MiniProtocolId,SduHeader}.java`;
`network-protocols/.../txsubmission2/{TxSubmission2,TxSubmission2Server,TxConsumer,TxProvider}.java`,
`.../chainsync/{ChainSyncClient,BlockHeader}.java`, `.../blockfetch/{BlockFetchClient,BlockView}.java`,
`.../handshake/{HandshakeClient,VersionData}.java`, `.../ChainReader.java`, `.../Tip.java`;
`node-app/.../node/relay/{N2nDuplex,N2nResponders,MempoolTxConsumer,MempoolTxProvider}.java`,
`.../node/NodeFollower.java`; `network-protocols/build.gradle.kts`, `node-app/build.gradle.kts`,
`ledger-conway/.../{ConwayTx,ConwayBlockBody}.java`; `lode/decisions/0017-unified-n2n-diffusion-layer.md`.

Source for the requirements: a design discussion ("Global Cardano Mempool Capture")
distilled into this bean-specific, source-grounded plan.
