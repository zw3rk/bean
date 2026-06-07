# Review — Ouroboros network research (rule 11)

Reconciliation of independent research passes (web research + direct reading of
the local Haskell sources) before we implement the network layer.

## Agreed (high confidence — verified against local source)

- **Mux SDU header**: 8 bytes, big-endian, `u32 time ‖ u16 (M|num15) ‖ u16 len`.
  Verified in `network-mux/.../Codec.hs`. → [mux-wire-format](mux-wire-format.md).
- **Handshake structure**: `[0,table]` / `[1,vn,data]` / `[2,reason]`. Verified
  in `handshake-node-to-node.cddl`. → [handshake](handshake.md).
- **ChainSync/BlockFetch message tags**: verified in `chain-sync.cddl` /
  `block-fetch.cddl`. → [mini-protocols](mini-protocols.md).
- **Minimum for M1**: Handshake + ChainSync + BlockFetch (+ KeepAlive).
- **CBOR-in-CBOR (tag 24) byte preservation** for hashing.
- **Independently corroborated by the Cardano Blueprint** (Apache-2.0): its
  vendored CDDL matches our mux SDU header, handshake `[0/1/2/3,…]`, and the
  Conway block arm `[7,…]`. → [../specs/cardano-blueprint.md](../specs/cardano-blueprint.md).

## Corrected during review

- Initial web research suggested VRF **draft-03**; the ledger's StandardCrypto
  pins **draft-13 batch-compat**. (VRF is M3, not M1.)
- KES is **Sum6KES** (plain), not CompactSum. (M3.)

## Open (must verify before coding the relevant slice)

- **OPEN (M1, blocking handshake):** real live `versionNumber`s (~13/14) and the
  v11+ `nodeToNodeVersionData` arity (peerSharing/query). The Blueprint CDDL
  specifies v13/14 as `[networkMagic, initiatorOnlyDiffusionMode, peerSharing,
  query]` (4-field) — use as the expected shape, but still **confirm on the
  wire**: do a raw-socket probe to a Preview relay and record the capture in
  [handshake](handshake.md).
- **OPEN (M1):** confirm N2N protocol numbers against
  `Ouroboros.Network.NodeToNode.nodeToNodeProtocols` when wiring the mux.
- **OPEN (M1):** negotiated `maxSduSize` for egress splitting.
