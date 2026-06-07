# Where the CDDL lives (our conformance oracle)

We vendor/track these CDDLs as the conformance corpus for `cbor` and the codecs
(`conformance-tests` module). All paths are local reference repos.

## Ledger (era types)

- `cardano-ledger/eras/conway/impl/cddl-files/conway.cddl` — Conway block,
  header, tx_body, witness set, certificates, governance, operational cert.
- `cardano-ledger/eras/conway/impl/cddl-files/conway_extra.cddl` — shared defs.
- `cardano-ledger/eras/conway/impl/cddl-files/real/` — "real" (non-mock) crypto
  sizes: `crypto.cddl` gives `kes_signature .size 448`, `vrf_cert`, key sizes.

## Network (protocol messages + era wrappers)

- `foliage/_cache/ouroboros-network/0.1.0.0/test-cddl/specs/`
  — `chain-sync.cddl`, `block-fetch.cddl`, `handshake-node-to-node.cddl`,
    `handshake-node-to-client.cddl`, `txsubmission2`.
- `ouroboros-consensus/ouroboros-consensus-cardano/cddl/node-to-node/`
  — `chainsync/header.cddl`, `blockfetch/block.cddl` (the era-indexed wrappers:
    block arm `[7, conway]`, header `ns8` arm 6).

## Storage (on-disk)

- `ouroboros-consensus/.../cddl/disk/` — ImmutableDB chunk + index, VolatileDB
  block file, ledger snapshot (`[1, [ledgerState, headerState]]`). Note the
  Conway `NewEpochState` body is `any` in the CDDL — real encoding is in
  cardano-ledger's `EncCBOR` (see [ADR-0004](../../decisions/0004-conway-snapshot-bootstrap.md)).

## How we use it

`conformance-tests` runs round-trip golden checks: decode a corpus vector,
re-encode, assert byte-identical (catches canonicalization regressions). Capture
additional golden vectors from live Preview traffic and from the Haskell node.
