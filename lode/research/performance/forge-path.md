---
type: Research
title: "Forge path: timing, block diffusion, and the mempool"
---

# Forge path: timing, block diffusion, and the mempool

What happens from "we are slot leader" to "the block is on the network", why the
per-stage forge timings look the way they do, and how a forged block (and the
transactions in it) actually propagate. File:line references are against the tree
at the time of writing; treat them as anchors, not guarantees.

The forge writes `forge-metrics.csv` (per-forge stage timings) and
`forge-diffusion.csv` (per-block announce + pull times); `make forge-graph`
renders both into `reports/bean-real-forges.pdf`.

---

## 1. The call chain (one latency band per layer)

```
ProducerService loop        — dedicated PLATFORM thread, waits for the slot boundary   → wake
 └ BlockProducer.produce      — nonce fold + σ snapshot + mempool snapshot              → sigma, residual
    └ ForgeService.tick        — once-per-slot guard
       └ ForgeLoop.forgeSlot    — VRF eval, KES sign, body assembly, encode              → vrf, kes, enc
          └ ChainDb.addBlock     — extend volatile fragment; settle oldest to disk        → append
             └ ImmutableDb.append → Segment.append → channel.force(false)                 ← the fsync
```

`total = wake + work`, `work = sigma + vrf + kes + enc + append + residual`
(`ProducerService.java` header `:68-70`, row `:79-106`).

---

## 2. Why `wake` and `append` dominate

Every CPU/in-memory stage is sub-millisecond. The two dominant stages are the
forge's only two waits on something **off the CPU**.

### `wake` (~1–4 ms) — the OS scheduler
`wake = now − slotClock.startOf(slot)`, with `now` captured at the **top of the
loop iteration before any work** (`ProducerService.java:268` vs `:293`). It is
pure wakeup lateness, no forge work.

The producer runs on a **dedicated platform thread, not a virtual thread**
(`ProducerService.java:248-259`): on a VT the slot-boundary unpark queued behind
bean's hundreds of other VTs (peers × ChainSync/BlockFetch/KeepAlive) and woke
**~57 ms late under load — 47% of forge latency**. A platform thread is
OS-scheduled, so `Thread.sleep(until boundary)` wakes within timer granularity
(~1–5 ms). The residual is irreducible from user space — it shrinks only by
busy-spinning (`--forge-spin-to-boundary`, §6).

### `append` (~4.4 ms steady state) — a synchronous disk fsync
`append` times `ChainDb.addBlock()` (`ChainDb.java:84`, `synchronized`). It is
mostly in-memory (push to the `recent` deque + two index maps, `tipVersion++`,
`notifyAll()`). The cost is the **settlement loop** (`ChainDb.java:99-105`):

```java
while (recent.size() > k) {            // k = SECURITY_PARAM_K = 2160 (FullNodeMain.java:94,201)
  StoredBlock settled = recent.removeFirst();
  immutable.append(settled…);          // ImmutableDb.append(fsync=true) → Segment.channel.force(false)
}
```

Once the chain is past `k = 2160` blocks, `recent` is permanently full, so **every
`addBlock` settles exactly one block with exactly one `fsync`** (`Segment.java:221`,
`channel.force(false)`). That fsync — a round-trip to stable storage — is the
multi-ms cost; the surrounding bookkeeping is sub-µs. **The fsync runs under the
`ChainDb` monitor** (it is nested inside the `synchronized addBlock`), so a
concurrent forward `addBlock` blocks on it (settled reads do not — they take the
monitor only for the in-memory lookup, STOR-6, `ChainDb.java:279-286`).

> Before the chain reaches k+1 blocks (fresh snapshot), the settlement loop never
> runs, so `append` is sub-ms. The ~4.4 ms appears only once the volatile window
> is full. (This is why, right after a re-snapshot, `append_ms ≈ 0.02 ms` until
> ~k blocks have been adopted; see catchup-oom-rca.md for the re-snapshot context.)

### The crypto/codec stages are sub-ms
`vrf` (one VRF eval + threshold test, `ForgeLoop.java:194-200`), `kes` (KES sign of
the header_body + body assembly, `:200-254`; the one-time ~30 ms key catch-up is
pre-paid off-path by `warmKesKey`, `:333-342`), `enc` (Blake2b-256 + ns8 wrap +
`[7,conway]` envelope, `:255-280`), `sigma` (σ lookup, `ProducerService.java:206-212`),
`residual` (nonce fold + mempool snapshot). All in-memory CPU work on a few KB.

**The clean split:** optimizing crypto or CBOR moves nothing; `wake` shrinks only
by busy-spinning, `append` only by relaxing the per-block fsync (§7).

---

## 3. Block diffusion — a pull protocol (announce + pull)

bean **never pushes a block**. Both phases are bean *responding* to a peer's
pending request; the forge's only role is the `notifyAll()` that wakes peers
already parked waiting. `DiffusionTracker` (`node-app/.../DiffusionTracker.java`)
records, per forged block, the first `announce_ms` (forge → first roll-forward)
and the first ≤10 pull times.

### Announce — the ChainSync responder (`RollForward`)
The ChainSync server is request/await-based (`ChainSyncResponder.handleNext`,
`:106-130`):
- A caught-up peer has sent `MsgRequestNext`; with no next header the server sends
  `MsgAwaitReply` and **parks** in `awaitNextHeader` → `ChainDbChainReader.awaitNextHeader`
  (`:90-105`) → `ChainDb.awaitTipChange` (`ChainDb.java:127-141`), a `synchronized
  wait()` on the instance monitor. No polling.
- The forge's `ChainDb.addBlock` does `tipVersion++; notifyAll()` (`ChainDb.java:106-107`)
  — **releasing every parked responder at once**. Each re-checks `tipVersion`,
  reads the new header, sends `MsgRollForward`, then calls `onServedForward`
  (`ChainSyncResponder.java:129`) → `LoggingChainReader.onServedForward:108` →
  `DiffusionTracker.onAnnounce`.

**Therefore `announce_ms ≈ 0` iff a peer was parked-and-awaiting at the forge
instant** (the wake is synchronous with the append's `notifyAll`, no round-trip).
If none was parked, no announce fires from the wake; it's recorded only if a peer
later requests up to that header — a **large** `announce_ms`, or **blank** (NaN) if
none does within the 30 s settle. (The 773 ms / blank announces seen during the
mid-2026-06 degraded window were exactly this: churning relays, none parked.)

### Pull — the BlockFetch responder (`RequestRange`)
The peer's BlockFetch initiator then sends `MsgRequestRange`; bean answers
`MsgStartBatch → MsgBlock(…) → MsgBatchDone` (`BlockFetchServer.serveRange:65-87`),
one `MsgBlock` per `reader.block()`, each firing `DiffusionTracker.onPull`
(`LoggingChainReader:118`). `n_pulls` = how many peers fetched the body.

### Duplex fan-out — inbound *and* outbound peers
A producer that dials out (NAT-friendly) must still serve its chain back. The
keystone is the handshake declaring **`InitiatorAndResponder`** (`initiatorOnly=false`,
`MultiPeerFollower.java:159`); declare initiator-only and the relay is told we don't
serve and never ChainSyncs our forged blocks back ("0 outbound pulls" bug, DIFF-1).
`N2nDuplex`/`N2nResponders` then run the **same** `ChainSyncServer`/`BlockFetchServer`
on the outbound connection's **responder** channels (mux M-bit routing), over the
**one shared `ChainDb`**. Inbound peers get the mirror via `RelayServer`
(`:288-298`, wired `FullNodeMain.java:452-460`). So one `notifyAll()` wakes every
parked responder on every connection, both directions; per-connection
`LoggingChainReader`s funnel all announce/pull events into one `DiffusionTracker`.

### → Landing
The decisive quantity is **how many peers are parked-and-ready at the forge
instant**: `announce ≈ 0` confirms the fast path engaged, and `n_pulls` is a direct
proxy for how many peers fanned the block onward in time. **2–4 pulls → landed;
0–1 (or blank announce) → orphan** (a thin or just-reconnected peer set; a
competitor out-propagates us). This is the #38 adoption-latency mechanism, in terms
of peer-readiness.

### Consumer observability (#48) — measuring the fan-in directly
Until #48 the parked-and-ready quantity above was only *inferred* (from `announce ≈ 0`
on the blocks we happened to forge). `ConsumerRegistry`
(`node-app/.../ConsumerRegistry.java`) now measures it directly, as a first-class
view of diffusion **fan-in** — who consumes our chain, how often, and how many were
ready when we forged. Observability only; it changes no diffusion behaviour.

- **Keyed by connection/session id, never by IP.** Our node is reached over a reverse
  `ssh -R` forward, so *every* inbound peer terminates on `127.0.0.1` — the source IP
  cannot tell consumers apart (`RelayServer` already collapses the per-IP cap for
  loopback for the same reason, `:376-390`). The key is the per-connection peer label
  (`inbound:<remoteSocketAddress>` / `outbound:<address>`), whose ephemeral port keeps
  two tunnelled peers distinct.
- **Lifecycle.** A consumer is registered when a connection handshakes and starts
  serving, unregistered when it drops — on **both** serve paths: inbound via
  `RelayServer`'s new `onPeerConnected`/`onPeerDisconnected` callbacks, outbound via
  `MultiPeerFollower.tcpFactory` (register on handshake, unregister on session close).
- **Per-consumer signal.** The same `ChainReader` hook seam used for the announce
  (`onServedForward`) is extended with `onRequestNext` (every `MsgRequestNext` — the
  *poll cadence*, previously unrecorded) and `onAwaitTip`/`onTipAvailable` (bracketing
  the caught-up park in `ChainSyncResponder.awaitNextHeader`), driven into the registry
  by the per-connection `LoggingChainReader`. Each consumer carries: `connectedAt`,
  `lastRequestNextAt` + RequestNext count/interval, `parked` (at our tip), `blocksServed`,
  `lastServedSlot`.
- **Forge-time readiness.** `DiffusionTracker.register` (called from
  `ProducerWiring.onForged`) samples `ConsumerRegistry.parkedAtTipCount()` **at the
  forge instant** and writes it as the new trailing `ready_consumers` column on
  `forge-diffusion.csv` (appended at the end so older rows / the live producer until
  redeployed still parse; `forge-metrics.R` reads it tolerantly and annotates each forge
  row `rdy=N`). This turns the "decisive quantity" above into a recorded number: an
  orphan with `rdy=0` is the fan-in bottleneck (nobody was parked to pull it); an orphan
  with `rdy>0` but 0 pulls points elsewhere (we lost the propagation race despite ready
  consumers).
- **Live heartbeat.** `ConsumerSummaryLogger` logs a throttled (~30 s) line —
  `consumers=N parked=P fetched-last-window=F median RequestNext interval=…` —
  the live counterpart to the CSV. `fetched-last-window` is a delta of the registry's
  monotonic `totalBlocksServed()` (survives connect/disconnect churn, never negative).

This **measures** the suspected propagation bottleneck (how thin / how parked the
consumer set is); it is not itself a fix.

---

## 4. The mempool — feeding the forge, and tx diffusion

The shared `synchronized` `Mempool` (`ledger-conway/.../Mempool.java`) is the hub:
ingress from N2C `LocalTxSubmission` and N2N `TxSubmission2`; egress to the forge
(block body) and `TxSubmission2` (to peers).

### Body assembly
At each led slot, `pendingTxs.get()` = `mempool.snapshot()` (a copy of `accepted`
in **arrival order**); `BlockForge.body` (`:88-119`) splices each tx's **preserved
raw CBOR** into the four Conway body segments byte-for-byte (so a stock node adopts
bean's block bit-identically — the M3.5 gate). This runs **inside the timed `kes`
stage** (between `tVrf` and `tSign`); the `snapshot()` copy itself runs in
`ForgeService.tick` and lands in `residual`.

> **Gap worth knowing:** there is **no forge-time block-body-size or Plutus
> ex-unit/budget cap** — the forge inlines the *entire* mempool snapshot. The only
> bounds are per-tx (1 MiB) and whole-mempool admission caps. Conformance is held
> indirectly by `MempoolPruneBlockSink` keeping the mempool small (pruning on every
> adopted block), not by a forge-time budget. The over-stuffing failure mode (a
> 177-tx block where the network carried 2 → orphaned) is documented in
> `MempoolPruneBlockSink.java:36-37`. Harmless on a near-empty preview mempool; a
> real gap for a busy chain.

### Tx diffusion (TxSubmission2, mux id 4 — also pull-based)
bean is **both** provider and consumer on the same duplex connection:
- **Provider/initiator** (`TxSubmission2Client` ← `MempoolTxProvider`): announces
  mempool txids on the peer's `RequestTxIds`, serves bodies on `RequestTxs`. On an
  empty mempool it **holds the blocking reply open** on `Mempool.awaitChange`.
- **Consumer/responder** (`TxSubmission2Server` → `MempoolTxConsumer`): pulls the
  peer's txids/bodies into `mempool.admit`.

A tx admitted by any route calls `mempool.notifyAll()`, which **immediately,
event-driven** wakes the held provider → announces the txid → peer pulls the body.
The same `awaitChange/notifyAll` pattern as ChainSync's tip-follow.

### Tx lifecycle
submit (N2C `LocalTxSubmission` or N2N push) → `Mempool.admit` (size gate → decode
keeping raw bytes → txid dedup → byte budget → validate once → `store` + `notifyAll`)
→ **diffuse** (TxSubmission2 to every duplex peer) → **forge** (spliced into the
next led block) → **drain** (`mempool.remove(includedTxIds)` so it isn't re-forged,
`ProducerWiring.java:452-463`) → **block diffuses** (§3) → **prune** when bean adopts
*another* node's block (`MempoolPruneBlockSink`: advance slot, remove confirmed
txids, `revalidate` the rest against the now-current UTxO).

---

## 5. Per-peer protocol suite (N2N) + KeepAlive

For each connection, bean runs both roles over one mux (M-bit routes initiator vs
responder channels — `Mux.java:248-261`):

| Proto | id | bean's role |
|---|---|---|
| Handshake | 0 | initiator (negotiates `InitiatorAndResponder`) |
| ChainSync | 2 | initiator (drives *its* fork choice) + responder (serves our chain) |
| BlockFetch | 3 | initiator (fetch bodies) + responder (serve our blocks) |
| TxSubmission2 | 4 | initiator=provider (push our mempool) + responder=consumer (pull peer's txs) |
| KeepAlive | 8 | initiator (probe every 20 s) + responder (echo) |
| PeerSharing | 10 | responder, inbound only |

ChainSync/BlockFetch/KeepAlive **initiators** are driven by the follow loop (they
select bean's own chain); the **responder** halves + the TxSubmission2 provider are
the `N2nDuplex` bundle. Inbound connections (`RelayServer`) are the mirror.
**KeepAlive** is a separate mini-protocol with its own timer — bean probes outbound
peers every 20 s and echoes inbound probes so a relay's ~60–97 s liveness timer is
satisfied and it doesn't reset bean mid-catch-up. (Losing it is one way the peer set
thins → fewer parked-ready peers → the orphan path in §3.)

---

## 6. `--forge-spin-to-boundary` (drives `wake → 0`)

Off by default ("a busy spin per pool per slot is not free", `ProducerService.java:255`).
When on, the producer sleeps until ~`--forge-spin-pre-boundary-ms` (default 15) before
the boundary, then busy-spins (`Thread.onSpinWait`) the remainder (`:351-378`). The
pre-boundary window **must exceed the OS sleep overshoot** or the sleep lands past the
boundary and the spin never engages (`NodeConfig.java:163-166`). On darwin-2 the
overshoot is ~12 ms but variable, so with `15` we observe `wake` mostly 0 with
occasional 2–4 ms; **`--forge-spin-pre-boundary-ms 25`** absorbs the overshoot for a
consistent `wake ≈ 0`, at a little more spin. The preview/preprod producers run with
this flag.

---

## 7. Proposal: defer the settlement fsync off the announce path

`append`'s ~4.4 ms is a synchronous fsync of the block **settling out of the
volatile window (N−2160)** — a block that is already **k-deep (final, beyond
rollback) and has been on every peer's chain for ~2160 slots**. The freshly-forged
block is *never* fsync'd at forge time (it lives in the in-memory volatile fragment;
its only durability is network propagation, which is correct — no pull ⇒ it lost the
race anyway, a pull ⇒ it's recoverable).

The harm is **placement**: the settlement fsync runs *before* the `tipVersion++;
notifyAll()` in `addBlock`, so the old block's durability delays the new block's
**announce** by ~4.4 ms — directly on the orphan-critical path.

**Change (two parts):**
1. **Reorder** — `notifyAll()` (announce N) before the settlement, so the announce
   never waits on a fsync.
2. **Defer the fsync** — settle with `ImmutableDb.append(…, fsync=false)` and a
   background batched `sync()`. This path **already exists** and is used by the
   from-genesis bulk loader (`ImmutableDb.java:128-165`).

**Safe because:** a crash losing the last few un-sync'd settled blocks re-fetches
them from the network on restart — they're the *settled* chain everyone holds (no
"network might not have it" risk for a k-deep block). bean already resumes from
`min(block-store tip, overlay point)` and re-folds forward, so a slightly-behind
block-store is handled.

**The one requirement — torn-tail recovery:** without per-block fsync, a hard crash
can leave the last segment with a partially-written record. `Segment.scan()` must
validate each record and **truncate a torn tail** (not corrupt/crash-loop). This is
implied to already work — the bulk loader appends `fsync=false` for hours and only
`sync()`s at the end, which would corrupt on any crash otherwise — but it must be
**confirmed and pinned with a regression test** (write a partial record → reopen →
assert clean truncation), plus a `sync()` on graceful shutdown so only a hard crash
ever loses the (network-recoverable) tail. Track as an ADR when implemented.

Net effect (with §6): the slot-boundary → announce path drops from
`wake(~2 ms) + … + append-fsync(~4.4 ms) before announce` to `~0 + announce
immediately`.

---

## Key file:line map

- Forge loop / stages: `consensus/.../ForgeLoop.java:192-305`; `node-app/.../forge/ProducerService.java:248-321` (`wake` at `:268,293`; spin `:351-378`); `BlockForge.body` `consensus/.../BlockForge.java:88-119`.
- ChainDb append / settlement / fsync: `storage/.../ChainDb.java:84-141` (settle `:99-105`, wake `:106-107`, await `:127-141`); `ImmutableDb.java:128-165`; `Segment.java:207-229` (fsync `:221`).
- Diffusion: `network-protocols/.../chainsync/ChainSyncResponder.java` (`handleNext`, `awaitNextHeader`); `blockfetch/BlockFetchServer.java:65-87`; `node-app/.../relay/{ChainDbChainReader,LoggingChainReader,N2nDuplex,N2nResponders}.java`; `DiffusionTracker.java`.
- Consumer observability (#48): `node-app/.../{ConsumerRegistry,ConsumerSummaryLogger}.java`; hooks `onRequestNext`/`onAwaitTip`/`onTipAvailable` on `network-protocols/.../ChainReader.java`; `RelayServer` `onPeerConnected`/`onPeerDisconnected`; `forge-diffusion.csv` trailing `ready_consumers` column (`scripts/forge-metrics.R`).
- Mempool / tx: `ledger-conway/.../Mempool.java`; `node-app/.../relay/{MempoolTxProvider,MempoolTxConsumer}.java`; `MempoolPruneBlockSink.java`; `network-protocols/.../txsubmission2/*`.
- Wiring: `node-app/.../FullNodeMain.java`, `ProducerWiring.java`, `MultiPeerFollower.java`.
