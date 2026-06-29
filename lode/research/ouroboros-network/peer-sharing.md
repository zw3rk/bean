---
type: Research
title: "PeerSharing mini-protocol (N2N id 10)"
---

# PeerSharing mini-protocol (N2N id 10)

The first slice of the P2P stack (eclipse resistance): a node asks a peer for *more*
peer addresses it knows, so the peer-selection governor can grow a diverse outbound
peer set rather than trusting a single static relay. This is gossip, **not** consensus
data — no hashing, no ledger effect — so the byte format need only be CDDL-valid and
mutually decodable, not byte-identical to a reference encoder.

Grounded in **IntersectMBO/ouroboros-network@1671947b** (verified against source, not the
stale local checkout):
- `ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/PeerSharing/Codec.hs`
  (message framing + the list encoding),
- `ouroboros-network/api/lib/Ouroboros/Network/PeerSelection/PeerSharing/Codec.hs`
  (`encodeRemoteAddress`/`decodeRemoteAddress` — the peer-address wire),
- `cardano-diffusion/protocols/cddl/specs/peer-sharing-v14.cddl` (the grammar we vendor).

## State machine

Two active states; the **client (initiator)** drives. Verified from `PeerSharing/Type.hs`
+ the codec's `(stok, key)` table:

| State | Agency | Outbound messages |
|---|---|---|
| `StIdle` | client | `MsgShareRequest amount` → `StBusy`; `MsgDone` → `StDone` |
| `StBusy` | server | `MsgSharePeers peers` → `StIdle` |
| `StDone` | — | (terminal) |

So: client requests up to `amount` peers; server answers with a list (possibly fewer);
back to idle; repeat or finish. It is a *pull* protocol — the server never volunteers.

## Wire format (CBOR)

From `codecPeerSharing.encodeMsg` (a CBOR array, tag = first element):

```
msgShareRequest = [0, amount]          ; amount: word8 (PeerSharingAmount, 0..255)
msgSharePeers   = [1, peerAddresses]
msgDone         = [2]

peerAddresses   = [* peerAddress]
peerAddress     = [0, word32, portNumber]                        ; IPv4
                / [1, word32, word32, word32, word32, portNumber] ; IPv6
portNumber      = word16
```

- **IPv4** = `encodeListLen 3` ‖ `0` ‖ `word32` (the IPv4 address as one big-endian Word32)
  ‖ `word16` port. **IPv6** = `encodeListLen 6` ‖ `1` ‖ four `word32`s ‖ `word16` port.
  Note the current (v14) encoding **drops the IPv6 flowInfo and scopeId** — earlier
  (obsolete v11–13) specs carried them; `decodeRemoteAddress` fills them with 0. Unix
  socket addresses are never encoded (invariant in `encodeRemoteAddress`).
- **The peer list is `defaultEncodeList`-style:** empty → `encodeListLen 0` (a *definite*
  empty array); non-empty → `encodeListLenIndef … encodeBreak` (an **indefinite** array).
  `decodeListWith` uses `decodeListLenOrIndef`, so a conformant peer accepts either. ⇒ a
  bean **decoder must handle indefinite lists** (real nodes send them); a bean **encoder**
  may emit a definite array of any length — equally CDDL-valid and decodable.

## Negotiation

PeerSharing is gated by the handshake `NodeToNodeVersionData.peerSharing` flag
(0 = disabled, 1 = enabled) from version 11+, and is only run on a **duplex** (not
InitiatorOnly) connection. bean opens the mini-protocol on id **10** (the id CLAUDE.md's
N2N list omits — added here).

## bean implementation

Mirrors the KeepAlive idiom (a `PeerSharing` static codec + a sealed `Request` for the
responder's inbound, plus `PeerSharingClient`/`PeerSharingServer`). `PeerAddress` is a
sealed interface (`Ipv4`/`Ipv6` records, word32 stored as `long`, port as `int`, validated
in compact constructors). Decode handles both definite and indefinite peer lists via
`CborReader.tryReadBreak()`. The encoder emits a definite array. CDDL-gated by
`cddl/specs/peer-sharing.cddl` + `MiniProtocolCddlConformanceTest`.

This is **slice 1** of the P2P milestone. Next: the peer-selection governor (cold/warm/hot
targets + churn) consuming shared peers, then **ledger peers** (stake-weighted relays from
on-chain pool registrations) + big-ledger peers for bootstrap/eclipse resistance.

## Client-side discovery wiring (#100)

The codec + `PeerSharingClient` (the pull: `MsgShareRequest(amount)` → `MsgSharePeers([peer])`
→ `MsgDone`) and the inbound responder (`PeerSharingServer`, advertised via the handshake
`peerSharing=1` flag, #131) existed; #100 closes the loop on the **client side of the live
follow path** — actually *dialing* peers learned via PeerSharing.

- **`PeerSharingDiscovery`** (`peerselection/`): the discovery *policy* around the client.
  Each round picks a willing established peer (round-robin), asks for up to `amount`, and
  admits the routable, novel results into a bounded, deduped pool. Mirrors the upstream
  governor's `jobPeerShare` (`PeerSelection/Governor/Monitor.hs`): a pull from established
  peers, gated by willingness. Every admit excludes **self** (a peer may share our own
  advertised address back), **already-known** (already in the dialed set),
  **recently-failed** (an exponential cool-off keyed by addr+port, like `PeerSelectionLoop`),
  and **non-public** (`PublicAddressFilter`, PS-1). The wire interaction sits behind a
  `PeerSharingQuerier` seam so the policy is unit-tested in-memory and end-to-end over the
  real mini-protocol on a real mux.
- **`MuxPeerSharingQuerier`** (node-app `p2p/`): the mux-backed querier — connect, handshake
  requesting `peerSharing=1`, run `PeerSharingClient`, close. Willingness is the peer's
  accepted handshake `peerSharing` flag (an unwilling peer is never sent a request — an
  unexpected one resets the connection on many nodes). A dedicated short-lived connection (not
  the follower's mux) keeps the live follow/diffusion path untouched.
- **`FullNodeMain` wiring** is **opt-in** via `--peer-sharing-discovery` (default off ⇒ the
  follow path is unchanged). When on (with `--ledger-peers`), a virtual-thread loop asks the
  peers we currently follow for more, and `SharedPeerBlend` mixes the discovered pool into the
  ledger-peer follow set (capped audition slots, deduped, target-bounded) — so the followed
  set grows by gossip beyond the on-chain-registered relays `--ledger-peers` sees.

Distinct from `PeerDiscovery.discoverFrom`, which does the same PeerSharing-client probe but
one-shot, for **from-genesis** seed expansion (`FromGenesisSync`), not the live follow path.
