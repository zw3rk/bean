---
type: Research
title: "Reference node comparison"
---

# Reference node comparison

| Aspect | cardano-node (Haskell) | Amaru (Rust) | Dingo (Go) | **cardano-bean (us)** |
|---|---|---|---|---|
| Language | Haskell | Rust | Go | **Java 25** |
| Bootstrap | from genesis (all eras) | Conway snapshot | from genesis | **Conway snapshot** |
| Byron etc. | full | skipped | full | **skipped** |
| UTxO store | RAM (V2) or LMDB (V1) | hybrid disk | disk | **off-heap mmap (disk)** |
| Crypto | cardano-base (libsodium fork) | Rust + libsodium | Go + libsodium | **BouncyCastle + libsodium-vrf (FFM)** |
| Concurrency | GHC green threads | async/tokio | goroutines | **virtual threads** |
| Maturity | production | alpha/beta | testnet | **greenfield (M1)** |

## Takeaways

- **From cardano-node**: the ChainDB shape and byte-exact formats (ground truth).
- **From Amaru**: snapshot bootstrap; Conway-only scope.
- **From Dingo/gouroboros**: a readable second opinion on wire framing/codecs.
- **Our differentiator**: smallest footprint — UTxO and blocks off-heap on disk,
  virtual threads for the mini-protocols, and a strict crypto-only dependency set.
- **Reuse their fixtures**: cardano-node, Amaru, and gouroboros/Dingo are all
  Apache-2.0 — port their golden/conformance vectors rather than reinventing.
  Catalog + licenses: [../test-fixtures/fixture-sources.md](../test-fixtures/fixture-sources.md).
