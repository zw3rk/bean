# Behaviour Surface Catalog — cardano-node family ↔ bean

The pre-built instance of the generic catalog for **reference = the pinned
cardano-node repo family, candidate = bean (this repo)**. Seeded from bean's
own conformance assets: `conformance/CATALOGUE.md` (domains and vector
counts), `conformance/vectors/`, `cddl/specs/`, and `conformance/ndc/`. For
any other pairing derive a fresh catalog per SKILL.md Step 1 and persist it
here as a sibling file if the pairing is durable.

One row per subsystem: what observable behaviour is compared, where the
reference behaviour lives (repo of the family — resolve the exact rev per
[`upstream-pins.md`](upstream-pins.md)), where bean implements it, and the
existing oracle/harness. **Status** marks rows whose bean-side location and
oracle were verified on disk (2026-11-21, `git ls-files` / `ls`) versus rows
inferred from the catalogue's domain table alone. This is the menu for Step 1
batching — scouts derive the full contract list per row from the reference
source itself.

| # | Surface | Observable behaviour compared | Reference (family repo) | Candidate (bean) | Oracle / harness | Status |
|---|---|---|---|---|---|---|
| 1 | `address` | Address header byte table, Byron tag-24/CRC32 wrapper, pointer varints, decoder leniency gates by era/protocol version, hash preimages (Blake2b-224/256 regimes) | cardano-ledger (byron/shelley address code; cardano-addresses for off-chain encodings) | `ledger-byron/…/ByronAddress.java` + address codecs in the ledger/cbor modules | `vectors/address/` (54 vectors), `make conformance-check`; read-back `reviews/review-07-address.md` | verified |
| 2 | `cbor` | Definite/indefinite 23-element threshold regimes per container type and PV, decoder acceptance/leniency, tag-24 verbatim re-emit, MemoBytes/annotated bytes | cardano-ledger `libs/cardano-ledger-binary`, `cardano-ledger-core` | `cbor/` (`CborDecoder`, `CborReader`, …) | pinned `conformance/cbor-dataset/` + `make cbor-dataset-check`; `make ndc-cbor`; `vectors/cbor/` (32); read-back `reviews/review-01-cbor.md` | verified |
| 3 | `chainsel` | Chain selection ordering, rollback bounds (k), HFC era interplay, slot/time handling | ouroboros-consensus | `node-app/…/ChainSelection.java`, `consensus/…/CandidateFragment.java` | `make catch-up-parity` (digest comparison on real chain spans); `vectors/chainsel/`; read-back `reviews/review-10-chainsel.md` | verified |
| 4 | `fees` | Min-fee formula and rounding, value arithmetic/overflow, deposits/refunds, collateral | cardano-ledger (era UtxO rules) | `ledger-conway/…/ConwayProtocolParams.java`, `Mempool.java`; `consensus/…/CollateralFee*.java`; `storage/…/CollateralFeeStore.java` | `vectors/fees/` (3); generator golden `conformance/generators/ref_script_fee.py` (runs in `make conformance-check`); read-back `reviews/review-02-fees.md` | verified |
| 5 | `governance` | Conway/Dijkstra proposal lifecycle, enactment, voting thresholds, constitution/committee state, treasury withdrawals | cardano-ledger (conway era); Leios repos for Dijkstra-era behaviour | `ledger-conway/…/Governance*.java`, `ledger-dijkstra/…/DijkstraLedgerValidator.java` | `vectors/governance/` (67); `make ndc-ledger` vs pragma ledger-rules with ratchet `conformance/ndc/ledger-rules.ratchet.json`; read-back `reviews/review-04-governance.md` | verified |
| 6 | `hardfork` | Era translation, HardForkApplyTxErr codec, era boundaries and protocol-version gates | ouroboros-consensus (HFC) + cardano-ledger | `ledger-conway/…/HardForkApplyTxErrCodec.java`, `HardForkPParams.java`; consensus era code | `vectors/hardfork/`; replay mains (`node-app/src/integrationTest/…/replay/GenesisToShelleyReplayIT.java` …); read-back `reviews/review-08-hardfork.md` | verified |
| 7 | `mempool` | Admission ordering, revalidation on pparam change, expiry, capacity, tx-forge packing | ouroboros-consensus (`ouroboros-consensus-cardano` Ledger/Mempool) + cardano-node | `node-app/…/Mempool*.java`, `ledger-conway/…/Mempool.java` | `vectors/mempool/`; read-back `reviews/review-12-mempool.md` | verified |
| 8 | `network` | Mux SDU format/direction bits, handshake version tables, chain-sync/block-fetch state machines, keep-alive, peer-sharing, tx-submission2, n2c protocols | ouroboros-network | `network-mux/`, `network-protocols/` (`handshake/`, `chainsync/`, `blockfetch/`, `keepalive/`, `peersharing/`, `localstatequery/`, `localtxmonitor/`, `localtxsubmission/`, `n2c/`) | `cddl/specs/*.cddl` (7 specs) as spec-side oracle; `make catch-up-parity` exercises live chain-sync/block-fetch; `vectors/network/`; read-back `reviews/review-13-network.md` | verified |
| 9 | `praos` | VRF input/leader-value/threshold math, evolving/pd nonces, ocert KES periods and counter window, TPraos vs Praos header checks | ouroboros-consensus (praos) + cardano-base (`cardano-crypto-class`) | `consensus/…/TPraosHeader*.java`, `TPraosVrf.java`, `PraosHeader.java`; `crypto/` | `vectors/praos/` (52); read-back `reviews/review-09-praos-and-03-rewards.md` | verified |
| 10 | `rewards` | Reward calculation, rank counts, pooling, epoch-boundary snapshot math, fixed-point (Data.Fixed E34 / NonIntegral) | cardano-ledger (shelley rewards rules) | `ledger-conway/…/Rewards.java`, `RewardUpdate.java`, `RewardParams.java`, `RewardAccountView.java` | `vectors/rewards/`; read-back `reviews/review-09-praos-and-03-rewards.md` (recomputation method with exact-arithmetic re-implementations) | verified |
| 11 | `scripts` | Plutus language views (incl. the twice-CBOR-encoded PlutusV1 view), script-integrity hash preimage, cost models/application, ExUnits, native script semantics | cardano-ledger (alonzo/conway) + IntersectMBO/plutus | `ledger-conway/…/NativeScript*.java`, `ScriptContextBuilder.java`; `plutus-uplc/` | `plutus-uplc/conformance/` vendored corpus (999 cases in `make check`); `make conformance-upstream` (corpus drift vs live upstream); `make ndc-uplc` / `ndc-turbo`; `vectors/scripts/` (61) | verified |
| 12 | `storage` | ChainDB/immutable store semantics, snapshot/checkpoint formats, on-disk layout acceptance | ouroboros-consensus (ChainDB) | `storage/` (`ChainDb.java`, `ImmutableDb.java`, `LsmUtxoStore.java`, `LedgerHandle.java`) | `make catch-up-parity-settled` (settled ledger checkpoint + pulser sidecar parity); `vectors/storage/`; read-back `reviews/review-11-storage.md` | verified |
| 13 | `utxo` | UTxO/witness/certificate rule accept/reject sets, error taxonomy (Haskell constructors), phase ordering | cardano-ledger (era rules) | `ledger-byron/…/ByronUtxoReplay.java`; `ledger-conway` / `ledger-dijkstra` validators | `vectors/utxo/` (59); `make ndc-ledger`; read-back `reviews/review-06-utxo.md` | verified |
| 14 | `cddl` | Node-to-node/client message encodings versus the CDDL specs themselves (spec-vs-code, both sides) | ouroboros-network `.cddl` sources | `cbor/` + `network-protocols/` codecs | `cddl/specs/` (block-fetch, chain-sync, conway-value, handshake-node-to-node, keep-alive, peer-sharing, tx-submission2); read-back `reviews/review-15-cddl.md` | surface verified; exact upstream file paths inferred |
| 15 | `boundaries` | Decoder acceptance boundaries (non-canonical/overlong/junk tolerance per context) | cardano-ledger `cardano-ledger-binary` decoders | `cbor/` decoders + per-era ledger codecs | catalogue domain (57 findings, no vectors yet); read-back `reviews/review-18-decoder-boundaries.md` | inferred (from catalogue) |
| 16 | `headers` | Header/block acceptance rules (body-size, header-size, protocol limits) | ouroboros-consensus + cardano-ledger | `consensus/` header validation | catalogue domain (30 findings, no vectors); read-back `reviews/review-20-headers.md` | inferred (from catalogue) |
| 17 | `rules` | Rule accept/reject boundaries across all ledger rules (the widest VALIDITY surface) | cardano-ledger era rules | `ledger-conway` / `ledger-dijkstra` validators | catalogue domain (113 findings, no vectors); read-back `reviews/review-19-rule-boundaries.md` | inferred (from catalogue) |
| 18 | `haskell` | Haskell semantics that leak into consensus (laziness, Word overflow/saturation, ordering) | cardano-ledger / ouroboros-consensus | everywhere (Java 25 reimplementation) | catalogue domain (30 findings); read-back `reviews/review-16-haskell.md`; `conformance/JAVA-TRAPS.md` as the map | inferred (from catalogue) |
| 19 | `historical` | Historical replay divergence (Byron-era and era-transition blocks the modern node still must accept) | cardano-ledger / ouroboros-consensus histories | replay paths in `ledger-byron`, `consensus`, `node-app` | catalogue domain (39 findings); replay ITs under `node-app/src/integrationTest/…/replay/`; read-back `reviews/review-17-historical.md` | inferred (from catalogue) |
| 20 | `config` | Node config/genesis/topology parsing and defaults | cardano-node (configuration) | `node-app` config loading; `conformance/generators/genesis_hashes.py` consumes `../cardano-node/configuration/cardano` when present | catalogue domain (56 findings, no vectors); read-back `reviews/review-14-config.md` | inferred (from catalogue) |

Severity reminders while scoping: rows 2, 3, 5, 6, 9, 11, 13, 16, 17 are
consensus-data or validity surfaces (digest divergence ⇒ CRITICAL;
accept-what-reference-rejects ⇒ CRITICAL, reject-what-reference-accepts ⇒
HIGH); rows 7, 8, 14, 20 are admission/interop surfaces; the rest default to
MEDIUM unless the divergence reaches the wire. The catalogue's own severity
split (CONSENSUS-CRITICAL 577 / VALIDITY 334 / INTEROP 245 / COSMETIC 68 of
1249 findings) is the historical prior for where divergences actually sit.

Vector counts above are the CATALOGUE.md domain table's, re-read 2026-11-21;
re-check `make conformance-index` output for the current numbers before
relying on them for coverage claims.
