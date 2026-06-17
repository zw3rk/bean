---
type: Research
title: "ChainDB + relay (M2.7)"
---

# ChainDB + relay (M2.7)

How `cardano-bean` stores the chain and serves it to peers (acts as a relay).
Verified end-to-end over loopback TCP (`node-app` `RelayTcpTest`).

## Storage (own format — no node-on-disk interop)

- **`ImmutableDb`** (`storage`) — append-only store for the *settled* chain
  (deeper than `k`, never rolled back). Records are
  `[blockNo, slotNo, hash, header, body]`; indexed by header hash and block
  number; index rebuilt on open, a half-written tail dropped. The **ns8 header
  and the whole body are both stored verbatim**, so the relay re-serves them
  byte-for-byte (no re-encoding that could diverge from a real upstream).
- **`ChainDb`** (`storage`) — the most recent `k` blocks live in an in-memory,
  rollback-able *volatile* fragment over the ImmutableDb; a block that goes more
  than `k` deep *settles* into the ImmutableDb. A block extends the chain only if
  it links to the tip (prevHash match); rollback rewinds within the volatile
  fragment but never into the settled chain. One unified read view
  (`tip`/`get`/`next`/`findIntersect`) spans both stores.

## Relay servers (`network-protocols`)

The responder mirror of the M1 clients, reading from a `ChainReader`:

- **`ChainSyncServer`** — answer `findIntersect` by positioning the peer's
  cursor; the first `requestNext` rolls back to the intersection, then stream
  headers forward (`awaitReply` at the tip).
- **`BlockFetchServer`** — answer `requestRange` with a batch (startBatch, one
  `#6.24(bytes)`-wrapped block per entry, batchDone) or `noBlocks`.
- **`HandshakeServer`** — accept the highest mutually-supported version whose
  network magic matches, else refuse (VersionMismatch).

`ChainReader` is decoupled from storage; **`ChainDbChainReader`** (`node-app`)
adapts the `ChainDb` to it — mapping hash-keyed stored blocks to chain `Point`s
and returning the stored header (ChainSync) and body (BlockFetch) verbatim.

## Live relay (`node-app`)

**`RelayServer`** listens for inbound peers; per connection it muxes the socket,
runs the handshake responder, and — once a version is agreed — serves ChainSync
and BlockFetch from a shared `ChainReader`, each on its own virtual thread,
dropping the connection when the peer leaves. Each connection is its own mux, so
a pure-initiator peer and a pure-responder relay route by mini-protocol id.

## Verification

- `RelayLoopbackTest` — a real `ChainDb` (blocks split across volatile +
  immutable) served through both responders over a mux: our clients follow the
  whole chain from origin (every header verbatim) and fetch the full range.
- `RelayTcpTest` — a second node connects over a **real loopback TCP socket**,
  negotiates the handshake (v14, Preview magic), then syncs the whole chain and
  fetches every block — the M2.7 "a second node syncs from us" acceptance.

## Deferred refinements (not blocking M2)

- Full bidirectional N2N (M-bit) operation on a single connection.
- ChainSync *follow*: hold the reply open at the tip and push the next block when
  it is produced (today the server replies `awaitReply`).
- Volatile-fragment persistence across restart (today the settled chain
  persists; the volatile suffix is re-synced).
