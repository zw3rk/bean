---
type: Research
title: "Reusable test fixtures — port, don't reinvent"
---

# Reusable test fixtures — port, don't reinvent

**Policy.** Our TDD corpus (rule 0, rules 4/8) should *reuse* battle-tested
golden/conformance vectors from the open-source Cardano ecosystem wherever the
**license permits**, rather than hand-rolling our own. Ported fixtures are
strictly more trustworthy than ones we invent, and they let us validate
byte-for-byte against the same vectors the reference nodes pass. We only write
bespoke vectors to fill gaps (live Preview captures, regression cases).

Every ported/vendored fixture is recorded — origin repo, **pinned commit SHA**,
path, license — in [SOURCES.md](SOURCES.md). Adversarial Plutus scripts have
their own plan: [adversarial-contracts.md](adversarial-contracts.md).

## Licensing rules (we are Apache-2.0)

- **Reuse with attribution**: Apache-2.0, MIT, BSD, CC0/public-domain. Preserve
  upstream `NOTICE`/copyright; log it in [SOURCES.md](SOURCES.md).
- **Do NOT copy into our source**: GPL/LGPL/copyleft, or repos with **no LICENSE
  file** (unlicensed = all-rights-reserved). Such material may only be used as
  an *external oracle* (run our impl against it out-of-tree) or studied — never
  vendored. See the avoid-list below.
- **When unsure, verify the LICENSE file before vendoring** — never assume.

## Catalog (licenses verified by fetching LICENSE / `gh api`)

"Local" = present in our reference repos (rule 3) at
`/Users/angerman/Projects/iohk/…`; read those directly.

| Source | Local? | Path / artifact | What it covers | License | Milestone |
|---|---|---|---|---|---|
| **cardano-ledger** CDDL | ✓ | `eras/conway/test-suite/cddl-files/{conway,conway_extra}.cddl`, `…/real/crypto.cddl` | Conway grammar; `kes_signature .size 448`, key sizes | Apache-2.0 | M1/M2 |
| **cardano-ledger** golden | ✓ | `eras/conway/test-suite/golden/translations.cbor`; `eras/alonzo/.../golden/{tx,block}.cbor`; `eras/conway/impl/test/data/conway-genesis.json` | CBOR round-trip; genesis JSON | Apache-2.0 | M2 |
| **ouroboros-consensus** CDDL | ✓ | `ouroboros-consensus-cardano/cddl/{base,node-to-node/**,disk/**}.cddl` | N2N era-wrapped header/block/tx; on-disk formats | Apache-2.0 | M1/M2 |
| **ouroboros-consensus** golden | ✓ | `…/golden/cardano/CardanoNodeToNodeVersion2/{SerialisedHeader,SerialisedBlock,Header,Block,GenTx,GenTxId}_Conway`; `…/golden/cardano/disk/{LedgerState,ChainDepState,AnnTip}_Conway` | Serialized Conway header/block/tx + disk state | Apache-2.0 | M1/M2 |
| **ouroboros-network** (via foliage cache) | ✓ | `foliage/_cache/ouroboros-network/0.1.0.0/test-cddl/specs/*.cddl` | Mini-protocol message CDDL | Apache-2.0¹ | M1 |
| **cardano-base** VRF | ✓ | `cardano-crypto-tests/test_vectors/vrf_ver03_{standard_10,11,12,generated_1..4}` | **ECVRF draft-03, 80B proof** (our `PraosVRF`): sk/pk/α/π(80B)/β(64B) — use the `vrf_ver03_*` vectors, not `vrf_ver13_*` (batch-compat, 128B π, unused) | Apache-2.0 | M3 |
| **cardano-base** secp256k1 / BLS12-381 | ✓ | `cardano-crypto-tests/{src/Test/Crypto/Vector,bls12-381-test-vectors}` | ECDSA/Schnorr; BLS builtins | Apache-2.0 | phase-2 |
| **cardano-base** KES (property only) | ✓ | `cardano-crypto-tests/src/Test/Crypto/KES.hs` | KES props — **no standalone vectors locally** | Apache-2.0 | M3 |
| **input-output-hk/kes** | web | `tests/data/*.bin` (`key6Sig*`, `key6update*`) | **Sum6 KES** known-answer vectors generated from Cardano code | Apache-2.0 | M3 |
| **Cardano Blueprint** | web | `src/network/**/messages.cddl` + handshake `test-data/test-0..4`; `src/ledger/conformance-test-vectors/vectors.tar.gz` | Network CDDL + handshake golden; Conway (tx,before,after) triples | Apache-2.0 | M1/M2 |
| **plutus** conformance | web | `plutus-conformance/test-cases/uplc/evaluation/**` (`*.uplc`, `*.uplc.expected`, `*.uplc.budget.expected`) | UPLC/CEK eval golden — incl. **negative** & budget | Apache-2.0 | phase-2 |
| **gouroboros** (Go) | web | `cbor/`, `protocol/`, `ledger/` testdata | CBOR/protocol codec — readable 2nd oracle | Apache-2.0 | M1 |
| **pallas** (Rust) | web | `pallas-applying/tests/successful_mainnet_tx*` | Phase-1 tx validation on real mainnet tx | Apache-2.0 | M2 |
| **amaru** (Rust) | web | PreProd Mark/Set/Go ledger snapshots; VRF vectors | Snapshot bootstrap (our strategy); consensus conformance | Apache-2.0 | M2/M3 |
| **Mithril** | web | `mithril-client cardano-db download` | **Conway ledger-state snapshot** for bootstrap | Apache-2.0² | M2 |
| **RFC 8949 App. A** / `cbor/test-vectors` | web | `appendix_a.json` | Generic CBOR round-trip/diagnostic | BSD³ | M1 |

¹ ouroboros-network is Apache-2.0 (a web result claiming LGPL was **wrong** —
verified via the repo LICENSE/NOTICE). ² Mithril *tooling* is Apache-2.0;
snapshots are live network data, not a golden oracle, and carry a trust
assumption (advisory GHSA-qv97-5qr8-2266) — fine for dev bootstrap. ³ The
`cbor/test-vectors` repo has **no LICENSE file**, but its content is RFC 8949
code components (Simplified BSD, IETF Trust) — prefer regenerating from the RFC
text and citing RFC 8949 directly.

### Avoid / verify-first

- **`Darkyenus/cbor-test-vectors`** — no LICENSE → **avoid**.
- **`IntersectMBO/plutus-script-evaluation`** (real mainnet eval events) —
  license not auto-detected → **verify before any use** (phase-2).
- GPL adversarial corpora — see [adversarial-contracts.md](adversarial-contracts.md).

## Priorities by milestone

- **M1 (network / cbor — current):** RFC 8949 vectors (regenerated) for the
  `cbor` codec; foliage + ouroboros-consensus + Blueprint network CDDL; the
  Conway `Serialised{Header,Block}_Conway` golden; gouroboros as a 2nd oracle.
- **M2 (Conway phase-1):** cardano-ledger CDDL + golden; Blueprint conformance
  triples; pallas mainnet-tx vectors; an Amaru/Mithril snapshot to bootstrap.
- **M3 (consensus / crypto):** cardano-base `vrf_ver13_*` (gates the VRF FFM
  binding — see [crypto/vrf-kes](../crypto/vrf-kes.md)); input-output-hk/kes
  `*.bin` (gates our Sum6 KES composition); Ed25519 via RFC 8032.
- **phase-2 (Plutus):** plutus-conformance (incl. negatives + budget) and the
  adversarial corpus.

## OPEN

- **OPEN:** stand up the `conformance-tests` module's loaders — a tasty-golden
  hex-dump reader (the consensus `golden/` files are hex text, not `.cbor`), a
  Blueprint `test-data` hex reader, and the cardano-base VRF key-value parser.
- **OPEN (M2):** automate fetching a pinned Mithril/Amaru Conway snapshot in the
  Preview runbook ([../../runbooks/connect-to-preview.md](../../runbooks/connect-to-preview.md)).
