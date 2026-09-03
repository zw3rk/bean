# Review of catalogue 08 — era translation / hard forks / genesis / protocol parameters

Reviewed file: `conformance/catalogue/08-era-translation-hardfork.md` (46 findings, `HFK-01`..`HFK-46`, plus appendix).
Method: every cited `file:line` was opened and read in the three ground-truth checkouts. Nothing was taken
from comments or changelogs without confirming the code. Repo roots as in the catalogue.

Verdict vocabulary:
- **CONFIRMED** — claim and citation hold; at most cosmetic line drift.
- **CORRECTED** — the core claim holds but a stated fact, number, constructor, path, or scope is wrong.
- **REFUTED** — the claim does not describe current code.

---

## Verdict summary

| Bucket | Count | IDs |
|---|---|---|
| CONFIRMED | 33 | 01, 03, 04, 05, 06, 07, 08, 10, 13, 14, 15, 16, 18, 19, 20, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 35, 36, 39, 41, 42, 44, 46 |
| CORRECTED | 12 | 02, 09, 11, 12, 17, 21, 22, 34, 37, 38, 43, 45 |
| REFUTED | 1 | 40 |
| UNVERIFIABLE (whole finding) | 0 | — (sub-claims listed below) |
| DUPLICATE | 1 group | 34 → fold into 03 (see Duplicates) |
| **Total** | **46** | |

Sub-claims that cannot be verified from the three repositories (they are public-chain history, not code):
HFK-08 "mainnet epoch 236 = Shelley→Allegra"; HFK-10 "July 2020"; HFK-16 "Chang #2 / Plomin" naming of PV10;
HFK-43 "mainnet epoch 208". They are consistent with the public record but are not derivable from source.

The three most important corrections, in order:
1. **HFK-40 is dead code.** `readGenesisMaybe` has no caller anywhere in `cardano-node`; the Conway genesis file is
   mandatory; and even inside the dead function `natVersion @8` only picks a CBOR serialisation version for the dummy
   hash — nothing caps the node's protocol version. The "pins max PV to 8" claim is copied from a comment.
2. **HFK-12 mis-states which window freezes the epoch nonce.** The 4k/f `randomnessStabilisationWindow` freezes the
   candidate nonce only from Conway on. Shelley–Alonzo (TPraos `UPDN`) and Babbage (Praos, explicit override) use the
   3k/f `stabilityWindow`. The freeze point therefore *moved* at the Conway hard fork. Severity must be
   CONSENSUS-CRITICAL.
3. **Every raw-bytes genesis hash printed in the catalogue text is 63 hex characters** (HFK-09, HFK-37, HFK-38): the
   final digit is dropped in all three. The vector file `conformance/vectors/hardfork/HFK-37.json` has the correct
   64-character values; the prose does not.

Plus one **CONSENSUS-CRITICAL gap** not in the catalogue at all: Conway's `HARDFORK` rule performs one-off ledger-state
rewrites at the intra-era hard forks (PV10: DRep-delegation rebuild; PV11: VRF-key-hash population). See Gaps §1.

---

## Appendix verification

Source `cardano-ledger/libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:83-141` and
`cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:63` re-read.
`CmpNat (ProtVerHigh era) MaxVersion ~ 'LT` is at `Era.hs:43-45` (catalogue says 44-45; fine).
`Cardano.Ledger.HardForks` does not exist (`find eras libs -name HardForks.hs` → nothing); every `hardfork*`
predicate in the tree is one of the ten below (`grep -rn '^hardfork[A-Za-z]* ::'`).

| Row | Catalogue PV range | Re-derived | Predicate cited | Actual `file:line` | Verdict |
|---|---|---|---|---|---|
| Byron | 0–1 | `ProtVerLow=0, ProtVerHigh=1` (`Era.hs:87-91`) | (Byron UPIEC/PVBUMP) | `ProtocolVersionBump.hs:41-63` | agrees |
| Shelley | 2 | `ProtVerLow=2`, High defaults to Low (`Era.hs:95-98`, default at `:63`) | none | — | agrees |
| Allegra | 3 | `ProtVerLow=3` (`Era.hs:102-105`) | `hardforkAllegraAggregatedRewards pv = pvMajor pv > 2` | `Shelley/Era.hs:231-232`; used `Shelley/Rewards.hs:177` | agrees |
| Mary | 4 | `ProtVerLow=4` (`Era.hs:109-112`) | none | — | agrees |
| Alonzo | 5–6 | `5 / 6` (`Era.hs:116-120`) | `hardforkAlonzoAllowMIRTransfer pv = pvMajor pv > 4` | `Shelley/Era.hs:241-244` | agrees |
| Alonzo | 5–6 | — | `hardforkAlonzoValidatePoolAccountAddressNetID pv = pvMajor pv > 4` | `Shelley/Era.hs:248-251`; used `Rules/Pool.hs:231` | agrees |
| Babbage | 7–8 | `7 / 8` (`Era.hs:124-128`) | `hardforkBabbageForgoRewardPrefilter pv = pvMajor pv > 6` | `Shelley/Era.hs:256-257`; used `Rewards.hs:315`, `PulsingReward.hs:43` | agrees |
| Conway | 9–11 | `9 / 11` (`Era.hs:132-136`) | `hardforkConwayDisallowDuplicatedVRFKeys pv = pvMajor pv > 10` | `Shelley/Era.hs:259-262`; used `Rules/Pool.hs:265-284` | agrees |
| Conway | 9 only | — | `hardforkConwayBootstrapPhase pv = pvMajor pv == 9` | `Conway/Era.hs:257-258` | agrees |
| Conway | 9–11 | — | `hardforkConwayDisallowUnelectedCommitteeFromVoting pv = pvMajor pv > 10` | `Conway/Era.hs:262-263`; used `Rules/Gov.hs:478-481` | agrees |
| Conway | 9–11 | — | `hardforkConwayDELEGIncorrectDepositsAndRefunds pv = pvMajor pv > 10` | `Conway/Era.hs:266-267` | agrees |
| Conway | 9–11 | — | `hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule pv = pvMajor pv > 10` | `Conway/Era.hs:283-284` (comment 269-282) | agrees |
| Dijkstra | 12 | `12 / 12` (`Era.hs:140-144`) | none | `Dijkstra/Era.hs` (grep `hardfork\|pvMajor\|natVersion` → nothing) | agrees, but see below |
| `MaxVersion` | 13 | `type MaxVersion = 13` (`Version.hs:63`) | — | — | agrees |

**Rows that disagree on PV range or predicate text: 0.**

**Rows that are materially incomplete** (protocol-version-gated behaviour that is not a `hardfork*` predicate and
is not mentioned anywhere in the catalogue). Each is a real `if pvMajor …` branch in shared rule code:

| Era row | Gate | `file:line` | What changes |
|---|---|---|---|
| Conway | `curPv /= prevPv` at EPOCH → `HARDFORK` rule; `pvMajor newPv == 10` / `== 11` | `Conway/Rules/Epoch.hs:371-375`; `Conway/Rules/HardFork.hs:70-79, 81-105, 107-125` | PV10: `updateDRepDelegations` rebuilds every DRep's `drepDelegs` set and clears account delegations to unknown DReps. PV11: `populateVRFKeyHashes` seeds `psVRFKeyHashes` from current + future pool params. One-off state rewrites at the boundary. **CONSENSUS-CRITICAL.** |
| Conway | `9 ≤ pvMajor < 11` (in *Babbage* module) | `Babbage/Rules/Utxo.hs:222-227` | `BabbageNonDisjointRefInputs` enforced only for PV9–10; at PV11 the check moves to `Conway/TxInfo.hs:521` (`pvMajor >= 11`, PlutusV3 context only). |
| Conway | `pvMajor pv < 10` | `Conway/Rules/Deleg.hs:291, 301` | `processDelegationInternal` semantics differ before PV10. |
| Conway | `pvMajor <= 10` vs `> 10` | `Conway/Rules/Bbody.hs:365-372` | Block ref-script size counted non-distinct (≤10) vs distinct (≥11). |
| Conway | `netId == Mainnet \|\| pvMajor >= 12` | `Conway/Rules/Bbody.hs:302-321` | `HeaderProtVerTooHigh` check off on testnets until Dijkstra. |
| Conway | `pvMajor < 11` | `Alonzo/Rules/Utxow.hs:294-298` | Failure constructor for script-integrity mismatch changes (`PPViewHashesDontMatch` → `ScriptIntegrityHashMismatch`). Error-encoding interop. |
| Conway | `pvMajor < 11 \|\| nOpt /= 0` | `Conway/PParams.hs:953-954` | Already in HFK-18; belongs in the table. |
| All Alonzo+ | `pvMajor` passed to evaluator | `Alonzo/Plutus/Evaluate.hs:379`; `Alonzo/Plutus/TxInfo.hs:128`; `Alonzo/TxAuxData.hs:511` | Plutus builtin availability / script validity is gated on the *major PV*, not the era (external: plutus-ledger-api). Rules change within an era on every major bump. |
| Conway (CBOR) | `ifDecoderVersionAtLeast (natVersion @9)` | `Alonzo/TxWits.hs:163,340,555,632,659,669,692,739,781`; `Mary/Value.hs:334` | Decoder strictness (duplicates etc.) from PV9. |
| Dijkstra (CBOR) | `ifDecoderVersionAtLeast (natVersion @12)` | `Allegra/Scripts.hs:155`; `Alonzo/TxAuxData.hs:219-222`; `Alonzo/Scripts.hs:730`; `Alonzo/TxWits.hs:342,561,612,626,694`; `Babbage/TxOut.hs:617`; `Conway/TxCert.hs:419`; `Conway/Governance/Procedures.hs:183,489,561,630,929,1038`; `Mary/Value.hs:308,331` | The Dijkstra row's "none" is true for predicates but ~16 decoder switches flip at PV12. |
| Consensus | protocol, not ledger | `ouroboros-consensus-cardano/.../Cardano/Node.hs:720-725, 817-827` | Nonce-freeze window 3k/f → 4k/f at Conway (HFK-12 correction). |

The appendix's methodology note (shared rule modules, runtime `pvMajor` branches) is correct and important; the
table just under-lists the branches. Recommend adding the rows above.

---

## Corrections

### HFK-02 — Byron `TxId` hash algorithm mis-described
- **Catalogue**: "(`Cardano.Crypto.Hashing`, a *double*-SHA3-256-then-Blake2b construction historically)".
- **Truth**: Byron's `Hash` (used for `TxId`) is plain Blake2b-256:
  `cardano-ledger/eras/byron/crypto/src/Cardano/Crypto/Hashing.hs:259-261` — `type Hash = AbstractHash Blake2b_256`.
  The SHA3-256→Blake2b-224 composition is Byron's *address-root* hash only:
  `eras/byron/ledger/impl/src/Cardano/Chain/Common/AddressHash.hs:16-22` (`unsafeAddressHash = … secondHash . firstHash`,
  `firstHash :: … -> Digest SHA3_256`, `secondHash :: Digest SHA3_256 -> Digest Blake2b_224`).
- **Replacement text**: "takes the raw 32 hash bytes of a Byron `TxId` (`AbstractHash Blake2b_256`,
  `Hashing.hs:261` — Blake2b-256 of the CBOR-encoded `Tx`; do not confuse with Byron's SHA3-256→Blake2b-224
  address-root hash, `AddressHash.hs:16-22`) and reinterprets them …". Rest of the finding stands (`ByronTranslation.hs:40-58`).

### HFK-09 — truncated hash; wrong cross-reference
- **Catalogue**: "blake2b-256 = `1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d8`" (63 hex chars);
  "(see HFK-32)" for `initialFundsPseudoTxIn`.
- **Truth**: `1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d81` (recomputed with
  `hashlib.blake2b(digest_size=32)` over the 2486-byte file; matches `mainnet-config.json:28 ShelleyGenesisHash`).
  HFK-32 is the PlutusV3 cost-model merge; nothing in the catalogue covers `initialFundsPseudoTxIn`
  (`Genesis.hs:658-670`). Drop the cross-reference or add a finding. `initialFunds == []` and `genesisUTxO` at
  `Genesis.hs:637-648` are confirmed.

### HFK-11 — wrong failure constructor in the test vector; cross-ref; saturation edge
- **Catalogue vector**: "any `Update` transaction at or after that slot targeting the *current* epoch must be rejected
  with `PPUpdateWrongEpoch ... VoteForThisEpoch`".
- **Truth**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:180-192` — the `slot < tooLate`
  branch fails with `VoteForThisEpoch` (line 183); the `else` branch (slot ≥ deadline) fails with
  `PPUpdateWrongEpoch curEpochNo targetEpochNo VoteForNextEpoch` (lines 190-191). `data VotingPeriod =
  VoteForThisEpoch | VoteForNextEpoch` at `:67`.
- **Replacement vector** (mainnet, epoch 211: first slot `4492800 + 3·432000 = 5788800`, epoch 212 first slot
  `6220800`, deadline `6220800 − 259200 = 5961600`): `Update` targeting epoch 211 at slot `5961599` → accepted into
  `sgsCurProposals`; same at slot `5961600` → `PPUpdateWrongEpoch 211 211 VoteForNextEpoch`; `Update` targeting
  epoch 212 at slot `5961600` → accepted into `sgsFutureProposals`; targeting 212 at `5961599` →
  `PPUpdateWrongEpoch 211 212 VoteForThisEpoch`.
- Also: "removed in Conway, see HFK-16" → should be HFK-14.
- Also: `*-` saturates at slot 0 (`Slot.hs:63-64`: `if s > d then s - d else 0`) — on tiny test chains where
  `2·stabilityWindow ≥ firstSlotNextEpoch` the deadline is slot 0, i.e. the whole epoch is "too late".

### HFK-12 — the 4k/f window does not freeze the nonce in Shelley–Babbage
- **Catalogue**: "Applies to: All TPraos/Praos eras"; `randomnessStabilisationWindow` governs "when the epoch nonce
  stops accumulating new block-VRF entropy"; contrasts it with the "PPUP stability window".
- **Truth** (three distinct facts):
  1. TPraos (Shelley–Alonzo) freezes the candidate nonce using `stabilityWindow` (3k/f):
     `cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Updn.hs:61-75`
     (`sp <- liftSTS $ asks stabilityWindow`; `if s +* Duration sp < firstSlotNextEpoch then eta_v ⭒ eta else eta_c`).
  2. Praos in Babbage is explicitly overridden to 3k/f:
     `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:817-827`
     ("For Praos in Babbage (just as in all TPraos eras) we use the smaller (3k/f vs 4k/f slots) stability window …
     See erratum 17.3"; `praosRandomnessStabilisationWindow = SL.computeStabilityWindow …`).
  3. Only Conway onward uses 4k/f: `Node.hs:720-725` ("used for all Praos eras /except/ Babbage") and the freeze
     test at `ouroboros-consensus-protocol/.../Protocol/Praos.hs:519`
     (`if slot +* Duration praosRandomnessStabilisationWindow < firstSlotNextEpoch`).
  4. Inside the *ledger* the `Globals.randomnessStabilisationWindow` field is consumed by `RUPD`, not by nonce
     evolution: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Rupd.hs:110-116` (reward-update start slot
     `epochInfoFirst ei e +* Duration sr`, force slot `+ 2·sr`).
- **Replacement text**: "Two windows, both computed in `mkShelleyGlobals` (`Genesis.hs:768-789`). The nonce-freeze
  point is `firstSlotNextEpoch − 3k/f` (129600 on mainnet) for Shelley, Allegra, Mary, Alonzo *and Babbage*, and
  `firstSlotNextEpoch − 4k/f` (172800) from Conway on — the freeze point moved at the Chang hard fork. The 4k/f value
  is additionally the ledger's reward-update start offset (`Rupd.hs:112-116`) in every Shelley-based era."
- **Vector**: for a mainnet epoch with first-next-epoch slot `F`: Babbage block at slot `F − 129600` must *not*
  update the candidate nonce (strict `<`), block at `F − 129601` must; Conway block at `F − 172800` must not,
  at `F − 172801` must.
- **Severity**: VALIDITY → **CONSENSUS-CRITICAL** (see re-grades).

### HFK-17 — non-existent `GovAction` constructors named
- **Catalogue**: rejected set "`TreasuryWithdrawals`, `NoConfidence`, `NewCommittee`/`UpdateCommittee`,
  `NewConstitution`, `TreasuryDonation`".
- **Truth**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:865-903` — the
  constructors are exactly `ParameterChange`, `HardForkInitiation`, `TreasuryWithdrawals`, `NoConfidence`,
  `UpdateCommittee`, `NewConstitution`, `InfoAction`. There is no `NewCommittee`; `TreasuryDonation` is a tx-body
  field (`Conway/TxBody.hs:47 ctbTreasuryDonation`), not a governance action.
- **Replacement text**: "every other constructor — exactly four: `TreasuryWithdrawals`, `NoConfidence`,
  `UpdateCommittee`, `NewConstitution` — is rejected with `DisallowedProposalDuringBootstrap`
  (`Rules/Gov.hs:435-443`, `633-639`)".

### HFK-21 — golden path and regeneration command do not exist; wrong module for `TranslationContext`
- **Catalogue**: "Existing golden data: `cardano-ledger/eras/allegra/impl/golden/translations.cbor`, regenerate via
  `cabal run cardano-ledger-allegra:gen-golden`"; "`TranslationContext … NoGenesis` (confirmed via their
  `Translation.hs` imports)".
- **Truth**: `ls eras/allegra/impl/golden/` → only `tx.cbor`. `grep -ln gen-golden eras/*/impl/*.cabal` → only
  alonzo, babbage, conway. `TranslationContext AllegraEra = NoGenesis AllegraEra` is at
  `eras/allegra/impl/src/Cardano/Ledger/Allegra/Era.hs:39`, Mary at `eras/mary/impl/src/Cardano/Ledger/Mary/Era.hs:29`.
  The instance-without-body claims (`Allegra/Translation.hs:82`, `Mary/Translation.hs:71`) and the default method
  (`Core/Translation.hs:86-93`) are confirmed.
- **Replacement**: "Existing golden data: NONE for Allegra or Mary (no `translations.cbor`, no `gen-golden` target).
  `eras/shelley/impl/golden/pparams.json` (530 bytes) can serve: decode it as Shelley, Allegra and Mary `PParams`; all
  three must re-encode byte-identically."

### HFK-22 — extra cost-model languages are ignored, not rejected
- **Catalogue**: "zero or multiple languages is a hard parse failure"; vector: "parsing must fail if a second key
  (e.g. `\"PlutusV2\"`) is added directly".
- **Truth**: `Alonzo/Genesis.hs:225` calls `parseCostModels False [PlutusV1]`.
  `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:151-157` maps `parseCostModel`
  over *only* the listed languages, and `:173-175` looks each up with `o .:? fromString (show lang)`. A `"PlutusV2"`
  key is never read; `costModelsValid cms` can contain at most `PlutusV1`, so the `_ ->` "Only PlutusV1 … were
  supplied" branch (`Genesis.hs:237-241`) is unreachable from JSON. Only the missing-`PlutusV1` failure
  (`Genesis.hs:235`) is live.
- **Replacement**: "`costModels` must contain `PlutusV1`; any other language key is silently ignored by the
  restricted parser. Vector: remove `PlutusV1` → parse fails with `Expected "PlutusV1" cost model to be supplied`;
  add a `PlutusV2` key → parse *succeeds* and the resulting `AlonzoGenesis` is equal to the one without it."
  Severity stays INTEROP.

### HFK-34 — resolved: the filter was moved, not lost
- **Catalogue**: UNVERIFIED; changelog line "under a heading for an early Conway development release, ~8.1-era";
  three hypotheses.
- **Truth**: `git log -S'zero' -- eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs` →
  `71d1ee18c8 2023-08-02 "Filter out zero TxOuts on Byron/Shelley boundary instead of Babbage/Conway"` (touches
  `Conway/Translation.hs` −7/+4 and `Shelley/API/ByronTranslation.hs` +7). The changelog line is `CHANGELOG.md:272`
  under `## 8.2` (`:262`), not 8.1. The current Conway `UTxO` instance (`Conway/Translation.hs:192-194`) has no
  filter; the filter is the one in HFK-03 (`ByronTranslation.hs:84-87`). Hypothesis (c) with a known destination.
- **Replacement**: fold into HFK-03 as a provenance note ("originally at Babbage→Conway, moved to Byron→Shelley by
  `71d1ee18c8`; the `## 8.2` changelog line is stale"). Remove the UNVERIFIED marker and the mainnet-snapshot vector.

### HFK-37 — all three hashes truncated; Dijkstra path stated as unverified
- **Catalogue**: Shelley `…276d8`, Alonzo `…068ed87`, Conway `…643ef6` (63 hex chars each).
- **Truth** (recomputed; match `mainnet-config.json:3,10,28`):
  - Shelley `1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d81`
  - Alonzo `7e94a15f55d1e82d10f09203fa1d40f8eede58fd8066542cf6566008068ed874`
  - Conway `15a199f895e461ec0ffc6dd4e4028af28a492ab4e806d39cb674c88f7643ef62`
  Code path confirmed: `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:122-153`
  (`readGenesisAny` → `checkExpectedGenesisHash` → `Crypto.hashWith id genesisBytes`); `Alonzo.hs:22-26`,
  `Conway.hs:105-109`, and **`Dijkstra.hs:49-53`** are all `readGenesis = readGenesisAny`. `GenesisHash` is
  `Crypto.Hash Blake2b_256 ByteString` (`Node/Types.hs:205`). Note: `Cardano.hs:133-143` discards the Alonzo,
  Conway and Dijkstra hashes after the check (`_alonzoGenesisHash` …); only the Shelley hash is used downstream (HFK-38).
- **Replacement**: fix the three values; change "Dijkstra genesis reading not directly inspected" to the citation above.

### HFK-38 — `PrtclState` field order reversed; a sixth field is not neutral; hash truncated
- **Catalogue addendum**: "`PrtclState _ candidateNonce evolvingNonce`"; "two of the five wrong".
- **Truth**: `cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Prtcl.hs:67-75` —
  `PrtclState !(Map (KeyHash BlockIssuer) Word64) !Nonce !Nonce` with the order *ocert counters, evolving nonce,
  candidate nonce*. The Byron→Shelley translation sets the counter map to `Map.empty`
  (`CanHardFork.hs:363`), whereas a pure-Shelley start seeds one zero counter per genesis delegate
  (`TPraos/API.hs:455-475`, `ocertIssueNos`). So `ChainDepState` has six leaf fields: three get the genesis nonce,
  two `NeutralNonce`, one an empty map (mainnet) / zeroed map (pure Shelley).
- **Replacement**: "`PrtclState ocertCounters evolvingNonce candidateNonce`; at the mainnet boundary
  `ocertCounters = Map.empty`". Vector hash → `…276d81` (64 chars).

### HFK-43 — two acceptance paths, not one rule in two units
- **Catalogue**: "the `2k`-slots figure is the conservative … bound, while the code's actual implementation is the
  tighter, exact `k`-blocks bound … these two framings describe the same physical settlement guarantee in different
  units, not two different rules."
- **Truth**: `ByronHFC.hs:165-176` branches on the ledger *inspection* state: `UpdateCandidate` → requires
  `isReallyStable` (`k` blocks, `:222-227`); `UpdateStableCandidate adoptedIn` → returned immediately (`:171-173`,
  "If the Byron ledger thinks it's stable, it's _definitely_ stable"). The inspection classifies a candidate as
  stable when `depth >= stableAfter` with `stableAfter = kSlotSecurityParam k` (`Byron/Ledger/Inspect.hs:118, 124-133`)
  and `kSlotSecurityParam = SlotCount . (*) 2 . unBlockCount` (`Cardano/Chain/ProtocolConstants.hs:18-19`) — a real
  **2k-slot** rule. Consensus reports the transition as soon as *either* the candidate is 2k slots old (slot-based)
  *or* k blocks deep (block-based). The `4k` at `Inspect.hs:120` (`takesEffectAfter = kUpdateStabilityParam`) is the
  separate ledger adoption delay of HFK-19.
- **Replacement**: describe the OR of the two conditions; vector: candidate that became a candidate at slot `S`,
  tip at slot `S + 4320` with fewer than 2160 blocks since → `Just epoch` via the slot path; tip at `S + 4319` with
  ≥ 2160 blocks since → `Just epoch` via the block path; tip at `S + 4319` with 2159 blocks → `Nothing`.

### HFK-45 — the mainnet claim is wrong in an instructive way
- **Catalogue**: "On real mainnet this was a non-issue in practice (the genesis-key PPUP mechanism was not actively
  used with pending votes at the moment of Chang #1)".
- **Truth**: Chang #1 *was* triggered by a genesis-key `Update` (PV 8→9). The HFC translates the **un-ticked**
  last-Babbage state (`ouroboros-consensus/.../HardFork/Combinator/Ledger.hs:165-207` — `extendToSlot` first, then
  `tickOne`; `State.hs:219-259, 273-293` — `translateLedgerStateWith` on `currentState cur`), so `sgsCurProposals`
  still held that proposal and its votes and *was* dropped. It was harmless because the decided result was already
  in `sgsFuturePParams = DefinitePParamsUpdate …` (solidified at the point of no return,
  `Shelley/Rules/Tick.hs:144-156`), which `translateGovState` carries into `cgsFuturePParamsL`
  (`Conway/Translation.hs:172,176`) and the first Conway `EPOCH` enacts (`Conway/Rules/Epoch.hs:327`
  `cgsCurPParamsL .~ nextEpochPParams govState0`).
- **Replacement**: "On mainnet the very proposal that caused Chang #1 was pending in `sgsCurProposals` at the
  boundary and was dropped; correctness relied on `sgsFuturePParams` (already `Definite`) being carried into
  `cgsFuturePParams` and enacted by the first Conway `EPOCH`." Vector: add "`cgsFuturePParams` of the translated
  state equals the translated `DefinitePParamsUpdate` with `protocolVersion = 9.0`; after the first Conway NEWEPOCH
  `cgsCurPParams.protocolVersion == 9.0`".

### Minor citation drift (no text change needed unless tidying)
- HFK-01: property test is at `Test/…/ByronTranslation.hs:30-33`; `:39-47` is the reference implementation.
- HFK-16: refund-account check is `Rules/Gov.hs:504-508` (catalogue 501-505).
- HFK-25: `coinsPerUTxOWordToCoinsPerUTxOByte` is `Babbage/PParams.hs:390-392` (catalogue 388-390).
- HFK-39: `cardanoProtocolVersion` is `Protocol/Cardano.hs:192-194` (catalogue 186-188).
- HFK-40: snippet is `Protocol/Conway.hs:40-56` (catalogue 36-56) — moot, see Refutations.
- HFK-42: `toTriggerHardFork` is `Node.hs:476-486`; `shelleyAfterVoting` update is `Ledger.hs:694-699`.
- HFK-08: "*two hard forks later*" in the title — it is the immediately following hard fork (Shelley→Allegra).
- HFK-13: "(HFK-17)" → HFK-15. HFK-16: "(HFK-18)" → HFK-17. HFK-28: "HFK-see design note below" is dangling.
- HFK-20: the ratio is read from the *adopted* `ProtocolParameters` (`Interface.hs:396, 452`), which start at the
  genesis value; `numGenKeys` is `toNumGenKeys (Set.size allowedDelegators)` (`Chain/Block/Validation.hs:440, 503`).

---

## Refutations

### HFK-40 — dead code; the "cap at PV 8" is a comment, not behaviour
Claim: "When no `conway-genesis-file` is configured, the node fabricates a dummy `ConwayGenesis`, hashes it via CBOR
serialisation, and pins the max protocol version to 8 (Babbage) to prevent an accidental hard fork."

Proof:
1. `readGenesisMaybe` has **no caller**: `grep -rn readGenesisMaybe --include='*.hs' cardano-node/` matches only its
   own definition/export in `Protocol/Conway.hs:10,44-56` and the Dijkstra analogue `Protocol/Dijkstra.hs:8,28-36`.
2. The Conway genesis file is **mandatory**: `Cardano/Node/Types.hs:238` `npcConwayGenesisFile :: !GenesisFile`;
   `Configuration/POM.hs:642` `npcConwayGenesisFile <- v .: "ConwayGenesisFile"` (strict `.:`).
3. The live path is `Protocol/Cardano.hs:133-136` → `Conway.readGenesis` (= `readGenesisAny`), never `readGenesisMaybe`.
4. Even inside the dead function, `protocolVerson = L.natVersion @8` (`Conway.hs:53-55`) is only the argument to
   `L.serialize` for hashing the dummy value. The node's maximum protocol version is set independently at
   `Cardano.hs:192-194` from `npcExperimentalHardForksEnabled` and is not touched by this code. The "restrict the max
   protocol version to 8" sentence exists only in the comment (`Conway.hs:40-43`) and in the `Types.hs:239-241` field
   comment — exactly the "number in a comment" hazard.
5. The Dijkstra analogue (`Dijkstra.hs:33-36`, CBOR at `natVersion @11`) is likewise uncalled; `Cardano.hs:137-139`
   uses `Dijkstra.emptyDijkstraGenesis` directly when no Dijkstra section is configured.

Disposition: delete, or rewrite as an INFORMATIONAL note: "Conway genesis is mandatory; `readGenesisMaybe` is a
dead remnant of the 9.0 rollout. A reimplementation must *not* implement a genesis-less Conway fallback."

---

## Severity re-grades

| ID | Current | Correct | Why |
|---|---|---|---|
| HFK-12 | VALIDITY | CONSENSUS-CRITICAL | It is the epoch-nonce freeze point and it changes at the Conway boundary (`Updn.hs:64`, `Node.hs:720-725, 817-827`). A wrong window gives a wrong `η` for every subsequent epoch's leader schedule. |
| HFK-40 | INTEROP | drop / INFORMATIONAL | Dead code; nothing to conform to. |
| HFK-34 | VALIDITY (UNVERIFIED) | fold into HFK-03 (provenance) | Resolved by `71d1ee18c8`. |
| HFK-46 | VALIDITY | CONSENSUS-CRITICAL | `ConwayInstantStake` feeds `computeDRepDistr` (`DRepPulser.hs:397-398`), hence ratification and enacted `PParams`. Merging ptr-stake into credentials changes governance outcomes. |
| HFK-22 | INTEROP | INTEROP (scope narrowed) | Only the missing-`PlutusV1` failure is real. |
| HFK-21 | COSMETIC | COSMETIC | Keep; but strike the non-existent golden file. |

---

## Duplicates

| Group | Keep | Fold | Reason |
|---|---|---|---|
| HFK-03 / HFK-34 | HFK-03 | HFK-34 | Same filter; HFK-34 is its history (`71d1ee18c8`). One finding with a provenance note. |
| HFK-16 / HFK-17 | HFK-16 (rename to "bootstrap phase: predicate and whitelist") | HFK-17 | Same predicate, same call site (`Gov.hs:435-443`); HFK-17 adds only the whitelist. |
| HFK-30 / HFK-45 | both | — | Same snippet (`Conway/Translation.hs:165-178`) but distinct claims (committee/constitution source vs. dropped proposals). Share the evidence block. |
| HFK-11 / HFK-42 | both | — | Same `2·stabilityWindow` deadline (`Slot.hs:113`, `Ledger.hs:720-721`); HFK-42 should cite HFK-11 rather than re-explain. |

---

## Vector quality

| ID | Problem | Improved vector |
|---|---|---|
| HFK-01/02 | "any Byron TxOut" is not a fixture. | Take one entry from `mainnet-byron-genesis.json.avvmDistr` (14505 entries) → Byron redeem address; assert `unsafeGetCompactAddress` bytes == Shelley `CompactAddr` bytes, `isBootstrapCompactAddr` true (`Address.hs:972-973`), `isBootstrapRedeemer` true (so it lands in `stashedAVVMAddresses`, HFK-08). For HFK-02 use a fixed 32-byte `TxId` and assert equality of `hashToBytes`. |
| HFK-06 | "empty blocksMade" does not discriminate (a naive implementer also starts empty). | Assert the whole record from `ByronTranslation.hs:103-181`: `nesRu = SNothing`, `nesPd = def`, `esSnapshots = emptySnapShots`, `utxosDeposited = utxosFees = 0`, `utxosGovState = emptyGovState`, `utxosInstantStake = mempty`, `dsFutureGenDelegs = ∅`, `dsIRewards = def`, `esNonMyopic = def`, `prevPParams == curPParams == sgProtocolParams`. |
| HFK-11 | Wrong constructor; no concrete slots. | See Corrections (slots 5961599/5961600, both constructors). |
| HFK-12 | Only the constant. | Era-split freeze test (see Corrections). |
| HFK-14 | "structurally impossible" is not checkable. | Conway `TxBody` field list `Conway/TxBody.hs:29-47` has no update field; vector: encode a Babbage tx body with map key 6 (`update`) and assert the Conway `TxBody` decoder rejects it / cannot represent it. |
| HFK-21 | "identical field sets" is trivial in Java. | Shelley `pparams.json` decode-as-three-eras byte-identical re-encode (see Corrections). |
| HFK-22 | Vector asserts a failure that does not occur. | See Corrections. |
| HFK-27, HFK-29 | Non-discriminating by construction. | Acceptable for COSMETIC/VALIDITY-informative; no change. |
| HFK-34 | Requires a mainnet snapshot. | Replace with the git provenance; no vector. |
| HFK-36 | "not independently recomputed". | Now recomputed: canonical-JSON hash `5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940ebb`, raw-bytes hash `dbbdaeab0ea4ea58225892d8b1294f178b417f4a9d1ed3bbf629c40d8f74e86b`, canonical length 910756 (`conformance/vectors/hardfork/HFK-37.json`, generator `conformance/generators/genesis_hashes.py`). Put these in the text. |
| HFK-38 | Hash truncated; five-field claim. | 64-char hash; six-field `ChainDepState` assertion incl. `PrtclState` counters `= Map.empty`. |
| HFK-39 | Names no config key. | Key `ExperimentalHardForksEnabled` (`POM.hs:659-668`, default `False`; old name `TestEnableDevelopmentHardForkEras` is rejected with an error). With it `False`, the Dijkstra protocol section is not parsed at all (`POM.hs:359`) and `emptyDijkstraGenesis` is used (`Cardano.hs:137-139`); `mainnet-config.json` has no such key. |
| HFK-42 | "at the real Alonzo boundary" is not offline-checkable. | Synthetic: after `votingDeadline` (`Ledger.hs:720-721`), apply `k−1 = 2159` blocks → `singleEraTransition = Nothing`; the 2160th → `Just (E+1)`; ticking into epoch `E+1` resets the counter to 0 (`Ledger.hs:553-557`); a `PotentialPParamsUpdate` never reports (`Inspect.hs:56-60`, `Governance.hs:111-114`). |
| HFK-43 | One path only. | Both paths (see Corrections). |
| HFK-45 | Only "proposals empty". | Add `cgsFuturePParams` carry-over and first-EPOCH enactment (see Corrections). |

---

## Missing golden data

| Claimed path | Exists? | Notes |
|---|---|---|
| `eras/allegra/impl/golden/translations.cbor` (HFK-21) | **No** | Directory holds only `tx.cbor` (1745 B). No `gen-golden` in `cardano-ledger-allegra.cabal`. |
| `cabal run cardano-ledger-allegra:gen-golden` (HFK-21) | **No** | Only alonzo/babbage/conway cabal files define it. The Conway `GoldenTranslation.hs:12-16` comment says `cardano-ledger-<era>:gen-golden` generically; it does not apply to Allegra/Mary. |
| `eras/alonzo/impl/golden/translations.cbor` (HFK-23) | Yes, 2858748 B | Header `9f 86 82 05 0b 00 b4 …` — indefinite array of 6-element records; first record `ProtVer [5,11]`, `Language 0`. Serialised at `eraProtVerHigh` (`Translation/Golden.hs:45`, `TranslationInstance.hs:239`). |
| `eras/babbage/impl/golden/translations.cbor` (HFK-24/25/27) | Yes, 3819818 B | Header `9f 86 82 07 0b 01 bf …` — 6-element records, `ProtVer [7,11]`, `Language 1`. |
| `eras/conway/impl/golden/translations.cbor` (HFK-28..32, 45, 46) | Yes, 5853264 B | Header `9f 86 82 0b 0b 00 bf …` — 6-element records, `ProtVer [11,11]`. |
| `eras/dijkstra/impl/golden/translations.cbor` (HFK-35) | Exists, but unusable | Header `9f 85 82 07 11 02 b6 …` — **5-element** records, `ProtVer [7,17]`; no `GoldenTranslation.hs` under `eras/dijkstra` consumes it (`find eras -name GoldenTranslation.hs` → alonzo, babbage, conway only). Agrees with the sibling review; HFK-35 must not cite it. |
| `eras/shelley/test-suite/test/Test/…/Serialisation/Golden/Genesis.hs` (HFK-44) | Yes | — |
| `eras/shelley/test-suite/src/Test/…/ByronTranslation.hs` (HFK-01/06) | Yes | — |
| `eras/conway/impl/test/Test/…/GoldenTranslation.hs` (HFK-21) | Yes | — |
| mainnet genesis files + `mainnet-config.json` | Yes | Sizes 1056360 / 2486 / 9459 / 4168 B as stated in `Protocol/Shelley.hs:130-135`. |

---

## Gaps

1. **Intra-Conway `HARDFORK` state rewrites — CONSENSUS-CRITICAL, absent.**
   `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:371-375` runs `HARDFORK` whenever
   `curPParams.protocolVersion /= prevPParams.protocolVersion` at an epoch boundary.
   `Rules/HardFork.hs:70-79`: PV10 → `updateDRepDelegations` (`:81-105`: clears every DRep's `drepDelegs`, rebuilds
   them from account states, and sets `casDRepDelegation = Nothing` for accounts delegated to unknown DReps);
   PV11 → `populateVRFKeyHashes` (`:107-125`: seeds `psVRFKeyHashes` counting VRF-key occurrences over current and
   future pool params, saturating). A reimplementation that only translates *between* eras will have the wrong
   `VState`/`PState` from the first PV10/PV11 epoch on. Vector: build a PV9 state with a DRep-delegated account whose
   DRep is unregistered, tick across a 9→10 boundary, assert the delegation is cleared and `drepDelegs` rebuilt.
2. **Reference-input disjointness moves at PV11.** `Babbage/Rules/Utxo.hs:222-227` enforces
   `BabbageNonDisjointRefInputs` only for `9 ≤ pvMajor < 11`; at PV11 the check is `Conway/TxInfo.hs:521` inside
   PlutusV3 context translation. Consensus-relevant validity change inside Conway.
3. **HFC translation ordering.** Every translation vector depends on the fact that the *un-ticked* old-era state is
   translated and then the new era is ticked (`HardFork/Combinator/Ledger.hs:165-207`; `State.hs:219-259, 273-293`).
   Not stated anywhere in the catalogue; add to the group-D preamble.
4. **Nonce-freeze window change at Conway** (`Node.hs:720-725, 817-827`; `Updn.hs:64`; `Praos.hs:519`) — HFK-12.
5. **Ref-script size accounting** distinct vs non-distinct at PV ≤ 10 / ≥ 11 (`Conway/Rules/Bbody.hs:365-372`)
   — affects block validity (`maxRefScriptSizePerBlock`).
6. **`HeaderProtVerTooHigh` gate** `netId == Mainnet || pvMajor >= 12` (`Conway/Rules/Bbody.hs:302-321`) — mainnet
   and testnets validate headers differently until Dijkstra.
7. **Delegation processing before PV10** (`Conway/Rules/Deleg.hs:291, 301`, `processDelegationInternal (pvMajor pv < 10)`).
8. **`preceedingHardFork` compares against the current PV** when the proposed major exceeds `succ current`
   (`Conway/Rules/Gov.hs:680-689`) — HFK-15's vector ("`11 0` at `9 0`") passes through this branch, not the
   previous-action branch; state it.
9. **Plutus semantics keyed on `pvMajor`** (`Alonzo/Plutus/Evaluate.hs:379`; `Alonzo/Plutus/TxInfo.hs:128`;
   `Alonzo/TxAuxData.hs:511`): builtin availability changes at 9, 10, 11 within Conway (plutus-ledger-api). Out of
   these repos, but the appendix must say the PV is threaded into script evaluation.
10. **Decoder-version gates** at PV9 and PV12 (list in Appendix verification) — CBOR strictness changes inside Conway
    and at Dijkstra that no `hardfork*` predicate names.
11. **Genesis-bootstrap mainnet guard.** `Conway/Transition.hs:144-153` wraps `cgDelegs`/`cgInitialDReps` in
    `protectMainnetLens "…" null` (`Shelley/Transition.hs:378-400`): with `networkId == Mainnet` a non-empty value is a
    hard `error`, not an ignore. Relevant to HFK-28's "even if present, dead" wording — dead on the hard-fork path,
    fatal on the bootstrap path.
12. **Byron→Shelley ocert counters** (`CanHardFork.hs:363` `Map.empty` vs `TPraos/API.hs:468-475` zeroed per
    delegate) — HFK-38.
13. **Saturating point-of-no-return** (`Slot.hs:63-64`) — HFK-11, small chains.
14. **Mempool re-application gate** `pvMajor (vtProtocolVersion vtx) == pvMajor currentPv`
    (`Shelley/API/Mempool.hs:427-432`) — a cached-validated tx is fully re-validated after a major bump. INTEROP.
15. **Allegra `OutputTooBigUTxO`** measures the serialised value at the *current* `pvMajor` (`Allegra/Rules/Utxo.hs:257-262`);
    size limits therefore track the decoder version, not the era.
16. **Byron ledger comment vs code** (`Chain/ProtocolConstants.hs:21-23` says "double the security param", code is
    `4 *` at `:33-34`). The catalogue correctly used the code; worth an explicit note since the same comment will
    mislead a reader.
