# 17 — Historical replay: where the current source no longer describes the chain

A node syncing from genesis re-executes every block ever made, under the rules that were
in force when that block was made. The current source describes the *current* rules.
Wherever a rule changed without a protocol-version gate — a refactor, a bug fix, a
"cleanup" — the code no longer describes what the chain contains, and an implementation
built from today's source computes a different answer for historical blocks.

This file catalogues those divergences. It is the result of a dedicated git-archaeology
pass over:

- `/Users/angerman/Projects/iohk/cardano-ledger` at `a8202cd7f3`
- `/Users/angerman/Projects/iohk/ouroboros-consensus` at `0ce94ef21`

Method: `git log -S` on removed predicates, deleted `HardForks.*`/`SoftForks.*` switches
and vanished `pvMajor`/`natVersion @N`/`ifDecoderVersionAtLeast` comparisons;
`git log --diff-filter=D` for deleted modules; and a read of every commit whose subject
says *fix, bug, correct, refactor, cleanup, simplify, unify, remove, dead code, rewrite*
while touching a rule, a predicate, an encoder/decoder or an arithmetic function. Every
hash below was checked with `git merge-base --is-ancestor <c> HEAD`; only commits that
are ancestors of `master` are reported.

## Mainnet era ⇄ protocol-major map used throughout

| Protocol major | Era | Mainnet start |
|---|---|---|
| 0–1 | Byron | 2017-09-23 (genesis) |
| 2 | Shelley | epoch 208, 2020-07-29 |
| 3 | Allegra | epoch 236, 2020-12-16 |
| 4 | Mary | epoch 251, 2021-03-01 |
| 5 | Alonzo | epoch 290, 2021-09-12 |
| 6 | Alonzo (intra-era) | ~epoch 298, 2021-10 — **exact boundary unverified offline** |
| 7 | Babbage | epoch 365, 2022-09-22 |
| 8 | Babbage ("Valentine") | epoch 394, 2023-02-14 |
| 9 | Conway | epoch 507, 2024-09-01 |
| 10 | Conway | 2025-01-29 |
| 11 | Conway | later |
| 12 | Dijkstra | not on mainnet |

Two structural facts that make this hunt necessary:

1. `Cardano/Ledger/Shelley/HardForks.hs` **no longer exists** (deleted by `91ecd56d83`,
   2025-06-02, "Move HardFork triggers to respective Era modules"). Grepping the current
   tree for `HardForks.` finds nothing, so the *only* record of the switches that were
   deleted rather than moved is `git log`.
2. Several genuine protocol-version gates have been re-expressed as **era dispatch**
   (a `BabbageEra` instance vs a `ConwayEra` instance). Those are behaviour-preserving on
   mainnet — era ⇔ protocol-major is a bijection except inside Alonzo (5,6), Babbage (7,8)
   and Conway (9,10,11) — but they make the gate invisible to a `pvMajor` grep, and a
   reimplementer with one code path per *rule* rather than one per *era* will get them
   wrong. HIS-14 is the worked example.

Cross-references: the three previously known findings of exactly this shape are
FEE-46 / UTX-13 (Mary min-UTxO `pointwise (<)`, `3c1740839c`), UTX-17
(`TooManyCollateralInputs`, `546b83dd5f`) and RWD-24 / the `allowScriptStakeCredsToEarnRewards`
and `forgoPointerAddressResolution` switch removals in `03-rewards-epoch-boundary.md`.
They are not repeated here.

---

## A. Divergences that stop or corrupt a from-genesis sync

### HIS-01: Alonzo PV5 handed every Plutus script the **constant** POSIXTime 1 000 000 000 000 — the switch that encoded this was deleted
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Alonzo era, **protocol major 5 only** (mainnet epoch 290, 2021-09-12, until the intra-era fork to PV6). Any transaction in that window carrying a Plutus redeemer **and** at least one validity-interval bound.
- **Behaviour**: current source computes
  `POSIXTime (truncate (1000 * nominalDiffTimeToSeconds (utcTimeToPOSIXSeconds t)))`
  for every protocol version. At PV5 the code that validated those blocks used
  `resolution` in place of `truncate . (* 1000)`. `resolution :: HasResolution a => p a -> Integer`
  applied to a `Pico` (= `Fixed E12`) unifies `p ~ Fixed`, `a ~ E12` and returns the class
  constant **10^12 regardless of its argument**. So at PV5 *every* slot translated to
  `POSIXTime 1000000000000` (= 2001-09-09T01:46:40Z), and a tx with both bounds set got the
  degenerate range `Interval (lowerBound 10^12) (strictUpperBound 10^12)` — an empty interval.
  The switch `HardForks.translateTimeForPlutusScripts pv = pvMajor pv > natVersion @5` existed
  precisely to hold this, was added two days before the Alonzo hard fork, and was deleted
  fourteen months later.
- **Naive-implementation trap**: implementing `slotToPOSIXTime` once, correctly, from current
  source. Every PV5 Plutus script then sees a real timestamp where the chain saw a constant.
  Any script that branches on `txInfoValidRange` — `Interval.contains`, `before`, `after`,
  a deadline check — can return the opposite answer, which flips `IsValid`, which decides
  whether the transaction's outputs are applied or its collateral is consumed.
- **Evidence**:
  - Introduced: `53d2d44f76` (2021-09-10, "At PV6, translate time for Plutus correctly.")
    — `alonzo/impl/src/Cardano/Ledger/Alonzo/TxInfo.hs:187-203` at that commit:
    ```haskell
    slotToPOSIXTime pp ei sysS s = do
      P.POSIXTime . transTime . nominalDiffTimeToSeconds . utcTimeToPOSIXSeconds
        <$> epochInfoSlotToUTCTime ei sysS s
      where
        transTime =
          if HardForks.translateTimeForPlutusScripts pp
            then truncate . (* fromInteger 1000)   -- Convert to milliseconds
            else resolution
    ```
    and `shelley/.../HardForks.hs`: `translateTimeForPlutusScripts pp = pvMajor (...) > natVersion @5`.
    The pre-existing (i.e. shipped-at-the-Alonzo-fork) body was
    `P.POSIXTime . resolution . nominalDiffTimeToSeconds . utcTimeToPOSIXSeconds`.
  - Deleted: `7b125cebdb` (2022-11-21, "Remove `translateTimeForPlutusScripts` hardfork switch",
    commit body: *"since it was verified that removing it creates the same ledger state, proving
    the switch unnecessary"*). No gate replaced it.
  - Current: `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/TxInfo.hs:164-171`.
- **Consequence if wrong**: from the first PV5 block containing a Plutus script with a validity
  bound, the script context bytes differ, so the Plutus evaluation result and its ExUnits differ.
  A different result flips `ValidationTagMismatch` in UTXOS; the UTxO set then diverges and the
  divergence is permanent.
- **Mainnet exposure**: **UNKNOWN**. The removal commit claims mainnet was checked but the check
  is not reproducible from the repo, and "same ledger state" was asserted, not demonstrated.
  Settling query (db-sync): `SELECT count(*) FROM tx JOIN block b ON tx.block_id = b.id WHERE
  b.epoch_no BETWEEN 290 AND 297 AND EXISTS (SELECT 1 FROM redeemer r WHERE r.tx_id = tx.id) AND
  (tx.invalid_before IS NOT NULL OR tx.invalid_hereafter IS NOT NULL);` — a non-zero count means
  every such transaction must be replayed with the constant. First confirm the PV5→PV6 epoch
  boundary with `SELECT epoch_no, min(protocol_major) FROM epoch_param GROUP BY 1 ORDER BY 1;`.
- **Test vector**: Alonzo tx, PV `(5,0)`, `vldt = ValidityInterval (SJust 40000000) (SJust 40000100)`,
  one PlutusV1 spending redeemer, mainnet `SystemStart`. Historical
  `txInfoValidRange = Interval (LowerBound (Finite 1000000000000) True) (UpperBound (Finite 1000000000000) False)`.
  Current source gives `Interval (LowerBound (Finite 1634430000000) True) (UpperBound (Finite 1634430100000) False)`
  (values illustrative — the point is that both bounds collapse to `10^12` historically).
- **Existing golden data**: NONE. `eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/TxInfo.hs`
  at `7b125cebdb^` exercised `txInfo def …` but pinned no time value; the arguments were simply
  dropped by the removal commit.

### HIS-02: Slot→time translation for Plutus and for `OutsideForecast` is **linearly extrapolated from the current slot**, because mainnet Alonzo contains transactions whose TTL is past the forecast horizon
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Alonzo PV5/PV6 for the on-chain data that forced it; the mechanism is now
  unconditional and applies to every Alonzo-and-later block a replaying node processes.
- **Behaviour**: current source wraps the `EpochInfo` from `Globals` in
  `unsafeLinearExtendEpochInfo currentSlot` before *both* the `OutsideForecast` check and the
  construction of the Plutus script context. `unsafeLinearExtendEpochInfo` (cardano-base,
  `cardano-slotting/src/Cardano/Slotting/EpochInfo/Extend.hs`) answers **any** slot strictly
  greater than the basis slot as
  `relativeTime(basisSlot) + slotLength(basisSlot) * (targetSlot - basisSlot)`
  — it does not consult the era summary at all for future slots. The basis slot is the slot of
  the block being validated. When those Alonzo blocks were made, consensus' `EpochInfo` happened
  to be *unbounded* (there was no era after Alonzo in the code), so those transactions validated;
  once Babbage existed the horizon became finite and they would have stopped validating. The
  linear extension is the compatibility shim that keeps them valid.
- **Naive-implementation trap**: deriving slot→time from the hard-fork era summary with a proper
  forecast horizon, and returning "past horizon" beyond it — the natural and *correct-looking*
  implementation. It rejects historical Alonzo blocks outright. Second trap: extending only the
  `OutsideForecast` check and not the Plutus context, or vice versa; both use the extended
  `EpochInfo` today.
- **Evidence**:
  - `04e535fa1e` (2022-05-10, "Extend the EpochInfo window in the Alonzo era."). Commit body:
    *"Unfortunately, since some transactions with TTLs outside of the usual window have been
    allowed on-chain, we have to disable this check in the Alonzo era… Note that in
    `collectTwoPhaseScriptInputs`, we perform this extension universally."*
  - Current call sites:
    `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:390-397`
    (`let ei' = unsafeLinearExtendEpochInfo slotNo ei`),
    `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Ledgers.hs:129`
    (`mkStAnnTx (unsafeLinearExtendEpochInfo slot ei) sysStart pp utxo stAnnTxCache tx` — the
    **block-validation** path, added by `275df11290`, 2026-05-22), and
    `eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:88` (the `ApplyTx` path).
  - The extension function itself: `goTime sn | sn <= basisSlot = underlying | otherwise =
    addRelativeTime (multNominalDiffTime (getSlotLength lgth) slotDiff) a1`.
- **Consequence if wrong**: a from-scratch node with a finite forecast horizon raises
  `TimeTranslationPastHorizon` (a `CollectError`, hence `CollectErrors` in UTXOS) or
  `OutsideForecast` on a historical Alonzo block, rejects it, and stops syncing at that block.
  This is a hard stop, not a state drift.
- **Mainnet exposure**: **CONFIRMED** by the commit body of `04e535fa1e` — the extension was
  added *because* such transactions are on chain. Which blocks is still worth pinning:
  `SELECT b.block_no, tx.hash, tx.invalid_hereafter FROM tx JOIN block b ON tx.block_id=b.id
   WHERE b.epoch_no BETWEEN 290 AND 364 AND tx.invalid_hereafter > b.slot_no + 129600;`
  (129600 = 3k/f = the Shelley stability window in slots).
- **Test vector**: Alonzo tx with a Plutus redeemer and `invalidHereafter = blockSlot + 200000`
  (well past `3k/f`). Historical and current-Haskell result: accepted, with
  `txInfoValidRange` upper bound `= systemStart + relTime(blockSlot) + 1s * 200000`.
  A strict-horizon implementation: `PastHorizon`.
- **Existing golden data**: NONE.

### HIS-03: `Coin` decoding lost its pre-Conway leniency — Shelley–Babbage `Coin` fields used `decodeInteger`, current source uses `decodeWord64` at every version
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: decoder versions 2–8 (Shelley, Allegra, Mary, Alonzo, Babbage), i.e. every
  block from 2020-07-29 to 2024-09-01.
- **Behaviour**: current `instance DecCBOR Coin` is
  `decCBOR = fromPlainDecoder fromCBOR` with `fromCBOR = Coin . toInteger <$> Plain.decodeWord64`
  — major type 0 only, at all decoder versions. Until 2025-02-21 the instance was
  `ifDecoderVersionAtLeast (natVersion @9) (Coin . fromIntegral <$> decodeWord64) (Coin <$> decodeInteger)`,
  and before 2022-12-14 it was `deriving newtype FromCBOR` from `Integer`, i.e. `decodeInteger`
  unconditionally. `decodeInteger` accepts CBOR major type 1 (negative) and tags 2/3 (bignum);
  `decodeWord64` accepts neither.
- **Naive-implementation trap**: writing one `readCoin` that requires an unsigned CBOR integer.
  That is what current source says and it is right for Conway onward, but it is *stricter* than
  the decoder that accepted every Shelley-through-Babbage block. On-chain fields that reach
  `decCBOR @Coin` include the transaction-body `fee` (key 2), withdrawal amounts,
  `PoolParams` `pledge` and `cost`, Alonzo/Babbage `totalCollateral`, and every `Coin`-typed
  field of a `PParamsUpdate` inside an update proposal.
- **Evidence**:
  - Gate added: `9a4bf070db` (2022-12-14, "Hand written FromCBOR instance for Coin, disallowing
    negative Coins") — `libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:59-69` at that commit.
  - Gate deleted, ungated: `0f3555bac7` (2025-02-21, "Disbale conditional decdoing for `Coin`")
    — removes `decodeInteger`, `ifDecoderVersionAtLeast` and `natVersion` from the import list and
    replaces the instance body with the bare `instance DecCBOR Coin`.
  - Current: `libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:107-113`.
  - Not affected: Mary+ `TxOut` values, which go through
    `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:299-303` (`decodeWord64` since Mary), and
    Shelley/Allegra `TxOut`, which decodes `CompactForm Coin` = `Word64`.
- **Consequence if wrong**: a block containing a non-canonically encoded `Coin` fails to
  deserialise; the sync stops. Note the direction — this is over-rejection at the *decoder*, so
  it cannot be recovered by a rule-level tolerance.
- **Mainnet exposure**: **UNKNOWN**, and plausibly NONE — every mainstream serialiser emits a
  canonical unsigned integer, and a negative `Coin` in `fee`, a withdrawal or a `TxOut` would
  have been rejected by a rule anyway. The two fields with no rule-level non-negativity check are
  `PoolParams.pledge` and the `Coin` fields of a `PParamsUpdate`. Settling query: this cannot be
  answered from db-sync (which stores decoded values); it needs a byte-level scan — re-decode
  every pre-Conway transaction body with a strict `decodeWord64` for `Coin` and report the first
  failure. `cardano-ledger`'s own `cardano-ledger-binary` round-trip tooling over a mainnet
  ImmutableDB is the cheapest route.
- **Test vector**: Shelley transaction body with `fee` encoded as `c2 42 01 f4` (tag 2 bignum, 500).
  Historical decode: `Coin 500`, tx proceeds to the rules. Current source: decoder error.
- **Existing golden data**: NONE. The version-conditional behaviour had a round-trip test at
  `9a4bf070db` which went away with the gate.

### HIS-04: IPv4/IPv6 relay addresses no longer tolerate trailing bytes — the pre-Conway leniency was deleted outright
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: decoder versions 2–8 (Shelley through Babbage) — every `single_host_addr`
  relay in every pool registration certificate from 2020-07-29 to 2024-09-01.
- **Behaviour**: current `decodeIPv4 = toIPv4w <$> binaryGetDecoder "decodeIPv4" getWord32le`
  fails with `DecoderErrorLeftover` if the CBOR bytestring is longer than 4 bytes (16 for IPv6).
  Until 2026-04-16 it was
  ```haskell
  decodeIPv4 = toIPv4w <$> ifDecoderVersionAtLeast (natVersion @9)
      (binaryGetDecoder False "decodeIPv4" getWord32le)   -- Conway+: no leftover
      (binaryGetDecoder True  "decodeIPv4" getWord32le)   -- Shelley..Babbage: leftover ignored
  ```
  The `allowLeftOver` parameter of `binaryGetDecoder` was removed in the same commit, so the
  leniency cannot be re-enabled. The CDDL was changed at the same time from
  `ipv4 = bytes .size (4 .. 1024)` (with the comment *"In reality there is no such upper bound
  on the bytestring"*) to `ipv4 = bytes .size 4`.
- **Naive-implementation trap**: requiring exactly 4/16 bytes, as both the current code and the
  current CDDL now say. A single historical pool registration with a padded relay address then
  makes the block undecodable. Second trap in the same function: `getWord32le` — the IPv4 word
  is **little-endian**, and IPv6 is four little-endian `Word32`s, not sixteen big-endian bytes.
- **Evidence**: `613a76a2e6` (2026-04-16, Konstantinos Lambrou-Latreille, "Remove `allowLeftOver`
  flag from `binaryGetDecoder` and simplify IP address decoders"; body: *"No longer allow leftover
  bytes when decoding IPv4/IPv6 addresses regardless of decoder version"*).
  Before: `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1183-1225`
  at `613a76a2e6^`. After: `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:236-253`.
- **Consequence if wrong**: the transaction, hence the block, hence the sync, fails at the first
  over-long relay address. A hard stop.
- **Mainnet exposure**: **UNKNOWN**. The pre-Conway leniency was deliberate and was kept for
  three years, which is circumstantial evidence that it is load-bearing, but I found no test or
  comment naming a specific block. Settling query: byte-level. Scan every `pool_registration`
  certificate in pre-Conway blocks and check the length of each `single_host_addr` ipv4/ipv6
  bytestring; db-sync's `pool_relay.ipv4`/`ipv6` columns hold the *decoded* text, so this needs
  the raw CBOR — re-decode from an ImmutableDB with `allowLeftOver = False` and report failures.
- **Test vector**: pool registration relay `[0, 3001, h'7F000001DEADBEEF', null]`. Historical
  (decoder version 2–8): accepted, IPv4 `1.0.0.127` (little-endian `0x0100007F`), trailing
  `DEADBEEF` discarded. Current source: `DecoderErrorLeftover "decodeIPv4" "\xDE\xAD\xBE\xEF"`.
- **Existing golden data**: NONE for the lenient path; `613a76a2e6` deleted the test that
  distinguished the two decoder versions.

### HIS-05: Shelley-era transaction metadata has **no** 64-byte size limit — the CDDL said otherwise for six years and the rule-level gate is gone
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Shelley era only — decoder version 2, protocol version `(2,0)`; mainnet epochs
  208–235, 2020-07-29 to 2020-12-16.
- **Behaviour**: the CDDL rule `metadatum = ... / bytes .size (0..64) / text .size (0..64)` was
  applied to Shelley until `c5ccd45ab1` (2026-04-07) gave Shelley its own unsized `metadatum`.
  The enforcement has moved twice: it began as a rule-level predicate gated on
  `SoftForks.validMetadata pv = pv > ProtVer (natVersion @2) 0`; it is now a decoder-level check
  gated on `checkSizes = dv > natVersion @2`. Both are off in the Shelley era, so a Shelley
  transaction may carry a metadatum bytestring or text of any length. The rule-level predicate
  `failureUnless (validateTxAuxData pv md') InvalidMetadata` is now **unconditional** — it is
  harmless only because `validateTxAuxData _ _ = True` for Shelley/Allegra/Mary.
- **Naive-implementation trap**: implementing the CDDL as written and rejecting a Shelley
  metadatum longer than 64 bytes; or hoisting the `InvalidMetadata` predicate (which current
  source runs at every version) into a real length check. Either rejects historical Shelley
  blocks. There was also a one-day window where the reference itself got this wrong:
  `a510bf1c02` (2026-03-23) added the decoder check with **no** version gate; `7b968c91dd`
  (2026-03-24) put the `dv > 2` gate back with the note *"matching the previous
  SoftForks.validMetadata behavior"*.
- **Evidence**:
  - Gate deleted from the rule: `0322bf5987` (2026-03-24, "Remove redundant metadatum size checks
    from ledger rules"), removing `when (SoftForks.validMetadata pv) $` from
    `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs` and deleting
    `validMetadata pv = pv > ProtVer (natVersion @2) 0` from
    `eras/shelley/impl/src/Cardano/Ledger/Shelley/SoftForks.hs`.
  - Gate re-established in the decoder: `7b968c91dd` (2026-03-24);
    current `libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:155-185`.
  - CDDL corrected: `c5ccd45ab1` (2026-04-07, "Remove sizes from Shelley metadatum CDDL"),
    adding `allegraMetadatumRule` with `sized (0,64)` and leaving Shelley's unsized.
  - Residual asymmetry: the historical gate was on the **full `ProtVer` including the minor
    version**; the replacement is on the **era**. They agree only if mainnet never ran a
    protocol version `(2, n>0)`. The sibling switch
    `SoftForks.restrictPoolMetadataHash pv = pv > ProtVer (natVersion @4) 0`
    (`eras/shelley/impl/src/Cardano/Ledger/Shelley/SoftForks.hs:11-14`, still live, called at
    `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:245`) shows the minor-version
    dimension is still considered real. See ADR-30 in `07-address-crypto-encodings.md`.
- **Consequence if wrong**: an over-long metadatum in a Shelley block is rejected — at the
  decoder if the check is in the decoder, or as `InvalidMetadata` if it is in the rule. Either
  way the block is refused and the sync stops. If mainnet *did* run `(2,1)`, the mirror-image
  risk appears: current source accepts what `(2,1)` rejected (harmless for replay, wrong for a
  mempool).
- **Mainnet exposure**: **UNKNOWN**. Settling query (db-sync):
  `SELECT count(*) FROM tx_metadata m JOIN tx ON m.tx_id = tx.id JOIN block b ON tx.block_id = b.id
   WHERE b.epoch_no BETWEEN 208 AND 235 AND length(m.bytes) > 70;`
  — then inspect the raw CBOR of any hit for a single `bytes`/`text` chunk over 64 bytes.
  And to settle the minor-version question:
  `SELECT DISTINCT protocol_major, protocol_minor FROM epoch_param ORDER BY 1,2;`
- **Test vector**: Shelley tx with auxiliary data `{0: h'<65 bytes>'}` and a matching
  `auxiliaryDataHash`. Historical: accepted. An implementation enforcing the CDDL: rejected.
- **Existing golden data**: `7b968c91dd` added exactly this property to
  `roundTripShelleyCommonSpec` — "accepting oversized values at version 2 (Shelley) and rejecting
  them from version 3 (Allegra) onwards". That test is the closest thing to a golden vector.

### HIS-06: The Praos operational-certificate tiebreaker now requires equal **slots**; for the whole pre-2024 chain it required only an equal **issuer**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: every Shelley-based era — TPraos (PV2–PV6) and Praos (PV7 onward) — for all
  blocks validated by a node older than `ouroboros-consensus-protocol-0.9.0.0` (2024-05-13).
- **Behaviour**: current source arms the ocert-issue-number comparison only when the two
  candidate tips share **both** issuer and slot; otherwise it falls straight through to the VRF
  tiebreaker. The original rule (unchanged from `a094d0b9a`, 2020-05-18, until 2024-05-03) armed
  it on issuer alone, so a longer-lived ocert beat a competing chain tip from the same pool in a
  *different* slot regardless of VRF.
- **Naive-implementation trap**: implementing the chain order from current source and replaying a
  historical fork. Where two equal-length candidates were both issued by the same pool in
  different slots, the old rule preferred the higher `ocertN` and the new rule may prefer the
  other chain on VRF. Note that the change was justified by *transitivity*, not by matching the
  chain — the changelog says "the motivation for the issue number is not impacted".
- **Evidence**: `8c956b8c1a` (2024-05-03, Alexander Esgen, "Praos chain order: fix issue
  no-related transitivity edge case"), no era or protocol-version gate.
  Before, `ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:95`:
  ```haskell
  comparePraos tiebreakerFlavor =
         (compare `on` csvChainLength)
      <> when' ((==) `on` csvIssuer) (compare `on` csvIssueNo)
      <> when' vrfArmed (compare `on` Down . csvTieBreakVRF)
  ```
  After, same file `:151-157`:
  ```haskell
  -- Only compare the issue numbers when the issuers and slots are identical.
  issueNoArmed v1 v2 =
    ptvSlotNo v1 == ptvSlotNo v2
      && ptvIssuer v1 == ptvIssuer v2
  ```
- **Consequence if wrong**: a different chain is selected among equal-length candidates, so the
  node can settle on a different tip than the historical network did. During a from-genesis sync
  the honest chain wins on *length*, so this only bites where a node holds two equal-length
  candidates — which is exactly the situation the tiebreaker exists for.
- **Mainnet exposure**: **UNKNOWN**, and it is not a property of the chain but of the fork
  history. Settling method: replay with both orders and compare; or scan the historical chain for
  two same-length forks whose tips share an issuer but not a slot (db-sync does not retain
  discarded forks, so this needs an archival node's volatile-DB history or a full network trace).
- **Test vector**: two candidate `PraosTiebreakerView`s of equal `BlockNo`, same `ptvIssuer`,
  `ptvSlotNo` 100 vs 101, `ptvIssueNo` 7 vs 8, with the slot-101 tip holding the *better* (lower)
  VRF. Old rule: prefer the slot-101 chain (higher issue number). New rule: `issueNoArmed = False`,
  so prefer the slot-101 chain on VRF — same answer here; invert the VRF to make them disagree.
- **Existing golden data**: `ouroboros-consensus-protocol/test/.../Test/Consensus/Protocol/Praos/SelectView.hs`
  — `8c956b8c1a` **deleted** 16 lines of it, including the case that pinned the old rule.

### HIS-07: `allowOutsideForecastTTL` was removed, so Babbage and Conway now accept validity intervals the deployed nodes of 2022–2024 rejected
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: protocol majors 7 and above (Babbage from 2022-09-22, Conway from 2024-09-01).
  The leniency was originally PV5/PV6 only.
- **Behaviour**: `validateOutsideForecast` now always evaluates the check against
  `unsafeLinearExtendEpochInfo slotNo ei`, so translation of the validity upper bound never fails
  and `OutsideForecast` is effectively dead. Until 2022-11-21 the extension was applied only when
  `allowOutsideForecastTTL pv = pvMajor pv == natVersion @5 || pvMajor pv == natVersion @6`;
  at PV7 and above the un-extended `EpochInfo` was used and a TTL past the horizon produced
  `OutsideForecast`. The switch was deleted two months *after* PV7 went live on mainnet.
- **Naive-implementation trap**: none for replay — the change is a pure relaxation, so every
  block the historical code accepted is still accepted. The trap is for a node that *produces*
  blocks or serves a mempool: current source will accept and forge a Babbage/Conway transaction
  that the 2022–2024 network would have rejected, and the resulting block is only valid because
  every peer now runs the relaxed code too.
- **Evidence**: `3c602e12b4` (2022-11-21, teodanciu, "Remove `allowOutsideForecastTTL` hardfork
  switch"; body: *"since it was verified that removing it creates the same ledger state, proving
  the switch unnecessary"*). Before, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:351-361`;
  the removed switch, `eras/shelley/impl/src/Cardano/Ledger/Shelley/HardForks.hs`:
  ```haskell
  allowOutsideForecastTTL pp =
    let mv = pvMajor (getField @"_protocolVersion" pp)
     in mv == natVersion @5 || mv == natVersion @6
  ```
  After: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:390-397`.
- **Consequence if wrong**: no divergence when replaying existing blocks. Divergence when
  validating a *candidate* transaction, and a `OutsideForecast` predicate failure that current
  source can no longer produce at any version.
- **Mainnet exposure**: **NONE for replay** — a transaction the historical rule rejected cannot
  be in a historical block. Relevant only to mempool conformance.
- **Test vector**: Babbage tx at PV `(7,0)`, one redeemer, `invalidHereafter` = current slot +
  200000 (past `3k/f = 129600`). Historical: `OutsideForecast 200000+slot`. Current: accepted.
- **Existing golden data**: NONE.

### HIS-08: For pointer addresses the stored `CompactAddr` is now **re-serialised**, so pre-Conway UTxO entries hold different bytes than the chain delivered
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: decoder versions 2–8 (Shelley through Babbage), pointer (`StakeRefPtr`)
  addresses only. Pointer addresses were live for stake resolution through Babbage; see RWD-24.
- **Behaviour**: `fromCborBothAddr` returns the pair `(Addr, CompactAddr)`, and the `CompactAddr`
  is what the UTxO stores. Until 2026-03-17 the `CompactAddr` was the **original wire bytes**
  (`UnsafeCompactAddr sbs`, or `BS.take bytesConsumed sbs` on the pre-Babbage backwards path)
  while the expanded `Addr` had already been normalised by `mkPtrNormalized`. Now, when the
  address is a pointer address, the compact form is discarded and rebuilt with
  `compactAddr addr` from the normalised value. An overlong varint or an out-of-range pointer
  therefore changes length in the stored `TxOut`.
- **Naive-implementation trap**: the reverse — keeping the original bytes, which is what the
  in-source `CompactAddr` doc comment still promises and what ADR-09 in
  `07-address-crypto-encodings.md` describes as broken. The behaviour changed only five months
  ago, so any description of it written earlier describes the other side.
- **Evidence**: `329677a7c9` (2026-03-17, Neil Mayhew, "Ensure compact addresses match their
  normalized addresses"; body: *"Without this, some garbage pointers sneak through in pre-Alonzo
  eras because `CompactAddr` is the form that's stored in the UTxO and the expanded form isn't
  stored permanently."*). No decoder-version gate.
  Current: `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:459-476`
  ```haskell
    cAddrNormalized = case addr of
      Addr _ _ (StakeRefPtr _) -> compactAddr addr
      _ -> cAddr
  ```
- **Consequence if wrong**: two effects. (a) The UTxO's stored `TxOut` bytes differ, which
  matters for any state hash, snapshot or local-state query the implementation exposes. (b) The
  Babbage+ min-ada requirement is computed from the serialised size of the `TxOut` (see FEE-03),
  so normalising a garbage pointer *shrinks* the output and *lowers* its min-ada. That direction
  is permissive, so it cannot reject a historical block — but it changes the number an
  implementation must reproduce if it recomputes `BabbageOutputTooSmallUTxO`.
- **Mainnet exposure**: **UNKNOWN**. The fix was written against a property test, not a named
  block. Settling query: db-sync's `tx_out.address` stores the bech32/base16 of the *decoded*
  address, so this needs the raw CBOR — scan pre-Conway `TxOut`s for a header byte with
  `(b .&. 0x20) /= 0` and `(b .&. 0x40) /= 0` (pointer) and compare the trailing varint bytes
  against their canonical re-encoding.
- **Test vector**: Shelley `TxOut` whose address is a pointer address with `certIx` encoded as the
  overlong `0x80 0x03` instead of `0x03`. Historical `CompactAddr` = the 31-byte original;
  current `CompactAddr` = the 30-byte canonical re-encoding. Both decompact to the same `Ptr`.
- **Existing golden data**: `libs/cardano-ledger-core/test/Test/Cardano/Ledger/AddressSpec.hs`
  (`propDecompactAddrWithJunk`) — the property, not a fixed vector.

### HIS-09: At protocol version 2 a credential earning both a leader and a member reward keeps the **leader** reward — and the only surviving comment says the opposite
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Shelley, protocol major 2 only (mainnet epochs 208–235, reward payouts through
  the Allegra boundary).
- **Behaviour**: `filterRewards` at PV2 does `Map.map Set.deleteFindMin rewards` and keeps the
  **minimum** under `Ord Reward`, which orders `LeaderReward < MemberReward`. So the leader
  reward wins and the member reward is discarded. Correspondingly `removeDegenerate` drops
  zero-valued *member* rewards but deliberately **keeps** zero-valued *leader* rewards, because a
  zero leader reward is the evidence that a member reward was overridden. Current source has all
  of this right; what it no longer has is a correct explanation. The doc comment above
  `instance Ord Reward` still reads *"chosen to align precisely with the Allegra reward
  aggregation, as given by the function `aggregateRewards` so that **`Set.findMax`** returns the
  expected value"* — a leftover from before the ordering was flipped, and it points at the wrong
  end of the set.
- **Naive-implementation trap**: reading the comment and implementing `findMax`, or implementing
  the ordering "member before leader" from the constructor order of `RewardType`
  (`MemberReward = 0`, `LeaderReward = 1` in its CBOR encoding — the reverse of `Ord Reward`).
  Either pays the member reward at PV2 where mainnet paid the leader reward, for every pool owner
  who also delegated to their own pool. Second trap: dropping zero-valued rewards before
  aggregating, which loses the override evidence.
- **Evidence**: `5d1ed3ec00` (2021-03-02, Jared Corduan, "fix pre-aggregated reward ordering") —
  landed 2.5 months *after* mainnet had already left PV2, so any source snapshot between
  `31083fc5ce` (2021-01-27, "aggregate rewards at the last moment") and this commit mis-replays
  PV2 epochs.
  Before, `shelley/chain-and-ledger/executable-spec/src/Shelley/Spec/Ledger/Rewards.hs:416-420,453-456,541-544`:
  ```haskell
    compare (Reward MemberReward _ _) (Reward LeaderReward _ _) = LT
    compare (Reward LeaderReward _ _) (Reward MemberReward _ _) = GT
    lastByOrd s = if Set.null s then mempty else (rewardAmount . Set.findMax) s
    let withoutZeros = Set.filter (\rwd -> rewardAmount rwd /= Coin 0) rwds
  ```
  After (and today):
  `libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:76-83` (the flipped `Ord`, under the
  stale `findMax` comment at `:75-78`) and
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:176-181` (`Set.deleteFindMin`).
- **Consequence if wrong**: wrong reward amounts for every affected credential in every PV2
  epoch, hence a wrong `rewards` map, hence a wrong stake distribution two epochs later, hence a
  different leader schedule. Divergence begins at the first PV2 reward payout (epoch ~211) and is
  permanent.
- **Mainnet exposure**: **CONFIRMED in principle** — pool operators who delegate to their own pool
  are the normal case, and PV2 covers 28 epochs of reward payouts. Which credentials are affected:
  `SELECT r.addr_id, r.earned_epoch, count(*) FROM reward r WHERE r.earned_epoch BETWEEN 208 AND 235
   GROUP BY 1,2 HAVING count(*) > 1;` — db-sync stores `reward.type` ('member'/'leader'), so any
  address-epoch pair with both is an instance.
- **Test vector**: PV `(2,0)`, one credential with
  `{Reward LeaderReward poolA (Coin 0), Reward MemberReward poolA (Coin 12345)}`.
  Historical and correct result: the credential receives **`Coin 0`**; `Coin 12345` is discarded
  into the "ignored" map. Implementing `findMax` yields `Coin 12345`.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/TwoPools.hs`
  and `.../Rewards.hs` — both were edited by `5d1ed3ec00` to match the corrected ordering.

### HIS-10: Conway DRep un-registration refunds are now taken from the **certificate** instead of the ledger state — and value conservation runs even for phase-2-invalid transactions
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Conway, protocol majors 9, 10 and 11 — i.e. all of mainnet Conway from
  2024-09-01 to the release that carries `1eb20eab31`.
- **Behaviour**: `conwayDRepRefundsTxCerts` is now
  `foldMap' $ \case UnRegDRepTxCert _ refund -> refund; _ -> mempty` — it trusts the amount the
  certificate states. The version that ran on mainnet threaded a `lookupDRepDeposit` function
  through the fold and contributed a refund **only** if the DRep was registered in this
  transaction or found in `vsDReps`; an `UnRegDRepTxCert` for an unknown DRep contributed
  `Coin 0`.
- **Naive-implementation trap**: reading the refund out of the certificate, which is what current
  source does and what the CDDL invites. For a phase-2-**valid** transaction there is no
  difference, because GOVCERT enforces `refund == paidDeposit` and rejects an unregistered DRep.
  The gap is phase-2-**invalid** transactions: `conwayLedgerTransitionTRC` skips CERTS and GOV
  entirely when `isPhase2Valid == Phase2Invalid`, so nothing validates the stated refund — but
  `Shelley.validateValueNotConservedUTxO` still runs. A phase-2-invalid tx carrying
  `UnRegDRepTxCert unknownCred bogusRefund` therefore contributed `0` to `consumed` historically
  (→ `ValueNotConservedUTxO` → block invalid) and contributes `bogusRefund` now (→ may balance
  → block valid).
- **Evidence**: `1eb20eab31` (2026-07-10, "Simplify DRep refund calculation"), with follow-ups
  `0932fa3cc8` (2026-07-13, "Simplify `consumed`") and `c197561382` (2026-07-14, "Remove `consume`").
  Before, `eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:805-817` at `1eb20eab31^`:
  ```haskell
  conwayDRepRefundsTxCerts lookupDRepDeposit = snd . F.foldl' go (Map.empty, Coin 0)
    where go accum@(!drepRegsInTx, !totalRefund) = \case
            RegDRepTxCert cred deposit _ -> (Map.insert cred deposit drepRegsInTx, totalRefund)
            UnRegDRepTxCert cred _
              | Just deposit <- Map.lookup cred drepRegsInTx -> (Map.delete cred drepRegsInTx, totalRefund <+> deposit)
              | Just deposit <- lookupDRepDeposit cred       -> (drepRegsInTx, totalRefund <+> deposit)
            _ -> accum
  ```
  After: `eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:897-903`. No `hardforkConway*` gate.
  Consumer chain: `getTotalRefundsTxBody` → `certsTotalRefundsTxBody` → `shelleyConsumed` →
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:552`; the phase-2 skip is at
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:378` and `:442`.
- **Consequence if wrong**: a from-scratch node built from current source accepts a phase-2-invalid
  Conway transaction that mainnet rejected, or (in the mirror direction, if it implements the
  historical lookup) rejects one mainnet accepted. Either way the UTxO set diverges from that
  block on.
- **Mainnet exposure**: **UNKNOWN**. Settling query (db-sync):
  `SELECT t.hash FROM tx t JOIN drep_registration d ON d.tx_id = t.id
   WHERE t.valid_contract = false AND d.deposit < 0;` — i.e. a phase-2-invalid transaction
  carrying a DRep un-registration. If that returns nothing, no mainnet block distinguishes the two.
- **Test vector**: Conway tx at PV9, `IsValid False`, containing
  `UnRegDRepTxCert (KeyHashObj neverRegistered) (Coin 500000000)`, otherwise balanced so that
  `consumed == produced` only if the refund counts. Historical: `ValueNotConservedUTxO`.
  Current source: accepted, collateral consumed.
- **Existing golden data**: NONE.

---

## B. Divergences confined to the failure that is reported

These do not change which blocks are valid — for every one of them the transaction was rejected
under both the old and the new code, so no historical block distinguishes them. They matter for
`ApplyTxError` conformance over node-to-client and for any test suite that compares failure sets.

### HIS-11: `missingScriptsSymmetricDifference` was deleted, so pre-PV7 extraneous scripts now report `ExtraneousScriptWitnessesUTXOW` instead of `MissingScriptWitnessesUTXOW ∅`
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Shelley PV2, Allegra PV3, Mary PV4, Alonzo PV5 and PV6 (2020-07-29 to 2022-09-22).
- **Behaviour**: current `validateMissingScripts` always emits the two-sided form. Until
  2024-03-19 it was gated: at `pvMajor pv > natVersion @6` the two-sided form; otherwise the
  single check `failureUnless (sNeeded == sProvided) $ MissingScriptWitnessesUTXOW (sNeeded \ sProvided)`,
  which for a transaction supplying *extra* scripts fails with an **empty** difference set.
- **Naive-implementation trap**: reporting `ExtraneousScriptWitnessesUTXOW` for a pre-Babbage
  transaction. The accept/reject decision is identical (`sNeeded /= sProvided` ⟺
  `¬(⊆) ∨ ¬(⊇)`), so replay is unaffected; only the error payload differs.
- **Evidence**: `869117ec0b` (2024-03-19, Neil Mayhew, "Remove missingScriptsSymmetricDifference";
  body: *"Extraneous scripts now have a specific predicate failure … the predicate failures are no
  longer version-specific"*). The switch was
  `missingScriptsSymmetricDifference pv = pvMajor pv > natVersion @6`, introduced by `284e6791bd`
  (2021-10-21). Before: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:408-420` at
  `869117ec0b^`. After: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:405-418`.
- **Consequence if wrong**: a different `ApplyTxError` over node-to-client when re-validating a
  pre-Babbage transaction; no state divergence.
- **Mainnet exposure**: **NONE** for replay, by construction.
- **Test vector**: Mary tx needing script `s1`, witness set supplying `{s1, s2}`.
  Historical: `[MissingScriptWitnessesUTXOW (Set.fromList [])]`.
  Current: `[ExtraneousScriptWitnessesUTXOW (Set.fromList [s2])]`.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/RulesTests.hs`
  — edited by `869117ec0b`, so `git show 869117ec0b^:…` holds the old expectations.

### HIS-12: The pre-Conway `NoCostModel` short-circuit was removed, so Alonzo/Babbage script-collection now reports one error per script instead of one for the lowest missing language
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Alonzo PV5/PV6 and Babbage PV7/PV8 (2021-09-12 to 2024-09-01).
- **Behaviour**: `collectPlutusScriptsWithContext` used to compute the set of languages with no
  cost model and, **only below protocol major 9**, return `Left [NoCostModel l]` for the smallest
  such language before merging anything. That short-circuit is gone; the per-script `apply` now
  produces a `NoCostModel` for each offending script, interleaved with any `BadTranslation` /
  `NoRedeemer` errors from the same fold.
- **Naive-implementation trap**: producing the per-script list for a pre-Conway transaction. Both
  forms are `Left`, so the transaction is invalid either way and no historical block is affected;
  the `CollectErrors` payload differs in length and ordering.
- **Evidence**: `e17a17c64e` (2025-01-21, Alexey Kuleshevich, "Remove a CostModel check that is no
  longer necessary"). Before, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:155-177`
  at `e17a17c64e^`:
  ```haskell
  -- TODO: remove this whole complicated check when we get into Conway. ...
  let missingCostModels = Set.filter (`Map.notMember` costModels) usedLanguages
   in case guard (pvMajor protVer < natVersion @9) >> Set.lookupMin missingCostModels of
        Just l  -> Left [NoCostModel l]
        Nothing -> merge apply (map getScriptWithRedeemer neededPlutusScripts) (Right [])
  ```
  After: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:97-101` and `:159`. The
  deleted branch is the *pre-Conway* one, which still governs replay of every Alonzo and Babbage
  block; the comment that authorised its removal ("when we get into Conway") reasoned only about
  the forward direction.
- **Consequence if wrong**: `ApplyTxError` shape for a re-submitted PV5–PV8 transaction.
- **Mainnet exposure**: **NONE** for replay, by construction.
- **Test vector**: Alonzo tx at PV5 with two PlutusV1 scripts and `costModels` empty.
  Historical: `CollectErrors [NoCostModel PlutusV1]` (one element).
  Current: one `NoCostModel PlutusV1` per script.
- **Existing golden data**: NONE.

### HIS-13: Pre-Conway `StakeKeyNotRegisteredDELEG` no longer comes with a companion `StakeKeyNonZeroAccountBalanceDELEG Nothing`
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Shelley PV2 through Babbage PV8.
- **Behaviour**: the pre-Conway DELEG rule used to run two independent predicates for
  `UnRegTxCert`:
  ```haskell
  UM.member hk (rewards ds) ?! StakeKeyNotRegisteredDELEG hk
  let rewardCoin = rdReward <$> UM.lookup hk (rewards ds)
  rewardCoin == Just mempty ?! StakeKeyNonZeroAccountBalanceDELEG (fromCompact <$> rewardCoin)
  ```
  For an unregistered credential `rewardCoin` is `Nothing`, which is `/= Just mempty`, so **both**
  failures were emitted. The current rule short-circuits on the single `Map.lookup` and emits only
  `StakeKeyNotRegisteredDELEG`.
- **Naive-implementation trap**: emitting one failure. STS rules never short-circuit (see UTX-01),
  so a faithful pre-Conway implementation must emit the pair.
- **Evidence**: `8f206fa422` (2024-09-20, Alexey Kuleshevich, "Apply the same unregistration
  optimization to pre-Conway eras"). Before: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:279-291`
  at `8f206fa422^`. The state update is equivalent — `UM.extractStakingCredential` removes the
  `UMElem` and the pointer entries, matching the old `u1/u2/u3` triple. One residual: the guard
  changed from "has an `RDPair`" to "the `UMElem` exists at all", which differ for a `UMElem`
  with `SNothing` reward-deposit; no pre-Conway rule appears able to produce one.
- **Consequence if wrong**: failure-set mismatch; no state divergence.
- **Mainnet exposure**: **NONE** for replay, by construction.
- **Test vector**: Mary tx containing `UnRegTxCert cred` for a credential absent from the reward
  map. Historical: `[StakeKeyNotRegisteredDELEG cred, StakeKeyNonZeroAccountBalanceDELEG Nothing]`
  (accumulated newest-first, so reversed in the reported list — see UTX-02).
  Current: `[StakeKeyNotRegisteredDELEG cred]`.
- **Existing golden data**: NONE.

### HIS-14: Two epoch-boundary ada-conservation invariants became `assert`s or vanished, and `assert` is compiled out under `-O`
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: `CorruptRewardUpdate` — every era, PV2 onward. `UnexpectedDepositPot` —
  Shelley PV2 through Babbage PV8 (the NEWPP rule does not exist in Conway).
- **Behaviour**: `updateRewards` used to assert ada conservation of the reward update as a real
  NEWEPOCH predicate,
  `Val.isZero (dt <> (dr <> toDeltaCoin totRs <> df)) ?! CorruptRewardUpdate ru'`;
  it is now `assert (Val.isZero …) (pure ())`, which GHC removes under optimisation. Separately,
  the NEWPP rule used to check `obligationCurr == utxosDeposited utxoState ?! UnexpectedDepositPot …`
  whenever new protocol parameters were adopted; that check is gone, and
  `PredicateFailure (NEWPP era)` is now `Void`.
- **Naive-implementation trap**: none for correct chains — neither ever fired on mainnet. The trap
  is the opposite one: an implementation that keeps these as hard checks will halt on a state it
  computed wrongly *later* rather than silently drifting, which is the behaviour you want. Do not
  drop them because current source did.
- **Evidence**:
  - `224b3c8205` (2025-05-02, Aniket Deshpande, "Remove CorruptRewardUpdate from
    ShelleyNewEpochPredFailure."); before `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/NewEpoch.hs:264-268`
    at that commit's parent, after `:235`.
  - `c6942ff6be` (2024-05-02, Alexey Kuleshevich, "Improve safety of `PParams` prediction with the
    use of new specialized type `FuturePParams`"), deleting the `UnexpectedDepositPot` block from
    `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Newpp.hs` (the deleted code carried its own
    `-- TODO: remove this predicate check. See #4158`). Precursor `ee346a6e04` (2024-02-29,
    "Fixup the NEWPP rule:") had first *widened* the check.
  - Follow-up `a507f92933` (2025-08-28, "Made predicate failures for NEWEPOCH subrules Void")
    deleted `ShelleyNewEpochPredFailure`, `ShelleyEpochPredFailure`, `ShelleyMirPredFailure`,
    `ShelleyPoolreapPredFailure`, `ShelleySnapPredFailure` and `ShelleyNewppPredFailure` outright.
  - Neither removal is gated.
- **Consequence if wrong**: if a reimplementation's reward arithmetic is wrong, current source
  applies the inconsistent update silently and the ada supply drifts; the historical code raised a
  TICK-level error. This is a *loss of a tripwire*, not a divergence.
- **Mainnet exposure**: **NONE** — neither predicate ever fired on mainnet. Relevant because the
  deposit pot *was* historically out of step in the eras touched by `546b83dd5f` ("Redo how we
  manage deposits", the same commit as UTX-17).
- **Test vector**: not constructible from valid chain data.
- **Existing golden data**: NONE.

### HIS-15: `DelegateeNotRegisteredDELEG` moved from DELEGS to DELEG and withdrawal draining moved from DELEGS to LEDGER — both change the CBOR shape of pre-Conway `ApplyTxError`
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Shelley PV2 through Babbage PV8.
- **Behaviour**: `ShelleyDelegsPredFailure` lost its **CBOR tag 0** constructor and became a
  newtype holding only `DelplFailure` (tag 1); the check reappeared inside the DELEG rule as
  `Map.member stakePool (psStakePools …) ?! DelegateeNotRegisteredDELEG stakePool` with a new
  **tag 16** on `ShelleyDelegPredFailure`. Separately, the draining of withdrawals moved out of
  the `Empty` base case of `delegsTransition` into the LEDGER rule, and
  `WithdrawalsNotInRewardsDELEGS` was replaced by the pair
  `ShelleyWithdrawalsMissingAccounts` + `ShelleyIncompleteWithdrawals`.
- **Naive-implementation trap**: emitting the modern nesting for a pre-Conway failure. The
  *ordering* is preserved — the old rule recursed `gamma :|> txCert`, so the base case (which
  drained withdrawals) ran before any certificate, exactly where the LEDGER rule now drains — so
  the accept/reject decision and the state are unchanged.
- **Evidence**: `d77aaa244b` (2026-01-08, Fabrizio Ferrai, "Move DelegateeNotRegisteredDELEG from
  DELEGS to DELEG in Shelley"), current check at
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:291-294`;
  `b39fca8334` (2025-10-16, Aniket Deshpande, "Move withdrawals-draining from DELEGS to LEDGER").
  Neither is gated.
- **Consequence if wrong**: historical `ApplyTxError` blobs encoded with DELEGS tag 0 no longer
  decode, and newly produced errors have a different nesting. No state divergence.
- **Mainnet exposure**: **NONE** for replay.
- **Test vector**: Allegra tx delegating to an unregistered pool. Historical CBOR:
  `DelegsFailure (DelegateeNotRegisteredDELEG poolId)` at DELEGS tag 0. Current:
  `DelegsFailure (DelplFailure (DelegFailure (DelegateeNotRegisteredDELEG poolId)))` at DELEG tag 16.
- **Existing golden data**: NONE; the shapes are recoverable from `git show d77aaa244b^`.

---

## C. Gates that moved rather than vanished — invisible to a `pvMajor` grep

These are behaviour-preserving in the Haskell, and are listed because the *gate is no longer
findable*. A reimplementation organised by rule rather than by era will collapse them.

### HIS-16: The Plutus validity-interval **upper bound is closed** for PV5–PV8 and half-open from PV9 — the switch became an era-dispatched pair of near-identical functions
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Alonzo PV5/PV6 and Babbage PV7/PV8 for the closed form; Conway PV9+ for the
  half-open form. Only the `ValidityInterval SNothing (SJust i)` case — a transaction with an
  `invalidHereafter` but no `invalidBefore`.
- **Behaviour**: `transValidityInterval` now exists **twice**, with the same name and almost the
  same body: `Cardano.Ledger.Alonzo.Plutus.TxInfo` (used by the Alonzo and Babbage
  `EraPlutusTxInfo` instances) returns `PV1.to t` — a **closed** upper bound; and
  `Cardano.Ledger.Conway.TxInfo` (used by Conway and Dijkstra) returns
  `PV1.Interval (PV1.LowerBound PV1.NegInf True) (PV1.strictUpperBound t)`. Until 2025-08-21 there
  was one function with `if hardforkConwayTranslateUpperBoundForPlutusScripts protVer`
  (`pvMajor pv > natVersion @8`). Note the `(SJust i, SJust j)` case has used
  `strictUpperBound` since Alonzo's first day and is *not* affected.
- **Naive-implementation trap**: writing one `transValidityInterval`. Whichever branch you pick,
  the other era range is wrong: Alonzo/Babbage scripts see `t` as *included* in the range,
  Conway scripts see it as *excluded*. `Interval.contains`, `Interval.to` and the `member`
  builtin all read that flag.
- **Evidence**: gate introduced by `59fcbea498` (2022-09-16, "Fix transVITime to use open upper
  bound.") as `HardForks.translateUpperBoundForPlutusScripts pp = pvMajor … > natVersion @8`;
  renamed to `hardforkConwayTranslateUpperBoundForPlutusScripts` by `91ecd56d83`; replaced by era
  dispatch in `69dbfcdbe5` (2025-08-21, Aniket Deshpande, "Make transValidityInterval depend on
  eras."; body lists *"Remove: hardforkConwayTranslateUpperBoundForPlutusScripts"*).
  Current: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:283-304` versus
  `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:826-850`.
- **Consequence if wrong**: for any PV5–PV8 transaction with only an upper bound, a script that
  tests the boundary slot gets the opposite answer, flipping `IsValid`.
- **Mainnet exposure**: **CONFIRMED that the code paths differ**; whether a script ever tested the
  exact boundary is UNKNOWN. Settling query: `SELECT count(*) FROM tx t JOIN block b ON t.block_id=b.id
   WHERE b.epoch_no BETWEEN 290 AND 506 AND t.invalid_before IS NULL AND t.invalid_hereafter IS NOT NULL
   AND EXISTS (SELECT 1 FROM redeemer r WHERE r.tx_id = t.id);`
- **Test vector**: Babbage tx, `vldt = ValidityInterval SNothing (SJust s)`.
  Expected `txInfoValidRange = Interval (LowerBound NegInf True) (UpperBound (Finite t) **True**)`.
  The same transaction in Conway: `… (UpperBound (Finite t) **False**)`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/TxInfoSpec.hs:86`
  (`transVITimeUpperBoundIsOpen`, moved there by `69dbfcdbe5`) pins the Conway side;
  `eras/alonzo/impl/test/Test/Cardano/Ledger/Alonzo/TxInfoSpec.hs` at `69dbfcdbe5^` pinned both.

### HIS-17: Alonzo's Plutus context **silently drops** Byron-address inputs and outputs; Babbage+ raises a translation error — the switch became an era instance
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Alonzo PV5/PV6 for the lenient form; Babbage PV7 onward for the strict form.
- **Behaviour**: `instance EraPlutusTxInfo 'PlutusV1 AlonzoEra` builds `txInfoInputs` with
  `catMaybes txInsMaybes` and `txInfoOutputs` with `mapMaybe transTxOut`, so a `TxIn` or `TxOut`
  at a Byron bootstrap address is simply **omitted from the script's view of the transaction**.
  Babbage and Conway use `mapM`, turning the same case into `ByronTxOutInContext` /
  `ByronTxInInContext`. This used to be one function gated on
  `HardForks.failInPresenceOfByronAddress pv = pvMajor pv > natVersion @6`.
- **Naive-implementation trap**: raising a translation error in Alonzo. A PV5/PV6 transaction that
  spends a Byron UTxO alongside a script UTxO validated on mainnet with the Byron entry missing
  from `txInfoInputs`; erroring instead rejects the block.
- **Evidence**: switch introduced by `79fb48d14e` (2022-01-12, "Plutus to fail phase 1 validation
  on Byron addr"; body: *"This change will happen at the next hard fork, major protocol version 7"*);
  replaced by era dispatch in `efaca5489d` (2022-02-18, "Plutus V2 in the Babbage Era"). The
  intent survives as a comment — `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:151-153`:
  ```haskell
  { -- A mistake was made in Alonzo of filtering out Byron addresses, so we need to
    -- preserve this behavior by only retaining the Just case:
    PV1.txInfoInputs = catMaybes txInsMaybes
  ```
- **Consequence if wrong**: rejection of any PV5/PV6 block whose script transaction touches a
  Byron address; or, in the other direction, acceptance in Babbage of something mainnet rejected.
- **Mainnet exposure**: **UNKNOWN**. Settling query: `SELECT count(*) FROM tx_in i
   JOIN tx_out o ON o.tx_id=i.tx_out_id AND o.index=i.tx_out_index
   JOIN tx t ON i.tx_in_id=t.id JOIN block b ON t.block_id=b.id
   WHERE b.epoch_no BETWEEN 290 AND 364 AND o.address_has_script = false AND o.address LIKE 'Ae2%'
   AND EXISTS (SELECT 1 FROM redeemer r WHERE r.tx_id=t.id);`
- **Test vector**: Alonzo tx spending one Byron UTxO and one PlutusV1 script UTxO.
  Historical/current-Alonzo `txInfoInputs` has **one** element. Babbage: `ByronTxInInContext`.
- **Existing golden data**: `eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/TxInfo.hs`
  (180 lines added by `79fb48d14e`) exercised both branches.

---

## D. Conway-era changes made after mainnet reached PV9

### HIS-18: The `ZeroTreasuryWithdrawals` check was un-gated, so a zero-sum treasury-withdrawal proposal that PV9 accepted is now rejected
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Conway PV9 only (2024-09-01 to 2025-01-29). PV10 and PV11 already enforced it.
- **Behaviour**: `F.fold wdrls /= mempty ?! ZeroTreasuryWithdrawals pProcGovAction` now runs
  unconditionally in the GOV rule. It was added un-gated mid-PV9 by `eaae11f900` (2024-09-17),
  *then* wrapped in `unless (hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL))` by
  `9f66649899` (2024-09-24) precisely because PV9 was already live, and the gate was removed again
  in 2026.
- **Naive-implementation trap**: rejecting a zero-sum `TreasuryWithdrawals` proposal in a PV9
  block. Note the two-week window in September 2024 where the reference itself was un-gated.
- **Evidence**: `c2c95f79bf` (2026-05-05, "Make ZeroTreasuryWithdrawals a permanent check in gov
  state transation rule"). Current: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:550-551`.
- **Consequence if wrong**: rejection of a PV9 block containing such a proposal; sync stops there.
- **Mainnet exposure**: the removal commit states preview, preprod and mainnet were replayed and
  no such proposal was found — so **NONE**, but empirically rather than by construction. Settling
  query: `SELECT count(*) FROM treasury_withdrawal WHERE amount = 0;` plus a check for proposals
  whose withdrawal map is empty.
- **Test vector**: Conway PV9 `ProposalProcedure` with `TreasuryWithdrawals` and an empty (or
  all-zero) withdrawal map. Historical: accepted into `Proposals`, deposit taken.
  Current: `ZeroTreasuryWithdrawals`.
- **Existing golden data**: NONE.

### HIS-19: Three new un-gated ceilings on the proposed protocol version — one of them in a **decoder**
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Conway PV9, PV10 and PV11.
- **Behaviour**: three separate restrictions, none of them gated on protocol version:
  1. `preceedingHardFork` now forces the `pvCanFollow` comparison against the **current** protocol
     version whenever `Just (pvMajor newProtVer) > succVersion (pvMajor (pp ^. ppProtocolVersionL))`,
     so a *chained* `HardForkInitiation` (proposing N+2 while pointing at a pending N+1 proposal)
     now fails with `ProposalCantFollow`. Historically it was accepted into `Proposals`.
  2. The `GovAction` decoder uses `decodeProtVer @era`, which `fail`s when
     `major > succVersion (ProtVerHigh era)`. `ProtVerHigh ConwayEra = 11`, so a
     `HardForkInitiation` naming major 13 or above is now **undecodable**.
  3. `ConwayBBODY` gained `HeaderProtVerTooHigh`, rejecting a block whose *header* major version
     exceeds `succ` of the current on-chain major — active on `Mainnet` unconditionally
     (the testnet escape hatch from `146fe56d0c` applies only to `Testnet`).
- **Naive-implementation trap**: implementing all three. Restriction 2 is the dangerous one: it
  sits at the CBOR layer, so it cannot be relaxed by a rule-level tolerance, and a block that
  historically decoded fine becomes undecodable.
- **Evidence**: `e828c781af` (2026-02-06, "Prevent PV12 from appearing in a block, until we are in
  PV11" — originally gated on `pvMajor < 11`); `f1028edfdd` (2026-02-26, "Prevent too high major
  version in `HardForkInitiation`" — **removed** that gate);
  `0df66f73a8` (2026-02-26, "Prevent too high major version in the block header");
  `d9fe0d44c0` (2026-04-14, "Fix DecCBOR instances to reject 'ProtVer' values exceeding the era
  maximum"). Current: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:680-694` and `:499-509`;
  `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:937-940`, `:955-957`;
  `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:254-264`;
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:303-321`.
- **Consequence if wrong**: rejection (or non-decoding) of a historical Conway block carrying an
  out-of-range `HardForkInitiation`. Restrictions 1 and 2 compose: such a proposal could only ever
  have been accepted via the chained route that restriction 1 now blocks.
- **Mainnet exposure**: **UNKNOWN**, presumed NONE — the issues that motivated these
  (#5595, #5763) concern testnets. Settling query:
  `SELECT gap.id, gap.type, gap.description FROM gov_action_proposal gap
   WHERE gap.type = 'HardForkInitiation';` then inspect each `description->'protocolVersion'`.
- **Test vector**: Conway PV10 block containing a `HardForkInitiation (SJust prevPendingId) (ProtVer 12 0)`
  where the pending proposal targets 11. Historical: accepted. Current: `ProposalCantFollow`.
- **Existing golden data**: NONE.

### HIS-20: DRep un-registration did **not** clear its delegators' forward delegation for the first weeks of mainnet Conway
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Conway PV9, from 2024-09-01 (epoch 507) until the node release carrying
  `b0e6fe8c96` — roughly epochs 507–509.
- **Behaviour**: `ConwayUnRegDRep` now runs `clearDRepDelegations (drepDelegs dRepState)`, setting
  each delegator's `dRepDelegation` to `Nothing`. At mainnet Conway launch it was simply
  `pure vState {vsDReps = Map.delete cred vsDReps}` — the delegators kept a dangling forward
  delegation to a DRep that no longer existed.
- **Naive-implementation trap**: clearing the delegations, as current source does. The DRep stake
  distribution feeds RATIFY, so a wrongly-cleared delegation changes ratification outcomes. The
  PV9→PV10 `HARDFORK` rule does **not** repair this: `updateDRepDelegations`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/HardFork.hs:80-104`) only strips delegations
  to *non-existent* DReps, so a delegation that was cleared but should have survived stays cleared.
  A closely related residual: `66b2b85165` (2026-02-11, "Fix preservation of bug for reverse DReps
  delegations") restored the PV9 quirk for *predefined* DReps but not for the case where the new
  delegatee is a `DRepCredential` absent from `vsDReps` — `Map.adjust` is a no-op there, so the old
  reverse delegation is retained, whereas the PV9 code removed it. That path is reachable at PV9
  because `DelegateeDRepNotRegisteredDELEG` is skipped during the bootstrap phase.
- **Evidence**: `b0e6fe8c96` (2024-09-28, "Implement cleanup of delegations upon DRep
  unregistration"), with `bc5f8d8866` (2024-09-28, adding `drepDelegs`) and `b121543ea2`
  (2024-10-03, adding the PV10 HARDFORK recompute). Before:
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:261-267` at `7cb30c27fe`
  (2024-08-31, the last commit before mainnet Conway). After:
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:244-254`. Not gated.
  Partial gate for the related quirk: `preserveIncorrectDelegation = pvMajor pv < natVersion @10`
  at `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:350-380`.
- **Consequence if wrong**: a different DRep stake distribution from epoch 507 onward, hence
  different `RATIFY` outcomes, hence a different enacted-governance state. Permanent.
- **Mainnet exposure**: **UNKNOWN**. Settling query (db-sync):
  `SELECT d.tx_id FROM drep_registration d WHERE d.deposit < 0
     AND EXISTS (SELECT 1 FROM delegation_vote v WHERE v.drep_hash_id = d.drep_hash_id)
     AND d.tx_id IN (SELECT id FROM tx WHERE block_id IN (SELECT id FROM block WHERE epoch_no BETWEEN 507 AND 510));`
  — a DRep un-registration in epochs 507–510 that had at least one delegator.
- **Test vector**: Conway PV9. Register DRep `d`; delegate credential `c` to `d`; un-register `d`.
  Historical `accounts[c].dRepDelegation`: `Just (DRepCredential d)` (dangling).
  Current source: `Nothing`.
- **Existing golden data**: NONE that pins the pre-`b0e6fe8c96` shape.

---

## E. Narrowed decoders and derived caches

### HIS-21: Numeric protocol parameters were narrowed from `Natural` to fixed-width words, so an out-of-range historical update proposal no longer decodes
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: every era with a `PParamsUpdate` inside a transaction body — Shelley PV2 through
  Babbage PV8 (update proposals; key 6 of the tx body), and Conway `ParameterChange` actions.
- **Behaviour**: `sppNOpt` is now `HKD f Word16` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:115`)
  where it was `HKD f Natural`; `maxBBSize`, `maxTxSize` and `maxBHSize` were narrowed the same
  way. `DecCBOR Natural` accepts any non-negative integer; `DecCBOR Word16`/`Word32` fail above
  their bound. The narrowing is not gated on any version, and it also changed the CDDL.
- **Naive-implementation trap**: none if you copy the current widths — but note that an
  out-of-range value in a *proposal* was historically harmless, since a proposal only takes effect
  at quorum. The historical decoder accepted it and the historical `NEWPP` rule simply applied
  whatever it decoded. A reimplementation that rejects the transaction outright rejects the block.
- **Evidence**: `3e9e752090` (2024-12-03, "Change type of `nOpt` pparam to Word16"), with
  `62c6ea8cdd` / `31e7723e95` doing the same for the size parameters. The commit also edited
  `eras/shelley/impl/cddl-files/shelley.cddl`, `alonzo.cddl` and `babbage.cddl` retroactively.
- **Consequence if wrong**: a pre-Conway block containing an update proposal with
  `nOpt > 65535` (or a size parameter over `Word32`) fails to deserialise; the sync stops.
- **Mainnet exposure**: **UNKNOWN**, and probably NONE — update proposals on mainnet came from
  the genesis delegates via `cardano-cli`, so the values were sane. Settling query:
  `SELECT epoch_no, optimal_pool_count, max_block_size, max_tx_size, max_bh_size FROM epoch_param;`
  only shows *enacted* values; to see rejected/never-quorate proposals you need the raw tx bodies
  of pre-Conway blocks with a key-6 field.
- **Test vector**: Shelley `ProposedPPUpdates` with `nOpt = 100000`. Historical: decodes, proposal
  recorded, discarded at the epoch boundary for want of quorum. Current: decoder failure.
- **Existing golden data**: NONE.

### HIS-22: POOLREAP now clears delegations through a **derived index** rather than scanning the account map
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: every era, PV2 onward — POOLREAP is the Shelley rule reused unchanged by all eras.
- **Behaviour**: when a pool is reaped, the delegations pointing at it must be cleared. The
  implementation that ran for the chain's whole history mapped over the entire account map and
  cleared any account whose `stakePool` was in the retired set — ground truth by construction.
  Current source instead takes `foldMap spsDelegators (Map.restrictKeys (cState ^. certPStateL . psStakePoolsL) pools)`,
  a maintained reverse index, and clears exactly those credentials.
- **Naive-implementation trap**: the two agree only while the index is exact. It has already been
  wrong once: re-registering a pool created a `futureStakePools` entry with `spsDelegators = mempty`,
  so any delegation made between the re-registration and the epoch boundary was silently *not*
  cleared. If you implement the index, you inherit the obligation to maintain it across pool
  re-registration, undelegation and redelegation. If you implement the scan, you are guaranteed to
  match the historical chain.
- **Evidence**: `687d19c21e` (2025-08-12, "Rewrite `Pool` and `PoolReap` rules without set-algebra
  operators") kept the scan; `9b0c43596d` (2025-10-30, "Use `StakePoolState` delegs to remove
  delegations when retiring pools") introduced the index; `5197446d07` (2025-10-24, "Set delegators
  of updated pools in `PoolReap` rule") is the bug fix:
  ```haskell
  psStakePools = Map.unionWith (\new old -> new {spsDelegators = spsDelegators old})
                   (ps0 ^. psFutureStakePoolsL) (ps0 ^. psStakePoolsL)
  ```
  Before/after in `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs`:
  ```haskell
  -- before
  & certDStateL . accountsL %~ removeStakePoolDelegations retired . addToBalanceAccounts refunds
  --   removeStakePoolDelegations :: Set (KeyHash StakePool) -> Accounts era -> Accounts era
  -- after
  & certDStateL . accountsL %~ removeStakePoolDelegations (delegsToClear cs retired) . addToBalanceAccounts refunds
  --   removeStakePoolDelegations :: Set (Credential Staking) -> Accounts era -> Accounts era
  ```
  Not gated.
- **Consequence if wrong**: a delegation survives (or does not) past pool retirement, which changes
  the next epoch's stake distribution, the pool distribution and the leader schedule.
- **Mainnet exposure**: **UNKNOWN** — it depends on whether any pool was re-registered and then
  received a new delegation before being reaped. Pool re-registration is routine, so this is
  plausible. Settling query: `SELECT ph.view, pu.registered_tx_id, pr.retiring_epoch
   FROM pool_retire pr JOIN pool_hash ph ON pr.hash_id = ph.id
   JOIN pool_update pu ON pu.hash_id = ph.id WHERE pu.registered_tx_id > pr.announced_tx_id;`
  then check for delegations to that pool between the re-registration and the retirement epoch.
  Cheaper and definitive: replay a range of epochs with both implementations and diff `PoolDistr`.
- **Test vector**: register pool `p`; delegate `c1`; announce retirement of `p` for epoch `e`;
  re-register `p` (creating a `futureStakePools` entry); delegate `c2`; cross epoch `e`.
  Expected (historical, and after `5197446d07`): both `c1` and `c2` lose their delegation.
- **Existing golden data**: NONE. `5197446d07` is the closest thing to a regression test.

### HIS-23: The reward pulser's step size and the shape of `NewEpochState` changed repeatedly, ungated — the amounts are preserved, the serialised state is not
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: every era. The individual changes landed during Alonzo PV5 (2021-10), Alonzo PV6
  (2022-03), Babbage PV8 (2022-12) and Conway PV9/PV10 (2025).
- **Behaviour**: five ungated changes to the reward machinery, none of which alters a reward
  amount, all of which alter `NewEpochState`:
  1. `4e43452b6e` (2021-10-14, "force the reward pulser to completion sooner"):
     `pulseSize = max 1 (ceiling ((numPools * f) / (6*k)))` → `(4*k)`, plus a `RewardsTooLate`
     branch that forces `completeStep` `2k/f` slots before the epoch ends.
  2. `925ee265b6` (2022-03-03, "Use the correct pulseSize"):
     `ceiling ((numStakeCreds * f) / (4*k))` → `ceiling (numStakeCreds / (4*k))`. With mainnet
     `f = 0.05` this is a **20×** jump. Current:
     `eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:114`.
  3. `2814c7a4b7` (2021-11-09, "Compute rewards by folding/pulsing on stake creds"): rewrote
     `rewardOnePool` into `mkPoolRewardInfo` + `rewardOnePoolMember` and changed the pulse unit
     from pools to stake credentials; the CBOR of `RewardSnapShot`, `FreeVars` and `RewardAns`
     all changed. Amount-equivalent (I checked `notPoolOwner`, the `addrsRew` prefilter, the
     zero-member-reward drop and `sigma`/`sigmaA`/`ostake`).
  4. `e98c1c7b65` (2022-12-07, "memoize stake pool stake distribution in snapshots"): NEWEPOCH
     stopped computing `pd' = calculatePoolDistr (ssStakeSet ss)` and now reads
     `ssStakeMarkPoolDistr (esSnapshots es)`, memoised one epoch earlier in SNAP. Equivalent
     provided `ssStakeMark` is not mutated in between — an invariant, not a version check.
     Current: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/NewEpoch.hs:169`.
  5. `ddd3094fd2` (2025-02-07, "Switch from `IncrementalStake` to era dependent `InstantStake`"):
     zero-stake credentials are now omitted from the `Stake` map, compensated by
     `fromMaybe mempty` at `libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:288-297`
     and by `spssNumDelegators > 0` at `:184-188`. `PoolDistr` membership and reward amounts are
     preserved; `numStakeCreds` (hence pulse size, hence item 2) is not.
- **Naive-implementation trap**: reproducing the *pulser* at all. It is an optimisation, not a
  rule: any implementation that computes the whole `RewardUpdate` at the `RUPD` deadline gets the
  same answer. The trap is assuming the intermediate `nesRu` is comparable across
  implementations, or hashing `NewEpochState`.
- **Evidence**: the five commits above, all ancestors of `master`, none gated.
- **Consequence if wrong**: no divergence in rewards, stake distribution or block validity.
  Divergence in any serialised ledger-state snapshot, in db-sync's view of `nesRu`, and in
  anything that compares `NewEpochState` bytes across node versions.
- **Mainnet exposure**: **NONE** for chain state.
- **Test vector**: not applicable — the invariant to test is that the final `RewardUpdate` is
  independent of `pulseSize`.
- **Existing golden data**: NONE.

### HIS-24: The hard-fork combinator no longer treats the last known era as eternal
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: all eras; the change landed 2022-05-18, i.e. during Alonzo PV6.
- **Behaviour**: `Summary` construction used to special-case the final era:
  ```haskell
  go (ExactlyCons params ExactlyNil) (TZ Current{..}) =
      -- The current era is the last. We assume it lasts until all eternity.
      NonEmptyOne (EraSummary currentStart EraUnbounded params)
  ```
  It now goes through the same `TransitionKnown`/`TransitionUnknown`/`TransitionImpossible` +
  `applySafeZone` path as every other era, and the `Summary` decoder's `fixEndBound` (which forced
  the last decoded era unbounded) was deleted. `forecastFinalEra`/`forecastNotFinal` collapsed into
  `oneForecast`, which now raises `OutsideForecastRange` past a known end.
- **Naive-implementation trap**: this is the *cause* of HIS-02. The unbounded-final-era behaviour
  is what let mainnet accept Alonzo transactions with TTLs past the horizon; once it was fixed,
  the ledger needed `unsafeLinearExtendEpochInfo` to keep replaying them. An implementation that
  builds a correct bounded era summary *and* omits the linear extension reproduces the bug's
  removal without its compensation.
- **Evidence**: `6cafbe0846` (2022-05-18, Nicolas Frisby, "consensus: bugfix, stop assuming the
  last known HFC era is eternal"), `ouroboros-consensus/.../HardFork/Combinator/State/Infra.hs`
  and `.../HardFork/Combinator/Ledger.hs`. Not gated.
- **Consequence if wrong**: `PastHorizonException` where the historical node answered, or the
  reverse. For a replaying node all era transitions are `TransitionKnown` from the ledger state,
  so the last-known-era branch is only reachable at the chain tip — it changes how far ahead a
  node can forecast, not whether a block is valid.
- **Mainnet exposure**: **NONE directly**; see HIS-02 for the consequence that is CONFIRMED.
- **Test vector**: not applicable.
- **Existing golden data**: NONE.

### HIS-25: The `isSelfIssued` chain-selection tiebreaker existed from Shelley to Alonzo and was removed unconditionally
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: TPraos eras, PV2 through PV6.
- **Behaviour**: the TPraos chain order used to be
  ```haskell
  compare = mconcat [ compare `on` csvChainLength
                    , whenSame csvSlotNo (compare `on` csvSelfIssued)
                    , whenSame csvIssuer (compare `on` csvIssueNo)
                    , compare `on` Down . csvLeaderVRF ]
  ```
  The `SelectView` machinery that hashed the node's own block-issuer VKeys to decide
  `SelfIssued`/`NotSelfIssued` was deleted along with the tiebreaker.
- **Naive-implementation trap**: none in practice. The tiebreaker depended on *which keys the
  running node held*, so a syncing, non-block-producing node saw `NotSelfIssued` for every header
  and the comparison was a constant. Recorded so the missing clause is not mistaken for an
  omission when reading the historical rule.
- **Evidence**: `6bfeaf6877` (2022-03-23, Alexander Esgen, "Shelley: remove isSelfIssued
  tiebreaker"), removing the clause from `TPraos.hs:308` and the machinery from
  `.../Shelley/Ledger/TPraos.hs`. Introduced by `6ea23ff84` (2020-06-30). Not gated.
- **Consequence if wrong**: none for archival replay.
- **Mainnet exposure**: **NONE** for a non-forging node.
- **Test vector**: not applicable.
- **Existing golden data**: NONE.

---

## F. Plutus context, cost models and script collection

### HIS-26: Adding `PlutusV4` to the `Language` enum retroactively re-interprets cost-model key 3 in every Conway PV9/PV10 block
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Conway PV9 (from 2024-09-01) and PV10 (from 2025-01-29) — every block decoded
  with decoder version ≥ 9, until the release carrying `bdade84949` (2025-06-05).
- **Behaviour**: `decodeCostModels` uses the *lenient* decoder from decoder version 9 onward.
  `mkCostModelsLenient` looks each map key up with `mkLanguageEnum`; a key it does not recognise
  goes into `costModelsUnknown` untouched, while a key it *does* recognise is passed to
  `mkCostModel`, which **fails the whole decoder** if the parameter list is too short. When PV9
  and PV10 were running, `Language` had three constructors, so `mkLanguageEnum 3 = Nothing` and a
  cost-model entry at key 3 was retained as unknown. Today `mkLanguageEnum 3 = Just PlutusV4` with
  `costModelInitParamCount PlutusV4 = 251`, so the same entry is either promoted into
  `costModelsValid` (changing `ppCostModelsL` and `getLanguageView`) or, if it carries fewer than
  251 parameters, aborts deserialisation.
- **Naive-implementation trap**: keying the "known languages" set off the enum you happen to have
  compiled. The set of recognised cost-model keys is *protocol-version-dependent state*, and there
  is no `ifDecoderVersionAtLeast` on `mkLanguageEnum` or `mkCostModelsLenient`. Every future
  language added to `Language` repeats this. A conforming implementation must treat key ≥ 3 as
  unknown for PV9/PV10, key ≥ 4 as unknown for PV11, and so on.
- **Evidence**: `bdade84949` (2025-06-05, Lucsanszky, "Add `PlutusV4`").
  Before: `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:224-228` at that commit's
  parent — `data Language = PlutusV1 | PlutusV2 | PlutusV3`.
  After: `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:273-278` and `:296-302`.
  Consumer: `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:426-443`; the
  decoder-version gate that *is* present is at `:311-317`. Not gated on the new language.
- **Consequence if wrong**: either the block fails to deserialise (sync stops) or the enacted
  protocol parameters differ from the historical ones. `flattenCostModels` re-serialises unknown
  and valid entries identically, so the ledger-state bytes match — but `costModelsValid` and
  therefore `getLanguageView` do not, which changes `ScriptIntegrityHash` computation for any
  transaction using that language.
- **Mainnet exposure**: **UNKNOWN**, probably NONE — no mainnet governance action is known to have
  proposed a cost model at key 3. Settling query (db-sync):
  `SELECT gap.id, gap.description FROM gov_action_proposal gap WHERE gap.type = 'ParameterChange'
   AND gap.description::text LIKE '%costModels%';` then inspect each for a key `3` entry. Also
  check the Conway genesis and every enacted `epoch_param.cost_model_id`.
- **Test vector**: Conway PV9 `ParameterChange` with `cost_models = {3: [1,2,3]}`.
  Historical: decodes, `costModelsUnknown = {3 ↦ [1,2,3]}`, `costModelsValid` untouched.
  Current source: `fail "CostModel construction failure: …"` — the transaction does not decode.
- **Existing golden data**: NONE.

### HIS-27: Cost-model parameters were narrowed from `Integer` to `Int64`, at every protocol version
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Alonzo PV5/PV6 and Babbage PV7/PV8 (the legacy `decodeCostModelLegacy` path) and
  Conway PV9+ (the lenient path).
- **Behaviour**: `cmValues :: ![Int64]` and `mkCostModel :: Language -> [Int64] -> …` where they
  were `[Integer]`; `decodeCostModelLegacy` now decodes `[Int64]`. A cost-model parameter outside
  `[-2^63, 2^63-1]` used to decode as an `Integer` and be handed to Plutus'
  `mkEvaluationContext`; it now aborts the CBOR decoder.
- **Naive-implementation trap**: using a 64-bit integer type for cost-model parameters, which is
  what current source says. Re-encoding of in-range values is byte-identical, so this only bites
  on an absurd proposal.
- **Evidence**: `7c59e3a230` (2024-04-18, Alexey Kuleshevich, "Switch CostModel parameter type to
  `Int64`"). Before: `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:116-119`,
  `:216` at that commit's parent. After: `:129`, `:278-291`, `:323`. Not gated.
- **Consequence if wrong**: an update proposal or governance action carrying an out-of-range
  cost-model parameter makes the transaction undecodable, so the block cannot be replayed.
- **Mainnet exposure**: **UNKNOWN**, near-certainly NONE — mainnet cost models came from Plutus'
  own parameter sets. Settling method: byte-level scan of pre-Conway `ProposedPPUpdates` key 18
  (`costmdls`) and Conway `ParameterChange` actions for any integer outside `Int64`.
- **Test vector**: Alonzo `ProposedPPUpdates` with a `costmdls` entry containing `2^70`.
  Historical: decodes; the value reaches Plutus. Current: decoder error.
- **Existing golden data**: NONE.

### HIS-28: Babbage's pointer-address decoder was changed from hard-failing to normalising, and the `Ptr` a Plutus script sees is now clamped to 32/16/16 bits
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: two overlapping windows — the script-context clamping applies to Alonzo PV5/PV6
  and Babbage PV7/PV8 (pointer stake references still reached `transStakeReference`); the decoder
  change applies to Babbage PV7/PV8 only.
- **Behaviour**: two ungated changes and one moved gate.
  1. `decodePtrLenient` used to read a full `Word64` slot and `Word16` tx/cert indices, and
     `transStakeReference` handed the script `PV1.StakingPtr <word64Slot> txIx certIx`. It now
     builds the pointer with `mkPtrNormalized`, which clamps the **entire** pointer to
     `Ptr 0 0 0` when the slot exceeds `Word32` or either index exceeds `Word16`, and
     `transStakeReference` reads the narrowed `SlotNo32`.
  2. The decoder-version gate for pointer strictness moved from `natVersion @7` to `natVersion @9`,
     so Babbage PV7/PV8 changed from `fromCborRigorousBothAddr` (hard failure on an out-of-range
     pointer) to `fromCborRigorousBothAddr True` (normalise to zeros).
  3. See HIS-08 for the third change, which re-serialises the stored compact address.
- **Naive-implementation trap**: implementing one pointer decoder. Three regimes are needed —
  decoder version < 7 (fully lenient, trailing junk tolerated), 7–8 (pointer-lenient, no junk),
  ≥ 9 (strict) — and the *value* handed to a Plutus script must be the clamped one from Alonzo
  onward but the un-clamped `Word64` one for any historical state built before 2025-01. See
  ADR-04 / ADR-06 / ADR-08 in `07-address-crypto-encodings.md` for the current three-tier shape;
  what this entry adds is that tier 7–8 *changed* in 2025 and the clamping is 2025 too.
- **Evidence**:
  - `eae67bed75` (2025-01-11, Alexey Kuleshevich, "Make pointers normalized upon deserialization").
    Before: `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:732-737` and
    `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/TxInfo.hs:137` at that commit's parent.
    After: `Address.hs:784-789`, `Credential.hs:280-286`, `Plutus/TxInfo.hs:135-136`. Not gated.
  - `e9a8eab79e` / `79c45797f4` (2025-03-03, "Make TxOut decoding more lenient for eras prior to
    Conway"). Before: `Address.hs:429-430` — `ifDecoderVersionAtLeast (natVersion @7)
    fromCborRigorousBothAddr fromCborBackwardsBothAddr`. After: `Address.hs:459-475`, the nested
    7/9 form; and `Credential.hs`'s `DecCBORGroup Ptr` gate moved from `natVersion @7` to
    `natVersion @9`.
- **Consequence if wrong**: (a) a Plutus script spending a UTxO at a bogus pointer address sees a
  different `StakingPtr`, so the script context `Data` differs and the script result can flip;
  (b) a Babbage transaction with an out-of-range pointer address in an output used to be
  undecodable and is now accepted with the pointer rewritten to `(0,0,0)`, which changes both
  validity and the UTxO.
- **Mainnet exposure**: **UNKNOWN**. The lenient path exists precisely because mainnet has bogus
  pointer addresses (ADR-04), but whether any of them is out of `Word32`/`Word16` range, and
  whether any was ever an input to a Plutus script, is not answerable from db-sync's decoded
  columns. Settling method: scan the pre-Conway UTxO for pointer addresses whose decoded slot ≥ 2^32
  or index ≥ 2^16, then intersect with transactions carrying redeemers.
- **Test vector**: Alonzo tx with a Plutus script spending an output at a pointer address whose
  slot varint encodes `2^33`. Historical `txInfoInputs[i].txInInfoResolved.txOutAddress` has
  `StakingPtr 8589934592 txIx certIx`; current source has `StakingPtr 0 0 0`.
- **Existing golden data**: `libs/cardano-ledger-core/test/Test/Cardano/Ledger/AddressSpec.hs`
  and `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Address.hs`
  (edited by `eae67bed75`), for the address side only.

### HIS-29: The redeemer-pointer index narrowed from `Word64` to `Word32`, turning a predicate failure into a decoder failure
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Alonzo PV5 onward.
- **Behaviour**: `RdmrPtr` used to be `RdmrPtr !Tag !Word64`; the redeemer map key is now
  `AsIx Word32` inside `AlonzoPlutusPurpose`. A redeemer key with an index ≥ 2^32 used to decode
  and then produce `ExtraRedeemers` in UTXOW; it now aborts the CBOR decoding of `Redeemers`.
- **Naive-implementation trap**: none for on-chain data — both paths reject the transaction, so no
  historical block distinguishes them. Relevant when replaying a *rejected* transaction, or fuzzing.
- **Evidence**: `57ecbdf4ef` (2023-12-09, Alexey Kuleshevich, "Introduce PlutusPurpose: …").
  Before: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:141-145` at that commit's parent.
  After: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:345-348`, with `AsIx` deriving
  `DecCBOR` newtype-wise at `:283-285`. Not gated. The index→item resolution functions
  (`alonzoRedeemerPointer`/`alonzoRedeemerPointerInverse`,
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxBody.hs:515-581`) are semantically unchanged from
  the old `rdptr`/`rdptrInv`.
- **Consequence if wrong**: failure mode changes from `ExtraRedeemers` to a decoder error.
- **Mainnet exposure**: **NONE** for replay, by construction.
- **Test vector**: Alonzo witness set with `redeemers = {[0, 4294967296]: (d, ex)}`.
  Historical: decodes, `ExtraRedeemers [RdmrPtr Spend 4294967296]`. Current: decoder error.
- **Existing golden data**: NONE.

### HIS-30: The language set that feeds `ScriptIntegrityHash` was narrowed from *provided* scripts to *needed* scripts
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Alonzo PV5/PV6 (both commits landed before the Babbage fork, so PV7+ never ran
  the wide form).
- **Behaviour**: `languages tx utxo` used to fold over **all** scripts in the witness set
  (`txscripts @era utxo tx`); it now folds over `plutusScriptsUsed`, the intersection of needed and
  provided. That set is what `getLanguageView` is applied to when computing the expected
  `ScriptIntegrityHash`, so attaching an unneeded Plutus script witness of a second language used
  to change the hash a transaction had to carry.
- **Naive-implementation trap**: this is **masked** in Alonzo, because
  `Shelley.validateMissingScripts` rejects extraneous script witnesses there (see HIS-11), so no
  valid Alonzo transaction can exercise the difference. Recorded because the masking depends on a
  rule in a different module, and because the mask itself was rewritten (HIS-11).
- **Evidence**: `ce6ea30bd3` (2022-06-20, Jared Corduan, "integrity hash not needed for all ref
  scripts") and `07fe80b214` (2022-06-07, Jared Corduan), which also changed the missing-cost-model
  selection from list-first to `Set.lookupMin`. Before:
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxInfo.hs:787-789` at `ce6ea30bd3^`. Current:
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:157-158`, consumed at
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:382`. Not gated.
- **Consequence if wrong**: a different expected `ScriptIntegrityHash`, hence
  `PPViewHashesDontMatch`, for an Alonzo transaction carrying an unneeded Plutus witness — if such
  a transaction could exist, which HIS-11's rule says it cannot.
- **Mainnet exposure**: **NONE**, contingent on the extraneous-script rule. Worth confirming with a
  real Alonzo replay if you want certainty.
- **Test vector**: not constructible while `validateMissingScripts` stands.
- **Existing golden data**: NONE.

### HIS-31: `collectTwoPhaseScriptInputs` dropped `NoWitness` and reversed the certificate ordering
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Alonzo PV5 onward.
- **Behaviour**: two ungated changes to script collection.
  1. A needed-but-unprovided script used to yield `Left (NoWitness hash)`; the current
     list-comprehension `Just s <- [lookupPlutusScriptRunnable sh]` silently skips it, and the
     `CollectError.NoWitness` constructor is dead code. Masked by
     `MissingScriptWitnessesUTXOW` in UTXOW, which rejects the transaction first.
  2. The certificate segment of `scriptsNeeded` changed from `foldl' addOnlyCwitness []`
     (a prepend, hence **reverse** of the certificate sequence) to `reverse certPurposes`
     (forward order). This changes which script is named first in `FailedUnexpectedly` and the
     order of `MissingRedeemers`; validity is unaffected because every script must pass and
     ExUnits are per-redeemer.
- **Naive-implementation trap**: the ordering. Note that the same commit *deliberately preserved*
  the "a duplicate certificate reuses the index of its first occurrence" quirk via
  `addUniqueTxCertPurpose` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:326-361`),
  reproducing the old `StrictSeq.findIndexL (==)` behaviour — get that right, and get the list
  order right too.
- **Evidence**: `731b80c0b4` (2022-04-05, Jared Corduan, "clean up the collectTwoPhaseScriptInputs
  function"), before at `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PlutusScriptApi.hs:184-196`,
  dead constructor now at `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Context.hs:406`;
  `1223871cf0` (2024-01-17, Alexey Kuleshevich, "Implement new indexed way of dealing with
  PlutusPurpose"), current code at `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:326-361`.
  Neither is gated.
- **Consequence if wrong**: different `CollectErrors` content and ordering; no state divergence.
- **Mainnet exposure**: **NONE** for replay.
- **Test vector**: Alonzo tx with certificates `[c0, c1, c2]` all script-witnessed and no
  redeemers. Historical `MissingRedeemers` order: `c2, c1, c0`. Current: `c0, c1, c2`.
- **Existing golden data**: NONE.

---

## G. Deposits, refunds and protocol-parameter adoption

### HIS-32: Deregistration refunds changed from `count × the current keyDeposit` to `the deposit actually recorded at registration` — safe only because mainnet never changed `keyDeposit`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Shelley PV2 through Babbage PV7 (the change shipped mid-Babbage).
- **Behaviour**: the historical `keyRefunds` was
  ```haskell
  keyRefunds pp tx = length deregistrations <×> getField @"_keyDeposit" pp
    where deregistrations = filter isDeRegKey (toList $ tx ^. certsTxBodyL)
  ```
  — the number of deregistration certificates multiplied by the **current** `keyDeposit`
  parameter, with no check that the credential was ever registered. Current source looks the
  deposit up per credential (`lookupAccountDeposit`), refunding the amount recorded **at
  registration time** and **zero** for an unregistered credential. The same rework applies to pool
  deposits at POOLREAP.
- **Naive-implementation trap**: neither form is wrong-looking; they differ only when the deposit
  parameter changed between a credential's registration and its deregistration. On mainnet
  `keyDeposit` has been 2 ada and `poolDeposit` 500 ada since Shelley genesis, so the two agree
  numerically for all valid history — **but that is a property of the parameter history, not of
  the code**, and it is the only thing standing between the two implementations. If you implement
  the per-credential form (correct today) you must also be sure your `keyDeposit` history matches;
  if you implement the historical count-times-current form you get the same answer only under the
  same assumption.
- **Evidence**: `546b83dd5f` (2022-12-12, Tim Sheard, "Redo how we manage deposits (#3127)") —
  the same commit that removed the `TooManyCollateralInputs` call site (see UTX-17 in
  `06-utxo-witness-rules.md`). Before: `eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:199-208`
  at `546b83dd5f^`. After: `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:636-660`, reached
  through `eras/shelley/impl/src/Cardano/Ledger/Shelley/State/CertState.hs:93-94` and
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:110-118`. No protocol-version gate.
- **Consequence if wrong**: `consumed` differs, so `ValueNotConservedUTxO` fires or fails to fire;
  `utxosDeposited` drifts; the deposit pot and hence the treasury/reserves accounting drift at the
  next epoch boundary. Silent and cumulative.
- **Mainnet exposure**: **NONE**, contingent on one fact. Settling query (db-sync):
  `SELECT DISTINCT key_deposit, pool_deposit FROM epoch_param ORDER BY 1,2;`
  — if that returns exactly one row (2000000, 500000000), the two forms coincide for all history.
  Also worth checking that no `DeRegKey` for an unregistered credential appears in an accepted
  transaction, which DELEG should have prevented:
  `SELECT count(*) FROM stake_deregistration d WHERE NOT EXISTS
   (SELECT 1 FROM stake_registration r WHERE r.addr_id = d.addr_id AND r.tx_id < d.tx_id);`
- **Test vector**: register credential `c` while `keyDeposit = 2000000`; enact a PPU setting
  `keyDeposit = 4000000`; deregister `c`. Historical refund: `Coin 4000000` (the current
  parameter). Current source: `Coin 2000000` (the recorded deposit).
- **Existing golden data**: NONE.

### HIS-33: A key registered and then deregistered twice in one transaction used to refund **twice**
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Shelley PV2 through Babbage PV8 (the change shipped 2023-03-17).
- **Behaviour**: the refund accumulator used to be seeded with the real `RewardDeposits` UMap;
  `RegKey k` did `UM.insert` (a replace) and `DeRegKey k` paid the refund but did **not** remove
  `k` from the accumulator. So `RegKey k; DeRegKey k; DeRegKey k` for a never-registered `k`
  produced `2 × keyDeposit` in `consumed`. Current source tracks a `Set` and does
  `Set.delete cred regCreds` after paying.
- **Naive-implementation trap**: none for valid blocks — the second `DeRegKey` fails DELEG with
  `StakeKeyNotRegisteredDELEG` under both versions, so no accepted transaction distinguishes them.
  It changes the `consumed` value reported inside the failure. Every other ordering
  (`DeRegKey;RegKey;DeRegKey`, `RegKey;DeRegKey`, repeated deregistration of a previously
  registered key) is arithmetically identical.
- **Evidence**: `1599ee55b7` (2023-03-17, Alexey Kuleshevich, "Change the way `produced` and
  `consumed` work:"). Before: `eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/RefundsAndDeposits.hs`
  at `1599ee55b7^` (`UM.insert'` is `insertWith' (\_old new -> new)`). After:
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:640-660`. Not gated.
  `totalCertsDeposits` in the same commit (list-fold with a `Map` accumulator → `Set.size` of new
  pool ids) is behaviour-preserving.
- **Consequence if wrong**: a different `ValueNotConservedUTxO` payload; no state divergence.
- **Mainnet exposure**: **NONE** for replay, by construction.
- **Test vector**: Mary tx with certificates `[RegKey c, DeRegKey c, DeRegKey c]`.
  Historical `consumed` includes `2 × keyDeposit`; current includes `1 × keyDeposit`.
  Both transactions are rejected.
- **Existing golden data**: NONE.

### HIS-34: Shelley-era protocol-parameter adoption moved from "compute at the epoch boundary" to "compute eagerly, then solidify" — equivalent, but it introduces a liveness precondition the old rule did not have
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: Shelley PV2 through Babbage PV8 (the eras that have PPUP/UPEC/NEWPP).
- **Behaviour**: UPEC used to call `votedValue sgsCurProposals pp quorum` **at the epoch boundary**.
  Now `votedFuturePParams` runs inside PPUP on every accepted proposal and inside `updatePpup` at
  the boundary, storing a `PotentialPParamsUpdate`; TICK's `solidifyNextEpochPParams` promotes it
  to `DefinitePParamsUpdate` once `slot >= pointOfNoReturn`, and UPEC then only reads
  `nextEpochPParams`. `knownFuturePParams` returns `Just` **only** for `DefinitePParamsUpdate`.
- **Naive-implementation trap**: implementing the new state machine and omitting the solidify step.
  PPUP already refuses current-epoch proposals at `slot >= firstSlotNextEpoch - 2*stabilityWindow`,
  which is the **same** slot as `pointOfNoReturn`, so the potential value is always fixed before
  the solidify window opens and the results match — **provided at least one TICK occurs in
  `[pointOfNoReturn, firstSlotNextEpoch)`**. That is a ~3-day span on mainnet and has always
  contained blocks, but it is a precondition the epoch-boundary formulation did not have. If that
  window ever contained no block, current source silently drops a protocol-parameter update the
  historical code would have applied.
- **Evidence**: `c49e43f6bd` (2024-04-09, "Implement future PParams for Shelley") and
  `c6942ff6be` (2024-05-02, "Improve safety of `PParams` prediction with the use of new specialized
  type `FuturePParams`"). Before: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Upec.hs` at
  `c49e43f6bd^`. After: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Tick.hs:180-192` and
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:231-239`. Not gated.
  Related and verified equivalent: `6b0437e4b0` (2024-04-09, "Fix a problem where HFC is out of
  sync with ledger") moved the `maxTxSize + maxBHSize < maxBBSize` adoption guard from NEWPP into
  `votedFuturePParams`; when the guard fails, `fromMaybe pp Nothing = pp`, exactly the old branch.
  What genuinely changed is the value published in `sgsGovState`'s new `sgsFuturePParams` field,
  which did not exist before 2024 and so has no historical counterpart.
  Also verified unchanged by the same pass: the quorum comparison is `>= quorumN` before and
  after — **a proposal exactly at quorum is applied** — and the deadline is
  `firstSlotNextEpoch *- Duration (2 * stabilityWindow)` with strict `slot < tooLate`.
- **Consequence if wrong**: a dropped or duplicated protocol-parameter update at an epoch
  boundary, which changes every parameter-dependent computation from that epoch on.
- **Mainnet exposure**: **NONE** — every mainnet epoch has blocks in the final two stability
  windows. Settling query: `SELECT epoch_no, count(*) FROM block WHERE slot_no >=
  (SELECT max(slot_no) FROM block WHERE epoch_no = e.epoch_no) - 259200 GROUP BY 1;` per epoch —
  or simply confirm no mainnet epoch has a 3-day gap in `block.slot_no`.
- **Test vector**: not constructible from mainnet data.
- **Existing golden data**: NONE.

### HIS-35: `BHBody.bsize` and three size parameters were narrowed from `Natural` to fixed-width words
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the historical-replay pass
- **Applies to**: all eras. Companion to HIS-21.
- **Behaviour**: `maxTxSize :: Natural → Word32`, `maxBBSize :: Natural → Word32`,
  `maxBHSize :: Natural → Word16`, and the block header's `bsize :: Natural → Word32`.
  A block header claiming `bsize >= 2^32` used to decode and then produce `BlockSizeTooLargeCHAIN`;
  it now fails to decode. `chainChecks` itself still compares `bhBSize <= ccMaxBBSize` with no
  truncation, so the check is otherwise unchanged.
- **Naive-implementation trap**: none in practice — `maxBBSize` is 90112 on mainnet, so no valid
  header can approach `2^32`. Recorded because it converts a predicate failure into a decoder
  failure and because `maxBHSize` is now `Word16` (bound 65535), which is a much tighter type than
  the CDDL implies.
- **Evidence**: `31e7723e95` and `62c6ea8cdd` (both 2023-12-19, Tim Sheard) and `2e6ca95cd2`
  (2023-12-28). Not gated. `libs/cardano-ledger-core/src/Cardano/Ledger/Chain.hs:71-82` for the
  surviving comparison.
- **Consequence if wrong**: an out-of-range header is refused at the decoder rather than by
  `BlockSizeTooLargeCHAIN`.
- **Mainnet exposure**: **NONE**.
- **Test vector**: header with `bsize = 2^33`. Historical: decodes, `BlockSizeTooLargeCHAIN`.
  Current: decoder error.
- **Existing golden data**: NONE.

---

## Summary

35 divergences, by the era whose blocks they affect. "Exposure" is whether a mainnet block is
known to exercise the difference: **C** = confirmed, **U** = unknown offline, **N** = none
(either the historical rule rejected the transaction so it cannot be on chain, or the difference
is provably unreachable).

| Era (protocol major) | Consensus-critical | Validity | Interop | Cosmetic | Findings |
|---|---|---|---|---|---|
| Byron (0–1) | — | — | — | — | none found; the Byron packages have had no semantic change since 2020 |
| Shelley (2) | 4 | 2 | 5 | — | HIS-03 U, HIS-04 U, HIS-05 U, HIS-09 **C**, HIS-08 U, HIS-21 U, HIS-11 N, HIS-13 N, HIS-15 N, HIS-33 N, HIS-34 N |
| Allegra (3), Mary (4) | 3 | 2 | 5 | — | same set as Shelley minus HIS-05 and HIS-09, plus HIS-32 N |
| Alonzo (5) | 5 | 2 | 3 | — | HIS-01 U, HIS-02 **C**, HIS-16 U, HIS-17 U, HIS-28 U, HIS-27 U, HIS-30 N, HIS-12 N, HIS-29 N, HIS-31 N |
| Alonzo (6) | 4 | 2 | 3 | — | as Alonzo 5 without HIS-01 |
| Babbage (7–8) | 4 | 3 | 4 | — | HIS-03 U, HIS-04 U, HIS-16 U, HIS-28 U, HIS-07 N, HIS-08 U, HIS-27 U, HIS-12 N, HIS-29 N, HIS-31 N, HIS-32 N |
| Conway (9) | 3 | 3 | 2 | — | HIS-10 U, HIS-20 U, HIS-26 U, HIS-18 N, HIS-19 U, HIS-27 U, HIS-29 N, HIS-31 N |
| Conway (10–11) | 2 | 2 | 2 | — | HIS-10 U, HIS-26 U (PV10 only), HIS-19 U, HIS-27 U |
| Cross-era (chain selection, HFC, epoch boundary) | 2 | — | 4 | 1 | HIS-06 U, HIS-22 U, HIS-14 N, HIS-23 N, HIS-24 N, HIS-35 N, HIS-25 N |

By severity: **15 consensus-critical, 7 validity, 12 interop, 1 cosmetic.**
By exposure: **2 confirmed** (HIS-02, HIS-09), **15 unknown**, **18 none**.

### How much of the chain can a from-scratch node replay from current source alone?

Not all of it, and the parts it cannot replay are not evenly spread. The honest picture is this.

**Byron is fine.** Three years of chain, and the Byron packages have had no semantic change since
before the Shelley hard fork — only module moves, `cardano-prelude` removal and GHC compatibility.
Nothing in this pass touched a Byron rule.

**Shelley through Mary is mostly fine but has three sharp edges,** and two of them are in the CBOR
decoder rather than in a rule, which is the worst place for them: a rule-level over-rejection
costs you a wrong answer, a decoder-level over-rejection costs you the sync. `Coin` lost its
`decodeInteger` leniency (HIS-03), IPv4/IPv6 relay addresses lost their trailing-byte tolerance
(HIS-04), and Shelley-era metadata never had the 64-byte limit the CDDL claimed for six years
(HIS-05). All three are "unknown offline" for the same reason: db-sync stores decoded values, so
answering them needs a byte-level pass over an ImmutableDB. None of them can be found by reading
the current source, because in each case the current source is the *stricter* side and looks
perfectly reasonable. The one that is confirmed to bite is HIS-09: at protocol version 2 a
credential earning both a leader and a member reward keeps the **leader** reward, and the only
comment left in the tree explaining the ordering describes the opposite. Pool owners delegating
to their own pools are the normal case, so this fires in the first PV2 reward payout, around
epoch 211.

**Alonzo is where current source stops describing the chain.** Protocol version 5 handed every
Plutus script a *constant* timestamp — `resolution` applied to a `Pico`, which is the class
constant 10^12 regardless of its argument — and the switch that recorded this was deleted in
November 2022 with the note that removing it "creates the same ledger state" (HIS-01). That claim
is not reproducible from the repository. Separately, mainnet Alonzo demonstrably contains
transactions whose validity upper bound lies past the forecast horizon (HIS-02); they only
validated because the hard-fork combinator of the day treated the last known era as eternal, and
they only *still* validate because the ledger wraps its `EpochInfo` in
`unsafeLinearExtendEpochInfo`. An implementation that builds a correct, bounded era summary and
translates slots through it — the obvious and otherwise-correct design — stops syncing at the
first such block. Both of these are invisible from the current tree.

**Babbage and Conway are shorter but not clean.** The pointer-address decoder tier for PV7/PV8 was
changed in 2025 from hard-failing to normalising (HIS-28); the `Language` enum gained `PlutusV4`
in 2025 and thereby retroactively re-interpreted cost-model key 3 in every PV9/PV10 block
(HIS-26); Conway DRep un-registration did not clear its delegators' forward delegations for the
first weeks of mainnet Conway (HIS-20); and DRep un-registration refunds are now taken from the
certificate rather than the ledger state, which is unchecked for phase-2-invalid transactions
(HIS-10).

**The systemic problem is that gates keep moving.** `Cardano/Ledger/Shelley/HardForks.hs` no
longer exists; several genuine protocol-version conditions are now era-dispatched instance methods
that a `pvMajor` grep will never find (HIS-16, HIS-17); the metadata gate migrated from a
`ProtVer`-with-minor comparison in a rule to a decoder-version comparison in a decoder (HIS-05);
and the pointer gate moved from version 7 to version 9 (HIS-28). Any inventory of "the conditional
rules" built by reading the current tree is therefore incomplete by construction. The only
reliable inventory is `git log`, which is what this file is.

**What this means practically.** A from-scratch node built from current source alone will sync
Byron, will very probably sync Shelley through Mary but will produce wrong reward amounts from
epoch 211 onward, and will stop somewhere in Alonzo. Fifteen of the thirty-five findings cannot be
settled without either a db-sync instance or a byte-level pass over mainnet, and for eight of them
db-sync is not enough because it stores decoded values rather than the original CBOR. The cheapest
way to close most of that gap is not more archaeology: it is a differential replay — run the
Java implementation and a Haskell node over the same epoch ranges and diff the ledger state at
each epoch boundary. This file tells you where to look first when the diff is non-empty.
