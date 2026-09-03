# Conformance catalogue

Behaviours of the Haskell Cardano node that a from-scratch implementation is
likely to get wrong, and the test vectors that pin them down.

This file is generated. Edit the catalogue under `catalogue/`, then run
`python3 conformance/tools/build_manifest.py`.

**484 findings** across 9 domains.

## By severity

| Severity | Count | Meaning |
|---|---:|---|
| CONSENSUS-CRITICAL | 255 | Getting this wrong forks the chain or rejects valid blocks. |
| VALIDITY | 133 | A transaction or block is wrongly accepted or rejected. |
| INTEROP | 85 | Peers, clients or operator tooling break; the chain does not fork. |
| COSMETIC | 10 | Observable but harmless divergence. |
| UNSPECIFIED | 1 | Severity not stated in the catalogue entry. |

## By vector status

| Status | Count |
|---|---:|
| SPEC_ONLY | 482 |
| VERIFIED | 2 |

See `VECTORS.md` for what each status means.

## Domains

| Domain | Catalogue | Findings | Consensus-critical |
|---|---|---:|---:|
| `address` | [Addresses, hashes, key encodings](catalogue/07-address-crypto-encodings.md) | 47 | 28 |
| `cbor` | [CBOR serialisation and hashing](catalogue/01-cbor-serialisation.md) | 78 | 31 |
| `fees` | [Fees, value arithmetic, deposits](catalogue/02-fees-value-arithmetic.md) | 45 | 24 |
| `governance` | [Conway/Dijkstra governance](catalogue/04-conway-governance.md) | 58 | 33 |
| `hardfork` | [Era translation and hard fork](catalogue/08-era-translation-hardfork.md) | 46 | 25 |
| `network` | [Node-to-node/client mini-protocols](catalogue/13-network-mini-protocols.md) | 48 | 8 |
| `rewards` | [Rewards, staking, epoch boundary](catalogue/03-rewards-epoch-boundary.md) | 50 | 37 |
| `scripts` | [Plutus/ledger script integration](catalogue/05-plutus-ledger-integration.md) | 52 | 37 |
| `utxo` | [UTxO, witness and certificate rules](catalogue/06-utxo-witness-rules.md) | 60 | 32 |

## Consensus-critical findings

Every finding whose failure mode is a chain fork or a wrongly rejected block.

### Addresses, hashes, key encodings

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `ADR-01` | Full Shelley address header byte table — 16 valid non-Byron/non-account values; bits 1-3 of the low nibble MUST be zero (not "reserved for future networks" as CDDL prose implies) | all Shelley-onward eras | SPEC_ONLY |
| `ADR-02` | Byron-address detection requires an EXACT full-byte match to 0x82 (the CBOR "array of length 2" byte) — not a "top-nibble = 1000" pattern match | all eras (Byron/Shelley disambiguation happens on every A... | SPEC_ONLY |
| `ADR-03` | TWO separate address decoders exist with opposite strictness defaults — decodeAddr/decodeAddrEither (always strict, used for JSON/hex/off-chain contexts) versus the DecCBOR Addr instance / fromCborBothAddr (protocol-version-gated leniency, used for actual on-chain bytes) | all eras | SPEC_ONLY |
| `ADR-04` | Three-tier protocol-version-gated address decoder leniency: PV<7 fully lenient, PV 7-8 (Babbage) partially lenient, PV>=9 (Conway+) fully strict | Shelley era through Conway era boundary (PV 2 through PV 9+) | SPEC_ONLY |
| `ADR-05` | Pointer varint encoding — base-128, MSB-continuation-bit, big-endian (most-significant 7-bit group first) | all eras (pointer/StakeRefPtr addresses) | SPEC_ONLY |
| `ADR-07` | TxIx and CertIx are 16-bit (Word16-backed); SlotNo32 (the pointer's slot field) is 32-bit — resolves the "16-bit or 64-bit" question directly, with an explicit in-source rationale | all eras | SPEC_ONLY |
| `ADR-08` | mkPtrNormalized clamps the ENTIRE Ptr to all-zero (SlotNo32 0, TxIx 0, CertIx 0) if ANY ONE of its three fields overflows its bound — not per-field truncation, not per-field rejection | Shelley through Babbage era pointer-address decoding (PV ... | SPEC_ONLY |
| `ADR-09` | CompactAddr's "preserves original bytes" invariant is BROKEN specifically for pointer (StakeRefPtr) addresses — always canonically re-serialized, discarding the original (possibly overlong or garbage-laden) wire bytes, regardless of protocol version | all eras, specifically any address with StakeRefPtr | SPEC_ONLY |
| `ADR-10` | AccountAddress (reward/withdrawal-map-key address) has an entirely SEPARATE decoder from Addr — always strict, never protocol-version-gated, exact 4-value header set | all eras | SPEC_ONLY |
| `ADR-15` | AddrAttributes CBOR map keys — 1=derivation path, 2=network magic; mainnet OMITS key 2 entirely | Byron era addresses (and Shelley+ BootstrapAddress) | SPEC_ONLY |
| `ADR-17` | AddressHash preimage = Blake2b-224(SHA3-256(canonical CBOR of (AddrType, AddrSpendingData, Attributes))) | Byron era; and any code deriving a Byron address root has... | SPEC_ONLY |
| `ADR-18` | bootstrapKeyHash reinterprets the 28-byte Byron root hash directly as a Shelley KeyHash (size coincidence, not a re-hash) | Shelley+ eras, wherever a bootstrap-address payment crede... | SPEC_ONLY |
| `ADR-22` | Two hash-size regimes: HASH = Blake2b-256 (32 bytes) for "everything", ADDRHASH = Blake2b-224 (28 bytes) for addresses/key-hashes | all eras | SPEC_ONLY |
| `ADR-24` | hashAnnotated / SafeToHash.originalBytes prepends NOTHING — no tag byte, no domain separator, no era marker | all eras, all SafeHash-based hash types | SPEC_ONLY |
| `ADR-25` | TxId = hash of the EXACT wire bytes of the TxBody (via cached Annotator bytes), NOT a canonical re-encoding | all eras (Shelley onward; Byron has its own hash — see AD... | SPEC_ONLY |
| `ADR-26` | hashKey (KeyHash) preimage = raw 32-byte Ed25519 verkey bytes, Blake2b-224, no prefix | all eras | SPEC_ONLY |
| `ADR-27` | ScriptIntegrityHash preimage is a hand-built concatenation (NOT a MemoBytes/wire-bytes hash) — empty datum set contributes ZERO bytes, not an empty-CBOR-encoding | Alonzo era onward, for any transaction with Plutus scripts | SPEC_ONLY |
| `ADR-28` | PlutusV1 "double-bagging" language-view encoding bug — deliberately preserved for ScriptIntegrityHash compatibility | Alonzo era onward, ONLY for PlutusV1 scripts (PlutusV2/V3... | SPEC_ONLY |
| `ADR-31` | Byron-to-Shelley TxId translation is a direct byte reinterpretation, not a recompute — confirms cross-era hash-space identity | the Byron/Shelley hard-fork boundary specifically | SPEC_ONLY |
| `ADR-33` | Ed25519 verification calls a real libsodium C library via FFI — and it is an zw3rk fork, not upstream jedisct1/libsodium (README is misleading) | all eras (every Ed25519 signature verification) | SPEC_ONLY |
| `ADR-34` | Ed25519 verkey/sigkey/signature sizes — sign-key on-disk format is the 32-byte SEED only, never the 64-byte libsodium expanded secret key | all eras | SPEC_ONLY |
| `ADR-35` | VRF fork is a SEPARATE branch from the DSIGN libsodium fork, and TWO VRF variants (draft-03 and draft-13 batch-compat) coexist with substantially different proof sizes | era/protocol-version-dependent (selection logic lives in ... | SPEC_ONLY |
| `ADR-36` | KES VerKey (public-key) derivation at each tree level = plain byte-concatenation hash, NO tag/index byte to distinguish left/right children | all eras (KES is used for block-issuer operational keys t... | SPEC_ONLY |
| `ADR-37` | KES Sum/CompactSum signature-size growth formulas — Sum6/Sum7 vs CompactSum6/7 differ substantially, and CompactSum reconstructs one child VerKey from the embedded child signature rather than storing it | all eras using KES (Shelley+); actual mainnet depth (Sum6... | SPEC_ONLY |
| `ADR-38` | KES base-case period bound check uses Haskell assert, which GHC strips in optimized builds — reference implementation may not actually enforce t < totalPeriodsKES at runtime in production | all eras using KES | SPEC_ONLY |
| `ADR-40` | Network = {Testnet, Mainnet} derives Enum giving Testnet=0, Mainnet=1 — matches the CIP-19 address-header network-id nibble | all eras | SPEC_ONLY |
| `ADR-41` | TxOut address network-id and withdrawal-account network-id are validated per-output/per-withdrawal in the Shelley UTXO rule, not just once globally | all eras from Shelley onward (inherited unchanged through... | SPEC_ONLY |
| `ADR-43` | Stake-pool reward-account network-id was UNVALIDATED before protocol version 5 — a genuine consensus-relevant hard-fork gate on pool registration certificates | Shelley era, protocol-version-gated (pvMajor pv > 4, i.e.... | SPEC_ONLY |

### CBOR serialisation and hashing

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `CBOR-01` | The 23-element threshold flips definite ↔ indefinite framing | all eras ≥ Shelley (PV ≥ 2), every Set, Map, Seq, StrictS... | SPEC_ONLY |
| `CBOR-02` | Set encoding has THREE regimes, and tag 258 is forbidden in the middle one | all Set fields, all eras | SPEC_ONLY |
| `CBOR-04` | Map duplicate-key handling changes at PV 2 and again at PV 9 | every Map/VMap/IntMap field, all eras | SPEC_ONLY |
| `CBOR-05` | Map keys are emitted in Haskell Ord order, NOT CBOR canonical order | every Map field, all eras | SPEC_ONLY |
| `CBOR-06` | Sparse (Keyed) maps are ALWAYS definite-length, and keys are NOT in ascending order | TxBody, TxWits, TxAuxData, PParamsUpdate, all eras | SPEC_ONLY |
| `CBOR-07` | TxBody field index table per era (which indices exist where) | all eras | SPEC_ONLY |
| `CBOR-13` | Block body hash (Shelley/Allegra/Mary) — 3 raw digests concatenated, no CBOR wrapper | Shelley, Allegra, Mary (PV 2..4) | [VERIFIED](vectors/cbor/CBOR-13.json) |
| `CBOR-14` | Block body hash (Alonzo/Babbage/Conway) — 4 segments; the empty isValid segment is ALWAYS hashed | Alonzo, Babbage, Conway (PV 5..11) | [VERIFIED](vectors/cbor/CBOR-14.json) |
| `CBOR-15` | Block body segments are serialised at eraProtVerLow, NOT the current protocol version | all eras with segwit (Shelley..Conway) | SPEC_ONLY |
| `CBOR-16` | The auxiliary-data segment is a SPARSE map keyed by tx index, with its own 23 threshold | Shelley..Conway | SPEC_ONLY |
| `CBOR-17` | Aux-data segment index range check, and duplicate index keys only rejected from PV 9 | Shelley..Conway | SPEC_ONLY |
| `CBOR-18` | invalid_transactions list is NOT checked for sortedness or duplicates — alignedValidFlags produces surprising results | Alonzo, Babbage, Conway (PV 5..11) | SPEC_ONLY |
| `CBOR-19` | The block wrapper splices raw segment bytes; array arity is 4 / 5 / 2 by era | all eras | SPEC_ONLY |
| `CBOR-20` | Dijkstra abandons segwit entirely — flat hash, is_valid moved into each transaction | Dijkstra (PV 12) | SPEC_ONLY |
| `CBOR-21` | Segment/MemoBytes hashes are over RECEIVED byte spans; nothing is ever re-encoded on the receive path | all eras | SPEC_ONLY |
| `CBOR-22` | Mutating a memoized value re-encodes at eraProtVerLow, not the current version | all eras, any code path that *builds or edits* a TxBody /... | SPEC_ONLY |
| `CBOR-24` | Script integrity hash = raw concatenation of redeemer bytes ++ datum bytes ++ language views — with datums OMITTED when empty | Alonzo+ (PV 5+) | SPEC_ONLY |
| `CBOR-25` | PlutusV1 cost models are hashed with an INDEFINITE-length list — a preserved Alonzo bug | Alonzo+ (PV 5+), PlutusV1 only | SPEC_ONLY |
| `CBOR-26` | The PlutusV1 language-view key is DOUBLE-encoded ("silly double bagging"), and views are sorted length-first | Alonzo+ (PV 5+) | SPEC_ONLY |
| `CBOR-29` | Datum hash is over the INNER Plutus-data bytes, not the tag-24 wrapper | Alonzo+ (inline datums: Babbage+) | SPEC_ONLY |
| `CBOR-35` | MultiAsset zero quantities — silently PRUNED before PV 9, REJECTED from PV 9 | Mary+ (PV 4+) | SPEC_ONLY |
| `CBOR-38` | Address decoding — pre-Babbage tolerated trailing garbage and CROPPED it; the compact form differs from the received bytes | all eras; the pivots are PV 7 (Babbage) and PV 9 (Conway) | SPEC_ONLY |
| `CBOR-39` | Ptr components that overflow are normalised to Ptr 0 0 0 before PV 9 | pointer addresses and the Ptr CBOR group, PV < 9 | SPEC_ONLY |
| `CBOR-60` | Byron addresses are recognised by the leading byte 0x82 and decoded as full Byron CBOR | bootstrap (Byron) addresses in all eras | SPEC_ONLY |
| `CBOR-61` | Redeemers switch from a LIST of flat records to a MAP at PV 9, and the list form is forbidden at PV 12 | Alonzo+ (TxWits key 5) | SPEC_ONLY |
| `CBOR-63` | TxWits field indices — non-monotonic encoder order, and PlutusV4 has NO witness-set index | Shelley..Dijkstra | SPEC_ONLY |
| `CBOR-64` | Shelley/Alonzo script witnesses are a bare LIST of scripts, re-hashed on decode | all eras | SPEC_ONLY |
| `CBOR-66` | Auxiliary data has THREE wire shapes discriminated by token type; the Alonzo shape uses a MANDATORY tag 259 | Alonzo+ decoders (must accept all three) | SPEC_ONLY |
| `CBOR-69` | THREE different numberings exist for the four Plutus languages | Alonzo+ | SPEC_ONLY |
| `CBOR-71` | Timelock scripts are a strict superset of Shelley MultiSig, sharing tags and the script-hash prefix | Allegra+ | SPEC_ONLY |
| `CBOR-75` | Dijkstra transactions have TWO wire shapes, and the is_valid flag sits in a different position in each | Dijkstra (PV 12) | SPEC_ONLY |

### Fees, value arithmetic, deposits

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `FEE-01` | Shelley-MA scaledMinDeposit derives coinsPerUTxOWord at runtime, not from a protocol parameter | Allegra, Mary (pre-Alonzo) | SPEC_ONLY |
| `FEE-02` | Alonzo coinsPerUTxOWord is a real protocol param, and utxoEntrySize adds a flat dataHashSize surcharge | Alonzo | SPEC_ONLY |
| `FEE-03` | Babbage/Conway/Dijkstra min-UTxO measures the WHOLE serialized TxOut (not just the Value) | Babbage, Conway, Dijkstra (Conway/Dijkstra reuse babbageM... | SPEC_ONLY |
| `FEE-06` | Exact Value representation-size formula (bytes) and its magic constants | Mary onward, wherever Val.size is used (Alonzo min-ada, e... | SPEC_ONLY |
| `FEE-08` | maxValSize check uses real CBOR byte length, NOT the Val.size word-count formula — two unrelated "size" concepts | All eras from Allegra onward | SPEC_ONLY |
| `FEE-10` | Zero-quantity MultiAsset entries: decode behaviour is PROTOCOL-VERSION-GATED (silently pruned -> hard rejected) | pre-Conway (protocol version < 9): silently pruned; Conwa... | SPEC_ONLY |
| `FEE-12` | A negative asset quantity CANNOT be decoded into a TxOut's Value at all — the decoder itself is unsigned (Word64-based); only the Mint field's decoder is signed (Int64-bounded) | All eras from Mary onward | SPEC_ONLY |
| `FEE-14` | Deposit refunds always use the amount stored at registration time, never the current PParam — true since Shelley, not a Conway novelty | All eras Shelley through Dijkstra (stake key deposits) | SPEC_ONLY |
| `FEE-16` | Pool deposit refund at retirement uses the stored per-pool deposit; if reward account is unregistered, refund goes to treasury instead of being lost | All eras with POOLREAP (Shelley onward) | SPEC_ONLY |
| `FEE-19` | Governance-action deposit refund at epoch boundary is conditional on the return account still being registered; unclaimed amounts go to treasury | Conway, Dijkstra | SPEC_ONLY |
| `FEE-23` | Babbage+ collateral sufficiency/equality checks use NET collateral (inputs minus collateral-return output), not gross collateral input sum | Babbage, Conway, Dijkstra | SPEC_ONLY |
| `FEE-25` | On Phase-2 script failure, the fee actually collected equals net collateral (collAdaBalance), added to the fee pot; the return output becomes a real UTxO entry | Babbage, Conway, Dijkstra | SPEC_ONLY |
| `FEE-27` | CompactForm Coin addition/subtraction silently wraps on Word64 overflow/underflow — no bounds checking | all eras (account balances, governance-proposal deposit s... | SPEC_ONLY |
| `FEE-28` | DeltaCoin is a distinct signed newtype used for reserves/treasury/fee deltas each epoch boundary | Shelley onward, RewardUpdate, InstantaneousRewards (MIR),... | SPEC_ONLY |
| `FEE-29` | monetary expansion (rho) formula — floor rounding, min 1 eta cap, and a d >= 0.8 short-circuit | Shelley onward (decentralization param d is forced to 0 p... | SPEC_ONLY |
| `FEE-30` | treasury cut (tau) formula — floor rounding applied to (fees + deltaR1), not to fees alone | Shelley onward | SPEC_ONLY |
| `FEE-33` | Alonzo InsufficientCollateral reported-error value confirms exact ceiling equivalence, but naive division must never use floating point | Alonzo onward (collateral checks) | SPEC_ONLY |
| `FEE-35` | Conway reference-script fee tiering — exact exponential formula, per-tier floor, hardcoded 25,600-byte tier and 1.2x multiplier | Conway, Dijkstra | SPEC_ONLY |
| `FEE-36` | ppRefScriptCostMultiplierG (1.2x) and ppRefScriptCostStrideG (25,600 bytes) are HARDCODED CONSTANTS disguised as protocol-parameter accessors — not updatable via governance | Conway, Dijkstra | SPEC_ONLY |
| `FEE-37` | ppMaxRefScriptSizePerTxG (204,800 bytes) and ppMaxRefScriptSizePerBlockG (1,048,576 bytes) are ALSO hardcoded constants, not real protocol parameters | Conway, Dijkstra | SPEC_ONLY |
| `FEE-39` | Block-level reference-script size accounting is protocol-version-gated: independent per-tx sums (PV<=10) vs. a running intra-block UTxO accumulator (PV>10) | Conway (PV 9-10 vs PV 11+), Dijkstra | SPEC_ONLY |
| `FEE-40` | The transaction "size" used for both minFeeTx and maxTxSize is a synthetic re-serialization — distinct from the real on-chain (segwit) encoding AND from the mempool-submission encoding | All eras from Shelley onward (Alonzo+ additionally drops ... | SPEC_ONLY |
| `FEE-41` | Plutus script execution-unit fee (txscriptfee) rounds with CEILING on the combined mem+step cost — opposite rounding direction from the reference-script tier fee (FEE-35, floor) and monetary expansion (floor) | Alonzo onward (part of every minFeeTx calculation once an... | SPEC_ONLY |
| `FEE-45` | The ada-only Value CBOR ENCODING fast path is a structural Map.null check, not a semantic "worth only ada" check — the encode-side counterpart to the decode-side pruning of FEE-10 | All multi-asset eras | SPEC_ONLY |

### Conway/Dijkstra governance

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `GOV-01` | RATIFY runs against an epoch-boundary snapshot, not live state | Conway, Dijkstra; all protocol versions | SPEC_ONLY |
| `GOV-02` | SPO acceptance denominator is pdTotalActiveStake − abstainStake, not the sum of votes | Conway, Dijkstra; all PVs | SPEC_ONLY |
| `GOV-03` | SPO *default* (non-)vote is action-type- and protocol-version-dependent | Conway, Dijkstra; behaviour differs at PV9 vs PV≥10 | SPEC_ONLY |
| `GOV-05` | DRep denominator excludes unregistered *and* expired DReps entirely | Conway, Dijkstra | SPEC_ONLY |
| `GOV-06` | DRepAlwaysNoConfidence is always in the DRep denominator; DRepAlwaysAbstain never is | Conway, Dijkstra | SPEC_ONLY |
| `GOV-07` | committee acceptance counts *members*, not stake, and a non-voting member is a No | Conway, Dijkstra | SPEC_ONLY |
| `GOV-09` | committeeMinSize is compared against the count of active members, and is skipped during bootstrap | Conway, Dijkstra; the bootstrap escape only at PV9 | SPEC_ONLY |
| `GOV-10` | SNothing threshold rejects; a 0 threshold auto-accepts (even for bodies forbidden to vote) | Conway, Dijkstra | SPEC_ONLY |
| `GOV-12` | which bodies may vote on which action — the full table, incl. the "forbidden ⇒ accepts" cases | Conway, Dijkstra - Behaviour (from votingStakePoolThresho... | SPEC_ONLY |
| `GOV-13` | UpdateCommittee uses the *no-confidence* thresholds only when there is literally no committee — an emptied committee is still SJust | Conway, Dijkstra | SPEC_ONLY |
| `GOV-14` | SPOs vote on a ParameterChange only if it touches the SecurityGroup — and the exact membership matters | Conway (PV9-11); Dijkstra changes the membership — see GO... | SPEC_ONLY |
| `GOV-15` | DRep threshold for ParameterChange is the maximum over the touched groups, and minBound for an empty update | Conway, Dijkstra | SPEC_ONLY |
| `GOV-16` | bootstrap phase is pvMajor == 9 exactly | Conway PV9 only | SPEC_ONLY |
| `GOV-18` | during bootstrap all DRep thresholds are forced to 0, so the DRep body auto-accepts | Conway PV9 | SPEC_ONLY |
| `GOV-21` | proposal expiry — gasExpiresAfter = proposedIn + govActionLifetime, removed only when gasExpiresAfter < reCurrentEpoch | Conway, Dijkstra | SPEC_ONLY |
| `GOV-23` | delayingAction set, and rsDelayed is reset at every pulser start — the delay is *within one pass* | Conway, Dijkstra | SPEC_ONLY |
| `GOV-24` | STALE COMMENT — a delayed proposal does *not* get its expiry extended | Conway, Dijkstra | SPEC_ONLY |
| `GOV-25` | competing proposals are considered in a global priority order, then submission order, in one sequential fold | Conway, Dijkstra | SPEC_ONLY |
| `GOV-26` | prevActionAsExpected — only *parented* actions are chained; TreasuryWithdrawals and InfoAction are always "as expected" | Conway, Dijkstra | SPEC_ONLY |
| `GOV-28` | enactment prunes siblings + their descendants; expiry prunes descendants | Conway, Dijkstra | SPEC_ONLY |
| `GOV-29` | refund destination is the proposal's return-account credential; if the account is gone the deposit goes to the treasury | Conway, Dijkstra | SPEC_ONLY |
| `GOV-31` | treasury-withdrawal sum check is cumulative within a RATIFY pass, against a snapshot treasury | Conway, Dijkstra | SPEC_ONLY |
| `GOV-32` | at the boundary, withdrawals to accounts that vanished are silently dropped and the funds stay in the treasury | Conway, Dijkstra | SPEC_ONLY |
| `GOV-34` | UpdateCommittee semantics — remove first, then union with additions, threshold always replaced | Conway, Dijkstra | SPEC_ONLY |
| `GOV-35` | validCommitteeTerm is re-evaluated at ratification time against the current epoch | Conway, Dijkstra | SPEC_ONLY |
| `GOV-40` | DRep expiry is currentEpoch + drepActivity − numDormantEpochs, except at PV9 | Conway, Dijkstra; PV9 differs | SPEC_ONLY |
| `GOV-41` | the dormant-epoch mechanism — increment condition, reset trigger, and the "already too far gone" exclusion | Conway, Dijkstra | SPEC_ONLY |
| `GOV-43` | dormancy/voting-expiry updates and withdrawal draining always run before certificates; at PV≥11 they move rule and split the failure | Conway PV9-10 vs PV11+, Dijkstra | SPEC_ONLY |
| `GOV-45` | the DRep voting stake includes account balance + instant stake + proposal deposits, and drops delegations to unregistered credential DReps | Conway, Dijkstra | SPEC_ONLY |
| `GOV-46` | SPO voting stake comes from the mark snapshot, not the leader-schedule snapshot | Conway, Dijkstra | SPEC_ONLY |
| `GOV-47` | enacted PParams reach the ledger via FuturePParams, and only when a ParameterChange or HardForkInitiation was enacted | Conway, Dijkstra | SPEC_ONLY |
| `GOV-53` | Dijkstra reuses Conway RATIFY/ENACT verbatim, but sub-transactions get their own GovActionId namespace | Dijkstra | SPEC_ONLY |
| `GOV-54` | Dijkstra promotes the ref-script parameters and adds Leios parameters — all NetworkGroup + SecurityGroup | Dijkstra | SPEC_ONLY |

### Era translation and hard fork

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `HFK-01` | Byron address bytes are wrapped verbatim into a Shelley bootstrap address, never re-derived | Byron → Shelley (protocol version 1 → 2) | SPEC_ONLY |
| `HFK-02` | TxId hashes are byte-reinterpreted across the Byron/Shelley hash-algorithm boundary | Byron → Shelley | SPEC_ONLY |
| `HFK-04` | Byron genesis/delegation verification keys are never translated — GenDelegs comes 100% from the Shelley genesis file | Byron → Shelley | SPEC_ONLY |
| `HFK-05` | Shelley PParams right after the hard fork come 100% from the Shelley genesis file — there is no Byron→Shelley protocol-parameter mapping function anywhere in the codebase | Byron → Shelley | SPEC_ONLY |
| `HFK-08` | AVVM/bootstrap-redeemer addresses are stashed at the Byron→Shelley boundary, then deleted and refunded to reserves *two hard forks later* at Shelley→Allegra | Byron → Shelley (stash) and Shelley → Allegra (delete + r... | SPEC_ONLY |
| `HFK-10` | sgSystemStart on mainnet is the *Byron* genesis launch time (2017-09-23), not the Shelley hard-fork date — slot 0 is continuous across the boundary | Byron → Shelley; every subsequent era's EraParams/wall-cl... | SPEC_ONLY |
| `HFK-11` | The "submit before end of epoch" boundary is firstSlotNextEpoch − 2 × stabilityWindow, and stabilityWindow = ⌈3k/f⌉ — i.e. effectively ⌈6k/f⌉ slots before the epoch end, not "2k" | Shelley through Babbage (PPUP/Update mechanism; removed i... | SPEC_ONLY |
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
| `HFK-37` | Shelley/Alonzo/Conway genesis hashes are computed as blake2b-256 of the raw file bytes, exactly as read from disk (whitespace-sensitive) | Shelley, Alonzo, Conway (Dijkstra genesis reading not dir... | SPEC_ONLY |
| `HFK-38` | The TPraos initial epoch nonce is *literally* Nonce(blake2b-256(shelley-genesis-file-bytes)) — computed in cardano-node's config layer, not in consensus or the ledger | Byron → Shelley (and any pure-Shelley-genesis network) | SPEC_ONLY |
| `HFK-41` | EraParams/SafeZone — the consensus-side horizon that bounds when wall-clock↔slot translation is safe, and why it must be a *double* safe zone | All eras; the mechanism that governs whether a future har... | SPEC_ONLY |
| `HFK-42` | TriggerHardForkAtVersion on mainnet always equals the next era's eraProtVerLow — and the Shelley-side HFC additionally waits for k *blocks* (not slots) past the PPUP voting deadline before it will report the transition epoch to the Hard Fork Combinator as certain | Every Shelley-based era boundary (Shelley→Allegra→Mary→Al... | SPEC_ONLY |
| `HFK-43` | Byron's consensus-side hard-fork-trigger stability check is k *blocks* deep (documented as "2k, not 4k") — a third, distinct threshold from the Byron *ledger*'s own 4k-slot/4-of-7-key confirmation rule (HFK-19/20) | Byron → Shelley specifically | SPEC_ONLY |
| `HFK-45` | Babbage→Conway ledger-state translation silently discards any still-pending genesis-key ProposedPPUpdates from the old PPUP mechanism | Babbage → Conway boundary (the "Chang #1" hard fork) | SPEC_ONLY |

### Node-to-node/client mini-protocols

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `NET-01` | Mux SDU header is 8 bytes big-endian; bit 15 is the *sender's* role, not the protocol's | all NtN and NtC versions (framing is unversioned) | SPEC_ONLY |
| `NET-17` | Mini-protocol IDs: handshake 0, chain-sync 2, block-fetch 3, tx-submission2 4; NtC uses 5/6/7/9; keep-alive 8, peer-sharing 10 | all | SPEC_ONLY |
| `NET-19` | ChainSync message tags and list lengths (agency-sensitive) | all NtN/NtC versions | SPEC_ONLY |
| `NET-21` | Point is [] for origin and [slot, hash] for a block; Tip is [point, blockNo] and origin's blockNo is forced to 0 | all | SPEC_ONLY |
| `NET-22` | ChainSync headers on the wire are [eraIndex, CBOR-in-CBOR(header)] — and the era index is not the block era tag | NtN v14+ with CardanoNodeToNodeVersion2 (all current vers... | SPEC_ONLY |
| `NET-23` | CBOR-in-CBOR is exactly tag 24 + a definite byte string, and the decoder enforces tag 24 | all | SPEC_ONLY |
| `NET-25` | BlockFetch tags and the BFStreaming self-loop | all | SPEC_ONLY |
| `NET-27` | TxSubmission2 is inverted — the *receiver* has agency in StIdle and pulls | all NtN | SPEC_ONLY |

### Rewards, staking, epoch boundary

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `RWD-01` | Pre-protocol-version-3, a stake credential receives exactly ONE reward — the minimum under Ord Reward | Shelley era, protocol major version <= 2 (mainnet epochs ... | SPEC_ONLY |
| `RWD-02` | Ord Reward ignores the amount, so a Set Reward deduplicates by (type, pool) and set-union silently drops entries | all eras | SPEC_ONLY |
| `RWD-03` | Zero-valued LEADER rewards are deliberately NOT filtered out — they exist to suppress member rewards pre-pv3 | all eras (the zero entries are produced in all eras; they... | SPEC_ONLY |
| `RWD-04` | UNVERIFIED — the current pv<=2 rule (leader beats member across pools) differs from the historical reference aggregation (smallest pool id wins) *(unverified)* | pv <= 2 only | SPEC_ONLY |
| `RWD-05` | From protocol version 7 the reward calculation stops pre-filtering unregistered stake credentials (Shelley Ledger Errata 17.2) | pvMajor > 6 (Babbage onwards). Shelley..Alonzo use the pr... | SPEC_ONLY |
| `RWD-06` | Rewards for credentials that are unregistered *at the epoch boundary* go to the TREASURY, not the reserves | all eras | SPEC_ONLY |
| `RWD-07` | The protocol version and protocol parameters that govern a reward update are prevPParams, i.e. those in force TWO epoch boundaries earlier | all eras | SPEC_ONLY |
| `RWD-08` | maxPool' — exact a0/z0 saturation formula, evaluated in exact Rational and floored once | all eras (the maxPledgeLeverage extra term is Dijkstra-on... | SPEC_ONLY |
| `RWD-09` | sigma and sigmaA have DIFFERENT denominators, and individualPoolStake has a third | all eras | SPEC_ONLY |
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
| `RWD-28` | In the BABBAGE era only, randomnessStabilisationWindow is 3k/f, not 4k/f | Babbage (Praos) only. Shelley..Alonzo (TPraos) and Conway... | SPEC_ONLY |
| `RWD-30` | NEWEPOCH is a complete no-op unless the signalled epoch is exactly succ nesEL | all eras | SPEC_ONLY |
| `RWD-31` | Blocks minted in OVERLAY (OBFT) slots are NOT counted in blocksMade | all eras (only non-trivial while d > 0) | SPEC_ONLY |
| `RWD-33` | POOLREAP activates futureStakePoolParams BEFORE selecting the retiring set, and silently drops futures with no current pool | all eras (Conway and Dijkstra reuse Shelley.POOLREAP) | SPEC_ONLY |
| `RWD-34` | Pool deposit refunds go to the account if it is registered, otherwise to the TREASURY; several pools sharing one account are summed | all eras | SPEC_ONLY |
| `RWD-36` | Re-registering a pool CANCELS a pending retirement and overwrites any pending futureStakePoolParams | all eras | SPEC_ONLY |
| `RWD-37` | Reaping a pool CLEARS the stake-pool delegation of every one of its delegators | all eras | SPEC_ONLY |
| `RWD-40` | MIR to unregistered credentials is SILENTLY DROPPED at the epoch boundary, and the whole MIR is all-or-nothing | Shelley..Babbage (MIR rule; Conway has no MIR rule at all) | SPEC_ONLY |
| `RWD-41` | MIR certificate accumulation semantics change at protocol version 5 (override -> add, negatives allowed, pot-to-pot transfers) | pvMajor <= 4 vs pvMajor > 4 (hardforkAlonzoAllowMIRTransfer) | SPEC_ONLY |
| `RWD-45` | non-integral exp'/ln'/(***) operate on a 34-decimal-digit fixed-point type with a hand-rolled continued fraction and Taylor series | all eras | SPEC_ONLY |
| `RWD-46` | ActiveSlotCoeff caches floor(10^34 * ln'(1 - f)) and special-cases f == 1 | all eras | SPEC_ONLY |
| `RWD-47` | In Conway, treasury withdrawals, gov-action deposit refunds and donations are applied AFTER SNAP, so SPO voting stake lags DRep voting stake by one epoch (issue #5014) | Conway (bug present); Dijkstra (fixed by moving SNAP last) | SPEC_ONLY |
| `RWD-48` | Dijkstra adds a maxPledgeLeverage cap to maxPool' (CIP-50); it is SNothing in every earlier era | Dijkstra onwards | SPEC_ONLY |

### Plutus/ledger script integration

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `SCR-01` | LangDepView for PlutusV1 double-encodes BOTH the tag and the cost model | all eras from Alonzo on; PlutusV1 only | SPEC_ONLY |
| `SCR-02` | PlutusV1 cost models use an indefinite-length CBOR array inside the language view | all eras; PlutusV1 only | SPEC_ONLY |
| `SCR-03` | encodeLangViews sorts by tag length first, so PlutusV1 sorts *last* | Babbage onwards (any tx using more than one Plutus language) | SPEC_ONLY |
| `SCR-04` | the script-integrity preimage is a bare concatenation, and empty TxDats contributes zero bytes | Alonzo onwards | SPEC_ONLY |
| `SCR-05` | the redeemers and datums fed into the hash are the as-received wire bytes (memoised), not a re-encoding | Alonzo onwards | SPEC_ONLY |
| `SCR-06` | the script integrity hash is absent iff all three of redeemers, datums and languages are empty | Alonzo onwards | SPEC_ONLY |
| `SCR-08` | a language with no cost model still produces a language view, encoded as CBOR null | Alonzo onwards | SPEC_ONLY |
| `SCR-09` | cost model parameters are a positional list; the order comes from Plutus, and six PlutusV1 genesis names are legacy aliases | all eras | SPEC_ONLY |
| `SCR-10` | too few parameters — hard decode failure before PV9, silently accepted from PV9 (missing params default to maxBound) | decodeCostModel/decodeCostModels, split at decoder versio... | SPEC_ONLY |
| `SCR-11` | extra parameters are stored verbatim, hashed, and ignored by the evaluator | Conway (decoder ≥ 9) onwards | SPEC_ONLY |
| `SCR-12` | cost models for unknown languages round-trip through costModelsUnknown, and an update erases the unknown entry for a language that becomes valid | Conway (decoder ≥ 9) onwards | SPEC_ONLY |
| `SCR-14` | ExUnits has no total order; all limit checks are pointwise | Alonzo onwards | SPEC_ONLY |
| `SCR-15` | totExUnits sums the redeemer-declared budgets, not measured usage; block total includes phase-2-invalid transactions | Alonzo onwards | SPEC_ONLY |
| `SCR-17` | txscriptfee rounds up on the sum, not per component | Alonzo onwards | SPEC_ONLY |
| `SCR-18` | Alonzo PlutusV1 silently drops Byron inputs and Byron outputs from the context; every later era raises a translation error | AlonzoEra + PlutusV1 (the bug); Babbage/Conway raise Byro... | SPEC_ONLY |
| `SCR-19` | PlutusV1/V2 in Babbage: reference inputs, inline datums and reference scripts are translation *failures*, with distinct error constructors | BabbageEra | SPEC_ONLY |
| `SCR-20` | PlutusV1 in Conway drops the reference-script restriction but keeps the inline-datum one, and *validates* reference inputs it does not expose | ConwayEra + PlutusV1 | SPEC_ONLY |
| `SCR-21` | PlutusV1/V2 in Conway reject Conway-only *body fields*, with one error each and a fixed check order | ConwayEra + PlutusV1/PlutusV2 | SPEC_ONLY |
| `SCR-22` | PlutusV3 in Conway: certificate deposits are omitted during the bootstrap phase (pvMajor == 9 exactly) | ConwayEra + PlutusV3, protocol major version 9 only | SPEC_ONLY |
| `SCR-23` | PlutusV3 in Conway rejects a reference input that is also a spending input — but only from PV11 | ConwayEra + PlutusV3, pvMajor >= 11 | SPEC_ONLY |
| `SCR-24` | txInfoMint carries an explicit zero-lovelace entry | all eras, PlutusV1/V2 (transMintValue); PlutusV3 uses Min... | SPEC_ONLY |
| `SCR-25` | validityInterval → POSIX range: the upper bound is inclusive when there is no lower bound, in Alonzo and Babbage only | Alonzo + Babbage (all languages) vs Conway onwards (all l... | SPEC_ONLY |
| `SCR-26` | slot → POSIX time is truncate(seconds * 1000) on an exact rational, via epochInfoSlotToUTCTime | all eras | SPEC_ONLY |
| `SCR-28` | txInfoData and txInfoWdrl are ordered by ledger Ord, not by wire order | all eras and languages | SPEC_ONLY |
| `SCR-29` | PlutusV2/V3 txInfoRedeemers is built from all redeemers, and an unresolvable pointer fails the whole context | Babbage onwards, PlutusV2/V3 | SPEC_ONLY |
| `SCR-32` | redeemer indices are indices into ledger-sorted collections, and the withdrawal order puts script credentials first — the opposite of the serialised address order | all eras | SPEC_ONLY |
| `SCR-34` | duplicate certificates get the index of their first occurrence — in Alonzo and Babbage only | AlonzoEra, BabbageEra (Conway forbids duplicates via OSet) | SPEC_ONLY |
| `SCR-36` | a datum witness is required only for PlutusV1/V2 spending scripts; PlutusV3 needs none (CIP-69) and an inline datum satisfies the requirement | Alonzo onwards; the lang < PlutusV3 condition is Conway-e... | SPEC_ONLY |
| `SCR-38` | the datum handed to a spending script prefers the inline datum over a witness datum | Babbage onwards | SPEC_ONLY |
| `SCR-39` | reference scripts are resolved from spending ∪ reference inputs, keyed by recomputed hashScript | Babbage onwards | SPEC_ONLY |
| `SCR-41` | the reference-script size used for fees counts duplicates, and the block-level accounting changes at PV10→PV11 | Conway onwards | SPEC_ONLY |
| `SCR-42` | phase-2 failure keeps different state in Alonzo vs Babbage/Conway | Alonzo vs Babbage onwards | SPEC_ONLY |
| `SCR-43` | the collateral return output's TxIx is the number of outputs, saturating at maxBound :: Word16 | Babbage onwards | SPEC_ONLY |
| `SCR-46` | IsValid semantics — a tag that disagrees with evaluation is a phase-1 failure, and Alonzo silently skips evaluation on translation errors | Alonzo (the skip); Babbage onwards (the fail) | SPEC_ONLY |
| `SCR-48` | Timelock time predicates are inclusive and are False when the transaction omits the corresponding bound | Allegra onwards (Alonzo/Babbage/Conway reuse validateTime... | SPEC_ONLY |
| `SCR-49` | RequireMOf takes a signed Int; M <= 0 is vacuously true and M > n is false, with early exit | Shelley (MultiSig) and Allegra onwards (Timelock) | SPEC_ONLY |
| `SCR-52` | the language set is derived from the needed and provided Plutus scripts, which includes reference scripts | Alonzo onwards (Babbage onwards for the reference-script ... | SPEC_ONLY |

### UTxO, witness and certificate rules

| ID | Finding | Applies to | Vector |
|---|---|---|---|
| `UTX-03` | Multiple transitionRules are a disjunction; a success discards all other rules' failures | all eras (matters wherever transitionRules has more than ... | SPEC_ONLY |
| `UTX-07` | Shelley ttl is inclusive — ttl == currentSlot is valid (and the source comment is misleading) | Shelley (pv 2) only; replaced by ValidityInterval from Al... | SPEC_ONLY |
| `UTX-08` | Allegra+ ValidityInterval — inclusive lower bound, exclusive upper bound; SNothing is ±∞ | Allegra onwards | SPEC_ONLY |
| `UTX-10` | ValueNotConservedUTxO — the exact consumed/produced split, including the mint-sign convention | all eras (details differ per era) | SPEC_ONLY |
| `UTX-11` | Key-deregistration refunds use the stored deposit, not the current keyDeposit pparam | Shelley through Conway | SPEC_ONLY |
| `UTX-12` | Pool deposits — none for a re-registration, and none for a duplicate within one tx | all eras | SPEC_ONLY |
| `UTX-13` | Mary/Allegra OutputTooSmallUTxO uses pointwise (<), so any multi-asset output escapes the min-UTxO check | Allegra (pv 3), Mary (pv 4) — the Allegra UTXO rule is al... | SPEC_ONLY |
| `UTX-15` | MaxTxSizeUTxO compares against a size that omits the IsValid flag (Alonzo+) | Alonzo onwards (fee and max-size both use this size) | SPEC_ONLY |
| `UTX-16` | Min-fee formulas differ per era; Conway adds a tiered, exponentially growing reference-script fee | Shelley (linear), Alonzo/Babbage (+ ExUnits price), Conwa... | SPEC_ONLY |
| `UTX-17` | TooManyCollateralInputs is not checked at all in the Alonzo era | Alonzo (pv 5–6) — omitted; Babbage onwards — enforced | SPEC_ONLY |
| `UTX-19` | InsufficientCollateral uses balance × 100 >= fee × collateralPercentage (no division) | Alonzo onwards | SPEC_ONLY |
| `UTX-22` | BabbageNonDisjointRefInputs is enforced only at protocol versions 9 and 10 | Conway pv 9 and pv 10 only — not Babbage (pv 7–8), not Co... | SPEC_ONLY |
| `UTX-26` | On IsValid False in Alonzo, the fee taken is the entire ada content of the collateral inputs | Alonzo (pv 5–6) | SPEC_ONLY |
| `UTX-27` | On IsValid False in Babbage+, the collateral return becomes a new UTxO entry at index \|outputs\| | Babbage onwards | SPEC_ONLY |
| `UTX-28` | IsValid False skips CERTS, GOV, the treasury-value check, the ref-script-size check and the treasury donation | Conway onwards (Alonzo/Babbage: CERTS did not exist; DELE... | SPEC_ONLY |
| `UTX-33` | A bootstrap witness's key hash is blake2b-224(SHA3-256(prefix ‖ vkey ‖ chainCode ‖ raw attribute bytes)) | all eras | SPEC_ONLY |
| `UTX-39` | Redeemer indices for duplicate certificates use the index of the *first* occurrence | Alonzo through Conway (Conway forbids duplicate certifica... | SPEC_ONLY |
| `UTX-41` | A withdrawal must be exactly the full account balance; 0 from a zero-balance registered account is valid | Shelley through Conway (Dijkstra changes this — UTX-48) | SPEC_ONLY |
| `UTX-42` | Withdrawals are validated and drained before the certificates, against the pre-CERTS account state | Shelley through Conway | SPEC_ONLY |
| `UTX-43` | Conway ≥ pv 10 additionally requires every key-hash withdrawal account to be delegated to *some* DRep | Conway pv 10 and 11 (skipped during the pv 9 "bootstrap p... | SPEC_ONLY |
| `UTX-44` | Certificates are applied in list order via a right-fold, and each one sees the state after all earlier ones | all eras | SPEC_ONLY |
| `UTX-45` | Conway DELEG — the *deposit* is checked against ppKeyDeposit but the *refund* against the stored deposit, and both checks have version-gated constructors | Conway (constructor change at pv 11) | SPEC_ONLY |
| `UTX-46` | The Conway DRep-delegation bug is deliberately preserved below pv 10 | Conway pv 9 (buggy) vs pv 10+ (fixed) | SPEC_ONLY |
| `UTX-48` | Pointer addresses stop contributing stake in Conway, but remain spendable | Shelley–Babbage (pointer stake tracked) vs Conway onwards... | SPEC_ONLY |
| `UTX-50` | Byron outputs and Byron inputs are silently dropped from the PlutusV1 script context in Alonzo | Alonzo (PlutusV1); a hard error in Babbage+ (ByronTxOutIn... | SPEC_ONLY |
| `UTX-51` | Conway pv 9 omits the deposit from RegDepositTxCert/UnRegDepositTxCert in the script context | Conway pv 9 only | SPEC_ONLY |
| `UTX-52` | Dijkstra introduces sub-transactions; LEDGER runs SUBLEDGERS first, then ENTITIES, GOV, UTXOW | Dijkstra | SPEC_ONLY |
| `UTX-53` | Dijkstra checks inputs against the UTxO twice — original and current | Dijkstra | SPEC_ONLY |
| `UTX-54` | Dijkstra value conservation is batch-wide, plus a second "legacy mode" top-level check | Dijkstra | SPEC_ONLY |
| `UTX-55` | Dijkstra relaxes withdrawals from "drain exactly" to "≤ balance" (except in legacy mode), and adds a batch-wide cap | Dijkstra | SPEC_ONLY |
| `UTX-56` | Dijkstra certificate refunds come from the certificate, not the ledger state | Dijkstra | SPEC_ONLY |
| `UTX-60` | LEDGERS/LEDGER order — UTXOW receives the certificate state from before the certificates were applied | Shelley through Dijkstra | SPEC_ONLY |

## Full index

| ID | Severity | Finding | Vector |
|---|---|---|---|
| `ADR-01` | CONSENSUS-CRITICAL | Full Shelley address header byte table — 16 valid non-Byron/non-account values; bits 1-3 of the low nibble MUST be zero (not "reserved for future networks" as CDDL prose implies) | SPEC_ONLY |
| `ADR-02` | CONSENSUS-CRITICAL | Byron-address detection requires an EXACT full-byte match to 0x82 (the CBOR "array of length 2" byte) — not a "top-nibble = 1000" pattern match | SPEC_ONLY |
| `ADR-03` | CONSENSUS-CRITICAL | TWO separate address decoders exist with opposite strictness defaults — decodeAddr/decodeAddrEither (always strict, used for JSON/hex/off-chain contexts) versus the DecCBOR Addr instance / fromCborBothAddr (protocol-version-gated leniency, used for actual on-chain bytes) | SPEC_ONLY |
| `ADR-04` | CONSENSUS-CRITICAL | Three-tier protocol-version-gated address decoder leniency: PV<7 fully lenient, PV 7-8 (Babbage) partially lenient, PV>=9 (Conway+) fully strict | SPEC_ONLY |
| `ADR-05` | CONSENSUS-CRITICAL | Pointer varint encoding — base-128, MSB-continuation-bit, big-endian (most-significant 7-bit group first) | SPEC_ONLY |
| `ADR-07` | CONSENSUS-CRITICAL | TxIx and CertIx are 16-bit (Word16-backed); SlotNo32 (the pointer's slot field) is 32-bit — resolves the "16-bit or 64-bit" question directly, with an explicit in-source rationale | SPEC_ONLY |
| `ADR-08` | CONSENSUS-CRITICAL | mkPtrNormalized clamps the ENTIRE Ptr to all-zero (SlotNo32 0, TxIx 0, CertIx 0) if ANY ONE of its three fields overflows its bound — not per-field truncation, not per-field rejection | SPEC_ONLY |
| `ADR-09` | CONSENSUS-CRITICAL | CompactAddr's "preserves original bytes" invariant is BROKEN specifically for pointer (StakeRefPtr) addresses — always canonically re-serialized, discarding the original (possibly overlong or garbage-laden) wire bytes, regardless of protocol version | SPEC_ONLY |
| `ADR-10` | CONSENSUS-CRITICAL | AccountAddress (reward/withdrawal-map-key address) has an entirely SEPARATE decoder from Addr — always strict, never protocol-version-gated, exact 4-value header set | SPEC_ONLY |
| `ADR-15` | CONSENSUS-CRITICAL | AddrAttributes CBOR map keys — 1=derivation path, 2=network magic; mainnet OMITS key 2 entirely | SPEC_ONLY |
| `ADR-17` | CONSENSUS-CRITICAL | AddressHash preimage = Blake2b-224(SHA3-256(canonical CBOR of (AddrType, AddrSpendingData, Attributes))) | SPEC_ONLY |
| `ADR-18` | CONSENSUS-CRITICAL | bootstrapKeyHash reinterprets the 28-byte Byron root hash directly as a Shelley KeyHash (size coincidence, not a re-hash) | SPEC_ONLY |
| `ADR-22` | CONSENSUS-CRITICAL | Two hash-size regimes: HASH = Blake2b-256 (32 bytes) for "everything", ADDRHASH = Blake2b-224 (28 bytes) for addresses/key-hashes | SPEC_ONLY |
| `ADR-24` | CONSENSUS-CRITICAL | hashAnnotated / SafeToHash.originalBytes prepends NOTHING — no tag byte, no domain separator, no era marker | SPEC_ONLY |
| `ADR-25` | CONSENSUS-CRITICAL | TxId = hash of the EXACT wire bytes of the TxBody (via cached Annotator bytes), NOT a canonical re-encoding | SPEC_ONLY |
| `ADR-26` | CONSENSUS-CRITICAL | hashKey (KeyHash) preimage = raw 32-byte Ed25519 verkey bytes, Blake2b-224, no prefix | SPEC_ONLY |
| `ADR-27` | CONSENSUS-CRITICAL | ScriptIntegrityHash preimage is a hand-built concatenation (NOT a MemoBytes/wire-bytes hash) — empty datum set contributes ZERO bytes, not an empty-CBOR-encoding | SPEC_ONLY |
| `ADR-28` | CONSENSUS-CRITICAL | PlutusV1 "double-bagging" language-view encoding bug — deliberately preserved for ScriptIntegrityHash compatibility | SPEC_ONLY |
| `ADR-31` | CONSENSUS-CRITICAL | Byron-to-Shelley TxId translation is a direct byte reinterpretation, not a recompute — confirms cross-era hash-space identity | SPEC_ONLY |
| `ADR-33` | CONSENSUS-CRITICAL | Ed25519 verification calls a real libsodium C library via FFI — and it is an zw3rk fork, not upstream jedisct1/libsodium (README is misleading) | SPEC_ONLY |
| `ADR-34` | CONSENSUS-CRITICAL | Ed25519 verkey/sigkey/signature sizes — sign-key on-disk format is the 32-byte SEED only, never the 64-byte libsodium expanded secret key | SPEC_ONLY |
| `ADR-35` | CONSENSUS-CRITICAL | VRF fork is a SEPARATE branch from the DSIGN libsodium fork, and TWO VRF variants (draft-03 and draft-13 batch-compat) coexist with substantially different proof sizes | SPEC_ONLY |
| `ADR-36` | CONSENSUS-CRITICAL | KES VerKey (public-key) derivation at each tree level = plain byte-concatenation hash, NO tag/index byte to distinguish left/right children | SPEC_ONLY |
| `ADR-37` | CONSENSUS-CRITICAL | KES Sum/CompactSum signature-size growth formulas — Sum6/Sum7 vs CompactSum6/7 differ substantially, and CompactSum reconstructs one child VerKey from the embedded child signature rather than storing it | SPEC_ONLY |
| `ADR-38` | CONSENSUS-CRITICAL | KES base-case period bound check uses Haskell assert, which GHC strips in optimized builds — reference implementation may not actually enforce t < totalPeriodsKES at runtime in production | SPEC_ONLY |
| `ADR-40` | CONSENSUS-CRITICAL | Network = {Testnet, Mainnet} derives Enum giving Testnet=0, Mainnet=1 — matches the CIP-19 address-header network-id nibble | SPEC_ONLY |
| `ADR-41` | CONSENSUS-CRITICAL | TxOut address network-id and withdrawal-account network-id are validated per-output/per-withdrawal in the Shelley UTXO rule, not just once globally | SPEC_ONLY |
| `ADR-43` | CONSENSUS-CRITICAL | Stake-pool reward-account network-id was UNVALIDATED before protocol version 5 — a genuine consensus-relevant hard-fork gate on pool registration certificates | SPEC_ONLY |
| `CBOR-01` | CONSENSUS-CRITICAL | The 23-element threshold flips definite ↔ indefinite framing | SPEC_ONLY |
| `CBOR-02` | CONSENSUS-CRITICAL | Set encoding has THREE regimes, and tag 258 is forbidden in the middle one | SPEC_ONLY |
| `CBOR-04` | CONSENSUS-CRITICAL | Map duplicate-key handling changes at PV 2 and again at PV 9 | SPEC_ONLY |
| `CBOR-05` | CONSENSUS-CRITICAL | Map keys are emitted in Haskell Ord order, NOT CBOR canonical order | SPEC_ONLY |
| `CBOR-06` | CONSENSUS-CRITICAL | Sparse (Keyed) maps are ALWAYS definite-length, and keys are NOT in ascending order | SPEC_ONLY |
| `CBOR-07` | CONSENSUS-CRITICAL | TxBody field index table per era (which indices exist where) | SPEC_ONLY |
| `CBOR-13` | CONSENSUS-CRITICAL | Block body hash (Shelley/Allegra/Mary) — 3 raw digests concatenated, no CBOR wrapper | [VERIFIED](vectors/cbor/CBOR-13.json) |
| `CBOR-14` | CONSENSUS-CRITICAL | Block body hash (Alonzo/Babbage/Conway) — 4 segments; the empty isValid segment is ALWAYS hashed | [VERIFIED](vectors/cbor/CBOR-14.json) |
| `CBOR-15` | CONSENSUS-CRITICAL | Block body segments are serialised at eraProtVerLow, NOT the current protocol version | SPEC_ONLY |
| `CBOR-16` | CONSENSUS-CRITICAL | The auxiliary-data segment is a SPARSE map keyed by tx index, with its own 23 threshold | SPEC_ONLY |
| `CBOR-17` | CONSENSUS-CRITICAL | Aux-data segment index range check, and duplicate index keys only rejected from PV 9 | SPEC_ONLY |
| `CBOR-18` | CONSENSUS-CRITICAL | invalid_transactions list is NOT checked for sortedness or duplicates — alignedValidFlags produces surprising results | SPEC_ONLY |
| `CBOR-19` | CONSENSUS-CRITICAL | The block wrapper splices raw segment bytes; array arity is 4 / 5 / 2 by era | SPEC_ONLY |
| `CBOR-20` | CONSENSUS-CRITICAL | Dijkstra abandons segwit entirely — flat hash, is_valid moved into each transaction | SPEC_ONLY |
| `CBOR-21` | CONSENSUS-CRITICAL | Segment/MemoBytes hashes are over RECEIVED byte spans; nothing is ever re-encoded on the receive path | SPEC_ONLY |
| `CBOR-22` | CONSENSUS-CRITICAL | Mutating a memoized value re-encodes at eraProtVerLow, not the current version | SPEC_ONLY |
| `CBOR-24` | CONSENSUS-CRITICAL | Script integrity hash = raw concatenation of redeemer bytes ++ datum bytes ++ language views — with datums OMITTED when empty | SPEC_ONLY |
| `CBOR-25` | CONSENSUS-CRITICAL | PlutusV1 cost models are hashed with an INDEFINITE-length list — a preserved Alonzo bug | SPEC_ONLY |
| `CBOR-26` | CONSENSUS-CRITICAL | The PlutusV1 language-view key is DOUBLE-encoded ("silly double bagging"), and views are sorted length-first | SPEC_ONLY |
| `CBOR-29` | CONSENSUS-CRITICAL | Datum hash is over the INNER Plutus-data bytes, not the tag-24 wrapper | SPEC_ONLY |
| `CBOR-35` | CONSENSUS-CRITICAL | MultiAsset zero quantities — silently PRUNED before PV 9, REJECTED from PV 9 | SPEC_ONLY |
| `CBOR-38` | CONSENSUS-CRITICAL | Address decoding — pre-Babbage tolerated trailing garbage and CROPPED it; the compact form differs from the received bytes | SPEC_ONLY |
| `CBOR-39` | CONSENSUS-CRITICAL | Ptr components that overflow are normalised to Ptr 0 0 0 before PV 9 | SPEC_ONLY |
| `CBOR-60` | CONSENSUS-CRITICAL | Byron addresses are recognised by the leading byte 0x82 and decoded as full Byron CBOR | SPEC_ONLY |
| `CBOR-61` | CONSENSUS-CRITICAL | Redeemers switch from a LIST of flat records to a MAP at PV 9, and the list form is forbidden at PV 12 | SPEC_ONLY |
| `CBOR-63` | CONSENSUS-CRITICAL | TxWits field indices — non-monotonic encoder order, and PlutusV4 has NO witness-set index | SPEC_ONLY |
| `CBOR-64` | CONSENSUS-CRITICAL | Shelley/Alonzo script witnesses are a bare LIST of scripts, re-hashed on decode | SPEC_ONLY |
| `CBOR-66` | CONSENSUS-CRITICAL | Auxiliary data has THREE wire shapes discriminated by token type; the Alonzo shape uses a MANDATORY tag 259 | SPEC_ONLY |
| `CBOR-69` | CONSENSUS-CRITICAL | THREE different numberings exist for the four Plutus languages | SPEC_ONLY |
| `CBOR-71` | CONSENSUS-CRITICAL | Timelock scripts are a strict superset of Shelley MultiSig, sharing tags and the script-hash prefix | SPEC_ONLY |
| `CBOR-75` | CONSENSUS-CRITICAL | Dijkstra transactions have TWO wire shapes, and the is_valid flag sits in a different position in each | SPEC_ONLY |
| `FEE-01` | CONSENSUS-CRITICAL | Shelley-MA scaledMinDeposit derives coinsPerUTxOWord at runtime, not from a protocol parameter | SPEC_ONLY |
| `FEE-02` | CONSENSUS-CRITICAL | Alonzo coinsPerUTxOWord is a real protocol param, and utxoEntrySize adds a flat dataHashSize surcharge | SPEC_ONLY |
| `FEE-03` | CONSENSUS-CRITICAL | Babbage/Conway/Dijkstra min-UTxO measures the WHOLE serialized TxOut (not just the Value) | SPEC_ONLY |
| `FEE-06` | CONSENSUS-CRITICAL | Exact Value representation-size formula (bytes) and its magic constants | SPEC_ONLY |
| `FEE-08` | CONSENSUS-CRITICAL | maxValSize check uses real CBOR byte length, NOT the Val.size word-count formula — two unrelated "size" concepts | SPEC_ONLY |
| `FEE-10` | CONSENSUS-CRITICAL | Zero-quantity MultiAsset entries: decode behaviour is PROTOCOL-VERSION-GATED (silently pruned -> hard rejected) | SPEC_ONLY |
| `FEE-12` | CONSENSUS-CRITICAL | A negative asset quantity CANNOT be decoded into a TxOut's Value at all — the decoder itself is unsigned (Word64-based); only the Mint field's decoder is signed (Int64-bounded) | SPEC_ONLY |
| `FEE-14` | CONSENSUS-CRITICAL | Deposit refunds always use the amount stored at registration time, never the current PParam — true since Shelley, not a Conway novelty | SPEC_ONLY |
| `FEE-16` | CONSENSUS-CRITICAL | Pool deposit refund at retirement uses the stored per-pool deposit; if reward account is unregistered, refund goes to treasury instead of being lost | SPEC_ONLY |
| `FEE-19` | CONSENSUS-CRITICAL | Governance-action deposit refund at epoch boundary is conditional on the return account still being registered; unclaimed amounts go to treasury | SPEC_ONLY |
| `FEE-23` | CONSENSUS-CRITICAL | Babbage+ collateral sufficiency/equality checks use NET collateral (inputs minus collateral-return output), not gross collateral input sum | SPEC_ONLY |
| `FEE-25` | CONSENSUS-CRITICAL | On Phase-2 script failure, the fee actually collected equals net collateral (collAdaBalance), added to the fee pot; the return output becomes a real UTxO entry | SPEC_ONLY |
| `FEE-27` | CONSENSUS-CRITICAL | CompactForm Coin addition/subtraction silently wraps on Word64 overflow/underflow — no bounds checking | SPEC_ONLY |
| `FEE-28` | CONSENSUS-CRITICAL | DeltaCoin is a distinct signed newtype used for reserves/treasury/fee deltas each epoch boundary | SPEC_ONLY |
| `FEE-29` | CONSENSUS-CRITICAL | monetary expansion (rho) formula — floor rounding, min 1 eta cap, and a d >= 0.8 short-circuit | SPEC_ONLY |
| `FEE-30` | CONSENSUS-CRITICAL | treasury cut (tau) formula — floor rounding applied to (fees + deltaR1), not to fees alone | SPEC_ONLY |
| `FEE-33` | CONSENSUS-CRITICAL | Alonzo InsufficientCollateral reported-error value confirms exact ceiling equivalence, but naive division must never use floating point | SPEC_ONLY |
| `FEE-35` | CONSENSUS-CRITICAL | Conway reference-script fee tiering — exact exponential formula, per-tier floor, hardcoded 25,600-byte tier and 1.2x multiplier | SPEC_ONLY |
| `FEE-36` | CONSENSUS-CRITICAL | ppRefScriptCostMultiplierG (1.2x) and ppRefScriptCostStrideG (25,600 bytes) are HARDCODED CONSTANTS disguised as protocol-parameter accessors — not updatable via governance | SPEC_ONLY |
| `FEE-37` | CONSENSUS-CRITICAL | ppMaxRefScriptSizePerTxG (204,800 bytes) and ppMaxRefScriptSizePerBlockG (1,048,576 bytes) are ALSO hardcoded constants, not real protocol parameters | SPEC_ONLY |
| `FEE-39` | CONSENSUS-CRITICAL | Block-level reference-script size accounting is protocol-version-gated: independent per-tx sums (PV<=10) vs. a running intra-block UTxO accumulator (PV>10) | SPEC_ONLY |
| `FEE-40` | CONSENSUS-CRITICAL | The transaction "size" used for both minFeeTx and maxTxSize is a synthetic re-serialization — distinct from the real on-chain (segwit) encoding AND from the mempool-submission encoding | SPEC_ONLY |
| `FEE-41` | CONSENSUS-CRITICAL | Plutus script execution-unit fee (txscriptfee) rounds with CEILING on the combined mem+step cost — opposite rounding direction from the reference-script tier fee (FEE-35, floor) and monetary expansion (floor) | SPEC_ONLY |
| `FEE-45` | CONSENSUS-CRITICAL | The ada-only Value CBOR ENCODING fast path is a structural Map.null check, not a semantic "worth only ada" check — the encode-side counterpart to the decode-side pruning of FEE-10 | SPEC_ONLY |
| `GOV-01` | CONSENSUS-CRITICAL | RATIFY runs against an epoch-boundary snapshot, not live state | SPEC_ONLY |
| `GOV-02` | CONSENSUS-CRITICAL | SPO acceptance denominator is pdTotalActiveStake − abstainStake, not the sum of votes | SPEC_ONLY |
| `GOV-03` | CONSENSUS-CRITICAL | SPO *default* (non-)vote is action-type- and protocol-version-dependent | SPEC_ONLY |
| `GOV-05` | CONSENSUS-CRITICAL | DRep denominator excludes unregistered *and* expired DReps entirely | SPEC_ONLY |
| `GOV-06` | CONSENSUS-CRITICAL | DRepAlwaysNoConfidence is always in the DRep denominator; DRepAlwaysAbstain never is | SPEC_ONLY |
| `GOV-07` | CONSENSUS-CRITICAL | committee acceptance counts *members*, not stake, and a non-voting member is a No | SPEC_ONLY |
| `GOV-09` | CONSENSUS-CRITICAL | committeeMinSize is compared against the count of active members, and is skipped during bootstrap | SPEC_ONLY |
| `GOV-10` | CONSENSUS-CRITICAL | SNothing threshold rejects; a 0 threshold auto-accepts (even for bodies forbidden to vote) | SPEC_ONLY |
| `GOV-12` | CONSENSUS-CRITICAL | which bodies may vote on which action — the full table, incl. the "forbidden ⇒ accepts" cases | SPEC_ONLY |
| `GOV-13` | CONSENSUS-CRITICAL | UpdateCommittee uses the *no-confidence* thresholds only when there is literally no committee — an emptied committee is still SJust | SPEC_ONLY |
| `GOV-14` | CONSENSUS-CRITICAL | SPOs vote on a ParameterChange only if it touches the SecurityGroup — and the exact membership matters | SPEC_ONLY |
| `GOV-15` | CONSENSUS-CRITICAL | DRep threshold for ParameterChange is the maximum over the touched groups, and minBound for an empty update | SPEC_ONLY |
| `GOV-16` | CONSENSUS-CRITICAL | bootstrap phase is pvMajor == 9 exactly | SPEC_ONLY |
| `GOV-18` | CONSENSUS-CRITICAL | during bootstrap all DRep thresholds are forced to 0, so the DRep body auto-accepts | SPEC_ONLY |
| `GOV-21` | CONSENSUS-CRITICAL | proposal expiry — gasExpiresAfter = proposedIn + govActionLifetime, removed only when gasExpiresAfter < reCurrentEpoch | SPEC_ONLY |
| `GOV-23` | CONSENSUS-CRITICAL | delayingAction set, and rsDelayed is reset at every pulser start — the delay is *within one pass* | SPEC_ONLY |
| `GOV-24` | CONSENSUS-CRITICAL | STALE COMMENT — a delayed proposal does *not* get its expiry extended | SPEC_ONLY |
| `GOV-25` | CONSENSUS-CRITICAL | competing proposals are considered in a global priority order, then submission order, in one sequential fold | SPEC_ONLY |
| `GOV-26` | CONSENSUS-CRITICAL | prevActionAsExpected — only *parented* actions are chained; TreasuryWithdrawals and InfoAction are always "as expected" | SPEC_ONLY |
| `GOV-28` | CONSENSUS-CRITICAL | enactment prunes siblings + their descendants; expiry prunes descendants | SPEC_ONLY |
| `GOV-29` | CONSENSUS-CRITICAL | refund destination is the proposal's return-account credential; if the account is gone the deposit goes to the treasury | SPEC_ONLY |
| `GOV-31` | CONSENSUS-CRITICAL | treasury-withdrawal sum check is cumulative within a RATIFY pass, against a snapshot treasury | SPEC_ONLY |
| `GOV-32` | CONSENSUS-CRITICAL | at the boundary, withdrawals to accounts that vanished are silently dropped and the funds stay in the treasury | SPEC_ONLY |
| `GOV-34` | CONSENSUS-CRITICAL | UpdateCommittee semantics — remove first, then union with additions, threshold always replaced | SPEC_ONLY |
| `GOV-35` | CONSENSUS-CRITICAL | validCommitteeTerm is re-evaluated at ratification time against the current epoch | SPEC_ONLY |
| `GOV-40` | CONSENSUS-CRITICAL | DRep expiry is currentEpoch + drepActivity − numDormantEpochs, except at PV9 | SPEC_ONLY |
| `GOV-41` | CONSENSUS-CRITICAL | the dormant-epoch mechanism — increment condition, reset trigger, and the "already too far gone" exclusion | SPEC_ONLY |
| `GOV-43` | CONSENSUS-CRITICAL | dormancy/voting-expiry updates and withdrawal draining always run before certificates; at PV≥11 they move rule and split the failure | SPEC_ONLY |
| `GOV-45` | CONSENSUS-CRITICAL | the DRep voting stake includes account balance + instant stake + proposal deposits, and drops delegations to unregistered credential DReps | SPEC_ONLY |
| `GOV-46` | CONSENSUS-CRITICAL | SPO voting stake comes from the mark snapshot, not the leader-schedule snapshot | SPEC_ONLY |
| `GOV-47` | CONSENSUS-CRITICAL | enacted PParams reach the ledger via FuturePParams, and only when a ParameterChange or HardForkInitiation was enacted | SPEC_ONLY |
| `GOV-53` | CONSENSUS-CRITICAL | Dijkstra reuses Conway RATIFY/ENACT verbatim, but sub-transactions get their own GovActionId namespace | SPEC_ONLY |
| `GOV-54` | CONSENSUS-CRITICAL | Dijkstra promotes the ref-script parameters and adds Leios parameters — all NetworkGroup + SecurityGroup | SPEC_ONLY |
| `HFK-01` | CONSENSUS-CRITICAL | Byron address bytes are wrapped verbatim into a Shelley bootstrap address, never re-derived | SPEC_ONLY |
| `HFK-02` | CONSENSUS-CRITICAL | TxId hashes are byte-reinterpreted across the Byron/Shelley hash-algorithm boundary | SPEC_ONLY |
| `HFK-04` | CONSENSUS-CRITICAL | Byron genesis/delegation verification keys are never translated — GenDelegs comes 100% from the Shelley genesis file | SPEC_ONLY |
| `HFK-05` | CONSENSUS-CRITICAL | Shelley PParams right after the hard fork come 100% from the Shelley genesis file — there is no Byron→Shelley protocol-parameter mapping function anywhere in the codebase | SPEC_ONLY |
| `HFK-08` | CONSENSUS-CRITICAL | AVVM/bootstrap-redeemer addresses are stashed at the Byron→Shelley boundary, then deleted and refunded to reserves *two hard forks later* at Shelley→Allegra | SPEC_ONLY |
| `HFK-10` | CONSENSUS-CRITICAL | sgSystemStart on mainnet is the *Byron* genesis launch time (2017-09-23), not the Shelley hard-fork date — slot 0 is continuous across the boundary | SPEC_ONLY |
| `HFK-11` | CONSENSUS-CRITICAL | The "submit before end of epoch" boundary is firstSlotNextEpoch − 2 × stabilityWindow, and stabilityWindow = ⌈3k/f⌉ — i.e. effectively ⌈6k/f⌉ slots before the epoch end, not "2k" | SPEC_ONLY |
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
| `HFK-37` | CONSENSUS-CRITICAL | Shelley/Alonzo/Conway genesis hashes are computed as blake2b-256 of the raw file bytes, exactly as read from disk (whitespace-sensitive) | SPEC_ONLY |
| `HFK-38` | CONSENSUS-CRITICAL | The TPraos initial epoch nonce is *literally* Nonce(blake2b-256(shelley-genesis-file-bytes)) — computed in cardano-node's config layer, not in consensus or the ledger | SPEC_ONLY |
| `HFK-41` | CONSENSUS-CRITICAL | EraParams/SafeZone — the consensus-side horizon that bounds when wall-clock↔slot translation is safe, and why it must be a *double* safe zone | SPEC_ONLY |
| `HFK-42` | CONSENSUS-CRITICAL | TriggerHardForkAtVersion on mainnet always equals the next era's eraProtVerLow — and the Shelley-side HFC additionally waits for k *blocks* (not slots) past the PPUP voting deadline before it will report the transition epoch to the Hard Fork Combinator as certain | SPEC_ONLY |
| `HFK-43` | CONSENSUS-CRITICAL | Byron's consensus-side hard-fork-trigger stability check is k *blocks* deep (documented as "2k, not 4k") — a third, distinct threshold from the Byron *ledger*'s own 4k-slot/4-of-7-key confirmation rule (HFK-19/20) | SPEC_ONLY |
| `HFK-45` | CONSENSUS-CRITICAL | Babbage→Conway ledger-state translation silently discards any still-pending genesis-key ProposedPPUpdates from the old PPUP mechanism | SPEC_ONLY |
| `NET-01` | CONSENSUS-CRITICAL | Mux SDU header is 8 bytes big-endian; bit 15 is the *sender's* role, not the protocol's | SPEC_ONLY |
| `NET-17` | CONSENSUS-CRITICAL | Mini-protocol IDs: handshake 0, chain-sync 2, block-fetch 3, tx-submission2 4; NtC uses 5/6/7/9; keep-alive 8, peer-sharing 10 | SPEC_ONLY |
| `NET-19` | CONSENSUS-CRITICAL | ChainSync message tags and list lengths (agency-sensitive) | SPEC_ONLY |
| `NET-21` | CONSENSUS-CRITICAL | Point is [] for origin and [slot, hash] for a block; Tip is [point, blockNo] and origin's blockNo is forced to 0 | SPEC_ONLY |
| `NET-22` | CONSENSUS-CRITICAL | ChainSync headers on the wire are [eraIndex, CBOR-in-CBOR(header)] — and the era index is not the block era tag | SPEC_ONLY |
| `NET-23` | CONSENSUS-CRITICAL | CBOR-in-CBOR is exactly tag 24 + a definite byte string, and the decoder enforces tag 24 | SPEC_ONLY |
| `NET-25` | CONSENSUS-CRITICAL | BlockFetch tags and the BFStreaming self-loop | SPEC_ONLY |
| `NET-27` | CONSENSUS-CRITICAL | TxSubmission2 is inverted — the *receiver* has agency in StIdle and pulls | SPEC_ONLY |
| `RWD-01` | CONSENSUS-CRITICAL | Pre-protocol-version-3, a stake credential receives exactly ONE reward — the minimum under Ord Reward | SPEC_ONLY |
| `RWD-02` | CONSENSUS-CRITICAL | Ord Reward ignores the amount, so a Set Reward deduplicates by (type, pool) and set-union silently drops entries | SPEC_ONLY |
| `RWD-03` | CONSENSUS-CRITICAL | Zero-valued LEADER rewards are deliberately NOT filtered out — they exist to suppress member rewards pre-pv3 | SPEC_ONLY |
| `RWD-04` | CONSENSUS-CRITICAL | UNVERIFIED — the current pv<=2 rule (leader beats member across pools) differs from the historical reference aggregation (smallest pool id wins) | SPEC_ONLY |
| `RWD-05` | CONSENSUS-CRITICAL | From protocol version 7 the reward calculation stops pre-filtering unregistered stake credentials (Shelley Ledger Errata 17.2) | SPEC_ONLY |
| `RWD-06` | CONSENSUS-CRITICAL | Rewards for credentials that are unregistered *at the epoch boundary* go to the TREASURY, not the reserves | SPEC_ONLY |
| `RWD-07` | CONSENSUS-CRITICAL | The protocol version and protocol parameters that govern a reward update are prevPParams, i.e. those in force TWO epoch boundaries earlier | SPEC_ONLY |
| `RWD-08` | CONSENSUS-CRITICAL | maxPool' — exact a0/z0 saturation formula, evaluated in exact Rational and floored once | SPEC_ONLY |
| `RWD-09` | CONSENSUS-CRITICAL | sigma and sigmaA have DIFFERENT denominators, and individualPoolStake has a third | SPEC_ONLY |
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
| `RWD-28` | CONSENSUS-CRITICAL | In the BABBAGE era only, randomnessStabilisationWindow is 3k/f, not 4k/f | SPEC_ONLY |
| `RWD-30` | CONSENSUS-CRITICAL | NEWEPOCH is a complete no-op unless the signalled epoch is exactly succ nesEL | SPEC_ONLY |
| `RWD-31` | CONSENSUS-CRITICAL | Blocks minted in OVERLAY (OBFT) slots are NOT counted in blocksMade | SPEC_ONLY |
| `RWD-33` | CONSENSUS-CRITICAL | POOLREAP activates futureStakePoolParams BEFORE selecting the retiring set, and silently drops futures with no current pool | SPEC_ONLY |
| `RWD-34` | CONSENSUS-CRITICAL | Pool deposit refunds go to the account if it is registered, otherwise to the TREASURY; several pools sharing one account are summed | SPEC_ONLY |
| `RWD-36` | CONSENSUS-CRITICAL | Re-registering a pool CANCELS a pending retirement and overwrites any pending futureStakePoolParams | SPEC_ONLY |
| `RWD-37` | CONSENSUS-CRITICAL | Reaping a pool CLEARS the stake-pool delegation of every one of its delegators | SPEC_ONLY |
| `RWD-40` | CONSENSUS-CRITICAL | MIR to unregistered credentials is SILENTLY DROPPED at the epoch boundary, and the whole MIR is all-or-nothing | SPEC_ONLY |
| `RWD-41` | CONSENSUS-CRITICAL | MIR certificate accumulation semantics change at protocol version 5 (override -> add, negatives allowed, pot-to-pot transfers) | SPEC_ONLY |
| `RWD-45` | CONSENSUS-CRITICAL | non-integral exp'/ln'/(***) operate on a 34-decimal-digit fixed-point type with a hand-rolled continued fraction and Taylor series | SPEC_ONLY |
| `RWD-46` | CONSENSUS-CRITICAL | ActiveSlotCoeff caches floor(10^34 * ln'(1 - f)) and special-cases f == 1 | SPEC_ONLY |
| `RWD-47` | CONSENSUS-CRITICAL | In Conway, treasury withdrawals, gov-action deposit refunds and donations are applied AFTER SNAP, so SPO voting stake lags DRep voting stake by one epoch (issue #5014) | SPEC_ONLY |
| `RWD-48` | CONSENSUS-CRITICAL | Dijkstra adds a maxPledgeLeverage cap to maxPool' (CIP-50); it is SNothing in every earlier era | SPEC_ONLY |
| `SCR-01` | CONSENSUS-CRITICAL | LangDepView for PlutusV1 double-encodes BOTH the tag and the cost model | SPEC_ONLY |
| `SCR-02` | CONSENSUS-CRITICAL | PlutusV1 cost models use an indefinite-length CBOR array inside the language view | SPEC_ONLY |
| `SCR-03` | CONSENSUS-CRITICAL | encodeLangViews sorts by tag length first, so PlutusV1 sorts *last* | SPEC_ONLY |
| `SCR-04` | CONSENSUS-CRITICAL | the script-integrity preimage is a bare concatenation, and empty TxDats contributes zero bytes | SPEC_ONLY |
| `SCR-05` | CONSENSUS-CRITICAL | the redeemers and datums fed into the hash are the as-received wire bytes (memoised), not a re-encoding | SPEC_ONLY |
| `SCR-06` | CONSENSUS-CRITICAL | the script integrity hash is absent iff all three of redeemers, datums and languages are empty | SPEC_ONLY |
| `SCR-08` | CONSENSUS-CRITICAL | a language with no cost model still produces a language view, encoded as CBOR null | SPEC_ONLY |
| `SCR-09` | CONSENSUS-CRITICAL | cost model parameters are a positional list; the order comes from Plutus, and six PlutusV1 genesis names are legacy aliases | SPEC_ONLY |
| `SCR-10` | CONSENSUS-CRITICAL | too few parameters — hard decode failure before PV9, silently accepted from PV9 (missing params default to maxBound) | SPEC_ONLY |
| `SCR-11` | CONSENSUS-CRITICAL | extra parameters are stored verbatim, hashed, and ignored by the evaluator | SPEC_ONLY |
| `SCR-12` | CONSENSUS-CRITICAL | cost models for unknown languages round-trip through costModelsUnknown, and an update erases the unknown entry for a language that becomes valid | SPEC_ONLY |
| `SCR-14` | CONSENSUS-CRITICAL | ExUnits has no total order; all limit checks are pointwise | SPEC_ONLY |
| `SCR-15` | CONSENSUS-CRITICAL | totExUnits sums the redeemer-declared budgets, not measured usage; block total includes phase-2-invalid transactions | SPEC_ONLY |
| `SCR-17` | CONSENSUS-CRITICAL | txscriptfee rounds up on the sum, not per component | SPEC_ONLY |
| `SCR-18` | CONSENSUS-CRITICAL | Alonzo PlutusV1 silently drops Byron inputs and Byron outputs from the context; every later era raises a translation error | SPEC_ONLY |
| `SCR-19` | CONSENSUS-CRITICAL | PlutusV1/V2 in Babbage: reference inputs, inline datums and reference scripts are translation *failures*, with distinct error constructors | SPEC_ONLY |
| `SCR-20` | CONSENSUS-CRITICAL | PlutusV1 in Conway drops the reference-script restriction but keeps the inline-datum one, and *validates* reference inputs it does not expose | SPEC_ONLY |
| `SCR-21` | CONSENSUS-CRITICAL | PlutusV1/V2 in Conway reject Conway-only *body fields*, with one error each and a fixed check order | SPEC_ONLY |
| `SCR-22` | CONSENSUS-CRITICAL | PlutusV3 in Conway: certificate deposits are omitted during the bootstrap phase (pvMajor == 9 exactly) | SPEC_ONLY |
| `SCR-23` | CONSENSUS-CRITICAL | PlutusV3 in Conway rejects a reference input that is also a spending input — but only from PV11 | SPEC_ONLY |
| `SCR-24` | CONSENSUS-CRITICAL | txInfoMint carries an explicit zero-lovelace entry | SPEC_ONLY |
| `SCR-25` | CONSENSUS-CRITICAL | validityInterval → POSIX range: the upper bound is inclusive when there is no lower bound, in Alonzo and Babbage only | SPEC_ONLY |
| `SCR-26` | CONSENSUS-CRITICAL | slot → POSIX time is truncate(seconds * 1000) on an exact rational, via epochInfoSlotToUTCTime | SPEC_ONLY |
| `SCR-28` | CONSENSUS-CRITICAL | txInfoData and txInfoWdrl are ordered by ledger Ord, not by wire order | SPEC_ONLY |
| `SCR-29` | CONSENSUS-CRITICAL | PlutusV2/V3 txInfoRedeemers is built from all redeemers, and an unresolvable pointer fails the whole context | SPEC_ONLY |
| `SCR-32` | CONSENSUS-CRITICAL | redeemer indices are indices into ledger-sorted collections, and the withdrawal order puts script credentials first — the opposite of the serialised address order | SPEC_ONLY |
| `SCR-34` | CONSENSUS-CRITICAL | duplicate certificates get the index of their first occurrence — in Alonzo and Babbage only | SPEC_ONLY |
| `SCR-36` | CONSENSUS-CRITICAL | a datum witness is required only for PlutusV1/V2 spending scripts; PlutusV3 needs none (CIP-69) and an inline datum satisfies the requirement | SPEC_ONLY |
| `SCR-38` | CONSENSUS-CRITICAL | the datum handed to a spending script prefers the inline datum over a witness datum | SPEC_ONLY |
| `SCR-39` | CONSENSUS-CRITICAL | reference scripts are resolved from spending ∪ reference inputs, keyed by recomputed hashScript | SPEC_ONLY |
| `SCR-41` | CONSENSUS-CRITICAL | the reference-script size used for fees counts duplicates, and the block-level accounting changes at PV10→PV11 | SPEC_ONLY |
| `SCR-42` | CONSENSUS-CRITICAL | phase-2 failure keeps different state in Alonzo vs Babbage/Conway | SPEC_ONLY |
| `SCR-43` | CONSENSUS-CRITICAL | the collateral return output's TxIx is the number of outputs, saturating at maxBound :: Word16 | SPEC_ONLY |
| `SCR-46` | CONSENSUS-CRITICAL | IsValid semantics — a tag that disagrees with evaluation is a phase-1 failure, and Alonzo silently skips evaluation on translation errors | SPEC_ONLY |
| `SCR-48` | CONSENSUS-CRITICAL | Timelock time predicates are inclusive and are False when the transaction omits the corresponding bound | SPEC_ONLY |
| `SCR-49` | CONSENSUS-CRITICAL | RequireMOf takes a signed Int; M <= 0 is vacuously true and M > n is false, with early exit | SPEC_ONLY |
| `SCR-52` | CONSENSUS-CRITICAL | the language set is derived from the needed and provided Plutus scripts, which includes reference scripts | SPEC_ONLY |
| `UTX-03` | CONSENSUS-CRITICAL | Multiple transitionRules are a disjunction; a success discards all other rules' failures | SPEC_ONLY |
| `UTX-07` | CONSENSUS-CRITICAL | Shelley ttl is inclusive — ttl == currentSlot is valid (and the source comment is misleading) | SPEC_ONLY |
| `UTX-08` | CONSENSUS-CRITICAL | Allegra+ ValidityInterval — inclusive lower bound, exclusive upper bound; SNothing is ±∞ | SPEC_ONLY |
| `UTX-10` | CONSENSUS-CRITICAL | ValueNotConservedUTxO — the exact consumed/produced split, including the mint-sign convention | SPEC_ONLY |
| `UTX-11` | CONSENSUS-CRITICAL | Key-deregistration refunds use the stored deposit, not the current keyDeposit pparam | SPEC_ONLY |
| `UTX-12` | CONSENSUS-CRITICAL | Pool deposits — none for a re-registration, and none for a duplicate within one tx | SPEC_ONLY |
| `UTX-13` | CONSENSUS-CRITICAL | Mary/Allegra OutputTooSmallUTxO uses pointwise (<), so any multi-asset output escapes the min-UTxO check | SPEC_ONLY |
| `UTX-15` | CONSENSUS-CRITICAL | MaxTxSizeUTxO compares against a size that omits the IsValid flag (Alonzo+) | SPEC_ONLY |
| `UTX-16` | CONSENSUS-CRITICAL | Min-fee formulas differ per era; Conway adds a tiered, exponentially growing reference-script fee | SPEC_ONLY |
| `UTX-17` | CONSENSUS-CRITICAL | TooManyCollateralInputs is not checked at all in the Alonzo era | SPEC_ONLY |
| `UTX-19` | CONSENSUS-CRITICAL | InsufficientCollateral uses balance × 100 >= fee × collateralPercentage (no division) | SPEC_ONLY |
| `UTX-22` | CONSENSUS-CRITICAL | BabbageNonDisjointRefInputs is enforced only at protocol versions 9 and 10 | SPEC_ONLY |
| `UTX-26` | CONSENSUS-CRITICAL | On IsValid False in Alonzo, the fee taken is the entire ada content of the collateral inputs | SPEC_ONLY |
| `UTX-27` | CONSENSUS-CRITICAL | On IsValid False in Babbage+, the collateral return becomes a new UTxO entry at index \|outputs\| | SPEC_ONLY |
| `UTX-28` | CONSENSUS-CRITICAL | IsValid False skips CERTS, GOV, the treasury-value check, the ref-script-size check and the treasury donation | SPEC_ONLY |
| `UTX-33` | CONSENSUS-CRITICAL | A bootstrap witness's key hash is blake2b-224(SHA3-256(prefix ‖ vkey ‖ chainCode ‖ raw attribute bytes)) | SPEC_ONLY |
| `UTX-39` | CONSENSUS-CRITICAL | Redeemer indices for duplicate certificates use the index of the *first* occurrence | SPEC_ONLY |
| `UTX-41` | CONSENSUS-CRITICAL | A withdrawal must be exactly the full account balance; 0 from a zero-balance registered account is valid | SPEC_ONLY |
| `UTX-42` | CONSENSUS-CRITICAL | Withdrawals are validated and drained before the certificates, against the pre-CERTS account state | SPEC_ONLY |
| `UTX-43` | CONSENSUS-CRITICAL | Conway ≥ pv 10 additionally requires every key-hash withdrawal account to be delegated to *some* DRep | SPEC_ONLY |
| `UTX-44` | CONSENSUS-CRITICAL | Certificates are applied in list order via a right-fold, and each one sees the state after all earlier ones | SPEC_ONLY |
| `UTX-45` | CONSENSUS-CRITICAL | Conway DELEG — the *deposit* is checked against ppKeyDeposit but the *refund* against the stored deposit, and both checks have version-gated constructors | SPEC_ONLY |
| `UTX-46` | CONSENSUS-CRITICAL | The Conway DRep-delegation bug is deliberately preserved below pv 10 | SPEC_ONLY |
| `UTX-48` | CONSENSUS-CRITICAL | Pointer addresses stop contributing stake in Conway, but remain spendable | SPEC_ONLY |
| `UTX-50` | CONSENSUS-CRITICAL | Byron outputs and Byron inputs are silently dropped from the PlutusV1 script context in Alonzo | SPEC_ONLY |
| `UTX-51` | CONSENSUS-CRITICAL | Conway pv 9 omits the deposit from RegDepositTxCert/UnRegDepositTxCert in the script context | SPEC_ONLY |
| `UTX-52` | CONSENSUS-CRITICAL | Dijkstra introduces sub-transactions; LEDGER runs SUBLEDGERS first, then ENTITIES, GOV, UTXOW | SPEC_ONLY |
| `UTX-53` | CONSENSUS-CRITICAL | Dijkstra checks inputs against the UTxO twice — original and current | SPEC_ONLY |
| `UTX-54` | CONSENSUS-CRITICAL | Dijkstra value conservation is batch-wide, plus a second "legacy mode" top-level check | SPEC_ONLY |
| `UTX-55` | CONSENSUS-CRITICAL | Dijkstra relaxes withdrawals from "drain exactly" to "≤ balance" (except in legacy mode), and adds a batch-wide cap | SPEC_ONLY |
| `UTX-56` | CONSENSUS-CRITICAL | Dijkstra certificate refunds come from the certificate, not the ledger state | SPEC_ONLY |
| `UTX-60` | CONSENSUS-CRITICAL | LEDGERS/LEDGER order — UTXOW receives the certificate state from before the certificates were applied | SPEC_ONLY |
| `ADR-06` | VALIDITY | Strict pointer decoding (decodePtr, PV>=9) bounds Word32/Word16 by TOTAL VALUE, but still tolerates overlong (non-minimal) byte encodings up to the maximum group count — only a 4th/6th continuation byte is a hard failure | SPEC_ONLY |
| `ADR-11` | VALIDITY | decompactAddr always uses the FULLY lenient decoder (True True) regardless of protocol version, and PANICS (Haskell error, uncatchable as a normal failure) if decoding somehow fails | SPEC_ONLY |
| `ADR-13` | VALIDITY | Byron address outer CBOR wrapper requires tag(24), strictly, everywhere | SPEC_ONLY |
| `ADR-14` | VALIDITY | Byron address CRC32 is verified unconditionally on every decode (no lenient skip) | SPEC_ONLY |
| `ADR-19` | VALIDITY | Attribute-size limits differ by era/layer — Byron tx validation caps at <128 bytes (unknown attrs only); Shelley UTxO rule caps at >64 bytes (deriv-path + unknown attrs combined) — DO NOT conflate the two numbers | SPEC_ONLY |
| `ADR-21` | VALIDITY | AddrType/AddrSpendingData decode canonically and reject unknown tags; tag 1 ("script") is reserved-but-dead | SPEC_ONLY |
| `ADR-29` | VALIDITY | AnchorDataHash hashes arbitrary off-chain fetched content, not ledger CBOR — decode path also PV-gated | SPEC_ONLY |
| `ADR-30` | VALIDITY | PoolMetadataHash size is UNVALIDATED before protocol version 4.0, capped at 32 bytes only from PV > 4.0 onward | SPEC_ONLY |
| `ADR-42` | VALIDITY | Separate, OPTIONAL TxBody-level network-id field (WrongNetworkInTxBody) — Alonzo era onward only, defaults to "always passes" when absent | SPEC_ONLY |
| `CBOR-08` | VALIDITY | Shelley ttl (key 3) is mandatory and always written, default SlotNo maxBound | SPEC_ONLY |
| `CBOR-09` | VALIDITY | Encoder omits empty collections; only Conway+ decoders reject an explicitly-empty field | SPEC_ONLY |
| `CBOR-10` | VALIDITY | Conway/Dijkstra key 22 (treasury donation) — encoder omits 0, decoder rejects 0 | SPEC_ONLY |
| `CBOR-12` | VALIDITY | Sparse-map decoders reject duplicate keys and unknown keys — with different error text per era family | SPEC_ONLY |
| `CBOR-27` | VALIDITY | Sized records the byte span CONSUMED WHILE DECODING; mkSized re-encodes | SPEC_ONLY |
| `CBOR-28` | VALIDITY | Nested CBOR (tag 24) — the inner bytes are re-serialised at the CURRENT encoding version and the decoder demands full consumption | SPEC_ONLY |
| `CBOR-30` | VALIDITY | decodeBytes / decodeString accept indefinite-length (chunked) strings ONLY from PV 12, and silently concatenate | SPEC_ONLY |
| `CBOR-32` | VALIDITY | Metadatum rejects bignum tags 2/3 and every other non-basic token type | SPEC_ONLY |
| `CBOR-33` | VALIDITY | Metadatum re-encodes as DEFINITE length, preserves list/map ORDER and DUPLICATES | SPEC_ONLY |
| `CBOR-34` | VALIDITY | MaryValue — ada-only encodes as a BARE integer; [coin, {}] is accepted pre-PV12 and normalises away | SPEC_ONLY |
| `CBOR-36` | VALIDITY | The mint quantity decoder rejects bignums and bounds to Int64 | SPEC_ONLY |
| `CBOR-37` | VALIDITY | AssetName is bounded at 32 bytes with a specific error, and it is a bare bytestring | SPEC_ONLY |
| `CBOR-40` | VALIDITY | The 7-bit varint used inside pointer addresses has width checks on the FIRST byte | SPEC_ONLY |
| `CBOR-41` | VALIDITY | Rational — tag 30 added at PV 9, denominator checks differ by version | SPEC_ONLY |
| `CBOR-42` | VALIDITY | allowTag fails on a *different* tag; assertTag fails on *no* tag | SPEC_ONLY |
| `CBOR-43` | VALIDITY | Maybe/StrictMaybe are encoded as a 0- or 1-element ARRAY, not null | SPEC_ONLY |
| `CBOR-44` | VALIDITY | PV 12 relaxes fixed-arity records to accept indefinite arrays — but only where a decoder was explicitly changed | SPEC_ONLY |
| `CBOR-45` | VALIDITY | decodeAnnSet — tag allowed from PV 9, duplicates rejected only from PV 12 | SPEC_ONLY |
| `CBOR-46` | VALIDITY | Url / DnsName byte bound rises from 64 to 128 at PV 9 | SPEC_ONLY |
| `CBOR-47` | VALIDITY | CostModels decoding becomes fully lenient at PV 9 — length checks only exist before that | SPEC_ONLY |
| `CBOR-48` | VALIDITY | ExUnits fields are bounded by maxBound :: Int64 even though the type is Natural | SPEC_ONLY |
| `CBOR-49` | VALIDITY | decodeFull rejects leftover bytes; unsafeDeserialize does NOT | SPEC_ONLY |
| `CBOR-51` | VALIDITY | OutputVRF length is only checked from PV 12 | SPEC_ONLY |
| `CBOR-54` | VALIDITY | Sum/Rec encodings — sum constructors are [tag, fields…] with the tag counted in the array length | SPEC_ONLY |
| `CBOR-55` | VALIDITY | Nonce is a sum whose *nothing* case is a 1-element array | SPEC_ONLY |
| `CBOR-56` | VALIDITY | IPv4/IPv6 are encoded LITTLE-ENDIAN inside a bytestring | SPEC_ONLY |
| `CBOR-59` | VALIDITY | Natural encoding round-trips through Integer, and decodeNatural rejects negatives after the fact | SPEC_ONLY |
| `CBOR-62` | VALIDITY | The redeemers MAP form does NOT reject duplicate keys, even at PV 12 | SPEC_ONLY |
| `CBOR-65` | VALIDITY | Alonzo/Babbage accept EMPTY witness-set fields, including a known decoder bug on keys 6 and 7 | SPEC_ONLY |
| `CBOR-68` | VALIDITY | Aux-data key 1 (native scripts) APPENDS instead of replacing | SPEC_ONLY |
| `CBOR-70` | VALIDITY | guardPlutus gates each language behind a minimum protocol version | SPEC_ONLY |
| `CBOR-72` | VALIDITY | BootstrapWitness chain code must be exactly 32 bytes only from PV 12 | SPEC_ONLY |
| `CBOR-73` | VALIDITY | Metadatum integers are bounded to the exact CBOR range -2^64 .. 2^64-1 | SPEC_ONLY |
| `CBOR-74` | VALIDITY | MaryValue's compact size has a documented WRONG branch that is nevertheless live | SPEC_ONLY |
| `CBOR-76` | VALIDITY | Duplicate delegation certificates decode fine before Conway and fail from Conway | SPEC_ONLY |
| `CBOR-78` | VALIDITY | A Set may legitimately arrive in FOUR shapes at PV >= 9, and duplicate detection must span all four | SPEC_ONLY |
| `FEE-09` | VALIDITY | isMultiAssetSmallEnough (Word16 compact-offset limit, 65535) is a SEPARATE hard cap from maxValSize | SPEC_ONLY |
| `FEE-11` | VALIDITY | MultiAsset equality treats a stored zero as equal to "absent" — but Val.size counts it as a real entry | SPEC_ONLY |
| `FEE-13` | VALIDITY | canonicalMapUnion (MultiAsset's <>) self-prunes results that sum to exactly zero | SPEC_ONLY |
| `FEE-15` | VALIDITY | Pool re-registration never re-charges or refunds the deposit — deposit is fixed at first registration | SPEC_ONLY |
| `FEE-17` | VALIDITY | Conway DRep deposit is validated with EXACT equality, not "at least" | SPEC_ONLY |
| `FEE-18` | VALIDITY | DRep deposit is never auto-refunded on expiry/inactivity — requires an explicit UnRegDRep cert whose refund value must exactly match the stored deposit | SPEC_ONLY |
| `FEE-20` | VALIDITY | Conway stake-key registration/deregistration deposit fields are OPTIONAL (StrictMaybe Coin) for Shelley-cert backward compatibility — only checked when present | SPEC_ONLY |
| `FEE-22` | VALIDITY | Alonzo collateral sufficiency check is done by cross-multiplication (no division); the reported required-collateral figure uses ceiling division | SPEC_ONLY |
| `FEE-24` | VALIDITY | All collateral validation (script-locked address, non-ADA, sufficiency, totalCollateral/return checks) is skipped entirely when the transaction has zero redeemers | SPEC_ONLY |
| `FEE-32` | VALIDITY | ada cannot be minted — enforced structurally by the Mint field's type, not by a runtime check | SPEC_ONLY |
| `FEE-38` | VALIDITY | txNonDistinctRefScriptsSize double-counts a reference script used by two different UTxO entries, but dedups an input that is both a spending input and a reference input | SPEC_ONLY |
| `FEE-42` | VALIDITY | maxTxExUnits (per-transaction, pointwise) and maxBlockExUnits (block-wide sum, pointwise) are two structurally separate checks enforced in two different STS rules | SPEC_ONLY |
| `FEE-44` | VALIDITY | MultiAsset's canonical-map pointwise equality has an asymmetric recursion bug: a non-canonical zero entry is treated inconsistently depending on which side of the comparison it's on | SPEC_ONLY |
| `GOV-04` | VALIDITY | pools that voted but are absent from the pool distribution contribute nothing | SPEC_ONLY |
| `GOV-08` | VALIDITY | many cold credentials sharing one hot credential produce many votes | SPEC_ONLY |
| `GOV-11` | VALIDITY | InfoAction can never be ratified or enacted | SPEC_ONLY |
| `GOV-17` | VALIDITY | bootstrap proposal whitelist and DRep vote ban | SPEC_ONLY |
| `GOV-20` | VALIDITY | proposal deposit must equal the current govActionDeposit exactly | SPEC_ONLY |
| `GOV-22` | VALIDITY | votes are legal while curEpoch <= gasExpiresAfter, but a vote cast in the final legal epoch can never be counted | SPEC_ONLY |
| `GOV-27` | VALIDITY | proposal submission is rejected unless the parent is the current root or an existing node of the same tree | SPEC_ONLY |
| `GOV-30` | VALIDITY | post-bootstrap, the return account and all withdrawal accounts must exist at proposal time | SPEC_ONLY |
| `GOV-33` | VALIDITY | ZeroTreasuryWithdrawals checks the total, not each entry | SPEC_ONLY |
| `GOV-36` | VALIDITY | elected committee members may serve through their expiry epoch inclusive — the maxTermLength = 0 case | SPEC_ONLY |
| `GOV-37` | VALIDITY | CommitteeState entries survive re-election — a resigned member must be *removed* before re-adding | SPEC_ONLY |
| `GOV-38` | VALIDITY | hot-key authorisation is allowed for members of *pending* UpdateCommittee proposals; at PV≥11 such members still cannot vote | SPEC_ONLY |
| `GOV-39` | VALIDITY | DRep registration deposit must match the current param; unregistration refund must match the stored deposit | SPEC_ONLY |
| `GOV-42` | VALIDITY | voting refreshes the DRep's expiry for every DRep that voted in the transaction | SPEC_ONLY |
| `GOV-44` | VALIDITY | vote replacement, same-transaction voting, and vote removal for DReps unregistered in the same tx | SPEC_ONLY |
| `GOV-48` | VALIDITY | HardForkInitiation — pvCanFollow and the "too high major" special case | SPEC_ONLY |
| `GOV-49` | VALIDITY | guardrails-script hash must match the constitution's, exactly, for TreasuryWithdrawals and ParameterChange only | SPEC_ONLY |
| `GOV-50` | VALIDITY | ppuWellFormed — the "no zero" list, and its two protocol-version-gated clauses | SPEC_ONLY |
| `GOV-52` | VALIDITY | the deposit field on reg/unreg stake certs is optional; the *unregistration* refund must match the recorded deposit, not the parameter | SPEC_ONLY |
| `GOV-56` | VALIDITY | %? returns 0 on a zero denominator — "nobody can vote" is a rejection, not an acceptance | SPEC_ONLY |
| `GOV-57` | VALIDITY | ensPrevGovActionIds is derived from the proposal-forest roots, not stored independently | SPEC_ONLY |
| `GOV-58` | VALIDITY | all epoch arithmetic is unchecked Word64 — addEpochInterval overflows and binOpEpochNo (-) underflows by wrapping | SPEC_ONLY |
| `HFK-03` | VALIDITY | Zero-value Byron outputs are silently dropped, not carried into the Shelley UTxO | SPEC_ONLY |
| `HFK-06` | VALIDITY | nesBprev/nesBcur (blocks-made history) reset to empty at the Byron→Shelley boundary | SPEC_ONLY |
| `HFK-07` | VALIDITY | The Shelley reserves pot at the boundary is maxLovelaceSupply − sum(translated UTxO), and the treasury starts at exactly 0 | SPEC_ONLY |
| `HFK-12` | VALIDITY | The *randomness*-stabilisation window uses a different multiple (⌈4k/f⌉) — do not confuse it with the PPUP stability window | SPEC_ONLY |
| `HFK-18` | VALIDITY | nOpt = 0 is only legal as a ParameterChange value *before* protocol version 11 | SPEC_ONLY |
| `HFK-23` | VALIDITY | A ProposedPPUpdates proposal that is "in flight" across the Mary→Alonzo boundary loses all new Alonzo-only field values — they become SNothing, not genesis-sourced | SPEC_ONLY |
| `HFK-24` | VALIDITY | The d (decentralization) and extraEntropy protocol parameters are dropped entirely at the Alonzo→Babbage boundary (PV7), not later | SPEC_ONLY |
| `HFK-25` | VALIDITY | coinsPerUTxOWord → coinsPerUTxOByte is a genuine unit conversion (divide by 8, round down) for the real PParams translation — mainnet's exact value is 34482 → 4310 | SPEC_ONLY |
| `HFK-26` | VALIDITY | A *second*, non-dividing coinsPerUTxOWord→coinsPerUTxOByte conversion function exists for upgrading an already-signed transaction body — using it instead of the dividing conversion (or vice versa) is wrong | SPEC_ONLY |
| `HFK-29` | VALIDITY | Every account's DRep delegation is forced to Nothing at the Babbage→Conway boundary | SPEC_ONLY |
| `HFK-32` | VALIDITY | The Conway genesis's PlutusV3 cost model is *merged* into the carried-forward (Babbage) cost-models map, not used to replace it | SPEC_ONLY |
| `HFK-34` | VALIDITY | UNVERIFIED / historical-changelog discrepancy — a documented "clear zero-value TxOuts upon translation into Conway" behaviour is not present in the current TranslateEra ConwayEra UTxO source | SPEC_ONLY |
| `HFK-35` | VALIDITY | Conway→Dijkstra: any in-progress DRep-pulsing computation is forcibly completed at the boundary, not translated incrementally | SPEC_ONLY |
| `HFK-44` | VALIDITY | NonZero's non-zero invariant is enforced only at decode time, not at construction time, and the wrapper is wire-transparent (no CBOR/JSON envelope) | SPEC_ONLY |
| `HFK-46` | VALIDITY | Legacy pointer-address (Ptr) instant-stake balances have no representation in Conway and are silently dropped at the Babbage/Conway boundary | SPEC_ONLY |
| `NET-30` | VALIDITY | TxIdAndSize is [txId, uint32] inside a definite 2-element array, and the size must be exact | SPEC_ONLY |
| `RWD-18` | VALIDITY | poolRelativePledge uses raw % while its neighbours use the zero-guarded %? | SPEC_ONLY |
| `RWD-26` | VALIDITY | A Ptr's slot component is truncated to 32 bits when the pointer is created | SPEC_ONLY |
| `RWD-35` | VALIDITY | Retirement epoch must satisfy currentEpoch < e <= currentEpoch + eMax (both bounds strict/inclusive as written) | SPEC_ONLY |
| `RWD-38` | VALIDITY | Delegating to an unregistered pool is a predicate failure; certificate effects are sequential within a transaction and across transactions in a block | SPEC_ONLY |
| `RWD-39` | VALIDITY | De-registering a stake credential with a non-zero reward balance is INVALID; withdrawals are drained before certificates run | SPEC_ONLY |
| `RWD-42` | VALIDITY | MIR certificates have a hard slot deadline of ONE stability window before the next epoch | SPEC_ONLY |
| `RWD-49` | VALIDITY | ssTotalActiveStake is clamped to a minimum of 1 lovelace, and the empty snapshot uses that clamp | SPEC_ONLY |
| `SCR-13` | VALIDITY | per-language parameter counts and the language-availability gate | SPEC_ONLY |
| `SCR-16` | VALIDITY | ExUnits fields are Natural on the wire but bounded by maxBound :: Int64 | SPEC_ONLY |
| `SCR-27` | VALIDITY | required signers appear in the context in key-hash byte order, and are also witness-required | SPEC_ONLY |
| `SCR-30` | VALIDITY | reference inputs are in the V2/V3 context but their *outputs* go through the V2 translator (Byron reference input ⇒ failure) | SPEC_ONLY |
| `SCR-33` | VALIDITY | an out-of-range or unmatched redeemer pointer is ExtraRedeemers (phase 1), computed by *symmetric difference* | SPEC_ONLY |
| `SCR-37` | VALIDITY | the set of allowed supplemental datums widened in Babbage to include reference inputs and the collateral-return output | SPEC_ONLY |
| `SCR-40` | VALIDITY | a script supplied both as a reference script and as a witness is an ExtraneousScriptWitnessesUTXOW failure | SPEC_ONLY |
| `SCR-44` | VALIDITY | the "collateral must be ada-only" check is relaxed in Babbage and its failure order differs from Alonzo | SPEC_ONLY |
| `SCR-45` | VALIDITY | totalCollateral, when present, must equal the balance exactly, and the collateral-percentage check is 100 * balance >= collPerc * fee | SPEC_ONLY |
| `SCR-50` | VALIDITY | MultiSig and Timelock share tags 0–3 so Shelley scripts deserialise unchanged in Allegra+, but the script hash prefix differs by nothing — the hash is stable across eras | SPEC_ONLY |
| `SCR-51` | VALIDITY | native scripts are validated only when needed, and only against the transaction's VKey witnesses | SPEC_ONLY |
| `UTX-04` | VALIDITY | whenFailureFree gating means Plutus scripts are not run when an earlier UTXOS predicate failed | SPEC_ONLY |
| `UTX-09` | VALIDITY | InputSetEmptyUTxO is never relaxed — Conway and Dijkstra both keep it | SPEC_ONLY |
| `UTX-14` | VALIDITY | OutputBootAddrAttrsTooBig measures only the derivation path + *unknown* attributes, and the bound is > 64 | SPEC_ONLY |
| `UTX-18` | VALIDITY | The whole collateral block is skipped when the redeemer map is empty | SPEC_ONLY |
| `UTX-20` | VALIDITY | Babbage collateral may hold multi-assets iff the collateral return absorbs them | SPEC_ONLY |
| `UTX-21` | VALIDITY | IncorrectTotalCollateralField compares against the net balance including the return | SPEC_ONLY |
| `UTX-23` | VALIDITY | ExUnitsTooBigUTxO is componentwise (pointWiseExUnits (<=)), not a scalar comparison | SPEC_ONLY |
| `UTX-24` | VALIDITY | OutsideForecast only fires when the tx has redeemers and a SJust invalidHereafter | SPEC_ONLY |
| `UTX-25` | VALIDITY | Network-ID checks are three separate predicates, and an absent txNetworkId is always fine | SPEC_ONLY |
| `UTX-31` | VALIDITY | witsVKeyNeeded silently ignores inputs that are not in the UTxO | SPEC_ONLY |
| `UTX-32` | VALIDITY | Collateral inputs do need vkey witnesses (via spendableInputsTxBodyF) | SPEC_ONLY |
| `UTX-34` | VALIDITY | Extraneous script witnesses are a failure; extraneous vkey witnesses are not | SPEC_ONLY |
| `UTX-35` | VALIDITY | Shelley/Alonzo validate all provided native scripts; Babbage+ validates only the needed ones | SPEC_ONLY |
| `UTX-36` | VALIDITY | Babbage+ — supplying a script in the witness set that is *also* available as a reference script is ExtraneousScriptWitnessesUTXOW | SPEC_ONLY |
| `UTX-37` | VALIDITY | The auxiliary-data check is a strict four-way case; InvalidMetadata is unreachable before Alonzo | SPEC_ONLY |
| `UTX-40` | VALIDITY | Genesis-key witnesses are only required for update proposals whose key is already a known genesis delegate | SPEC_ONLY |
| `UTX-47` | VALIDITY | Shelley genesis delegation checks the delegate and VRF hashes against current and future delegations, excluding the same genesis key | SPEC_ONLY |
| `UTX-49` | VALIDITY | Ptr construction truncates the slot to Word32, and the *lenient* decoder clamps out-of-range pointers to (0,0,0) | SPEC_ONLY |
| `UTX-57` | VALIDITY | Dijkstra — other confirmed rule changes relative to Conway | SPEC_ONLY |
| `ADR-12` | INTEROP | Concrete Shelley address golden test vectors (ground truth for header byte + payload layout, real key material) | SPEC_ONLY |
| `ADR-16` | INTEROP | The CBOR encoding of NetworkMagic INSIDE an address attribute differs from standalone NetworkMagic encoding | SPEC_ONLY |
| `ADR-20` | INTEROP | Byron address golden test vector, fully decoded (ground truth for CBOR shape + hash + CRC) | SPEC_ONLY |
| `ADR-23` | INTEROP | Full hash-type inventory, with one inconsistency (VRF key hash uses HASH not ADDRHASH) and one non-typed exception (PoolMetadataHash) | SPEC_ONLY |
| `ADR-32` | INTEROP | MemoBytes Eq/Ord compare BOTH cached bytes AND decoded value — a structural-equality trap distinct from the hashing trap | SPEC_ONLY |
| `ADR-39` | INTEROP | Byron addresses ARE base58-encoded inside cardano-ledger itself (not just in cardano-cli), using the Bitcoin alphabet, over the FULL CBOR-serialized (tag-24+CRC) address | SPEC_ONLY |
| `ADR-44` | INTEROP | Shelley-onward CDDL specs define address = bytes — fully opaque, ZERO structural checking; the header-byte bit layout exists ONLY as a prose comment, not a machine-checkable rule | SPEC_ONLY |
| `ADR-46` | INTEROP | decodeFullDecoder (the CBOR strict baseline used almost everywhere) rejects ANY leftover bytes — makes address-decoder leniency (researched separately) a deliberate, narrow exception rather than general codebase policy | SPEC_ONLY |
| `CBOR-03` | INTEROP | The encodeSet/encodeMap/encodeList HADDOCK for PV < 2 contradicts the code | SPEC_ONLY |
| `CBOR-11` | INTEROP | Allegra key 9 (mint) is () and decodes CBOR null | SPEC_ONLY |
| `CBOR-23` | INTEROP | MemoBytes equality and ordering compare BYTES first — not just content | SPEC_ONLY |
| `CBOR-31` | INTEROP | There is NO 64-byte bytestring chunking rule in the ledger — the 64-byte limits are metadata VALUE limits | SPEC_ONLY |
| `CBOR-52` | INTEROP | Mempool transactions on the wire are wrapped in tag 24 (CBOR-in-CBOR) | SPEC_ONLY |
| `CBOR-53` | INTEROP | Credential serialisation is deliberately UNVERSIONED (node-to-client compatibility) | SPEC_ONLY |
| `CBOR-58` | INTEROP | SlotNo, BlockNo and WithOrigin go through the serialise package, not EncCBOR | SPEC_ONLY |
| `CBOR-67` | INTEROP | Allegra NEVER emits the bare-map aux-data shape, but accepts it (with scripts forced empty) | SPEC_ONLY |
| `CBOR-77` | INTEROP | The Haskell round-trip harness enforces DECODE-THEN-ENCODE BYTE IDENTITY — mirror it as your primary conformance test | SPEC_ONLY |
| `FEE-04` | INTEROP | Word<->byte coinsPerUTxOWord/coinsPerUTxOByte conversion floors, and has two different rounding paths | SPEC_ONLY |
| `FEE-07` | INTEROP | maxValSize is a HARDCODED CONSTANT (4000) in Allegra/Mary, only becomes a real protocol parameter from Alonzo | SPEC_ONLY |
| `FEE-21` | INTEROP | Protocol-version-gated predicate-failure constructor swap at PV>=11 for incorrect deposits/refunds (same validation, different error type) | SPEC_ONLY |
| `FEE-26` | INTEROP | Coin is unbounded signed Integer, but the on-chain CompactForm Coin is Word64 | SPEC_ONLY |
| `FEE-31` | INTEROP | UnitInterval/NonNegativeInterval/PositiveUnitInterval/PositiveInterval are backed by Ratio Word64, not arbitrary-precision Rational, and construction can fail with Nothing | SPEC_ONLY |
| `FEE-34` | INTEROP | Coin CBOR decode of the base type only ever reads Word64, never arbitrary-precision — a decoded Coin is implicitly bounded even though the type is Integer | SPEC_ONLY |
| `GOV-19` | INTEROP | GovActionId index is the position in the OSet ordering of proposalProcedures | SPEC_ONLY |
| `GOV-51` | INTEROP | Conway certificate set — Genesis-delegation and MIR certificates are hard decode failures | SPEC_ONLY |
| `GOV-55` | INTEROP | Dijkstra re-encodes GOVCERT deposit/refund mismatches with a different CBOR shape | SPEC_ONLY |
| `HFK-09` | INTEROP | On mainnet, ShelleyGenesis's initialFunds is empty — the genesisUTxO/initialFundsPseudoTxIn machinery is never exercised by the real Byron→Shelley hard fork | SPEC_ONLY |
| `HFK-22` | INTEROP | Alonzo's genesis costModels JSON must contain *exactly* the PlutusV1 language — zero or multiple languages is a hard parse failure | SPEC_ONLY |
| `HFK-39` | INTEROP | The node's default maximum supported protocol version is hardcoded to 11 (Conway) unless an experimental-hardforks configuration flag is set, in which case 12 (Dijkstra) is announced | SPEC_ONLY |
| `HFK-40` | INTEROP | When no conway-genesis-file is configured, the node fabricates a dummy ConwayGenesis, hashes it via CBOR serialisation (not raw file bytes), and pins the max protocol version to 8 (Babbage) to prevent an accidental hard fork | SPEC_ONLY |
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
| `NET-14` | INTEROP | Handshake byte limit 5760, time limit 10 s per state, and the whole MsgProposeVersions must fit one message | SPEC_ONLY |
| `NET-15` | INTEROP | Query mode: set query=true, get MsgQueryReply, and the connection is then torn down after 20 s | SPEC_ONLY |
| `NET-16` | INTEROP | Refusal reasons: 0=VersionMismatch(list), 1=HandshakeDecodeError, 2=Refused | SPEC_ONLY |
| `NET-18` | INTEROP | Responder mini-protocols are StartOnDemand; keep-alive is StartOnDemandAny | SPEC_ONLY |
| `NET-20` | INTEROP | MsgFindIntersect encodes an empty point list definite (0x80) and a non-empty list indefinite (0x9f…0xff) | SPEC_ONLY |
| `NET-24` | INTEROP | ChainSync per-state limits: 65535 bytes everywhere; MsgAwaitReply state has a randomised 601–911 s timeout | SPEC_ONLY |
| `NET-26` | INTEROP | BlockFetch byte limits differ by state: 65535 idle/busy, 2 500 000 streaming; timeouts none/60/60 | SPEC_ONLY |
| `NET-28` | INTEROP | MsgInit is tag 6, out of sequence with the rest | SPEC_ONLY |
| `NET-29` | INTEROP | TxSubmission2 list encodings are always indefinite and the decoder rejects definite | SPEC_ONLY |
| `NET-31` | INTEROP | The responder must alternate blocking/non-blocking exactly according to the outstanding FIFO | SPEC_ONLY |
| `NET-32` | INTEROP | The inbound side also enforces invariants on the outbound side | SPEC_ONLY |
| `NET-33` | INTEROP | TxSubmission2 limits: blocking states have no timeout, non-blocking 10 s; ids/txs states allow 2.5 MB | SPEC_ONLY |
| `NET-34` | INTEROP | MsgDone in TxSubmission2 is only legal from StTxIds StBlocking | SPEC_ONLY |
| `NET-35` | INTEROP | KeepAlive: 16-bit cookie, tags 0/1/2, and a cookie mismatch is a fatal error | SPEC_ONLY |
| `NET-36` | INTEROP | PeerSharing: MsgShareRequest is a word8 cap and returning more peers than asked is a protocol violation | SPEC_ONLY |
| `NET-37` | INTEROP | IPv4/IPv6 words in PeerSharing are Network.Socket host-address words, not dotted-quad big-endian — UNVERIFIED byte order | SPEC_ONLY |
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
| `RWD-15` | INTEROP | Script-hash staking credentials earned no member rewards before protocol version 5 (switch since deleted) | SPEC_ONLY |
| `RWD-29` | INTEROP | The pulse schedule does not affect the result, but neverpulsed changes the emitted events | SPEC_ONLY |
| `RWD-32` | INTEROP | blocksMade is keyed by the raw block-issuer key coerced to a pool hash — genesis delegates land in the same map | SPEC_ONLY |
| `RWD-43` | INTEROP | Likelihood/LogWeight use 32-bit Float, applyDecay multiplies by the Float constant 0.9, and <> normalises by subtracting the minimum | SPEC_ONLY |
| `RWD-44` | INTEROP | leaderProbability for the likelihood uses sigma over TOTAL stake, not the active-stake ratio used for actual leader election | SPEC_ONLY |
| `RWD-50` | INTEROP | mark/markPoolDistr are deliberately LAZY and are forced only by TICK, never by TICKF | SPEC_ONLY |
| `SCR-07` | INTEROP | the "hash mismatch" predicate failure changes constructor at PV11 | SPEC_ONLY |
| `SCR-35` | INTEROP | PlutusPurpose CBOR group tags are fixed and shared between the redeemer key and the failure encodings | SPEC_ONLY |
| `SCR-47` | INTEROP | the IsValid field is optional in the transaction CBOR (3- or 4-element record), and excluded from the size computation | SPEC_ONLY |
| `UTX-01` | INTEROP | STS rules never short-circuit — every predicate in a rule is evaluated | SPEC_ONLY |
| `UTX-02` | INTEROP | The predicate-failure list is in reverse execution order, and sub-rule failures are re-reversed | SPEC_ONLY |
| `UTX-05` | INTEROP | Mempool re-application skips every runTestOnSignal ("static") check | SPEC_ONLY |
| `UTX-06` | INTEROP | Shelley UTXO check order — a tx with several defects fails for a *specific* reason set | SPEC_ONLY |
| `UTX-29` | INTEROP | Alonzo runs PPUP after script evaluation; Babbage+ runs it before | SPEC_ONLY |
| `UTX-30` | INTEROP | Alonzo filters BadTranslation out of CollectErrors; Babbage+ does not | SPEC_ONLY |
| `UTX-38` | INTEROP | PPViewHashesDontMatch becomes ScriptIntegrityHashMismatch at Conway pv 11 | SPEC_ONLY |
| `UTX-58` | INTEROP | shelleyToAllegraUtxoPredFailure maps OutputBootAddrAttrsTooBig to OutputTooBigUTxO — looks like a bug | SPEC_ONLY |
| `ADR-45` | COSMETIC | Byron CDDL, by contrast, IS fully structural — address = [ #6.24(bytes .cbor ([addressid, addrattr, addrtype])), u64 ] | SPEC_ONLY |
| `ADR-47` | COSMETIC | Credential CBOR encoding is explicitly documented as UNVERSIONED (needed for node-to-client compat) — with a PV-12 internal decoder-combinator swap that appears wire-format-preserving | SPEC_ONLY |
| `CBOR-57` | COSMETIC | UTCTime is a 3-element [year, dayOfYear, picoseconds] record | SPEC_ONLY |
| `FEE-05` | COSMETIC | Val.size ada-only fast path is a hardcoded constant 2, documented as WRONG for Mary | SPEC_ONLY |
| `FEE-43` | COSMETIC | maxCollateralInputs is checked with inclusive <= against a Word16-typed parameter; the input count is a Set TxIn size, so no duplicate-input trap exists here | SPEC_ONLY |
| `HFK-21` | COSMETIC | Shelley→Allegra and Allegra→Mary make *zero* changes to PParams — proven by the generic coerce default translation instance, which only type-checks when the underlying HKD record layout is identical | SPEC_ONLY |
| `HFK-27` | COSMETIC | upgradeAlonzoTxOut/upgradeTxOut always set the new referenceScript field to SNothing when translating Alonzo→Babbage TxOuts — no data is invented | SPEC_ONLY |
| `NET-45` | COSMETIC | PeerSharing and LocalStateQuery decoders ignore the outer list length; most others do not | SPEC_ONLY |
| `SCR-31` | COSMETIC | TxInfo is memoised per language per transaction, but the *script purpose* is per script | SPEC_ONLY |
| `UTX-59` | COSMETIC | The UTXO rule's assertions are compiled out by default and must not be treated as validation | SPEC_ONLY |
| `CBOR-50` | UNSPECIFIED | decodeVector chunks allocation to avoid a length-driven DoS | SPEC_ONLY |
