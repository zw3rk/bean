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
node — see node-app `PreviewFollowIT`.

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

### BlockFetch (3) — body download
- `[0, point, point]` requestRange (inclusive)
- `[1]` clientDone
- `[2]` startBatch
- `[3]` noBlocks
- `[4, block]` block, where `block = #6.24(bstr .cbor block)`
- `[5]` batchDone

### KeepAlive (8)
Periodic `[0, cookie:u16]` / `[1, cookie]` round-trips; keeps the bearer alive
and measures RTT.

## Deferred (M3)
TxSubmission2 (4), PeerSharing (10).
