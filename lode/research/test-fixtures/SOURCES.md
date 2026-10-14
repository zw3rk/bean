---
type: Research
title: "SOURCES.md — Test Fixture Provenance"
---

# SOURCES.md — Test Fixture Provenance

Every vendored test fixture must be logged here with its source commit
SHA, license, and the file(s) it was taken from. No fixture enters the
repository without an entry in this file.

## Conformance Test Vectors

| Fixture | Source | Commit | License |
|---------|--------|--------|---------|
| `plutus-uplc/conformance/uplc/evaluation/` — 999 cases (`.uplc` + `.uplc.expected` + `.uplc.budget.expected`) | upstream `IntersectMBO/plutus` `plutus-conformance/test-cases/uplc/evaluation/` | `252301cbb76fab8b764f26338e9c0682275b05a4` | Apache-2.0 |
| `plutus-uplc/conformance/plutus-1.71.0.0/uplc/evaluation/` — 1009 cases (`.uplc` + `.uplc.expected` + `.budget.expected`; 906 with `.flat` + `.flat.expected`), the whole directory verbatim | upstream `IntersectMBO/plutus` `plutus-conformance/test-cases/uplc/evaluation/` (release 1.71.0.0) | `261766ad1d582bce8c86bad1af7a3b0e5355b21c` | Apache-2.0 |
| `plutus-uplc/conformance/plutus-1.71.0.0/cost-model/` — `builtinCostModelE.json`, `cekMachineCostsE.json` | upstream `IntersectMBO/plutus` `plutus-core/cost-model/data/` (release 1.71.0.0) | `261766ad1d582bce8c86bad1af7a3b0e5355b21c` | Apache-2.0 |

## Reference Implementations (read-only, not vendored)

These repositories are referenced for protocol semantics and byte-format
verification (CLAUDE.md rule 3). They are NOT vendored into cardano-bean.

| Repository | Path | Purpose |
|------------|------|---------|
| cardano-node (canonical Haskell node) | `/Users/angerman/Projects/iohk/cardano-node` | Protocol semantics, block format |
| cardano-base (crypto reference) | `/Users/angerman/Projects/iohk/cardano-base` | VRF, KES, DSIGN, hashing |
| cardano-ledger (Conway CDDL) | `/Users/angerman/Projects/iohk/cardano-ledger` | `eras/conway/.../cddl-files/` |
| ouroboros-consensus | `/Users/angerman/Projects/iohk/ouroboros-consensus` | Consensus, storage, Praos |
| iohk-nix (crypto overlay) | `/Users/angerman/Projects/iohk/iohk-nix` | `libsodium-vrf` build recipe |
| foliage (cabal cache) | `/Users/angerman/Projects/iohk/foliage` | `network-mux` source |
| Cardano Blueprint | `cardano-scaling/cardano-blueprint` (web) | Apache-2.0 — implementation-independent spec |
| PluC (UPLC evaluator) | `~/Projects/zw3rk/pluc-claude-code/` | Test oracle, conformance vectors |

## Network / Handshake Test Vectors

| Fixture | Source | Commit | License |
|---------|--------|--------|---------|
| N2N Handshake version data | cardano-node `ouroboros-network-framework` | To be pinned | Apache-2.0 |
| Mux SDU header format | ouroboros-network spec + Blueprint CDDL | N/A (spec) | Apache-2.0 |

## Crypto Golden Vectors

| Fixture | Source | Commit | License |
|---------|--------|--------|---------|
| KES test vectors | cardano-base `cardano-crypto-tests` | To be pinned | Apache-2.0 |
| VRF test vectors | cardano-base `cardano-crypto-praos` | To be pinned | Apache-2.0 |
| Ed25519 test vectors | cardano-base `cardano-crypto-class` | To be pinned | Apache-2.0 |

## Snapshot / Ledger Fixtures

| Fixture | Source | Commit | License |
|---------|--------|--------|---------|
| Mithril Conway snapshot format | `lode/research/ledger/snapshot-format.md` | N/A (research) | N/A |
| UTxO-HD `tables` file format | cardano-node Mithril snapshot | To be pinned | Apache-2.0 |

## Rules

1. Every new fixture added to `src/test/resources/` MUST have an entry
   above with its source commit SHA and license.
2. Fixtures from Apache-2.0 repositories may be ported directly (the
   node repos are all Apache-2.0). Include the source path + commit.
3. If a fixture's source commit is "To be pinned", the next person
   touching that test MUST fill it in.
4. The PluC conformance corpus is the authoritative oracle for UPLC
   evaluation correctness. All failures vs. PluC are tracked as bugs.
