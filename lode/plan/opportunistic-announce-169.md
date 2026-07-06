---
type: Plan
title: Opportunistic announce — forge-time header fast path (#169 / Lat-1)
date: 2026-07-06
---

# Opportunistic announce (#169 / Lat-1)

## Problem

Measured live on preprod, bean's `announce_ms` (forge→header-on-wire) is 0–3.4 ms, and the first
peer PULL lands ~70–200 ms later (the peer's round trip). The forge path is:

```
sign → encode (tEnc) → chainDb.addBlock(...) [the ~0.04 ms append] → addBlock's notifyAll
      → a parked ChainSync serving thread wakes → serves MsgRollForward to the parked peer
```

The `announce_ms` is dominated by the **notifyAll → serving-thread-wakeup → serve** hop, not the
0.04 ms append. Because the first pull is ~70–200 ms out, the append is **not** a real consistency
constraint on the announce — the block is servable long before any pull.

## Design

A lock-free, single-slot **`PendingHeaderBuffer`** (`network-protocols`) holds the *latest forged
block*. The instant a forge is confirmed on-chain, the producer publishes the block's bytes into it;
the serve-path `ChainDbChainReader` consults it **FIRST** — before its ChainDB read — in
`nextHeader`, `awaitNextHeader` and `block`. So a peer parked on `MsgAwaitReply`, once its serving
thread runs, is rolled the forged header forward from a single volatile read, never queuing behind
the settler/backpressure herd the ChainDB append's `notifyAll` woke on the ChainDB monitor.

- **Byte-exact.** The buffer stores the very bytes the ChainDB stored — the era-wrapped `ns8Header`
  and the `cardanoBlock` union arm — so a peer served from the fast path receives exactly what the
  ChainDB serve path would send (the CBOR tag-24 original-bytes-for-hashing invariant is preserved;
  there is no re-encoding). Inputs are defensively copied on publish; the block is copied out.
- **Matched by parent.** `headerAfter(cursor)` serves the pending block only to a cursor that names
  its *parent* (by hash; the origin for a genesis successor). A peer at any earlier point falls
  through to the ChainDB catch-up path; a peer already at the forged block is never re-served (no
  announce loop). Single slot: a newer forge supersedes the older entry.

### Safety choice: variant (a) — publish AFTER the append

The forge publishes to the buffer **after** `addBlock` returns true, i.e. after the block is
confirmed linked to our tip. So nothing is ever announced for a block bean abandoned — a `tip-moved`
forge (`addBlock` returns false) returns early and never publishes, so there is **no header to
retract**. This captures nearly all the gain (the append is 0.04 ms; the 0–3.4 ms is the wakeup)
with **zero retract risk**, exactly as the task framed variant (a).

Variant (b) — publish before the append and roll the announced header back on `tip-moved` — would
serve a few microseconds earlier but reintroduces a retract path; not worth it.

### Reorg safety

Variant (a) never announces a phantom block, but bean's *own* forged block can later be orphaned by
a competing fork adopted through `switchToFork`. Left in the buffer, the stale entry would keep
being re-served to a peer that rolls back to its parent (a diffusion livelock). `ChainDbChainReader.
rollbackPoint` — which the ChainSync responder already calls on the cold reorg branch — retracts the
buffer entry the moment it detects the forged block left our chain
(`buffer.retractIfAbsent(hash -> chainDb.get(hash).isEmpty())`). The hot no-reorg path returns
before this, so the steady-state serve is untouched. A still-canonical entry stays (a benign
duplicate of the ChainDB serve).

### What this does and does not change

- It **does** make the forged header servable at forge-time via a lock-free read consulted before
  the ChainDB monitor read, and removes the woken responder's queue behind the append herd.
- It **does not** move channel writes onto the forge thread — the per-peer ChainSync cursor state and
  the single-writer mux channel make that unsafe. The residual virtual-thread scheduling latency of
  waking a parked responder is inherent and unchanged. This is a fast-path *addition*; the existing
  `notifyAll` / serving-thread path stays as the fallback and serves every non-forged (catch-up)
  block exactly as before.

## Wiring

One shared `PendingHeaderBuffer` per node:

- `ForgeLoop.setAnnounceBuffer` — installed on every pool's loop (`ProducerWiring.startBlockProducer`);
  whichever pool wins a slot publishes into the shared buffer.
- `ChainDbChainReader(chainDb, relayBackfill, announceBuffer)` — on every producer serve path:
  `FullNodeMain` public/N2C reader, the authenticated relay-egress backfill reader
  (`startRelayClients`), the outbound-duplex reader (`followMultiPeer`, e.g. leios), and the inbound
  `RelayServer`. Also `ForgeServeMain`.
- `null` buffer everywhere disables the fast path (behaviour byte-for-byte unchanged) — the
  sole-producer / test default.

## Tests

- `PendingHeaderBufferTest` (network-protocols) — +/- for the primitive: parent-match serve, genesis
  successor, non-match/empty, block-by-point, supersede, retract, defensive copy.
- `ForgeLoopAnnounceBufferTest` (consensus) — a real forge publishes the ChainDB bytes at forge-time;
  byte-identity vs the ChainDB serve; non-leader / no-buffer publish nothing.
- `Regression_169_opportunistic_announce` (node-app) — end-to-end: served at forge-time with no
  thread hop (a reader over an *empty* ChainDB sharing the buffer still serves it; `awaitNextHeader`
  returns with a zero timeout); fast-path header + block byte-identical to the ChainDB serve; reorg
  retracts the buffer so the orphan is never re-served (the competitor is served instead).

## Source anchors

- `network-protocols/.../PendingHeaderBuffer.java`
- `consensus/.../ForgeLoop.java` (`setAnnounceBuffer`, publish after `tAppend`)
- `node-app/.../relay/ChainDbChainReader.java` (consult first + `rollbackPoint` retract)
- `node-app/.../FullNodeMain.java`, `ProducerWiring.java`, `forge/ForgeServeMain.java` (wiring)
