---
type: Research
title: "Ouroboros network — spec digest"
---

# Ouroboros network — spec digest

Authoritative spec: **Ouroboros Network Specification** (Coutts, Davies,
Fontaine) — <https://ouroboros-network.cardano.intersectmbo.org/pdfs/network-spec/network-spec.pdf>.
Cross-checked against the **Cardano Blueprint** (Apache-2.0, vendor-neutral),
which vendors CI-validated mini-protocol CDDL + handshake golden vectors — our
second authoritative source for this layer:
[../specs/cardano-blueprint.md](../specs/cardano-blueprint.md).
Local sources we treat as ground truth:

- `foliage/_cache/network-mux/0.1.0.0/src/Network/Mux/` — mux codec + types.
- `foliage/_cache/ouroboros-network/0.1.0.0/test-cddl/specs/` — protocol CDDLs.
- `ouroboros-consensus/ouroboros-consensus-cardano/cddl/node-to-node/` — era-wrapped
  block/header CDDLs.

## Layers

1. **Bearer** — TCP socket (N2N) or Unix socket (N2C).
2. **Mux** — 8-byte SDU framing; demux by `(num, dir)`. See
   [mux-wire-format](mux-wire-format.md).
3. **Mini-protocols** — typed state machines. See
   [mini-protocols](mini-protocols.md), [handshake](handshake.md).

## N2N vs N2C

- **N2N** (peers): Handshake, ChainSync (headers), BlockFetch, TxSubmission2,
  KeepAlive, PeerSharing. This is what M1 targets.
- **N2C** (local clients): LocalTxSubmission(5), LocalStateQuery(6),
  LocalTxMonitor(9). Useful later for queries; not needed for M1.

## Everything is CBOR

Every message is CBOR; each protocol ships a CDDL. Our `cbor` module must decode
all of these. See [cbor-cddl](../cbor-cddl/cbor-notes.md).
