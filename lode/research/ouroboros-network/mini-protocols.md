---
type: Research
title: "Mini-protocols (N2N)"
---

# Mini-protocols (N2N)

Each mini-protocol is a typed state machine with **agency** (who may send next).
Local protocol CDDLs:
`foliage/_cache/ouroboros-network/0.1.0.0/test-cddl/specs/{chain-sync,block-fetch,handshake-node-to-node}.cddl`.
Era-wrapped block/header CDDLs:
`ouroboros-consensus/ouroboros-consensus-cardano/cddl/node-to-node/{chainsync/header.cddl,blockfetch/block.cddl}`.

## N2N protocol numbers

Handshake=0, ChainSync=2, BlockFetch=3, TxSubmission2=4, KeepAlive=8,
PeerSharing=10. **CONFIRMED live (2026-06-07):** ids 0/2/3/8 all worked against a
Preview relay (handshake v14, chain-sync, block-fetch, keep-alive) in the M1
node — see node-app `PreviewFollowIT`. **PeerSharing=10 implemented (codec +
client/server, CDDL-gated, real-mux round-trip; not yet wired into the live diffusion
loop) — see [peer-sharing.md](peer-sharing.md).**

## Minimum set for M1 (talk & follow)

**Handshake + ChainSync + BlockFetch** (+ KeepAlive to hold the connection).

### Handshake (0)
Version negotiation; see [handshake.md](handshake.md). Runs before muxing.

### ChainSync (2) — header sync
Messages (CBOR array, tag = first element):
- `[0]` requestNext
- `[1]` awaitReply
- `[2, wrappedHeader, tip]` rollForward
- `[3, point, tip]` rollBackward
- `[4, [point...]]` findIntersect
- `[5, point, tip]` intersectFound
- `[6, tip]` intersectNotFound
- `[7]` done

`wrappedHeader = #6.24(bstr .cbor header)` (CBOR-in-CBOR). `point = [] /
[slot, hash]`; `tip = [point, blockNo]`. Flow: `findIntersect([origin])` →
`intersectFound` → loop `requestNext` → `rollForward`/`rollBackward`.

> **Wire note (verified against cardano-node):** the findIntersect `[point...]`
> list arrives as an **indefinite-length** CBOR array (`0x9f … 0xff`), not the
> definite form we emit — a decoder must accept both (RFC 8949 §3.4). Missing
> this left the array unconsumed and misaligned the next message; see the M3.5
> gate writeup in [../devnet/conway-devnet-and-crosscheck.md](../devnet/conway-devnet-and-crosscheck.md)
> and `Regression_chainsync_indefinite_find_intersect`.

### BlockFetch (3) — body download
- `[0, point, point]` requestRange (inclusive)
- `[1]` clientDone
- `[2]` startBatch
- `[3]` noBlocks
- `[4, block]` block, where `block = #6.24(bstr .cbor block)`
- `[5]` batchDone

### KeepAlive (8)
Periodic `[0, cookie:u16]` / `[1, cookie]` round-trips that keep the bearer alive
**and measure per-peer round-trip time** (#49). Each probe times the interval
between handing the request to the bearer and decoding the validated echoed
cookie (`KeepAliveClient.probeRtt`, monotonic `System.nanoTime`); the periodic
provers (`NodeFollower.periodicKeepAlive`, `MultiPeerFollower`'s keepalive loop)
fold every sample into a per-peer EWMA (`RttTracker`, the standard RFC 6298 form
— first sample seeds the average) and log a per-peer line tagged with the
direction. The provers all **dial out**, so they tag the RTT `out`; a tagged-`in`
split is reserved for the responder side. The value is our **direct** round-trip to the
upstreams we follow — a per-peer latency signal (the input C2/#50 would rank hot peers on). It does
**not** measure the operator's inbound reverse-SSH forward: that tunnel is on the path of peers
dialing *us* (the responder side, which we don't probe), so its cost surfaces in inbound
block-serving/diffusion timing (task #48), not here. RTT is **not** wired into peer ranking
(`PeerMetrics.quality`) — that is a separate, later task (#50).

> Earlier this section claimed RTT was measured; in fact the initiator was
> liveness-only until #49. It now genuinely is.

## Deferred (M3)
TxSubmission2 (4), PeerSharing (10).
