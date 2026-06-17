---
type: Research
title: "Dingo / gouroboros (Go, Blink Labs)"
---

# Dingo / gouroboros (Go, Blink Labs)

Web research (not checked out locally):
<https://github.com/blinklabs-io/dingo>, <https://github.com/blinklabs-io/gouroboros>.

## Useful as a second reference for the wire protocol

- **gouroboros** is a mature Go implementation of the Ouroboros mini-protocols
  (handshake, chain-sync, block-fetch, tx-submission, local-state-query, …).
  When our CBOR/codec interpretation is ambiguous, gouroboros is a good
  cross-check against the Haskell source.
- **Dingo** is a full node on top of gouroboros: chain sync + validation, UTxO
  tracking, Plutus V1/V2/V3, block production with VRF leader election.

## Status

Active development; testnet-only (preview/preprod/devnets), not production. A
clean, readable codebase for confirming message framing and protocol flow.
