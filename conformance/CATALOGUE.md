# Conformance catalogue

Behaviours of the Haskell Cardano node that a from-scratch implementation is
likely to get wrong, and the test vectors that pin them down.

This file is generated. Edit the catalogue under `catalogue/`, then run
`python3 conformance/tools/build_manifest.py`.

**1249 findings** across 22 domains.

## By severity

| Severity | Count | Meaning |
|---|---:|---|
| CONSENSUS-CRITICAL | 577 | Getting this wrong forks the chain or rejects valid blocks. |
| VALIDITY | 334 | A transaction or block is wrongly accepted or rejected. |
| INTEROP | 245 | Peers, clients or operator tooling break; the chain does not fork. |
| COSMETIC | 68 | Observable but harmless divergence. |
| REFUTED | 10 | Claim disproved by review. Kept so it is not rediscovered as new. |
| FOLDED | 15 | Merged into another finding. Kept so nothing is renumbered. |

## By deviation

Whether Bean is *allowed* to behave differently. Orthogonal to severity:
a cosmetic finding can be MUST-INHERIT, and a consensus-critical one can be
MAY-HARDEN. See the decision procedure in README.md.

| Deviation | Count | Bean's freedom |
|---|---:|---|
| CLIENT-CONTRACT | 51 | No chain effect, but fixed by an external contract over node-to-client. |
| MAY-HARDEN | 127 | Free. Cannot touch the acceptance set. |
| MECHANISM-FREE | 57 | Verdict and client surface fixed; only the internal route differs. |
| MUST-INHERIT | 948 | None. Reproduce exactly, defects included. |
| REPORT-UPSTREAM | 41 | Implement what the chain contains; the fix belongs upstream. |
| n/a | 25 |  |

## By review verdict

Every finding is read back against the Haskell source by a second agent before
its vector is trusted. `NOT REVIEWED` means the claim still rests on a single pass.

| Verdict | Count |
|---|---:|
| CONFIRMED | 709 |
| CORRECTED | 295 |
| FIRST PASS ONLY | 45 |
| FOLDED | 14 |
| NEW | 161 |
| NOT REVIEWED | 5 |
| REFUTED | 17 |
| UNVERIFIABLE | 3 |

## By vector status

| Status | Count |
|---|---:|
| GROUND_TRUTH_PENDING | 193 |
| SPEC_ONLY | 915 |
| VERIFIED | 141 |

See `VECTORS.md` for what each status means.

## Domains

`Reviewed` is the share of a domain's findings that a second agent has read back
against the Haskell source. An unreviewed domain still rests on a single pass.

| Domain | Catalogue | Findings | Consensus-critical | Reviewed | Vectors |
|---|---|---:|---:|---:|---:|
| `address` | [Addresses, hashes, key encodings](catalogue/07-address-crypto-encodings.md) | 56 | 36 | 100% | 54 |
| `adversarial-ledger` | adversarial-ledger | 39 | 14 | 100% | 0 |
| `adversarial-network` | adversarial-network | 40 | 2 | 100% | 0 |
| `boundaries` | [Decoder acceptance boundaries](catalogue/18-decoder-boundaries.md) | 57 | 26 | 100% | 0 |
| `cbor` | [CBOR serialisation and hashing](catalogue/01-cbor-serialisation.md) | 94 | 40 | 100% | 32 |
| `cddl` | [CDDL specification versus code](catalogue/15-cddl-vs-code.md) | 44 | 13 | 100% | 0 |
| `chainsel` | [Chain selection, HFC, time](catalogue/10-chain-selection-hfc-time.md) | 67 | 31 | 100% | 1 |
| `config` | [Node config, genesis, topology](catalogue/14-node-config-genesis.md) | 56 | 9 | 100% | 0 |
| `fees` | [Fees, value arithmetic, deposits](catalogue/02-fees-value-arithmetic.md) | 54 | 37 | 100% | 3 |
| `governance` | [Conway/Dijkstra governance](catalogue/04-conway-governance.md) | 70 | 43 | 100% | 67 |
| `hardfork` | [Era translation and hard fork](catalogue/08-era-translation-hardfork.md) | 59 | 33 | 100% | 1 |
| `haskell` | [Haskell semantics that leak into consensus](catalogue/16-haskell-semantics-leaks.md) | 30 | 11 | 100% | 0 |
| `headers` | [Header and block acceptance](catalogue/20-header-block-boundaries.md) | 30 | 18 | 100% | 0 |
| `historical` | [Historical replay divergence](catalogue/17-historical-replay.md) | 39 | 14 | 100% | 0 |
| `mempool` | [Mempool and block forging](catalogue/12-mempool-forging.md) | 44 | 2 | 100% | 1 |
| `network` | [Node-to-node/client mini-protocols](catalogue/13-network-mini-protocols.md) | 62 | 6 | 100% | 1 |
| `praos` | [Praos/TPraos, VRF, nonces, opcerts](catalogue/09-praos-vrf-nonces-opcert.md) | 52 | 33 | 100% | 52 |
| `rewards` | [Rewards, staking, epoch boundary](catalogue/03-rewards-epoch-boundary.md) | 52 | 37 | 100% | 1 |
| `rules` | [Rule accept/reject boundaries](catalogue/19-rule-boundaries.md) | 113 | 83 | 100% | 0 |
| `scripts` | [Plutus/ledger script integration](catalogue/05-plutus-ledger-integration.md) | 62 | 50 | 100% | 61 |
| `storage` | [Storage: ChainDB and on-disk formats](catalogue/11-storage-chaindb.md) | 44 | 2 | 100% | 1 |
| `utxo` | [UTxO, witness and certificate rules](catalogue/06-utxo-witness-rules.md) | 85 | 37 | 100% | 59 |

## Consensus-critical findings

Every finding whose failure mode is a chain fork or a wrongly rejected block.

### Addresses, hashes, key encodings

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `ADR-01` | Full Shelley address header byte table — 16 valid non-Byron/non-account values; bits 1-3 of the low nibble MUST be zero (not "reserved for future networks" as CDDL prose implies) | all Shelley-onward eras | [VERIFIED](vectors/address/ADR-01.json) |
| `ADR-02` | Byron-address detection requires an EXACT full-byte match to 0x82 (the CBOR "array of length 2" byte) — not a "top-nibble = 1000" pattern match | all eras (Byron/Shelley disambiguation happens on every A... | [VERIFIED](vectors/address/ADR-02.json) |
| `ADR-03` | TWO separate address decoders exist with opposite strictness defaults — decodeAddr/decodeAddrEither (always strict, used for JSON/hex/off-chain contexts) versus the DecCBOR Addr instance / fromCborBothAddr (protocol-version-gated leniency, used for actual on-chain bytes) | all eras | [VERIFIED](vectors/address/ADR-03.json) |
| `ADR-04` | Three-tier address-decoder leniency gated on the DECODER version (= eraProtVerLow of the block's era, NOT the on-chain protocol-parameter version): < 7 fully lenient, 7-8 (Babbage) pointer-lenient only, >= 9 (Conway+) fully strict — and Byron addresses never get junk tolerance at any version | Shelley era onward, per era (decoder versions 2 through 12) | [GROUND_TRUTH_PENDING](vectors/address/ADR-04.json) |
| `ADR-05` | Pointer varint encoding — base-128, MSB-continuation-bit, big-endian (most-significant 7-bit group first) | all eras (pointer/StakeRefPtr addresses) | [VERIFIED](vectors/address/ADR-05.json) |
| `ADR-06` | Strict pointer decoding (decodePtr, PV>=9) bounds Word32/Word16 by TOTAL VALUE, but still tolerates overlong (non-minimal) byte encodings up to the maximum group count — only a 4th/6th continuation byte is a hard failure | Conway era onward (PV >= 9) for pointer addresses — see A... | [GROUND_TRUTH_PENDING](vectors/address/ADR-06.json) |
| `ADR-07` | TxIx and CertIx are 16-bit (Word16-backed); SlotNo32 (the pointer's slot field) is 32-bit — resolves the "16-bit or 64-bit" question directly, with an explicit in-source rationale | all eras | [GROUND_TRUTH_PENDING](vectors/address/ADR-07.json) |
| `ADR-08` | mkPtrNormalized clamps the ENTIRE Ptr to all-zero (SlotNo32 0, TxIx 0, CertIx 0) if ANY ONE of its three fields overflows its bound — not per-field truncation, not per-field rejection | Shelley through Babbage era pointer-address decoding (PV ... | [GROUND_TRUTH_PENDING](vectors/address/ADR-08.json) |
| `ADR-09` | CompactAddr's "preserves original bytes" invariant is BROKEN specifically for pointer (StakeRefPtr) addresses — always canonically re-serialized, discarding the original (possibly overlong or garbage-laden) wire bytes, regardless of protocol version | all eras, specifically any address with StakeRefPtr | [GROUND_TRUTH_PENDING](vectors/address/ADR-09.json) |
| `ADR-10` | AccountAddress (reward/withdrawal-map-key address) has an entirely SEPARATE decoder from Addr — always strict, never protocol-version-gated, exact 4-value header set | all eras | [VERIFIED](vectors/address/ADR-10.json) |
| `ADR-13` | Byron address outer CBOR wrapper requires tag(24), strictly, everywhere | Byron era; and Shelley+ era whenever a BootstrapAddress a... | [GROUND_TRUTH_PENDING](vectors/address/ADR-13.json) |
| `ADR-14` | Byron address CRC32 is verified unconditionally on every decode (no lenient skip), and it covers the INNER serialised 3-tuple only — never the tag-24/bytestring wrapper | Byron era; Shelley+ BootstrapAddress decode | [VERIFIED](vectors/address/ADR-14.json) |
| `ADR-15` | AddrAttributes CBOR map keys — 1=derivation path, 2=network magic; mainnet OMITS key 2 entirely | Byron era addresses (and Shelley+ BootstrapAddress) | [VERIFIED](vectors/address/ADR-15.json) |
| `ADR-17` | AddressHash preimage = Blake2b-224(SHA3-256(canonical CBOR of (AddrType, AddrSpendingData, Attributes))) | Byron era; and any code deriving a Byron address root has... | [VERIFIED](vectors/address/ADR-17.json) |
| `ADR-18` | bootstrapKeyHash reinterprets the 28-byte Byron root hash directly as a Shelley KeyHash (size coincidence, not a re-hash) | Shelley+ eras, wherever a bootstrap-address payment crede... | [GROUND_TRUTH_PENDING](vectors/address/ADR-18.json) |
| `ADR-19` | Attribute-size limits differ by era/layer — Byron tx validation caps unknown attrs at < 128 bytes; the Shelley+ UTXO rule caps (HD-derivation payload + unknown attrs) at <= 64 bytes — DO NOT conflate the two numbers | Byron era (128-byte check) vs Shelley era onward (64-byte... | [GROUND_TRUTH_PENDING](vectors/address/ADR-19.json) |
| `ADR-22` | Two hash-size regimes: HASH = Blake2b-256 (32 bytes) for "everything", ADDRHASH = Blake2b-224 (28 bytes) for addresses/key-hashes | all eras | [VERIFIED](vectors/address/ADR-22.json) |
| `ADR-24` | hashAnnotated / SafeToHash.originalBytes prepends NOTHING — no tag byte, no domain separator, no era marker | all eras, all SafeHash-based hash types | [VERIFIED](vectors/address/ADR-24.json) |
| `ADR-25` | TxId = hash of the EXACT wire bytes of the TxBody (via cached Annotator bytes), NOT a canonical re-encoding | all eras (Shelley onward; Byron has its own hash — see AD... | [VERIFIED](vectors/address/ADR-25.json) |
| `ADR-26` | hashKey (KeyHash) preimage = raw 32-byte Ed25519 verkey bytes, Blake2b-224, no prefix | all eras | [VERIFIED](vectors/address/ADR-26.json) |
| `ADR-27` | ScriptIntegrityHash preimage is a hand-built concatenation (NOT a MemoBytes/wire-bytes hash) — empty datum set contributes ZERO bytes, not an empty-CBOR-encoding | Alonzo era onward, for any transaction with Plutus scripts | [GROUND_TRUTH_PENDING](vectors/address/ADR-27.json) |
| `ADR-28` | PlutusV1 "double-bagging" language-view encoding bug — deliberately preserved for ScriptIntegrityHash compatibility | Alonzo era onward, ONLY for PlutusV1 scripts (PlutusV2/V3... | [GROUND_TRUTH_PENDING](vectors/address/ADR-28.json) |
| `ADR-30` | PoolMetadataHash size is UNVALIDATED before protocol version 4.0, capped at 32 bytes only from PV > 4.0 onward | Shelley era, protocol-version-gated (pv > ProtVer 4 0) | [GROUND_TRUTH_PENDING](vectors/address/ADR-30.json) |
| `ADR-31` | Byron-to-Shelley TxId translation is a direct byte reinterpretation, not a recompute — confirms cross-era hash-space identity | the Byron/Shelley hard-fork boundary specifically | [GROUND_TRUTH_PENDING](vectors/address/ADR-31.json) |
| `ADR-33` | Ed25519 verification is libsodium's STRICT profile — reject S >= L, small-order R, small-order or non-canonically-encoded A, and compare [S]B - [h]A == R bytewise (non-cofactored); an RFC 8032-only Java verifier is too LAX and must be wrapped | all eras (every Ed25519 signature verification: transacti... | [GROUND_TRUTH_PENDING](vectors/address/ADR-33.json) |
| `ADR-34` | Ed25519 verkey/sigkey/signature sizes — sign-key on-disk format is the 32-byte SEED only, never the 64-byte libsodium expanded secret key | all eras | [GROUND_TRUTH_PENDING](vectors/address/ADR-34.json) |
| `ADR-35` | VRF is ALWAYS PraosVRF (IETF draft-03, 80-byte proof) in every era — there is NO era or protocol-version selection; the draft-13 batch-compat variant (128-byte proof) ships and is tested but has no on-chain use | all eras, uniformly — PraosVRF, IETF draft-03, 80-byte pr... | [VERIFIED](vectors/address/ADR-35.json) |
| `ADR-36` | KES VerKey (public-key) derivation at each tree level = plain byte-concatenation hash, NO tag/index byte to distinguish left/right children | all eras (KES is used for block-issuer operational keys t... | [VERIFIED](vectors/address/ADR-36.json) |
| `ADR-37` | KES Sum/CompactSum signature-size growth formulas — mainnet is Sum6KES Ed25519DSIGN Blake2b_256 (448-byte signatures) in EVERY era; CompactSum's base case is 96 bytes, so CompactSum6 = 288 and CompactSum7 = 320 | all eras using KES (Shelley onward). Mainnet uses Sum6KES... | [GROUND_TRUTH_PENDING](vectors/address/ADR-37.json) |
| `ADR-40` | Network = {Testnet, Mainnet} derives Enum giving Testnet=0, Mainnet=1 — matches the CIP-19 address-header network-id nibble | all eras | [VERIFIED](vectors/address/ADR-40.json) |
| `ADR-41` | TxOut address network-id and withdrawal-account network-id are validated per-output/per-withdrawal in the Shelley UTXO rule, not just once globally | all eras from Shelley onward (inherited unchanged through... | [GROUND_TRUTH_PENDING](vectors/address/ADR-41.json) |
| `ADR-42` | Separate, OPTIONAL TxBody-level network-id field (WrongNetworkInTxBody) — Alonzo era onward only, defaults to "always passes" when absent | Alonzo era onward | [GROUND_TRUTH_PENDING](vectors/address/ADR-42.json) |
| `ADR-43` | Stake-pool reward-account network-id was UNVALIDATED before protocol version 5 — a genuine consensus-relevant hard-fork gate on pool registration certificates | Shelley era, protocol-version-gated (pvMajor pv > 4, i.e.... | [GROUND_TRUTH_PENDING](vectors/address/ADR-43.json) |
| `ADR-48` | The LENIENT pointer varint decoder accumulates into a Word64 and silently WRAPS modulo 2^64 — an eleven-group encoding of 2^70 decodes to slot 0 and is NOT clamped, so the other two fields survive | every path that runs decodePtrLenient — address decoding ... | [GROUND_TRUTH_PENDING](vectors/address/ADR-48.json) |
| `ADR-49` | Only the Byron address HASH PREIMAGE is decoded canonically — the outer array, the tag-24 bytestring, and the CRC uint all accept non-minimal CBOR, and such an address is accepted with its raw bytes retained | Byron era, and Shelley+ eras wherever a BootstrapAddress ... | [GROUND_TRUTH_PENDING](vectors/address/ADR-49.json) |
| `ADR-53` | A Byron address's network discriminator feeds the Shelley WrongNetwork UTXO check — a testnet Byron address (attribute key 2 present) in a mainnet TxOut is a validity failure | Byron era (its own check) and Shelley era onward (via the... | [GROUND_TRUTH_PENDING](vectors/address/ADR-53.json) |

### adversarial-ledger

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `ADV-L-01` | CBOR nesting depth is unbounded everywhere; the only limit is the byte budget |  | SPEC_ONLY |
| `ADV-L-03` | every UnitInterval-family field accepts negative denominators and arbitrary bignums before PV 12, and stops accepting them at PV 12 |  | SPEC_ONLY |
| `ADV-L-04` | every supplied vkey and bootstrap witness is verified, needed or not — and there is no cap on how many |  | SPEC_ONLY |
| `ADV-L-09` | ppuWellFormed does not forbid nOpt = 0 below protocol version 11, and a zero nOpt makes the reward calculation error out |  | SPEC_ONLY |
| `ADV-L-17` | the exact invalid_transactions predicate is "strictly increasing", the only check is a range check, and the failure is an ErrorCall — not a DecoderError |  | SPEC_ONLY |
| `ADV-L-18` | three block-validation rules call epochInfoPure on the attacker's header slot, and it throws rather than failing |  | SPEC_ONLY |
| `ADV-L-19` | zip [minBound ..] silently drops everything past index 65535 — in the block's transaction list and in a transaction's outputs |  | SPEC_ONLY |
| `ADV-L-20` | the operational-certificate KES-window check overflows a Word, and two independent predicates are load-bearing for one bound |  | SPEC_ONLY |
| `ADV-L-23` | the ledger does no validation of the header's VRF *output* field at all — its safety rests entirely on the crypto layer deriving the output from the proof, an invariant that changed in cardano-crypto-class 2.2.0.0 |  | SPEC_ONLY |
| `ADV-L-25` | maxBlockBodySize and maxBlockHeaderSize are not enforced by any STS rule — they live in chainChecks, which the ledger only exports |  | SPEC_ONLY |
| `ADV-L-27` | totExUnits sums into an arbitrary-precision Natural, and txscriptfee multiplies that sum before the cap is checked |  | SPEC_ONLY |
| `ADV-L-28` | a redeemer pointer index above 2^31 is a clean SNothing in Haskell and an out-of-bounds access in Java |  | SPEC_ONLY |
| `ADV-L-37` | container-level acceptance rules — duplicate keys in Map-shaped body fields — are still unanswered — UNVERIFIED, not yet swept *(unverified)* |  | SPEC_ONLY |
| `ADV-L-38` | KES verification's acceptance set, beyond the period bound, is unswept — UNVERIFIED, not yet swept *(unverified)* |  | SPEC_ONLY |

### adversarial-network

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `ADV-N-01` | Chain selection is a fold over *arrival order* of a non-transitive relation; an attacker who controls delivery order picks which of two honest nodes lands on which chain |  | SPEC_ONLY |
| `ADV-N-02` | Restart is not a fixed point of chain selection — a node can silently switch chains on restart with no new blocks |  | SPEC_ONLY |

### Decoder acceptance boundaries

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `BND-01` | Non-minimal integer, length and tag heads are accepted by EVERY Shelley+ decoder; the only canonicity enforcement in the tree is Byron's | every wire type in every era from Shelley (PV 2) onwards;... | SPEC_ONLY |
| `BND-02` | A Byron address's AddrType and attribute values are canonical-only — the sole canonicity check reachable from a Shelley+ transaction output | every era from Shelley onwards, wherever a bootstrap (Byr... | SPEC_ONLY |
| `BND-03` | A non-minimal encoding of an already-present element makes it a DUPLICATE — silently deduplicated before PV 9, a decode failure from PV 9 | every Set, Map, VMap and set-like field, all eras | SPEC_ONLY |
| `BND-04` | Sparse-map field keys are read with decodeWord, so 1800 IS field 0 — and duplicates field 0 | TxBody, TxWits, Babbage+ TxOut, PParamsUpdate, Alonzo aux... | SPEC_ONLY |
| `BND-08` | Coin is exactly decodeWord64 at every version — no negatives, no bignums, no 2^64 | fee, total_collateral, current_treasury_value, deposits, ... | SPEC_ONLY |
| `BND-09` | DeltaCoin in an MIR certificate is an UNBOUNDED Integer and accepts bignum tags 2 and 3 | StakeAddressesMIR inside MIRCert, Shelley through Babbage... | SPEC_ONLY |
| `BND-10` | UnitInterval/NonNegativeInterval/PositiveInterval change integer type at PV 12 — negatives and bignums go from ACCEPTED to REJECTED | every BoundedRatio field — pool margin, treasuryCut, mone... | SPEC_ONLY |
| `BND-12` | Every fixed-arity record decoded with decodeRecordNamed accepts INDEFINITE framing at every protocol version — including the block, the transaction, TxIn, TxOut and WitVKey | all eras, PV 2 onwards | SPEC_ONLY |
| `BND-15` | ProtVer has TWO stacked upper bounds — MaxVersion = 13 in the binary layer and eraProtVerHigh + 1 per era | the protocol_version PParams-update field (Shelley PParam... | SPEC_ONLY |
| `BND-20` | AccountAddress (a withdrawal key, a pool reward account) is exactly 29 bytes with exactly four legal header bytes | Withdrawals map keys and StakePoolParams.sppAccountAddres... | SPEC_ONLY |
| `BND-21` | At PV 12 a definite and an indefinite encoding of the same withdrawal key are a DUPLICATE | Withdrawals (tx-body key 5) and every other map or set wh... | SPEC_ONLY |
| `BND-22` | The empty MultiAsset map moves from accepted to rejected at PV 12, one level higher than the inner map did at PV 9 | MaryValue in a TxOut and the mint field, Mary onwards | SPEC_ONLY |
| `BND-25` | There is NO nesting-depth limit anywhere — not in cborg, not in the ledger; the practical ceiling is maxTxSize | transaction metadata, native scripts (Timelock/MultiSig),... | SPEC_ONLY |
| `BND-27` | At PV 12 StakePoolParams has THREE accepted arities, chosen by peeking at slot 3 | every pool registration certificate, PV 12 (Dijkstra) | SPEC_ONLY |
| `BND-31` | Voter reserves tag 5 for a bespoke rejection, and its payload is a BARE hash, not a Credential | Conway and Dijkstra voting procedures | SPEC_ONLY |
| `BND-32` | OSet preserves the WIRE order and rejects duplicates at every version — certificate order is whatever the sender wrote | Conway/Dijkstra certs (tx-body key 4) and proposal_proced... | SPEC_ONLY |
| `BND-33` | Dijkstra's guards field accepts an EMPTY set although its CDDL forbids it, and the FIRST element fixes the element type for the whole list | Dijkstra (PV 12) transaction-body key 14 | SPEC_ONLY |
| `BND-36` | Plutus Data constructor tags — index 6 is tag 127, index 7 is tag 1280, index 127 is tag 1400, and the general form is accepted for EVERY index | every Data value — datums, redeemer data, inline datums —... | SPEC_ONLY |
| `BND-38` | Plutus Data maps KEEP duplicate keys — the one map on the wire that does not deduplicate or reject | every Data map, all eras, every protocol version | SPEC_ONLY |
| `BND-39` | An inline datum's tag 24 is mandatory, its payload must be consumed in full, and there is NO size bound | BinaryData — Babbage+ inline datums and Alonzo+ witness-s... | SPEC_ONLY |
| `BND-41` | BLS keys are FULLY validated at decode (subgroup and infinity); Ed25519 and VRF keys are not validated at all | the PV-12 StakePoolParams BLS key versus every other key ... | SPEC_ONLY |
| `BND-45` | ChainCode and OutputVRF are UNCONSTRAINED below PV 12, and a bootstrap witness's attributes are unconstrained at every version | BootstrapWitness (all eras) and OutputVRF inside every bl... | SPEC_ONLY |
| `BND-46` | The block header's OCert is a 4-element GROUP spliced into BHBody, so the header's arity is 15 — not a nested array | TPraos and Praos block headers, all eras | SPEC_ONLY |
| `BND-47` | EpochInterval is Word32 while EpochNo and SlotNo are Word64 — the three epoch/slot scalars do NOT share a width | poolRetireMaxEpoch (update key 7, all eras) and Conway's ... | SPEC_ONLY |
| `BND-49` | From PV 12 every byte string may be CHUNKED, and every length rule measures the CONCATENATION — except Plutus Data's, which measures each chunk | every byte-string-valued field from PV 12 — AssetName, wi... | SPEC_ONLY |
| `BND-57` | The null convention and the array convention each REJECT what the other requires, and the choice is fixed per field | every optional field on the wire, all eras | SPEC_ONLY |

### CBOR serialisation and hashing

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `CBOR-01` | The 23-element threshold flips definite ↔ indefinite framing | Set, Map, VMap: PV ≥ 2 (at PV < 2 the encoding is definit... | [VERIFIED](vectors/cbor/CBOR-01.json) |
| `CBOR-02` | Set encoding has THREE regimes, and tag 258 is forbidden in the middle one | all Set fields, all eras | [VERIFIED](vectors/cbor/CBOR-02.json) |
| `CBOR-04` | Map duplicate-key handling changes at PV 2 and again at PV 9 | every Map/VMap/IntMap field, all eras — but VMap has no P... | SPEC_ONLY |
| `CBOR-05` | Map keys are emitted in Haskell Ord order, NOT CBOR canonical order | every Map field, all eras | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-05.json) |
| `CBOR-06` | Sparse (Keyed) maps are ALWAYS definite-length, and keys are NOT in ascending order | TxBody, TxWits, TxAuxData, PParamsUpdate, all eras | [VERIFIED](vectors/cbor/CBOR-06.json) |
| `CBOR-07` | TxBody field index table per era (which indices exist where) | all eras | [VERIFIED](vectors/cbor/CBOR-07.json) |
| `CBOR-13` | Block body hash (Shelley/Allegra/Mary) — 3 raw digests concatenated, no CBOR wrapper | Shelley, Allegra, Mary (PV 2..4) | [VERIFIED](vectors/cbor/CBOR-13.json) |
| `CBOR-14` | Block body hash (Alonzo/Babbage/Conway) — 4 segments; the empty isValid segment is ALWAYS hashed | Alonzo, Babbage, Conway (PV 5..11) | [VERIFIED](vectors/cbor/CBOR-14.json) |
| `CBOR-16` | The auxiliary-data segment is a SPARSE map keyed by tx index, with its own 23 threshold | Shelley..Conway | [VERIFIED](vectors/cbor/CBOR-16.json) |
| `CBOR-17` | Aux-data segment index range check, and duplicate index keys only rejected from PV 9 | Shelley..Conway | SPEC_ONLY |
| `CBOR-18` | a duplicate or unsorted invalid_transactions index makes the Haskell decoder raise, not decode | Alonzo, Babbage, Conway, Dijkstra (PV 5..12) | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-18.json) |
| `CBOR-19` | The block wrapper splices raw segment bytes; array arity is 4 / 5 / 2 by era | all eras | [VERIFIED](vectors/cbor/CBOR-19.json) |
| `CBOR-20` | Dijkstra abandons segwit entirely — flat hash, is_valid moved into each transaction | Dijkstra (PV 12) | SPEC_ONLY |
| `CBOR-21` | Segment/MemoBytes hashes are over RECEIVED byte spans; nothing is ever re-encoded on the receive path | all eras | [VERIFIED](vectors/cbor/CBOR-21.json) |
| `CBOR-22` | Mutating a memoized value re-encodes at eraProtVerLow, not the current version | all eras, any code path that *builds or edits* a TxBody /... | SPEC_ONLY |
| `CBOR-24` | Script integrity hash = raw concatenation of redeemer bytes ++ datum bytes ++ language views — with datums OMITTED when empty | Alonzo+ (PV 5+) | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-24.json) |
| `CBOR-25` | PlutusV1 cost models are hashed with an INDEFINITE-length list — a preserved Alonzo bug | Alonzo+ (PV 5+), PlutusV1 only | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-25.json) |
| `CBOR-26` | The PlutusV1 language-view key is DOUBLE-encoded ("silly double bagging"), and views are sorted length-first | Alonzo+ (PV 5+) | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-26.json) |
| `CBOR-29` | Datum hash is over the INNER Plutus-data bytes, not the tag-24 wrapper | Alonzo+ (inline datums: Babbage+) | [VERIFIED](vectors/cbor/CBOR-29.json) |
| `CBOR-35` | MultiAsset zero quantities — silently PRUNED before PV 9, REJECTED from PV 9 | Mary+ (PV 4+) | SPEC_ONLY |
| `CBOR-38` | Address decoding — pre-Babbage tolerated trailing garbage and CROPPED it; the compact form differs from the received bytes | all eras; the pivots are PV 7 (Babbage) and PV 9 (Conway) | SPEC_ONLY |
| `CBOR-39` | Ptr components that overflow are normalised to Ptr 0 0 0 before PV 9 | pointer addresses and the Ptr CBOR group, PV < 9 | SPEC_ONLY |
| `CBOR-41` | Every UnitInterval/NonNegativeInterval/PositiveInterval on the wire is ALWAYS tagged 30, at every version | every UnitInterval / NonNegativeInterval / PositiveInterv... | [VERIFIED](vectors/cbor/CBOR-41.json) |
| `CBOR-43` | Maybe/StrictMaybe are encoded as a 0- or 1-element ARRAY, not null | all eras; the null convention is the rule in every pool c... | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-43.json) |
| `CBOR-56` | IPv4/IPv6 are encoded LITTLE-ENDIAN inside a bytestring | pool relays, all eras | [VERIFIED](vectors/cbor/CBOR-56.json) |
| `CBOR-60` | Byron addresses are recognised by the leading byte 0x82 and decoded as full Byron CBOR | bootstrap (Byron) addresses in all eras | SPEC_ONLY |
| `CBOR-61` | Redeemers switch from a LIST of flat records to a MAP at PV 9, and the list form is forbidden at PV 12 | Alonzo+ (TxWits key 5) | [VERIFIED](vectors/cbor/CBOR-61.json) |
| `CBOR-63` | TxWits field indices — non-monotonic encoder order, and PlutusV4 has NO witness-set index | Shelley..Dijkstra | [VERIFIED](vectors/cbor/CBOR-63.json) |
| `CBOR-64` | Shelley/Alonzo script witnesses are a bare LIST of scripts, re-hashed on decode | all eras | [VERIFIED](vectors/cbor/CBOR-64.json) |
| `CBOR-66` | Auxiliary data has THREE wire shapes discriminated by token type; the Alonzo shape uses a MANDATORY tag 259 | Alonzo+ decoders (must accept all three) | [VERIFIED](vectors/cbor/CBOR-66.json) |
| `CBOR-69` | THREE different numberings exist for the four Plutus languages | Alonzo+ | [VERIFIED](vectors/cbor/CBOR-69.json) |
| `CBOR-71` | Timelock scripts are a strict superset of Shelley MultiSig, sharing tags and the script-hash prefix | Allegra+ | SPEC_ONLY |
| `CBOR-75` | Dijkstra transactions have TWO wire shapes, and the is_valid flag sits in a different position in each | Dijkstra (PV 12) | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-75.json) |
| `CBOR-80` | Babbage+ TxOut has TWO wire shapes — the encoder emits the legacy 2/3-element ARRAY whenever there is no inline datum and no reference script | Babbage, Conway, Dijkstra (TxBody keys 1 and 16) | [VERIFIED](vectors/cbor/CBOR-80.json) |
| `CBOR-81` | Alonzo+ transaction size for the min-fee rule is computed over a 3-element encoding WITHOUT is_valid, at eraProtVerLow | Shelley..Dijkstra (getMinFeeTx / MaxTxSizeUTxO) | [VERIFIED](vectors/cbor/CBOR-81.json) |
| `CBOR-82` | The Alonzo..Conway top-level transaction is a 4-element array with is_valid BEFORE the auxiliary data — and the decoder also accepts 3 | Alonzo, Babbage, Conway (PV 5..11) | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-82.json) |
| `CBOR-83` | StakePoolParams gains an optional BLS key at PV >= 12, and the decoder PEEKS to decide whether it is present | Dijkstra (PV 12); every pool registration certificate | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-83.json) |
| `CBOR-84` | Witness-set duplicate and emptiness rules differ PER KEY and per version — Plutus scripts reject duplicates from PV 9, everything else from PV 12 | Alonzo..Dijkstra TxWits keys 0..4, 6, 7 (this replaces th... | SPEC_ONLY |
| `CBOR-85` | A witness set with no key 5 still contributes the era-default empty Redeemers bytes to the script-integrity preimage | Alonzo+ (script integrity hash, TxBody key 11) | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-85.json) |
| `CBOR-86` | A language enabled without a cost model contributes f6 (null) to its language view, not an empty list | Alonzo+ (script integrity hash) | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-86.json) |

### CDDL specification versus code

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `CDL-02` | Shelley's script_n_of_k threshold is int32 in the CDDL and 64-bit Int in the decoder | Shelley only (PV 2). Allegra onwards the CDDL says int64,... | SPEC_ONLY |
| `CDL-04` | unit_interval / nonnegative_interval components are uint in the CDDL but arbitrary-precision *signed* integers in the decoder, until PV 12 | Shelley..Conway, PV 2..11, every UnitInterval / NonNegati... | SPEC_ONLY |
| `CDL-05` | Mary/Alonzo/Babbage accept an empty inner asset map, which every multiasset rule forbids | Mary, Alonzo, Babbage (PV 4..8), both the output value an... | SPEC_ONLY |
| `CDL-10` | nonempty_oset, nonempty_set and nonempty_list are byte-for-byte identical CDDL rules with three different decoder semantics | Conway (PV 9..11) and Dijkstra (PV 12) | SPEC_ONLY |
| `CDL-18` | alonzo.cddl key 17 is labelled "ada per utxo byte" but Alonzo's key 17 is ada per 8-byte *word* | Alonzo (PV 5..6) versus Babbage+ (PV 7..) | SPEC_ONLY |
| `CDL-21` | Byron twit lists four alternatives; the decoder implements two | Byron (PV 0..1) | SPEC_ONLY |
| `CDL-22` | Byron addrtype allows 1 (Script) and any value above 2; the decoder accepts only 0 and 2 | Byron (PV 0..1), and every later era that must parse a By... | SPEC_ONLY |
| `CDL-25` | Byron blocksig lists three alternatives; the decoder accepts only tag 2 | Byron main blocks (PV 0..1) | SPEC_ONLY |
| `CDL-29` | Inside one Byron block, [* x] means indefinite-length in most positions and definite-length in one | Byron (PV 0..1) | SPEC_ONLY |
| `CDL-33` | address = bytes plus a comment table — and the table lists header patterns the decoder rejects, while the network id is one bit, not four | every era; the comment block is byte-identical in all sev... | SPEC_ONLY |
| `CDL-38` | The two transaction_output forms are not interchangeable — the CDDL comment saying so is wrong | Babbage..Dijkstra (PV 7..12) | SPEC_ONLY |
| `CDL-41` | Dijkstra's guards in key-hash form is normalised to credentials on decode and re-encodes as a different byte string | Dijkstra (PV 12), transaction-body key 14, both TxBody To... | SPEC_ONLY |
| `CDL-44` | Inside one Byron block, the TxAux pair is definite-length while the list holding it is indefinite-length | Byron (PV 0..1), the block body's txPayload | SPEC_ONLY |

### Chain selection, HFC, time

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `SEL-01` | The chain order is blockNo first, and only *then* the protocol tiebreaker | all protocols, all eras | SPEC_ONLY |
| `SEL-02` | "Strictly better" — equal-preference chains never cause a switch | all protocols | SPEC_ONLY |
| `SEL-03` | Ord SelectView is not the same relation as preferCandidate | Praos/TPraos with RestrictedVRFTiebreaker (Conway onwards) | SPEC_ONLY |
| `SEL-04` | The opcert-issue-number tiebreaker is armed only when *both* the slot and the issuer are identical | Praos and TPraos, all Shelley-based eras; behaviour chang... | SPEC_ONLY |
| `SEL-05` | The VRF tiebreaker prefers the lower VRF output | Praos and TPraos, all Shelley-based eras | SPEC_ONLY |
| `SEL-06` | RestrictedVRFTiebreaker 5 — the exact bound, and that it is symmetric and inclusive | Conway and later Shelley-based eras (the flavour is chose... | [GROUND_TRUTH_PENDING](vectors/chainsel/SEL-06.json) |
| `SEL-07` | The restricted tiebreaker makes the chain order non-transitive — deliberately | Conway+ | SPEC_ONLY |
| `SEL-08` | There is no self-issued tiebreaker any more — but there used to be | all Shelley-based eras from ouroboros-network PR #3688 (m... | SPEC_ONLY |
| `SEL-09` | TPraos and Praos tiebreak on different VRF values | TPraos (Shelley, Allegra, Mary, Alonzo) vs Praos (Babbage... | SPEC_ONLY |
| `SEL-10` | Cross-era ties between Byron and any Shelley-based era are always EQ | the Byron/Shelley boundary of CardanoBlock | SPEC_ONLY |
| `SEL-11` | Cross-era Shelley ties use the newer era's ChainOrderConfig | the Babbage/Conway boundary (the only place where the fla... | SPEC_ONLY |
| `SEL-12` | The FlipArgs path must preserve ours/cand orientation | HFC cross-era selection | SPEC_ONLY |
| `SEL-13` | Byron's tiebreaker is "EBB beats non-EBB at equal block number" | Byron (PBFT) | SPEC_ONLY |
| `SEL-15` | Empty-fragment cases in preferAnchoredCandidate are not "length 0 vs length n" | ChainDB chain selection, all eras | SPEC_ONLY |
| `SEL-16` | k counts blocks, never slots, and the immutable tip is the anchor of a fragment of length ≤ k | all eras | SPEC_ONLY |
| `SEL-18` | A candidate is discarded when the rollback is heavier than the new suffix — the check is >, not >= | all eras | SPEC_ONLY |
| `SEL-19` | switchTo is allowed to roll back only within the current fragment; deeper is a hard error | all eras | SPEC_ONLY |
| `SEL-27` | Era bounds — lower inclusive, upper exclusive — but the *query* guards treat the upper bound as inclusive for the four "pure" translations | all eras | SPEC_ONLY |
| `SEL-28` | A Qry must be answered entirely within one era, and the first era that can answer it wins | all queries | SPEC_ONLY |
| `SEL-29` | The complete list of PastHorizon conditions | all eras | SPEC_ONLY |
| `SEL-30` | slotToEpoch / epochToSlot arithmetic "lines up all slots" across eras with different epoch sizes | Byron (21600 slots/epoch) → Shelley (432000 slots/epoch) | SPEC_ONLY |
| `SEL-31` | mkUpperBound and slotToEpochBound — the exact safe-zone arithmetic | all eras with StandardSafeZone | SPEC_ONLY |
| `SEL-37` | reconstructSummary — three transition states, and the "known transition, unknown next era" corner | HFC | SPEC_ONLY |
| `SEL-38` | A hard fork transition only becomes *known* once the update is k blocks deep | Shelley-based eras with TriggerHardForkAtVersion | SPEC_ONLY |
| `SEL-39` | The forecast range is [tipSlot+1, tipSlot+1+stabilityWindow) — with the tip slot itself always answerable | all Shelley-based eras (TPraos and Praos are identical here) | SPEC_ONLY |
| `SEL-41` | Cross-era forecast bound is min of two independent constraints — and drops the current era's when the tip is at the boundary | Shelley→Shelley era transitions | SPEC_ONLY |
| `SEL-42` | Byron→Shelley forecasting throws away the Byron view and starts the window at the Shelley era's first slot | the Byron→Shelley boundary only | SPEC_ONLY |
| `SEL-50` | Ticking to a slot at or past the next era's first slot performs the era transition — and can cross several eras at once | HFC | SPEC_ONLY |
| `SEL-51` | tickChainDepState rotates the Praos nonces exactly once, no matter how many epochs are skipped | Praos (Babbage+); TPraos has the analogous single TICKN | SPEC_ONLY |
| `SEL-58` | When several candidates are preferable, the ChainDB validates them in Ord order — not preferCandidate order | ChainDB chain selection, all eras | SPEC_ONLY |
| `SEL-62` | Crossing Alonzo→Babbage translates the ChainDepState, and the two nonce fields do not map one-to-one | the Alonzo→Babbage boundary (mainnet epoch 365) — the TPr... | SPEC_ONLY |

### Node config, genesis, topology

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `CFG-05` | RequiresNetworkMagic defaults to RequiresNoMagic when omitted | all current node versions | SPEC_ONLY |
| `CFG-08` | ExperimentalHardForksEnabled gates whether Dijkstra genesis/hard-fork keys are parsed at all | all current node versions with a Dijkstra era defined | SPEC_ONLY |
| `CFG-23` | ShelleyGenesis.systemStart is ISO-8601 UTC text; Byron's startTime is a raw Unix-epoch-seconds integer | all current node versions | SPEC_ONLY |
| `CFG-24` | Bounded-rational genesis fields (activeSlotsCoeff, protocol-param ratios) accept either a decimal number or a {"numerator":…,"denominator":…} object, with a hard-coded max-decimals cap on the decimal form | all current node versions | SPEC_ONLY |
| `CFG-27` | Alonzo costModels accepts either a parameter-name-keyed JSON object or a plain JSON array of integers, per language | all current node versions | SPEC_ONLY |
| `CFG-28` | The Alonzo (PlutusV1) cost-model parameter *names* used in genesis JSON differ from Plutus's own ParamName names for 6 parameters — this fixes the canonical array ordering | all current node versions | SPEC_ONLY |
| `CFG-29` | Conway's plutusV3CostModel must be a plain JSON array — the object/map form legal for Alonzo's costModels is *not* accepted here | all current node versions | SPEC_ONLY |
| `CFG-31` | Genesis hash algorithm differs by era: Byron hashes *re-serialized canonical JSON*; Shelley/Alonzo/Conway/Dijkstra hash the *raw file bytes* — neither is "hash the parsed value" | all current node versions | SPEC_ONLY |
| `CFG-32` | Byron genesis numeric values are encoded as JSON *strings*, not numbers — the rule is per Haskell type in cardano-prelude's canonical-JSON instances, not per magnitude | all current node versions | SPEC_ONLY |

### Fees, value arithmetic, deposits

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `FEE-01` | Shelley-MA scaledMinDeposit derives coinsPerUTxOWord at runtime, not from a protocol parameter | Mary only. Allegra's getMinCoinTxOut pp _txOut = pp ^. pp... | SPEC_ONLY |
| `FEE-02` | Alonzo coinsPerUTxOWord is a real protocol param, and utxoEntrySize adds a flat dataHashSize surcharge | Alonzo | [VERIFIED](vectors/fees/FEE-02.json) |
| `FEE-03` | Babbage/Conway/Dijkstra min-UTxO measures the WHOLE TxOut as it arrived on the wire (not just the Value, and not a re-serialisation) | Babbage, Conway, Dijkstra (Conway/Dijkstra reuse babbageM... | [GROUND_TRUTH_PENDING](vectors/fees/FEE-03.json) |
| `FEE-05` | Val.size ada-only fast path is a hardcoded constant 2, documented as WRONG for Mary | Mary onward (MaryValue is reused as the Value type throug... | SPEC_ONLY |
| `FEE-06` | Exact Value representation-size formula (bytes) and its magic constants | Mary onward, wherever Val.size is used (Alonzo min-ada, e... | SPEC_ONLY |
| `FEE-07` | maxValSize is a HARDCODED CONSTANT (4000) in Allegra/Mary, only becomes a real protocol parameter from Alonzo | Allegra, Mary vs. Alonzo+. In Allegra the check is vacuou... | SPEC_ONLY |
| `FEE-08` | maxValSize check uses real CBOR byte length, NOT the Val.size word-count formula — two unrelated "size" concepts | All eras from Allegra onward | SPEC_ONLY |
| `FEE-09` | isMultiAssetSmallEnough (Word16 compact-offset limit, 65535) is a SEPARATE hard cap from maxValSize | Mary onward, enforced at decode time. Corrected 2026-09-0... | SPEC_ONLY |
| `FEE-10` | Zero-quantity MultiAsset entries: decode behaviour is PROTOCOL-VERSION-GATED (silently pruned -> hard rejected) | pre-Conway (protocol version < 9): silently pruned; Conwa... | SPEC_ONLY |
| `FEE-12` | A negative asset quantity CANNOT be decoded into a TxOut's Value at all — the decoder itself is unsigned (Word64-based); only the Mint field's decoder is signed (Int64-bounded) | All eras from Mary onward | SPEC_ONLY |
| `FEE-13` | canonicalMapUnion (MultiAsset's <>) self-prunes results that sum to exactly zero | All eras — governs every Value/MultiAsset addition (<+>/<... | SPEC_ONLY |
| `FEE-14` | Deposit refunds always use the amount stored at registration time, never the current PParam — true since Shelley, not a Conway novelty | All eras Shelley through Dijkstra (stake key deposits) | SPEC_ONLY |
| `FEE-15` | Pool re-registration never re-charges or refunds the deposit — deposit is fixed at first registration | All eras with POOL/DELEG rule (Shelley onward) | SPEC_ONLY |
| `FEE-16` | Pool deposit refund at retirement uses the stored per-pool deposit; if reward account is unregistered, refund goes to treasury instead of being lost | All eras with POOLREAP (Shelley onward) | SPEC_ONLY |
| `FEE-19` | Governance-action deposit refund at epoch boundary is conditional on the return account still being registered; unclaimed amounts go to treasury | Conway, Dijkstra | SPEC_ONLY |
| `FEE-23` | Babbage+ collateral sufficiency/equality checks use NET collateral (inputs minus collateral-return output), not gross collateral input sum | Babbage, Conway, Dijkstra | SPEC_ONLY |
| `FEE-25` | On Phase-2 script failure, the fee actually collected equals net collateral (collAdaBalance), added to the fee pot; the return output becomes a real UTxO entry | Babbage, Conway, Dijkstra | SPEC_ONLY |
| `FEE-28` | DeltaCoin is a distinct signed newtype used for reserves/treasury/fee deltas each epoch boundary | Shelley onward, RewardUpdate, InstantaneousRewards (MIR),... | SPEC_ONLY |
| `FEE-29` | monetary expansion (rho) formula — floor rounding, min 1 eta cap, and a d >= 0.8 short-circuit | Shelley onward (decentralization param d is forced to 0 p... | SPEC_ONLY |
| `FEE-30` | treasury cut (tau) formula — floor rounding applied to (fees + deltaR1), not to fees alone | Shelley onward | SPEC_ONLY |
| `FEE-34` | Coin CBOR decode of the base type only ever reads Word64, never arbitrary-precision — a decoded Coin is implicitly bounded even though the type is Integer | all eras | SPEC_ONLY |
| `FEE-35` | Conway reference-script fee tiering — exact exponential formula, per-tier floor, hardcoded 25,600-byte tier and 1.2x multiplier | Conway, Dijkstra | [VERIFIED](vectors/fees/FEE-35.json) |
| `FEE-36` | ppRefScriptCostMultiplierG (1.2x) and ppRefScriptCostStrideG (25,600 bytes) are HARDCODED CONSTANTS disguised as protocol-parameter accessors — not updatable via governance | Conway, Dijkstra (same mechanism as FEE-37, different con... | SPEC_ONLY |
| `FEE-37` | ppMaxRefScriptSizePerTxG (204,800 bytes) and ppMaxRefScriptSizePerBlockG (1,048,576 bytes) are ALSO hardcoded constants, not real protocol parameters | Conway, Dijkstra (same mechanism as FEE-36 — read the two... | SPEC_ONLY |
| `FEE-39` | Block-level reference-script size accounting is protocol-version-gated: independent per-tx sums (PV<=10) vs. a running intra-block UTxO accumulator (PV>10) | Conway (PV 9-10 vs PV 11+), Dijkstra | SPEC_ONLY |
| `FEE-40` | The transaction "size" used for both minFeeTx and maxTxSize is a synthetic re-serialization — distinct from the real on-chain (segwit) encoding AND from the mempool-submission encoding | All eras from Shelley onward (Alonzo+ additionally drops ... | SPEC_ONLY |
| `FEE-41` | Plutus script execution-unit fee (txscriptfee) rounds with CEILING on the combined mem+step cost — opposite rounding direction from the reference-script tier fee (FEE-35, floor) and monetary expansion (floor) | Alonzo onward (part of every minFeeTx calculation once an... | SPEC_ONLY |
| `FEE-42` | maxTxExUnits (per-transaction, pointwise) and maxBlockExUnits (block-wide sum, pointwise) are two structurally separate checks enforced in two different STS rules | Alonzo onward | SPEC_ONLY |
| `FEE-46` | The Allegra/Mary min-UTxO RULE is miswired in the current source — pointwise (<) can never fire for an output holding a positive token, so Mary's min-ada is unenforced for multi-asset outputs | Allegra (PV 3) and Mary (PV 4). Mary has no UTXO rule of ... | SPEC_ONLY |
| `FEE-47` | Babbage+ TxOut has two legal wire shapes and each is priced by its own decoded byte span | Babbage, Conway, Dijkstra (TxBody output fields 1 and 16) | SPEC_ONLY |
| `FEE-48` | Babbage collateral inputs MAY carry native tokens, provided the collateral-return output takes every one of them back | Babbage, Conway, Dijkstra. In Alonzo the rule is uncondit... | SPEC_ONLY |
| `FEE-49` | Conway's deposit total in the balance equation includes DRep deposits and proposal deposits, and produced includes the treasury donation | Conway, Dijkstra (Shelley through Babbage have only the s... | SPEC_ONLY |
| `FEE-50` | The minimum-fee formula is a three-term composition that grows by one term per era — and the size term multiplies a Word32 | All eras from Shelley onward. FEE-40 covers the size term... | SPEC_ONLY |
| `FEE-51` | A redeemer-less transaction still has its collateral inputs resolved and its collateral-return output size-checked | Babbage, Conway, Dijkstra (Alonzo has no collateral-retur... | SPEC_ONLY |
| `FEE-52` | POOLREAP aggregates refunds per reward account before the registered/unregistered split, and reduces the deposit pot by the STORED deposits | All eras with POOLREAP (Shelley onward). FEE-16 covers th... | SPEC_ONLY |
| `FEE-53` | At PV < 9 the MultiAsset size cap is measured AFTER zero-pruning, so the same bytes can pass at PV 8 and fail at PV 9 for a different reason | Mary onward, at the PV 8 / PV 9 boundary. Combines FEE-09... | SPEC_ONLY |
| `FEE-54` | Every Alonzo ada-only output must hold at least 999,978 lovelace on mainnet — a directly checkable number the min-ada formula never states | Alonzo (PV 5-6). Babbage onward replaces the word formula... | SPEC_ONLY |

### Conway/Dijkstra governance

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `GOV-01` | RATIFY runs against an epoch-boundary snapshot, not live state | Conway, Dijkstra; all protocol versions | [VERIFIED](vectors/governance/GOV-01.json) |
| `GOV-02` | SPO acceptance denominator is pdTotalActiveStake − abstainStake, not the sum of votes | Conway, Dijkstra; all PVs | [VERIFIED](vectors/governance/GOV-02.json) |
| `GOV-03` | SPO *default* (non-)vote is action-type- and protocol-version-dependent | Conway, Dijkstra; behaviour differs at PV9 vs PV≥10 | [VERIFIED](vectors/governance/GOV-03.json) |
| `GOV-05` | DRep denominator excludes unregistered *and* expired DReps entirely | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-05.json) |
| `GOV-06` | DRepAlwaysNoConfidence is always in the DRep denominator; DRepAlwaysAbstain never is | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-06.json) |
| `GOV-07` | committee acceptance counts *members*, not stake, and a non-voting member is a No | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-07.json) |
| `GOV-08` | many cold credentials sharing one hot credential produce many votes | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-08.json) |
| `GOV-09` | committeeMinSize is compared against the count of active members, and is skipped during bootstrap | Conway, Dijkstra; the bootstrap escape only at PV9 | [VERIFIED](vectors/governance/GOV-09.json) |
| `GOV-10` | SNothing threshold rejects; a 0 threshold auto-accepts (even for bodies forbidden to vote) | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-10.json) |
| `GOV-12` | which bodies may vote on which action — the full table, incl. the "forbidden ⇒ accepts" cases | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-12.json) |
| `GOV-13` | UpdateCommittee uses the *no-confidence* thresholds only when there is literally no committee — an emptied committee is still SJust | Conway, Dijkstra | [GROUND_TRUTH_PENDING](vectors/governance/GOV-13.json) |
| `GOV-14` | SPOs vote on a ParameterChange only if it touches the SecurityGroup — and the exact membership matters | Conway (PV9-11); Dijkstra adds members — see GOV-54 | [VERIFIED](vectors/governance/GOV-14.json) |
| `GOV-15` | DRep threshold for ParameterChange is the maximum over the touched groups, and minBound for an empty update | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-15.json) |
| `GOV-16` | bootstrap phase is pvMajor == 9 exactly | Conway PV9 only | [VERIFIED](vectors/governance/GOV-16.json) |
| `GOV-18` | during bootstrap all DRep thresholds are forced to 0, so the DRep body auto-accepts | Conway PV9 | [VERIFIED](vectors/governance/GOV-18.json) |
| `GOV-19` | GovActionId index is the position in the OSet ordering of proposalProcedures | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-19.json) |
| `GOV-21` | proposal expiry — gasExpiresAfter = proposedIn + govActionLifetime, removed only when gasExpiresAfter < reCurrentEpoch | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-21.json) |
| `GOV-23` | delayingAction set, and rsDelayed is reset at every pulser start — the delay is *within one pass* | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-23.json) |
| `GOV-24` | STALE COMMENT — a delayed proposal does *not* get its expiry extended | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-24.json) |
| `GOV-25` | competing proposals are considered in a global priority order, then submission order, in one sequential fold | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-25.json) |
| `GOV-26` | prevActionAsExpected — only *parented* actions are chained; TreasuryWithdrawals and InfoAction are always "as expected" | Conway, Dijkstra | [GROUND_TRUTH_PENDING](vectors/governance/GOV-26.json) |
| `GOV-28` | enactment prunes siblings + their descendants; expiry prunes descendants | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-28.json) |
| `GOV-29` | refund destination is the proposal's return-account credential; if the account is gone the deposit goes to the treasury | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-29.json) |
| `GOV-31` | treasury-withdrawal sum check is cumulative within a RATIFY pass, against a snapshot treasury | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-31.json) |
| `GOV-32` | at the boundary, withdrawals to accounts that vanished are silently dropped and the funds stay in the treasury | Conway, Dijkstra | [GROUND_TRUTH_PENDING](vectors/governance/GOV-32.json) |
| `GOV-34` | UpdateCommittee semantics — remove first, then union with additions, threshold always replaced | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-34.json) |
| `GOV-35` | validCommitteeTerm is re-evaluated at ratification time against the current epoch | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-35.json) |
| `GOV-36` | elected committee members may serve through their expiry epoch inclusive — the maxTermLength = 0 case | Conway, Dijkstra PV≥10 | [VERIFIED](vectors/governance/GOV-36.json) |
| `GOV-37` | CommitteeState entries survive re-election — a resigned member must be *removed* before re-adding | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-37.json) |
| `GOV-40` | DRep expiry is currentEpoch + drepActivity − numDormantEpochs, except at PV9 | Conway, Dijkstra; PV9 differs | [VERIFIED](vectors/governance/GOV-40.json) |
| `GOV-41` | the dormant-epoch mechanism — increment condition, reset trigger, and the "already too far gone" exclusion | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-41.json) |
| `GOV-42` | voting refreshes the DRep's expiry for every DRep that voted in the transaction | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-42.json) |
| `GOV-43` | dormancy/voting-expiry updates and withdrawal draining always run before certificates; at PV≥11 they move rule and split the failure | Conway PV9-10 vs PV11+, Dijkstra | [VERIFIED](vectors/governance/GOV-43.json) |
| `GOV-45` | the DRep voting stake includes account balance + instant stake + proposal deposits, and drops delegations to unregistered credential DReps | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-45.json) |
| `GOV-46` | SPO voting stake comes from the mark snapshot, not the leader-schedule snapshot | Conway, Dijkstra; the *point* in EPOCH at which the mark ... | [VERIFIED](vectors/governance/GOV-46.json) |
| `GOV-53` | Dijkstra reuses Conway RATIFY/ENACT verbatim, but sub-transactions get their own GovActionId namespace | Dijkstra | [GROUND_TRUTH_PENDING](vectors/governance/GOV-53.json) |
| `GOV-54` | Dijkstra promotes the ref-script parameters and adds Leios parameters — all NetworkGroup + SecurityGroup | Dijkstra | [GROUND_TRUTH_PENDING](vectors/governance/GOV-54.json) |
| `GOV-56` | %? returns 0 on a zero denominator — "nobody can vote" is a rejection, not an acceptance | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-56.json) |
| `GOV-59` | Dijkstra's EPOCH takes the mark snapshot last — after POOLREAP, enactment, refunds and HARDFORK | Dijkstra (Conway orders the same steps differently — see ... | [VERIFIED](vectors/governance/GOV-59.json) |
| `GOV-60` | HARDFORK runs only when the protocol version changes, and rebuilds every DRep delegation at major 10 | Conway, Dijkstra (EraRule "HARDFORK" DijkstraEra = Conway... | [VERIFIED](vectors/governance/GOV-60.json) |
| `GOV-61` | at PV9 a delegation to an unregistered DRep is legal, and re-delegation leaves the old reverse edge behind | Conway PV9 vs PV≥10; Dijkstra reuses Conway DELEG (Dijkst... | [VERIFIED](vectors/governance/GOV-61.json) |
| `GOV-66` | a ParameterChange enacted earlier in a pass changes the thresholds for later actions in the same pass | Conway, Dijkstra | [VERIFIED](vectors/governance/GOV-66.json) |
| `GOV-68` | pdTotalActiveStake can never be zero — the SPO denominator only collapses through abstention | Conway, Dijkstra | [GROUND_TRUTH_PENDING](vectors/governance/GOV-68.json) |

### Era translation and hard fork

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `HFK-01` | Byron address bytes are wrapped verbatim into a Shelley bootstrap address, never re-derived | Byron → Shelley (protocol version 1 → 2) | SPEC_ONLY |
| `HFK-02` | TxId hashes are byte-reinterpreted across the Byron/Shelley hash-algorithm boundary | Byron → Shelley | SPEC_ONLY |
| `HFK-04` | Byron genesis/delegation verification keys are never translated — GenDelegs comes 100% from the Shelley genesis file | Byron → Shelley | SPEC_ONLY |
| `HFK-05` | Shelley PParams right after the hard fork come 100% from the Shelley genesis file — there is no Byron→Shelley protocol-parameter mapping function anywhere in the codebase | Byron → Shelley | SPEC_ONLY |
| `HFK-08` | AVVM/bootstrap-redeemer addresses are stashed at the Byron→Shelley boundary, then deleted and refunded to reserves at the *next* hard fork, Shelley→Allegra | Byron → Shelley (stash) and Shelley → Allegra (delete + r... | SPEC_ONLY |
| `HFK-10` | sgSystemStart on mainnet is the *Byron* genesis launch time (2017-09-23), not the Shelley hard-fork date — slot 0 is continuous across the boundary | Byron → Shelley; every subsequent era's EraParams/wall-cl... | SPEC_ONLY |
| `HFK-11` | The "submit before end of epoch" boundary is firstSlotNextEpoch − 2 × stabilityWindow, and stabilityWindow = ⌈3k/f⌉ — i.e. effectively ⌈6k/f⌉ slots before the epoch end, not "2k" | Shelley through Babbage (PPUP/Update mechanism; removed i... | SPEC_ONLY |
| `HFK-12` | The candidate-nonce freeze point is 3k/f through Babbage and 4k/f only from Conway — the ledger's 4k/f randomnessStabilisationWindow drives RUPD, not the nonce | The candidate-nonce freeze, era-gated: Shelley, Allegra, ... | SPEC_ONLY |
| `HFK-13` | pvCanFollow — the only two legal protocol-version bumps | Shelley through Babbage Update/PPUP proposals; reused by ... | SPEC_ONLY |
| `HFK-14` | The PPUP/Update mechanism is *completely removed* from Conway onward — it is a VoidEraRule, enforced at the type level | Conway (protocol version 9+) onward | SPEC_ONLY |
| `HFK-15` | Conway's HardForkInitiation governance action reuses the exact same pvCanFollow bump rule as the old PPUP mechanism | Conway (protocol version 9+) | SPEC_ONLY |
| `HFK-16` | Conway's "bootstrap phase" is pvMajor == 9 *exactly*, not pvMajor >= 9 | Conway protocol version 9 only (not 10 or 11) | SPEC_ONLY |
| `HFK-17` | During bootstrap phase (Conway PV9 only), only ParameterChange, HardForkInitiation, and InfoAction proposals are allowed | Conway protocol version 9 only | SPEC_ONLY |
| `HFK-19` | Byron's protocol-version bump requires a candidate confirmed at least 4k slots before the new epoch — and takes effect only at the epoch boundary, not immediately | Byron (protocol version 0/1) update mechanism — this is w... | SPEC_ONLY |
| `HFK-20` | Byron's endorsement threshold is floor(stakeRatio × numGenesisKeys) — mainnet's exact worked value is 4-of-7, not a simple majority | Byron update mechanism | SPEC_ONLY |
| `HFK-28` | ConwayGenesis's delegs/initialDReps fields are IGNORED by the real Babbage→Conway hard-fork translation — they are only consumed by a *separate* genesis-network bootstrap code path | Babbage → Conway (protocol version 8 → 9); specifically t... | SPEC_ONLY |
| `HFK-30` | The interim constitutional committee and constitution at the Babbage→Conway hard fork come wholly from the Conway genesis file — mainnet's exact values are 7 members, 2/3 threshold, epoch-580 expiry each | Babbage → Conway (the "Chang #1" hard fork) | SPEC_ONLY |
| `HFK-31` | A landmine, documented in-source: the DRep-pulser's EnactState must be seeded from the *same* translated EnactState used for the current GovState, or the first EPOCH rule call resets the pulser | Babbage → Conway | SPEC_ONLY |
| `HFK-33` | ProtVer becomes non-updatable via ParameterChange starting in Conway (toNoUpdate) | Conway onward | SPEC_ONLY |
| `HFK-36` | Byron's genesis hash is computed over re-rendered canonical JSON, not the raw file bytes — the opposite of every later era | Byron genesis specifically; contrast with HFK-37 for ever... | SPEC_ONLY |
| `HFK-37` | Shelley/Alonzo/Conway genesis hashes are computed as blake2b-256 of the raw file bytes, exactly as read from disk (whitespace-sensitive) | Shelley, Alonzo, Conway and Dijkstra — all four readGenes... | [VERIFIED](vectors/hardfork/HFK-37.json) |
| `HFK-38` | The TPraos initial epoch nonce is *literally* Nonce(blake2b-256(shelley-genesis-file-bytes)) — computed in cardano-node's config layer, not in consensus or the ledger | Byron → Shelley (and any pure-Shelley-genesis network) | SPEC_ONLY |
| `HFK-41` | EraParams/SafeZone — the consensus-side horizon that bounds when wall-clock↔slot translation is safe, and why it must be a *double* safe zone | All eras; the mechanism that governs whether a future har... | SPEC_ONLY |
| `HFK-42` | TriggerHardForkAtVersion on mainnet always equals the next era's eraProtVerLow — and the Shelley-side HFC additionally waits for k *blocks* (not slots) past the PPUP voting deadline before it will report the transition epoch to the Hard Fork Combinator as certain | Every Shelley-based era boundary (Shelley→Allegra→Mary→Al... | SPEC_ONLY |
| `HFK-43` | Byron's consensus-side hard-fork trigger accepts a candidate by *either* of two independent stability paths — 2k *slots* (the ledger's own verdict) or k *blocks* — a third and fourth threshold distinct from the ledger's 4k-slot/4-of-7-key confirmation rule (HFK-19/20) | Byron → Shelley specifically | SPEC_ONLY |
| `HFK-45` | Babbage→Conway ledger-state translation silently discards any still-pending genesis-key ProposedPPUpdates from the old PPUP mechanism | Babbage → Conway boundary (the "Chang #1" hard fork) | SPEC_ONLY |
| `HFK-46` | Legacy pointer-address (Ptr) instant-stake balances have no representation in Conway and are silently dropped at the Babbage/Conway boundary | Babbage → Conway boundary, UTxOState translation | SPEC_ONLY |
| `HFK-47` | Conway has an intra-era HARDFORK rule that rewrites ledger state at protocol versions 10 and 11 — a hard fork inside an era, with no TranslateEra instance anywhere | Conway, at the epoch boundary on which the protocol versi... | SPEC_ONLY |
| `HFK-48` | The input/reference-input disjointness check moves out of the UTXO rule at PV11 and becomes a PlutusV3-context-only check | Conway. Enforced for every transaction at PV9–10; enforce... | SPEC_ONLY |
| `HFK-49` | The hard-fork combinator translates the un-ticked old-era state and only then ticks it in the new era — every era-translation vector depends on this ordering | Every era boundary; the precondition under which every fi... | SPEC_ONLY |
| `HFK-50` | Block-level reference-script size is measured against the block-start UTxO up to PV10 and against a UTxO that grows with each transaction from PV11 | Conway (BBODY), PV ≤ 10 vs PV ≥ 11 | SPEC_ONLY |
| `HFK-53` | Plutus script semantics are keyed on the live major protocol version, not on the era — builtin availability changes at 9, 10 and 11 inside Conway | Alonzo onward, every major protocol version bump, includi... | SPEC_ONLY |
| `HFK-54` | Ten CBOR decoders change shape at "PV9" and twenty at "PV12" — and none of them is named by a hardfork* predicate | Conway (the @9 gates) and Dijkstra (the @12 gates). Becau... | SPEC_ONLY |

### Haskell semantics that leak into consensus

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `HSK-01` | Every hash ordering is UNSIGNED bytewise, because Hash packs big-endian Word64s — Java's byte is signed | all eras, all protocol versions | SPEC_ONLY |
| `HSK-02` | Ord on UnitInterval and friends is hand-written *because* base's Ord (Ratio Word64) overflows — comparison must promote to Integer | all eras; every UnitInterval, PositiveUnitInterval, NonNe... | SPEC_ONLY |
| `HSK-07` | Data.Map.union is LEFT-biased, and three rules depend on it to mean "the new value replaces the old" | Shelley onward (genesis delegations, PPUP); Alonzo onward... | SPEC_ONLY |
| `HSK-11` | TxInfoResult builds every Plutus language's script context eagerly-looking but lazily — forcing them all rejects valid Conway governance transactions | Babbage onward; the failure mode is Conway-specific | SPEC_ONLY |
| `HSK-13` | getWitsVKeyNeeded — Conway pattern-matches the CertState away; the state-derived PPU genesis-delegate term is dropped (vacuously) and voterWitnesses is added | Shelley through Dijkstra; the divergence is at the Babbag... | SPEC_ONLY |
| `HSK-14` | EraRule aliasing means Mary executes Allegra's UTXO body with Mary's Val instance — the same source lines, different arithmetic | Mary (UTXO, UTXOW), Babbage (BBODY), Conway (LEDGERS, UTX... | SPEC_ONLY |
| `HSK-15` | ExUnits fields are Natural — unbounded — so the per-transaction and per-block totals cannot overflow; a Java long wraps | Alonzo onward | SPEC_ONLY |
| `HSK-24` | the redeemer index is Word32 widened to a 64-bit Int — Java's signed int turns the range check inside out | Alonzo onward | SPEC_ONLY |
| `HSK-25` | RequireMOf's threshold is a 64-bit Int, and narrowing it to a Java int can turn an unsatisfiable script into an unconditionally true one | Shelley (MultiSig) and Allegra onward (Timelock), all pro... | SPEC_ONLY |
| `HSK-26` | Foldable (StrictMaybe) makes forM_ over SNothing a silent no-op — two production rules skip a check outright when the optional field is absent | Shelley onward (POOL metadata hash, once restrictPoolMeta... | SPEC_ONLY |
| `HSK-29` | MonadFail Maybe pattern-match failure is an idiom in the rules, not a one-off — a failable pattern inside a Maybe do-block means "raise nothing" | Conway onward for the deposit/refund checks; the idiom it... | SPEC_ONLY |

### Header and block acceptance

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `HDR-03` | The "actual body size" is the concatenated length of the *received* segment slices — no outer array header, no re-encoding — except in Dijkstra | Shelley–Conway (segment concatenation); Dijkstra (whole-b... | SPEC_ONLY |
| `HDR-04` | The ChainSync rollForward order is fixed — six steps, four of which can terminate the connection and three of which are validity verdicts | all eras; this is the *only* path by which a header from ... | SPEC_ONLY |
| `HDR-05` | The clock-skew boundary is strict on the rejecting side — a header arriving exactly skew early is accepted | all eras; a node-wide configuration constant, not a chain... | SPEC_ONLY |
| `HDR-06` | A header beyond the forecast horizon blocks while the candidate is still preferable, and is rejected with CandidateTooSparse once it is not | all Shelley-based eras | SPEC_ONLY |
| `HDR-07` | Block number is strict successor equality, not monotonicity — and it is the *first* check of all | all eras. Shelley-based blocks take the default (succ); B... | SPEC_ONLY |
| `HDR-08` | Slot monotonicity is >= against succ(tipSlot) — strict for every Shelley-based era, non-strict only for a Byron EBB | Shelley through Dijkstra: strict (hdrSlot > tipSlot). Byr... | SPEC_ONLY |
| `HDR-11` | Both size checks in the envelope are inclusive (<=), and the body-size check compares the header's declared size against the ledger view's maximum | TPraos and Praos alike (envelopeCheck is shared) | SPEC_ONLY |
| `HDR-15` | The TPraos overlay branch is chosen before any VRF or opcert work, and a non-active overlay slot fails unconditionally | TPraos only (Shelley, Allegra, Mary, Alonzo — HDR-14), an... | SPEC_ONLY |
| `HDR-16` | Praos's opcert checks run in a fixed six-step order, and two of them straddle the counter | Praos (Babbage onward). TPraos (Shelley–Alonzo) runs the ... | SPEC_ONLY |
| `HDR-17` | An issuer absent from the pool distribution fails at the *lookup*, before any VRF arithmetic — including when f = 1 | Praos and TPraos alike (praosVrfChecks mirrors doValidate... | SPEC_ONLY |
| `HDR-18` | checkLeaderNatValue has three outcomes, not two — MaxReached is a rejection | all eras | SPEC_ONLY |
| `HDR-21` | When a whole block is applied, the body is validated before the header — the opposite of the ChainSync order and of the doc comment | all eras, all blocks; this is the ChainDB's validation path | SPEC_ONLY |
| `HDR-24` | The body-size and body-hash checks are == and both are reachable with an empty body | Shelley–Conway (segmented body); Dijkstra changes both qu... | SPEC_ONLY |
| `HDR-25` | Two headers in the same slot: rejected on the same chain, accepted on different chains — the difference between validity and selection | all Shelley-based eras | SPEC_ONLY |
| `HDR-27` | At an epoch boundary nothing in header validation changes; the boundary lives entirely in tickChainDepState, and it fires once however many epochs are skipped | all Shelley-based eras | SPEC_ONLY |
| `HDR-28` | At a hard-fork boundary the era check compares the header against the ledger view's era, which is the forecast era for the header's own slot | Cardano (the HFC); every era transition | SPEC_ONLY |
| `HDR-29` | CandidateTooSparse — a peer whose chain has a slot gap wider than one forecast window is disconnected, not merely waited on | all Shelley-based eras; the ChainSync client only (there ... | SPEC_ONLY |
| `HDR-30` | checkValid ticks the header state before validating it — the epoch nonce rotates on the header-only path | all Shelley-based eras; the ChainSync path specifically (... | SPEC_ONLY |

### Historical replay divergence

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `HIS-01` | Alonzo PV5 handed every Plutus script the constant POSIXTime 1 000 000 000 000 — the switch that encoded this was deleted | Alonzo era, protocol major 5 only — mainnet epochs 290–29... | SPEC_ONLY |
| `HIS-02` | Slot→time translation for Plutus and for OutsideForecast is linearly extrapolated from the current slot, because mainnet Alonzo contains transactions whose TTL is past the forecast horizon | Alonzo PV5/PV6 for the on-chain data that forced it. The ... | SPEC_ONLY |
| `HIS-03` | Coin decoding lost its pre-Conway leniency — Shelley–Babbage Coin fields used decodeInteger, current source uses decodeWord64 at every version | decoder versions 2–8 (Shelley, Allegra, Mary, Alonzo, Bab... | SPEC_ONLY |
| `HIS-04` | IPv4/IPv6 relay addresses no longer tolerate trailing bytes — the pre-Conway leniency was deleted outright | decoder versions 2–8 (Shelley through Babbage) — every si... | SPEC_ONLY |
| `HIS-06` | The Praos operational-certificate tiebreaker now requires equal slots; for the whole pre-2024 chain it required only an equal issuer | TPraos PV2–PV6 and Praos PV7–PV8 (Shelley through Babbage... | SPEC_ONLY |
| `HIS-10` | Conway DRep un-registration refunds are now taken from the certificate instead of the ledger state — and value conservation runs even for phase-2-invalid transactions | Conway, protocol majors 9, 10 and 11 — i.e. all of mainne... | SPEC_ONLY |
| `HIS-16` | The Plutus validity-interval upper bound is closed for PV5–PV8 and half-open from PV9 — the switch became an era-dispatched pair of near-identical functions | Alonzo PV5/PV6 and Babbage PV7/PV8 for the closed form; C... | SPEC_ONLY |
| `HIS-17` | Alonzo's Plutus context silently drops Byron-address inputs and outputs; Babbage+ raises a translation error — the switch became an era instance | Alonzo PV5/PV6 for the lenient form; Babbage PV7 onward f... | SPEC_ONLY |
| `HIS-20` | DRep un-registration did not clear its delegators' forward delegation for the first weeks of mainnet Conway | Conway PV9, from 2024-09-01 (epoch 507) until the node re... | SPEC_ONLY |
| `HIS-22` | POOLREAP now clears delegations through a derived index rather than scanning the account map | every era, PV2 onward — POOLREAP is the Shelley rule reus... | SPEC_ONLY |
| `HIS-26` | Adding PlutusV4 to the Language enum retroactively re-interprets cost-model key 3 in every Conway PV9/PV10 block | Conway PV9 (from 2024-09-01) and PV10 (from 2025-01-29) —... | SPEC_ONLY |
| `HIS-28` | Babbage's pointer-address decoder was changed from hard-failing to normalising, and the Ptr a Plutus script sees is now clamped to 32/16/16 bits | two overlapping windows — the script-context clamping app... | SPEC_ONLY |
| `HIS-32` | Deregistration refunds changed from count × the current keyDeposit to the deposit actually recorded at registration — safe only because mainnet never changed keyDeposit | Shelley PV2 through Babbage PV7 (the change shipped mid-B... | SPEC_ONLY |
| `HIS-36` | Babbage and Conway build the Plutus script context with the un-extended EpochInfo while OutsideForecast still uses the extended one — the reference contradicts itself | Babbage PV7/PV8, Conway PV9–PV11 and Dijkstra, for any tr... | SPEC_ONLY |

### Mempool and block forging

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `MEM-28` | KES period arithmetic is floor(slot / slotsPerKESPeriod); the valid-key check is a half-open interval [start, end) | TPraos and Praos | [GROUND_TRUTH_PENDING](vectors/mempool/MEM-28.json) |
| `MEM-41` | Per-block reference-script accounting changes at protocol major 11 — block-start UTxO below, threaded UTxO at and above | Conway and Dijkstra, split at pvMajor 10 versus 11 | SPEC_ONLY |

### Node-to-node/client mini-protocols

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `NET-21` | Point is [] for origin and [slot, hash] for a block; Tip is [point, blockNo] and origin's blockNo is forced to 0 | all | SPEC_ONLY |
| `NET-22` | ChainSync headers on the wire are [eraIndex, CBOR-in-CBOR(header)] — and the era index is not the block era tag | NtN v14+ with CardanoNodeToNodeVersion2 (all current vers... | [VERIFIED](vectors/network/NET-22.json) |
| `NET-23` | CBOR-in-CBOR is exactly tag 24 + a definite byte string, and the decoder enforces tag 24 | all | SPEC_ONLY |
| `NET-50` | The Byron NtN header carries an extra [[0\|1, size], #6.24(…)] nested-context envelope that no other era has | NtN v14+ with CardanoNodeToNodeVersion2, Byron-era header... | SPEC_ONLY |
| `NET-51` | TxSubmission2 payloads carry the HFC era envelope — txid is [eraIdx, hash] and tx is [eraIdx, #6.24(bytes)], with Byron special-cased | NtN v14+ with CardanoNodeToNodeVersion2 | SPEC_ONLY |
| `NET-58` | The mux direction-bit haddock is inverted — the spec and the code agree with each other, not with the comment | all NtN and NtC versions (framing is unversioned) | SPEC_ONLY |

### Praos/TPraos, VRF, nonces, opcerts

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `PRA-01` | The leader check is a fixed-point Taylor comparison, not 1 - (1-f)^sigma | TPraos and Praos, all eras, all protocol versions | [VERIFIED](vectors/praos/PRA-01.json) |
| `PRA-02` | activeSlotLog is floor(10^34 * ln'(1-f)) where ln' is the ledger's own continued fraction | TPraos and Praos, all eras | [VERIFIED](vectors/praos/PRA-02.json) |
| `PRA-03` | Every FixedPoint operation rounds toward negative infinity, not toward zero | TPraos and Praos, all eras | [VERIFIED](vectors/praos/PRA-03.json) |
| `PRA-07` | certNatMax is 2^512 in TPraos but 2^256 in Praos | TPraos (Shelley–Alonzo) vs Praos (Babbage+) | [VERIFIED](vectors/praos/PRA-07.json) |
| `PRA-08` | TPraos evaluates the VRF twice with two different seeds; Praos evaluates it once | TPraos (Shelley–Alonzo) vs Praos (Babbage+) | [GROUND_TRUTH_PENDING](vectors/praos/PRA-08.json) |
| `PRA-09` | mkSeed / mkInputVRF byte preimage — and NeutralNonce contributes nothing | TPraos (mkSeed) and Praos (mkInputVRF), all eras | [VERIFIED](vectors/praos/PRA-09.json) |
| `PRA-10` | Praos domain separation is a single ASCII byte prefix, "L" (0x4C) / "N" (0x4E) | Praos only (Babbage+) | [VERIFIED](vectors/praos/PRA-10.json) |
| `PRA-11` | TPraos nonce contribution is blake2b256(rawVRFOutput) with no tag | TPraos (Shelley–Alonzo) | [VERIFIED](vectors/praos/PRA-11.json) |
| `PRA-12` | ⭒ is blake2b256(a \|\| b) with NeutralNonce as a two-sided identity; the operator is left-associative | TPraos and Praos, all eras | [VERIFIED](vectors/praos/PRA-12.json) |
| `PRA-13` | seedEta / seedL constants (and their derivation mkNonceFromNumber) | TPraos only (Praos has no universal constants) | [VERIFIED](vectors/praos/PRA-13.json) |
| `PRA-14` | The candidate-nonce freeze window is 3k/f up to and including Babbage and 4k/f from Conway — three different fields share the name "(randomness) stabilisation window" | era-gated, and *only* the candidate-nonce freeze. Shelley... | [GROUND_TRUTH_PENDING](vectors/praos/PRA-14.json) |
| `PRA-15` | Candidate-nonce freeze predicate is slot + W < firstSlotNextEpoch (strict <) | TPraos (UPDN) and Praos (reupdateChainDepState) | [GROUND_TRUTH_PENDING](vectors/praos/PRA-15.json) |
| `PRA-16` | The epoch nonce mixes in a "previous epoch block hash" nonce that lags a full epoch | TPraos (TICKN) and Praos (tickChainDepState), all eras | [GROUND_TRUTH_PENDING](vectors/praos/PRA-16.json) |
| `PRA-17` | labNonce is the nonce of the prev-hash field of the last applied header, not the header's own hash | TPraos and Praos, all eras | [GROUND_TRUTH_PENDING](vectors/praos/PRA-17.json) |
| `PRA-19` | extraEntropy is folded into the epoch nonce in TPraos but is gone in Praos | era-gated. Shelley–Alonzo: epochNonce = ηc ⭒ ηh ⭒ extraEn... | [VERIFIED](vectors/praos/PRA-19.json) |
| `PRA-20` | OCertSignable is a raw 48-byte concatenation — no CBOR, no length prefixes | TPraos and Praos, all eras (identical) | [VERIFIED](vectors/praos/PRA-20.json) |
| `PRA-21` | The "counter may only increase by one" rule exists in Praos only; TPraos enforces only m <= n | era-gated. Shelley–Alonzo: only m <= n. Babbage+: m <= n ... | [GROUND_TRUTH_PENDING](vectors/praos/PRA-21.json) |
| `PRA-23` | Opcert KES window is c0 <= kp and kp < c0 + MaxKESEvolutions (strict), evolution t = kp - c0 | TPraos and Praos (identical arithmetic) | [GROUND_TRUTH_PENDING](vectors/praos/PRA-23.json) |
| `PRA-25` | SumKES binary-tree layout, sizes and verification recursion | both protocols; KES StandardCrypto = Sum6KES Ed25519DSIGN... | [VERIFIED](vectors/praos/PRA-25.json) |
| `PRA-26` | A SumKES verification key is blake2b256(vk_0 \|\| vk_1); hashVerKeyKES hashes it again | both protocols | [VERIFIED](vectors/praos/PRA-26.json) |
| `PRA-27` | The KES-signed bytes are the header body's CBOR at the protocol major version declared inside that same header | TPraos (BHBody) and Praos (HeaderBody) | [VERIFIED](vectors/praos/PRA-27.json) |
| `PRA-28` | TPraos header body is a flat 15-element array; Praos header body is a 10-element array with nested opcert/protver | era-gated (Shelley–Alonzo vs Babbage+) | [VERIFIED](vectors/praos/PRA-28.json) |
| `PRA-29` | The header hash is blake2b256 of the original received header CBOR, not of the body and not of a re-encoding | TPraos (bhHash) and Praos (headerHash) | [VERIFIED](vectors/praos/PRA-29.json) |
| `PRA-30` | hashHeaderToNonce is a pure type cast, not a hash | TPraos and Praos | [GROUND_TRUTH_PENDING](vectors/praos/PRA-30.json) |
| `PRA-31` | The "obsolete node" check reads the header's protocol version in TPraos but the ledger view's in Praos | era-gated (Shelley–Alonzo vs Babbage+) | [GROUND_TRUTH_PENDING](vectors/praos/PRA-31.json) |
| `PRA-34` | The block body hash is a hash of three (or four) concatenated hashes, not of the body | all Shelley-based eras; Alonzo+ adds a fourth part | [VERIFIED](vectors/praos/PRA-34.json) |
| `PRA-36` | isOverlaySlot is ceiling(s*d) < ceiling((s+1)*d) over exact rationals | TPraos only (Shelley–Alonzo), while d > 0 | [VERIFIED](vectors/praos/PRA-36.json) |
| `PRA-37` | classifyOverlaySlot — ascInv = floor(1/f), index by Set element order | TPraos only, while d > 0 | [VERIFIED](vectors/praos/PRA-37.json) |
| `PRA-42` | The initial nonce is blake2b256 of the Shelley genesis file bytes, not of its parsed content | TPraos (used only in the Byron→Shelley chain-dep-state tr... | [VERIFIED](vectors/praos/PRA-42.json) |
| `PRA-44` | sigma is an exact Rational from the pool distribution, floored to 34 digits by fromRational | TPraos and Praos | [VERIFIED](vectors/praos/PRA-44.json) |
| `PRA-46` | VRF verification re-derives the output and compares it — the header's output field is authenticated | TPraos and Praos | [GROUND_TRUTH_PENDING](vectors/praos/PRA-46.json) |
| `PRA-47` | The chain-selection VRF tiebreaker uses different values in TPraos and Praos | era-gated | [GROUND_TRUTH_PENDING](vectors/praos/PRA-47.json) |
| `PRA-48` | There are three "stabilisation window" constants and each has exactly one relevant reader — wiring one to the wrong consumer moves a deadline by 43 200 slots | all eras, both protocols; the values differ per era only ... | [GROUND_TRUTH_PENDING](vectors/praos/PRA-48.json) |

### Rewards, staking, epoch boundary

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `RWD-01` | Pre-protocol-version-3, a stake credential receives exactly ONE reward — the minimum under Ord Reward | Shelley era, protocol major version <= 2 (mainnet epochs ... | SPEC_ONLY |
| `RWD-03` | Zero-valued LEADER rewards are deliberately NOT filtered out — they exist to suppress member rewards pre-pv3 | all eras (the zero entries are produced in all eras; they... | SPEC_ONLY |
| `RWD-04` | The current pv<=2 rule (Set minimum) differs from the code that actually ran during mainnet's Shelley era in TWO configurations | pv <= 2 only | SPEC_ONLY |
| `RWD-05` | From protocol version 7 the reward calculation stops pre-filtering unregistered stake credentials (Shelley Ledger Errata 17.2) | pvMajor > 6 (Babbage onwards). Shelley..Alonzo use the pr... | SPEC_ONLY |
| `RWD-06` | Rewards for credentials that are unregistered *at the epoch boundary* go to the TREASURY, not the reserves | all eras | SPEC_ONLY |
| `RWD-07` | The protocol version and protocol parameters that govern a reward update are prevPParams, i.e. those in force TWO epoch boundaries earlier | all eras | SPEC_ONLY |
| `RWD-08` | maxPool' — exact a0/z0 saturation formula, evaluated in exact Rational and floored once | all eras (the maxPledgeLeverage extra term is Dijkstra-on... | SPEC_ONLY |
| `RWD-09` | sigma (circulation) and sigmaA/individualPoolStake (snapshot total active stake) use two different denominators; the latter two share a formula but come from different snapshots | all eras | SPEC_ONLY |
| `RWD-10` | mkApparentPerformance — d >= 0.8 forces performance to 1; beta divides by max 1 blocksTotal | all eras (only exercised while d > 0, i.e. Shelley throug... | SPEC_ONLY |
| `RWD-11` | poolR is NOT capped at maxP — apparent performance can exceed 1 | all eras with d < 0.8 | SPEC_ONLY |
| `RWD-12` | The pledge test uses only owner stake that is DELEGATED TO THIS POOL, and failing it zeroes the whole pot | all eras | SPEC_ONLY |
| `RWD-13` | Operator (leader) reward formula and its f <= cost short-circuit | all eras | SPEC_ONLY |
| `RWD-14` | Member reward formula, its f <= cost short-circuit, and the owner exclusion | all eras | SPEC_ONLY |
| `RWD-16` | Epoch pot arithmetic — eta, deltaR1, deltaT1, _R (exact integer/rational, all floors) | all eras | SPEC_ONLY |
| `RWD-17` | The reward-update conservation identity deltaT + deltaR + totalRewards + deltaF == 0 | all eras | SPEC_ONLY |
| `RWD-19` | The reward pot consumes the FEE SNAPSHOT frozen at the previous SNAP, not the live fee pot | all eras | SPEC_ONLY |
| `RWD-20` | The three-snapshot pipeline — exactly which epoch each of mark/set/go is used in | all eras | SPEC_ONLY |
| `RWD-21` | SNAP runs BEFORE POOLREAP, so a retired pool survives an extra epoch in the leader distribution and two more in the reward snapshot — Dijkstra moves SNAP last | Shelley..Conway (SNAP first); Dijkstra (SNAP last) | SPEC_ONLY |
| `RWD-22` | nesPd is memoized as ssStakeMarkPoolDistr and a pool with delegators but ZERO stake is still in the distribution | all eras | SPEC_ONLY |
| `RWD-23` | The stake distribution is UTxO stake PLUS reward-account balances, restricted to registered AND delegated credentials | all eras | SPEC_ONLY |
| `RWD-24` | Pointer-address stake is resolved and counted through Babbage; Conway drops both the pointer stake and the pointer map | Shelley..Babbage (resolved); Conway onwards (ignored). Hi... | SPEC_ONLY |
| `RWD-25` | Byron/bootstrap addresses, enterprise addresses and StakeRefNull contribute nothing to the instant stake | all eras | SPEC_ONLY |
| `RWD-27` | RUPD timing — the window is (firstSlot + rsw, firstSlot + 2*rsw], and "too early" RESETS the pulser to SNothing | all eras | SPEC_ONLY |
| `RWD-28` | In the BABBAGE era only, the candidate-nonce freeze window is 3k/f — this does NOT move RUPD, which starts at 4k/f in every era | Candidate-nonce freeze window: 3k/f in Shelley..Alonzo (T... | SPEC_ONLY |
| `RWD-30` | NEWEPOCH is a complete no-op unless the signalled epoch is exactly succ nesEL | all eras | SPEC_ONLY |
| `RWD-31` | Blocks minted in OVERLAY (OBFT) slots are NOT counted in blocksMade | all eras (only non-trivial while d > 0) | SPEC_ONLY |
| `RWD-33` | POOLREAP activates futureStakePoolParams BEFORE selecting the retiring set, and silently drops futures with no current pool | all eras (Conway and Dijkstra reuse Shelley.POOLREAP) | SPEC_ONLY |
| `RWD-34` | Pool deposit refunds go to the account if it is registered, otherwise to the TREASURY; several pools sharing one account are summed | all eras | SPEC_ONLY |
| `RWD-36` | Re-registering a pool CANCELS a pending retirement and overwrites any pending futureStakePoolParams | all eras | SPEC_ONLY |
| `RWD-37` | Reaping a pool CLEARS the stake-pool delegation of every one of its delegators | all eras | SPEC_ONLY |
| `RWD-40` | MIR to unregistered credentials is SILENTLY DROPPED at the epoch boundary, and the whole MIR is all-or-nothing | Shelley..Babbage (MIR rule; Conway has no MIR rule at all) | SPEC_ONLY |
| `RWD-41` | MIR certificate accumulation semantics change at protocol version 5 (override -> add, negatives allowed, pot-to-pot transfers) | pvMajor <= 4 vs pvMajor > 4 (hardforkAlonzoAllowMIRTransfer) | SPEC_ONLY |
| `RWD-45` | non-integral exp'/ln'/(***) operate on a 34-decimal-digit fixed-point type with a hand-rolled continued fraction and Taylor series | all eras | [VERIFIED](vectors/rewards/RWD-45.json) |
| `RWD-47` | In Conway, treasury withdrawals, gov-action deposit refunds and donations are applied AFTER SNAP, so SPO voting stake lags DRep voting stake by one epoch (issue #5014) | Conway (bug present); Dijkstra (fixed by moving SNAP last) | SPEC_ONLY |
| `RWD-48` | Dijkstra adds a maxPledgeLeverage cap to maxPool' (CIP-50); it is SNothing in every earlier era | Dijkstra onwards | SPEC_ONLY |
| `RWD-51` | The prevPParams lag means the reward update built in the FIRST epoch after a hard fork still uses the PRE-fork major version | every hard fork that changes reward behaviour — pv 2 -> 3... | SPEC_ONLY |
| `RWD-52` | Dijkstra runs HARDFORK BEFORE SNAP, so a Dijkstra snapshot sees post-hard-fork state | Dijkstra only (Shelley..Conway have no HARDFORK step insi... | SPEC_ONLY |

### Rule accept/reject boundaries

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `RUL-01` | Shelley/Allegra/Mary/Alonzo/Babbage withdrawals must drain the account exactly, and the comparison is == against the pre-CERTS balance | LEDGER, Shelley (pv 2) through Babbage (pv 8); Conway pv ... | SPEC_ONLY |
| `RUL-02` | Conway ConwayTreasuryValueMismatch is exact equality against the chain-account treasury, and is skipped entirely for a phase-2-invalid transaction | LEDGER, Conway (pv 9–11) and Dijkstra (pv 12); in Dijkstr... | SPEC_ONLY |
| `RUL-03` | ConwayTxRefScriptsSizeTooBig compares <= against a hardcoded 204 800, and the size double-counts a script shared by two UTxO entries | LEDGER, Conway (pv 9–11); Dijkstra uses batchNonDistinctR... | SPEC_ONLY |
| `RUL-04` | ConwayWdrlNotDelegatedToDRep fires only at pv ≥ 10, is keyed on key-hash accounts only, and reads the pre-CERTS account state | LEDGER, Conway pv 10 and 11, Dijkstra | SPEC_ONLY |
| `RUL-05` | At pv 11 the withdrawal check, the drain and the DRep-expiry bumps move from CERTS to LEDGER — the failure constructor changes, and so does the order relative to the certificates | LEDGER/CERTS, Conway pv 10 → pv 11 transition, and Dijkstra | SPEC_ONLY |
| `RUL-06` | Shelley ttl is ttl >= slot — inclusive, and the source comment says the opposite | UTXO, Shelley only (pv 2); the ttl field disappears at Al... | SPEC_ONLY |
| `RUL-07` | Allegra-and-later ValidityInterval — lower bound inclusive, upper bound exclusive, SNothing on either side is ±∞ | UTXO and SUBUTXO, Allegra (pv 3) through Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-10` | InputSetEmptyUTxO tests the spending input set only, /= Set.empty, and is never relaxed | UTXO, all eras Shelley → Dijkstra; SUBUTXO in Dijkstra (p... | SPEC_ONLY |
| `RUL-106` | computeDRepExpiry in GOVCERT sets the stored DRep expiry, and its Word64 subtraction is the RUL-51 primitive | GOVCERT and CERTS, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-107` | Stake-key deposits are counted per certificate with no deduplication, the exact opposite of the pool rule | value conservation, all eras Shelley → Dijkstra | SPEC_ONLY |
| `RUL-109` | The RATIFY committee electorate is the running EnactState, not the epoch's committee | RATIFY, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-11` | BadInputsUTxO is a set difference against the UTxO, and a transaction cannot spend an output it creates | UTXO, all eras | SPEC_ONLY |
| `RUL-110` | pv in the SPO ratio is ensProtVerL from the running EnactState, so a hard fork flips the non-voter default mid-recursion | RATIFY, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-12` | FeeTooSmallUTxO is minFee <= txFee — equality is accepted, and it is the only comparison in the fee block | UTXO, all eras Shelley → Dijkstra | SPEC_ONLY |
| `RUL-13` | The size that feeds both minFee and maxTxSize is body + wits + auxData + 1, which is the wire size minus one byte from Alonzo on | UTXO, Shelley → Dijkstra; the size/wire discrepancy exist... | SPEC_ONLY |
| `RUL-14` | The size term of minFee multiplies a Word32 by a Coin, and both era formulas add the flat term after the multiplication with no rounding | UTXO, Shelley → Dijkstra | SPEC_ONLY |
| `RUL-15` | txscriptfee rounds with ceiling on the combined mem+steps cost, never on each term separately | UTXO fee, Alonzo (pv 5) → Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-16` | Conway's reference-script fee is a per-tier floor with a hardcoded 25 600-byte stride and a 1.2× multiplier — the price jumps at exactly 25 601 bytes | UTXO fee, Conway (pv 9–11) with the hardcoded stride and ... | SPEC_ONLY |
| `RUL-17` | MaxTxSizeUTxO is txSize <= maxTxSize with both sides Word32, and the compared size is the one from RUL-13 | UTXO, all eras; Dijkstra checks it only on the top-level ... | SPEC_ONLY |
| `RUL-18` | ValueNotConservedUTxO is equality of two Values, and the mint is split — positive quantities join consumed, negative quantities join produced as their absolute value | UTXO, all eras; Dijkstra evaluates it batch-wide and adds... | SPEC_ONLY |
| `RUL-19` | A stake credential registered and deregistered in the same transaction refunds ppKeyDeposit, not the stored deposit — and the fold is order-sensitive | value conservation, all eras Shelley → Dijkstra | SPEC_ONLY |
| `RUL-20` | The pool deposit is charged once per distinct pool id per transaction, and not at all for a pool already in psStakePools | value conservation, all eras | SPEC_ONLY |
| `RUL-21` | Conway's deposit total adds numProposals × ppGovActionDeposit and numRegDRep × ppDRepDeposit; the proposal container is an OSet, so the count is of distinct proposals and a duplicate proposal is a decoder rejection, not a double charge | value conservation, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-22` | Shelley OutputTooSmallUTxO is a strict < on the ada component only, against a flat ppMinUTxOValue | UTXO, Shelley only (pv 2) | SPEC_ONLY |
| `RUL-23` | Mary uses Val.pointwise (<), which for any output holding a positive token is always false — the min-ada check silently does not apply to multi-asset outputs in the current source | UTXO, Mary (pv 4). Allegra (pv 3) runs the same predicate... | SPEC_ONLY |
| `RUL-24` | Alonzo OutputTooSmallUTxO is not (Val.pointwise (>=) v (inject minCoin)), which is coin(v) < minCoin for any decodable value — and minCoin = utxoEntrySize × coinsPerUTxOWord | UTXO, Alonzo (pv 5–6) | SPEC_ONLY |
| `RUL-25` | Babbage/Conway/Dijkstra min-UTxO is (160 + sizedSize txOut) × coinsPerUTxOByte, where sizedSize is the byte span of the output as it arrived on the wire | UTXO (Babbage pv 7 → Dijkstra pv 12) and SUBUTXO (Dijkstra) | SPEC_ONLY |
| `RUL-26` | OutputTooBigUTxO is serialisedValueSize > maxValSize — strictly greater rejects; Allegra/Mary use a hardcoded 4 000 and Alonzo+ the protocol parameter | UTXO, Allegra (pv 3) → Dijkstra (pv 12); SUBUTXO in Dijkstra | SPEC_ONLY |
| `RUL-27` | OutputBootAddrAttrsTooBig measures the derivation-path plus unknown attribute bytes and rejects at > 64 | UTXO, all eras (Shelley reports it directly; Allegra+ inj... | SPEC_ONLY |
| `RUL-28` | The three network-id checks are separate predicates with different constructors, and an absent txNetworkId is always accepted | UTXO, Shelley → Conway (the third check from Alonzo). In ... | SPEC_ONLY |
| `RUL-29` | The whole collateral block is gated on a non-empty redeemer map, and in Dijkstra on the redeemers of the *batch* | UTXO, Alonzo (pv 5) → Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-30` | InsufficientCollateral is a cross-multiplication balance × 100 >= fee × collateralPercentage, and the number in the failure is a *ceiling division* that agrees with it | UTXO, Alonzo (pv 5) → Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-31` | From Babbage the collateral balance is net of the collateral return, and the same net figure is both the sufficiency input and the fee taken on a phase-2 failure | UTXO/UTXOS, Babbage (pv 7) → Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-32` | IncorrectTotalCollateralField is exact equality between the net balance and the declared totalCollateral; an absent field skips the check | UTXO, Babbage (pv 7) → Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-33` | TooManyCollateralInputs is <= on a Word16 count of a Set TxIn, so duplicate collateral inputs cannot inflate it, and the check runs even with zero redeemers | UTXO. Runs in Babbage (pv 7–8), Conway (pv 9–11) and Dijk... | SPEC_ONLY |
| `RUL-34` | NoCollateralInputs tests the UTxO-restricted collateral map, so a collateral input that is not in the UTxO produces *three* failures | UTXO, Alonzo (pv 5) → Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-35` | CollateralContainsNonADA accepts non-ada collateral from Babbage iff the return output absorbs every token exactly, and the reported value is chosen three different ways | UTXO; Alonzo form (pv 5–6) forbids all non-ada; Babbage+ ... | SPEC_ONLY |
| `RUL-36` | Dijkstra adds PtrPresentInCollateralReturn — a *static* check on the collateral return address's staking reference | UTXO, Dijkstra (pv 12) only | SPEC_ONLY |
| `RUL-37` | ExUnitsTooBigUTxO is componentwise <=, not a comparison of a scalar cost | UTXO, Alonzo (pv 5) → Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-38` | BabbageNonDisjointRefInputs is a phase-1 UTXO predicate only at protocol majors 9 and 10; from pv 11 the same disjointness requirement moves into PlutusV3-and-later script-context translation | UTXO, Conway pv 9 and pv 10; off at pv ≤ 8 and pv ≥ 11 | SPEC_ONLY |
| `RUL-40` | MIRInsufficientGenesisSigsUTXOW requires \|genSig\| >= quorum and only when at least one MIR certificate is present | UTXOW, Shelley (pv 2) → Babbage (pv 8); MIR certificates ... | SPEC_ONLY |
| `RUL-44` | MIRCertificateTooLateinEpochDELEG is slot < firstSlotOfNextEpoch - stabilityWindow — strictly less, so the boundary slot itself is rejected | DELEG, Shelley (pv 2) → Babbage (pv 8) | SPEC_ONLY |
| `RUL-45` | InsufficientForInstantaneousRewardsDELEG is <= against a pot that includes the pending delta from earlier MIR certificates in the same transaction | DELEG, Shelley (pv 2) → Babbage (pv 8) | SPEC_ONLY |
| `RUL-46` | SendToOppositePotMIR has a two-sided bound: coin >= 0 and coin <= availableAfterMIR | DELEG, Alonzo (pv 5) → Babbage (pv 8); at pv ≤ 4 the whol... | SPEC_ONLY |
| `RUL-49` | StakePoolRetirementWrongEpochPOOL is a genuinely two-sided bound: cEpoch < e && e <= limitEpoch | POOL, all eras Shelley → Dijkstra | SPEC_ONLY |
| `RUL-50` | PoolMedataHashTooBig is sizeofByteArray <= 32 and only at pv > (4,0) — a ProtVer comparison including the minor version | POOL, Mary (pv 4, minor ≥ 1) → Dijkstra | SPEC_ONLY |
| `RUL-52` | Conway RegCert/RegDelegCert deposits are exact equality against ppKeyDeposit, and the field is optional — SNothing skips the check entirely | DELEG, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-53` | Conway UnRegCert refunds are checked against the stored deposit, not ppKeyDeposit, and the check is suppressed for an unregistered credential | DELEG, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-54` | DelegateeDRepNotRegisteredDELEG is suppressed at pv 9 exactly, and the two predefined DReps are never checked | DELEG, Conway (pv 9–11) and Dijkstra | SPEC_ONLY |
| `RUL-55` | ConwayDRepIncorrectDeposit is exact equality against ppDRepDeposit, and ConwayDRepAlreadyRegistered is checked first so both can fire | GOVCERT, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-56` | ConwayDRepIncorrectRefund compares against the stored drepDeposit, and is suppressed when the DRep is not registered | GOVCERT, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-57` | Committee hot-key authorisation accepts a cold credential that is a current member or appears in any pending UpdateCommittee proposal; a resigned member is rejected first | GOVCERT, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-58` | ProposalDepositIncorrect is exact equality against ppGovActionDeposit, and it is checked per proposal inside a left fold, so a later proposal sees the earlier ones' state | GOV, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-62` | ProposalCantFollow uses pvCanFollow, which accepts exactly two successors: (major+1, 0) and (major, minor+1) | GOV, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-64` | UnelectedCommitteeVoters is enforced only from pv 11, and is a separate predicate from DisallowedVoters | GOV, Conway pv 11 and Dijkstra | SPEC_ONLY |
| `RUL-65` | checkBootstrapVotes at pv 9 allows DRep votes only on InfoAction, and all other voters only on "bootstrap" actions | GOV, Conway pv 9 only | SPEC_ONLY |
| `RUL-67` | ProposalReturnAccountDoesNotExist and TreasuryWithdrawalReturnAccountsDoNotExist are both suppressed at pv 9 | GOV, Conway pv 10 and 11, Dijkstra | SPEC_ONLY |
| `RUL-68` | Every acceptance test is ratio >= threshold with a zero-threshold short circuit, and SNothing means "never ratifiable" | RATIFY, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-69` | A committee member or DRep whose expiry epoch equals the current epoch is still counted; the exclusion test is strict > | RATIFY, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-70` | validCommitteeTerm is all (<= addEpochInterval currentEpoch ppCommitteeMaxTermLength) — inclusive, and re-checked at enactment time, not proposal time | RATIFY, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-71` | The expiry sweep is gasExpiresAfter < reCurrentEpoch and runs only on the not-ratified branch, after the recursive call | RATIFY, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-72` | withdrawalCanWithdraw is sum <= treasury — inclusive, and it is the only treasury bound in RATIFY | RATIFY, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-73` | The SPO ratio's denominator is totalActiveStake − abstainStake, taken from two different sources, and non-voting SPOs default differently per action type and per version | RATIFY, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-74` | The DRep denominator excludes both abstain kinds, and DRepAlwaysNoConfidence contributes yes on a NoConfidence action and no on every other | RATIFY, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-75` | legacyMode is set by the languages used, not by a protocol version — but only by the languages the top-level transaction needs, not by anything anywhere in the batch | UTXO and ENTITIES, Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-76` | Dijkstra checks inputs against the UTxO twice — allInputs against the original UTxO and spending inputs against the current one | UTXO and SUBUTXO, Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-77` | Dijkstra value conservation is batch-wide, plus a second per-transaction check that runs only in legacy mode and uses the post-sub-transaction PState | UTXO, Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-78` | Dijkstra ENTITIES chooses between exact drain and <= balance on legacyMode, and the two paths report different constructors | ENTITIES and SUBENTITIES, Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-79` | validateBatchWithdrawals caps the summed withdrawals per account across the whole batch at the *original* balance, with a strict > rejection | UTXO, Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-80` | AccountBalanceInterval is, within a bounded search of libs/ and eras/ outside test code, the only place in the ledger with an explicitly named inclusive lower bound and exclusive upper bound | ENTITIES and SUBENTITIES, Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-81` | Dijkstra's reference-script size bound is batch-wide — the top-level transaction plus every sub-transaction, each measured non-distinctly | LEDGER, Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-82` | SUBUTXO repeats a subset of the top-level checks per sub-transaction, and the omissions are as load-bearing as the inclusions | SUBUTXO, Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-84` | A phase-2-invalid transaction skips certificates, withdrawals, GOV, the treasury check, the reference-script check and the donation — so a boundary violation in any of those is not reachable | LEDGER, Alonzo (pv 5) → Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-86` | UTXOW is handed the pre-CERTS CertState, so refund and witness computations see accounts that CERTS has already removed | LEDGER, all eras; the comment is explicit in Conway | SPEC_ONLY |
| `RUL-87` | The whole MEMPOOL rule sits above LEDGER and rejects an all-spent transaction before LEDGER ever runs | MEMPOOL, Conway (pv 9–11) and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-89` | PPUP's PPUpdateWrongEpoch uses 2 × stabilityWindow, and then an *exact* epoch equality | PPUP, Shelley (pv 2) → Babbage (pv 8) | SPEC_ONLY |
| `RUL-90` | PPUP's other two predicates are a subset test and a first-offender report, and an SNothing protocol version is legal | PPUP, Shelley (pv 2) → Babbage (pv 8) | SPEC_ONLY |
| `RUL-91` | votedFuturePParams silently discards a ratified update whose sizes are inconsistent — no predicate failure | PPUP / epoch boundary, Shelley (pv 2) → Babbage (pv 8) | SPEC_ONLY |
| `RUL-92` | NEWPP's updatePpup is all-or-nothing — one illegal future proposal discards every future proposal, silently | NEWPP, Shelley (pv 2) → Babbage (pv 8) | SPEC_ONLY |
| `RUL-93` | The epoch-boundary MIR rule is a second, different check from the certificate-time one of RUL-45 | MIR, Shelley (pv 2) → Babbage (pv 8) | SPEC_ONLY |
| `RUL-94` | VRFKeyHashAlreadyRegistered is gated on pvMajor pv > natVersion @10, and \|\| binds tighter than ?! so a pool may keep its own VRF | POOL, Conway pv 11 and Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-95` | POOLREAP retires on v == e, not v <= e, so a stale retirement entry is never reaped and its deposit never returned | POOLREAP, Shelley (pv 2) → Dijkstra (pv 12) | SPEC_ONLY |
| `RUL-96` | Ten rules have PredicateFailure = Void, so every epoch-boundary defect is either silently absorbed or thrown as an exception — never reported | TICK, SNAP, RUPD, MIR, POOLREAP, UPEC, NEWPP, RATIFY, ENA... | SPEC_ONLY |

### Plutus/ledger script integration

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `SCR-01` | LangDepView for PlutusV1 double-encodes BOTH the tag and the cost model | all eras from Alonzo on; PlutusV1 only | [VERIFIED](vectors/scripts/SCR-01.json) |
| `SCR-02` | PlutusV1 cost models use an indefinite-length CBOR array inside the language view | all eras; PlutusV1 only | [VERIFIED](vectors/scripts/SCR-02.json) |
| `SCR-03` | encodeLangViews sorts by tag length first, so PlutusV1 sorts *last* | Babbage onwards (any tx using more than one Plutus language) | [VERIFIED](vectors/scripts/SCR-03.json) |
| `SCR-04` | the script-integrity preimage is a bare concatenation, and empty TxDats contributes zero bytes | Alonzo onwards | [VERIFIED](vectors/scripts/SCR-04.json) |
| `SCR-05` | the redeemers and datums fed into the hash are the as-received wire bytes (memoised), not a re-encoding | Alonzo onwards | [VERIFIED](vectors/scripts/SCR-05.json) |
| `SCR-06` | the script integrity hash is absent iff all three of redeemers, datums and languages are empty | Alonzo onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-06.json) |
| `SCR-08` | a language with no cost model still produces a language view, encoded as CBOR null | Alonzo onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-08.json) |
| `SCR-09` | cost model parameters are a positional list; the order comes from Plutus, and six PlutusV1 genesis names are legacy aliases | all eras | [VERIFIED](vectors/scripts/SCR-09.json) |
| `SCR-10` | too few parameters — hard decode failure before PV9, silently accepted from PV9 (missing params default to maxBound) | decodeCostModel/decodeCostModels, split at decoder versio... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-10.json) |
| `SCR-11` | extra parameters are stored verbatim, hashed, and ignored by the evaluator | Conway (decoder ≥ 9) onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-11.json) |
| `SCR-12` | cost models for unknown languages round-trip through costModelsUnknown, and an update erases the unknown entry for a language that becomes valid | Conway (decoder ≥ 9) onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-12.json) |
| `SCR-14` | ExUnits has no total order; all limit checks are pointwise | Alonzo onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-14.json) |
| `SCR-15` | totExUnits sums the redeemer-declared budgets, not measured usage; block total includes phase-2-invalid transactions | Alonzo onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-15.json) |
| `SCR-16` | ExUnits fields are Natural on the wire but bounded by maxBound :: Int64 | decoder, at every protocol version — nothing about ExUnit... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-16.json) |
| `SCR-17` | txscriptfee rounds up on the sum, not per component | Alonzo onwards | [VERIFIED](vectors/scripts/SCR-17.json) |
| `SCR-18` | Alonzo PlutusV1 silently drops Byron inputs and Byron outputs from the context; every later era raises a translation error | AlonzoEra + PlutusV1 (the bug); Babbage/Conway raise Byro... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-18.json) |
| `SCR-19` | PlutusV1/V2 in Babbage: reference inputs, inline datums and reference scripts are translation *failures*, with distinct error constructors | BabbageEra (this entry and SCR-20 are the two halves of o... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-19.json) |
| `SCR-20` | PlutusV1 in Conway drops the reference-script restriction but keeps the inline-datum one, and *validates* reference inputs it does not expose | ConwayEra + PlutusV1 (the Conway half of the table whose ... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-20.json) |
| `SCR-21` | PlutusV1/V2 in Conway reject Conway-only *body fields*, with one error each and a fixed check order | ConwayEra + PlutusV1/PlutusV2 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-21.json) |
| `SCR-22` | PlutusV3 in Conway: certificate deposits are omitted during the bootstrap phase (pvMajor == 9 exactly) | ConwayEra + PlutusV3, protocol major version 9 only | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-22.json) |
| `SCR-23` | PlutusV3 in Conway rejects a reference input that is also a spending input — but only from PV11 | ConwayEra + PlutusV3, pvMajor >= 11 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-23.json) |
| `SCR-24` | txInfoMint carries an explicit zero-lovelace entry | all eras, PlutusV1/V2 (transMintValue); PlutusV3 uses Min... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-24.json) |
| `SCR-25` | validityInterval → POSIX range: the upper bound is inclusive when there is no lower bound, in Alonzo and Babbage only | Alonzo + Babbage (all languages) vs Conway onwards (all l... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-25.json) |
| `SCR-26` | slot → POSIX time is truncate(seconds * 1000) on an exact rational, via epochInfoSlotToUTCTime | all eras | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-26.json) |
| `SCR-27` | required signers appear in the context in key-hash byte order, and are also witness-required | Alonzo onwards, all languages | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-27.json) |
| `SCR-28` | txInfoData and txInfoWdrl are ordered by ledger Ord, not by wire order — and the withdrawal order differs between PlutusV1/V2 and PlutusV3 | txInfoData — all eras and languages. txInfoWdrl — the ord... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-28.json) |
| `SCR-29` | PlutusV2/V3 txInfoRedeemers is built from all redeemers, and an unresolvable pointer fails the whole context | Babbage onwards, PlutusV2/V3 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-29.json) |
| `SCR-30` | reference inputs are in the V2/V3 context but their *outputs* go through the V2 translator (Byron reference input ⇒ failure) | Babbage onwards, PlutusV2/PlutusV3 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-30.json) |
| `SCR-32` | redeemer indices are indices into ledger-sorted collections, and the withdrawal order puts script credentials first — the opposite of the serialised address order | all eras | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-32.json) |
| `SCR-33` | an out-of-range or unmatched redeemer pointer is ExtraRedeemers (phase 1), computed by *symmetric difference* | Alonzo onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-33.json) |
| `SCR-34` | duplicate certificates get the index of their first occurrence — in Alonzo and Babbage only | AlonzoEra, BabbageEra (Conway forbids duplicates via OSet) | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-34.json) |
| `SCR-36` | a datum witness is required only for PlutusV1/V2 spending scripts; PlutusV3 needs none (CIP-69) and an inline datum satisfies the requirement | Alonzo onwards; the lang < PlutusV3 condition is Conway-e... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-36.json) |
| `SCR-38` | the datum handed to a spending script prefers the inline datum over a witness datum | Babbage onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-38.json) |
| `SCR-39` | reference scripts are resolved from spending ∪ reference inputs, keyed by recomputed hashScript | Babbage onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-39.json) |
| `SCR-41` | the reference-script size used for fees counts duplicates, and the block-level accounting changes at PV10→PV11 | Conway onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-41.json) |
| `SCR-42` | phase-2 failure keeps different state in Alonzo vs Babbage/Conway | Alonzo vs Babbage onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-42.json) |
| `SCR-43` | the collateral return output's TxIx is the number of outputs, saturating at maxBound :: Word16 | Babbage onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-43.json) |
| `SCR-46` | IsValid semantics — a tag that disagrees with evaluation is a phase-1 failure, and Alonzo silently skips evaluation on translation errors | Alonzo (the skip); Babbage onwards (the fail) | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-46.json) |
| `SCR-48` | Timelock time predicates are inclusive and are False when the transaction omits the corresponding bound | Allegra onwards (Alonzo/Babbage/Conway reuse validateTime... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-48.json) |
| `SCR-49` | RequireMOf takes a signed Int; M <= 0 is vacuously true and M > n is false, with early exit | Shelley (MultiSig) and Allegra onwards (Timelock) | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-49.json) |
| `SCR-52` | the language set is derived from the needed and provided Plutus scripts, which includes reference scripts | Alonzo onwards (Babbage onwards for the reference-script ... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-52.json) |
| `SCR-53` | empty redeemer, datum and script sets cannot appear on the wire from decoder version 9 | the Alonzo transaction witness set (keys 1, 3, 4, 5, 6, 7... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-53.json) |
| `SCR-54` | duplicate redeemer keys collapse, last one wins — and the hashed bytes keep both | Alonzo onwards, every protocol version, both the map and ... | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-54.json) |
| `SCR-55` | TxDats set-tag and duplicate handling changes twice — at PV9 and again at PV12 | witness-set key 4, decoder versions < 9, 9–11, and ≥ 12 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-55.json) |
| `SCR-56` | the PV11 block-level reference-script accumulator adds outputs but never removes consumed inputs | Conway, pvMajor >= 11, the BBODY reference-script size check | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-56.json) |
| `SCR-57` | two different EpochInfo objects govern slot → time, and only one of them is extended | Alonzo onwards | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-57.json) |
| `SCR-58` | the Redeemer record and the ExUnits pair both accept indefinite-length arrays | Alonzo onwards, every protocol version | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-58.json) |
| `SCR-59` | the Voting redeemer index follows Ord Voter — committee, then DRep, then stake pool | Conway onwards, VotingPurpose | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-59.json) |
| `SCR-60` | the Conway cost-model decoder still fails when Plutus rejects a known language's model | mkCostModelsLenient, decoder version ≥ 9 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-60.json) |
| `SCR-61` | the block-level Plutus script cache is a deserialisation cache, never a source of provided scripts | Alonzo onwards, resolveNeededPlutusScriptsWithPurpose | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-61.json) |

### Storage: ChainDB and on-disk formats

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `STO-35` | The k-based immutable-tip / volatile-suffix rule is block-*count*-based (AF.anchorNewest k) when Peras is inactive, but weight-based when Peras boosts are present | all node versions; the weight-based branch only has obser... | SPEC_ONLY |
| `STO-36` | ChainDB does not itself enforce any "block from the future" clock-skew tolerance — it's a caller precondition, with a known startup gap | all node versions | SPEC_ONLY |

### UTxO, witness and certificate rules

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `UTX-07` | Shelley ttl is inclusive — ttl == currentSlot is valid (and the source comment is misleading) | Shelley (pv 2) only; replaced by ValidityInterval from Al... | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-07.json) |
| `UTX-08` | Allegra+ ValidityInterval — inclusive lower bound, exclusive upper bound; SNothing is ±∞ | Allegra onwards | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-08.json) |
| `UTX-10` | ValueNotConservedUTxO — the exact consumed/produced split, including the mint-sign convention | all eras (details differ per era) | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-10.json) |
| `UTX-11` | Key-deregistration refunds use the stored deposit, not the current keyDeposit pparam | Shelley through Conway | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-11.json) |
| `UTX-12` | Pool deposits — none for a re-registration, and none for a duplicate within one tx | all eras | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-12.json) |
| `UTX-15` | MaxTxSizeUTxO compares against a size that omits the IsValid flag (Alonzo+) | Alonzo onwards (fee and max-size both use this size) | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-15.json) |
| `UTX-16` | Min-fee formulas differ per era; Conway adds a tiered, exponentially growing reference-script fee | Shelley (linear), Alonzo/Babbage (+ ExUnits price), Conwa... | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-16.json) |
| `UTX-19` | InsufficientCollateral uses balance × 100 >= fee × collateralPercentage (no division) | Alonzo onwards | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-19.json) |
| `UTX-22` | BabbageNonDisjointRefInputs is enforced only at protocol versions 9 and 10 | Conway pv 9 and pv 10 only — not Babbage (pv 7–8), not Co... | [VERIFIED](vectors/utxo/UTX-22.json) |
| `UTX-26` | On IsValid False in Alonzo, the fee taken is the entire ada content of the collateral inputs | Alonzo (pv 5–6) | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-26.json) |
| `UTX-27` | On IsValid False in Babbage+, the collateral return becomes a new UTxO entry at index \|outputs\| | Babbage onwards | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-27.json) |
| `UTX-28` | IsValid False skips the certificate rule and the withdrawal check in every era from Alonzo on; Conway additionally skips GOV, the treasury-value check, the ref-script-size check and the donation | Alonzo onwards. Alonzo/Babbage gate DELEGS and the withdr... | SPEC_ONLY |
| `UTX-33` | A bootstrap witness's key hash is blake2b-224(SHA3-256(prefix ‖ vkey ‖ chainCode ‖ raw attribute bytes)) | all eras | SPEC_ONLY |
| `UTX-39` | Redeemer indices for duplicate certificates use the index of the *first* occurrence | Alonzo through Conway (from Conway on a duplicate certifi... | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-39.json) |
| `UTX-41` | A withdrawal must be exactly the full account balance; 0 from a zero-balance registered account is valid | Shelley through Conway (Dijkstra changes this — UTX-48) | [VERIFIED](vectors/utxo/UTX-41.json) |
| `UTX-42` | Withdrawals are validated and drained before the certificates, against the pre-CERTS account state | Shelley through Conway | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-42.json) |
| `UTX-43` | Conway ≥ pv 10 additionally requires every key-hash withdrawal account to be delegated to *some* DRep | Conway pv 10 and 11 (skipped during the pv 9 "bootstrap p... | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-43.json) |
| `UTX-44` | Certificates are applied in list order via a right-fold, and each one sees the state after all earlier ones | all eras | SPEC_ONLY |
| `UTX-45` | Conway DELEG — the *deposit* is checked against ppKeyDeposit but the *refund* against the stored deposit, and both checks have version-gated constructors | Conway (constructor change at pv 11) | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-45.json) |
| `UTX-46` | The Conway DRep-delegation bug is deliberately preserved below pv 10 | Conway pv 9 (buggy) vs pv 10+ (fixed) | [VERIFIED](vectors/utxo/UTX-46.json) |
| `UTX-48` | Pointer addresses stop contributing stake in Conway, but remain spendable | Shelley–Babbage (pointer stake tracked) vs Conway onwards... | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-48.json) |
| `UTX-50` | Byron outputs and Byron inputs are silently dropped from the PlutusV1 script context in Alonzo | Alonzo (PlutusV1); a hard error in Babbage+ (ByronTxOutIn... | SPEC_ONLY |
| `UTX-51` | Conway pv 9 omits the deposit from RegDepositTxCert/UnRegDepositTxCert in the script context | Conway pv 9 only | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-51.json) |
| `UTX-52` | Dijkstra introduces sub-transactions; LEDGER runs SUBLEDGERS first, then ENTITIES, GOV, UTXOW | Dijkstra | SPEC_ONLY |
| `UTX-53` | Dijkstra checks inputs against the UTxO twice — original and current | Dijkstra | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-53.json) |
| `UTX-54` | Dijkstra value conservation is batch-wide, plus a second "legacy mode" top-level check | Dijkstra | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-54.json) |
| `UTX-55` | Dijkstra relaxes withdrawals from "drain exactly" to "≤ balance" (except in legacy mode), and adds a batch-wide cap | Dijkstra | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-55.json) |
| `UTX-56` | Dijkstra certificate refunds come from the certificate, not the ledger state | Dijkstra | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-56.json) |
| `UTX-60` | LEDGERS/LEDGER order — UTXOW receives the certificate state from before the certificates were applied | Shelley through Dijkstra | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-60.json) |
| `UTX-64` | Conway pv 11 moves the DRep expiry updates out of CERTS along with the withdrawals | Conway pv ≤ 10 vs Conway pv 11 | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-64.json) |
| `UTX-66` | A phase-2-invalid transaction also skips the withdrawal check, from Alonzo on | Alonzo onwards | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-66.json) |
| `UTX-68` | Dijkstra SUBUTXO repeats the empty-input and both bad-input checks per sub-transaction | Dijkstra | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-68.json) |
| `UTX-72` | OutsideValidityIntervalUTxO has no *boundary* test — and the upper bound is exclusive | Allegra onwards | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-72.json) |
| `UTX-74` | MaxTxSizeUTxO has no test — and the size it compares is not the wire size | all eras | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-74.json) |
| `UTX-79` | OutputTooBigUTxO is covered only by the legacy Mary example — and its shape changed twice | Allegra onwards | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-79.json) |
| `UTX-83` | ValueNotConservedUTxO with a Conway treasuryDonation is covered only in Dijkstra | Conway onwards | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-83.json) |
| `UTX-84` | Dijkstra RefundIncorrectDELEG across sub-transactions is pending (xit) | Dijkstra | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-84.json) |

## Refuted and folded claims

`REFUTED` was investigated and disproved; `FOLDED` is true but now lives under
another id. Both keep their ids so nothing is renumbered and no disproved claim
is rediscovered as new.

| ID | Disposition | Detail |
|---|---|---|
| `ADR-38` | REFUTED | REFUTED — the KES period bound does NOT rest on a stripped Haskell assert; consensus and the ledger bound the evolution index t to [0, maxKESEvolutions) in the OCERT rule before verifyKES is ever called — The disproved claim was: because SingleKES.verifyKES guards its period with assert (t == 0) and GHC strips assert under -O, the deployed reference does not enforce t < totalPeriodsKES, so a reimple... |
| `ADR-45` | FOLDED | Folded into ADR-44 — This entry had no behaviour of its own; it was the Byron-CDDL contrast sentence for ADR-44. Its content, including the byron.cddl:34,56 citation, now lives in ADR-44. |
| `ADV-L-11` | REFUTED | computeDRepExpiry subtracts two Word64 epoch numbers with no underflow guard — but the invariant that prevents the underflow holds by construction — computeDRepExpiry is binOpEpochNo (-) (addEpochInterval currentEpoch ppDRepActivity) numDormantEpochs, and binOpEpochNo is raw Word64 arithmetic on the unwrapped EpochNos. If numDormantEpochs > cur... |
| `CBOR-03` | FOLDED | Folded into CBOR-01 and CBOR-02 — This was a documentation contradiction, not a distinct wire rule: the PV < 2 definite-framing behaviour it described is CBOR-02's first regime for sets and CBOR-01's map analogue. Both, and the not... |
| `CBOR-45` | REFUTED | REFUTED — decodeAnnSet does NOT decode witness-set scripts; it has no wire-type users at all — decodeAnnSet and its Coders wrapper setDecodeA are dead code for wire types. The only references in the whole ledger tree are the two definitions and one benchmark; no era module and no core module... |
| `CBOR-73` | FOLDED | Folded into CBOR-32 — The -2^64 .. 2^64-1 bound is the arithmetic consequence of CBOR-32's "no TypeInteger, no bignum tags" rule, not a separate check. The bound, its four boundary vectors and the runnable metadatumIntR... |
| `CBOR-74` | REFUTED | Moved to the fees/value catalogue — Val.size is a min-UTxO rule concern, not serialisation — Val.size computes the width of the *in-memory* CompactValue representation in Word64s; it never appears on the wire and no encoder or decoder consults it. Its documented-wrong ada-only branch (.../... |
| `CBOR-78` | FOLDED | Folded into CBOR-02 and CBOR-04 — This restated the PV ≥ 9 four-shape set rule and the duplicate rules already given by CBOR-02 and CBOR-04. The four set byte-vectors now live in CBOR-02's test vector, the two map byte-vectors in C... |
| `CFG-16` | REFUTED | REFUTED — ConsensusMode does NOT accept "Genesis"/"Praos", and LowLevelGenesisOptions is NOT required in GenesisMode — The disproved claims were: (1) that ConsensusMode accepts the strings "Genesis"/"Praos", and (2) that LowLevelGenesisOptions is required — erroring with "Missing GenesisConfigFlags" — whenever ncCo... |
| `CFG-19` | FOLDED | Folded into CFG-35 — this finding duplicated CFG-35 — both say "P2P is the only topology format, a legacy Producers file fails to parse, and EnableP2P is dead". CFG-35 is kept because it is the behavioural statement an... |
| `CFG-25` | REFUTED | REFUTED — the Shelley genesis epochLength ≥ 3k/f check is NOT executed by a release node; the node-level validator is dead code and the consensus-side call is a stripped assertion — The disproved claim was that Shelley.validateGenesis is "invoked by the node at Shelley-genesis-read time via Cardano.Node.Protocol.Shelley.validateGenesis", making the 3k/f bound (and the maxKESEv... |
| `CFG-45` | FOLDED | Covered by catalogue 09 — this finding duplicated PRA-21 (conformance/catalogue/09-praos-vrf-nonces-opcert.md:730-760), which states the same on_chain_counter ≤ opcert_counter ≤ on_chain_counter + 1 bounds *and* the era-dep... |
| `CFG-46` | FOLDED | Covered by catalogue 07 — this finding duplicated ADR-38 (conformance/catalogue/07-address-crypto-encodings.md:924-956), which states the same KESBeforeStartOCERT/KESAfterEndOCERT bounds, the same t = kp - c0 derivation, an... |
| `FEE-33` | FOLDED | Folded into FEE-22 — This was not a distinct rule: it restated FEE-22's predicate (Alonzo/Rules/Utxo.hs:347-363) with a second numeric example and a "never use double" caution. Both now live in FEE-22 — the fee = 200_0... |
| `GOV-04` | FOLDED | Folded into GOV-02 — this finding duplicated GOV-02 — both reduce to "fold over individualPoolStake, look the vote up per pool" (Rules/Ratify.hs:210-226). Its content is now in GOV-02. |
| `GOV-11` | FOLDED | Folded into GOV-12 — this finding was the InfoAction row of GOV-12's table plus the ENACT no-op (Rules/Enact.hs:116). Its content is now in GOV-12. |
| `GOV-22` | REFUTED | DISPROVED — "a vote cast in the final legal epoch can never be counted" — the claim that a vote cast in epoch p+L is legal but useless — because the pass it lands in has reCurrentEpoch = p+L+1 > gasExpiresAfter, so the action "is expired in that pass and never ratified" ... |
| `HFK-34` | FOLDED | Folded into HFK-03 — This recorded a discrepancy between cardano-ledger/CHANGELOG.md:272 ("Clear out TxOuts with zero value from the UTxO upon translation into Conway", under the ## 8.2 heading at :262) and the current... |
| `HFK-40` | REFUTED | REFUTED — readGenesisMaybe is dead code, and nothing pins the node's maximum protocol version to 8 when a Conway genesis file is absent — The disproved claim was: "when no conway-genesis-file is configured, the node fabricates a dummy ConwayGenesis, hashes it via CBOR serialisation, and pins the max protocol version to 8 (Babbage) to... |
| `HSK-08` | REFUTED | REFUTED — Alonzo does NOT accept a transaction whose Plutus context fails to translate; both AlonzoContextError constructors are pre-empted by phase-1 checks. Duplicate of SCR-46 — The disproved claim was that, because Foldable (Either e) makes mapM_ f (Left …) a no-op, an Alonzo transaction whose whole collect-error list is BadTranslation reaches UTXOS, is filtered to nothin... |
| `HSK-12` | FOLDED | Folded into FEE-38 / UTX-16 / RUL-03 — this finding duplicated all three. They already state txNonDistinctRefScriptsSize's "count once per input that carries it, over the deduplicated referenceInputs ∪ inputs set" semantics with the sam... |
| `MEM-23` | REFUTED | Consensus never dedups by TxId — but since Conway the *ledger's* MEMPOOL rule rejects a fully-spent resubmission with a dedicated ConwayMempoolFailure "All inputs are spent…" (Dijkstra: AllInputsAreSpent), and only Shelley–Babbage report a BadInputsUTxO-headed list — The claim this finding was written to make — *"a resubmitted duplicate is rejected via a generic ledger double-spend error, not a distinct 'already known' error"* — is false for every era since Con... |
| `RWD-46` | FOLDED | Folded into PRA-02 — See PRA-02, which carries the recomputed constants, the exact-floor comparison and the consumer map. Nothing in this entry was wrong; it was simply the same finding twice. |
| `SEL-40` | FOLDED | Folded into SEL-39 — The succWithOrigin at + range bound, the >=-on-an-exclusive-bound test and the documented-but-unenforced At s >= forecastAt precondition are the same forecast-range shape SEL-39 already pins; they ... |
| `UTX-58` | FOLDED | Folded into UTX-14 — this finding described the OutputBootAddrAttrsTooBig → OutputTooBigUTxO remap as an Allegra/Mary translation quirk; it is in fact the live reporting path for every era after Shelley, including Alon... |

## Full index

| ID | Severity | Finding | Vector |
|---|---|---|---|
| `ADR-01` | CONSENSUS-CRITICAL | Full Shelley address header byte table — 16 valid non-Byron/non-account values; bits 1-3 of the low nibble MUST be zero (not "reserved for future networks" as CDDL prose implies) | [VERIFIED](vectors/address/ADR-01.json) |
| `ADR-02` | CONSENSUS-CRITICAL | Byron-address detection requires an EXACT full-byte match to 0x82 (the CBOR "array of length 2" byte) — not a "top-nibble = 1000" pattern match | [VERIFIED](vectors/address/ADR-02.json) |
| `ADR-03` | CONSENSUS-CRITICAL | TWO separate address decoders exist with opposite strictness defaults — decodeAddr/decodeAddrEither (always strict, used for JSON/hex/off-chain contexts) versus the DecCBOR Addr instance / fromCborBothAddr (protocol-version-gated leniency, used for actual on-chain bytes) | [VERIFIED](vectors/address/ADR-03.json) |
| `ADR-04` | CONSENSUS-CRITICAL | Three-tier address-decoder leniency gated on the DECODER version (= eraProtVerLow of the block's era, NOT the on-chain protocol-parameter version): < 7 fully lenient, 7-8 (Babbage) pointer-lenient only, >= 9 (Conway+) fully strict — and Byron addresses never get junk tolerance at any version | [GROUND_TRUTH_PENDING](vectors/address/ADR-04.json) |
| `ADR-05` | CONSENSUS-CRITICAL | Pointer varint encoding — base-128, MSB-continuation-bit, big-endian (most-significant 7-bit group first) | [VERIFIED](vectors/address/ADR-05.json) |
| `ADR-06` | CONSENSUS-CRITICAL | Strict pointer decoding (decodePtr, PV>=9) bounds Word32/Word16 by TOTAL VALUE, but still tolerates overlong (non-minimal) byte encodings up to the maximum group count — only a 4th/6th continuation byte is a hard failure | [GROUND_TRUTH_PENDING](vectors/address/ADR-06.json) |
| `ADR-07` | CONSENSUS-CRITICAL | TxIx and CertIx are 16-bit (Word16-backed); SlotNo32 (the pointer's slot field) is 32-bit — resolves the "16-bit or 64-bit" question directly, with an explicit in-source rationale | [GROUND_TRUTH_PENDING](vectors/address/ADR-07.json) |
| `ADR-08` | CONSENSUS-CRITICAL | mkPtrNormalized clamps the ENTIRE Ptr to all-zero (SlotNo32 0, TxIx 0, CertIx 0) if ANY ONE of its three fields overflows its bound — not per-field truncation, not per-field rejection | [GROUND_TRUTH_PENDING](vectors/address/ADR-08.json) |
| `ADR-09` | CONSENSUS-CRITICAL | CompactAddr's "preserves original bytes" invariant is BROKEN specifically for pointer (StakeRefPtr) addresses — always canonically re-serialized, discarding the original (possibly overlong or garbage-laden) wire bytes, regardless of protocol version | [GROUND_TRUTH_PENDING](vectors/address/ADR-09.json) |
| `ADR-10` | CONSENSUS-CRITICAL | AccountAddress (reward/withdrawal-map-key address) has an entirely SEPARATE decoder from Addr — always strict, never protocol-version-gated, exact 4-value header set | [VERIFIED](vectors/address/ADR-10.json) |
| `ADR-13` | CONSENSUS-CRITICAL | Byron address outer CBOR wrapper requires tag(24), strictly, everywhere | [GROUND_TRUTH_PENDING](vectors/address/ADR-13.json) |
| `ADR-14` | CONSENSUS-CRITICAL | Byron address CRC32 is verified unconditionally on every decode (no lenient skip), and it covers the INNER serialised 3-tuple only — never the tag-24/bytestring wrapper | [VERIFIED](vectors/address/ADR-14.json) |
| `ADR-15` | CONSENSUS-CRITICAL | AddrAttributes CBOR map keys — 1=derivation path, 2=network magic; mainnet OMITS key 2 entirely | [VERIFIED](vectors/address/ADR-15.json) |
| `ADR-17` | CONSENSUS-CRITICAL | AddressHash preimage = Blake2b-224(SHA3-256(canonical CBOR of (AddrType, AddrSpendingData, Attributes))) | [VERIFIED](vectors/address/ADR-17.json) |
| `ADR-18` | CONSENSUS-CRITICAL | bootstrapKeyHash reinterprets the 28-byte Byron root hash directly as a Shelley KeyHash (size coincidence, not a re-hash) | [GROUND_TRUTH_PENDING](vectors/address/ADR-18.json) |
| `ADR-19` | CONSENSUS-CRITICAL | Attribute-size limits differ by era/layer — Byron tx validation caps unknown attrs at < 128 bytes; the Shelley+ UTXO rule caps (HD-derivation payload + unknown attrs) at <= 64 bytes — DO NOT conflate the two numbers | [GROUND_TRUTH_PENDING](vectors/address/ADR-19.json) |
| `ADR-22` | CONSENSUS-CRITICAL | Two hash-size regimes: HASH = Blake2b-256 (32 bytes) for "everything", ADDRHASH = Blake2b-224 (28 bytes) for addresses/key-hashes | [VERIFIED](vectors/address/ADR-22.json) |
| `ADR-24` | CONSENSUS-CRITICAL | hashAnnotated / SafeToHash.originalBytes prepends NOTHING — no tag byte, no domain separator, no era marker | [VERIFIED](vectors/address/ADR-24.json) |
| `ADR-25` | CONSENSUS-CRITICAL | TxId = hash of the EXACT wire bytes of the TxBody (via cached Annotator bytes), NOT a canonical re-encoding | [VERIFIED](vectors/address/ADR-25.json) |
| `ADR-26` | CONSENSUS-CRITICAL | hashKey (KeyHash) preimage = raw 32-byte Ed25519 verkey bytes, Blake2b-224, no prefix | [VERIFIED](vectors/address/ADR-26.json) |
| `ADR-27` | CONSENSUS-CRITICAL | ScriptIntegrityHash preimage is a hand-built concatenation (NOT a MemoBytes/wire-bytes hash) — empty datum set contributes ZERO bytes, not an empty-CBOR-encoding | [GROUND_TRUTH_PENDING](vectors/address/ADR-27.json) |
| `ADR-28` | CONSENSUS-CRITICAL | PlutusV1 "double-bagging" language-view encoding bug — deliberately preserved for ScriptIntegrityHash compatibility | [GROUND_TRUTH_PENDING](vectors/address/ADR-28.json) |
| `ADR-30` | CONSENSUS-CRITICAL | PoolMetadataHash size is UNVALIDATED before protocol version 4.0, capped at 32 bytes only from PV > 4.0 onward | [GROUND_TRUTH_PENDING](vectors/address/ADR-30.json) |
| `ADR-31` | CONSENSUS-CRITICAL | Byron-to-Shelley TxId translation is a direct byte reinterpretation, not a recompute — confirms cross-era hash-space identity | [GROUND_TRUTH_PENDING](vectors/address/ADR-31.json) |
| `ADR-33` | CONSENSUS-CRITICAL | Ed25519 verification is libsodium's STRICT profile — reject S >= L, small-order R, small-order or non-canonically-encoded A, and compare [S]B - [h]A == R bytewise (non-cofactored); an RFC 8032-only Java verifier is too LAX and must be wrapped | [GROUND_TRUTH_PENDING](vectors/address/ADR-33.json) |
| `ADR-34` | CONSENSUS-CRITICAL | Ed25519 verkey/sigkey/signature sizes — sign-key on-disk format is the 32-byte SEED only, never the 64-byte libsodium expanded secret key | [GROUND_TRUTH_PENDING](vectors/address/ADR-34.json) |
| `ADR-35` | CONSENSUS-CRITICAL | VRF is ALWAYS PraosVRF (IETF draft-03, 80-byte proof) in every era — there is NO era or protocol-version selection; the draft-13 batch-compat variant (128-byte proof) ships and is tested but has no on-chain use | [VERIFIED](vectors/address/ADR-35.json) |
| `ADR-36` | CONSENSUS-CRITICAL | KES VerKey (public-key) derivation at each tree level = plain byte-concatenation hash, NO tag/index byte to distinguish left/right children | [VERIFIED](vectors/address/ADR-36.json) |
| `ADR-37` | CONSENSUS-CRITICAL | KES Sum/CompactSum signature-size growth formulas — mainnet is Sum6KES Ed25519DSIGN Blake2b_256 (448-byte signatures) in EVERY era; CompactSum's base case is 96 bytes, so CompactSum6 = 288 and CompactSum7 = 320 | [GROUND_TRUTH_PENDING](vectors/address/ADR-37.json) |
| `ADR-40` | CONSENSUS-CRITICAL | Network = {Testnet, Mainnet} derives Enum giving Testnet=0, Mainnet=1 — matches the CIP-19 address-header network-id nibble | [VERIFIED](vectors/address/ADR-40.json) |
| `ADR-41` | CONSENSUS-CRITICAL | TxOut address network-id and withdrawal-account network-id are validated per-output/per-withdrawal in the Shelley UTXO rule, not just once globally | [GROUND_TRUTH_PENDING](vectors/address/ADR-41.json) |
| `ADR-42` | CONSENSUS-CRITICAL | Separate, OPTIONAL TxBody-level network-id field (WrongNetworkInTxBody) — Alonzo era onward only, defaults to "always passes" when absent | [GROUND_TRUTH_PENDING](vectors/address/ADR-42.json) |
| `ADR-43` | CONSENSUS-CRITICAL | Stake-pool reward-account network-id was UNVALIDATED before protocol version 5 — a genuine consensus-relevant hard-fork gate on pool registration certificates | [GROUND_TRUTH_PENDING](vectors/address/ADR-43.json) |
| `ADR-48` | CONSENSUS-CRITICAL | The LENIENT pointer varint decoder accumulates into a Word64 and silently WRAPS modulo 2^64 — an eleven-group encoding of 2^70 decodes to slot 0 and is NOT clamped, so the other two fields survive | [GROUND_TRUTH_PENDING](vectors/address/ADR-48.json) |
| `ADR-49` | CONSENSUS-CRITICAL | Only the Byron address HASH PREIMAGE is decoded canonically — the outer array, the tag-24 bytestring, and the CRC uint all accept non-minimal CBOR, and such an address is accepted with its raw bytes retained | [GROUND_TRUTH_PENDING](vectors/address/ADR-49.json) |
| `ADR-53` | CONSENSUS-CRITICAL | A Byron address's network discriminator feeds the Shelley WrongNetwork UTXO check — a testnet Byron address (attribute key 2 present) in a mainnet TxOut is a validity failure | [GROUND_TRUTH_PENDING](vectors/address/ADR-53.json) |
| `ADV-L-01` | CONSENSUS-CRITICAL | CBOR nesting depth is unbounded everywhere; the only limit is the byte budget | SPEC_ONLY |
| `ADV-L-03` | CONSENSUS-CRITICAL | every UnitInterval-family field accepts negative denominators and arbitrary bignums before PV 12, and stops accepting them at PV 12 | SPEC_ONLY |
| `ADV-L-04` | CONSENSUS-CRITICAL | every supplied vkey and bootstrap witness is verified, needed or not — and there is no cap on how many | SPEC_ONLY |
| `ADV-L-09` | CONSENSUS-CRITICAL | ppuWellFormed does not forbid nOpt = 0 below protocol version 11, and a zero nOpt makes the reward calculation error out | SPEC_ONLY |
| `ADV-L-17` | CONSENSUS-CRITICAL | the exact invalid_transactions predicate is "strictly increasing", the only check is a range check, and the failure is an ErrorCall — not a DecoderError | SPEC_ONLY |
| `ADV-L-18` | CONSENSUS-CRITICAL | three block-validation rules call epochInfoPure on the attacker's header slot, and it throws rather than failing | SPEC_ONLY |
| `ADV-L-19` | CONSENSUS-CRITICAL | zip [minBound ..] silently drops everything past index 65535 — in the block's transaction list and in a transaction's outputs | SPEC_ONLY |
| `ADV-L-20` | CONSENSUS-CRITICAL | the operational-certificate KES-window check overflows a Word, and two independent predicates are load-bearing for one bound | SPEC_ONLY |
| `ADV-L-23` | CONSENSUS-CRITICAL | the ledger does no validation of the header's VRF *output* field at all — its safety rests entirely on the crypto layer deriving the output from the proof, an invariant that changed in cardano-crypto-class 2.2.0.0 | SPEC_ONLY |
| `ADV-L-25` | CONSENSUS-CRITICAL | maxBlockBodySize and maxBlockHeaderSize are not enforced by any STS rule — they live in chainChecks, which the ledger only exports | SPEC_ONLY |
| `ADV-L-27` | CONSENSUS-CRITICAL | totExUnits sums into an arbitrary-precision Natural, and txscriptfee multiplies that sum before the cap is checked | SPEC_ONLY |
| `ADV-L-28` | CONSENSUS-CRITICAL | a redeemer pointer index above 2^31 is a clean SNothing in Haskell and an out-of-bounds access in Java | SPEC_ONLY |
| `ADV-L-37` | CONSENSUS-CRITICAL | container-level acceptance rules — duplicate keys in Map-shaped body fields — are still unanswered — UNVERIFIED, not yet swept | SPEC_ONLY |
| `ADV-L-38` | CONSENSUS-CRITICAL | KES verification's acceptance set, beyond the period bound, is unswept — UNVERIFIED, not yet swept | SPEC_ONLY |
| `ADV-N-01` | CONSENSUS-CRITICAL | Chain selection is a fold over *arrival order* of a non-transitive relation; an attacker who controls delivery order picks which of two honest nodes lands on which chain | SPEC_ONLY |
| `ADV-N-02` | CONSENSUS-CRITICAL | Restart is not a fixed point of chain selection — a node can silently switch chains on restart with no new blocks | SPEC_ONLY |
| `BND-01` | CONSENSUS-CRITICAL | Non-minimal integer, length and tag heads are accepted by EVERY Shelley+ decoder; the only canonicity enforcement in the tree is Byron's | SPEC_ONLY |
| `BND-02` | CONSENSUS-CRITICAL | A Byron address's AddrType and attribute values are canonical-only — the sole canonicity check reachable from a Shelley+ transaction output | SPEC_ONLY |
| `BND-03` | CONSENSUS-CRITICAL | A non-minimal encoding of an already-present element makes it a DUPLICATE — silently deduplicated before PV 9, a decode failure from PV 9 | SPEC_ONLY |
| `BND-04` | CONSENSUS-CRITICAL | Sparse-map field keys are read with decodeWord, so 1800 IS field 0 — and duplicates field 0 | SPEC_ONLY |
| `BND-08` | CONSENSUS-CRITICAL | Coin is exactly decodeWord64 at every version — no negatives, no bignums, no 2^64 | SPEC_ONLY |
| `BND-09` | CONSENSUS-CRITICAL | DeltaCoin in an MIR certificate is an UNBOUNDED Integer and accepts bignum tags 2 and 3 | SPEC_ONLY |
| `BND-10` | CONSENSUS-CRITICAL | UnitInterval/NonNegativeInterval/PositiveInterval change integer type at PV 12 — negatives and bignums go from ACCEPTED to REJECTED | SPEC_ONLY |
| `BND-12` | CONSENSUS-CRITICAL | Every fixed-arity record decoded with decodeRecordNamed accepts INDEFINITE framing at every protocol version — including the block, the transaction, TxIn, TxOut and WitVKey | SPEC_ONLY |
| `BND-15` | CONSENSUS-CRITICAL | ProtVer has TWO stacked upper bounds — MaxVersion = 13 in the binary layer and eraProtVerHigh + 1 per era | SPEC_ONLY |
| `BND-20` | CONSENSUS-CRITICAL | AccountAddress (a withdrawal key, a pool reward account) is exactly 29 bytes with exactly four legal header bytes | SPEC_ONLY |
| `BND-21` | CONSENSUS-CRITICAL | At PV 12 a definite and an indefinite encoding of the same withdrawal key are a DUPLICATE | SPEC_ONLY |
| `BND-22` | CONSENSUS-CRITICAL | The empty MultiAsset map moves from accepted to rejected at PV 12, one level higher than the inner map did at PV 9 | SPEC_ONLY |
| `BND-25` | CONSENSUS-CRITICAL | There is NO nesting-depth limit anywhere — not in cborg, not in the ledger; the practical ceiling is maxTxSize | SPEC_ONLY |
| `BND-27` | CONSENSUS-CRITICAL | At PV 12 StakePoolParams has THREE accepted arities, chosen by peeking at slot 3 | SPEC_ONLY |
| `BND-31` | CONSENSUS-CRITICAL | Voter reserves tag 5 for a bespoke rejection, and its payload is a BARE hash, not a Credential | SPEC_ONLY |
| `BND-32` | CONSENSUS-CRITICAL | OSet preserves the WIRE order and rejects duplicates at every version — certificate order is whatever the sender wrote | SPEC_ONLY |
| `BND-33` | CONSENSUS-CRITICAL | Dijkstra's guards field accepts an EMPTY set although its CDDL forbids it, and the FIRST element fixes the element type for the whole list | SPEC_ONLY |
| `BND-36` | CONSENSUS-CRITICAL | Plutus Data constructor tags — index 6 is tag 127, index 7 is tag 1280, index 127 is tag 1400, and the general form is accepted for EVERY index | SPEC_ONLY |
| `BND-38` | CONSENSUS-CRITICAL | Plutus Data maps KEEP duplicate keys — the one map on the wire that does not deduplicate or reject | SPEC_ONLY |
| `BND-39` | CONSENSUS-CRITICAL | An inline datum's tag 24 is mandatory, its payload must be consumed in full, and there is NO size bound | SPEC_ONLY |
| `BND-41` | CONSENSUS-CRITICAL | BLS keys are FULLY validated at decode (subgroup and infinity); Ed25519 and VRF keys are not validated at all | SPEC_ONLY |
| `BND-45` | CONSENSUS-CRITICAL | ChainCode and OutputVRF are UNCONSTRAINED below PV 12, and a bootstrap witness's attributes are unconstrained at every version | SPEC_ONLY |
| `BND-46` | CONSENSUS-CRITICAL | The block header's OCert is a 4-element GROUP spliced into BHBody, so the header's arity is 15 — not a nested array | SPEC_ONLY |
| `BND-47` | CONSENSUS-CRITICAL | EpochInterval is Word32 while EpochNo and SlotNo are Word64 — the three epoch/slot scalars do NOT share a width | SPEC_ONLY |
| `BND-49` | CONSENSUS-CRITICAL | From PV 12 every byte string may be CHUNKED, and every length rule measures the CONCATENATION — except Plutus Data's, which measures each chunk | SPEC_ONLY |
| `BND-57` | CONSENSUS-CRITICAL | The null convention and the array convention each REJECT what the other requires, and the choice is fixed per field | SPEC_ONLY |
| `CBOR-01` | CONSENSUS-CRITICAL | The 23-element threshold flips definite ↔ indefinite framing | [VERIFIED](vectors/cbor/CBOR-01.json) |
| `CBOR-02` | CONSENSUS-CRITICAL | Set encoding has THREE regimes, and tag 258 is forbidden in the middle one | [VERIFIED](vectors/cbor/CBOR-02.json) |
| `CBOR-04` | CONSENSUS-CRITICAL | Map duplicate-key handling changes at PV 2 and again at PV 9 | SPEC_ONLY |
| `CBOR-05` | CONSENSUS-CRITICAL | Map keys are emitted in Haskell Ord order, NOT CBOR canonical order | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-05.json) |
| `CBOR-06` | CONSENSUS-CRITICAL | Sparse (Keyed) maps are ALWAYS definite-length, and keys are NOT in ascending order | [VERIFIED](vectors/cbor/CBOR-06.json) |
| `CBOR-07` | CONSENSUS-CRITICAL | TxBody field index table per era (which indices exist where) | [VERIFIED](vectors/cbor/CBOR-07.json) |
| `CBOR-13` | CONSENSUS-CRITICAL | Block body hash (Shelley/Allegra/Mary) — 3 raw digests concatenated, no CBOR wrapper | [VERIFIED](vectors/cbor/CBOR-13.json) |
| `CBOR-14` | CONSENSUS-CRITICAL | Block body hash (Alonzo/Babbage/Conway) — 4 segments; the empty isValid segment is ALWAYS hashed | [VERIFIED](vectors/cbor/CBOR-14.json) |
| `CBOR-16` | CONSENSUS-CRITICAL | The auxiliary-data segment is a SPARSE map keyed by tx index, with its own 23 threshold | [VERIFIED](vectors/cbor/CBOR-16.json) |
| `CBOR-17` | CONSENSUS-CRITICAL | Aux-data segment index range check, and duplicate index keys only rejected from PV 9 | SPEC_ONLY |
| `CBOR-18` | CONSENSUS-CRITICAL | a duplicate or unsorted invalid_transactions index makes the Haskell decoder raise, not decode | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-18.json) |
| `CBOR-19` | CONSENSUS-CRITICAL | The block wrapper splices raw segment bytes; array arity is 4 / 5 / 2 by era | [VERIFIED](vectors/cbor/CBOR-19.json) |
| `CBOR-20` | CONSENSUS-CRITICAL | Dijkstra abandons segwit entirely — flat hash, is_valid moved into each transaction | SPEC_ONLY |
| `CBOR-21` | CONSENSUS-CRITICAL | Segment/MemoBytes hashes are over RECEIVED byte spans; nothing is ever re-encoded on the receive path | [VERIFIED](vectors/cbor/CBOR-21.json) |
| `CBOR-22` | CONSENSUS-CRITICAL | Mutating a memoized value re-encodes at eraProtVerLow, not the current version | SPEC_ONLY |
| `CBOR-24` | CONSENSUS-CRITICAL | Script integrity hash = raw concatenation of redeemer bytes ++ datum bytes ++ language views — with datums OMITTED when empty | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-24.json) |
| `CBOR-25` | CONSENSUS-CRITICAL | PlutusV1 cost models are hashed with an INDEFINITE-length list — a preserved Alonzo bug | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-25.json) |
| `CBOR-26` | CONSENSUS-CRITICAL | The PlutusV1 language-view key is DOUBLE-encoded ("silly double bagging"), and views are sorted length-first | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-26.json) |
| `CBOR-29` | CONSENSUS-CRITICAL | Datum hash is over the INNER Plutus-data bytes, not the tag-24 wrapper | [VERIFIED](vectors/cbor/CBOR-29.json) |
| `CBOR-35` | CONSENSUS-CRITICAL | MultiAsset zero quantities — silently PRUNED before PV 9, REJECTED from PV 9 | SPEC_ONLY |
| `CBOR-38` | CONSENSUS-CRITICAL | Address decoding — pre-Babbage tolerated trailing garbage and CROPPED it; the compact form differs from the received bytes | SPEC_ONLY |
| `CBOR-39` | CONSENSUS-CRITICAL | Ptr components that overflow are normalised to Ptr 0 0 0 before PV 9 | SPEC_ONLY |
| `CBOR-41` | CONSENSUS-CRITICAL | Every UnitInterval/NonNegativeInterval/PositiveInterval on the wire is ALWAYS tagged 30, at every version | [VERIFIED](vectors/cbor/CBOR-41.json) |
| `CBOR-43` | CONSENSUS-CRITICAL | Maybe/StrictMaybe are encoded as a 0- or 1-element ARRAY, not null | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-43.json) |
| `CBOR-56` | CONSENSUS-CRITICAL | IPv4/IPv6 are encoded LITTLE-ENDIAN inside a bytestring | [VERIFIED](vectors/cbor/CBOR-56.json) |
| `CBOR-60` | CONSENSUS-CRITICAL | Byron addresses are recognised by the leading byte 0x82 and decoded as full Byron CBOR | SPEC_ONLY |
| `CBOR-61` | CONSENSUS-CRITICAL | Redeemers switch from a LIST of flat records to a MAP at PV 9, and the list form is forbidden at PV 12 | [VERIFIED](vectors/cbor/CBOR-61.json) |
| `CBOR-63` | CONSENSUS-CRITICAL | TxWits field indices — non-monotonic encoder order, and PlutusV4 has NO witness-set index | [VERIFIED](vectors/cbor/CBOR-63.json) |
| `CBOR-64` | CONSENSUS-CRITICAL | Shelley/Alonzo script witnesses are a bare LIST of scripts, re-hashed on decode | [VERIFIED](vectors/cbor/CBOR-64.json) |
| `CBOR-66` | CONSENSUS-CRITICAL | Auxiliary data has THREE wire shapes discriminated by token type; the Alonzo shape uses a MANDATORY tag 259 | [VERIFIED](vectors/cbor/CBOR-66.json) |
| `CBOR-69` | CONSENSUS-CRITICAL | THREE different numberings exist for the four Plutus languages | [VERIFIED](vectors/cbor/CBOR-69.json) |
| `CBOR-71` | CONSENSUS-CRITICAL | Timelock scripts are a strict superset of Shelley MultiSig, sharing tags and the script-hash prefix | SPEC_ONLY |
| `CBOR-75` | CONSENSUS-CRITICAL | Dijkstra transactions have TWO wire shapes, and the is_valid flag sits in a different position in each | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-75.json) |
| `CBOR-80` | CONSENSUS-CRITICAL | Babbage+ TxOut has TWO wire shapes — the encoder emits the legacy 2/3-element ARRAY whenever there is no inline datum and no reference script | [VERIFIED](vectors/cbor/CBOR-80.json) |
| `CBOR-81` | CONSENSUS-CRITICAL | Alonzo+ transaction size for the min-fee rule is computed over a 3-element encoding WITHOUT is_valid, at eraProtVerLow | [VERIFIED](vectors/cbor/CBOR-81.json) |
| `CBOR-82` | CONSENSUS-CRITICAL | The Alonzo..Conway top-level transaction is a 4-element array with is_valid BEFORE the auxiliary data — and the decoder also accepts 3 | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-82.json) |
| `CBOR-83` | CONSENSUS-CRITICAL | StakePoolParams gains an optional BLS key at PV >= 12, and the decoder PEEKS to decide whether it is present | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-83.json) |
| `CBOR-84` | CONSENSUS-CRITICAL | Witness-set duplicate and emptiness rules differ PER KEY and per version — Plutus scripts reject duplicates from PV 9, everything else from PV 12 | SPEC_ONLY |
| `CBOR-85` | CONSENSUS-CRITICAL | A witness set with no key 5 still contributes the era-default empty Redeemers bytes to the script-integrity preimage | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-85.json) |
| `CBOR-86` | CONSENSUS-CRITICAL | A language enabled without a cost model contributes f6 (null) to its language view, not an empty list | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-86.json) |
| `CDL-02` | CONSENSUS-CRITICAL | Shelley's script_n_of_k threshold is int32 in the CDDL and 64-bit Int in the decoder | SPEC_ONLY |
| `CDL-04` | CONSENSUS-CRITICAL | unit_interval / nonnegative_interval components are uint in the CDDL but arbitrary-precision *signed* integers in the decoder, until PV 12 | SPEC_ONLY |
| `CDL-05` | CONSENSUS-CRITICAL | Mary/Alonzo/Babbage accept an empty inner asset map, which every multiasset rule forbids | SPEC_ONLY |
| `CDL-10` | CONSENSUS-CRITICAL | nonempty_oset, nonempty_set and nonempty_list are byte-for-byte identical CDDL rules with three different decoder semantics | SPEC_ONLY |
| `CDL-18` | CONSENSUS-CRITICAL | alonzo.cddl key 17 is labelled "ada per utxo byte" but Alonzo's key 17 is ada per 8-byte *word* | SPEC_ONLY |
| `CDL-21` | CONSENSUS-CRITICAL | Byron twit lists four alternatives; the decoder implements two | SPEC_ONLY |
| `CDL-22` | CONSENSUS-CRITICAL | Byron addrtype allows 1 (Script) and any value above 2; the decoder accepts only 0 and 2 | SPEC_ONLY |
| `CDL-25` | CONSENSUS-CRITICAL | Byron blocksig lists three alternatives; the decoder accepts only tag 2 | SPEC_ONLY |
| `CDL-29` | CONSENSUS-CRITICAL | Inside one Byron block, [* x] means indefinite-length in most positions and definite-length in one | SPEC_ONLY |
| `CDL-33` | CONSENSUS-CRITICAL | address = bytes plus a comment table — and the table lists header patterns the decoder rejects, while the network id is one bit, not four | SPEC_ONLY |
| `CDL-38` | CONSENSUS-CRITICAL | The two transaction_output forms are not interchangeable — the CDDL comment saying so is wrong | SPEC_ONLY |
| `CDL-41` | CONSENSUS-CRITICAL | Dijkstra's guards in key-hash form is normalised to credentials on decode and re-encodes as a different byte string | SPEC_ONLY |
| `CDL-44` | CONSENSUS-CRITICAL | Inside one Byron block, the TxAux pair is definite-length while the list holding it is indefinite-length | SPEC_ONLY |
| `CFG-05` | CONSENSUS-CRITICAL | RequiresNetworkMagic defaults to RequiresNoMagic when omitted | SPEC_ONLY |
| `CFG-08` | CONSENSUS-CRITICAL | ExperimentalHardForksEnabled gates whether Dijkstra genesis/hard-fork keys are parsed at all | SPEC_ONLY |
| `CFG-23` | CONSENSUS-CRITICAL | ShelleyGenesis.systemStart is ISO-8601 UTC text; Byron's startTime is a raw Unix-epoch-seconds integer | SPEC_ONLY |
| `CFG-24` | CONSENSUS-CRITICAL | Bounded-rational genesis fields (activeSlotsCoeff, protocol-param ratios) accept either a decimal number or a {"numerator":…,"denominator":…} object, with a hard-coded max-decimals cap on the decimal form | SPEC_ONLY |
| `CFG-27` | CONSENSUS-CRITICAL | Alonzo costModels accepts either a parameter-name-keyed JSON object or a plain JSON array of integers, per language | SPEC_ONLY |
| `CFG-28` | CONSENSUS-CRITICAL | The Alonzo (PlutusV1) cost-model parameter *names* used in genesis JSON differ from Plutus's own ParamName names for 6 parameters — this fixes the canonical array ordering | SPEC_ONLY |
| `CFG-29` | CONSENSUS-CRITICAL | Conway's plutusV3CostModel must be a plain JSON array — the object/map form legal for Alonzo's costModels is *not* accepted here | SPEC_ONLY |
| `CFG-31` | CONSENSUS-CRITICAL | Genesis hash algorithm differs by era: Byron hashes *re-serialized canonical JSON*; Shelley/Alonzo/Conway/Dijkstra hash the *raw file bytes* — neither is "hash the parsed value" | SPEC_ONLY |
| `CFG-32` | CONSENSUS-CRITICAL | Byron genesis numeric values are encoded as JSON *strings*, not numbers — the rule is per Haskell type in cardano-prelude's canonical-JSON instances, not per magnitude | SPEC_ONLY |
| `FEE-01` | CONSENSUS-CRITICAL | Shelley-MA scaledMinDeposit derives coinsPerUTxOWord at runtime, not from a protocol parameter | SPEC_ONLY |
| `FEE-02` | CONSENSUS-CRITICAL | Alonzo coinsPerUTxOWord is a real protocol param, and utxoEntrySize adds a flat dataHashSize surcharge | [VERIFIED](vectors/fees/FEE-02.json) |
| `FEE-03` | CONSENSUS-CRITICAL | Babbage/Conway/Dijkstra min-UTxO measures the WHOLE TxOut as it arrived on the wire (not just the Value, and not a re-serialisation) | [GROUND_TRUTH_PENDING](vectors/fees/FEE-03.json) |
| `FEE-05` | CONSENSUS-CRITICAL | Val.size ada-only fast path is a hardcoded constant 2, documented as WRONG for Mary | SPEC_ONLY |
| `FEE-06` | CONSENSUS-CRITICAL | Exact Value representation-size formula (bytes) and its magic constants | SPEC_ONLY |
| `FEE-07` | CONSENSUS-CRITICAL | maxValSize is a HARDCODED CONSTANT (4000) in Allegra/Mary, only becomes a real protocol parameter from Alonzo | SPEC_ONLY |
| `FEE-08` | CONSENSUS-CRITICAL | maxValSize check uses real CBOR byte length, NOT the Val.size word-count formula — two unrelated "size" concepts | SPEC_ONLY |
| `FEE-09` | CONSENSUS-CRITICAL | isMultiAssetSmallEnough (Word16 compact-offset limit, 65535) is a SEPARATE hard cap from maxValSize | SPEC_ONLY |
| `FEE-10` | CONSENSUS-CRITICAL | Zero-quantity MultiAsset entries: decode behaviour is PROTOCOL-VERSION-GATED (silently pruned -> hard rejected) | SPEC_ONLY |
| `FEE-12` | CONSENSUS-CRITICAL | A negative asset quantity CANNOT be decoded into a TxOut's Value at all — the decoder itself is unsigned (Word64-based); only the Mint field's decoder is signed (Int64-bounded) | SPEC_ONLY |
| `FEE-13` | CONSENSUS-CRITICAL | canonicalMapUnion (MultiAsset's <>) self-prunes results that sum to exactly zero | SPEC_ONLY |
| `FEE-14` | CONSENSUS-CRITICAL | Deposit refunds always use the amount stored at registration time, never the current PParam — true since Shelley, not a Conway novelty | SPEC_ONLY |
| `FEE-15` | CONSENSUS-CRITICAL | Pool re-registration never re-charges or refunds the deposit — deposit is fixed at first registration | SPEC_ONLY |
| `FEE-16` | CONSENSUS-CRITICAL | Pool deposit refund at retirement uses the stored per-pool deposit; if reward account is unregistered, refund goes to treasury instead of being lost | SPEC_ONLY |
| `FEE-19` | CONSENSUS-CRITICAL | Governance-action deposit refund at epoch boundary is conditional on the return account still being registered; unclaimed amounts go to treasury | SPEC_ONLY |
| `FEE-23` | CONSENSUS-CRITICAL | Babbage+ collateral sufficiency/equality checks use NET collateral (inputs minus collateral-return output), not gross collateral input sum | SPEC_ONLY |
| `FEE-25` | CONSENSUS-CRITICAL | On Phase-2 script failure, the fee actually collected equals net collateral (collAdaBalance), added to the fee pot; the return output becomes a real UTxO entry | SPEC_ONLY |
| `FEE-28` | CONSENSUS-CRITICAL | DeltaCoin is a distinct signed newtype used for reserves/treasury/fee deltas each epoch boundary | SPEC_ONLY |
| `FEE-29` | CONSENSUS-CRITICAL | monetary expansion (rho) formula — floor rounding, min 1 eta cap, and a d >= 0.8 short-circuit | SPEC_ONLY |
| `FEE-30` | CONSENSUS-CRITICAL | treasury cut (tau) formula — floor rounding applied to (fees + deltaR1), not to fees alone | SPEC_ONLY |
| `FEE-34` | CONSENSUS-CRITICAL | Coin CBOR decode of the base type only ever reads Word64, never arbitrary-precision — a decoded Coin is implicitly bounded even though the type is Integer | SPEC_ONLY |
| `FEE-35` | CONSENSUS-CRITICAL | Conway reference-script fee tiering — exact exponential formula, per-tier floor, hardcoded 25,600-byte tier and 1.2x multiplier | [VERIFIED](vectors/fees/FEE-35.json) |
| `FEE-36` | CONSENSUS-CRITICAL | ppRefScriptCostMultiplierG (1.2x) and ppRefScriptCostStrideG (25,600 bytes) are HARDCODED CONSTANTS disguised as protocol-parameter accessors — not updatable via governance | SPEC_ONLY |
| `FEE-37` | CONSENSUS-CRITICAL | ppMaxRefScriptSizePerTxG (204,800 bytes) and ppMaxRefScriptSizePerBlockG (1,048,576 bytes) are ALSO hardcoded constants, not real protocol parameters | SPEC_ONLY |
| `FEE-39` | CONSENSUS-CRITICAL | Block-level reference-script size accounting is protocol-version-gated: independent per-tx sums (PV<=10) vs. a running intra-block UTxO accumulator (PV>10) | SPEC_ONLY |
| `FEE-40` | CONSENSUS-CRITICAL | The transaction "size" used for both minFeeTx and maxTxSize is a synthetic re-serialization — distinct from the real on-chain (segwit) encoding AND from the mempool-submission encoding | SPEC_ONLY |
| `FEE-41` | CONSENSUS-CRITICAL | Plutus script execution-unit fee (txscriptfee) rounds with CEILING on the combined mem+step cost — opposite rounding direction from the reference-script tier fee (FEE-35, floor) and monetary expansion (floor) | SPEC_ONLY |
| `FEE-42` | CONSENSUS-CRITICAL | maxTxExUnits (per-transaction, pointwise) and maxBlockExUnits (block-wide sum, pointwise) are two structurally separate checks enforced in two different STS rules | SPEC_ONLY |
| `FEE-46` | CONSENSUS-CRITICAL | The Allegra/Mary min-UTxO RULE is miswired in the current source — pointwise (<) can never fire for an output holding a positive token, so Mary's min-ada is unenforced for multi-asset outputs | SPEC_ONLY |
| `FEE-47` | CONSENSUS-CRITICAL | Babbage+ TxOut has two legal wire shapes and each is priced by its own decoded byte span | SPEC_ONLY |
| `FEE-48` | CONSENSUS-CRITICAL | Babbage collateral inputs MAY carry native tokens, provided the collateral-return output takes every one of them back | SPEC_ONLY |
| `FEE-49` | CONSENSUS-CRITICAL | Conway's deposit total in the balance equation includes DRep deposits and proposal deposits, and produced includes the treasury donation | SPEC_ONLY |
| `FEE-50` | CONSENSUS-CRITICAL | The minimum-fee formula is a three-term composition that grows by one term per era — and the size term multiplies a Word32 | SPEC_ONLY |
| `FEE-51` | CONSENSUS-CRITICAL | A redeemer-less transaction still has its collateral inputs resolved and its collateral-return output size-checked | SPEC_ONLY |
| `FEE-52` | CONSENSUS-CRITICAL | POOLREAP aggregates refunds per reward account before the registered/unregistered split, and reduces the deposit pot by the STORED deposits | SPEC_ONLY |
| `FEE-53` | CONSENSUS-CRITICAL | At PV < 9 the MultiAsset size cap is measured AFTER zero-pruning, so the same bytes can pass at PV 8 and fail at PV 9 for a different reason | SPEC_ONLY |
| `FEE-54` | CONSENSUS-CRITICAL | Every Alonzo ada-only output must hold at least 999,978 lovelace on mainnet — a directly checkable number the min-ada formula never states | SPEC_ONLY |
| `GOV-01` | CONSENSUS-CRITICAL | RATIFY runs against an epoch-boundary snapshot, not live state | [VERIFIED](vectors/governance/GOV-01.json) |
| `GOV-02` | CONSENSUS-CRITICAL | SPO acceptance denominator is pdTotalActiveStake − abstainStake, not the sum of votes | [VERIFIED](vectors/governance/GOV-02.json) |
| `GOV-03` | CONSENSUS-CRITICAL | SPO *default* (non-)vote is action-type- and protocol-version-dependent | [VERIFIED](vectors/governance/GOV-03.json) |
| `GOV-05` | CONSENSUS-CRITICAL | DRep denominator excludes unregistered *and* expired DReps entirely | [VERIFIED](vectors/governance/GOV-05.json) |
| `GOV-06` | CONSENSUS-CRITICAL | DRepAlwaysNoConfidence is always in the DRep denominator; DRepAlwaysAbstain never is | [VERIFIED](vectors/governance/GOV-06.json) |
| `GOV-07` | CONSENSUS-CRITICAL | committee acceptance counts *members*, not stake, and a non-voting member is a No | [VERIFIED](vectors/governance/GOV-07.json) |
| `GOV-08` | CONSENSUS-CRITICAL | many cold credentials sharing one hot credential produce many votes | [VERIFIED](vectors/governance/GOV-08.json) |
| `GOV-09` | CONSENSUS-CRITICAL | committeeMinSize is compared against the count of active members, and is skipped during bootstrap | [VERIFIED](vectors/governance/GOV-09.json) |
| `GOV-10` | CONSENSUS-CRITICAL | SNothing threshold rejects; a 0 threshold auto-accepts (even for bodies forbidden to vote) | [VERIFIED](vectors/governance/GOV-10.json) |
| `GOV-12` | CONSENSUS-CRITICAL | which bodies may vote on which action — the full table, incl. the "forbidden ⇒ accepts" cases | [VERIFIED](vectors/governance/GOV-12.json) |
| `GOV-13` | CONSENSUS-CRITICAL | UpdateCommittee uses the *no-confidence* thresholds only when there is literally no committee — an emptied committee is still SJust | [GROUND_TRUTH_PENDING](vectors/governance/GOV-13.json) |
| `GOV-14` | CONSENSUS-CRITICAL | SPOs vote on a ParameterChange only if it touches the SecurityGroup — and the exact membership matters | [VERIFIED](vectors/governance/GOV-14.json) |
| `GOV-15` | CONSENSUS-CRITICAL | DRep threshold for ParameterChange is the maximum over the touched groups, and minBound for an empty update | [VERIFIED](vectors/governance/GOV-15.json) |
| `GOV-16` | CONSENSUS-CRITICAL | bootstrap phase is pvMajor == 9 exactly | [VERIFIED](vectors/governance/GOV-16.json) |
| `GOV-18` | CONSENSUS-CRITICAL | during bootstrap all DRep thresholds are forced to 0, so the DRep body auto-accepts | [VERIFIED](vectors/governance/GOV-18.json) |
| `GOV-19` | CONSENSUS-CRITICAL | GovActionId index is the position in the OSet ordering of proposalProcedures | [VERIFIED](vectors/governance/GOV-19.json) |
| `GOV-21` | CONSENSUS-CRITICAL | proposal expiry — gasExpiresAfter = proposedIn + govActionLifetime, removed only when gasExpiresAfter < reCurrentEpoch | [VERIFIED](vectors/governance/GOV-21.json) |
| `GOV-23` | CONSENSUS-CRITICAL | delayingAction set, and rsDelayed is reset at every pulser start — the delay is *within one pass* | [VERIFIED](vectors/governance/GOV-23.json) |
| `GOV-24` | CONSENSUS-CRITICAL | STALE COMMENT — a delayed proposal does *not* get its expiry extended | [VERIFIED](vectors/governance/GOV-24.json) |
| `GOV-25` | CONSENSUS-CRITICAL | competing proposals are considered in a global priority order, then submission order, in one sequential fold | [VERIFIED](vectors/governance/GOV-25.json) |
| `GOV-26` | CONSENSUS-CRITICAL | prevActionAsExpected — only *parented* actions are chained; TreasuryWithdrawals and InfoAction are always "as expected" | [GROUND_TRUTH_PENDING](vectors/governance/GOV-26.json) |
| `GOV-28` | CONSENSUS-CRITICAL | enactment prunes siblings + their descendants; expiry prunes descendants | [VERIFIED](vectors/governance/GOV-28.json) |
| `GOV-29` | CONSENSUS-CRITICAL | refund destination is the proposal's return-account credential; if the account is gone the deposit goes to the treasury | [VERIFIED](vectors/governance/GOV-29.json) |
| `GOV-31` | CONSENSUS-CRITICAL | treasury-withdrawal sum check is cumulative within a RATIFY pass, against a snapshot treasury | [VERIFIED](vectors/governance/GOV-31.json) |
| `GOV-32` | CONSENSUS-CRITICAL | at the boundary, withdrawals to accounts that vanished are silently dropped and the funds stay in the treasury | [GROUND_TRUTH_PENDING](vectors/governance/GOV-32.json) |
| `GOV-34` | CONSENSUS-CRITICAL | UpdateCommittee semantics — remove first, then union with additions, threshold always replaced | [VERIFIED](vectors/governance/GOV-34.json) |
| `GOV-35` | CONSENSUS-CRITICAL | validCommitteeTerm is re-evaluated at ratification time against the current epoch | [VERIFIED](vectors/governance/GOV-35.json) |
| `GOV-36` | CONSENSUS-CRITICAL | elected committee members may serve through their expiry epoch inclusive — the maxTermLength = 0 case | [VERIFIED](vectors/governance/GOV-36.json) |
| `GOV-37` | CONSENSUS-CRITICAL | CommitteeState entries survive re-election — a resigned member must be *removed* before re-adding | [VERIFIED](vectors/governance/GOV-37.json) |
| `GOV-40` | CONSENSUS-CRITICAL | DRep expiry is currentEpoch + drepActivity − numDormantEpochs, except at PV9 | [VERIFIED](vectors/governance/GOV-40.json) |
| `GOV-41` | CONSENSUS-CRITICAL | the dormant-epoch mechanism — increment condition, reset trigger, and the "already too far gone" exclusion | [VERIFIED](vectors/governance/GOV-41.json) |
| `GOV-42` | CONSENSUS-CRITICAL | voting refreshes the DRep's expiry for every DRep that voted in the transaction | [VERIFIED](vectors/governance/GOV-42.json) |
| `GOV-43` | CONSENSUS-CRITICAL | dormancy/voting-expiry updates and withdrawal draining always run before certificates; at PV≥11 they move rule and split the failure | [VERIFIED](vectors/governance/GOV-43.json) |
| `GOV-45` | CONSENSUS-CRITICAL | the DRep voting stake includes account balance + instant stake + proposal deposits, and drops delegations to unregistered credential DReps | [VERIFIED](vectors/governance/GOV-45.json) |
| `GOV-46` | CONSENSUS-CRITICAL | SPO voting stake comes from the mark snapshot, not the leader-schedule snapshot | [VERIFIED](vectors/governance/GOV-46.json) |
| `GOV-53` | CONSENSUS-CRITICAL | Dijkstra reuses Conway RATIFY/ENACT verbatim, but sub-transactions get their own GovActionId namespace | [GROUND_TRUTH_PENDING](vectors/governance/GOV-53.json) |
| `GOV-54` | CONSENSUS-CRITICAL | Dijkstra promotes the ref-script parameters and adds Leios parameters — all NetworkGroup + SecurityGroup | [GROUND_TRUTH_PENDING](vectors/governance/GOV-54.json) |
| `GOV-56` | CONSENSUS-CRITICAL | %? returns 0 on a zero denominator — "nobody can vote" is a rejection, not an acceptance | [VERIFIED](vectors/governance/GOV-56.json) |
| `GOV-59` | CONSENSUS-CRITICAL | Dijkstra's EPOCH takes the mark snapshot last — after POOLREAP, enactment, refunds and HARDFORK | [VERIFIED](vectors/governance/GOV-59.json) |
| `GOV-60` | CONSENSUS-CRITICAL | HARDFORK runs only when the protocol version changes, and rebuilds every DRep delegation at major 10 | [VERIFIED](vectors/governance/GOV-60.json) |
| `GOV-61` | CONSENSUS-CRITICAL | at PV9 a delegation to an unregistered DRep is legal, and re-delegation leaves the old reverse edge behind | [VERIFIED](vectors/governance/GOV-61.json) |
| `GOV-66` | CONSENSUS-CRITICAL | a ParameterChange enacted earlier in a pass changes the thresholds for later actions in the same pass | [VERIFIED](vectors/governance/GOV-66.json) |
| `GOV-68` | CONSENSUS-CRITICAL | pdTotalActiveStake can never be zero — the SPO denominator only collapses through abstention | [GROUND_TRUTH_PENDING](vectors/governance/GOV-68.json) |
| `HDR-03` | CONSENSUS-CRITICAL | The "actual body size" is the concatenated length of the *received* segment slices — no outer array header, no re-encoding — except in Dijkstra | SPEC_ONLY |
| `HDR-04` | CONSENSUS-CRITICAL | The ChainSync rollForward order is fixed — six steps, four of which can terminate the connection and three of which are validity verdicts | SPEC_ONLY |
| `HDR-05` | CONSENSUS-CRITICAL | The clock-skew boundary is strict on the rejecting side — a header arriving exactly skew early is accepted | SPEC_ONLY |
| `HDR-06` | CONSENSUS-CRITICAL | A header beyond the forecast horizon blocks while the candidate is still preferable, and is rejected with CandidateTooSparse once it is not | SPEC_ONLY |
| `HDR-07` | CONSENSUS-CRITICAL | Block number is strict successor equality, not monotonicity — and it is the *first* check of all | SPEC_ONLY |
| `HDR-08` | CONSENSUS-CRITICAL | Slot monotonicity is >= against succ(tipSlot) — strict for every Shelley-based era, non-strict only for a Byron EBB | SPEC_ONLY |
| `HDR-11` | CONSENSUS-CRITICAL | Both size checks in the envelope are inclusive (<=), and the body-size check compares the header's declared size against the ledger view's maximum | SPEC_ONLY |
| `HDR-15` | CONSENSUS-CRITICAL | The TPraos overlay branch is chosen before any VRF or opcert work, and a non-active overlay slot fails unconditionally | SPEC_ONLY |
| `HDR-16` | CONSENSUS-CRITICAL | Praos's opcert checks run in a fixed six-step order, and two of them straddle the counter | SPEC_ONLY |
| `HDR-17` | CONSENSUS-CRITICAL | An issuer absent from the pool distribution fails at the *lookup*, before any VRF arithmetic — including when f = 1 | SPEC_ONLY |
| `HDR-18` | CONSENSUS-CRITICAL | checkLeaderNatValue has three outcomes, not two — MaxReached is a rejection | SPEC_ONLY |
| `HDR-21` | CONSENSUS-CRITICAL | When a whole block is applied, the body is validated before the header — the opposite of the ChainSync order and of the doc comment | SPEC_ONLY |
| `HDR-24` | CONSENSUS-CRITICAL | The body-size and body-hash checks are == and both are reachable with an empty body | SPEC_ONLY |
| `HDR-25` | CONSENSUS-CRITICAL | Two headers in the same slot: rejected on the same chain, accepted on different chains — the difference between validity and selection | SPEC_ONLY |
| `HDR-27` | CONSENSUS-CRITICAL | At an epoch boundary nothing in header validation changes; the boundary lives entirely in tickChainDepState, and it fires once however many epochs are skipped | SPEC_ONLY |
| `HDR-28` | CONSENSUS-CRITICAL | At a hard-fork boundary the era check compares the header against the ledger view's era, which is the forecast era for the header's own slot | SPEC_ONLY |
| `HDR-29` | CONSENSUS-CRITICAL | CandidateTooSparse — a peer whose chain has a slot gap wider than one forecast window is disconnected, not merely waited on | SPEC_ONLY |
| `HDR-30` | CONSENSUS-CRITICAL | checkValid ticks the header state before validating it — the epoch nonce rotates on the header-only path | SPEC_ONLY |
| `HFK-01` | CONSENSUS-CRITICAL | Byron address bytes are wrapped verbatim into a Shelley bootstrap address, never re-derived | SPEC_ONLY |
| `HFK-02` | CONSENSUS-CRITICAL | TxId hashes are byte-reinterpreted across the Byron/Shelley hash-algorithm boundary | SPEC_ONLY |
| `HFK-04` | CONSENSUS-CRITICAL | Byron genesis/delegation verification keys are never translated — GenDelegs comes 100% from the Shelley genesis file | SPEC_ONLY |
| `HFK-05` | CONSENSUS-CRITICAL | Shelley PParams right after the hard fork come 100% from the Shelley genesis file — there is no Byron→Shelley protocol-parameter mapping function anywhere in the codebase | SPEC_ONLY |
| `HFK-08` | CONSENSUS-CRITICAL | AVVM/bootstrap-redeemer addresses are stashed at the Byron→Shelley boundary, then deleted and refunded to reserves at the *next* hard fork, Shelley→Allegra | SPEC_ONLY |
| `HFK-10` | CONSENSUS-CRITICAL | sgSystemStart on mainnet is the *Byron* genesis launch time (2017-09-23), not the Shelley hard-fork date — slot 0 is continuous across the boundary | SPEC_ONLY |
| `HFK-11` | CONSENSUS-CRITICAL | The "submit before end of epoch" boundary is firstSlotNextEpoch − 2 × stabilityWindow, and stabilityWindow = ⌈3k/f⌉ — i.e. effectively ⌈6k/f⌉ slots before the epoch end, not "2k" | SPEC_ONLY |
| `HFK-12` | CONSENSUS-CRITICAL | The candidate-nonce freeze point is 3k/f through Babbage and 4k/f only from Conway — the ledger's 4k/f randomnessStabilisationWindow drives RUPD, not the nonce | SPEC_ONLY |
| `HFK-13` | CONSENSUS-CRITICAL | pvCanFollow — the only two legal protocol-version bumps | SPEC_ONLY |
| `HFK-14` | CONSENSUS-CRITICAL | The PPUP/Update mechanism is *completely removed* from Conway onward — it is a VoidEraRule, enforced at the type level | SPEC_ONLY |
| `HFK-15` | CONSENSUS-CRITICAL | Conway's HardForkInitiation governance action reuses the exact same pvCanFollow bump rule as the old PPUP mechanism | SPEC_ONLY |
| `HFK-16` | CONSENSUS-CRITICAL | Conway's "bootstrap phase" is pvMajor == 9 *exactly*, not pvMajor >= 9 | SPEC_ONLY |
| `HFK-17` | CONSENSUS-CRITICAL | During bootstrap phase (Conway PV9 only), only ParameterChange, HardForkInitiation, and InfoAction proposals are allowed | SPEC_ONLY |
| `HFK-19` | CONSENSUS-CRITICAL | Byron's protocol-version bump requires a candidate confirmed at least 4k slots before the new epoch — and takes effect only at the epoch boundary, not immediately | SPEC_ONLY |
| `HFK-20` | CONSENSUS-CRITICAL | Byron's endorsement threshold is floor(stakeRatio × numGenesisKeys) — mainnet's exact worked value is 4-of-7, not a simple majority | SPEC_ONLY |
| `HFK-28` | CONSENSUS-CRITICAL | ConwayGenesis's delegs/initialDReps fields are IGNORED by the real Babbage→Conway hard-fork translation — they are only consumed by a *separate* genesis-network bootstrap code path | SPEC_ONLY |
| `HFK-30` | CONSENSUS-CRITICAL | The interim constitutional committee and constitution at the Babbage→Conway hard fork come wholly from the Conway genesis file — mainnet's exact values are 7 members, 2/3 threshold, epoch-580 expiry each | SPEC_ONLY |
| `HFK-31` | CONSENSUS-CRITICAL | A landmine, documented in-source: the DRep-pulser's EnactState must be seeded from the *same* translated EnactState used for the current GovState, or the first EPOCH rule call resets the pulser | SPEC_ONLY |
| `HFK-33` | CONSENSUS-CRITICAL | ProtVer becomes non-updatable via ParameterChange starting in Conway (toNoUpdate) | SPEC_ONLY |
| `HFK-36` | CONSENSUS-CRITICAL | Byron's genesis hash is computed over re-rendered canonical JSON, not the raw file bytes — the opposite of every later era | SPEC_ONLY |
| `HFK-37` | CONSENSUS-CRITICAL | Shelley/Alonzo/Conway genesis hashes are computed as blake2b-256 of the raw file bytes, exactly as read from disk (whitespace-sensitive) | [VERIFIED](vectors/hardfork/HFK-37.json) |
| `HFK-38` | CONSENSUS-CRITICAL | The TPraos initial epoch nonce is *literally* Nonce(blake2b-256(shelley-genesis-file-bytes)) — computed in cardano-node's config layer, not in consensus or the ledger | SPEC_ONLY |
| `HFK-41` | CONSENSUS-CRITICAL | EraParams/SafeZone — the consensus-side horizon that bounds when wall-clock↔slot translation is safe, and why it must be a *double* safe zone | SPEC_ONLY |
| `HFK-42` | CONSENSUS-CRITICAL | TriggerHardForkAtVersion on mainnet always equals the next era's eraProtVerLow — and the Shelley-side HFC additionally waits for k *blocks* (not slots) past the PPUP voting deadline before it will report the transition epoch to the Hard Fork Combinator as certain | SPEC_ONLY |
| `HFK-43` | CONSENSUS-CRITICAL | Byron's consensus-side hard-fork trigger accepts a candidate by *either* of two independent stability paths — 2k *slots* (the ledger's own verdict) or k *blocks* — a third and fourth threshold distinct from the ledger's 4k-slot/4-of-7-key confirmation rule (HFK-19/20) | SPEC_ONLY |
| `HFK-45` | CONSENSUS-CRITICAL | Babbage→Conway ledger-state translation silently discards any still-pending genesis-key ProposedPPUpdates from the old PPUP mechanism | SPEC_ONLY |
| `HFK-46` | CONSENSUS-CRITICAL | Legacy pointer-address (Ptr) instant-stake balances have no representation in Conway and are silently dropped at the Babbage/Conway boundary | SPEC_ONLY |
| `HFK-47` | CONSENSUS-CRITICAL | Conway has an intra-era HARDFORK rule that rewrites ledger state at protocol versions 10 and 11 — a hard fork inside an era, with no TranslateEra instance anywhere | SPEC_ONLY |
| `HFK-48` | CONSENSUS-CRITICAL | The input/reference-input disjointness check moves out of the UTXO rule at PV11 and becomes a PlutusV3-context-only check | SPEC_ONLY |
| `HFK-49` | CONSENSUS-CRITICAL | The hard-fork combinator translates the un-ticked old-era state and only then ticks it in the new era — every era-translation vector depends on this ordering | SPEC_ONLY |
| `HFK-50` | CONSENSUS-CRITICAL | Block-level reference-script size is measured against the block-start UTxO up to PV10 and against a UTxO that grows with each transaction from PV11 | SPEC_ONLY |
| `HFK-53` | CONSENSUS-CRITICAL | Plutus script semantics are keyed on the live major protocol version, not on the era — builtin availability changes at 9, 10 and 11 inside Conway | SPEC_ONLY |
| `HFK-54` | CONSENSUS-CRITICAL | Ten CBOR decoders change shape at "PV9" and twenty at "PV12" — and none of them is named by a hardfork* predicate | SPEC_ONLY |
| `HIS-01` | CONSENSUS-CRITICAL | Alonzo PV5 handed every Plutus script the constant POSIXTime 1 000 000 000 000 — the switch that encoded this was deleted | SPEC_ONLY |
| `HIS-02` | CONSENSUS-CRITICAL | Slot→time translation for Plutus and for OutsideForecast is linearly extrapolated from the current slot, because mainnet Alonzo contains transactions whose TTL is past the forecast horizon | SPEC_ONLY |
| `HIS-03` | CONSENSUS-CRITICAL | Coin decoding lost its pre-Conway leniency — Shelley–Babbage Coin fields used decodeInteger, current source uses decodeWord64 at every version | SPEC_ONLY |
| `HIS-04` | CONSENSUS-CRITICAL | IPv4/IPv6 relay addresses no longer tolerate trailing bytes — the pre-Conway leniency was deleted outright | SPEC_ONLY |
| `HIS-06` | CONSENSUS-CRITICAL | The Praos operational-certificate tiebreaker now requires equal slots; for the whole pre-2024 chain it required only an equal issuer | SPEC_ONLY |
| `HIS-10` | CONSENSUS-CRITICAL | Conway DRep un-registration refunds are now taken from the certificate instead of the ledger state — and value conservation runs even for phase-2-invalid transactions | SPEC_ONLY |
| `HIS-16` | CONSENSUS-CRITICAL | The Plutus validity-interval upper bound is closed for PV5–PV8 and half-open from PV9 — the switch became an era-dispatched pair of near-identical functions | SPEC_ONLY |
| `HIS-17` | CONSENSUS-CRITICAL | Alonzo's Plutus context silently drops Byron-address inputs and outputs; Babbage+ raises a translation error — the switch became an era instance | SPEC_ONLY |
| `HIS-20` | CONSENSUS-CRITICAL | DRep un-registration did not clear its delegators' forward delegation for the first weeks of mainnet Conway | SPEC_ONLY |
| `HIS-22` | CONSENSUS-CRITICAL | POOLREAP now clears delegations through a derived index rather than scanning the account map | SPEC_ONLY |
| `HIS-26` | CONSENSUS-CRITICAL | Adding PlutusV4 to the Language enum retroactively re-interprets cost-model key 3 in every Conway PV9/PV10 block | SPEC_ONLY |
| `HIS-28` | CONSENSUS-CRITICAL | Babbage's pointer-address decoder was changed from hard-failing to normalising, and the Ptr a Plutus script sees is now clamped to 32/16/16 bits | SPEC_ONLY |
| `HIS-32` | CONSENSUS-CRITICAL | Deregistration refunds changed from count × the current keyDeposit to the deposit actually recorded at registration — safe only because mainnet never changed keyDeposit | SPEC_ONLY |
| `HIS-36` | CONSENSUS-CRITICAL | Babbage and Conway build the Plutus script context with the un-extended EpochInfo while OutsideForecast still uses the extended one — the reference contradicts itself | SPEC_ONLY |
| `HSK-01` | CONSENSUS-CRITICAL | Every hash ordering is UNSIGNED bytewise, because Hash packs big-endian Word64s — Java's byte is signed | SPEC_ONLY |
| `HSK-02` | CONSENSUS-CRITICAL | Ord on UnitInterval and friends is hand-written *because* base's Ord (Ratio Word64) overflows — comparison must promote to Integer | SPEC_ONLY |
| `HSK-07` | CONSENSUS-CRITICAL | Data.Map.union is LEFT-biased, and three rules depend on it to mean "the new value replaces the old" | SPEC_ONLY |
| `HSK-11` | CONSENSUS-CRITICAL | TxInfoResult builds every Plutus language's script context eagerly-looking but lazily — forcing them all rejects valid Conway governance transactions | SPEC_ONLY |
| `HSK-13` | CONSENSUS-CRITICAL | getWitsVKeyNeeded — Conway pattern-matches the CertState away; the state-derived PPU genesis-delegate term is dropped (vacuously) and voterWitnesses is added | SPEC_ONLY |
| `HSK-14` | CONSENSUS-CRITICAL | EraRule aliasing means Mary executes Allegra's UTXO body with Mary's Val instance — the same source lines, different arithmetic | SPEC_ONLY |
| `HSK-15` | CONSENSUS-CRITICAL | ExUnits fields are Natural — unbounded — so the per-transaction and per-block totals cannot overflow; a Java long wraps | SPEC_ONLY |
| `HSK-24` | CONSENSUS-CRITICAL | the redeemer index is Word32 widened to a 64-bit Int — Java's signed int turns the range check inside out | SPEC_ONLY |
| `HSK-25` | CONSENSUS-CRITICAL | RequireMOf's threshold is a 64-bit Int, and narrowing it to a Java int can turn an unsatisfiable script into an unconditionally true one | SPEC_ONLY |
| `HSK-26` | CONSENSUS-CRITICAL | Foldable (StrictMaybe) makes forM_ over SNothing a silent no-op — two production rules skip a check outright when the optional field is absent | SPEC_ONLY |
| `HSK-29` | CONSENSUS-CRITICAL | MonadFail Maybe pattern-match failure is an idiom in the rules, not a one-off — a failable pattern inside a Maybe do-block means "raise nothing" | SPEC_ONLY |
| `MEM-28` | CONSENSUS-CRITICAL | KES period arithmetic is floor(slot / slotsPerKESPeriod); the valid-key check is a half-open interval [start, end) | [GROUND_TRUTH_PENDING](vectors/mempool/MEM-28.json) |
| `MEM-41` | CONSENSUS-CRITICAL | Per-block reference-script accounting changes at protocol major 11 — block-start UTxO below, threaded UTxO at and above | SPEC_ONLY |
| `NET-21` | CONSENSUS-CRITICAL | Point is [] for origin and [slot, hash] for a block; Tip is [point, blockNo] and origin's blockNo is forced to 0 | SPEC_ONLY |
| `NET-22` | CONSENSUS-CRITICAL | ChainSync headers on the wire are [eraIndex, CBOR-in-CBOR(header)] — and the era index is not the block era tag | [VERIFIED](vectors/network/NET-22.json) |
| `NET-23` | CONSENSUS-CRITICAL | CBOR-in-CBOR is exactly tag 24 + a definite byte string, and the decoder enforces tag 24 | SPEC_ONLY |
| `NET-50` | CONSENSUS-CRITICAL | The Byron NtN header carries an extra [[0\|1, size], #6.24(…)] nested-context envelope that no other era has | SPEC_ONLY |
| `NET-51` | CONSENSUS-CRITICAL | TxSubmission2 payloads carry the HFC era envelope — txid is [eraIdx, hash] and tx is [eraIdx, #6.24(bytes)], with Byron special-cased | SPEC_ONLY |
| `NET-58` | CONSENSUS-CRITICAL | The mux direction-bit haddock is inverted — the spec and the code agree with each other, not with the comment | SPEC_ONLY |
| `PRA-01` | CONSENSUS-CRITICAL | The leader check is a fixed-point Taylor comparison, not 1 - (1-f)^sigma | [VERIFIED](vectors/praos/PRA-01.json) |
| `PRA-02` | CONSENSUS-CRITICAL | activeSlotLog is floor(10^34 * ln'(1-f)) where ln' is the ledger's own continued fraction | [VERIFIED](vectors/praos/PRA-02.json) |
| `PRA-03` | CONSENSUS-CRITICAL | Every FixedPoint operation rounds toward negative infinity, not toward zero | [VERIFIED](vectors/praos/PRA-03.json) |
| `PRA-07` | CONSENSUS-CRITICAL | certNatMax is 2^512 in TPraos but 2^256 in Praos | [VERIFIED](vectors/praos/PRA-07.json) |
| `PRA-08` | CONSENSUS-CRITICAL | TPraos evaluates the VRF twice with two different seeds; Praos evaluates it once | [GROUND_TRUTH_PENDING](vectors/praos/PRA-08.json) |
| `PRA-09` | CONSENSUS-CRITICAL | mkSeed / mkInputVRF byte preimage — and NeutralNonce contributes nothing | [VERIFIED](vectors/praos/PRA-09.json) |
| `PRA-10` | CONSENSUS-CRITICAL | Praos domain separation is a single ASCII byte prefix, "L" (0x4C) / "N" (0x4E) | [VERIFIED](vectors/praos/PRA-10.json) |
| `PRA-11` | CONSENSUS-CRITICAL | TPraos nonce contribution is blake2b256(rawVRFOutput) with no tag | [VERIFIED](vectors/praos/PRA-11.json) |
| `PRA-12` | CONSENSUS-CRITICAL | ⭒ is blake2b256(a \|\| b) with NeutralNonce as a two-sided identity; the operator is left-associative | [VERIFIED](vectors/praos/PRA-12.json) |
| `PRA-13` | CONSENSUS-CRITICAL | seedEta / seedL constants (and their derivation mkNonceFromNumber) | [VERIFIED](vectors/praos/PRA-13.json) |
| `PRA-14` | CONSENSUS-CRITICAL | The candidate-nonce freeze window is 3k/f up to and including Babbage and 4k/f from Conway — three different fields share the name "(randomness) stabilisation window" | [GROUND_TRUTH_PENDING](vectors/praos/PRA-14.json) |
| `PRA-15` | CONSENSUS-CRITICAL | Candidate-nonce freeze predicate is slot + W < firstSlotNextEpoch (strict <) | [GROUND_TRUTH_PENDING](vectors/praos/PRA-15.json) |
| `PRA-16` | CONSENSUS-CRITICAL | The epoch nonce mixes in a "previous epoch block hash" nonce that lags a full epoch | [GROUND_TRUTH_PENDING](vectors/praos/PRA-16.json) |
| `PRA-17` | CONSENSUS-CRITICAL | labNonce is the nonce of the prev-hash field of the last applied header, not the header's own hash | [GROUND_TRUTH_PENDING](vectors/praos/PRA-17.json) |
| `PRA-19` | CONSENSUS-CRITICAL | extraEntropy is folded into the epoch nonce in TPraos but is gone in Praos | [VERIFIED](vectors/praos/PRA-19.json) |
| `PRA-20` | CONSENSUS-CRITICAL | OCertSignable is a raw 48-byte concatenation — no CBOR, no length prefixes | [VERIFIED](vectors/praos/PRA-20.json) |
| `PRA-21` | CONSENSUS-CRITICAL | The "counter may only increase by one" rule exists in Praos only; TPraos enforces only m <= n | [GROUND_TRUTH_PENDING](vectors/praos/PRA-21.json) |
| `PRA-23` | CONSENSUS-CRITICAL | Opcert KES window is c0 <= kp and kp < c0 + MaxKESEvolutions (strict), evolution t = kp - c0 | [GROUND_TRUTH_PENDING](vectors/praos/PRA-23.json) |
| `PRA-25` | CONSENSUS-CRITICAL | SumKES binary-tree layout, sizes and verification recursion | [VERIFIED](vectors/praos/PRA-25.json) |
| `PRA-26` | CONSENSUS-CRITICAL | A SumKES verification key is blake2b256(vk_0 \|\| vk_1); hashVerKeyKES hashes it again | [VERIFIED](vectors/praos/PRA-26.json) |
| `PRA-27` | CONSENSUS-CRITICAL | The KES-signed bytes are the header body's CBOR at the protocol major version declared inside that same header | [VERIFIED](vectors/praos/PRA-27.json) |
| `PRA-28` | CONSENSUS-CRITICAL | TPraos header body is a flat 15-element array; Praos header body is a 10-element array with nested opcert/protver | [VERIFIED](vectors/praos/PRA-28.json) |
| `PRA-29` | CONSENSUS-CRITICAL | The header hash is blake2b256 of the original received header CBOR, not of the body and not of a re-encoding | [VERIFIED](vectors/praos/PRA-29.json) |
| `PRA-30` | CONSENSUS-CRITICAL | hashHeaderToNonce is a pure type cast, not a hash | [GROUND_TRUTH_PENDING](vectors/praos/PRA-30.json) |
| `PRA-31` | CONSENSUS-CRITICAL | The "obsolete node" check reads the header's protocol version in TPraos but the ledger view's in Praos | [GROUND_TRUTH_PENDING](vectors/praos/PRA-31.json) |
| `PRA-34` | CONSENSUS-CRITICAL | The block body hash is a hash of three (or four) concatenated hashes, not of the body | [VERIFIED](vectors/praos/PRA-34.json) |
| `PRA-36` | CONSENSUS-CRITICAL | isOverlaySlot is ceiling(s*d) < ceiling((s+1)*d) over exact rationals | [VERIFIED](vectors/praos/PRA-36.json) |
| `PRA-37` | CONSENSUS-CRITICAL | classifyOverlaySlot — ascInv = floor(1/f), index by Set element order | [VERIFIED](vectors/praos/PRA-37.json) |
| `PRA-42` | CONSENSUS-CRITICAL | The initial nonce is blake2b256 of the Shelley genesis file bytes, not of its parsed content | [VERIFIED](vectors/praos/PRA-42.json) |
| `PRA-44` | CONSENSUS-CRITICAL | sigma is an exact Rational from the pool distribution, floored to 34 digits by fromRational | [VERIFIED](vectors/praos/PRA-44.json) |
| `PRA-46` | CONSENSUS-CRITICAL | VRF verification re-derives the output and compares it — the header's output field is authenticated | [GROUND_TRUTH_PENDING](vectors/praos/PRA-46.json) |
| `PRA-47` | CONSENSUS-CRITICAL | The chain-selection VRF tiebreaker uses different values in TPraos and Praos | [GROUND_TRUTH_PENDING](vectors/praos/PRA-47.json) |
| `PRA-48` | CONSENSUS-CRITICAL | There are three "stabilisation window" constants and each has exactly one relevant reader — wiring one to the wrong consumer moves a deadline by 43 200 slots | [GROUND_TRUTH_PENDING](vectors/praos/PRA-48.json) |
| `RUL-01` | CONSENSUS-CRITICAL | Shelley/Allegra/Mary/Alonzo/Babbage withdrawals must drain the account exactly, and the comparison is == against the pre-CERTS balance | SPEC_ONLY |
| `RUL-02` | CONSENSUS-CRITICAL | Conway ConwayTreasuryValueMismatch is exact equality against the chain-account treasury, and is skipped entirely for a phase-2-invalid transaction | SPEC_ONLY |
| `RUL-03` | CONSENSUS-CRITICAL | ConwayTxRefScriptsSizeTooBig compares <= against a hardcoded 204 800, and the size double-counts a script shared by two UTxO entries | SPEC_ONLY |
| `RUL-04` | CONSENSUS-CRITICAL | ConwayWdrlNotDelegatedToDRep fires only at pv ≥ 10, is keyed on key-hash accounts only, and reads the pre-CERTS account state | SPEC_ONLY |
| `RUL-05` | CONSENSUS-CRITICAL | At pv 11 the withdrawal check, the drain and the DRep-expiry bumps move from CERTS to LEDGER — the failure constructor changes, and so does the order relative to the certificates | SPEC_ONLY |
| `RUL-06` | CONSENSUS-CRITICAL | Shelley ttl is ttl >= slot — inclusive, and the source comment says the opposite | SPEC_ONLY |
| `RUL-07` | CONSENSUS-CRITICAL | Allegra-and-later ValidityInterval — lower bound inclusive, upper bound exclusive, SNothing on either side is ±∞ | SPEC_ONLY |
| `RUL-10` | CONSENSUS-CRITICAL | InputSetEmptyUTxO tests the spending input set only, /= Set.empty, and is never relaxed | SPEC_ONLY |
| `RUL-106` | CONSENSUS-CRITICAL | computeDRepExpiry in GOVCERT sets the stored DRep expiry, and its Word64 subtraction is the RUL-51 primitive | SPEC_ONLY |
| `RUL-107` | CONSENSUS-CRITICAL | Stake-key deposits are counted per certificate with no deduplication, the exact opposite of the pool rule | SPEC_ONLY |
| `RUL-109` | CONSENSUS-CRITICAL | The RATIFY committee electorate is the running EnactState, not the epoch's committee | SPEC_ONLY |
| `RUL-11` | CONSENSUS-CRITICAL | BadInputsUTxO is a set difference against the UTxO, and a transaction cannot spend an output it creates | SPEC_ONLY |
| `RUL-110` | CONSENSUS-CRITICAL | pv in the SPO ratio is ensProtVerL from the running EnactState, so a hard fork flips the non-voter default mid-recursion | SPEC_ONLY |
| `RUL-12` | CONSENSUS-CRITICAL | FeeTooSmallUTxO is minFee <= txFee — equality is accepted, and it is the only comparison in the fee block | SPEC_ONLY |
| `RUL-13` | CONSENSUS-CRITICAL | The size that feeds both minFee and maxTxSize is body + wits + auxData + 1, which is the wire size minus one byte from Alonzo on | SPEC_ONLY |
| `RUL-14` | CONSENSUS-CRITICAL | The size term of minFee multiplies a Word32 by a Coin, and both era formulas add the flat term after the multiplication with no rounding | SPEC_ONLY |
| `RUL-15` | CONSENSUS-CRITICAL | txscriptfee rounds with ceiling on the combined mem+steps cost, never on each term separately | SPEC_ONLY |
| `RUL-16` | CONSENSUS-CRITICAL | Conway's reference-script fee is a per-tier floor with a hardcoded 25 600-byte stride and a 1.2× multiplier — the price jumps at exactly 25 601 bytes | SPEC_ONLY |
| `RUL-17` | CONSENSUS-CRITICAL | MaxTxSizeUTxO is txSize <= maxTxSize with both sides Word32, and the compared size is the one from RUL-13 | SPEC_ONLY |
| `RUL-18` | CONSENSUS-CRITICAL | ValueNotConservedUTxO is equality of two Values, and the mint is split — positive quantities join consumed, negative quantities join produced as their absolute value | SPEC_ONLY |
| `RUL-19` | CONSENSUS-CRITICAL | A stake credential registered and deregistered in the same transaction refunds ppKeyDeposit, not the stored deposit — and the fold is order-sensitive | SPEC_ONLY |
| `RUL-20` | CONSENSUS-CRITICAL | The pool deposit is charged once per distinct pool id per transaction, and not at all for a pool already in psStakePools | SPEC_ONLY |
| `RUL-21` | CONSENSUS-CRITICAL | Conway's deposit total adds numProposals × ppGovActionDeposit and numRegDRep × ppDRepDeposit; the proposal container is an OSet, so the count is of distinct proposals and a duplicate proposal is a decoder rejection, not a double charge | SPEC_ONLY |
| `RUL-22` | CONSENSUS-CRITICAL | Shelley OutputTooSmallUTxO is a strict < on the ada component only, against a flat ppMinUTxOValue | SPEC_ONLY |
| `RUL-23` | CONSENSUS-CRITICAL | Mary uses Val.pointwise (<), which for any output holding a positive token is always false — the min-ada check silently does not apply to multi-asset outputs in the current source | SPEC_ONLY |
| `RUL-24` | CONSENSUS-CRITICAL | Alonzo OutputTooSmallUTxO is not (Val.pointwise (>=) v (inject minCoin)), which is coin(v) < minCoin for any decodable value — and minCoin = utxoEntrySize × coinsPerUTxOWord | SPEC_ONLY |
| `RUL-25` | CONSENSUS-CRITICAL | Babbage/Conway/Dijkstra min-UTxO is (160 + sizedSize txOut) × coinsPerUTxOByte, where sizedSize is the byte span of the output as it arrived on the wire | SPEC_ONLY |
| `RUL-26` | CONSENSUS-CRITICAL | OutputTooBigUTxO is serialisedValueSize > maxValSize — strictly greater rejects; Allegra/Mary use a hardcoded 4 000 and Alonzo+ the protocol parameter | SPEC_ONLY |
| `RUL-27` | CONSENSUS-CRITICAL | OutputBootAddrAttrsTooBig measures the derivation-path plus unknown attribute bytes and rejects at > 64 | SPEC_ONLY |
| `RUL-28` | CONSENSUS-CRITICAL | The three network-id checks are separate predicates with different constructors, and an absent txNetworkId is always accepted | SPEC_ONLY |
| `RUL-29` | CONSENSUS-CRITICAL | The whole collateral block is gated on a non-empty redeemer map, and in Dijkstra on the redeemers of the *batch* | SPEC_ONLY |
| `RUL-30` | CONSENSUS-CRITICAL | InsufficientCollateral is a cross-multiplication balance × 100 >= fee × collateralPercentage, and the number in the failure is a *ceiling division* that agrees with it | SPEC_ONLY |
| `RUL-31` | CONSENSUS-CRITICAL | From Babbage the collateral balance is net of the collateral return, and the same net figure is both the sufficiency input and the fee taken on a phase-2 failure | SPEC_ONLY |
| `RUL-32` | CONSENSUS-CRITICAL | IncorrectTotalCollateralField is exact equality between the net balance and the declared totalCollateral; an absent field skips the check | SPEC_ONLY |
| `RUL-33` | CONSENSUS-CRITICAL | TooManyCollateralInputs is <= on a Word16 count of a Set TxIn, so duplicate collateral inputs cannot inflate it, and the check runs even with zero redeemers | SPEC_ONLY |
| `RUL-34` | CONSENSUS-CRITICAL | NoCollateralInputs tests the UTxO-restricted collateral map, so a collateral input that is not in the UTxO produces *three* failures | SPEC_ONLY |
| `RUL-35` | CONSENSUS-CRITICAL | CollateralContainsNonADA accepts non-ada collateral from Babbage iff the return output absorbs every token exactly, and the reported value is chosen three different ways | SPEC_ONLY |
| `RUL-36` | CONSENSUS-CRITICAL | Dijkstra adds PtrPresentInCollateralReturn — a *static* check on the collateral return address's staking reference | SPEC_ONLY |
| `RUL-37` | CONSENSUS-CRITICAL | ExUnitsTooBigUTxO is componentwise <=, not a comparison of a scalar cost | SPEC_ONLY |
| `RUL-38` | CONSENSUS-CRITICAL | BabbageNonDisjointRefInputs is a phase-1 UTXO predicate only at protocol majors 9 and 10; from pv 11 the same disjointness requirement moves into PlutusV3-and-later script-context translation | SPEC_ONLY |
| `RUL-40` | CONSENSUS-CRITICAL | MIRInsufficientGenesisSigsUTXOW requires \|genSig\| >= quorum and only when at least one MIR certificate is present | SPEC_ONLY |
| `RUL-44` | CONSENSUS-CRITICAL | MIRCertificateTooLateinEpochDELEG is slot < firstSlotOfNextEpoch - stabilityWindow — strictly less, so the boundary slot itself is rejected | SPEC_ONLY |
| `RUL-45` | CONSENSUS-CRITICAL | InsufficientForInstantaneousRewardsDELEG is <= against a pot that includes the pending delta from earlier MIR certificates in the same transaction | SPEC_ONLY |
| `RUL-46` | CONSENSUS-CRITICAL | SendToOppositePotMIR has a two-sided bound: coin >= 0 and coin <= availableAfterMIR | SPEC_ONLY |
| `RUL-49` | CONSENSUS-CRITICAL | StakePoolRetirementWrongEpochPOOL is a genuinely two-sided bound: cEpoch < e && e <= limitEpoch | SPEC_ONLY |
| `RUL-50` | CONSENSUS-CRITICAL | PoolMedataHashTooBig is sizeofByteArray <= 32 and only at pv > (4,0) — a ProtVer comparison including the minor version | SPEC_ONLY |
| `RUL-52` | CONSENSUS-CRITICAL | Conway RegCert/RegDelegCert deposits are exact equality against ppKeyDeposit, and the field is optional — SNothing skips the check entirely | SPEC_ONLY |
| `RUL-53` | CONSENSUS-CRITICAL | Conway UnRegCert refunds are checked against the stored deposit, not ppKeyDeposit, and the check is suppressed for an unregistered credential | SPEC_ONLY |
| `RUL-54` | CONSENSUS-CRITICAL | DelegateeDRepNotRegisteredDELEG is suppressed at pv 9 exactly, and the two predefined DReps are never checked | SPEC_ONLY |
| `RUL-55` | CONSENSUS-CRITICAL | ConwayDRepIncorrectDeposit is exact equality against ppDRepDeposit, and ConwayDRepAlreadyRegistered is checked first so both can fire | SPEC_ONLY |
| `RUL-56` | CONSENSUS-CRITICAL | ConwayDRepIncorrectRefund compares against the stored drepDeposit, and is suppressed when the DRep is not registered | SPEC_ONLY |
| `RUL-57` | CONSENSUS-CRITICAL | Committee hot-key authorisation accepts a cold credential that is a current member or appears in any pending UpdateCommittee proposal; a resigned member is rejected first | SPEC_ONLY |
| `RUL-58` | CONSENSUS-CRITICAL | ProposalDepositIncorrect is exact equality against ppGovActionDeposit, and it is checked per proposal inside a left fold, so a later proposal sees the earlier ones' state | SPEC_ONLY |
| `RUL-62` | CONSENSUS-CRITICAL | ProposalCantFollow uses pvCanFollow, which accepts exactly two successors: (major+1, 0) and (major, minor+1) | SPEC_ONLY |
| `RUL-64` | CONSENSUS-CRITICAL | UnelectedCommitteeVoters is enforced only from pv 11, and is a separate predicate from DisallowedVoters | SPEC_ONLY |
| `RUL-65` | CONSENSUS-CRITICAL | checkBootstrapVotes at pv 9 allows DRep votes only on InfoAction, and all other voters only on "bootstrap" actions | SPEC_ONLY |
| `RUL-67` | CONSENSUS-CRITICAL | ProposalReturnAccountDoesNotExist and TreasuryWithdrawalReturnAccountsDoNotExist are both suppressed at pv 9 | SPEC_ONLY |
| `RUL-68` | CONSENSUS-CRITICAL | Every acceptance test is ratio >= threshold with a zero-threshold short circuit, and SNothing means "never ratifiable" | SPEC_ONLY |
| `RUL-69` | CONSENSUS-CRITICAL | A committee member or DRep whose expiry epoch equals the current epoch is still counted; the exclusion test is strict > | SPEC_ONLY |
| `RUL-70` | CONSENSUS-CRITICAL | validCommitteeTerm is all (<= addEpochInterval currentEpoch ppCommitteeMaxTermLength) — inclusive, and re-checked at enactment time, not proposal time | SPEC_ONLY |
| `RUL-71` | CONSENSUS-CRITICAL | The expiry sweep is gasExpiresAfter < reCurrentEpoch and runs only on the not-ratified branch, after the recursive call | SPEC_ONLY |
| `RUL-72` | CONSENSUS-CRITICAL | withdrawalCanWithdraw is sum <= treasury — inclusive, and it is the only treasury bound in RATIFY | SPEC_ONLY |
| `RUL-73` | CONSENSUS-CRITICAL | The SPO ratio's denominator is totalActiveStake − abstainStake, taken from two different sources, and non-voting SPOs default differently per action type and per version | SPEC_ONLY |
| `RUL-74` | CONSENSUS-CRITICAL | The DRep denominator excludes both abstain kinds, and DRepAlwaysNoConfidence contributes yes on a NoConfidence action and no on every other | SPEC_ONLY |
| `RUL-75` | CONSENSUS-CRITICAL | legacyMode is set by the languages used, not by a protocol version — but only by the languages the top-level transaction needs, not by anything anywhere in the batch | SPEC_ONLY |
| `RUL-76` | CONSENSUS-CRITICAL | Dijkstra checks inputs against the UTxO twice — allInputs against the original UTxO and spending inputs against the current one | SPEC_ONLY |
| `RUL-77` | CONSENSUS-CRITICAL | Dijkstra value conservation is batch-wide, plus a second per-transaction check that runs only in legacy mode and uses the post-sub-transaction PState | SPEC_ONLY |
| `RUL-78` | CONSENSUS-CRITICAL | Dijkstra ENTITIES chooses between exact drain and <= balance on legacyMode, and the two paths report different constructors | SPEC_ONLY |
| `RUL-79` | CONSENSUS-CRITICAL | validateBatchWithdrawals caps the summed withdrawals per account across the whole batch at the *original* balance, with a strict > rejection | SPEC_ONLY |
| `RUL-80` | CONSENSUS-CRITICAL | AccountBalanceInterval is, within a bounded search of libs/ and eras/ outside test code, the only place in the ledger with an explicitly named inclusive lower bound and exclusive upper bound | SPEC_ONLY |
| `RUL-81` | CONSENSUS-CRITICAL | Dijkstra's reference-script size bound is batch-wide — the top-level transaction plus every sub-transaction, each measured non-distinctly | SPEC_ONLY |
| `RUL-82` | CONSENSUS-CRITICAL | SUBUTXO repeats a subset of the top-level checks per sub-transaction, and the omissions are as load-bearing as the inclusions | SPEC_ONLY |
| `RUL-84` | CONSENSUS-CRITICAL | A phase-2-invalid transaction skips certificates, withdrawals, GOV, the treasury check, the reference-script check and the donation — so a boundary violation in any of those is not reachable | SPEC_ONLY |
| `RUL-86` | CONSENSUS-CRITICAL | UTXOW is handed the pre-CERTS CertState, so refund and witness computations see accounts that CERTS has already removed | SPEC_ONLY |
| `RUL-87` | CONSENSUS-CRITICAL | The whole MEMPOOL rule sits above LEDGER and rejects an all-spent transaction before LEDGER ever runs | SPEC_ONLY |
| `RUL-89` | CONSENSUS-CRITICAL | PPUP's PPUpdateWrongEpoch uses 2 × stabilityWindow, and then an *exact* epoch equality | SPEC_ONLY |
| `RUL-90` | CONSENSUS-CRITICAL | PPUP's other two predicates are a subset test and a first-offender report, and an SNothing protocol version is legal | SPEC_ONLY |
| `RUL-91` | CONSENSUS-CRITICAL | votedFuturePParams silently discards a ratified update whose sizes are inconsistent — no predicate failure | SPEC_ONLY |
| `RUL-92` | CONSENSUS-CRITICAL | NEWPP's updatePpup is all-or-nothing — one illegal future proposal discards every future proposal, silently | SPEC_ONLY |
| `RUL-93` | CONSENSUS-CRITICAL | The epoch-boundary MIR rule is a second, different check from the certificate-time one of RUL-45 | SPEC_ONLY |
| `RUL-94` | CONSENSUS-CRITICAL | VRFKeyHashAlreadyRegistered is gated on pvMajor pv > natVersion @10, and \|\| binds tighter than ?! so a pool may keep its own VRF | SPEC_ONLY |
| `RUL-95` | CONSENSUS-CRITICAL | POOLREAP retires on v == e, not v <= e, so a stale retirement entry is never reaped and its deposit never returned | SPEC_ONLY |
| `RUL-96` | CONSENSUS-CRITICAL | Ten rules have PredicateFailure = Void, so every epoch-boundary defect is either silently absorbed or thrown as an exception — never reported | SPEC_ONLY |
| `RWD-01` | CONSENSUS-CRITICAL | Pre-protocol-version-3, a stake credential receives exactly ONE reward — the minimum under Ord Reward | SPEC_ONLY |
| `RWD-03` | CONSENSUS-CRITICAL | Zero-valued LEADER rewards are deliberately NOT filtered out — they exist to suppress member rewards pre-pv3 | SPEC_ONLY |
| `RWD-04` | CONSENSUS-CRITICAL | The current pv<=2 rule (Set minimum) differs from the code that actually ran during mainnet's Shelley era in TWO configurations | SPEC_ONLY |
| `RWD-05` | CONSENSUS-CRITICAL | From protocol version 7 the reward calculation stops pre-filtering unregistered stake credentials (Shelley Ledger Errata 17.2) | SPEC_ONLY |
| `RWD-06` | CONSENSUS-CRITICAL | Rewards for credentials that are unregistered *at the epoch boundary* go to the TREASURY, not the reserves | SPEC_ONLY |
| `RWD-07` | CONSENSUS-CRITICAL | The protocol version and protocol parameters that govern a reward update are prevPParams, i.e. those in force TWO epoch boundaries earlier | SPEC_ONLY |
| `RWD-08` | CONSENSUS-CRITICAL | maxPool' — exact a0/z0 saturation formula, evaluated in exact Rational and floored once | SPEC_ONLY |
| `RWD-09` | CONSENSUS-CRITICAL | sigma (circulation) and sigmaA/individualPoolStake (snapshot total active stake) use two different denominators; the latter two share a formula but come from different snapshots | SPEC_ONLY |
| `RWD-10` | CONSENSUS-CRITICAL | mkApparentPerformance — d >= 0.8 forces performance to 1; beta divides by max 1 blocksTotal | SPEC_ONLY |
| `RWD-11` | CONSENSUS-CRITICAL | poolR is NOT capped at maxP — apparent performance can exceed 1 | SPEC_ONLY |
| `RWD-12` | CONSENSUS-CRITICAL | The pledge test uses only owner stake that is DELEGATED TO THIS POOL, and failing it zeroes the whole pot | SPEC_ONLY |
| `RWD-13` | CONSENSUS-CRITICAL | Operator (leader) reward formula and its f <= cost short-circuit | SPEC_ONLY |
| `RWD-14` | CONSENSUS-CRITICAL | Member reward formula, its f <= cost short-circuit, and the owner exclusion | SPEC_ONLY |
| `RWD-16` | CONSENSUS-CRITICAL | Epoch pot arithmetic — eta, deltaR1, deltaT1, _R (exact integer/rational, all floors) | SPEC_ONLY |
| `RWD-17` | CONSENSUS-CRITICAL | The reward-update conservation identity deltaT + deltaR + totalRewards + deltaF == 0 | SPEC_ONLY |
| `RWD-19` | CONSENSUS-CRITICAL | The reward pot consumes the FEE SNAPSHOT frozen at the previous SNAP, not the live fee pot | SPEC_ONLY |
| `RWD-20` | CONSENSUS-CRITICAL | The three-snapshot pipeline — exactly which epoch each of mark/set/go is used in | SPEC_ONLY |
| `RWD-21` | CONSENSUS-CRITICAL | SNAP runs BEFORE POOLREAP, so a retired pool survives an extra epoch in the leader distribution and two more in the reward snapshot — Dijkstra moves SNAP last | SPEC_ONLY |
| `RWD-22` | CONSENSUS-CRITICAL | nesPd is memoized as ssStakeMarkPoolDistr and a pool with delegators but ZERO stake is still in the distribution | SPEC_ONLY |
| `RWD-23` | CONSENSUS-CRITICAL | The stake distribution is UTxO stake PLUS reward-account balances, restricted to registered AND delegated credentials | SPEC_ONLY |
| `RWD-24` | CONSENSUS-CRITICAL | Pointer-address stake is resolved and counted through Babbage; Conway drops both the pointer stake and the pointer map | SPEC_ONLY |
| `RWD-25` | CONSENSUS-CRITICAL | Byron/bootstrap addresses, enterprise addresses and StakeRefNull contribute nothing to the instant stake | SPEC_ONLY |
| `RWD-27` | CONSENSUS-CRITICAL | RUPD timing — the window is (firstSlot + rsw, firstSlot + 2*rsw], and "too early" RESETS the pulser to SNothing | SPEC_ONLY |
| `RWD-28` | CONSENSUS-CRITICAL | In the BABBAGE era only, the candidate-nonce freeze window is 3k/f — this does NOT move RUPD, which starts at 4k/f in every era | SPEC_ONLY |
| `RWD-30` | CONSENSUS-CRITICAL | NEWEPOCH is a complete no-op unless the signalled epoch is exactly succ nesEL | SPEC_ONLY |
| `RWD-31` | CONSENSUS-CRITICAL | Blocks minted in OVERLAY (OBFT) slots are NOT counted in blocksMade | SPEC_ONLY |
| `RWD-33` | CONSENSUS-CRITICAL | POOLREAP activates futureStakePoolParams BEFORE selecting the retiring set, and silently drops futures with no current pool | SPEC_ONLY |
| `RWD-34` | CONSENSUS-CRITICAL | Pool deposit refunds go to the account if it is registered, otherwise to the TREASURY; several pools sharing one account are summed | SPEC_ONLY |
| `RWD-36` | CONSENSUS-CRITICAL | Re-registering a pool CANCELS a pending retirement and overwrites any pending futureStakePoolParams | SPEC_ONLY |
| `RWD-37` | CONSENSUS-CRITICAL | Reaping a pool CLEARS the stake-pool delegation of every one of its delegators | SPEC_ONLY |
| `RWD-40` | CONSENSUS-CRITICAL | MIR to unregistered credentials is SILENTLY DROPPED at the epoch boundary, and the whole MIR is all-or-nothing | SPEC_ONLY |
| `RWD-41` | CONSENSUS-CRITICAL | MIR certificate accumulation semantics change at protocol version 5 (override -> add, negatives allowed, pot-to-pot transfers) | SPEC_ONLY |
| `RWD-45` | CONSENSUS-CRITICAL | non-integral exp'/ln'/(***) operate on a 34-decimal-digit fixed-point type with a hand-rolled continued fraction and Taylor series | [VERIFIED](vectors/rewards/RWD-45.json) |
| `RWD-47` | CONSENSUS-CRITICAL | In Conway, treasury withdrawals, gov-action deposit refunds and donations are applied AFTER SNAP, so SPO voting stake lags DRep voting stake by one epoch (issue #5014) | SPEC_ONLY |
| `RWD-48` | CONSENSUS-CRITICAL | Dijkstra adds a maxPledgeLeverage cap to maxPool' (CIP-50); it is SNothing in every earlier era | SPEC_ONLY |
| `RWD-51` | CONSENSUS-CRITICAL | The prevPParams lag means the reward update built in the FIRST epoch after a hard fork still uses the PRE-fork major version | SPEC_ONLY |
| `RWD-52` | CONSENSUS-CRITICAL | Dijkstra runs HARDFORK BEFORE SNAP, so a Dijkstra snapshot sees post-hard-fork state | SPEC_ONLY |
| `SCR-01` | CONSENSUS-CRITICAL | LangDepView for PlutusV1 double-encodes BOTH the tag and the cost model | [VERIFIED](vectors/scripts/SCR-01.json) |
| `SCR-02` | CONSENSUS-CRITICAL | PlutusV1 cost models use an indefinite-length CBOR array inside the language view | [VERIFIED](vectors/scripts/SCR-02.json) |
| `SCR-03` | CONSENSUS-CRITICAL | encodeLangViews sorts by tag length first, so PlutusV1 sorts *last* | [VERIFIED](vectors/scripts/SCR-03.json) |
| `SCR-04` | CONSENSUS-CRITICAL | the script-integrity preimage is a bare concatenation, and empty TxDats contributes zero bytes | [VERIFIED](vectors/scripts/SCR-04.json) |
| `SCR-05` | CONSENSUS-CRITICAL | the redeemers and datums fed into the hash are the as-received wire bytes (memoised), not a re-encoding | [VERIFIED](vectors/scripts/SCR-05.json) |
| `SCR-06` | CONSENSUS-CRITICAL | the script integrity hash is absent iff all three of redeemers, datums and languages are empty | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-06.json) |
| `SCR-08` | CONSENSUS-CRITICAL | a language with no cost model still produces a language view, encoded as CBOR null | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-08.json) |
| `SCR-09` | CONSENSUS-CRITICAL | cost model parameters are a positional list; the order comes from Plutus, and six PlutusV1 genesis names are legacy aliases | [VERIFIED](vectors/scripts/SCR-09.json) |
| `SCR-10` | CONSENSUS-CRITICAL | too few parameters — hard decode failure before PV9, silently accepted from PV9 (missing params default to maxBound) | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-10.json) |
| `SCR-11` | CONSENSUS-CRITICAL | extra parameters are stored verbatim, hashed, and ignored by the evaluator | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-11.json) |
| `SCR-12` | CONSENSUS-CRITICAL | cost models for unknown languages round-trip through costModelsUnknown, and an update erases the unknown entry for a language that becomes valid | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-12.json) |
| `SCR-14` | CONSENSUS-CRITICAL | ExUnits has no total order; all limit checks are pointwise | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-14.json) |
| `SCR-15` | CONSENSUS-CRITICAL | totExUnits sums the redeemer-declared budgets, not measured usage; block total includes phase-2-invalid transactions | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-15.json) |
| `SCR-16` | CONSENSUS-CRITICAL | ExUnits fields are Natural on the wire but bounded by maxBound :: Int64 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-16.json) |
| `SCR-17` | CONSENSUS-CRITICAL | txscriptfee rounds up on the sum, not per component | [VERIFIED](vectors/scripts/SCR-17.json) |
| `SCR-18` | CONSENSUS-CRITICAL | Alonzo PlutusV1 silently drops Byron inputs and Byron outputs from the context; every later era raises a translation error | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-18.json) |
| `SCR-19` | CONSENSUS-CRITICAL | PlutusV1/V2 in Babbage: reference inputs, inline datums and reference scripts are translation *failures*, with distinct error constructors | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-19.json) |
| `SCR-20` | CONSENSUS-CRITICAL | PlutusV1 in Conway drops the reference-script restriction but keeps the inline-datum one, and *validates* reference inputs it does not expose | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-20.json) |
| `SCR-21` | CONSENSUS-CRITICAL | PlutusV1/V2 in Conway reject Conway-only *body fields*, with one error each and a fixed check order | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-21.json) |
| `SCR-22` | CONSENSUS-CRITICAL | PlutusV3 in Conway: certificate deposits are omitted during the bootstrap phase (pvMajor == 9 exactly) | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-22.json) |
| `SCR-23` | CONSENSUS-CRITICAL | PlutusV3 in Conway rejects a reference input that is also a spending input — but only from PV11 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-23.json) |
| `SCR-24` | CONSENSUS-CRITICAL | txInfoMint carries an explicit zero-lovelace entry | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-24.json) |
| `SCR-25` | CONSENSUS-CRITICAL | validityInterval → POSIX range: the upper bound is inclusive when there is no lower bound, in Alonzo and Babbage only | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-25.json) |
| `SCR-26` | CONSENSUS-CRITICAL | slot → POSIX time is truncate(seconds * 1000) on an exact rational, via epochInfoSlotToUTCTime | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-26.json) |
| `SCR-27` | CONSENSUS-CRITICAL | required signers appear in the context in key-hash byte order, and are also witness-required | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-27.json) |
| `SCR-28` | CONSENSUS-CRITICAL | txInfoData and txInfoWdrl are ordered by ledger Ord, not by wire order — and the withdrawal order differs between PlutusV1/V2 and PlutusV3 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-28.json) |
| `SCR-29` | CONSENSUS-CRITICAL | PlutusV2/V3 txInfoRedeemers is built from all redeemers, and an unresolvable pointer fails the whole context | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-29.json) |
| `SCR-30` | CONSENSUS-CRITICAL | reference inputs are in the V2/V3 context but their *outputs* go through the V2 translator (Byron reference input ⇒ failure) | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-30.json) |
| `SCR-32` | CONSENSUS-CRITICAL | redeemer indices are indices into ledger-sorted collections, and the withdrawal order puts script credentials first — the opposite of the serialised address order | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-32.json) |
| `SCR-33` | CONSENSUS-CRITICAL | an out-of-range or unmatched redeemer pointer is ExtraRedeemers (phase 1), computed by *symmetric difference* | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-33.json) |
| `SCR-34` | CONSENSUS-CRITICAL | duplicate certificates get the index of their first occurrence — in Alonzo and Babbage only | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-34.json) |
| `SCR-36` | CONSENSUS-CRITICAL | a datum witness is required only for PlutusV1/V2 spending scripts; PlutusV3 needs none (CIP-69) and an inline datum satisfies the requirement | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-36.json) |
| `SCR-38` | CONSENSUS-CRITICAL | the datum handed to a spending script prefers the inline datum over a witness datum | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-38.json) |
| `SCR-39` | CONSENSUS-CRITICAL | reference scripts are resolved from spending ∪ reference inputs, keyed by recomputed hashScript | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-39.json) |
| `SCR-41` | CONSENSUS-CRITICAL | the reference-script size used for fees counts duplicates, and the block-level accounting changes at PV10→PV11 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-41.json) |
| `SCR-42` | CONSENSUS-CRITICAL | phase-2 failure keeps different state in Alonzo vs Babbage/Conway | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-42.json) |
| `SCR-43` | CONSENSUS-CRITICAL | the collateral return output's TxIx is the number of outputs, saturating at maxBound :: Word16 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-43.json) |
| `SCR-46` | CONSENSUS-CRITICAL | IsValid semantics — a tag that disagrees with evaluation is a phase-1 failure, and Alonzo silently skips evaluation on translation errors | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-46.json) |
| `SCR-48` | CONSENSUS-CRITICAL | Timelock time predicates are inclusive and are False when the transaction omits the corresponding bound | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-48.json) |
| `SCR-49` | CONSENSUS-CRITICAL | RequireMOf takes a signed Int; M <= 0 is vacuously true and M > n is false, with early exit | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-49.json) |
| `SCR-52` | CONSENSUS-CRITICAL | the language set is derived from the needed and provided Plutus scripts, which includes reference scripts | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-52.json) |
| `SCR-53` | CONSENSUS-CRITICAL | empty redeemer, datum and script sets cannot appear on the wire from decoder version 9 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-53.json) |
| `SCR-54` | CONSENSUS-CRITICAL | duplicate redeemer keys collapse, last one wins — and the hashed bytes keep both | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-54.json) |
| `SCR-55` | CONSENSUS-CRITICAL | TxDats set-tag and duplicate handling changes twice — at PV9 and again at PV12 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-55.json) |
| `SCR-56` | CONSENSUS-CRITICAL | the PV11 block-level reference-script accumulator adds outputs but never removes consumed inputs | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-56.json) |
| `SCR-57` | CONSENSUS-CRITICAL | two different EpochInfo objects govern slot → time, and only one of them is extended | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-57.json) |
| `SCR-58` | CONSENSUS-CRITICAL | the Redeemer record and the ExUnits pair both accept indefinite-length arrays | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-58.json) |
| `SCR-59` | CONSENSUS-CRITICAL | the Voting redeemer index follows Ord Voter — committee, then DRep, then stake pool | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-59.json) |
| `SCR-60` | CONSENSUS-CRITICAL | the Conway cost-model decoder still fails when Plutus rejects a known language's model | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-60.json) |
| `SCR-61` | CONSENSUS-CRITICAL | the block-level Plutus script cache is a deserialisation cache, never a source of provided scripts | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-61.json) |
| `SEL-01` | CONSENSUS-CRITICAL | The chain order is blockNo first, and only *then* the protocol tiebreaker | SPEC_ONLY |
| `SEL-02` | CONSENSUS-CRITICAL | "Strictly better" — equal-preference chains never cause a switch | SPEC_ONLY |
| `SEL-03` | CONSENSUS-CRITICAL | Ord SelectView is not the same relation as preferCandidate | SPEC_ONLY |
| `SEL-04` | CONSENSUS-CRITICAL | The opcert-issue-number tiebreaker is armed only when *both* the slot and the issuer are identical | SPEC_ONLY |
| `SEL-05` | CONSENSUS-CRITICAL | The VRF tiebreaker prefers the lower VRF output | SPEC_ONLY |
| `SEL-06` | CONSENSUS-CRITICAL | RestrictedVRFTiebreaker 5 — the exact bound, and that it is symmetric and inclusive | [GROUND_TRUTH_PENDING](vectors/chainsel/SEL-06.json) |
| `SEL-07` | CONSENSUS-CRITICAL | The restricted tiebreaker makes the chain order non-transitive — deliberately | SPEC_ONLY |
| `SEL-08` | CONSENSUS-CRITICAL | There is no self-issued tiebreaker any more — but there used to be | SPEC_ONLY |
| `SEL-09` | CONSENSUS-CRITICAL | TPraos and Praos tiebreak on different VRF values | SPEC_ONLY |
| `SEL-10` | CONSENSUS-CRITICAL | Cross-era ties between Byron and any Shelley-based era are always EQ | SPEC_ONLY |
| `SEL-11` | CONSENSUS-CRITICAL | Cross-era Shelley ties use the newer era's ChainOrderConfig | SPEC_ONLY |
| `SEL-12` | CONSENSUS-CRITICAL | The FlipArgs path must preserve ours/cand orientation | SPEC_ONLY |
| `SEL-13` | CONSENSUS-CRITICAL | Byron's tiebreaker is "EBB beats non-EBB at equal block number" | SPEC_ONLY |
| `SEL-15` | CONSENSUS-CRITICAL | Empty-fragment cases in preferAnchoredCandidate are not "length 0 vs length n" | SPEC_ONLY |
| `SEL-16` | CONSENSUS-CRITICAL | k counts blocks, never slots, and the immutable tip is the anchor of a fragment of length ≤ k | SPEC_ONLY |
| `SEL-18` | CONSENSUS-CRITICAL | A candidate is discarded when the rollback is heavier than the new suffix — the check is >, not >= | SPEC_ONLY |
| `SEL-19` | CONSENSUS-CRITICAL | switchTo is allowed to roll back only within the current fragment; deeper is a hard error | SPEC_ONLY |
| `SEL-27` | CONSENSUS-CRITICAL | Era bounds — lower inclusive, upper exclusive — but the *query* guards treat the upper bound as inclusive for the four "pure" translations | SPEC_ONLY |
| `SEL-28` | CONSENSUS-CRITICAL | A Qry must be answered entirely within one era, and the first era that can answer it wins | SPEC_ONLY |
| `SEL-29` | CONSENSUS-CRITICAL | The complete list of PastHorizon conditions | SPEC_ONLY |
| `SEL-30` | CONSENSUS-CRITICAL | slotToEpoch / epochToSlot arithmetic "lines up all slots" across eras with different epoch sizes | SPEC_ONLY |
| `SEL-31` | CONSENSUS-CRITICAL | mkUpperBound and slotToEpochBound — the exact safe-zone arithmetic | SPEC_ONLY |
| `SEL-37` | CONSENSUS-CRITICAL | reconstructSummary — three transition states, and the "known transition, unknown next era" corner | SPEC_ONLY |
| `SEL-38` | CONSENSUS-CRITICAL | A hard fork transition only becomes *known* once the update is k blocks deep | SPEC_ONLY |
| `SEL-39` | CONSENSUS-CRITICAL | The forecast range is [tipSlot+1, tipSlot+1+stabilityWindow) — with the tip slot itself always answerable | SPEC_ONLY |
| `SEL-41` | CONSENSUS-CRITICAL | Cross-era forecast bound is min of two independent constraints — and drops the current era's when the tip is at the boundary | SPEC_ONLY |
| `SEL-42` | CONSENSUS-CRITICAL | Byron→Shelley forecasting throws away the Byron view and starts the window at the Shelley era's first slot | SPEC_ONLY |
| `SEL-50` | CONSENSUS-CRITICAL | Ticking to a slot at or past the next era's first slot performs the era transition — and can cross several eras at once | SPEC_ONLY |
| `SEL-51` | CONSENSUS-CRITICAL | tickChainDepState rotates the Praos nonces exactly once, no matter how many epochs are skipped | SPEC_ONLY |
| `SEL-58` | CONSENSUS-CRITICAL | When several candidates are preferable, the ChainDB validates them in Ord order — not preferCandidate order | SPEC_ONLY |
| `SEL-62` | CONSENSUS-CRITICAL | Crossing Alonzo→Babbage translates the ChainDepState, and the two nonce fields do not map one-to-one | SPEC_ONLY |
| `STO-35` | CONSENSUS-CRITICAL | The k-based immutable-tip / volatile-suffix rule is block-*count*-based (AF.anchorNewest k) when Peras is inactive, but weight-based when Peras boosts are present | SPEC_ONLY |
| `STO-36` | CONSENSUS-CRITICAL | ChainDB does not itself enforce any "block from the future" clock-skew tolerance — it's a caller precondition, with a known startup gap | SPEC_ONLY |
| `UTX-07` | CONSENSUS-CRITICAL | Shelley ttl is inclusive — ttl == currentSlot is valid (and the source comment is misleading) | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-07.json) |
| `UTX-08` | CONSENSUS-CRITICAL | Allegra+ ValidityInterval — inclusive lower bound, exclusive upper bound; SNothing is ±∞ | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-08.json) |
| `UTX-10` | CONSENSUS-CRITICAL | ValueNotConservedUTxO — the exact consumed/produced split, including the mint-sign convention | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-10.json) |
| `UTX-11` | CONSENSUS-CRITICAL | Key-deregistration refunds use the stored deposit, not the current keyDeposit pparam | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-11.json) |
| `UTX-12` | CONSENSUS-CRITICAL | Pool deposits — none for a re-registration, and none for a duplicate within one tx | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-12.json) |
| `UTX-15` | CONSENSUS-CRITICAL | MaxTxSizeUTxO compares against a size that omits the IsValid flag (Alonzo+) | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-15.json) |
| `UTX-16` | CONSENSUS-CRITICAL | Min-fee formulas differ per era; Conway adds a tiered, exponentially growing reference-script fee | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-16.json) |
| `UTX-19` | CONSENSUS-CRITICAL | InsufficientCollateral uses balance × 100 >= fee × collateralPercentage (no division) | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-19.json) |
| `UTX-22` | CONSENSUS-CRITICAL | BabbageNonDisjointRefInputs is enforced only at protocol versions 9 and 10 | [VERIFIED](vectors/utxo/UTX-22.json) |
| `UTX-26` | CONSENSUS-CRITICAL | On IsValid False in Alonzo, the fee taken is the entire ada content of the collateral inputs | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-26.json) |
| `UTX-27` | CONSENSUS-CRITICAL | On IsValid False in Babbage+, the collateral return becomes a new UTxO entry at index \|outputs\| | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-27.json) |
| `UTX-28` | CONSENSUS-CRITICAL | IsValid False skips the certificate rule and the withdrawal check in every era from Alonzo on; Conway additionally skips GOV, the treasury-value check, the ref-script-size check and the donation | SPEC_ONLY |
| `UTX-33` | CONSENSUS-CRITICAL | A bootstrap witness's key hash is blake2b-224(SHA3-256(prefix ‖ vkey ‖ chainCode ‖ raw attribute bytes)) | SPEC_ONLY |
| `UTX-39` | CONSENSUS-CRITICAL | Redeemer indices for duplicate certificates use the index of the *first* occurrence | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-39.json) |
| `UTX-41` | CONSENSUS-CRITICAL | A withdrawal must be exactly the full account balance; 0 from a zero-balance registered account is valid | [VERIFIED](vectors/utxo/UTX-41.json) |
| `UTX-42` | CONSENSUS-CRITICAL | Withdrawals are validated and drained before the certificates, against the pre-CERTS account state | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-42.json) |
| `UTX-43` | CONSENSUS-CRITICAL | Conway ≥ pv 10 additionally requires every key-hash withdrawal account to be delegated to *some* DRep | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-43.json) |
| `UTX-44` | CONSENSUS-CRITICAL | Certificates are applied in list order via a right-fold, and each one sees the state after all earlier ones | SPEC_ONLY |
| `UTX-45` | CONSENSUS-CRITICAL | Conway DELEG — the *deposit* is checked against ppKeyDeposit but the *refund* against the stored deposit, and both checks have version-gated constructors | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-45.json) |
| `UTX-46` | CONSENSUS-CRITICAL | The Conway DRep-delegation bug is deliberately preserved below pv 10 | [VERIFIED](vectors/utxo/UTX-46.json) |
| `UTX-48` | CONSENSUS-CRITICAL | Pointer addresses stop contributing stake in Conway, but remain spendable | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-48.json) |
| `UTX-50` | CONSENSUS-CRITICAL | Byron outputs and Byron inputs are silently dropped from the PlutusV1 script context in Alonzo | SPEC_ONLY |
| `UTX-51` | CONSENSUS-CRITICAL | Conway pv 9 omits the deposit from RegDepositTxCert/UnRegDepositTxCert in the script context | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-51.json) |
| `UTX-52` | CONSENSUS-CRITICAL | Dijkstra introduces sub-transactions; LEDGER runs SUBLEDGERS first, then ENTITIES, GOV, UTXOW | SPEC_ONLY |
| `UTX-53` | CONSENSUS-CRITICAL | Dijkstra checks inputs against the UTxO twice — original and current | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-53.json) |
| `UTX-54` | CONSENSUS-CRITICAL | Dijkstra value conservation is batch-wide, plus a second "legacy mode" top-level check | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-54.json) |
| `UTX-55` | CONSENSUS-CRITICAL | Dijkstra relaxes withdrawals from "drain exactly" to "≤ balance" (except in legacy mode), and adds a batch-wide cap | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-55.json) |
| `UTX-56` | CONSENSUS-CRITICAL | Dijkstra certificate refunds come from the certificate, not the ledger state | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-56.json) |
| `UTX-60` | CONSENSUS-CRITICAL | LEDGERS/LEDGER order — UTXOW receives the certificate state from before the certificates were applied | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-60.json) |
| `UTX-64` | CONSENSUS-CRITICAL | Conway pv 11 moves the DRep expiry updates out of CERTS along with the withdrawals | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-64.json) |
| `UTX-66` | CONSENSUS-CRITICAL | A phase-2-invalid transaction also skips the withdrawal check, from Alonzo on | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-66.json) |
| `UTX-68` | CONSENSUS-CRITICAL | Dijkstra SUBUTXO repeats the empty-input and both bad-input checks per sub-transaction | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-68.json) |
| `UTX-72` | CONSENSUS-CRITICAL | OutsideValidityIntervalUTxO has no *boundary* test — and the upper bound is exclusive | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-72.json) |
| `UTX-74` | CONSENSUS-CRITICAL | MaxTxSizeUTxO has no test — and the size it compares is not the wire size | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-74.json) |
| `UTX-79` | CONSENSUS-CRITICAL | OutputTooBigUTxO is covered only by the legacy Mary example — and its shape changed twice | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-79.json) |
| `UTX-83` | CONSENSUS-CRITICAL | ValueNotConservedUTxO with a Conway treasuryDonation is covered only in Dijkstra | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-83.json) |
| `UTX-84` | CONSENSUS-CRITICAL | Dijkstra RefundIncorrectDELEG across sub-transactions is pending (xit) | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-84.json) |
| `ADR-16` | VALIDITY | The CBOR encoding of NetworkMagic INSIDE an address attribute differs from standalone NetworkMagic encoding | [VERIFIED](vectors/address/ADR-16.json) |
| `ADR-21` | VALIDITY | AddrType/AddrSpendingData decode canonically and reject unknown tags; tag 1 ("script") is reserved-but-dead | [GROUND_TRUTH_PENDING](vectors/address/ADR-21.json) |
| `ADR-29` | VALIDITY | AnchorDataHash hashes arbitrary off-chain fetched content, not ledger CBOR — decode path also PV-gated | [GROUND_TRUTH_PENDING](vectors/address/ADR-29.json) |
| `ADV-L-02` | VALIDITY | a nested native script is copied once per level — quadratic memory at decode time | SPEC_ONLY |
| `ADV-L-05` | VALIDITY | every script witness and every reference script is fully deserialised, even in a transaction that is already doomed | SPEC_ONLY |
| `ADV-L-06` | VALIDITY | length-prefixed collections never pre-allocate — and the source says why | SPEC_ONLY |
| `ADV-L-07` | VALIDITY | indefinite-length text chunks are each decoded as UTF-8 independently, and malformed UTF-8 is a hard failure | SPEC_ONLY |
| `ADV-L-08` | VALIDITY | the only thing keeping a compact MaryValue's Word16 offsets from wrapping is a decode-time check, and the assert that looks like the guard is compiled out | SPEC_ONLY |
| `ADV-L-10` | VALIDITY | one UnRegDRep certificate walks that DRep's entire delegator set, and nothing bounds it | SPEC_ONLY |
| `ADV-L-12` | VALIDITY | CERTS and RATIFY recurse once per element, and do work *after* the recursive call | SPEC_ONLY |
| `ADV-L-13` | VALIDITY | compactCoinOrError is a live error, and the only thing preventing it is that Coin's CBOR decoder is decodeWord64 | SPEC_ONLY |
| `ADV-L-15` | VALIDITY | a proposal-bearing or UnRegDRep-bearing transaction forces a full rewrite of every DRep or every live proposal | SPEC_ONLY |
| `ADV-L-16` | VALIDITY | the Proposals forest carries five assert False recovery paths that silently corrupt in a release build | SPEC_ONLY |
| `ADV-L-21` | VALIDITY | the nonce-update rule wraps a Word64 slot addition, and it has no predicate failures at all | SPEC_ONLY |
| `ADV-L-24` | VALIDITY | STS predicates do not short-circuit, so a one-byte corruption of the block-body hash buys a full block of validation work | SPEC_ONLY |
| `ADV-L-29` | VALIDITY | attacker bytes drive Plutus mkEvaluationContext *inside the CBOR decoder*, before any authorisation, deposit or signature check | SPEC_ONLY |
| `ADV-L-30` | VALIDITY | every failing Plutus script materialises and base64-encodes the whole script context — once per script | SPEC_ONLY |
| `ADV-L-31` | VALIDITY | the certificate → Plutus-context translation has a fall-through error, inside the UTXOS rule, on attacker-supplied certificates | SPEC_ONLY |
| `ADV-L-32` | VALIDITY | epoch-boundary work driven by attacker-created stake credentials and pools, not only DReps — UNVERIFIED, not yet swept | SPEC_ONLY |
| `ADV-L-33` | VALIDITY | VotingProcedures is a nested map, uncapped in both dimensions, feeding GOV's vote processing — UNVERIFIED, not yet swept | SPEC_ONLY |
| `ADV-L-34` | VALIDITY | collateral arithmetic and the phase-2 collateral-consumption path are entirely unswept — UNVERIFIED, not yet swept | SPEC_ONLY |
| `ADV-L-35` | VALIDITY | the auxiliary_data_hash ↔ segment correspondence, and the absent-versus-present-but-empty cases, are unswept — UNVERIFIED, not yet swept | SPEC_ONLY |
| `ADV-L-36` | VALIDITY | Dijkstra's new peer-reachable structures have had no adversarial reading at all — UNVERIFIED, not yet swept | SPEC_ONLY |
| `ADV-N-03` | VALIDITY | Within one chainSelection call the *sort key* and the *admission filter* are different relations | SPEC_ONLY |
| `ADV-N-04` | VALIDITY | Equivocated blocks are stored, never punished, and there is no equivocation detection at all | SPEC_ONLY |
| `ADV-N-05` | VALIDITY | MsgFindIntersect has no bound on the number of points, and each miss can force a full ImmutableDB chunk-index load | SPEC_ONLY |
| `ADV-N-06` | VALIDITY | An FsError raised in any peer-driven thread is classified ShutdownNode — file-descriptor exhaustion is therefore a node-kill primitive | SPEC_ONLY |
| `ADV-N-07` | VALIDITY | The BlockFetch client never enforces the expected block size, and the byte accounting uses a header field the peer chooses | SPEC_ONLY |
| `ADV-N-08` | VALIDITY | BlockFetch byte and time limits are per *message*, so a batch can be drip-fed indefinitely while holding the only fetch slot | SPEC_ONLY |
| `ADV-N-09` | VALIDITY | MsgNoBlocks is explicitly not policed — a peer can announce a chain and never deliver it, forever | SPEC_ONLY |
| `ADV-N-10` | VALIDITY | The per-peer ChainSync candidate fragment is bounded by the *forecast horizon*, not by k | SPEC_ONLY |
| `ADV-N-11` | VALIDITY | MsgAwaitReply pauses the Limit on Patience and buys 601–911 s; for a IsTrustable peer it buys unbounded time | SPEC_ONLY |
| `ADV-N-12` | VALIDITY | A remote peer can make the node spend up to mempoolTimeoutHard of exclusive mempool-lock time per transaction, at zero cost to itself, and is never disconnected for it | SPEC_ONLY |
| `ADV-N-15` | VALIDITY | The mux SDU read timeout does not cover the first byte, and a batched write can hang for 3 000 s | SPEC_ONLY |
| `ADV-N-17` | VALIDITY | maximalCandidates has no size limit on the block-arrival path, although the startup path was explicitly limited for adversarial reasons | SPEC_ONLY |
| `ADV-N-18` | VALIDITY | No per-IP or per-subnet connection limiting; one source address can occupy all 512 inbound slots | SPEC_ONLY |
| `ADV-N-23` | VALIDITY | The TxSubmission2 outbound guard unackedNo - ackNo + reqNo > maxUnacked is Word16 arithmetic and overflows | SPEC_ONLY |
| `ADV-N-24` | VALIDITY | A rollback past the candidate anchor is a graceful MsgDone, not a disconnect — and zero-depth rollbacks are free and unlimited | SPEC_ONLY |
| `ADV-N-34` | VALIDITY | The LedgerDB table read runs inside the mempool state lock and outside the validation timeout | SPEC_ONLY |
| `ADV-N-35` | VALIDITY | Peras / ObjectDiffusion is excluded, and the exclusion silently narrows ADV-N-01/02/03 | SPEC_ONLY |
| `ADV-N-36` | VALIDITY | A second peer-adjacent path from FsError to ShutdownNode, via ChainDbFailure's LgrDbFailure | SPEC_ONLY |
| `BND-06` | VALIDITY | The set tag may be written in any of three head widths; any other tag value is fatal | SPEC_ONLY |
| `BND-07` | VALIDITY | An array or map length of 2^63 or more is a token failure, not an allocation | SPEC_ONLY |
| `BND-11` | VALIDITY | The BoundedRatio range check runs AFTER the fraction is reduced, so an out-of-Word64 denominator can still be accepted | SPEC_ONLY |
| `BND-13` | VALIDITY | TxIx and CertIx are Word16; 65535 decodes and 65536 fails at the token | SPEC_ONLY |
| `BND-14` | VALIDITY | The three enum-shaped scalars each use a different reader, and each rejects a different neighbour | SPEC_ONLY |
| `BND-16` | VALIDITY | Url and DnsName bound UTF-8 BYTES with <=, and invalid UTF-8 fails in the token decoder | SPEC_ONLY |
| `BND-17` | VALIDITY | decodeSparse accepts a COMPLETELY EMPTY map for any type whose required-field list is empty | SPEC_ONLY |
| `BND-18` | VALIDITY | In Conway the inputs and outputs fields have NO empty guard, while eight sibling fields do | SPEC_ONLY |
| `BND-19` | VALIDITY | Maybe/StrictMaybe accepts exactly arity 0 and 1, and the indefinite form at every version | SPEC_ONLY |
| `BND-23` | VALIDITY | AssetName accepts the EMPTY byte string and exactly 32 bytes; the check is on the decoded length | SPEC_ONLY |
| `BND-24` | VALIDITY | IPv4 and IPv6 are exact-length byte strings and reject BOTH short and long | SPEC_ONLY |
| `BND-28` | VALIDITY | ExUnits fields are Word64 tokens bounded to Int64, and gain indefinite framing at PV 12 | SPEC_ONLY |
| `BND-29` | VALIDITY | NonEmpty rejects the empty array; Set-shaped witness fields reject it only from PV 12 | SPEC_ONLY |
| `BND-34` | VALIDITY | Conway removed four PParamsUpdate keys, and they now fail as UNKNOWN rather than being ignored | SPEC_ONLY |
| `BND-35` | VALIDITY | A full PParams is a FLAT POSITIONAL ARRAY of exactly 31 (Conway) or 46 (Dijkstra) elements — not the sparse map its update sibling uses | SPEC_ONLY |
| `BND-37` | VALIDITY | A Plutus Data integer's magnitude is bounded at 2^512 only when the bignum payload is DEFINITE-length | SPEC_ONLY |
| `BND-40` | VALIDITY | A redeemer pointer's index is Word32, not Word64 | SPEC_ONLY |
| `BND-42` | VALIDITY | The four BoundedRatio flavours have four different lower bounds, and two of them reject zero | SPEC_ONLY |
| `BND-43` | VALIDITY | From PV 9 a cost-model language key is a Word8 and ids 4–255 are accepted and stored UNVALIDATED | SPEC_ONLY |
| `BND-44` | VALIDITY | Dijkstra's AccountBalanceInterval dispatches on the token type and rejects a pair of nulls | SPEC_ONLY |
| `BND-48` | VALIDITY | The POPULATED indefinite sparse map is a separate code path in both engines, and is accepted at every version | SPEC_ONLY |
| `BND-50` | VALIDITY | The tag-30 body accepts INDEFINITE framing and any arity, failing a wrong arity with SizeMismatch "Rational" in the OPPOSITE argument order from a record | SPEC_ONLY |
| `BND-51` | VALIDITY | A zero denominator is rejected BEFORE the range test, with its own message | SPEC_ONLY |
| `BND-53` | VALIDITY | Map decoders never call allowTag, so a tagged map is a failure at EVERY version — including PV 12 | SPEC_ONLY |
| `BND-56` | VALIDITY | UNVERIFIED — whether the PV-9+ redeemer MAP key is a spliced CBORGroup or a nested 2-element array | SPEC_ONLY |
| `CBOR-08` | VALIDITY | Shelley ttl (key 3) is mandatory and always written, default SlotNo maxBound | SPEC_ONLY |
| `CBOR-09` | VALIDITY | Encoder omits empty collections; only Conway+ decoders reject an explicitly-empty field | SPEC_ONLY |
| `CBOR-10` | VALIDITY | Conway/Dijkstra key 22 (treasury donation) — encoder omits 0, decoder rejects 0 | SPEC_ONLY |
| `CBOR-12` | VALIDITY | Sparse-map decoders reject duplicate keys and unknown keys — with different error text per era family | SPEC_ONLY |
| `CBOR-27` | VALIDITY | Sized records the byte span CONSUMED WHILE DECODING; mkSized re-encodes | SPEC_ONLY |
| `CBOR-28` | VALIDITY | Nested CBOR (tag 24) — the helper re-serialises at the current version, but both TxOut uses are insulated from it; the decoder demands full consumption | SPEC_ONLY |
| `CBOR-30` | VALIDITY | decodeBytes / decodeString accept indefinite-length (chunked) strings ONLY from PV 12, and silently concatenate | SPEC_ONLY |
| `CBOR-32` | VALIDITY | Metadatum rejects bignum tags 2/3 and every other non-basic token type | SPEC_ONLY |
| `CBOR-33` | VALIDITY | Metadatum re-encodes as DEFINITE length, preserves list/map ORDER and DUPLICATES | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-33.json) |
| `CBOR-34` | VALIDITY | MaryValue — ada-only encodes as a BARE integer; [coin, {}] is accepted pre-PV12 and normalises away | [GROUND_TRUTH_PENDING](vectors/cbor/CBOR-34.json) |
| `CBOR-36` | VALIDITY | The mint quantity decoder rejects bignums and bounds to Int64 | SPEC_ONLY |
| `CBOR-37` | VALIDITY | AssetName is bounded at 32 bytes with a specific error, and it is a bare bytestring | SPEC_ONLY |
| `CBOR-40` | VALIDITY | The 7-bit varint used inside pointer addresses has width checks on the FIRST byte | SPEC_ONLY |
| `CBOR-42` | VALIDITY | allowTag fails on a *different* tag; assertTag fails on *no* tag | SPEC_ONLY |
| `CBOR-44` | VALIDITY | PV 12 relaxes fixed-arity records to accept indefinite arrays — but only where a decoder was explicitly changed | SPEC_ONLY |
| `CBOR-46` | VALIDITY | Url / DnsName byte bound rises from 64 to 128 at PV 9 | SPEC_ONLY |
| `CBOR-47` | VALIDITY | CostModels decoding becomes fully lenient at PV 9 — length checks only exist before that | SPEC_ONLY |
| `CBOR-48` | VALIDITY | ExUnits fields are bounded by maxBound :: Int64 even though the type is Natural | SPEC_ONLY |
| `CBOR-49` | VALIDITY | decodeFull rejects leftover bytes; unsafeDeserialize does NOT | SPEC_ONLY |
| `CBOR-51` | VALIDITY | OutputVRF length is only checked from PV 12 | SPEC_ONLY |
| `CBOR-54` | VALIDITY | Sum/Rec encodings — sum constructors are [tag, fields…] with the tag counted in the array length | SPEC_ONLY |
| `CBOR-55` | VALIDITY | Nonce is a sum whose *nothing* case is a 1-element array | SPEC_ONLY |
| `CBOR-59` | VALIDITY | Natural encoding round-trips through Integer, and decodeNatural rejects negatives after the fact | SPEC_ONLY |
| `CBOR-62` | VALIDITY | The redeemers MAP form does NOT reject duplicate keys, even at PV 12 | SPEC_ONLY |
| `CBOR-65` | VALIDITY | Alonzo/Babbage accept EMPTY witness-set fields, including a known decoder bug on keys 6 and 7 | SPEC_ONLY |
| `CBOR-70` | VALIDITY | guardPlutus gates each language behind a minimum protocol version | SPEC_ONLY |
| `CBOR-72` | VALIDITY | BootstrapWitness chain code must be exactly 32 bytes only from PV 12 | SPEC_ONLY |
| `CBOR-76` | VALIDITY | Duplicate delegation certificates decode fine Shelley..Babbage and fail from Conway | SPEC_ONLY |
| `CBOR-87` | VALIDITY | Non-minimal 7-bit varints inside pointer addresses are ACCEPTED at every version, PV 9 included | SPEC_ONLY |
| `CBOR-88` | VALIDITY | The Allegra-shaped auxiliary-data ARRAY accepts indefinite framing only from PV 12, and the bare-map shape takes a separate PV-12 path | SPEC_ONLY |
| `CBOR-90` | VALIDITY | Reference scripts are decoded at the CURRENT decoder version, inline datums at eraProtVerLow | SPEC_ONLY |
| `CBOR-91` | VALIDITY | MaxPledgeLeverage uses the null optional convention, not the array convention | SPEC_ONLY |
| `CBOR-92` | VALIDITY | Chunks inside an indefinite-length metadatum bytestring or text must themselves be DEFINITE | SPEC_ONLY |
| `CDL-01` | VALIDITY | The block header's protocol version is bounded by Version (0..13), not by the era's major_protocol_version | SPEC_ONLY |
| `CDL-03` | VALIDITY | Allegra's transaction body accepts key 9 (a CBOR null), which allegra.cddl does not list | SPEC_ONLY |
| `CDL-06` | VALIDITY | Dijkstra's transaction-body key 14 (guards) accepts an empty collection, which the CDDL forbids | SPEC_ONLY |
| `CDL-07` | VALIDITY | delta_coin is int in the CDDL, Integer in the decoder — CBOR bignums are accepted | SPEC_ONLY |
| `CDL-09` | VALIDITY | multiasset has no size bound in the CDDL; the decoder enforces a hard 65535-unit compact-representation limit | SPEC_ONLY |
| `CDL-11` | VALIDITY | The block's cross-segment consistency constraints live in a CDDL *comment* and are enforced at DECODE time | SPEC_ONLY |
| `CDL-14` | VALIDITY | Alonzo's cost_models accepts a PlutusV2 entry although alonzo.cddl allows only language 0 | SPEC_ONLY |
| `CDL-15` | VALIDITY | cost_model list length is exact and mandatory before PV 9, and completely unconstrained from PV 9 — and the CDDL's stated V3 length is wrong | SPEC_ONLY |
| `CDL-16` | VALIDITY | Conway's CDDL puts cost-model key 3 in the unknown-language catch-all; the decoder treats it as PlutusV4 | SPEC_ONLY |
| `CDL-23` | VALIDITY | Byron txin's output index is u32 in the CDDL and Word16 in the decoder, and the unknown-tag escape hatch is rejected | SPEC_ONLY |
| `CDL-24` | VALIDITY | Byron u64 money and threshold fields carry decoder-only upper bounds (45 × 10¹⁵ and 10¹⁵) | SPEC_ONLY |
| `CDL-26` | VALIDITY | attributes = {* any => any} is three different things depending on where it appears — and in three of them it must be empty | SPEC_ONLY |
| `CDL-27` | VALIDITY | Byron's #6.258(…) set tag is not enforced — any tag number is accepted, and duplicates and unsortedness are not checked | SPEC_ONLY |
| `CDL-30` | VALIDITY | Byron address's trailing u64 is a CRC32 of the tag-24 payload, and is a Word32 | SPEC_ONLY |
| `CDL-31` | VALIDITY | Byron pubkey and signature are bytes in the CDDL and exactly-64-byte canonically-encoded values in the decoder — while several *hashes* are not length-checked at all | SPEC_ONLY |
| `CDL-32` | VALIDITY | The Conway/Dijkstra non-emptiness rules are decoder-only — the encoders will happily produce transactions no node can decode | SPEC_ONLY |
| `CDL-34` | VALIDITY | reward_account = bytes is stricter than address at every version, and its leniency never existed | SPEC_ONLY |
| `CDL-35` | VALIDITY | bytes .size (0 .. 64) means "total" in metadatum and "per chunk" in plutus_data — in the same file | SPEC_ONLY |
| `CDL-36` | VALIDITY | {* metadatum => metadatum} is an association list; {* metadatum_label => metadatum} is a real map — identical CDDL, opposite duplicate semantics | SPEC_ONLY |
| `CDL-37` | VALIDITY | Dijkstra's auxiliary-data key 5 (PlutusV4) decodes and is then invisible to the ledger | SPEC_ONLY |
| `CDL-40` | VALIDITY | plutus_data has no total-size and no nesting-depth bound anywhere — a decoder written from the grammar is a stack-overflow surface | SPEC_ONLY |
| `CDL-42` | VALIDITY | bootstrap_witness's chain_code is length-checked by protocol version, and only Dijkstra's grammar carries the bound | SPEC_ONLY |
| `CDL-43` | VALIDITY | Dijkstra's guards fixes its element type from the first element and forces every later element through it | SPEC_ONLY |
| `CFG-01` | VALIDITY | Protocol defaults to Cardano when omitted, and any other value is a hard parse failure before any genesis key is read | SPEC_ONLY |
| `CFG-02` | VALIDITY | ByronGenesisFile/ShelleyGenesisFile alias to legacy GenesisFile, mutually exclusive — and the "both present" error text is missing a space | SPEC_ONLY |
| `CFG-04` | VALIDITY | AlonzoGenesisFile/ConwayGenesisFile/DijkstraGenesisFile are strictly required — no GenesisFile fallback | SPEC_ONLY |
| `CFG-06` | VALIDITY | LastKnownBlockVersion-Major, -Minor and -Alt must all be present (-Alt does not default), and none of the three gates the post-Byron protocol version | SPEC_ONLY |
| `CFG-09` | VALIDITY | ConwayGenesisFile is *actually* required — the "optional Conway genesis" code path is dead | SPEC_ONLY |
| `CFG-10` | VALIDITY | LedgerDB.Snapshots block vs flat SnapshotInterval/NumOfDiskSnapshots — now a hard config error if both present (changed in 11.1.0) | SPEC_ONLY |
| `CFG-12` | VALIDITY | LedgerDB.Backend defaults to "V2InMemory"; unrecognized backend is a hard parse error | SPEC_ONLY |
| `CFG-14` | VALIDITY | Mempool timeouts (MempoolTimeoutSoft/Hard/Capacity) must be all-set or all-unset; defaults are 1 / 1.5 / 5 seconds | SPEC_ONLY |
| `CFG-22` | VALIDITY | Peer-selection target sanity check — the node's own error message names only three of the inequalities it actually enforces | SPEC_ONLY |
| `CFG-26` | VALIDITY | securityParam is a NonZero Word64 — a genesis with securityParam: 0 fails to parse, not just fails validation | SPEC_ONLY |
| `CFG-33` | VALIDITY | Genesis hash checking is opt-in per file — a *GenesisHash key omitted entirely means no verification at all, not "compute and trust" | SPEC_ONLY |
| `CFG-34` | VALIDITY | No cardano-node-level cross-check ties Byron's protocolMagic to Shelley's networkMagic — they are read, hashed, and validated completely independently | SPEC_ONLY |
| `CFG-37` | VALIDITY | trustable defaults to false; bootstrapPeers absent (or explicit JSON null) means "don't use bootstrap peers" — an empty array [] is a *different*, still-"enabled" state | SPEC_ONLY |
| `CFG-40` | VALIDITY | Genesis-mode syncing is incompatible with a non-empty bootstrapPeers list — the node *downgrades* to DontUseBootstrapPeers with a warning, it does not refuse to start | SPEC_ONLY |
| `CFG-43` | VALIDITY | The opcert.counter file's human-readable description text is *not* authoritative — the real counter value lives only in the CBOR payload | SPEC_ONLY |
| `CFG-44` | VALIDITY | VRF private-key file permission check — "other" permissions are a hard startup error, "group" permissions are only a warning | SPEC_ONLY |
| `CFG-47` | VALIDITY | KES signing key supplied via --shelley-kes-key must hash-match the hot key hash embedded in the operational certificate — checked by cardano-node itself, before consensus ever sees it | SPEC_ONLY |
| `CFG-53` | VALIDITY | Test*HardForkAtVersion keys are parsed but never reach a hard-fork trigger — only Test*HardForkAtEpoch does | SPEC_ONLY |
| `CFG-55` | VALIDITY | Byron block-producer credentials are NOT TextEnvelopes — a raw-CBOR XPrv file plus a canonical-JSON delegation certificate | SPEC_ONLY |
| `CFG-56` | VALIDITY | --bulk-credentials-file is a JSON array of [opcert, vrf, kes] envelope triples, performs no KES/opcert cross-check, and is capped at one entry on mainnet | SPEC_ONLY |
| `FEE-17` | VALIDITY | Conway DRep deposit is validated with EXACT equality, not "at least" | SPEC_ONLY |
| `FEE-18` | VALIDITY | DRep deposit is never auto-refunded on expiry/inactivity — requires an explicit UnRegDRep cert whose refund value must exactly match the stored deposit | SPEC_ONLY |
| `FEE-20` | VALIDITY | Conway stake-key registration/deregistration deposit fields are OPTIONAL (StrictMaybe Coin) for Shelley-cert backward compatibility — only checked when present | SPEC_ONLY |
| `FEE-22` | VALIDITY | Alonzo collateral sufficiency check is done by cross-multiplication (no division); the reported required-collateral figure uses ceiling division | SPEC_ONLY |
| `FEE-24` | VALIDITY | validateTotalCollateral (script-locked address, non-ADA, sufficiency, totalCollateral/return checks) is skipped entirely when the transaction has zero redeemers — but collateral inputs and the return output are still checked elsewhere | SPEC_ONLY |
| `FEE-32` | VALIDITY | ada cannot be minted — enforced structurally by the Mint field's type, not by a runtime check | SPEC_ONLY |
| `FEE-38` | VALIDITY | txNonDistinctRefScriptsSize double-counts a reference script used by two different UTxO entries, but dedups an input that is both a spending input and a reference input | SPEC_ONLY |
| `FEE-45` | VALIDITY | The ada-only Value CBOR ENCODING fast path is a structural Map.null check, not a semantic "worth only ada" check — the encode-side counterpart to the decode-side pruning of FEE-10 | SPEC_ONLY |
| `GOV-17` | VALIDITY | bootstrap proposal whitelist and DRep vote ban | [VERIFIED](vectors/governance/GOV-17.json) |
| `GOV-20` | VALIDITY | proposal deposit must equal the current govActionDeposit exactly | [VERIFIED](vectors/governance/GOV-20.json) |
| `GOV-27` | VALIDITY | proposal submission is rejected unless the parent is the current root or an existing node of the same tree | [VERIFIED](vectors/governance/GOV-27.json) |
| `GOV-30` | VALIDITY | post-bootstrap, the return account and all withdrawal accounts must exist at proposal time | [VERIFIED](vectors/governance/GOV-30.json) |
| `GOV-33` | VALIDITY | ZeroTreasuryWithdrawals checks the total, not each entry | [VERIFIED](vectors/governance/GOV-33.json) |
| `GOV-38` | VALIDITY | hot-key authorisation is allowed for members of *pending* UpdateCommittee proposals; at PV≥11 such members still cannot vote | [VERIFIED](vectors/governance/GOV-38.json) |
| `GOV-39` | VALIDITY | DRep registration deposit must match the current param; unregistration refund must match the stored deposit | [VERIFIED](vectors/governance/GOV-39.json) |
| `GOV-44` | VALIDITY | vote replacement, same-transaction voting, and vote removal for DReps unregistered in the same tx | [VERIFIED](vectors/governance/GOV-44.json) |
| `GOV-48` | VALIDITY | HardForkInitiation — pvCanFollow and the "too high major" special case | [VERIFIED](vectors/governance/GOV-48.json) |
| `GOV-49` | VALIDITY | guardrails-script hash must match the constitution's, exactly, for TreasuryWithdrawals and ParameterChange only | [VERIFIED](vectors/governance/GOV-49.json) |
| `GOV-50` | VALIDITY | ppuWellFormed — the "no zero" list, and its two protocol-version-gated clauses | [VERIFIED](vectors/governance/GOV-50.json) |
| `GOV-51` | VALIDITY | Conway certificate set — Genesis-delegation and MIR certificates are hard decode failures | [GROUND_TRUTH_PENDING](vectors/governance/GOV-51.json) |
| `GOV-52` | VALIDITY | the deposit field on reg/unreg stake certs is optional; the *unregistration* refund must match the recorded deposit, not the parameter | [VERIFIED](vectors/governance/GOV-52.json) |
| `GOV-57` | VALIDITY | ensPrevGovActionIds is derived from the proposal-forest roots, not stored independently | [VERIFIED](vectors/governance/GOV-57.json) |
| `GOV-58` | VALIDITY | all epoch arithmetic is unchecked Word64 — addEpochInterval overflows and binOpEpochNo (-) underflows by wrapping | [GROUND_TRUTH_PENDING](vectors/governance/GOV-58.json) |
| `GOV-62` | VALIDITY | post-bootstrap, a withdrawal to a key-hash account not delegated to any DRep is rejected — and only in Conway | [VERIFIED](vectors/governance/GOV-62.json) |
| `GOV-63` | VALIDITY | a vote by a body that is not allowed to vote on that action is a transaction failure, not an ignored vote | [VERIFIED](vectors/governance/GOV-63.json) |
| `GOV-64` | VALIDITY | proposal return addresses and every treasury-withdrawal address must carry the ledger's network id | [VERIFIED](vectors/governance/GOV-64.json) |
| `GOV-65` | VALIDITY | empty voting_procedures and proposal_procedures fields are decode errors | [GROUND_TRUTH_PENDING](vectors/governance/GOV-65.json) |
| `GOV-67` | VALIDITY | currentTreasuryValue in the tx body, when present, must equal the live treasury exactly | [GROUND_TRUTH_PENDING](vectors/governance/GOV-67.json) |
| `GOV-70` | VALIDITY | at PV9 the Plutus V3 script context omits the deposit and refund on stake reg/unreg certificates | [GROUND_TRUTH_PENDING](vectors/governance/GOV-70.json) |
| `HDR-02` | VALIDITY | The block-body decoder enforces three structural equalities before any rule runs, and the empty-body case makes the aux-data range empty | SPEC_ONLY |
| `HDR-09` | VALIDITY | At genesis the previous-hash check compares *constructors only* — there is no genesis hash to match | SPEC_ONLY |
| `HDR-12` | VALIDITY | The obsolete-node check is inclusive, is the first of the three era envelope checks, and its right-hand side is a node-configuration constant (11, or 12 with experimental hard forks) | SPEC_ONLY |
| `HDR-20` | VALIDITY | The ChainDB drops a block before validating it in three cases, and the block-number test is against the immutable tip's anchor, weakly | SPEC_ONLY |
| `HDR-22` | VALIDITY | revalidateHeader performs no protocol validation and its envelope check is compiled out of release builds | SPEC_ONLY |
| `HDR-26` | VALIDITY | A repeated block number is rejected on the same chain and is normal across forks; the *only* era where it is legal on one chain is Byron | SPEC_ONLY |
| `HFK-03` | VALIDITY | Zero-value Byron outputs are silently dropped, not carried into the Shelley UTxO | SPEC_ONLY |
| `HFK-06` | VALIDITY | nesBprev/nesBcur (blocks-made history) reset to empty at the Byron→Shelley boundary | SPEC_ONLY |
| `HFK-07` | VALIDITY | The Shelley reserves pot at the boundary is maxLovelaceSupply − sum(translated UTxO), and the treasury starts at exactly 0 | SPEC_ONLY |
| `HFK-18` | VALIDITY | nOpt = 0 is only legal as a ParameterChange value *before* protocol version 11 | SPEC_ONLY |
| `HFK-23` | VALIDITY | A ProposedPPUpdates proposal that is "in flight" across the Mary→Alonzo boundary loses all new Alonzo-only field values — they become SNothing, not genesis-sourced | SPEC_ONLY |
| `HFK-24` | VALIDITY | The d (decentralization) and extraEntropy protocol parameters are dropped entirely at the Alonzo→Babbage boundary (PV7), not later | SPEC_ONLY |
| `HFK-25` | VALIDITY | coinsPerUTxOWord → coinsPerUTxOByte is a genuine unit conversion (divide by 8, round down) for the real PParams translation — mainnet's exact value is 34482 → 4310 | SPEC_ONLY |
| `HFK-26` | VALIDITY | A *second*, non-dividing coinsPerUTxOWord→coinsPerUTxOByte conversion function exists for upgrading an already-signed transaction body — using it instead of the dividing conversion (or vice versa) is wrong | SPEC_ONLY |
| `HFK-29` | VALIDITY | Every account's DRep delegation is forced to Nothing at the Babbage→Conway boundary | SPEC_ONLY |
| `HFK-32` | VALIDITY | The Conway genesis's PlutusV3 cost model is *merged* into the carried-forward (Babbage) cost-models map, not used to replace it | SPEC_ONLY |
| `HFK-35` | VALIDITY | Conway→Dijkstra: any in-progress DRep-pulsing computation is forcibly completed at the boundary, not translated incrementally | SPEC_ONLY |
| `HFK-44` | VALIDITY | NonZero's non-zero invariant is enforced only at decode time, not at construction time, and the wrapper is wire-transparent (no CBOR/JSON envelope) | SPEC_ONLY |
| `HFK-51` | VALIDITY | The HeaderProtVerTooHigh check is switched off on every non-mainnet network until protocol version 12 | SPEC_ONLY |
| `HFK-52` | VALIDITY | Before PV10, Conway's delegation rule deliberately preserves a known reverse-delegation bug — the flag is pvMajor pv < 10, passed in from the rule, and it is False everywhere else | SPEC_ONLY |
| `HFK-57` | VALIDITY | OutputTooBigUTxO measures the serialised value at the live major protocol version, so the 4000-byte limit tracks the encoding, not the era | SPEC_ONLY |
| `HIS-07` | VALIDITY | allowOutsideForecastTTL was removed, so Babbage and Conway now accept validity intervals the deployed nodes of 2022–2024 rejected | SPEC_ONLY |
| `HIS-08` | VALIDITY | For pointer addresses the stored CompactAddr is now re-serialised, so pre-Conway UTxO entries hold different bytes than the chain delivered | SPEC_ONLY |
| `HIS-18` | VALIDITY | The ZeroTreasuryWithdrawals check was un-gated, so a zero-sum treasury-withdrawal proposal that PV9 accepted is now rejected | SPEC_ONLY |
| `HIS-19` | VALIDITY | Three new un-gated ceilings on the proposed protocol version — one of them in a decoder | SPEC_ONLY |
| `HIS-21` | VALIDITY | Numeric protocol parameters were narrowed from Natural to fixed-width words, so an out-of-range historical update proposal no longer decodes | SPEC_ONLY |
| `HIS-27` | VALIDITY | Cost-model parameters were narrowed from Integer to Int64, at every protocol version | SPEC_ONLY |
| `HIS-30` | VALIDITY | The language set that feeds ScriptIntegrityHash was narrowed from *provided* scripts to *needed* scripts | SPEC_ONLY |
| `HSK-03` | VALIDITY | Ord Reward violates the compare x y == EQ ⟺ x == y law, so Set Reward silently drops rewards that differ only in amount | SPEC_ONLY |
| `HSK-04` | VALIDITY | ExUnits deliberately has NO Ord; the OrdExUnits newtype that PParams actually stores is *lexicographic*, not the pointwise order the rules use | SPEC_ONLY |
| `HSK-05` | VALIDITY | Eq and Ord for CostModel deliberately skip a record field, and that equality decides PPUP vote tallying | SPEC_ONLY |
| `HSK-16` | VALIDITY | partial functions hidden inside lenses and getters throw at force time, not at call time | SPEC_ONLY |
| `HSK-20` | VALIDITY | CompactForm Coin derives its Semigroup from Sum Word64 — wrapping addition, with a documented unchecked subtraction beside it | SPEC_ONLY |
| `HSK-21` | VALIDITY | NonZero a newtype-derives its encoder from the wrapped type but defines its decoder by hand — the invariant is enforced in only one direction | SPEC_ONLY |
| `HSK-23` | VALIDITY | Duration newtype-derives Num/Integral/Enum and SlotNo derives Num/Enum/Bounded from Word64 — arithmetic wraps, and the three helper operators each treat the boundary differently | SPEC_ONLY |
| `HSK-27` | VALIDITY | Ord (StrictMaybe a) puts SNothing first, and that is the outermost comparator of Ord (PParamsUpdate era) | SPEC_ONLY |
| `HSK-28` | VALIDITY | Data.Map.insertWith f k new old applies f new old — the new value is the FIRST argument, and the combining functions the ledger passes are order-sensitive | SPEC_ONLY |
| `MEM-01` | VALIDITY | Mempool admission validates against succ(tip slot), not the wall-clock slot | SPEC_ONLY |
| `MEM-03` | VALIDITY | Forge-time revalidation uses the *real* current slot, which can diverge from the mempool's cached slot | SPEC_ONLY |
| `MEM-04` | VALIDITY | Mempool re-sync is triggered only by a tip *point* change, never by a bare slot tick | SPEC_ONLY |
| `MEM-05` | VALIDITY | Mempool capacity defaults to 2× the ledger's block capacity; override is reinterpreted as a block-count multiplier | SPEC_ONLY |
| `MEM-07` | VALIDITY | TxMeasure is a Phase1/Phase2 pair with per-era dimension counts, not a single opaque "size" | SPEC_ONLY |
| `MEM-08` | VALIDITY | Reference-script size limit is per-tx for admission but per-block for mempool capacity, and counts non-distinct occurrences | SPEC_ONLY |
| `MEM-10` | VALIDITY | Block-size safety margin — fixedBlockBodyOverhead = 1024 and perTxOverhead = 4 bytes | SPEC_ONLY |
| `MEM-11` | VALIDITY | No post-hoc block-body size assertion after assembly — the safety margin is the only defence | SPEC_ONLY |
| `MEM-21` | VALIDITY | Mempool order = TicketNo = order of *successful validation*, not submission-arrival order; block body is an exact prefix of that same order | SPEC_ONLY |
| `MEM-22` | VALIDITY | Forge-time capacity uses the ledger state *being extended*, not the mempool's own cached isCapacity | SPEC_ONLY |
| `MEM-29` | VALIDITY | When another leader raced us in the same slot, we forge a *sibling* (same block number, same predecessor), never extend the existing same-slot block | SPEC_ONLY |
| `MEM-35` | VALIDITY | Transactions from remote peers have their isValid flag forced to True, and a phase-2 failure is then *re-admitted* with isValid = False so the block can take the collateral | SPEC_ONLY |
| `MEM-36` | VALIDITY | The forging side never checks the operational-certificate counter — a stale or over-incremented counter is discovered only when validators reject the block | SPEC_ONLY |
| `MEM-38` | VALIDITY | Conway and Dijkstra have mempool-only ledger checks that never apply to blocks | SPEC_ONLY |
| `PRA-04` | VALIDITY | taylorExpCmp 3 early-exit error band; MaxReached fails closed | [VERIFIED](vectors/praos/PRA-04.json) |
| `PRA-05` | VALIDITY | f == 1 short-circuits to "always leader", even with zero stake | [VERIFIED](vectors/praos/PRA-05.json) |
| `PRA-06` | VALIDITY | sigma == 0 yields ABOVE because recip_q >= 1 == acc' (>=, not >) | [VERIFIED](vectors/praos/PRA-06.json) |
| `PRA-18` | VALIDITY | prevHashToNonce GenesisHash = NeutralNonce (not a hash of anything) | [GROUND_TRUTH_PENDING](vectors/praos/PRA-18.json) |
| `PRA-22` | VALIDITY | currentIssueNo defaults to 0 for a known issuer; TPraos also consults genesis delegates, Praos does not | [GROUND_TRUTH_PENDING](vectors/praos/PRA-22.json) |
| `PRA-24` | VALIDITY | KES period derivation is integer div of the slot, and slotsPerKESPeriod == 0 is a hard error | [GROUND_TRUTH_PENDING](vectors/praos/PRA-24.json) |
| `PRA-32` | VALIDITY | Envelope-check order and the exact size predicates | [GROUND_TRUTH_PENDING](vectors/praos/PRA-32.json) |
| `PRA-33` | VALIDITY | The declared block_body_size must match the actual size exactly (==, not <=) | [VERIFIED](vectors/praos/PRA-33.json) |
| `PRA-38` | VALIDITY | Praos has no overlay schedule at all, and d is hard-wired to 0 from Babbage | [GROUND_TRUTH_PENDING](vectors/praos/PRA-38.json) |
| `PRA-39` | VALIDITY | Ledger-view forecast range is at+1 … at+stabilityWindow (exclusive upper bound at+1+W), and it always uses 3k/f | [GROUND_TRUTH_PENDING](vectors/praos/PRA-39.json) |
| `PRA-45` | VALIDITY | isNewEpoch uses EpochNo 0 as the reference at Origin | [GROUND_TRUTH_PENDING](vectors/praos/PRA-45.json) |
| `PRA-51` | VALIDITY | On an f = 1 network the PoolDistr domain becomes validity-relevant, because the leader check no longer looks at stake | [GROUND_TRUTH_PENDING](vectors/praos/PRA-51.json) |
| `RUL-39` | VALIDITY | The auxiliary-data check is a strict four-way case on (auxDataHash, auxData), and each arm has its own constructor | SPEC_ONLY |
| `RUL-41` | VALIDITY | Missing vs. extraneous scripts are two separate set differences, and which scripts are validated changes at Babbage | SPEC_ONLY |
| `RUL-43` | VALIDITY | hasExactSetOfRedeemers is a symmetric difference, so a redeemer for a native script is "extra" and a missing one is reported by pointer | SPEC_ONLY |
| `RUL-47` | VALIDITY | StakeKeyNonZeroAccountBalanceDELEG fires before StakeKeyNotRegisteredDELEG, and an unregistered credential produces only the latter | SPEC_ONLY |
| `RUL-48` | VALIDITY | StakePoolCostTooLowPOOL is sppCost >= minPoolCost — equality accepted; the existing ImpTest can generate the accepted value | SPEC_ONLY |
| `RUL-51` | VALIDITY | addEpochInterval is unchecked Word64 addition and binOpEpochNo (-) is unchecked Word64 subtraction — both wrap, and computeDRepExpiry can underflow to a huge epoch | SPEC_ONLY |
| `RUL-59` | VALIDITY | ExpirationEpochTooSmall rejects a new committee member whose expiry is <= currentEpoch — the current epoch itself is rejected | SPEC_ONLY |
| `RUL-60` | VALIDITY | ZeroTreasuryWithdrawals tests the sum, so {a ↦ 0, b ↦ 0} is rejected but {a ↦ 5, b ↦ -5} is unrepresentable | SPEC_ONLY |
| `RUL-61` | VALIDITY | MalformedProposal is a conjunction of twelve /= 0 well-formedness clauses on a PParamsUpdate, two of them version-gated, plus "the update is not empty" | SPEC_ONLY |
| `RUL-63` | VALIDITY | VotingOnExpiredGovAction is curEpoch <= gasExpiresAfter — voting in the expiry epoch is still allowed | SPEC_ONLY |
| `RUL-66` | VALIDITY | InvalidGuardrailsScriptHash is equality of two StrictMaybe ScriptHash, so "no constitution script and no proposal policy" is accepted and either one alone is not | SPEC_ONLY |
| `RWD-26` | VALIDITY | A Ptr's slot component is truncated to 32 bits when the pointer is created | SPEC_ONLY |
| `RWD-35` | VALIDITY | Retirement epoch must satisfy currentEpoch < e <= currentEpoch + eMax (both bounds strict/inclusive as written) | SPEC_ONLY |
| `RWD-38` | VALIDITY | Delegating to an unregistered pool is a predicate failure; certificate effects are sequential within a transaction and across transactions in a block | SPEC_ONLY |
| `RWD-39` | VALIDITY | De-registering a stake credential with a non-zero reward balance is INVALID; withdrawals are drained before certificates run | SPEC_ONLY |
| `RWD-42` | VALIDITY | MIR certificates have a hard slot deadline of ONE stability window before the next epoch | SPEC_ONLY |
| `RWD-49` | VALIDITY | ssTotalActiveStake is clamped to a minimum of 1 lovelace, and the empty snapshot uses that clamp | SPEC_ONLY |
| `SCR-13` | VALIDITY | per-language parameter counts and the language-availability gate | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-13.json) |
| `SCR-37` | VALIDITY | the set of allowed supplemental datums widened in Babbage to include reference inputs and the collateral-return output | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-37.json) |
| `SCR-40` | VALIDITY | a script supplied both as a reference script and as a witness is an ExtraneousScriptWitnessesUTXOW failure | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-40.json) |
| `SCR-44` | VALIDITY | the "collateral must be ada-only" check is relaxed in Babbage and its failure order differs from Alonzo | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-44.json) |
| `SCR-45` | VALIDITY | totalCollateral, when present, must equal the balance exactly, and the collateral-percentage check is 100 * balance >= collPerc * fee | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-45.json) |
| `SCR-50` | VALIDITY | MultiSig and Timelock share tags 0–3 so Shelley scripts deserialise unchanged in Allegra+, but the script hash prefix differs by nothing — the hash is stable across eras | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-50.json) |
| `SCR-51` | VALIDITY | native scripts are validated only when needed, and only against the transaction's VKey witnesses | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-51.json) |
| `SEL-17` | VALIDITY | A block whose block number is weakly ≤ the immutable tip's is ignored — except for an EBB at equality | SPEC_ONLY |
| `SEL-20` | VALIDITY | validateEnvelope check order is blockNo, then slotNo, then prevHash, then checkpoints, then era-specific | SPEC_ONLY |
| `SEL-21` | VALIDITY | Slot monotonicity is not strict in general — it is >= minimumNextSlotNo, and Byron EBBs make it non-strict in practice | SPEC_ONLY |
| `SEL-22` | VALIDITY | Byron additionally rejects an EBB in a non-epoch-boundary slot | SPEC_ONLY |
| `SEL-23` | VALIDITY | HFC envelope: a header from an era other than the ledger view's era is HardForkEnvelopeErrWrongEra | SPEC_ONLY |
| `SEL-24` | VALIDITY | Cross-era block/slot continuity falls back to succ — a documented gap | SPEC_ONLY |
| `SEL-26` | VALIDITY | The "obsolete node" protocol-version check reads a *different* version in TPraos and Praos | SPEC_ONLY |
| `SEL-33` | VALIDITY | UnsafeIndefiniteSafeZone is only legal for the final era, and EraUnbounded disables *all* horizon checks | SPEC_ONLY |
| `SEL-36` | VALIDITY | countSlots/countEpochs/subSlots are *asserted* non-negative, not clamped | SPEC_ONLY |
| `SEL-43` | VALIDITY | The HFC picks the era for a forecast by comparing against the era's known end, and PNil means "past the last era we know" | SPEC_ONLY |
| `SEL-49` | VALIDITY | OneEraHash erases the era — hashes are compared as raw bytes across eras | SPEC_ONLY |
| `SEL-52` | VALIDITY | isNewEpoch deliberately avoids epochInfoEpoch newSlot — the target slot may be past the horizon | SPEC_ONLY |
| `SEL-53` | VALIDITY | Ticking preserves the ledger tip; the LedgerView may only be projected from a *ticked* state | SPEC_ONLY |
| `SEL-54` | VALIDITY | The LoE caps the selection at k blocks past the LoE tip — and the trim is a *prefix* operation | SPEC_ONLY |
| `SEL-55` | VALIDITY | The genesis density rule: window is succWithOrigin(loeTip) + sgen, ties lose, and >= k blocks are required to compete | SPEC_ONLY |
| `SEL-56` | VALIDITY | A candidate that has no intersection with the current selection is treated as *empty*, not skipped | SPEC_ONLY |
| `SEL-57` | VALIDITY | k must be identical in every era | SPEC_ONLY |
| `SEL-59` | VALIDITY | compareAnchoredFragments' empty cases mirror preferAnchoredCandidate's but return an Ordering | SPEC_ONLY |
| `SEL-60` | VALIDITY | The ChainSync client only ever offers intersection points within its current fragment, and terminates with ForkTooDeep when none matches | SPEC_ONLY |
| `SEL-61` | VALIDITY | A header from the wrong era fails twice, with two different error types in two different layers | SPEC_ONLY |
| `SEL-63` | VALIDITY | When the interpreter cannot answer, the wall clock reports CurrentSlotUnknown and backs off — it never guesses | SPEC_ONLY |
| `SEL-64` | VALIDITY | The checkpoint check fires only for block numbers present in the checkpoint map | SPEC_ONLY |
| `SEL-65` | VALIDITY | With Peras enabled, selection compares weights of the suffixes after the intersection, not fragments | SPEC_ONLY |
| `SEL-66` | VALIDITY | Byron's forecast at is NotOrigin 0 at genesis while its ledgerTipSlot is Origin — they must not be assumed equal | SPEC_ONLY |
| `STO-05` | VALIDITY | CRC-32 checksum lives only in the secondary index, never inline in the .chunk file | SPEC_ONLY |
| `STO-06` | VALIDITY | GetHeader/GetRawHeader reads do NOT verify the CRC — only GetBlock/GetVerifiedBlock do | SPEC_ONLY |
| `STO-07` | VALIDITY | ValidateMostRecentChunk does not check hash continuity across chunk boundaries | SPEC_ONLY |
| `STO-08` | VALIDITY | Index files are always rebuilt from the chunk file and overwritten on mismatch, even during "light" validation | SPEC_ONLY |
| `STO-09` | VALIDITY | Chunk validation truncates the file at the first corrupt block or broken previous-hash link | SPEC_ONLY |
| `STO-10` | VALIDITY | Primary-index "backfill" — empty slots are represented by repeating the previous SecondaryOffset | SPEC_ONLY |
| `STO-18` | VALIDITY | The VolatileDB's currently-open write file is never garbage collected, regardless of its contents' age | SPEC_ONLY |
| `STO-20` | VALIDITY | A block hash duplicated across VolatileDB files causes the *later* file to be truncated at the duplicate on next open | SPEC_ONLY |
| `STO-21` | VALIDITY | VolatileDB GC is scheduled and batched with a fixed 60s delay / 10s interval after copy-to-immutable, not run synchronously | SPEC_ONLY |
| `STO-22` | VALIDITY | VolatileDB GC also prunes the ChainDB's invalid-block cache, keyed by the same slot cutoff | SPEC_ONLY |
| `STO-26` | VALIDITY | snapshotTooRecent startup check is EBB-aware and asymmetric (>= vs >), and it silently deletes the offending temporary snapshot | SPEC_ONLY |
| `STO-27` | VALIDITY | Mithril/default snapshot policy recently changed (breaking): interval 40·k slots with offset 0, replacing the older fixed 432,000-slot interval with a 388,800-slot offset | SPEC_ONLY |
| `STO-28` | VALIDITY | Which ledger state gets snapshotted: only states that survive pruning the *volatile suffix* (k or Peras-weight based, see STO-32), then a grid-selector over the remaining immutable slots, with EBB-duplicate slots removed | SPEC_ONLY |
| `STO-29` | VALIDITY | NumOfDiskSnapshots default is 2, specifically to survive an interrupted write (snapshots are never fsynced) | SPEC_ONLY |
| `STO-32` | VALIDITY | ChainDB addBlock decision ladder: older-than-immutable-tip → already-in-VolatileDB → known-invalid → else write+select, each with distinct disk/no-disk and punish/no-punish effects | SPEC_ONLY |
| `STO-33` | VALIDITY | olderThanImmTip compares BlockNo, not SlotNo — with an explicit EBB carve-out for the "shares block number with predecessor" case | SPEC_ONLY |
| `STO-34` | VALIDITY | Invalid-block "poisoning" of descendants is implicit (candidate-chain truncation), not an explicit transitive mark of every descendant hash | SPEC_ONLY |
| `STO-37` | VALIDITY | Follower rollback across a fork switch: only followers whose current position was on the *discarded* suffix get rolled back, to the exact intersection point | SPEC_ONLY |
| `STO-38` | VALIDITY | Iterator streaming switches between VolatileDB and ImmutableDB, with a "no-progress" rule to avoid infinite switch-thrashing, reporting IteratorBlockGCed only when truly stuck | SPEC_ONLY |
| `STO-42` | VALIDITY | The VolatileDB has its own validation policy, defaulting to NoValidation — block integrity is not checked when it opens | SPEC_ONLY |
| `UTX-04` | VALIDITY | whenFailureFree gating means Plutus scripts are not run when an earlier UTXOS predicate failed | SPEC_ONLY |
| `UTX-09` | VALIDITY | InputSetEmptyUTxO is never relaxed — Conway and Dijkstra both keep it | SPEC_ONLY |
| `UTX-14` | VALIDITY | OutputBootAddrAttrsTooBig measures only the derivation path + *unknown* attributes, the bound is > 64, and only Shelley reports that constructor | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-14.json) |
| `UTX-18` | VALIDITY | The whole collateral block is skipped when the redeemer map is empty | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-18.json) |
| `UTX-20` | VALIDITY | Babbage collateral may hold multi-assets iff the collateral return absorbs them | SPEC_ONLY |
| `UTX-21` | VALIDITY | IncorrectTotalCollateralField compares against the net balance including the return | SPEC_ONLY |
| `UTX-23` | VALIDITY | ExUnitsTooBigUTxO is componentwise (pointWiseExUnits (<=)), not a scalar comparison | SPEC_ONLY |
| `UTX-24` | VALIDITY | OutsideForecast only fires when the tx has redeemers and a SJust invalidHereafter | SPEC_ONLY |
| `UTX-25` | VALIDITY | Network-ID checks are three separate predicates, and an absent txNetworkId is always fine | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-25.json) |
| `UTX-31` | VALIDITY | witsVKeyNeeded silently ignores inputs that are not in the UTxO | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-31.json) |
| `UTX-32` | VALIDITY | Collateral inputs do need vkey witnesses (via spendableInputsTxBodyF) | SPEC_ONLY |
| `UTX-34` | VALIDITY | Extraneous script witnesses are a failure; extraneous vkey witnesses are not | SPEC_ONLY |
| `UTX-35` | VALIDITY | Shelley/Alonzo validate all provided native scripts; Babbage+ validates only the needed ones | [VERIFIED](vectors/utxo/UTX-35.json) |
| `UTX-36` | VALIDITY | Babbage+ — supplying a script in the witness set that is *also* available as a reference script is ExtraneousScriptWitnessesUTXOW | SPEC_ONLY |
| `UTX-37` | VALIDITY | The auxiliary-data check is a strict four-way case; InvalidMetadata is unreachable before Alonzo | SPEC_ONLY |
| `UTX-40` | VALIDITY | Genesis-key witnesses are only required for update proposals whose key is already a known genesis delegate | SPEC_ONLY |
| `UTX-47` | VALIDITY | Shelley genesis delegation checks the delegate and VRF hashes against current and future delegations, excluding the same genesis key | SPEC_ONLY |
| `UTX-49` | VALIDITY | Ptr construction truncates the slot to Word32, and the *lenient* decoder clamps out-of-range pointers to (0,0,0) | SPEC_ONLY |
| `UTX-57` | VALIDITY | Dijkstra — other confirmed rule changes relative to Conway | SPEC_ONLY |
| `UTX-65` | VALIDITY | The three address-decoding regimes key on the CBOR decoder version, not the live protocol version | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-65.json) |
| `UTX-69` | VALIDITY | From Conway on, a duplicate certificate makes the transaction undecodable — it is not a rule failure | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-69.json) |
| `UTX-70` | VALIDITY | InvalidMetadata checks only the Plutus scripts in the auxiliary data — native scripts pass unconditionally | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-70.json) |
| `UTX-71` | VALIDITY | OutputBootAddrAttrsTooBig has no test in the entire repository | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-71.json) |
| `UTX-73` | VALIDITY | TooManyCollateralInputs has no test | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-73.json) |
| `UTX-75` | VALIDITY | CollateralContainsNonADA has no test, and its reported value is chosen three ways | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-75.json) |
| `UTX-76` | VALIDITY | OutsideForecast has no test, and depends on a *linearly extended* epoch info | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-76.json) |
| `UTX-77` | VALIDITY | ScriptsNotPaidUTxO and NoCollateralInputs have no test | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-77.json) |
| `UTX-78` | VALIDITY | WrongNetworkWithdrawal and WrongNetwork (outputs) have no test before Dijkstra | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-78.json) |
| `UTX-80` | VALIDITY | The Shelley genesis-delegation and MIR-timing failures have only a trace property | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-80.json) |
| `UTX-81` | VALIDITY | StakeKeyHasNonZeroAccountBalanceDELEG has no test, and its position in the check order is untested | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-81.json) |
| `UTX-82` | VALIDITY | ShelleyWithdrawalsMissingAccounts has no test | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-82.json) |
| `UTX-85` | VALIDITY | ConwayTreasuryValueMismatch is not asserted by any test | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-85.json) |
| `ADR-11` | INTEROP | decompactAddr always uses the FULLY lenient decoder (True True) regardless of protocol version, and PANICS (Haskell error, uncatchable as a normal failure) if decoding somehow fails | [GROUND_TRUTH_PENDING](vectors/address/ADR-11.json) |
| `ADR-12` | INTEROP | Concrete Shelley address golden test vectors (ground truth for header byte + payload layout, real key material) | [VERIFIED](vectors/address/ADR-12.json) |
| `ADR-20` | INTEROP | Byron address golden test vector, fully decoded (ground truth for CBOR shape + hash + CRC) | [VERIFIED](vectors/address/ADR-20.json) |
| `ADR-23` | INTEROP | Full hash-type inventory, with one inconsistency (VRF key hash uses HASH not ADDRHASH) and one non-typed exception (PoolMetadataHash) | [GROUND_TRUTH_PENDING](vectors/address/ADR-23.json) |
| `ADR-32` | INTEROP | MemoBytes Eq/Ord compare BOTH cached bytes AND decoded value — a structural-equality trap distinct from the hashing trap | [GROUND_TRUTH_PENDING](vectors/address/ADR-32.json) |
| `ADR-39` | INTEROP | Byron addresses ARE base58-encoded inside cardano-ledger itself (not just in cardano-cli), using the Bitcoin alphabet, over the FULL CBOR-serialized (tag-24+CRC) address | [VERIFIED](vectors/address/ADR-39.json) |
| `ADR-44` | INTEROP | Shelley-onward CDDL specs define address = bytes — fully opaque, ZERO structural checking; the header-byte bit layout exists ONLY as a prose comment, not a machine-checkable rule | [VERIFIED](vectors/address/ADR-44.json) |
| `ADR-46` | INTEROP | decodeFullDecoder (the CBOR strict baseline used almost everywhere) rejects ANY leftover bytes — makes address-decoder leniency (researched separately) a deliberate, narrow exception rather than general codebase policy | [GROUND_TRUTH_PENDING](vectors/address/ADR-46.json) |
| `ADR-50` | INTEROP | isBootstrapCompactAddr and isPayCredScriptCompactAddr are single-BIT tests on byte 0, not decoders — safe only on an already-validated CompactAddr | [GROUND_TRUTH_PENDING](vectors/address/ADR-50.json) |
| `ADR-51` | INTEROP | Ledger-STATE TxOut decoding is version-independent and always fully lenient — DecShareCBOR uses fromCborBackwardsBothAddr regardless of decoder version | [GROUND_TRUTH_PENDING](vectors/address/ADR-51.json) |
| `ADR-52` | INTEROP | Ptr in ledger STATE has its own decoder-version-9 gate, independent of the address path — resolves ADR-08's open call-site question | [GROUND_TRUTH_PENDING](vectors/address/ADR-52.json) |
| `ADR-54` | INTEROP | AccountAddress has no leniency, but its CONTAINER does have decoding rules this catalogue does not cover — withdrawals are a Map AccountAddress Coin | [GROUND_TRUTH_PENDING](vectors/address/ADR-54.json) |
| `ADR-55` | INTEROP | The PV-12 decoder swaps in Anchor and Credential are combinator refactors with identical acceptance sets — both go through decodeRecordSum/decodeListLike, resolving the open questions in ADR-29 and ADR-47 | [GROUND_TRUTH_PENDING](vectors/address/ADR-55.json) |
| `ADR-56` | INTEROP | ADR-12's "real key material" is ASCII, not an Ed25519 point — the golden address vectors are exact, but they do not exercise a key-to-hash pipeline | [VERIFIED](vectors/address/ADR-56.json) |
| `ADV-L-22` | INTEROP | a header's VRF output is length-unchecked, and its own pvMajor selects the serialisation used for the KES-signed preimage (the pvMinor sub-claim is struck) | SPEC_ONLY |
| `ADV-N-14` | INTEROP | The mux accepts a declared SDU payload length of up to 65 535 regardless of the negotiated SDU size of 12 288 | SPEC_ONLY |
| `ADV-N-20` | INTEROP | MsgRequestRange with Origin as an endpoint, or with start after end, throws from the BlockFetch server | SPEC_ONLY |
| `ADV-N-21` | INTEROP | ChainSync Jumping calls succ on a peer-supplied SlotNo before any validation | SPEC_ONLY |
| `ADV-N-22` | INTEROP | Unsigned arithmetic in in-flight accounting is guarded by assert, which is compiled out | SPEC_ONLY |
| `ADV-N-25` | INTEROP | MsgIntersectFound need only name a point on our fragment, not one of the points we offered | SPEC_ONLY |
| `ADV-N-26` | INTEROP | CandidateTooSparse disconnects an honest peer whose chain has a slot gap larger than a forecast window | SPEC_ONLY |
| `ADV-N-27` | INTEROP | Byron relaxes both the block-number and the slot-number monotonicity rules, so duplicate-looking headers must be accepted | SPEC_ONLY |
| `ADV-N-28` | INTEROP | Diffusion pipelining deliberately forgives an invalid block at the candidate tip | SPEC_ONLY |
| `ADV-N-30` | INTEROP | Node-to-client mini-protocols have a ~4 GiB mux ingress queue | SPEC_ONLY |
| `ADV-N-33` | INTEROP | The mempool capacity rule is never stated, although it is what caps the storage side of ADV-N-12 | SPEC_ONLY |
| `ADV-N-38` | INTEROP | The k bound on the ChainSync intersection, and ForkTooDeep, are never covered | SPEC_ONLY |
| `ADV-N-40` | INTEROP | Advisory-versus-enforced limits are only half covered — a named gap, not a finding | SPEC_ONLY |
| `BND-05` | INTEROP | Set and map ORDER is never checked from PV 2 on; the only order-enforcing decoders are Byron's | SPEC_ONLY |
| `BND-26` | INTEROP | A sum's constructor tag is a full Word, and the arity check runs AFTER the fields are decoded | SPEC_ONLY |
| `BND-30` | INTEROP | assertTag and allowTag disagree about a bignum-tagged value, because cborg does not classify tags 2 and 3 as tags | SPEC_ONLY |
| `BND-52` | INTEROP | Maybe has a THIRD "too many elements" message, reachable only below PV 2 | SPEC_ONLY |
| `BND-54` | INTEROP | Below PV 2 the set tag is MANDATORY — the third regime, and the mirror of the PV 2–8 prohibition | SPEC_ONLY |
| `CBOR-11` | INTEROP | Allegra key 9 (mint) is () and decodes CBOR null | SPEC_ONLY |
| `CBOR-15` | INTEROP | Block body segments are serialised at eraProtVerLow, NOT the current protocol version | SPEC_ONLY |
| `CBOR-23` | INTEROP | MemoBytes equality and ordering compare BYTES first — not just content | SPEC_ONLY |
| `CBOR-31` | INTEROP | There is NO 64-byte bytestring chunking rule in the ledger — the 64-byte limits are metadata VALUE limits | SPEC_ONLY |
| `CBOR-52` | INTEROP | Mempool transactions on the wire are wrapped in tag 24 (CBOR-in-CBOR) | SPEC_ONLY |
| `CBOR-53` | INTEROP | Credential serialisation is deliberately UNVERSIONED (node-to-client compatibility) | SPEC_ONLY |
| `CBOR-58` | INTEROP | SlotNo, BlockNo and WithOrigin go through the serialise package, not EncCBOR | SPEC_ONLY |
| `CBOR-67` | INTEROP | Allegra NEVER emits the bare-map aux-data shape, but accepts it (with scripts forced empty) | SPEC_ONLY |
| `CBOR-77` | INTEROP | The Haskell round-trip harness enforces DECODE-THEN-ENCODE BYTE IDENTITY — mirror it as your primary conformance test | SPEC_ONLY |
| `CBOR-79` | INTEROP | The codec version is eraProtVerLow @era at every network entry point — the live protocol version is never threaded into a codec | SPEC_ONLY |
| `CBOR-89` | INTEROP | Four sparse-map decoders swap machinery at PV 12 — same accepted inputs, different error strings | SPEC_ONLY |
| `CBOR-93` | INTEROP | Plutus Data re-encoding splits leaves longer than 64 bytes into indefinite-length chunks — including bignums | SPEC_ONLY |
| `CBOR-94` | INTEROP | IndividualPoolStake becomes a 4-element array at PV >= 12 — ledger-state format, listed here only for cross-catalogue tracking | SPEC_ONLY |
| `CDL-08` | INTEROP | unit_interval permits denominator 0, which the decoder rejects at every version | SPEC_ONLY |
| `CDL-12` | INTEROP | Datum has no wire form for "absent"; its EncCBOR instance emits zero bytes | SPEC_ONLY |
| `CDL-13` | INTEROP | Dijkstra's optional bls_key slot accepts an explicit nil the encoder never writes, changing the pool_params arity | SPEC_ONLY |
| `CDL-17` | INTEROP | Dijkstra's positive_interval has a decoder-only lower bound of 10⁻¹⁹ | SPEC_ONLY |
| `CDL-19` | INTEROP | An empty protocol_param_update map decodes in every era; only Conway+ rejects it, and only outside the codec | SPEC_ONLY |
| `CDL-20` | INTEROP | byron.cddl is not a machine-usable specification — two undefined rules, four dead rules, one missing wire format | SPEC_ONLY |
| `CDL-28` | INTEROP | Byron ssccert field order and sscshares shape in the CDDL do not match the decoder | SPEC_ONLY |
| `CDL-39` | INTEROP | The DecShareCBOR path accepts a MemPack bytestring form that appears in no CDDL rule, and silently downgrades the address decoder | SPEC_ONLY |
| `CFG-07` | INTEROP | the legacy TestEnableDevelopmentNetworkProtocols key, present without the new ExperimentalProtocolsEnabled, is a parse failure — it never supplies a value | SPEC_ONLY |
| `CFG-13` | INTEROP | MempoolCapacityBytesOverride is a tagged union: byte count *or* the literal string "NoOverride" | SPEC_ONLY |
| `CFG-15` | INTEROP | PeerSharing default depends on whether the node is a block producer, and the field is a bare JSON boolean, not an enum string | SPEC_ONLY |
| `CFG-17` | INTEROP | Peer-selection deadline targets default differently for a block producer vs a relay | SPEC_ONLY |
| `CFG-21` | INTEROP | TxSubmissionLogicVersion defaults to TxSubmissionLogicV1 | SPEC_ONLY |
| `CFG-30` | INTEROP | The Alonzo genesis JSON field "lovelacePerUTxOWord" does not match its Haskell record name (agCoinsPerUTxOWord) | SPEC_ONLY |
| `CFG-35` | INTEROP | Legacy topology format (Producers: [{addr, port, valency}]) vs current P2P format (localRoots/publicRoots/bootstrapPeers) — only the latter is read by any current node | SPEC_ONLY |
| `CFG-36` | INTEROP | Local-root group valency/hotValency are aliases (either key name accepted, valency tried first); warmValency defaults to the resolved hot-valency value | SPEC_ONLY |
| `CFG-38` | INTEROP | useLedgerAfterSlot is a single JSON number whose *sign/value* selects a three-way enum: negative → never use ledger peers, 0 → always, positive → use after that slot | SPEC_ONLY |
| `CFG-39` | INTEROP | A relay/root access point with an address but a missing or malformed port is silently reinterpreted as a DNS SRV domain, not rejected | SPEC_ONLY |
| `CFG-41` | INTEROP | TextEnvelope type strings — exact catalogue, cross-checked against real cardano-cli-produced files | SPEC_ONLY |
| `CFG-42` | INTEROP | The operational certificate's CBOR payload is a nested 2-array: [[hot_kes_vkey, counter, kes_period, cold_signature], cold_vkey] | SPEC_ONLY |
| `CFG-48` | INTEROP | EKG/Forwarder metric names are exposed under the fixed prefix "cardano.node.metrics." | SPEC_ONLY |
| `CFG-49` | INTEROP | KES-expiry metric names and severity thresholds — Info above 7 periods remaining, Warning at 2–7, Alert at ≤1 | SPEC_ONLY |
| `CFG-50` | INTEROP | cardano-node can expose Prometheus metrics *directly* on its own port (PrometheusSimple) without any external cardano-tracer process | SPEC_ONLY |
| `CFG-51` | INTEROP | Every uncaught startup/runtime failure maps to exit code 1 with a message on stderr; only SIGTERM and the --shutdown-on-* flags map to exit code 0 | SPEC_ONLY |
| `CFG-52` | INTEROP | ChainSyncIdleTimeout: 0 disables the chain-sync idle timeout entirely — it does not mean "time out immediately" | SPEC_ONLY |
| `CFG-54` | INTEROP | MempoolCapacityBytesOverride is rounded up to a whole number of max-block-size units, minimum one — the mempool never holds exactly the byte count configured | SPEC_ONLY |
| `CFG-57` | INTEROP | The node reads exactly three envelope files — opcert.cert, kes.skey, vrf.skey; it never reads a .vkey, and the envelope type string is <Prefix>_<algorithm name> | SPEC_ONLY |
| `FEE-04` | INTEROP | Word<->byte coinsPerUTxOWord/coinsPerUTxOByte conversion floors on the era upgrade — and the *other* conversion does no division at all | SPEC_ONLY |
| `FEE-21` | INTEROP | Protocol-version-gated predicate-failure constructor swap at PV>=11 for incorrect deposits/refunds (same validation, different error type) | SPEC_ONLY |
| `FEE-26` | INTEROP | Coin is unbounded signed Integer, but the on-chain CompactForm Coin is Word64 | SPEC_ONLY |
| `FEE-31` | INTEROP | UnitInterval/NonNegativeInterval/PositiveUnitInterval/PositiveInterval are backed by Ratio Word64, not arbitrary-precision Rational, and construction can fail with Nothing | SPEC_ONLY |
| `GOV-47` | INTEROP | enacted PParams reach the ledger via FuturePParams, and only when a ParameterChange or HardForkInitiation was enacted | [VERIFIED](vectors/governance/GOV-47.json) |
| `GOV-55` | INTEROP | Dijkstra re-encodes GOVCERT deposit/refund mismatches with a different CBOR shape | [GROUND_TRUTH_PENDING](vectors/governance/GOV-55.json) |
| `GOV-69` | INTEROP | the order of GOV's predicate checks fixes which failure a conformance harness sees | [GROUND_TRUTH_PENDING](vectors/governance/GOV-69.json) |
| `HDR-01` | INTEROP | A malformed block or header is a *deserialisation* failure, not a validation failure — different layer, different observable | SPEC_ONLY |
| `HDR-10` | INTEROP | validateEnvelope's five stages, and which failures mask which | SPEC_ONLY |
| `HDR-13` | INTEROP | The ledger's own sequence check (prtlSeqChecks) is not run by the node — and its order is different from the one that is | SPEC_ONLY |
| `HDR-14` | INTEROP | Praos reports one protocol failure; TPraos reports all of them, and the list order is set by an accumulate-then-reverse-per-nesting-level rule | SPEC_ONLY |
| `HDR-19` | INTEROP | blockMatchesHeader is a BlockFetch and storage check, not a ledger rule — the body hash is enforced twice, in two layers, with two different verdicts | SPEC_ONLY |
| `HDR-23` | INTEROP | BBODY accumulates — a block can fail four ways at once and all four are reported | SPEC_ONLY |
| `HFK-09` | INTEROP | On mainnet, ShelleyGenesis's initialFunds is empty — the genesisUTxO/initialFundsPseudoTxIn machinery is never exercised by the real Byron→Shelley hard fork | SPEC_ONLY |
| `HFK-22` | INTEROP | Alonzo's genesis costModels JSON must contain PlutusV1; any other language key is silently ignored, not rejected | SPEC_ONLY |
| `HFK-39` | INTEROP | The node's default maximum supported protocol version is hardcoded to 11 (Conway) unless an experimental-hardforks configuration flag is set, in which case 12 (Dijkstra) is announced | SPEC_ONLY |
| `HFK-55` | INTEROP | On the genesis-bootstrap path, a non-empty delegs/initialDReps with networkId == Mainnet is a hard error, not an ignore | SPEC_ONLY |
| `HFK-56` | INTEROP | A transaction that was already validated is fully re-validated after a major protocol-version bump, and only then | SPEC_ONLY |
| `HFK-59` | INTEROP | The script-integrity-hash mismatch changes its failure constructor at PV11 | SPEC_ONLY |
| `HIS-11` | INTEROP | missingScriptsSymmetricDifference was deleted, so pre-PV7 extraneous scripts now report ExtraneousScriptWitnessesUTXOW instead of MissingScriptWitnessesUTXOW ∅ | SPEC_ONLY |
| `HIS-12` | INTEROP | The pre-Conway NoCostModel short-circuit was removed, so Alonzo/Babbage script-collection now reports one error per script instead of one for the lowest missing language | SPEC_ONLY |
| `HIS-13` | INTEROP | Pre-Conway StakeKeyNotRegisteredDELEG no longer comes with a companion StakeKeyNonZeroAccountBalanceDELEG Nothing | SPEC_ONLY |
| `HIS-14` | INTEROP | Two epoch-boundary ada-conservation invariants became asserts or vanished, and assert is compiled out under -O | SPEC_ONLY |
| `HIS-15` | INTEROP | DelegateeNotRegisteredDELEG moved from DELEGS to DELEG and withdrawal draining moved from DELEGS to LEDGER — both change the CBOR shape of pre-Conway ApplyTxError | SPEC_ONLY |
| `HIS-23` | INTEROP | The reward pulser's step size and the shape of NewEpochState changed repeatedly, ungated — the amounts are preserved, the serialised state is not | SPEC_ONLY |
| `HIS-24` | INTEROP | The hard-fork combinator no longer treats the last known era as eternal | SPEC_ONLY |
| `HIS-29` | INTEROP | The redeemer-pointer index narrowed from Word64 to Word32, turning a predicate failure into a decoder failure | SPEC_ONLY |
| `HIS-31` | INTEROP | collectTwoPhaseScriptInputs dropped NoWitness and reversed the certificate ordering | SPEC_ONLY |
| `HIS-33` | INTEROP | A key registered and then deregistered twice in one transaction used to refund twice | SPEC_ONLY |
| `HIS-34` | INTEROP | Shelley-era protocol-parameter adoption moved from "compute at the epoch boundary" to "compute eagerly, then solidify" — equivalent, but it introduces a liveness precondition the old rule did not have | SPEC_ONLY |
| `HIS-35` | INTEROP | BHBody.bsize and three size parameters were narrowed from Natural to fixed-width words | SPEC_ONLY |
| `HIS-37` | INTEROP | applyTick runs with ValidateNone, so no TICK-subrule predicate is evaluated on the block-application path | SPEC_ONLY |
| `HIS-38` | INTEROP | DelplFailure was renumbered from DELEGS tag 2 to tag 1, so every historical pre-Conway POOL and DELEG failure mis-decodes | SPEC_ONLY |
| `HSK-06` | INTEROP | DRep's derived Ord puts the key hash FIRST — the exact inverse of Credential's, which the same value is otherwise interchangeable with | SPEC_ONLY |
| `HSK-09` | INTEROP | The STS interpreter never short-circuits — a failing rule still produces state, and that state is threaded into the next rule's environment | SPEC_ONLY |
| `HSK-10` | INTEROP | Predicate failures come out reverse-chronologically inside a rule and chronologically across a trans boundary | SPEC_ONLY |
| `HSK-17` | INTEROP | merge in the Plutus script collector reverses both the script list and the error list | SPEC_ONLY |
| `HSK-18` | INTEROP | PVCannotFollowPPUP reports whichever illegal proposal Data.Foldable.find reaches first — ascending genesis-key-hash order | SPEC_ONLY |
| `HSK-19` | INTEROP | the compact MaryValue layout assigns policy offsets in ASCENDING order and asset-name offsets in DESCENDING order | SPEC_ONLY |
| `HSK-22` | INTEROP | ApplyTxError newtype-derives Semigroup from NonEmpty, so combining two rejections concatenates the failure lists | SPEC_ONLY |
| `HSK-30` | INTEROP | mapM in the Either monad short-circuits, so only the FIRST redeemer-pointer context error is reported — and "first" is Ord (PlutusPurpose AsIx era), not wire order | SPEC_ONLY |
| `MEM-09` | INTEROP | Wire size (txWireSize) and in-block/mempool-capacity size (txMeasurePhase1) are two different formulas | SPEC_ONLY |
| `MEM-12` | INTEROP | MempoolTimeoutConfig — soft/hard/capacity validation-time DoS defence, mainnet defaults 1s / 1.5s / 5s | SPEC_ONLY |
| `MEM-13` | INTEROP | Only Conway *consensus* builds the soft-timeout error, so outside Conway a slow transaction is admitted rather than rejected — a live upstream TODO, not a rule to pin | SPEC_ONLY |
| `MEM-14` | INTEROP | Hard-timeout with no representable soft-error kills the local client's connection via an exception, not a clean SubmitFail | SPEC_ONLY |
| `MEM-20` | INTEROP | Add-fairness is a two-tier FIFO: local clients get weight 1/(M+1), all remote peers *combined* also get 1/(M+1) | SPEC_ONLY |
| `MEM-24` | INTEROP | The P2P inbound TxSubmission path *does* pre-filter already-known txs via mempoolHasTx, before calling addTx — asymmetric with the local-client path (MEM-23) | SPEC_ONLY |
| `MEM-26` | INTEROP | SubmitFail carries the raw, era-specific ApplyTxErr verbatim — its CBOR encoding *is* the client contract | SPEC_ONLY |
| `MEM-31` | INTEROP | A self-forged block later found invalid on adoption causes *every* tx it contained to be force-removed from the mempool, unconditionally | SPEC_ONLY |
| `MEM-32` | INTEROP | A tx from the wrong era is rejected at the mempool/HFC layer (HardForkApplyTxErrWrongEra), before any era-specific ledger rule runs | SPEC_ONLY |
| `MEM-39` | INTEROP | Three rejections are built by *consensus*, not the ledger, and arrive as one-element failure lists | SPEC_ONLY |
| `MEM-44` | INTEROP | What a peer actually receives is the hard-fork envelope on top of the era's txWireSize — plus 2 bytes, or 3 above era index 23 | SPEC_ONLY |
| `NET-01` | INTEROP | Mux SDU header is 8 bytes big-endian; bit 15 is the *sender's* role, not the protocol's | SPEC_ONLY |
| `NET-02` | INTEROP | A zero-length SDU is a hard decode error ("short SDU") | SPEC_ONLY |
| `NET-03` | INTEROP | Maximum SDU payload is 12288 bytes on TCP, 24576 on a Windows named pipe | SPEC_ONLY |
| `NET-04` | INTEROP | SDU read timeout is 30 s but is *not* applied to the first header byte | SPEC_ONLY |
| `NET-05` | INTEROP | An SDU for a mini-protocol number that was not negotiated kills the connection | SPEC_ONLY |
| `NET-06` | INTEROP | Exceeding a mini-protocol's ingress queue limit kills the connection, not just the protocol | SPEC_ONLY |
| `NET-07` | INTEROP | NodeToNode version numbers are exactly 14, 15, 16 — and 16 is not advertised by default | SPEC_ONLY |
| `NET-08` | INTEROP | NodeToClient version numbers have bit 15 set: 16→32784 … 23→32791 | SPEC_ONLY |
| `NET-09` | INTEROP | NtN VersionData gains a 5th field at v16 only; sending 4 fields at v16 (or 5 at v15) is a decode error | SPEC_ONLY |
| `NET-10` | INTEROP | initiatorOnlyDiffusionMode is a bool where true means initiator-only, and negotiation takes the min | SPEC_ONLY |
| `NET-11` | INTEROP | Version negotiation is "greatest common key", and the *client* also validates the server's choice | SPEC_ONLY |
| `NET-12` | INTEROP | Handshake message tags: Propose=0(len2), Accept=1(len3), Refuse=2(len2), QueryReply=3(len2) | SPEC_ONLY |
| `NET-13` | INTEROP | versionTable must be a definite-length map with strictly ascending keys; unknown keys are skipped silently | SPEC_ONLY |
| `NET-14` | INTEROP | Handshake byte limit 5760 on both suites; the 10 s per-state time limit is NtN only | SPEC_ONLY |
| `NET-15` | INTEROP | Query mode: set query=true, get MsgQueryReply, and the connection is then torn down after 20 s | SPEC_ONLY |
| `NET-16` | INTEROP | Refusal reasons: 0=VersionMismatch(list), 1=HandshakeDecodeError, 2=Refused | SPEC_ONLY |
| `NET-17` | INTEROP | Mini-protocol IDs: handshake 0, chain-sync 2, block-fetch 3, tx-submission2 4; NtC uses 5/6/7/9; keep-alive 8, peer-sharing 10 | SPEC_ONLY |
| `NET-18` | INTEROP | Responder mini-protocols are StartOnDemand; keep-alive is StartOnDemandAny | SPEC_ONLY |
| `NET-19` | INTEROP | ChainSync message tags and list lengths (agency-sensitive) | SPEC_ONLY |
| `NET-20` | INTEROP | MsgFindIntersect encodes an empty point list definite (0x80) and a non-empty list indefinite (0x9f…0xff) | SPEC_ONLY |
| `NET-24` | INTEROP | ChainSync per-state limits: 65535 bytes everywhere; MsgAwaitReply state has a randomised 601–911 s timeout | SPEC_ONLY |
| `NET-25` | INTEROP | BlockFetch tags and the BFStreaming self-loop | SPEC_ONLY |
| `NET-26` | INTEROP | BlockFetch byte limits differ by state: 65535 idle/busy, 2 500 000 streaming; timeouts none/60/60 | SPEC_ONLY |
| `NET-27` | INTEROP | TxSubmission2 is inverted — the *receiver* has agency in StIdle and pulls | SPEC_ONLY |
| `NET-28` | INTEROP | MsgInit is tag 6, out of sequence with the rest | SPEC_ONLY |
| `NET-29` | INTEROP | TxSubmission2 list encodings are always indefinite and the decoder rejects definite | SPEC_ONLY |
| `NET-30` | INTEROP | TxIdAndSize is [txId, uint32] inside a definite 2-element array; the size is consensus' txWireSize and is checked fuzzily, ±32 bytes | SPEC_ONLY |
| `NET-31` | INTEROP | The responder must alternate blocking/non-blocking exactly according to the outstanding FIFO | SPEC_ONLY |
| `NET-32` | INTEROP | The inbound side also enforces invariants on the outbound side | SPEC_ONLY |
| `NET-33` | INTEROP | TxSubmission2 limits: blocking states have no timeout, non-blocking 10 s; ids/txs states allow 2.5 MB | SPEC_ONLY |
| `NET-34` | INTEROP | MsgDone in TxSubmission2 is only legal from StTxIds StBlocking | SPEC_ONLY |
| `NET-35` | INTEROP | KeepAlive: 16-bit cookie, tags 0/1/2, and a cookie mismatch is a fatal error | SPEC_ONLY |
| `NET-36` | INTEROP | PeerSharing: MsgShareRequest is a word8 cap and returning more peers than asked is a protocol violation | SPEC_ONLY |
| `NET-37` | INTEROP | The PeerSharing IPv4 word is a host-order HostAddress — a little-endian node sends the dotted quad reversed; the IPv6 words are endianness-independent | SPEC_ONLY |
| `NET-38` | INTEROP | LocalStateQuery MsgAcquire/MsgReAcquire have three encodings each; immutable-tip needs NtC ≥ 16 | SPEC_ONLY |
| `NET-39` | INTEROP | LocalStateQuery agency: the client holds agency in StAcquired | SPEC_ONLY |
| `NET-40` | INTEROP | The query payload is a doubly-versioned envelope: top-level Query tag, then HFC QueryIfCurrent, then the era | SPEC_ONLY |
| `NET-41` | INTEROP | LocalTxSubmission is 4 messages; the rejection reason is an opaque era-dispatched CBOR term, not an int | SPEC_ONLY |
| `NET-42` | INTEROP | LocalTxMonitor reuses tag 1 for both MsgAcquire and MsgAwaitAcquire, and tag 4 is unused | SPEC_ONLY |
| `NET-43` | INTEROP | Byte-limit accounting is per *message*, counted over the chunks fed to the decoder | SPEC_ONLY |
| `NET-44` | INTEROP | Timeouts are measured from entering the state, and cover receive and decode | SPEC_ONLY |
| `NET-46` | INTEROP | MsgRollForward is legal from both StNext sub-states, MsgAwaitReply from only one | SPEC_ONLY |
| `NET-47` | INTEROP | Connection lifecycle timeouts you must respect: 60 s TIME-WAIT, 5 s protocol-idle (2 s local) | SPEC_ONLY |
| `NET-48` | INTEROP | MsgReplyVersions (simultaneous open) makes *both* sides choose, and a refusal there is silent | SPEC_ONLY |
| `NET-49` | INTEROP | The peer's keep-alive responder starts on any on-demand traffic and then holds a 97 s deadline — open ChainSync and you have 97 s to send MsgKeepAlive | SPEC_ONLY |
| `NET-52` | INTEROP | The announced transaction size is computed and re-checked with the *same* consensus function on both sides | SPEC_ONLY |
| `NET-53` | INTEROP | The node-to-client handshake has no protocol-level time limit at all | SPEC_ONLY |
| `NET-54` | INTEROP | MsgQueryReply requires a successful negotiation first — a version or magic mismatch yields MsgRefuse even with query = true | SPEC_ONLY |
| `NET-55` | INTEROP | MsgAcceptVersion naming a version the client cannot decode is a decoder fail — a bare close, not a MsgRefuse | SPEC_ONLY |
| `NET-56` | INTEROP | The ChainSync StIdle timeout is enforced by the server against an idle client, and is operator-configurable | SPEC_ONLY |
| `NET-57` | INTEROP | MsgReplyGetMeasures pairs are [size, capacity] — the reverse of MsgReplyGetSizes | SPEC_ONLY |
| `NET-60` | INTEROP | PeerSharing's peerAddresses list is 80 when empty and indefinite otherwise, and the decoder accepts both forms | SPEC_ONLY |
| `NET-61` | INTEROP | ProtocolErrorRequestedTooManyTxids is computed on the pre-ack outstanding count | SPEC_ONLY |
| `PRA-35` | INTEROP | Validation order differs between TPraos and Praos — the error a peer sees is not the same | [GROUND_TRUTH_PENDING](vectors/praos/PRA-35.json) |
| `PRA-41` | INTEROP | verifyHeaderIntegrity is a weaker check than header validation — it must not be used as validation | [GROUND_TRUTH_PENDING](vectors/praos/PRA-41.json) |
| `PRA-43` | INTEROP | PraosState and TPraosState CBOR layouts (needed for chain-dep-state snapshots) | [VERIFIED](vectors/praos/PRA-43.json) |
| `PRA-49` | INTEROP | An unknown opcert issuer is an *accumulating* failure in TPraos and a *throwing* one in Praos | [GROUND_TRUTH_PENDING](vectors/praos/PRA-49.json) |
| `PRA-50` | INTEROP | praosStatePreviousEpochNonce is a Praos-only state field that never feeds the epoch nonce | [GROUND_TRUTH_PENDING](vectors/praos/PRA-50.json) |
| `RUL-08` | INTEROP | A validity interval whose lower bound exceeds its upper bound is not a structural error — it is simply unsatisfiable, and the degenerate empty interval [n, n) rejects at every slot | SPEC_ONLY |
| `RUL-100` | INTEROP | UTXO predicate-failure CBOR tags shift +1 at Conway and −1 again at Dijkstra, with a hole at Dijkstra tag 8 | SPEC_ONLY |
| `RUL-101` | INTEROP | Dijkstra flips every Mismatch from group-spliced to nested while keeping the tag | SPEC_ONLY |
| `RUL-102` | INTEROP | DijkstraLedgerPredFailure reuses Conway tag 2 for a different rule and drops three Conway constructors | SPEC_ONLY |
| `RUL-103` | INTEROP | Predicate-failure tag spaces have holes, and seven types have no tag 0 at all | SPEC_ONLY |
| `RUL-104` | INTEROP | Dijkstra BBODY reuses Conway tag 5 for a different constructor with different arity | SPEC_ONLY |
| `RUL-108` | INTEROP | ExUnits gained a version-branched decoder at Dijkstra | SPEC_ONLY |
| `RUL-42` | INTEROP | PPViewHashesDontMatch becomes ScriptIntegrityHashMismatch at exactly pv 11 — same predicate, different constructor and payload | SPEC_ONLY |
| `RUL-83` | INTEROP | Predicates almost never short-circuit, so a transaction on one boundary is routinely rejected for a *second*, unexpected reason — with three exceptions that suppress whole blocks of checks | SPEC_ONLY |
| `RUL-85` | INTEROP | runTestOnSignal checks are skipped on mempool re-application, so a boundary probe replayed from a block can pass a check that a freshly-submitted transaction fails | SPEC_ONLY |
| `RUL-88` | INTEROP | Conway's mempool failure payload is Haskell show output — the only place a derived Show instance reaches the wire | SPEC_ONLY |
| `RUL-97` | INTEROP | Alonzo runs PPUP after script evaluation; Babbage runs it before — the same transaction yields two failures in one era and one in the other | SPEC_ONLY |
| `RUL-98` | INTEROP | Plutus evaluation is itself lblStatic, so ValidationTagMismatch and all script execution are skipped on mempool re-application | SPEC_ONLY |
| `RUL-99` | INTEROP | Shelley, Allegra and Mary UTXO have no static predicates at all — the static set first appears in Alonzo | SPEC_ONLY |
| `RWD-02` | INTEROP | Ord Reward ignores the amount, so a Set Reward deduplicates by (type, pool) and set-union silently drops entries | SPEC_ONLY |
| `RWD-15` | INTEROP | Script-hash staking credentials earned no member rewards before protocol version 5 (switch since deleted) | SPEC_ONLY |
| `RWD-29` | INTEROP | The pulse schedule does not affect the result, but neverpulsed changes the emitted events | SPEC_ONLY |
| `RWD-32` | INTEROP | blocksMade is keyed by the raw block-issuer key coerced to a pool hash — genesis delegates land in the same map | SPEC_ONLY |
| `RWD-43` | INTEROP | Likelihood/LogWeight use 32-bit Float, applyDecay multiplies by the Float constant 0.9, and <> normalises by subtracting the minimum | SPEC_ONLY |
| `RWD-44` | INTEROP | leaderProbability for the likelihood uses sigma over TOTAL stake, not the active-stake ratio used for actual leader election | SPEC_ONLY |
| `RWD-50` | INTEROP | mark/markPoolDistr are deliberately LAZY and are forced only by TICK, never by TICKF | SPEC_ONLY |
| `SCR-07` | INTEROP | the "hash mismatch" predicate failure changes constructor at PV11 | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-07.json) |
| `SCR-35` | INTEROP | PlutusPurpose CBOR group tags are fixed and shared between the redeemer key and the failure encodings | [VERIFIED](vectors/scripts/SCR-35.json) |
| `SCR-47` | INTEROP | the IsValid field is optional in the transaction CBOR (3- or 4-element record), and excluded from the size computation | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-47.json) |
| `SCR-62` | INTEROP | Conway renumbers every UTXOW predicate failure, and flattens the Alonzo/Babbage nesting | [GROUND_TRUTH_PENDING](vectors/scripts/SCR-62.json) |
| `SEL-25` | INTEROP | AnnTip is (slotNo, blockNo, tipInfo) in memory but [slotNo, hash, blockNo] on the wire | SPEC_ONLY |
| `SEL-32` | INTEROP | safeFromTip values, and safeBeforeEpoch no longer exists (but its CBOR does) | SPEC_ONLY |
| `SEL-34` | INTEROP | Summary decoding truncates to the number of eras the client knows about | SPEC_ONLY |
| `SEL-35` | INTEROP | Bound gained a fourth field (boundNextPerasRound); its decoder accepts 3 or 4 elements | SPEC_ONLY |
| `SEL-44` | INTEROP | There are two era-index numberings on the wire, and they differ | SPEC_ONLY |
| `SEL-45` | INTEROP | Shelley-era payloads are CBOR-in-CBOR (tag 24 byte string); Byron is not | SPEC_ONLY |
| `SEL-46` | INTEROP | HardForkNodeToNodeDisabled removes the era envelope entirely — and *throws* for non-first-era values | SPEC_ONLY |
| `SEL-47` | INTEROP | HardForkState (telescope) is encoded as a CBOR list whose length encodes the current era index | SPEC_ONLY |
| `SEL-48` | INTEROP | NestedCtxt framing: reconstructPrefixLen = 2 for Cardano, and byte 1 is the tag | SPEC_ONLY |
| `STO-01` | INTEROP | Chunk/index file naming is a 5-digit zero-padded decimal, unbounded above 99999 | SPEC_ONLY |
| `STO-02` | INTEROP | Primary index (.primary) file format: 1-byte version + Word32BE offsets, first offset always 0 | SPEC_ONLY |
| `STO-03` | INTEROP | Secondary index (.secondary) entry byte layout | SPEC_ONLY |
| `STO-04` | INTEROP | EBB occupies RelativeSlot 0; every regular block's relative slot is shifted by +1 within an EBB-capable chunk | SPEC_ONLY |
| `STO-11` | INTEROP | ChunkSize is the Byron epoch size 10·k read from the network's Byron genesis, frozen for the whole chain independent of later eras' epoch length | SPEC_ONLY |
| `STO-12` | INTEROP | Only one EBB is permitted per chunk and it must be the first entry in the secondary index file | SPEC_ONLY |
| `STO-13` | INTEROP | Secondary-index headerHash width is not fixed by the Storage layer — it's ConvertRawHash-defined and asserted, not hardcoded | SPEC_ONLY |
| `STO-14` | INTEROP | headerOffset/headerSize are Word16 — a hard 65,535-byte ceiling on block header size for the ImmutableDB/VolatileDB on-disk format | SPEC_ONLY |
| `STO-15` | INTEROP | VolatileDB blob file naming: blocks-<N>.dat, unpadded decimal (unlike ImmutableDB's zero-padded chunk naming) | SPEC_ONLY |
| `STO-16` | INTEROP | VolatileDB blob files have no per-block framing/header record at all — pure concatenated block CBOR | SPEC_ONLY |
| `STO-23` | INTEROP | Ledger snapshot legacy detection: a plain *file* (not a directory) at the snapshot path means an old-format monolithic snapshot, and it is refused, not migrated | SPEC_ONLY |
| `STO-24` | INTEROP | Ledger state file CBOR envelope is version-tagged, with an explicit backward-compatible decoder for the pre-versioning 3-tuple format | SPEC_ONLY |
| `STO-25` | INTEROP | Ledger snapshot meta.checksum is crcOfConcat(state-CRC, tables-CRC) — CRC-32 of the decimal ASCII concatenation of the two CRC values, not a byte-concatenation hash or a proper CRC-combine | [VERIFIED](vectors/storage/STO-25.json) |
| `STO-31` | INTEROP | SnapshotBackend metadata tag still accepts legacy "utxohd-lmdb" even though the LMDB/V1 backend code has been removed from this tree | SPEC_ONLY |
| `STO-39` | INTEROP | REFUTED — the [depIx, bytes]-versus-bare-#6.24 envelope is the node-to-node ChainSync header format, not an on-disk format; on disk a header is only a byte sub-range, and headerOffset = 3 for every Cardano era | SPEC_ONLY |
| `STO-41` | INTEROP | The ChainDB root directory carries three marker files — protocolMagicId (ASCII decimal), clean, lock — and four fixed sub-directory names | SPEC_ONLY |
| `STO-43` | INTEROP | Ledger snapshot directory-name grammar: <decimal>[_<suffix>], split on the first underscore, non-numeric prefixes silently ignored | SPEC_ONLY |
| `STO-44` | INTEROP | The snapshot tables file is CBOR [<era-dispatched map>] and is not self-describing — decoding it requires the already-decoded state file as a hint | SPEC_ONLY |
| `UTX-01` | INTEROP | STS rules never short-circuit — every predicate in a rule is evaluated | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-01.json) |
| `UTX-02` | INTEROP | The predicate-failure list is in reverse execution order, and sub-rule failures are re-reversed | [VERIFIED](vectors/utxo/UTX-02.json) |
| `UTX-05` | INTEROP | Mempool re-application skips every runTestOnSignal ("static") check | SPEC_ONLY |
| `UTX-06` | INTEROP | Shelley UTXO check order — a tx with several defects fails for a *specific* reason set | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-06.json) |
| `UTX-13` | INTEROP | Mary/Allegra OutputTooSmallUTxO uses pointwise (<) in the current source, so any multi-asset output escapes the min-UTxO check — but mainnet's Mary ran the strict form | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-13.json) |
| `UTX-17` | INTEROP | TooManyCollateralInputs is absent from the *current* Alonzo rule — but it was enforced for the whole of mainnet's Alonzo era | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-17.json) |
| `UTX-29` | INTEROP | Alonzo runs PPUP after script evaluation; Babbage+ runs it before | SPEC_ONLY |
| `UTX-30` | INTEROP | Alonzo filters BadTranslation out of CollectErrors; Babbage+ does not | SPEC_ONLY |
| `UTX-38` | INTEROP | PPViewHashesDontMatch becomes ScriptIntegrityHashMismatch at Conway pv 11 | [VERIFIED](vectors/utxo/UTX-38.json) |
| `UTX-61` | INTEROP | Native-script validation is static in Alonzo and non-static from Babbage | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-61.json) |
| `UTX-62` | INTEROP | Dijkstra's own checks are split between static and non-static | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-62.json) |
| `ADR-47` | COSMETIC | Credential CBOR encoding is explicitly documented as UNVERSIONED (needed for node-to-client compat) — with a PV-12 internal decoder-combinator swap that appears wire-format-preserving | [GROUND_TRUTH_PENDING](vectors/address/ADR-47.json) |
| `ADV-L-14` | COSMETIC | certificates, votes and proposals per transaction are uncapped, and indexedGovProps uses succ on a Word16 | SPEC_ONLY |
| `ADV-L-26` | COSMETIC | the block body's size is obtained by re-serialising the whole body, before the hash check | SPEC_ONLY |
| `ADV-L-39` | COSMETIC | the Plutus evaluator is out of scope for this sweep, and the sweep does not say so — UNVERIFIED, scope note | SPEC_ONLY |
| `ADV-N-13` | COSMETIC | The ChainDB addBlock queue is 10 entries node-wide and the fetch client blocks on it while holding in-flight budget | SPEC_ONLY |
| `ADV-N-16` | COSMETIC | The invalid-block cache is a plain Map bounded only by the GC slot horizon | SPEC_ONLY |
| `ADV-N-19` | COSMETIC | The PeerSharing server has no rate limit and sorts its whole share set per request | SPEC_ONLY |
| `ADV-N-29` | COSMETIC | The handshake holds an unauthenticated connection for 20 s in query mode, and the node-to-client handshake has no time limit at all | SPEC_ONLY |
| `ADV-N-31` | COSMETIC | Header validation does the expensive signature work before the cheapest rejecting check | SPEC_ONLY |
| `ADV-N-32` | COSMETIC | Mempool revalidation is capped at syncDeltaCap = 256 over syncMaxIters = 8, and the bulk of it runs off the state lock | SPEC_ONLY |
| `ADV-N-37` | COSMETIC | maxInFlightReqsPerPeer is the per-peer BlockFetch bound and is never stated | SPEC_ONLY |
| `ADV-N-39` | COSMETIC | This sweep does not distinguish inbound-reachable from hot-peer-reachable | SPEC_ONLY |
| `BND-55` | COSMETIC | Sparse-map keys, sum tags and KESPeriod are Word — the platform word, not a fixed 64-bit type | SPEC_ONLY |
| `CBOR-50` | COSMETIC | decodeVector chunks allocation to avoid a length-driven DoS | SPEC_ONLY |
| `CBOR-57` | COSMETIC | UTCTime is a 3-element [year, dayOfYear, picoseconds] record | SPEC_ONLY |
| `CBOR-68` | COSMETIC | Aux-data key 1 (native scripts) APPENDS instead of replacing | SPEC_ONLY |
| `CFG-11` | COSMETIC | Default ledger-snapshot interval is 40 × securityParam slots, resolved dynamically — not a fixed slot count | SPEC_ONLY |
| `CFG-18` | COSMETIC | MaxKnownMajorProtocolVersion and MinNodeVersion are present in every shipped config file but are completely unparsed and have zero effect | SPEC_ONLY |
| `CFG-20` | COSMETIC | ForkPolicy is a deprecated alias for ResponderCoreAffinityPolicy, and the deprecated key wins when both are present | SPEC_ONLY |
| `FEE-11` | COSMETIC | MultiAsset equality treats a stored zero as equal to "absent" — but Val.size counts it as a real entry | SPEC_ONLY |
| `FEE-27` | COSMETIC | CompactForm Coin addition/subtraction silently wraps on Word64 overflow/underflow — no bounds checking | SPEC_ONLY |
| `FEE-43` | COSMETIC | maxCollateralInputs is checked with inclusive <= against a Word16-typed parameter; the input count is a Set TxIn size, so no duplicate-input trap exists here | SPEC_ONLY |
| `FEE-44` | COSMETIC | MultiAsset's canonical-map pointwise equality has an asymmetric recursion bug: a non-canonical zero entry is treated inconsistently depending on which side of the comparison it's on | SPEC_ONLY |
| `HFK-21` | COSMETIC | Shelley→Allegra and Allegra→Mary make *zero* changes to PParams — proven by the generic coerce default translation instance, which only type-checks when the underlying HKD record layout is identical | SPEC_ONLY |
| `HFK-27` | COSMETIC | upgradeAlonzoTxOut/upgradeTxOut always set the new referenceScript field to SNothing when translating Alonzo→Babbage TxOuts — no data is invented | SPEC_ONLY |
| `HFK-58` | COSMETIC | Byron's kUpdateStabilityParam haddock says "double the security param"; the code multiplies by four | SPEC_ONLY |
| `HIS-05` | COSMETIC | Shelley-era transaction metadata has no 64-byte size limit — the CDDL said otherwise for six years, and the gate that enforces this moved from a rule into a decoder | SPEC_ONLY |
| `HIS-09` | COSMETIC | At protocol version 2 a credential earning both a leader and a member reward keeps the leader reward — and the only surviving comment says the opposite | SPEC_ONLY |
| `HIS-25` | COSMETIC | The isSelfIssued chain-selection tiebreaker existed from Shelley to Alonzo and was removed from the chain order unconditionally | SPEC_ONLY |
| `HIS-39` | COSMETIC | The era ⇄ protocol-major map was asserted with no source, and the search boundary excluded the repository that holds the answer | SPEC_ONLY |
| `MEM-02` | COSMETIC | Genesis edge case — slot used before any block exists | SPEC_ONLY |
| `MEM-06` | COSMETIC | getCapacity (client-visible) excludes the mempoolTimeoutCapacity dimension | SPEC_ONLY |
| `MEM-15` | COSMETIC | mempoolTimeoutCapacity deliberately admits one tx above its stated budget | SPEC_ONLY |
| `MEM-16` | COSMETIC | Sync revalidates off the state lock, holding it only for a bounded residual reapply (syncDeltaCap=256, syncMaxIters=8) | SPEC_ONLY |
| `MEM-17` | COSMETIC | A sync is retried (never merged) if the tip moves again or a tx is force-removed while it was working off-lock | SPEC_ONLY |
| `MEM-18` | COSMETIC | Committed mempool state after a double-buffered sync is guaranteed byte-identical to a naive full-under-lock revalidation | SPEC_ONLY |
| `MEM-19` | COSMETIC | The mempool holds its own dedicated ReadOnlyForker, refreshed only by the sync, not reacquired per-validation | SPEC_ONLY |
| `MEM-25` | COSMETIC | TxId is computed once at GenTx/Validated construction time and cached, never recomputed on the hot path | SPEC_ONLY |
| `MEM-27` | COSMETIC | checkShouldForge always evolves the KES key every slot, *before* checking leadership | SPEC_ONLY |
| `MEM-30` | COSMETIC | A chain tip already in the *future* relative to the slot we're forging for causes an unconditional refusal to forge | SPEC_ONLY |
| `MEM-33` | COSMETIC | TxSizeInBytes no longer exists in this codebase's source — the abstraction is TxMeasure/ByteSize32/TxMeasurePhase{1,2}Metrics | SPEC_ONLY |
| `MEM-34` | COSMETIC | Byron's block-size safety margin is a single constant subtracted from the whole block, and Byron has *no* per-tx in-block addend at all — the +2 belongs to the wire size | SPEC_ONLY |
| `MEM-37` | COSMETIC | Forging is refused outright when the wall-clock slot is past the ledger-view forecast horizon | SPEC_ONLY |
| `MEM-40` | COSMETIC | The forging thread places no bound on the cumulative validation time it puts in a block, despite a doc comment implying one | SPEC_ONLY |
| `MEM-42` | COSMETIC | removeTxsEvenIfValid reapplies the survivors against the *post-mempool* non-UTxO state, at the cached slot | SPEC_ONLY |
| `MEM-43` | COSMETIC | isCapacity is computed from the post-reapply state, contradicting the invariant its own Haddock states | SPEC_ONLY |
| `NET-45` | COSMETIC | PeerSharing (message and address), handshake refuseReason, and LocalTxMonitor's MsgReplyGetSizes inner list ignore a list length; every other decoder matches on (state, key, len) | SPEC_ONLY |
| `NET-59` | COSMETIC | Unrecognised handshake version keys bypass the ordering check entirely | SPEC_ONLY |
| `NET-62` | COSMETIC | An empty blocking MsgReplyTxIds fails in the codec, so it is a DecoderFailure, not a ProtocolError | SPEC_ONLY |
| `PRA-40` | COSMETIC | praosCheckCanForge only checks the start period, never the end | [GROUND_TRUTH_PENDING](vectors/praos/PRA-40.json) |
| `PRA-52` | COSMETIC | checkLeaderNatValue has a degenerate certNat == certNatMax branch that does not use fromRational | [VERIFIED](vectors/praos/PRA-52.json) |
| `RUL-09` | COSMETIC | OutsideForecast fires only when the transaction has at least one redeemer *and* an SJust invalidHereafter; the epoch info is linearly extended first | SPEC_ONLY |
| `RUL-105` | COSMETIC | error "Impossible" translations exist outside SUBUTXO — the only points where an implementation choice is enforced by a crash | SPEC_ONLY |
| `RUL-111` | COSMETIC | Four summary-table rows attribute claims to evidence blocks that do not contain them | SPEC_ONLY |
| `RUL-112` | COSMETIC | The Count section contradicted its own tables, and three of the counted UNVERIFIED items are now settled | SPEC_ONLY |
| `RUL-113` | COSMETIC | Every Verified line in the first pass was a provenance note, not a verification verdict | SPEC_ONLY |
| `RWD-18` | COSMETIC | poolRelativePledge uses raw % while its neighbours use the zero-guarded %? | SPEC_ONLY |
| `SCR-31` | COSMETIC | TxInfo is memoised per language per transaction, but the *script purpose* is per script | SPEC_ONLY |
| `SEL-14` | COSMETIC | compareHeadBlockNo on fragments is knowingly wrong for EBBs | SPEC_ONLY |
| `SEL-67` | COSMETIC | The "strict upper bound" comment in Qry.hs is stale — implement the code, not the comment | SPEC_ONLY |
| `STO-17` | COSMETIC | VolatileDB garbage collection deletes whole files, gated by the *maximum* slot in the file, never a per-block decision | SPEC_ONLY |
| `STO-19` | COSMETIC | maxBlocksPerFile/"file is full" is counted by the number of *unique block hashes*, not by write count or byte size | SPEC_ONLY |
| `STO-30` | COSMETIC | Suffixed ("named") snapshots are permanent — exempt from both interval-based trimming and automatic deletion on load failure | SPEC_ONLY |
| `STO-40` | COSMETIC | Storage-layer Tip is *not* an on-disk structure, but WithOrigin is — it is CBOR [] / [x], and it is live in the current state file, not only in the dead legacy field | SPEC_ONLY |
| `UTX-03` | COSMETIC | Multiple transitionRules are a disjunction; a success discards all other rules' failures | SPEC_ONLY |
| `UTX-59` | COSMETIC | The UTXO rule's assertions are compiled out by default and must not be treated as validation | SPEC_ONLY |
| `UTX-63` | COSMETIC | whenFailureFree is also used outside UTXOS — the Conway/Dijkstra MEMPOOL rule uses it | [GROUND_TRUTH_PENDING](vectors/utxo/UTX-63.json) |
| `UTX-67` | COSMETIC | Dijkstra's eraMaxLanguage is PlutusV3 even though DijkstraPlutusV4 exists | SPEC_ONLY |
| `ADR-38` | REFUTED | REFUTED — the KES period bound does NOT rest on a stripped Haskell assert; consensus and the ledger bound the evolution index t to [0, maxKESEvolutions) in the OCERT rule before verifyKES is ever called | SPEC_ONLY |
| `ADV-L-11` | REFUTED | computeDRepExpiry subtracts two Word64 epoch numbers with no underflow guard — but the invariant that prevents the underflow holds by construction | SPEC_ONLY |
| `CBOR-45` | REFUTED | REFUTED — decodeAnnSet does NOT decode witness-set scripts; it has no wire-type users at all | SPEC_ONLY |
| `CBOR-74` | REFUTED | Moved to the fees/value catalogue — Val.size is a min-UTxO rule concern, not serialisation | SPEC_ONLY |
| `CFG-16` | REFUTED | REFUTED — ConsensusMode does NOT accept "Genesis"/"Praos", and LowLevelGenesisOptions is NOT required in GenesisMode | SPEC_ONLY |
| `CFG-25` | REFUTED | REFUTED — the Shelley genesis epochLength ≥ 3k/f check is NOT executed by a release node; the node-level validator is dead code and the consensus-side call is a stripped assertion | SPEC_ONLY |
| `GOV-22` | REFUTED | DISPROVED — "a vote cast in the final legal epoch can never be counted" | SPEC_ONLY |
| `HFK-40` | REFUTED | REFUTED — readGenesisMaybe is dead code, and nothing pins the node's maximum protocol version to 8 when a Conway genesis file is absent | SPEC_ONLY |
| `HSK-08` | REFUTED | REFUTED — Alonzo does NOT accept a transaction whose Plutus context fails to translate; both AlonzoContextError constructors are pre-empted by phase-1 checks. Duplicate of SCR-46 | SPEC_ONLY |
| `MEM-23` | REFUTED | Consensus never dedups by TxId — but since Conway the *ledger's* MEMPOOL rule rejects a fully-spent resubmission with a dedicated ConwayMempoolFailure "All inputs are spent…" (Dijkstra: AllInputsAreSpent), and only Shelley–Babbage report a BadInputsUTxO-headed list | SPEC_ONLY |
| `ADR-45` | FOLDED | Folded into ADR-44 | SPEC_ONLY |
| `CBOR-03` | FOLDED | Folded into CBOR-01 and CBOR-02 | SPEC_ONLY |
| `CBOR-73` | FOLDED | Folded into CBOR-32 | SPEC_ONLY |
| `CBOR-78` | FOLDED | Folded into CBOR-02 and CBOR-04 | SPEC_ONLY |
| `CFG-19` | FOLDED | Folded into CFG-35 | SPEC_ONLY |
| `CFG-45` | FOLDED | Covered by catalogue 09 | SPEC_ONLY |
| `CFG-46` | FOLDED | Covered by catalogue 07 | SPEC_ONLY |
| `FEE-33` | FOLDED | Folded into FEE-22 | SPEC_ONLY |
| `GOV-04` | FOLDED | Folded into GOV-02 | SPEC_ONLY |
| `GOV-11` | FOLDED | Folded into GOV-12 | SPEC_ONLY |
| `HFK-34` | FOLDED | Folded into HFK-03 | SPEC_ONLY |
| `HSK-12` | FOLDED | Folded into FEE-38 / UTX-16 / RUL-03 | SPEC_ONLY |
| `RWD-46` | FOLDED | Folded into PRA-02 | SPEC_ONLY |
| `SEL-40` | FOLDED | Folded into SEL-39 | SPEC_ONLY |
| `UTX-58` | FOLDED | Folded into UTX-14 | SPEC_ONLY |
