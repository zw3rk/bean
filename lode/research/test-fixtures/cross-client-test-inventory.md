---
type: Research
title: "Cross-client test/golden/conformance inventory — what bean can port"
---

# Cross-client test/golden/conformance inventory — what bean can port

> **Purpose.** A reuse audit (rules 4/8 — port, don't reinvent): catalog the
> test / regression / golden / conformance / known-answer assets in the canonical
> Haskell `cardano-node` stack **and** the six alternative node clients from
> [../reference-nodes/client-diversity-and-ai-engineering.md](../reference-nodes/client-diversity-and-ai-engineering.md),
> verify each project's **license**, and decide which assets cardano-bean can
> sensibly vendor, which are oracle-only, and which to avoid.
>
> **Companion to** [fixture-sources.md](fixture-sources.md) (the policy + the
> first-pass catalog) and [SOURCES.md](SOURCES.md) (the provenance ledger to fill
> when a fixture is actually vendored). This doc is the deeper, license-verified
> cross-client sweep.
>
> **Provenance.** Compiled 2026-06-10 from a 5-agent parallel research pass
> (rule 11): three reading the local Apache-2.0 Haskell repos under
> `/Users/angerman/Projects/iohk/`, two doing license-verified web research on
> the alternative nodes. Licenses below were read from each project's actual
> `LICENSE` file / `package.json`, not assumed.

---

## 1. License & vendorability matrix (verified)

Our policy ([fixture-sources.md](fixture-sources.md)): we are Apache-2.0; we may
**vendor** test *data* from Apache-2.0 / MIT / BSD / CC0 sources **with
attribution** (preserve upstream `NOTICE`/copyright, log in
[SOURCES.md](SOURCES.md)); we may **not** vendor GPL/LGPL/copyleft or **unlicensed**
material (unlicensed = all-rights-reserved) — those are study/oracle-only.

| Project | Role | License (verified) | Vendorable? | Attribution |
|---|---|---|---|---|
| **cardano-node** | Haskell canonical | Apache-2.0 | ✅ | IOG / `NOTICE` |
| **ouroboros-consensus** | consensus + storage | Apache-2.0 | ✅ | IOG |
| **ouroboros-network** | mux + mini-protocols | Apache-2.0 | ✅ | IOG |
| **cardano-ledger** | eras + CDDL + rules | Apache-2.0 | ✅ | IOG |
| **cardano-base** | crypto (VRF/KES/DSIGN) | Apache-2.0 | ✅ | IOG |
| **plutus** | UPLC/CEK + cost models | Apache-2.0 | ✅ | IOG |
| **pragma-org/amaru** | Rust block producer | Apache-2.0 | ✅ | PRAGMA |
| **txpipe/pallas** | Rust library (Dolos) | Apache-2.0 | ✅ | S. Carmuega |
| **txpipe/dolos** | Rust data node | Apache-2.0 | ✅ | TxPipe |
| **michaeljfazio/dugite** | Rust node (vibe-coded) | Apache-2.0 | ✅ ¹ | M. Fazio |
| **blinklabs-io/dingo** | Go node | Apache-2.0 | ✅ | Blink Labs |
| **blinklabs-io/gouroboros** | Go library | Apache-2.0 | ✅ | CloudStruct/Blink |
| **blinklabs-io/ouroboros-mock** | the "314-rule" corpus host | Apache-2.0 | ✅ | Blink → Amaru → cardano-ledger |
| **harmoniclabs/plutus-machine** | TS CEK (Gerolamo dep) | Apache-2.0 | ✅ ² | HLabs |
| **harmoniclabs/uplc** | TS UPLC | Apache-2.0 | ✅ | HLabs |
| **harmoniclabs/cardano-ledger-ts** | TS ledger | Apache-2.0 | ✅ | HLabs |
| **harmoniclabs/cbor** | TS CBOR | ⚠️ no `LICENSE` file (`package.json` says Apache-2.0) | **verify-first / skip** | — |
| **harmoniclabs/gerolamo** | TS light node | ❌ **NO LICENSE FILE** | **AVOID** (oracle/study only) | — |
| **clawdano/stretto** | Scala node (vibe-coded) | **MIT** | ✅ ¹ | Clawdano |

¹ **Vibe-coded caveat** (Dugite, Stretto): the license permits vendoring, but
these are fast-moving solo AI-built projects — treat their *input* fixtures (raw
block/tx CBOR, wire vectors) as usable, but their *expected* values as
**secondary**, not an oracle. Prefer upstream-derived expected outputs where they
overlap. ² Prefer porting the **upstream `IntersectMBO/plutus`** conformance
corpus directly (same Apache-2.0 files) rather than via the TS mirror.

**Corrections to the survey** ([client-diversity doc](../reference-nodes/client-diversity-and-ai-engineering.md),
flagged there as unverified): `michaeljfazio/torsten` **redirects to** `dugite` —
one public Apache-2.0 repo, not private/unlicensed. **Stretto is MIT** (not
unlicensed). The genuinely unlicensed one is **Gerolamo** (the node shell; its
HLabs *libraries* are separately Apache-2.0).

---

## 2. Strategic framing (read before porting)

1. **Prefer the upstream Haskell artifacts.** The alt-nodes' headline conformance
   corpora are *re-exports* of the canonical suites:
   - Dingo's "100% / 314 ledger rules" → `blinklabs-io/ouroboros-mock`
     `conformance/` → sourced from **Amaru** → which exports **cardano-ledger**'s
     `Imp` (`ImpSpec`) test dump.
   - harmoniclabs `plutus-machine` conformance → the **IntersectMBO/plutus**
     `plutus-conformance` corpus, verbatim.
   So the *authoritative* sources to vendor are `cardano-ledger` and `plutus`
   (local, Apache-2.0); the alt-nodes are confirmation + convenient packaging.

2. **Where the alt-nodes add unique value:**
   - **Implementation-neutral packaging.** Amaru's `phase-one/` corpus is
     explicitly designed for *any* implementation (JSON wrapper + hex-CBOR + the
     Haskell predicate-failure name as the oracle). `ouroboros-mock`'s vectors are
     self-contained, replayable `[config, initial_state, final_state, events]`
     CBOR tuples. These are far easier to drive from Java than the in-process
     Haskell `Arbitrary` generators.
   - **Crypto interop vectors.** `pallas-crypto`'s `kes/data/*.bin` are
     byte-identical **cardano-base `Sum6KES Ed25519 Blake2b_256`** outputs — bean's
     *exact* KES scheme — which cardano-base itself does **not** ship as standalone
     files (KES is property-only there). Amaru's `test-vector.json` similarly gives
     full Praos header vectors with 448-byte KES keys and **draft-03** VRF (bean's
     flavour).

3. **The Haskell `Imp`/ledger conformance is *generated in-process*** (Hedgehog/
   QuickCheck constrained generators), **not** shipped as data files. So for ledger
   *rules* the portable route is the **Amaru/ouroboros-mock packaged dumps**, while
   the cardano-ledger **CDDL + golden CBOR** files port directly.

4. **Vibe-coded expected values are not oracles** (see ¹). Use Dugite/Stretto for
   raw inputs and adversarial encodings; cross-check expected outputs against
   cardano-base/cardano-ledger/Blueprint.

---

## 3. Port plan by bean module (the actionable cross-index)

Legend: **[D]** vendor data verbatim · **[O]** oracle/cross-reference only ·
**[R]** re-implement the property/scenario in jqwik/JUnit (not file-portable).

### `cbor`
- **[D]** ouroboros-consensus `golden/cardano/CardanoNodeToNodeVersion2/{Block,Header,SerialisedBlock,SerialisedHeader,GenTx,GenTxId}_Conway` (hex-text dumps) — the canonical Conway wire round-trip.
- **[D]** pallas `test_data/conway{1..9}.{block,tx}` + all-era files (hex-CBOR ASCII) — broad era coverage incl. negative/era-detection.
- **[D]** dugite `crates/dugite-serialization/tests/fixtures/*.cbor` + `test_vectors/*.hex` — **indefinite-encoding edge cases** on real on-chain blocks; directly exercises bean's "preserve original bytes" rule.
- **[D]** cardano-ledger `eras/*/test-suite/golden/{tx,block,translations}.cbor`; `…/golden/hex-block-node-issue-4228.cbor` (a regression block).
- **[D]** harmoniclabs `cardano-ledger-ts` per-era `…/__tests__/*.cbor`; **[D]** stretto `modules/serialization/.../blocks/*.block` (MIT).
- **Spec:** cardano-ledger Conway CDDL + ouroboros-consensus/network CDDL (below) as the conformance grammar.

### `crypto`  ·  `crypto-ffi-sodium` (per ADR-0008)
- **[D] TOP** cardano-base `cardano-crypto-tests/test_vectors/vrf_ver03_{standard_10,11,12, generated_1..4}` — ECVRF **draft-03 / 80-byte proof** = bean's `PraosVRF`. (Ignore `vrf_ver13_*` = draft-13/batch-compat, not on the wire.)
- **[D] TOP** pallas `pallas-crypto/src/kes/data/*.bin` (`key6Sig*`, `key6update*`, compact variants) — **byte-identical cardano-base Sum6KES** (the single best crypto asset; cardano-base ships none). Generating Haskell documented in `summed_kes_interoperability.rs`.
- **[D]** amaru `crates/amaru-ouroboros/tests/data/test-vector.json` — Praos header vectors: cold/KES(448B)/VRF keys, nonce, ocert counters, slots-per-KES-period, draft-03 VRF.
- **[D]** cardano-base secp256k1 ECDSA + Schnorr (BIP340) (`src/Test/Crypto/Vector/*` — Haskell literals, transcribe) and `bls12-381-test-vectors/test_vectors/*` (hex) for Plutus builtins.
- **[D]** gouroboros `vrf/`, `kes/` inline KATs (draft-03 / Sum KES) — second oracle.
- **[R]** cardano-base KES/DSIGN/Ed25519 are property-only locally → re-implement properties; anchor on RFC 8032 (Ed25519) + the pallas `.bin` KATs.

### `network-mux`  ·  `network-protocols`
- **Spec:** ouroboros-network CDDL (via foliage cache `foliage/_cache/ouroboros-network/0.1.0.0/test-cddl/specs/{handshake-node-to-node,handshake-node-to-client,chain-sync,block-fetch,tx-submission2,keep-alive,local-tx-submission,local-state-query,local-chain-sync,local-tx-monitor,common}.cddl`).
- **[D]** dugite `tests/golden/handshake/blueprint_test_0..4` (N2N handshake, Blueprint-derived) + `tests/golden/n2c/oc/Result_Conway_*` (N2C LocalStateQuery results).
- **[D]** stretto `modules/network/.../MiniProtocolTestVectors.scala` — hand-built **N2N v14+** Handshake/ChainSync/BlockFetch/Mux hex vectors (MIT; extract the `hex"…"` literals). Cross-check vs Blueprint.
- **[D]** Cardano Blueprint handshake `test-data/test-0..4` (already in [fixture-sources.md](fixture-sources.md)).
- **[R]** ouroboros-consensus PeerSimulator ChainSync/BlockFetch scenarios → re-author as JUnit state-machine tests.

### `ledger-conway`
- **[D] TOP** amaru `crates/amaru-ledger/tests/data/phase-one/{pass,fail,common}` — **implementation-generic** phase-1 corpus: `pass/*.json` (transfer/mint/native-script/reference-input/stake-reg/withdrawal/validity-interval/metadata/script-integrity) and `fail/<PredicateName>/*.json` keyed by the Haskell ledger failure (BadInputsUTxO, MissingVKeyWitnessesUTXOW, OutsideValidityIntervalUTxO, WrongNetwork*, MaxTxSizeUTxO, …). JSON + hex-CBOR; shared pparams/eraHistory via `$ref`. **Near drop-in** — port the JSON loader, map predicate names to bean's failure types.
- **[D] TOP (staged)** `ouroboros-mock` `conformance/testdata/eras/conway/impl/dump/Conway/Imp/...` (≈314 vectors) — self-contained CBOR `[config, NewEpochState_initial, NewEpochState_final, events[]]`; replay events through bean's validator and assert final == expected. **Gating:** needs full Conway `NewEpochState` (de)serialization (bean today tracks UTxO from a Mithril snapshot, not full NES). **Stage UTXO/UTXOW first; defer GOV/RATIFY/ENACT** until NES serialization exists. Equivalent dump also in amaru `tests/data/rules-conformance/...`.
- **[D]** cardano-ledger Conway CDDL (`eras/conway/test-suite/cddl-files/{conway,conway_extra}.cddl`, `real/crypto.cddl`) + golden `translations.cbor` + `eras/conway/impl/test/data/conway-genesis.json` + Alonzo `mainnet-alonzo-genesis.json` (cost models, prices).
- **[D]** pallas `pallas-math/tests/data/golden_tests{,_result}.txt` — fixed-precision `ln/exp/pow` (the reward / pool-saturation math) → bean's reward precision tests.
- **[O]** amaru `crates/amaru/tests/snapshots/.../summary__{rewards_summary,stake_distribution}_<epoch>.snap` — per-epoch reward/stake golden (insta text) → epoch-boundary cross-check.
- **[O]** dolos `crates/cardano/test_data/.../rewards/*.json` + `mainnet/expected_params/*.json` — reward/pparam **oracle** (bespoke decoded JSON; field-remap needed). **[D]** dolos `update_proposal_blocks/*.cbor` — real PPUP blocks for governance decode.
- **[R]** pallas `pallas-validate/tests/{shelley_ma,alonzo,babbage,conway}.rs` — documented positive/negative phase-1 scenario list → re-author as JUnit negatives.

### `plutus-uplc` (M5)
- **[D] TOP** plutus `plutus-conformance/test-cases/uplc/evaluation/{example,term,builtin/{semantics,constant,interleaving}}` — ≈444 `.uplc`/`.uplc.expected` pairs in the **local** checkout (the upstream HEAD corpus is ≈489; **port from the local pinned checkout**), incl. ≈77 **negative** ("evaluation failure"/"parse error") cases and 82 builtins. A directory-walking `@ParameterizedTest` (parse → CEK → diff expected) needs **no data transformation**.
  - ⚠️ **Budgets:** the local checkout has **no `*.uplc.budget.expected`** files; the newer upstream / harmoniclabs mirror reports ≈484. Either re-sync to an upstream commit that ships budgets, or compute budgets from the cost-model JSON below. Record the pinned SHA in [SOURCES.md](SOURCES.md).
- **[D] TOP (mandatory)** plutus cost models: `plutus-core/cost-model/data/builtinCostModel.json` (≈73 builtins) + `cekMachineCosts.json` (10 CEK ops). Needed for budget accounting; shared with `ledger-conway` script validation.
- **[D]** cardano-base `bls12-381-test-vectors/test_vectors/*` + plutus BLS12-381 builtin cases (G1/G2/pairing/hashToGroup) — for the BLS builtins.
- **[D]** amaru `crates/amaru-plutus/tests/data/script-context-fixtures.json` + amaru phase-two tx; dugite `crates/dugite-uplc/tests/fixtures/phase2_onchain/tx{0,1,6}.json` + `mainnet_plutus_v3_costmodel.json` — real **ScriptContext** + V3 cost-model fixtures (need bean's CEK to consume).
- **[D]** pallas `pallas-codec/tests/flat.rs` scenarios + harmoniclabs `uplc` flat round-trip → bean's flat decoder.

### `storage`
- **[D]** ouroboros-consensus `golden/cardano/disk/{Block,ChainDepState,LedgerState,LedgerTables,ExtLedgerState,AnnTip,HeaderHash}_Conway` (hex-text) — on-disk format round-trip. **[Spec]** disk CDDL `ouroboros-consensus-cardano/cddl/disk/{immutable/chunkFile,volatile/blocksDatFile,ledger/{ledgerstate,headerstate,praos}}.cddl`.
- **[D]** dugite `crates/dugite-serialization/test_fixtures/preview_{certstate,govstate,pparams,praos,snapshots}_e1259.cbor` — per-component Conway ledger-state CBOR slices.

### `consensus` (planned, ADR-0009)
- **[D]** amaru `test-vector.json` (header validation: VRF draft-03 + KES + ocert) + `src/kes/snapshots/*.snap` (KES evolution).
- **[D]** dugite `tests/golden/leadership-schedule/preview-epoch-1268/{dugite,haskell}-current.json` — leader-schedule cross-check vs Haskell (VRF leader election).
- **[D]** ouroboros-consensus `golden/cardano/disk/ChainDepState_Conway` — Praos chain-dep state (nonce/leader schedule).
- **[O/study]** ouroboros-consensus `ouroboros-consensus-protocol/.../Praos/{Praos,Header,VRF}.hs` + `test/protocol-test/.../Praos/SelectView.hs` — reference for header validation + chain selection (re-implement).

---

## 4. Per-source detailed inventory

Condensed; full paths above. Format key: hexCBOR = hex-text or hex-ASCII CBOR;
binCBOR = binary `.cbor`; JSON; KAT = key/value text vectors.

### Haskell canonical stack (Apache-2.0, local — the authoritative tier)
| Source | Highest-value assets | Format | Modules |
|---|---|---|---|
| ouroboros-consensus | `golden/cardano/{CardanoNodeToNodeVersion2,disk,QueryVersion*}/…_Conway`; network+disk CDDL; Praos reference | hex-text / CDDL / Haskell | cbor, storage, network-protocols, consensus |
| ouroboros-network (foliage cache) | mini-protocol + handshake CDDL (N2N + N2C) | CDDL | network-mux, network-protocols |
| cardano-ledger | Conway CDDL; golden `{tx,block,translations}.cbor`; `conway-genesis.json`; Alonzo mainnet genesis; ImpTest (rules) | CDDL / binCBOR / JSON / Haskell | ledger-conway, cbor |
| cardano-base | `vrf_ver03_*` (draft-03); secp256k1/Schnorr; BLS12-381 vectors; KES (property-only) | KAT / hex / Haskell | crypto |
| plutus | `plutus-conformance` UPLC corpus (≈444, incl. negatives); `builtinCostModel.json`+`cekMachineCosts.json` | `.uplc`/`.expected` / JSON | plutus-uplc |
| cardano-node | only CLI/config golden — **not protocol-relevant** | text | — |

### Amaru (Apache-2.0) — highest alt-node portability
phase-one corpus (impl-generic) · rules-conformance Conway Imp dump · `blocks/preprod/<slot>/{valid,invalid_*}.cbor` · phase-two tx + resolved inputs · `test-vector.json` (Praos/VRF03/KES) · KES `.snap` · rewards/stake `.snap` golden · `script-context-fixtures.json` · `EpochState` snapshots **[O]** (Haskell-internal, = bean's Mithril bootstrap).

### Pallas (Apache-2.0) — best crypto interop + broad CBOR
`test_data/*.{block,tx,header}` all eras incl. conway (hexCBOR) · genesis JSONs · **`kes/data/*.bin` (Sum6KES, byte-identical cardano-base)** · `pallas-math` ln/exp/pow golden · `flat.rs`/`zigzag.rs` · `pallas-validate` scenarios **[R]**.

### Dolos (Apache-2.0) — mostly oracle
rewards/`expected_params` JSON **[O]** (bespoke schema) · `update_proposal_blocks/*.cbor` **[D]** · `proptest-regressions/*.txt` **avoid** (proptest seeds).

### Dugite =torsten (Apache-2.0, vibe-coded → expected-values secondary)
`tests/conformance/vectors/{utxo,cert,gov,epoch}/*.json` (bespoke decoded JSON — converter needed; great scenario checklist, esp. Conway gov/cert/epoch) · `tests/golden/handshake/blueprint_test_0..4` **[D]** · `tests/golden/n2c/…` **[D]** · `leadership-schedule/…` **[D]** · `dugite-serialization/{tests/fixtures/*.cbor (indefinite), test_vectors/*.hex, test_fixtures/preview_*_e1259.cbor}` **[D]** · `dugite-uplc/…/phase2_onchain` + V3 cost model **[D]**.

### Dingo / gouroboros / ouroboros-mock (Apache-2.0)
**ouroboros-mock** `conformance/testdata/…/Conway/Imp/…` ≈314 replayable CBOR vectors **[D, staged]** (the "314 rules", = Amaru = cardano-ledger) · gouroboros `cbor`/`vrf`/`kes` inline KATs + `cardano-blueprint` submodule **[D/O]** · consensus golden "conversations" **[D]** → network-protocols/consensus.

### harmoniclabs (mixed) — port the upstream, not the node
`plutus-machine`/`uplc`/`cardano-ledger-ts` **Apache-2.0** → UPLC conformance (prefer upstream plutus), flat codec, per-era `.cbor` fixtures **[D]** · `cbor` no-LICENSE-file → **skip** · **`gerolamo` NO LICENSE → AVOID** (and it has no node-level vectors anyway).

### Stretto (MIT) — vibe-coded → data yes, expected-values secondary
`modules/serialization/.../blocks/*.block` (per-era) **[D]** · `MiniProtocolTestVectors.scala` (N2N v14+ hex wire vectors) **[D]** · KES/VRF/epoch-nonce/leader/header specs **[O/R]** (cross-check vs cardano-base/Blueprint).

---

## 5. Attribution obligations (license compliance)

When a fixture is vendored, **before committing** log a row in
[SOURCES.md](SOURCES.md): our path · upstream repo · **pinned commit SHA** ·
upstream path · license · copied/derived. Plus:

- **Apache-2.0 sources** (everything except Stretto): preserve the upstream
  copyright/`NOTICE`; our root `NOTICE` should acknowledge the upstream projects
  whose vectors we ship. Apache-2.0 §4 requires retaining notices in redistributed
  material.
- **MIT (Stretto):** retain the MIT copyright line ("Copyright (c) 2026 Clawdano")
  with the vendored files.
- **Multi-hop provenance** (the ledger conformance corpus): attribute the chain —
  e.g. *"ledger conformance vectors via blinklabs-io/ouroboros-mock, derived from
  pragma-org/amaru, originating in IntersectMBO/cardano-ledger (all Apache-2.0)."*
- **Never vendor:** `harmoniclabs/gerolamo` (no license) and `harmoniclabs/cbor`
  (no LICENSE file) — oracle/study only, or confirm upstream first.
- **Derived ≠ copied:** if we reimplement a property/scenario (the **[R]** items)
  rather than copy bytes, attribution is courtesy, not obligation — note "derived".

---

## 6. Port-first queue (prioritized)

1. **plutus-conformance UPLC corpus + cost-model JSON** → `plutus-uplc` (M5). Apache-2.0, zero-transform, ≈444 cases + negatives. *(Resolve the budget-files gap by pinning an upstream SHA that ships `*.budget.expected`.)*
2. **pallas `kes/data/*.bin`** → `crypto`. Byte-identical Sum6KES; the crypto asset cardano-base doesn't ship.
3. **cardano-base `vrf_ver03_*`** → `crypto`. Draft-03 VRF KATs (gates the libsodium FFM binding).
4. **Amaru `phase-one/{pass,fail}`** → `ledger-conway`. Implementation-generic phase-1 corpus; near drop-in.
5. **ouroboros-consensus `golden/.../Conway` (wire + disk)** → `cbor` / `storage`. Canonical round-trip.
6. **Amaru `test-vector.json` + Dugite leadership-schedule** → `consensus`. Praos header/VRF/KES + leader-schedule cross-check.
7. **Dugite indefinite-encoding `.cbor` fixtures** → `cbor`. Stress bean's byte-preservation path.
8. **ouroboros-mock ≈314-rule conformance** → `ledger-conway` (**staged**; needs NES serialization). The capstone ledger conformance gate.
9. **pallas `test_data/conway*` + cardano-ledger CDDL/golden + genesis** → `cbor`/`ledger-conway`.
10. **pallas-math ln/exp/pow golden + Amaru rewards/stake `.snap`** → `ledger-conway` reward precision + epoch-boundary cross-check.

## 7. OPEN

- **OPEN:** stand up loaders — the consensus `golden/` hex-text reader, the Amaru
  `phase-one` JSON+hex-CBOR driver, the cardano-base VRF KAT parser, the
  ouroboros-mock `[config,init,final,events]` CBOR replayer, and the
  plutus-conformance directory walker. (Extends the loader OPEN in
  [fixture-sources.md](fixture-sources.md).)
- **RESOLVED (sweep #6):** the plutus-conformance corpus is pinned to upstream
  `IntersectMBO/plutus@252301c` (999 cases incl. `.uplc.budget.expected`), recorded
  in [SOURCES.md](SOURCES.md) and `plutus-uplc/conformance/README.md`.
- **OPEN (gated):** full Conway `NewEpochState` (de)serialization in
  `ledger-conway` unlocks items 8 (ouroboros-mock) and the GOV/RATIFY/ENACT arms.
