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
- `/Users/angerman/Projects/iohk/cardano-node` at `a38eac60b` — added by the review of
  2026-09-07, which found that four questions this file had called unanswerable offline are
  settled from a mainnet db-sync dump checked in there:
  `bench/cardano-profile/data/db-sync/epoch_param.json` (338 rows, epochs 208–545, produced by
  `SELECT * FROM epoch_param ORDER BY epoch_no`; the generating SQL is checked in beside it as
  `db-sync.sql`) and `bench/cardano-profile/data/db-sync/cost_model.json` (8 rows, the full
  mainnet `cost_model` table). Three bounds travel with every conclusion drawn from them:
  they are a **checked-in fixture, not the chain**, whose fidelity cannot be verified from
  these repositories; they stop at **epoch 545** (~2025-03), so they say nothing about PV11 or
  later epochs; and they hold **enacted** parameters only, so they cannot settle any question
  about a proposal that was recorded on chain and never reached quorum — which is what
  HIS-21, HIS-26 and HIS-27 turn on.

Method: `git log -S` on removed predicates, deleted `HardForks.*`/`SoftForks.*` switches
and vanished `pvMajor`/`natVersion @N`/`ifDecoderVersionAtLeast` comparisons;
`git log --diff-filter=D` for deleted modules; and a read of every commit whose subject
says *fix, bug, correct, refactor, cleanup, simplify, unify, remove, dead code, rewrite*
while touching a rule, a predicate, an encoder/decoder or an arithmetic function. Every
hash below was checked with `git merge-base --is-ancestor <c> HEAD`; only commits that
are ancestors of `master` are reported. The review of 2026-09-07 re-checked all 49 hashes
for existence and ancestry: every one exists, and every one is an ancestor of `HEAD`
**except** `79c45797f4`, a pre-rebase duplicate of `e9a8eab79e` (same author, date and
subject) that HIS-28 cited and that has now been removed. The review also found the
two-repository search boundary to be this file's main source of false negatives — see
HIS-39.

## Mainnet era ⇄ protocol-major map used throughout

| Protocol major | Era | Mainnet start |
|---|---|---|
| 0–1 | Byron | 2017-09-23 (genesis) |
| 2 | Shelley | epoch 208, 2020-07-29 |
| 3 | Allegra | epoch 236, 2020-12-16 |
| 4 | Mary | epoch 251, 2021-03-01 |
| 5 | Alonzo | epoch 290, 2021-09-12 |
| 6 | Alonzo (intra-era) | epoch 298, 2021-10 |
| 7 | Babbage | epoch 365, 2022-09-22 |
| 8 | Babbage ("Valentine") | epoch 394, 2023-02-14 |
| 9 | Conway | epoch 507, 2024-09-01 |
| 10 | Conway | 2025-01-29 |
| 11 | Conway | later |
| 12 | Dijkstra | not on mainnet |

Source for the mainnet column, added by the review of 2026-09-07 (the first pass asserted it
with no citation — see HIS-39): the distinct `(protocol_major, protocol_minor)` runs in
`bench/cardano-profile/data/db-sync/epoch_param.json` of `cardano-node`, which give
PV2 = epochs 208–235, PV3 = 236–250, PV4 = 251–289, **PV5 = 290–297**, PV6 = 298–364,
PV7 = 365–393, PV8 = 394–506, PV9 = 507–536, PV10 = 537–545. The PV5→PV6 boundary that the
first pass could not fix is therefore epoch 298 exactly. Every one of the 338 rows has
`protocol_minor = 0`: mainnet has never run a non-zero minor version in epochs 208–545.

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

**Two entries in this section are not divergences.** The review of 2026-09-07 found that the
gates HIS-05 and HIS-09 report as deleted are still in the tree — moved into a decoder
(`libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:155-157`) and still live in
`filterRewards` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:176-181`)
respectively — so current source reproduces mainnet exactly for both. Both are demoted to
reimplementation traps and their severity corrected; they stay here, in place, so their ids
are not renumbered. HIS-05 also belongs with `15-cddl-vs-code.md`, which owns the CDDL half
of it.

### HIS-01: Alonzo PV5 handed every Plutus script the **constant** POSIXTime 1 000 000 000 000 — the switch that encoded this was deleted
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — the removed switch reads verbatim as quoted,
  both commits are ancestors of `HEAD`, and no replacement gate exists. Two citation
  corrections applied (the historical module path, and the PV5 window now pinned exactly).
- **Deviation**: REPORT-UPSTREAM — `translateTimeForPlutusScripts` was deleted with no replacement gate, so current source cannot reproduce a PV5 script context; Bean implements the constant-time branch for PV5 and the gate belongs upstream.
- **Applies to**: Alonzo era, **protocol major 5 only** — mainnet epochs 290–297 inclusive
  (2021-09-12 until the intra-era fork to PV6 at epoch 298; boundary now confirmed from
  `bench/cardano-profile/data/db-sync/epoch_param.json`). Any transaction in that window carrying a Plutus redeemer **and** at least one validity-interval bound.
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
    and `shelley/chain-and-ledger/executable-spec/src/Shelley/Spec/Ledger/HardForks.hs` (the
    module was `Shelley.Spec.Ledger.HardForks` at that commit, not the later
    `Cardano.Ledger.Shelley.HardForks`):
    `translateTimeForPlutusScripts pp = pvMajor (...) > natVersion @5`.
    The pre-existing (i.e. shipped-at-the-Alonzo-fork) body was
    `P.POSIXTime . resolution . nominalDiffTimeToSeconds . utcTimeToPOSIXSeconds`.
    The conclusion is robust to whether `53d2d44f76` shipped in the node released for the
    Alonzo fork: the `else` branch it introduced *is* the pre-existing behaviour, so PV5
    evaluates `resolution` either way.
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
  every such transaction must be replayed with the constant. The epoch range no longer needs
  confirming: PV5 ran epochs 290–297 inclusive, verified against
  `bench/cardano-profile/data/db-sync/epoch_param.json`.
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
- **Verified**: CORRECTED by review 2026-09-07 — the mechanism and the commit body hold, but
  two claims did not. The extension is **not** applied to the Plutus script context in Babbage
  or Conway: since 2026-05-22 (`275df11290`, `e78cb80643`) only Alonzo extends it there, while
  the `OutsideForecast` check still extends it in every era from Alonzo on — see HIS-36. And
  the exposure is confirmed by **developer testimony** in the body of `04e535fa1e`, not by any
  named block: no block, transaction or epoch is identified in either repository.
- **Deviation**: MUST-INHERIT — replaying Alonzo requires the same linear extension the reference applies, and the review found the script-context extension now narrowed to Alonzo while `OutsideForecast`'s stayed universal (review-17 C-1) — a split worth reporting upstream but not one Bean may resolve on its own.
- **Applies to**: Alonzo PV5/PV6 for the on-chain data that forced it. The `OutsideForecast` half
  of the mechanism is unconditional and applies to every Alonzo-and-later block a replaying node
  processes; the Plutus-script-context half applies to Alonzo only, and has done since
  2026-05-22 (HIS-36).
- **Behaviour**: current source wraps the `EpochInfo` from `Globals` in
  `unsafeLinearExtendEpochInfo currentSlot` before the `OutsideForecast` check in **every** era
  from Alonzo on (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:395`, called from
  Alonzo, Babbage — hence Conway — and Dijkstra), but before the construction of the **Plutus
  script context only in Alonzo**
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Ledgers.hs:129` and
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:88`). Babbage's `ledgersTransition`, which
  Conway reuses, passes the un-extended `ei`
  (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Ledgers.hs:133`). Until 2026-05-22 the
  script-context extension *was* universal, inside the shared Alonzo UTXOS helper
  `scriptsTransition` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:207` at
  `973493bade^`); `275df11290` and `e78cb80643` narrowed it to Alonzo. See HIS-36.
  `unsafeLinearExtendEpochInfo` (cardano-base,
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
  implementation. It rejects historical Alonzo blocks outright. Second trap: the two paths no
  longer agree in the reference itself. Reproducing today's Haskell literally means extending
  the `OutsideForecast` check in all eras but the script context only in Alonzo — which is
  almost certainly a bug, not a rule (HIS-36). For replaying **Alonzo** blocks both must be
  extended.
- **Evidence**:
  - `04e535fa1e` (2022-05-10, "Extend the EpochInfo window in the Alonzo era."). Commit body:
    *"Unfortunately, since some transactions with TTLs outside of the usual window have been
    allowed on-chain, we have to disable this check in the Alonzo era… Note that in
    `collectTwoPhaseScriptInputs`, we perform this extension universally, **since its use is
    guarded by the earlier check**."* That last clause is the design rationale, and it is why
    the two paths must agree: the script-context extension is safe precisely because
    `validateOutsideForecast` already ran with the same extension. It no longer holds for
    Babbage or Conway (HIS-36).
  - Body of `04e535fa1e` on the cause, independently confirming the mechanism: *"when consensus
    doesn't know about any future epochs, it considers its predictable interval to be
    unbounded."*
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
- **Mainnet exposure**: **CONFIRMED** by developer testimony in the body of `04e535fa1e` — a
  first-hand statement by the engineer who shipped the compensation, in the commit that shipped
  it, so evidence rather than argument, and the strongest exposure claim in this file. But **no
  block, transaction or epoch is named**, and nothing in either ledger repository names one; the
  pinning query below is therefore not optional:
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
- **Verified**: CONFIRMED by review 2026-09-07 — `libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:111-113`
  is `decCBOR = fromPlainDecoder fromCBOR` with no predicate of any kind, and reachability from
  the transaction-body fee is confirmed at
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxBody.hs:160`
  (`boxBody 2 = field (\x tx -> tx {stbrFee = x}) From`). Ranked first of the three findings
  that would stop a from-genesis sync earliest.
- **Deviation**: REPORT-UPSTREAM — `Coin` lost its pre-Conway `decodeInteger` leniency at every version with no gate, so Bean must decode Shelley–Babbage `Coin` fields leniently and the missing gate belongs upstream.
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
- **Verified**: CONFIRMED by review 2026-09-07 — the commit and its body are verbatim, the
  decoder now carries no predicate at all, and the consequence chain was traced end to end:
  `instance DecCBOR IPv4` (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:255-257`)
  feeds `decodeNullStrictMaybe decCBOR` in the `StakePoolRelay` decoder
  (`libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:436-443`), which has no
  fallback, so one padded relay address aborts the certificate, the transaction body and the
  block. Two citation corrections applied.
- **Deviation**: REPORT-UPSTREAM — the pre-Conway trailing-byte tolerance in the IP decoders was deleted outright, so Bean must keep it for pre-Conway blocks or stop at the first over-long relay address.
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
  leniency cannot be re-enabled. The CDDL was changed at the same time, for **both** address
  families — `ipv4 = bytes .size (4 .. 1024)` → `ipv4 = bytes .size 4` and
  `ipv6 = bytes .size (16 .. 1024)` → `ipv6 = bytes .size 16` — and the deleted comment, which
  is itself the best documentary evidence that the leniency was believed load-bearing, read in
  full: *"It is not possible to express a bytestring with no upper bound in CDDL, that's why the
  upper bound is set to 1024. In reality there is no such upper bound on the bytestring."*
- **Naive-implementation trap**: requiring exactly 4/16 bytes, as both the current code and the
  current CDDL now say. A single historical pool registration with a padded relay address then
  makes the block undecodable. Second trap in the same function: `getWord32le` — the IPv4 word
  is **little-endian**, and IPv6 is four little-endian `Word32`s, not sixteen big-endian bytes.
- **Evidence**: `613a76a2e6` (2026-04-16, Konstantinos Lambrou-Latreille, "Remove `allowLeftOver`
  flag from `binaryGetDecoder` and simplify IP address decoders"; body: *"No longer allow leftover
  bytes when decoding IPv4/IPv6 addresses regardless of decoder version"*).
  Before: `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1183-1225`
  at `613a76a2e6^`. **Current** (not "after": `613a76a2e6` itself touches no other source file
  and left the code in `Decoder.hs`; the move came later):
  `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:236-253`.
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

### HIS-05: Shelley-era transaction metadata has **no** 64-byte size limit — the CDDL said otherwise for six years, and the gate that enforces this moved from a rule into a decoder
- **Severity**: COSMETIC (REIMPLEMENTATION TRAP — **not** a source-vs-chain divergence: current
  source is correct for Shelley. Downgraded from CONSENSUS-CRITICAL by the review of
  2026-09-07. The *consequence* of getting it wrong is still consensus-critical, because an
  implementation that enforces the CDDL rejects historical Shelley blocks; what is wrong is
  only the claim that the reference lost the gate.)
- **Verified**: CORRECTED by review 2026-09-07 — **the gate is not gone**. It moved from the
  rule into the decoder and is still keyed on version 2:
  `libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:155-157` is
  `decodeMetadatum = do { dv <- getDecoderVersion; let checkSizes = dv > natVersion @2 … }`, and
  a Shelley block is decoded at `eraProtVerLow @ShelleyEra = 2`, so `checkSizes = False` —
  exactly reproducing `SoftForks.validMetadata (2,0) = False`. This is the `eraProtVerLow`
  effect: an `ifDecoderVersionAtLeast`-style predicate on a decoder *is* an era gate with no
  explicit era predicate. The residual minor-version asymmetry is settled NONE.
- **Deviation**: MUST-INHERIT — **not a divergence**: the gate moved from the rule into the decoder version (`checkSizes = dv > natVersion @2`, `Metadata.hs:155-157`), which for Shelley blocks is exactly the old switch (review-17 C-3), so Bean reproduces the code as it stands.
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
  - Residual asymmetry, **settled**: the historical gate was on the full `ProtVer` including the
    minor version; the replacement is on the decoder version, i.e. the era. They agree unless
    mainnet ran `(2, n>0)`. It did not: mainnet `epoch_param` for epochs 208–545 has
    `protocol_minor = 0` in every row
    (`bench/cardano-profile/data/db-sync/epoch_param.json`). The sibling switch
    `SoftForks.restrictPoolMetadataHash pv = pv > ProtVer (natVersion @4) 0`
    (`eras/shelley/impl/src/Cardano/Ledger/Shelley/SoftForks.hs:11-14`, still live, called at
    `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:245`) is still
    minor-version-sensitive, so the dimension remains real for a reimplementer even though no
    mainnet value exercises it. See ADR-30 in `07-address-crypto-encodings.md`.
- **Consequence if wrong**: an over-long metadatum in a Shelley block is rejected — at the
  decoder if the check is in the decoder, or as `InvalidMetadata` if it is in the rule. Either
  way the block is refused and the sync stops. The mirror-image mempool risk (current source
  accepting what a `(2,n>0)` node rejected) does **not** arise: mainnet never ran a non-zero
  minor version.
- **Mainnet exposure**: **UNKNOWN** — for the metadatum question only; the minor-version
  sub-question is settled NONE above. Settling query (db-sync):
  `SELECT count(*) FROM tx_metadata m JOIN tx ON m.tx_id = tx.id JOIN block b ON tx.block_id = b.id
   WHERE b.epoch_no BETWEEN 208 AND 235 AND length(m.bytes) > 70;`
  — then inspect the raw CBOR of any hit for a single `bytes`/`text` chunk over 64 bytes.
- **Test vector**: Shelley tx with auxiliary data `{0: h'<65 bytes>'}` and a matching
  `auxiliaryDataHash`. Historical: accepted. An implementation enforcing the CDDL: rejected.
- **Existing golden data**: `7b968c91dd` added exactly this property to
  `roundTripShelleyCommonSpec` — "accepting oversized values at version 2 (Shelley) and rejecting
  them from version 3 (Allegra) onwards". That test is the closest thing to a golden vector.

### HIS-06: The Praos operational-certificate tiebreaker now requires equal **slots**; for the whole pre-2024 chain it required only an equal **issuer**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the ungated change is real, but three claims
  did not hold. The clause the new rule falls through to is **itself era-gated**
  (`RestrictedVRFTiebreaker 5` from Conway), which bounds the applicability; the "unchanged
  since `a094d0b9a`" span starts at `6ea23ff84` (2020-06-30), because the clause's rank moved
  twice in the first six weeks; and the golden-data claim is refuted outright — see below.
- **Deviation**: REPORT-UPSTREAM — the new equal-slot requirement in the issue-number clause is ungated, so replaying a pre-Conway equal-length fork can select a different tip than the network did; the review found the clause it falls through to *is* era-gated from Conway (`RestrictedVRFTiebreaker 5`), which bounds the exposure to TPraos PV2–PV6 and Praos PV7–PV8.
- **Applies to**: **TPraos PV2–PV6 and Praos PV7–PV8** (Shelley through Babbage), for chain
  selection performed by a node predating `ouroboros-consensus-protocol-0.9.0.0` /
  cardano-node 8.11 (2024-05-13; the version claim is verbatim from
  `ouroboros-consensus-protocol/CHANGELOG.md:89-102`). Not Conway: the Conway hard fork was
  2024-09-01, after the fix shipped, so no Conway block was ever selected under the old rule —
  and from Conway the fall-through clause is gated anyway (see Behaviour).
- **Behaviour**: current source arms the ocert-issue-number comparison only when the two
  candidate tips share **both** issuer and slot; otherwise it falls through to the VRF
  tiebreaker. The original rule (unchanged from `6ea23ff84`, 2020-06-30 — i.e. before the
  mainnet Shelley launch of 2020-07-29 — until 2024-05-03) armed it on issuer alone, so a
  longer-lived ocert beat a competing chain tip from the same pool in a *different* slot
  regardless of VRF. The clause it now falls through to is **era-gated**:
  `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Config.hs:87-93`
  sets `UnrestrictedVRFTiebreaker` when `isBeforeConway` and `RestrictedVRFTiebreaker 5`
  otherwise (`Eras.hs:153-155`:
  `isBeforeConway _ = L.eraProtVerLow @era < L.eraProtVerLow @L.ConwayEra`), wired at
  `Shelley/Ledger/Protocol.hs:43`. So from Conway two same-issuer tips more than 5 slots apart
  get *no* preference at all, where this finding's pre-Conway description has them falling
  through to VRF.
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
  After, same file `:152-156`:
  ```haskell
  -- Only compare the issue numbers when the issuers and slots are identical.
  -- Note that this case implies the VRFs also coincide.
  issueNoArmed v1 v2 =
    ptvSlotNo v1 == ptvSlotNo v2
      && ptvIssuer v1 == ptvIssuer v2
  ```
  The two snippets are from structurally different functions: the `csv*`→`ptv*` rename and the
  `PraosChainSelectView`→`PraosTiebreakerView` split came later (`5cdc43916` / `cda0271d3`,
  2025-07), and that work also removed ``compare `on` csvChainLength`` from `comparePraos`.
  Rank history of the clause: `a094d0b9a` (2020-05-18) introduced it; `ff9b016bc` (same day)
  put VRF above it; `6ea23ff84` (2020-06-30) restored issue-number-above-VRF and inserted the
  `csvSelfIssued` clause (HIS-25). Only the state after `6ea23ff84` is mainnet-relevant.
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
- **Existing golden data**: NONE. `8c956b8c1a` changed
  `ouroboros-consensus-protocol/test/.../Test/Consensus/Protocol/Praos/SelectView.hs` by
  +1/−15, but what it deleted was the `genIssueNo = pure 1` workaround (and its TODO) that had
  *suppressed* issue-number randomisation **because** the old rule was non-transitive; it was
  replaced by `csvIssueNo <- choose (1, 10)`, i.e. the commit **enabled** randomisation.
  `tests_chainOrder`
  (`ouroboros-consensus/src/unstable-consensus-testlib/Test/Ouroboros/Consensus/Protocol.hs:27-33`)
  checks only `prop_lawfulEqAndTotalOrd` and `preferCandidate`/`Ord` consistency — never a
  concrete ordering — so nothing pins either rule. (The first pass reported "16 deleted lines
  including the case that pinned the old rule"; that is false on both counts.)

### HIS-07: `allowOutsideForecastTTL` was removed, so Babbage and Conway now accept validity intervals the deployed nodes of 2022–2024 rejected
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07 — the removed switch is verbatim
  ``mv == natVersion @5 || mv == natVersion @6``, and the "NONE for replay" argument is
  airtight because the change is a pure relaxation. One consequence added: a Babbage or Conway
  transaction *admitted* by this relaxation now fails in the script context (HIS-36).
- **Deviation**: REPORT-UPSTREAM — the PV5/PV6 switch was deleted with no gate, so current source admits candidate transactions the deployed nodes of 2022–2024 rejected; blocks already on the chain are untouched, because the rule only ever rejected candidates.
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
  be in a historical block. Relevant only to mempool conformance. But note the interaction the
  review found: under current source a Babbage or Conway transaction admitted here then has its
  Plutus script context built with the **un-extended** `EpochInfo`, so it is rejected a step
  later with `TimeTranslationPastHorizon`. The reference is internally inconsistent for those
  eras — see HIS-36.
- **Test vector**: Babbage tx at PV `(7,0)`, one redeemer, `invalidHereafter` = current slot +
  200000 (past `3k/f = 129600`). Historical: `OutsideForecast 200000+slot`. Current: accepted.
- **Existing golden data**: NONE.

### HIS-08: For pointer addresses the stored `CompactAddr` is now **re-serialised**, so pre-Conway UTxO entries hold different bytes than the chain delivered
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07 — commit, body and the
  `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:459-476` citation are all exact. One
  disagreement recorded rather than resolved: the commit body says *"pre-Alonzo eras"* while
  this finding scopes the change to decoder versions 2–8. The finding's scoping is the more
  accurate of the two — the normalisation sits outside both `ifDecoderVersionAtLeast` wrappers,
  so it applies at every version and is only *observable* where a garbage pointer can survive
  decoding, i.e. below version 9.
- **Deviation**: REPORT-UPSTREAM — pointer-address normalisation is ungated, so a pre-Conway UTxO entry holds different bytes than the chain delivered, and where Babbage+ min-ada is computed from that size the verdict can differ.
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
- **Severity**: COSMETIC (REIMPLEMENTATION TRAP — **not** a source-vs-chain divergence: current
  source computes PV2 rewards correctly. Downgraded from CONSENSUS-CRITICAL by the review of
  2026-09-07. The risk is that a reimplementer follows the stale comment instead of the code,
  and *that* consequence is consensus-critical and permanent.)
- **Verified**: CORRECTED by review 2026-09-07 — **the gate is not gone**: `filterRewards` is
  still gated at `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:176-181` by
  `hardforkAllegraAggregatedRewards pv = pvMajor pv > natVersion @2`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:231-232`). The code claims all hold and
  the `Ord` flip, the `findMin` switch and the `notZeroMember` filter are verbatim in
  `5d1ed3ec00`; what is wrong is the severity, the section and the exposure verdict, which was
  CONFIRMED on an argument that names the one case the code excludes.
- **Deviation**: MUST-INHERIT — **not a divergence**: the PV2 branch is still gated by `hardforkAllegraAggregatedRewards` (`Shelley/Rewards.hs:176-181`, review-17 C-4), so Bean implements the code's leader-wins behaviour and ignores the comment that says the opposite.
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
  Either pays the member reward at PV2 where mainnet paid the leader reward. Note which
  credentials that is: **not** the ordinary pool operator delegating to their own pool, who
  receives no member reward from it at all (see Mainnet exposure). Second trap: dropping
  zero-valued rewards before aggregating, which loses the override evidence.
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
  After (and today): `libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:80` is
  `instance Ord Reward`, its three clauses `:81-83`, under the stale `findMax` comment at
  `:76-79`; and `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:176-181`
  (`Set.deleteFindMin`, still behind `hardforkAllegraAggregatedRewards`).
- **Consequence if wrong**: wrong reward amounts for every affected credential in every PV2
  epoch, hence a wrong `rewards` map, hence a wrong stake distribution two epochs later, hence a
  different leader schedule. Divergence begins at the first PV2 reward payout (epoch ~211) and is
  permanent.
- **Mainnet exposure**: **UNKNOWN** (downgraded from CONFIRMED by the review of 2026-09-07).
  The obvious case does *not* qualify: a pool owner delegating to their own pool receives no
  member reward from it, because member rewards are filtered by `notPoolOwner` — historically
  ``hk `Set.notMember` _poolOwners pool`` in
  `shelley/chain-and-ledger/executable-spec/src/Shelley/Spec/Ledger/Rewards.hs` at `5d1ed3ec00`,
  and today `notPoolOwner (spssSelfDelegatedOwners (poolPs rewardInfo)) hk` at
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:311`. The leader reward goes to
  `poolRA = getRwdCred (_poolRAcnt pool)` and is merged with `Map.insertWith Set.union`, so the
  standard single-operator setup yields exactly one reward and never exercises the difference.
  A credential holds both a leader and a member reward only if (a) it is a pool's reward account
  **and** delegates to a pool of which it is not an owner, or (b) it is the reward account of
  two block-producing pools — two `LeaderReward`s, resolved by `compare pool1 pool2`. Both are
  plausible over 28 PV2 epochs; neither is established by anything in these repositories.
  Settling queries:
  ```sql
  -- (1) a reward account that is also a non-owner delegator
  SELECT r.addr_id, r.earned_epoch, count(*) FILTER (WHERE r.type='leader') AS ldr,
                                    count(*) FILTER (WHERE r.type='member') AS mbr
  FROM reward r WHERE r.earned_epoch BETWEEN 208 AND 235
  GROUP BY 1,2 HAVING count(*) > 1;
  -- (2) one reward address shared by two pools
  SELECT pu.reward_addr_id, count(DISTINCT pu.hash_id) FROM pool_update pu
  GROUP BY 1 HAVING count(DISTINCT pu.hash_id) > 1;
  ```
  db-sync's `reward` table records what the node *paid*, i.e. post-`filterRewards`, so query (1)
  may show only one row per credential; the pre-aggregation set has to be reconstructed from the
  epoch's `PoolDistr` together with each pool's `poolOwners` and `reward_addr`. The honest
  answer is that this cannot be known offline, and probably not from db-sync's `reward` table
  alone either.
- **Test vector**: PV `(2,0)`, one credential with
  `{Reward LeaderReward poolA (Coin 0), Reward MemberReward poolA (Coin 12345)}`.
  Historical and correct result: the credential receives **`Coin 0`**; `Coin 12345` is discarded
  into the "ignored" map. Implementing `findMax` yields `Coin 12345`.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/TwoPools.hs`
  and `.../Rewards.hs` — both were edited by `5d1ed3ec00` to match the corrected ordering.

### HIS-10: Conway DRep un-registration refunds are now taken from the **certificate** instead of the ledger state — and value conservation runs even for phase-2-invalid transactions
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — the crux survives explicit re-checking:
  conservation *is* evaluated for `IsValid False`, because `babbageUtxoValidation` runs
  `Shelley.validateValueNotConservedUTxO` with no `isPhase2Valid` guard, and the collateral-only
  accounting lives in the *state update*
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:777-798`), not in the validation.
  Three citation corrections applied: the "before" hunk line range, the consumer chain (which
  was wrong twice) and one rule line number.
- **Deviation**: REPORT-UPSTREAM — the DRep refund source moved from the ledger state to the certificate with no gate, and conservation runs for phase-2-invalid transactions, so current source can accept a Conway transaction mainnet rejected.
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
  Before, `eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:855-872` at `1eb20eab31^`:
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
  Consumer chain (corrected — `certsTotalRefundsTxBody` is not on the conservation path):
  `Shelley.validateValueNotConservedUTxO`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:520-526`) → `shelleyConsumed` →
  `getConsumedMaryValue` (`eras/mary/impl/src/Cardano/Ledger/Mary/UTxO.hs:80`) →
  `getTotalRefundsTxBody` (`eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:358-359`) →
  `conwayTotalRefundsTxCerts` (`eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:147`) →
  `conwayDRepRefundsTxCerts`. The Conway call site is
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:393`, not
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:552`, which serves Alonzo only. The
  phase-2 skip is at `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:377` and `:442`.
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
- **Verified**: CONFIRMED by review 2026-09-07 — the equivalence
  `sNeeded == sProvided` ⟺ `¬(⊆) ∨ ¬(⊇)` holds (Alonzo's `shelleyScriptsNeeded` projects to the
  same `Set ScriptHash` type as `Map.keysSet (unScriptsProvided …)`, so the "sets of different
  things" worry does not bite), and the era range is right because Babbage+ never ran the
  one-sided form (`babbageMissingScripts`,
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:208-223`). Line references
  corrected and the test vector sharpened.
- **Deviation**: REPORT-UPSTREAM — `missingScriptsSymmetricDifference` was deleted with no gate; both forms reject, so what current source no longer reproduces is the failure a pre-PV7 node reported.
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
  (2021-10-21) in the earlier form
  `missingScriptsSymmetricDifference pp = pvMajor (getField @"_protocolVersion" pp) > 6`
  (taking `pp`, literal `6`); the `pv`/`natVersion @6` spelling is a later refactor. Before:
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:408-427` at `869117ec0b^` — the
  range must reach `:423-425`, which is the load-bearing `else` branch. Current:
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:389-399`.
- **Consequence if wrong**: a different `ApplyTxError` over node-to-client when re-validating a
  pre-Babbage transaction; no state divergence.
- **Mainnet exposure**: **NONE** for replay, by construction.
- **Test vector**: Mary tx needing script `s1`, witness set supplying `{s1, s2}`.
  Historical: `[MissingScriptWitnessesUTXOW (Set.fromList [])]`.
  Current: `[ExtraneousScriptWitnessesUTXOW (NES.singleton s2)]`. This sharpens the finding: at
  HEAD both constructors carry `NonEmptySet ScriptHash`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:121-122`, `:135-136`), so the
  historical payload `MissingScriptWitnessesUTXOW (Set.fromList [])` is **unrepresentable**
  today — the empty-difference failure cannot even be constructed from current types.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/RulesTests.hs`
  — edited by `869117ec0b`, so `git show 869117ec0b^:…` holds the old expectations.

### HIS-12: The pre-Conway `NoCostModel` short-circuit was removed, so Alonzo/Babbage script-collection now reports one error per script instead of one for the lowest missing language
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the removal is real and both forms are `Left`,
  but the description of what replaced the short-circuit is wrong: `merge` short-circuits too,
  so **at most one** `apply`-derived error is ever emitted, not one per script. The test vector
  as first written did not distinguish old from new. Both replaced below.
- **Deviation**: REPORT-UPSTREAM — the pre-Conway `NoCostModel` short-circuit was removed with no gate; both forms reject, so only the `CollectErrors` payload of a re-validated PV5–PV8 transaction differs.
- **Applies to**: Alonzo PV5/PV6 and Babbage PV7/PV8 (2021-09-12 to 2024-09-01).
- **Behaviour**: `collectPlutusScriptsWithContext` used to compute the set of languages with no
  cost model and, **only below protocol major 9**, return `Left [NoCostModel l]` for the smallest
  such language before merging anything. That short-circuit is gone; the per-script `apply` now
  produces `NoCostModel` for the *first* needed Plutus script (in `scriptsNeeded` order) that has
  a redeemer and a missing cost model, instead of one for the numerically lowest missing
  language. `merge`'s third clause
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:178-185`) is
  `gg (Right _) (Left cs) = Left cs` — `apply` is never run once an error is held — so at most
  **one** `apply`-derived error is ever emitted; only `NoRedeemer` errors accumulate alongside
  it.
- **Naive-implementation trap**: producing the per-script list for a pre-Conway transaction. Both
  forms are `Left`, so the transaction is invalid either way and no historical block is affected;
  the `CollectErrors` payload differs in length and ordering.
- **Evidence**: `e17a17c64e` (2025-01-21, Alexey Kuleshevich, "Remove a CostModel check that is no
  longer necessary"). Before, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:155-180`
  at `e17a17c64e^` (the range must reach `:180`, where `usedLanguages` is bound):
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
- **Test vector**: Alonzo tx at PV5 with a **PlutusV2** script first and a **PlutusV1** script
  second, both with redeemers, `costModels` empty. Historical:
  `CollectErrors [NoCostModel PlutusV1]` — `Set.lookupMin` picks the lowest language. Current:
  `CollectErrors [NoCostModel PlutusV2]` — first in `scriptsNeeded` order. (Two PlutusV1 scripts
  do **not** distinguish the versions: both give `[NoCostModel PlutusV1]`.) A second
  distinguishing shape: a needed script with no redeemer ordered *before* a script with a missing
  cost model — historical `[NoCostModel …]`, current `[NoRedeemer …]`.
- **Existing golden data**: NONE.

### HIS-13: Pre-Conway `StakeKeyNotRegisteredDELEG` no longer comes with a companion `StakeKeyNonZeroAccountBalanceDELEG Nothing`
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — the STS framework does accumulate rather than
  short-circuit (`libs/small-steps/src/Control/State/Transition/Extended.hs:703-708`,
  `Failure errs -> modify (…) >> pure val`), so both failures were emitted historically, and
  `Deleg.hs:279-291` at `8f206fa422^` is exact. The residual hedge about a `UMElem` with an
  `SNothing` reward-deposit is load-bearing and could not be discharged offline — keep it. The
  description of the *current* code was stale and is replaced below.
- **Deviation**: REPORT-UPSTREAM — the companion `StakeKeyNonZeroAccountBalanceDELEG Nothing` was dropped with no gate, changing the failure set a pre-Conway transaction produces and not the state.
- **Applies to**: Shelley PV2 through Babbage PV8.
- **Behaviour**: the pre-Conway DELEG rule used to run two independent predicates for
  `UnRegTxCert`:
  ```haskell
  UM.member hk (rewards ds) ?! StakeKeyNotRegisteredDELEG hk
  let rewardCoin = rdReward <$> UM.lookup hk (rewards ds)
  rewardCoin == Just mempty ?! StakeKeyNonZeroAccountBalanceDELEG (fromCompact <$> rewardCoin)
  ```
  For an unregistered credential `rewardCoin` is `Nothing`, which is `/= Just mempty`, so **both**
  failures were emitted. The current rule
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:309-321`) derives both checks
  from one account lookup; it does **not** short-circuit — `failOnJust` still runs and simply
  yields `Nothing` — so only `StakeKeyNotRegisteredDELEG` is emitted. (It is neither the
  `Map.lookup` nor the `UM.extractStakingCredential` the first pass described; `UMap.hs` no
  longer exists.) `StakeKeyNonZeroAccountBalanceDELEG` now takes `Coin`, not `Maybe Coin`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:130-131`), so the historical
  `… Nothing` payload is unrepresentable: the CBOR shape changed, not only the failure count.
- **Naive-implementation trap**: emitting one failure. STS rules never short-circuit (see UTX-01),
  so a faithful pre-Conway implementation must emit the pair.
- **Evidence**: `8f206fa422` (2024-09-20, Alexey Kuleshevich, "Apply the same unregistration
  optimization to pre-Conway eras"). Before: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:279-291`
  at `8f206fa422^` (exact). The state update is equivalent — the historical
  `UM.extractStakingCredential` removed the `UMElem` and the pointer entries, matching the old
  `u1/u2/u3` triple. One residual: the guard
  changed from "has an `RDPair`" to "the `UMElem` exists at all", which differ for a `UMElem`
  with `SNothing` reward-deposit; no pre-Conway rule appears able to produce one.
- **Consequence if wrong**: failure-set mismatch; no state divergence.
- **Mainnet exposure**: **NONE** for replay, by construction.
- **Test vector**: Mary tx containing `UnRegTxCert cred` for a credential absent from the reward
  map. Historical: `[StakeKeyNotRegisteredDELEG cred, StakeKeyNonZeroAccountBalanceDELEG Nothing]`
  (accumulated newest-first, so reversed in the reported list — see UTX-02).
  Current: `[StakeKeyNotRegisteredDELEG cred]`, and the historical second element cannot be
  built from current types at all (`StakeKeyNonZeroAccountBalanceDELEG :: Coin -> …`).
- **Existing golden data**: NONE.

### HIS-14: Two epoch-boundary ada-conservation invariants became `assert`s or vanished, and `assert` is compiled out under `-O`
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — both removals are real and ungated. The
  evidence chain was incomplete: `224b3c8205` was already a no-op for the node, and the commit
  that actually removed the tripwire is `3c97d156f5` (2025-02-12) — added below, and reported
  separately as HIS-37 because it is broader than `CorruptRewardUpdate`. The exposure claim is
  upgraded from assertion to proof by the same finding.
- **Deviation**: MAY-HARDEN — the two invariants never fired on mainnet, so restoring them as real checks changes no verdict and catches exactly the reward-arithmetic errors current source now applies silently.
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
  - `3c97d156f5` (2025-02-12, Alexey Kuleshevich, "Change `ApplyBlock` validatioon interface")
    switched `applyTick` to `asoValidation = ValidateNone` and deleted `applyTickOpts`'s
    `err msg = error $ "Panic! applyTick failed: " <> show msg`. Under `ValidateNone` the STS
    interpreter returns `val` without evaluating any `Predicate` clause. **This, not
    `224b3c8205`, is where `CorruptRewardUpdate` stopped being a tripwire**; the later
    `?!`→`assert` change was already a no-op for the node. See HIS-37.
  - `224b3c8205` (2025-05-02, Aniket Deshpande, "Remove CorruptRewardUpdate from
    ShelleyNewEpochPredFailure."); before `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/NewEpoch.hs:260-268`
    at that commit's parent (the range must start at `:260`, or it begins mid-signature),
    after `:235`.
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
- **Mainnet exposure**: **NONE**, and now with an argument rather than an assertion. While
  `UnexpectedDepositPot` was live (to 2024-05-02) `applyTick` ran `ValidateAll`, and any TICK
  predicate failure went through `err msg = error "Panic! applyTick failed: …"`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:77-90` and `:161-167` at
  `c6942ff6be^`). A firing would have crashed every node on the network; mainnet did not halt,
  so neither predicate ever fired. The same argument covers `CorruptRewardUpdate` up to
  2025-02-12, when `3c97d156f5` switched `applyTick` to `ValidateNone`. Relevant because the
  deposit pot *was* historically out of step in the eras touched by `546b83dd5f` ("Redo how we
  manage deposits", the same commit as UTX-17).
- **Test vector**: not constructible from valid chain data.
- **Existing golden data**: NONE.

### HIS-15: `DelegateeNotRegisteredDELEG` moved from DELEGS to DELEG and withdrawal draining moved from DELEGS to LEDGER — both change the CBOR shape of pre-Conway `ApplyTxError`
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — both moves and the new tag 16 are confirmed,
  but a second and much larger CBOR renumbering was omitted: `b39fca8334` also moved
  `DelplFailure` from DELEGS **tag 2 to tag 1** (see Behaviour, and HIS-38). The Conway twin of
  this restructuring *was* gated, at PV11, so "Neither is gated" is right for this finding's
  stated pre-Conway scope but incomplete. One line reference is correct only at `d77aaa244b`,
  not at HEAD.
- **Deviation**: REPORT-UPSTREAM — the DELEGS→DELEG and DELEGS→LEDGER moves are ungated on the pre-Conway path, so historical `ApplyTxError` blobs no longer decode; the review notes the Conway twin *was* gated at PV11, which shows the maintainers knew this shape needed one.
- **Applies to**: Shelley PV2 through Babbage PV8.
- **Behaviour**: `ShelleyDelegsPredFailure` lost its **CBOR tag 0** constructor and became a
  newtype holding only `DelplFailure` (tag 1); the check reappeared inside the DELEG rule as
  `Map.member stakePool (psStakePools …) ?! DelegateeNotRegisteredDELEG stakePool` with a new
  **tag 16** on `ShelleyDelegPredFailure`. Separately, the draining of withdrawals moved out of
  the `Empty` base case of `delegsTransition` into the LEDGER rule, and
  `WithdrawalsNotInRewardsDELEGS` was replaced by the pair
  `ShelleyWithdrawalsMissingAccounts` + `ShelleyIncompleteWithdrawals`.
  `ShelleyDelegsPredFailure` also lost `WithdrawalsNotInRewardsDELEGS` (tag 1), and
  `DelplFailure` was renumbered **tag 2 → tag 1** in the same commit. Historical tags
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Delegs.hs:156-186` at `4f62c34c0d`):
  `0 = DelegateeNotRegisteredDELEG`, `1 = WithdrawalsNotInRewardsDELEGS`, `2 = DelplFailure`.
  HEAD has only `1 = DelplFailure`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Delegs.hs:157-176`). So every historical
  pre-Conway `DelegsFailure` wrapping a DELPL failure — i.e. **every POOL and every DELEG
  failure**, not just `DelegateeNotRegisteredDELEG` — was encoded at DELEGS tag 2 and no longer
  decodes; and a modern blob at tag 1 decodes on an old node as
  `WithdrawalsNotInRewardsDELEGS`, a type error rather than a decode error.
  `ShelleyLedgerPredFailure` gained tags 2 and 3
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:235-236`). This renumbering is
  the wider-reaching half of the change and is tracked separately as HIS-38.
- **Naive-implementation trap**: emitting the modern nesting for a pre-Conway failure. The
  *ordering* is preserved — the old rule recursed `gamma :|> txCert`, so the base case (which
  drained withdrawals) ran before any certificate, exactly where the LEDGER rule now drains — so
  the accept/reject decision and the state are unchanged.
- **Evidence**: `d77aaa244b` (2026-01-08, Fabrizio Ferrai, "Move DelegateeNotRegisteredDELEG from
  DELEGS to DELEG in Shelley"), check at
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:291-294` **as of `d77aaa244b`**;
  at HEAD it is `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:329-331`.
  `b39fca8334` (2025-10-16, Aniket Deshpande, "Move withdrawals-draining from DELEGS to LEDGER").
  Neither is gated on the pre-Conway path. The Conway equivalent *was* gated:
  `hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule pv = pvMajor pv > natVersion @10`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:283-284`) gates exactly this restructuring
  for Conway at PV11, with a doc comment naming "withdrawals draining" and
  `ConwayWithdrawalsMissingAccounts`/`ConwayIncompleteWithdrawals`. The pre-Conway path
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:337-343`) has no such gate —
  which shows the maintainers knew this shape needed one.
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
- **Verified**: CONFIRMED by review 2026-09-07 — no missed gate; the era dispatch was checked
  and is equivalent to the deleted `hardforkConwayTranslateUpperBoundForPlutusScripts` switch.
- **Deviation**: MUST-INHERIT — **not an ungated change**: the PV5–PV8 closed upper bound now lives in an era-dispatched pair the review verified equivalent to the deleted switch, so Bean must reproduce the era split exactly.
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
- **Verified**: CONFIRMED by review 2026-09-07 — no missed gate; the era dispatch was checked
  and is equivalent to the deleted `failInPresenceOfByronAddress` switch.
- **Deviation**: MUST-INHERIT — **not an ungated change**: the Byron-address switch became an era instance the review verified equivalent, so Bean drops Byron inputs in Alonzo and raises in Babbage+, era by era.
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
- **Verified**: CONFIRMED by review 2026-09-07 — the commits, the gate-then-ungate sequence and
  the replay testimony all hold; `c2c95f79bf`'s claim is verbatim: *"We then replayed the
  preview, preprod and mainnet public chains with this change which guarentees there were no
  empty treasury withdrawals."* Corrections: the un-gated window was **one week**, not two, and
  one line reference and one predicate spelling were off.
- **Deviation**: REPORT-UPSTREAM — the `ZeroTreasuryWithdrawals` check was un-gated, so current source rejects a PV9 proposal the chain would have accepted; only the removal commit's replay says none exists.
- **Applies to**: Conway PV9 only (2024-09-01 to 2025-01-29). PV10 and PV11 already enforced it.
- **Behaviour**: `F.fold wdrls /= mempty ?! ZeroTreasuryWithdrawals pProcGovAction` now runs
  unconditionally in the GOV rule. It was added un-gated mid-PV9 by `eaae11f900` (2024-09-17),
  *then* wrapped in `unless (HF.bootstrapPhase (pp ^. ppProtocolVersionL))` by
  `9f66649899` (2024-09-24) precisely because PV9 was already live, and the gate was removed again
  in 2026. (`HF.bootstrapPhase` was the 2024 spelling; the definition is the one now called
  `hardforkConwayBootstrapPhase`.)
- **Naive-implementation trap**: rejecting a zero-sum `TreasuryWithdrawals` proposal in a PV9
  block. Note the **one-week** window in September 2024 — 2024-09-17 to 2024-09-24 — where the
  reference itself was un-gated.
- **Evidence**: `c2c95f79bf` (2026-05-05, "Make ZeroTreasuryWithdrawals a permanent check in gov
  state transation rule"). Current: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:549-550`.
  Two caveats on that commit: its phrase *"pre-Conway era"* is garbled — the check exists only in
  Conway, so it must mean the PV9 bootstrap phase — and its replay result is a claim in a commit
  message that cannot be independently verified offline.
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
- **Verified**: CONFIRMED by review 2026-09-07 — all three sub-claims hold. One line reference
  corrected, one settling query added for sub-claim 3, and one reader-trap recorded:
  `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:929` *does* carry an
  `ifDecoderVersionAtLeast (natVersion @12)`, but **both** its branches call `decodeProtVer @era`
  (`:940`, `:957`), so the era ceiling is **not** decoder-version gated. A reader grepping for a
  gate will find that line and mis-read it.
- **Deviation**: REPORT-UPSTREAM — three new ceilings on the proposed protocol version, one of them in a decoder, all ungated, so a historical Conway block carrying an out-of-range `HardForkInitiation` no longer decodes.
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
  maximum"). Current: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:680-694` and `:488-499`;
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
  That settles restrictions 1 and 2 only. Restriction 3 is about block *headers*, so it needs
  `SELECT epoch_no, proto_major, count(*) FROM block GROUP BY 1,2 ORDER BY 1;` compared against
  each epoch's on-chain major; whether any such header exists cannot be known offline.
- **Test vector**: Conway PV10 block containing a `HardForkInitiation (SJust prevPendingId) (ProtVer 12 0)`
  where the pending proposal targets 11. Historical: accepted. Current: `ProposalCantFollow`.
- **Existing golden data**: NONE.

### HIS-20: DRep un-registration did **not** clear its delegators' forward delegation for the first weeks of mainnet Conway
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the ungated change is real, but the stated
  consequence does not follow. A dangling delegation and a cleared one contribute **identically**
  to `dRepDistr`, because `computeDRepDistr`/`addToDRepDistr` drops delegations to credentials
  absent from `vsDReps` — both at HEAD
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:228-241`) and
  historically at `7cb30c27fe` (`:235-242`). The divergence is latent, and the exposure is far
  narrower than claimed. The `66b2b85165` residual was also inverted, and two citations were
  wrong.
- **Deviation**: REPORT-UPSTREAM — the fix that makes DRep un-registration clear its delegators' forward delegation is ungated, so current source computes a different DRep stake distribution for the first weeks of mainnet Conway, and therefore different ratification outcomes.
- **Applies to**: Conway PV9, from 2024-09-01 (epoch 507) until the node release carrying
  `b0e6fe8c96` — roughly epochs 507–509.
- **Behaviour**: `ConwayUnRegDRep` now runs `clearDRepDelegations (drepDelegs dRepState)`, setting
  each delegator's `dRepDelegation` to `Nothing`. At mainnet Conway launch it was simply
  `pure vState {vsDReps = Map.delete cred vsDReps}` — the delegators kept a dangling forward
  delegation to a DRep that no longer existed.
- **Naive-implementation trap**: clearing the delegations, as current source does — but the
  immediate `dRepDistr` is *unchanged*, because `computeDRepDistr` drops delegations to
  credentials absent from `vsDReps`, historically and now:
  ```haskell
        DRepCredential cred
          | Map.member cred regDReps -> updatedDistr
          | otherwise -> distr
  ```
  The divergence is latent in `CertState` and becomes RATIFY-visible only if the same DRep
  credential is **re-registered** before the state is repaired: historically the dangling
  delegators snap back to it, whereas under current source they were cleared. The PV9→PV10
  `HARDFORK` rule `updateDRepDelegations`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/HardFork.hs:82-104`) strips delegations to
  non-existent DReps, which **converges** the two states for every delegator whose DRep was not
  re-registered in the interim.
  A closely related residual: `66b2b85165` (2026-02-11, "Fix preservation of bug for reverse DReps
  delegations") restored the PV9 quirk for **`DRepCredential`** delegatees, and *not* for
  predefined DReps, which were already handled correctly during bootstrap — `Map.adjust` is a
  no-op for a `DRepCredential` absent from `vsDReps`, so the old reverse delegation is retained,
  whereas the PV9 code removed it. That path is reachable at PV9 because
  `DelegateeDRepNotRegisteredDELEG` is skipped during the bootstrap phase
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:228-229`).
- **Evidence**: `b0e6fe8c96` (2024-09-28, "Implement cleanup of delegations upon DRep
  unregistration"), with `bc5f8d8866` (2024-09-28, adding `drepDelegs`) and `b121543ea2`
  (2024-10-03, adding the PV10 HARDFORK recompute). Before:
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:261-267` at `7cb30c27fe`
  (2024-08-31, the last commit before mainnet Conway). After:
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:244-254`. Not gated. The "before"
  body is `pure certState { certVState = vState {vsDReps = Map.delete cred vsDReps} }`.
  Partial gate for the related quirk: `preserveIncorrectDelegation` is a **parameter**, supplied
  as `(pvMajor pv < natVersion @10)` at
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:290` and `:301`; `:350-380` is
  where it is consumed (at `:366`).
- **Consequence if wrong**: not an immediate stake-distribution difference — a latent
  `CertState` difference that becomes a different `RATIFY` outcome only on re-registration of the
  same DRep credential before the PV10 hard fork repairs the state. Where it does bite it is
  permanent.
- **Mainnet exposure**: **UNKNOWN**, and much narrower than the first pass claimed. The settling
  query must be narrowed to: a DRep un-registered in epochs 507–510, with ≥1 delegator, **and
  later re-registered before the PV10 hard fork**:
  `SELECT d.tx_id FROM drep_registration d WHERE d.deposit < 0
     AND EXISTS (SELECT 1 FROM delegation_vote v WHERE v.drep_hash_id = d.drep_hash_id)
     AND d.tx_id IN (SELECT id FROM tx WHERE block_id IN (SELECT id FROM block WHERE epoch_no BETWEEN 507 AND 510))
     AND EXISTS (SELECT 1 FROM drep_registration r2 WHERE r2.drep_hash_id = d.drep_hash_id
                   AND r2.deposit > 0 AND r2.tx_id > d.tx_id);`
- **Test vector**: Conway PV9. Register DRep `d`; delegate credential `c` to `d`; un-register `d`.
  Historical `accounts[c].dRepDelegation`: `Just (DRepCredential d)` (dangling).
  Current source: `Nothing`.
- **Existing golden data**: NONE that pins the pre-`b0e6fe8c96` shape.

---

## E. Narrowed decoders and derived caches

### HIS-21: Numeric protocol parameters were narrowed from `Natural` to fixed-width words, so an out-of-range historical update proposal no longer decodes
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07 — the narrowing is real and ungated, and the
  exposure verdict stands as UNKNOWN. The enacted mainnet values are now known to be far inside
  the new bounds (`optimal_pool_count` ∈ {150, 500}, `max_block_size` ∈ {65536, 73728, 81920,
  90112}, `max_tx_size` = 16384, `max_bh_size` = 1100, epochs 208–545), but that settles nothing
  here: this finding turns on a *proposal* that was never enacted.
- **Deviation**: REPORT-UPSTREAM — the `Natural`→fixed-width narrowing is ungated, so a pre-Conway update proposal outside the new range no longer decodes; Bean decodes what the chain contains.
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
  only shows *enacted* values — and it has now been run against
  `bench/cardano-profile/data/db-sync/epoch_param.json`, which is why the bounds above are
  known. To see rejected/never-quorate proposals you need the raw tx bodies of pre-Conway blocks
  with a key-6 field, which no db-sync table holds.
- **Test vector**: Shelley `ProposedPPUpdates` with `nOpt = 100000`. Historical: decodes, proposal
  recorded, discarded at the epoch boundary for want of quorum. Current: decoder failure.
- **Existing golden data**: NONE.

### HIS-22: POOLREAP now clears delegations through a **derived index** rather than scanning the account map
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the code claims hold, but the printed dates
  invert the narrative. This file prints **author** dates, so `5197446d07` (authored 2025-10-24)
  appears to fix `9b0c43596d` (authored 2025-10-30) six days before the bug existed.
  Topologically the order is correct — `git merge-base --is-ancestor 9b0c43596d 5197446d07`
  succeeds — and both were *committed* 2025-10-30.
- **Deviation**: REPORT-UPSTREAM — POOLREAP's derived index replaced the account scan with no gate, so a delegation can survive pool retirement differently than it historically did, changing the next epoch's stake distribution.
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
- **Evidence**: dates below are **author** dates unless marked; the last two commits were both
  *committed* 2025-10-30, and `9b0c43596d` is an ancestor of `5197446d07`.
  `687d19c21e` (2025-08-12, "Rewrite `Pool` and `PoolReap` rules without set-algebra
  operators") kept the scan; `9b0c43596d` (authored 2025-10-30, "Use `StakePoolState` delegs to
  remove delegations when retiring pools") introduced the index; `5197446d07` (authored
  2025-10-24, committed 2025-10-30 — i.e. *after* `9b0c43596d`, "Set delegators of updated pools
  in `PoolReap` rule") is the bug fix:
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
- **Verified**: CORRECTED by review 2026-09-07 — all five commits exist, are ancestors of `HEAD`
  and show the claimed changes, and the "NONE for chain state" verdict holds **for amounts**.
  The review records that one of the five is "not amount-preserving in the way stated" but its
  Corrections section carries no entry for this finding, so *which* item is unresolved: treat
  items 3, 4 and 5 — the three that make an equivalence claim rather than a step-size claim — as
  the ones a vector author must re-derive. Items 4 and 5 already carry their own qualifications
  here (an unstated invariant, and `numStakeCreds` explicitly not preserved).
- **Deviation**: MAY-HARDEN — no reward amount, stake distribution or block verdict depends on the pulser's step size, so this reaches only ledger-state snapshot bytes that no consensus rule reads.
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
- **Evidence**: the five commits above — `4e43452b6e`, `925ee265b6`, `2814c7a4b7`, `e98c1c7b65`,
  `ddd3094fd2` — all ancestors of `master`, none gated. The three current call sites they land
  on: `eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:114` (the pulse
  size), `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/NewEpoch.hs:169` (the memoised
  `ssStakeMarkPoolDistr` read) and
  `libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:288-297` together with `:184-188`
  (the `fromMaybe mempty` and `spssNumDelegators > 0` compensations for omitted zero-stake
  credentials).
- **Consequence if wrong**: no divergence in rewards, stake distribution or block validity.
  Divergence in any serialised ledger-state snapshot, in db-sync's view of `nesRu`, and in
  anything that compares `NewEpochState` bytes across node versions.
- **Mainnet exposure**: **NONE** for chain state.
- **Test vector**: not applicable — the invariant to test is that the final `RewardUpdate` is
  independent of `pulseSize`.
- **Existing golden data**: NONE.

### HIS-24: The hard-fork combinator no longer treats the last known era as eternal
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the commit is verbatim and the headline holds,
  but one supporting sentence is wrong and `EraUnbounded` survives. *"For a replaying node all
  era transitions are `TransitionKnown` from the ledger state"* is incorrect:
  `mostRecentTransitionInfo`
  (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/State.hs:141-144`)
  yields `TransitionKnown` only when `singleEraTransition'` returns `Just`, and for the last era
  the code knows about `shelleyTriggerHardFork = TriggerHardForkNotDuringThisExecution` gives
  `Nothing`. **The Deviation bullet below repeats that refuted sentence.** The MAY-HARDEN verdict
  itself survives on the corrected reasoning (see Consequence), but its stated justification does
  not; it was set by a separate pass and is left as written rather than silently re-labelled.
- **Deviation**: MAY-HARDEN — reworded 2026-09-07, because the premise this clause used to rest on ("a replaying node knows every era transition from its ledger state") is the exact sentence its own correction refutes: `mostRecentTransitionInfo` yields `TransitionKnown` only when `singleEraTransition'` returns `Just`. The verdict survives on the corrected reasoning: whether the transition is known or not, the branch decides what a *query* can answer, never whether a block or transaction is accepted.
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
  last known HFC era is eternal"), `ouroboros-consensus/.../HardFork/Combinator/State/Infra.hs`,
  `.../HardFork/Combinator/Ledger.hs` and — omitted by the first pass —
  `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Summary.hs`,
  which is where `fixEndBound` was deleted. Not gated. `EraUnbounded` itself still exists and is
  still reachable, via `eraSafeZone = UnsafeIndefiniteSafeZone`
  (`.../HardFork/Combinator/State/Infra.hs:293-295`,
  `.../HardFork/History/Summary.hs:256-272`) and via the `unsafeExtendSafeZone` escape hatch
  (`.../HardFork/History/Qry.hs:562-568`). `CardanoBlock` never uses the former — only the
  `*EraParamsNeverHardForks` single-era variants do — so the headline holds, but it holds for
  that reason and not because the constructor is gone.
- **Consequence if wrong**: `PastHorizonException` where the historical node answered, or the
  reverse. The removed branch was reachable only when the telescope tip sat in the last era the
  code knows about. A modern node replaying pre-Conway history never reaches it, so the change
  bites only at the chain tip: the last era's end is now `applySafeZone` from
  `TransitionUnknown (ledgerTipSlot curState)` — a bound that advances with the tip — instead of
  `EraUnbounded`. It changes how far ahead a node can forecast, not whether a block is valid.
- **Mainnet exposure**: **NONE directly**; see HIS-02 for the consequence that is CONFIRMED.
- **Test vector**: not applicable.
- **Existing golden data**: NONE.

### HIS-25: The `isSelfIssued` chain-selection tiebreaker existed from Shelley to Alonzo and was removed from the chain order unconditionally
- **Severity**: COSMETIC
- **Verified**: CORRECTED by review 2026-09-07 — the exposure verdict is confirmed from the
  deleted code itself (`issuerVKeys = shelleyBlockIssuerVKeys cfg;
  selfIssued = case Map.size issuerVKeys of 0 -> NotSelfIssued` at `6bfeaf6877^`), so the clause
  really did depend on the running node's keys and degenerates to a constant for a syncing node.
  But "deleted" is wrong: the machinery was **moved**, not removed, and one line reference is off
  by three.
- **Deviation**: MAY-HARDEN — the clause read the *running node's own* issuer keys, so it never defined a network-wide order; a node with no issuer keys behaves identically with or without it.
- **Applies to**: TPraos eras, PV2 through PV6.
- **Behaviour**: the TPraos chain order used to be
  ```haskell
  compare = mconcat [ compare `on` csvChainLength
                    , whenSame csvSlotNo (compare `on` csvSelfIssued)
                    , whenSame csvIssuer (compare `on` csvIssueNo)
                    , compare `on` Down . csvLeaderVRF ]
  ```
  The `SelectView` machinery that hashed the node's own block-issuer VKeys to decide
  `SelfIssued`/`NotSelfIssued` was **re-homed**, not deleted: the same commit made it the
  `BlockSupportsMetrics.isSelfIssued` method, which at HEAD is
  `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Node.hs:80-98`, and
  `shelleyBlockIssuerVKeys` is still a `BlockConfig` field
  (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Config.hs:79-83`).
  Only its influence on the chain order was removed.
- **Naive-implementation trap**: none in practice. The tiebreaker depended on *which keys the
  running node held*, so a syncing, non-block-producing node saw `NotSelfIssued` for every header
  and the comparison was a constant. Recorded so the missing clause is not mistaken for an
  omission when reading the historical rule.
- **Evidence**: `6bfeaf6877` (2022-03-23, Alexander Esgen, "Shelley: remove isSelfIssued
  tiebreaker"), removing the clause from
  `ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/TPraos.hs:311`
  and moving the machinery out of `.../Shelley/Ledger/TPraos.hs`. Introduced by `6ea23ff84`
  (2020-06-30). Not gated. HEAD documents the real motivation as *objectivity* for diffusion
  pipelining, citing this commit
  (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Block/SupportsDiffusionPipelining.hs:135-137`).
- **Consequence if wrong**: none for archival replay.
- **Mainnet exposure**: **NONE** for a non-forging node.
- **Test vector**: not applicable.
- **Existing golden data**: NONE.

---

## F. Plutus context, cost models and script collection

### HIS-26: Adding `PlutusV4` to the `Language` enum retroactively re-interprets cost-model key 3 in every Conway PV9/PV10 block
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the retroactive re-interpretation is real and
  the `Language.hs` spans are exact, but two claims are wrong. The abort threshold is not
  `costModelInitParamCount`, which the lenient path never consults; and the
  `ScriptIntegrityHash` consequence is vacuous for Conway. A third note added: the
  `ifDecoderVersionAtLeast` at `Procedures.hs:929` is not a gate on this (same trap as HIS-19).
- **Deviation**: REPORT-UPSTREAM — adding `PlutusV4` to the enum retroactively reinterprets cost-model key 3 in every Conway PV9/PV10 block with no gate, so Bean must treat key 3 as unknown at those versions.
- **Applies to**: Conway PV9 (from 2024-09-01) and PV10 (from 2025-01-29) — every block decoded
  with decoder version ≥ 9, until the release carrying `bdade84949` (2025-06-05).
- **Behaviour**: `decodeCostModels` uses the *lenient* decoder from decoder version 9 onward.
  `mkCostModelsLenient` looks each map key up with `mkLanguageEnum`; a key it does not recognise
  goes into `costModelsUnknown` untouched, while a key it *does* recognise is passed to
  `mkCostModel`, which **fails the whole decoder** if the parameter list is too short. When PV9
  and PV10 were running, `Language` had three constructors, so `mkLanguageEnum 3 = Nothing` and a
  cost-model entry at key 3 was retained as unknown. Today `mkLanguageEnum 3 = Just PlutusV4`, so
  the same entry is either promoted into `costModelsValid` (changing `ppCostModelsL`) or aborts
  deserialisation. The abort threshold is **not** `costModelInitParamCount`, which the lenient
  path never consults: `mkCostModelsLenient` calls `mkCostModel`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:278-291`), which for
  `PlutusV4` runs `PV3.mkEvaluationContext` and fails with Plutus' own `CMTooFewParamsError`. So
  the real threshold is *fewer parameters than the pinned `plutus-ledger-api`
  `PV3.mkEvaluationContext` requires*. (`costModelInitParamCount` is used only by
  `guardNumberOfParameters` for JSON/genesis at `:194-203`, and by `decodeCostModelLegacy` for
  decoder version < 9, PlutusV1/V2 only.)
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
  decoder-version gate that *is* present is at `:311-317`. Not gated on the new language. Note
  that `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:929`'s
  `ifDecoderVersionAtLeast (natVersion @12)` is **not** a gate on this — both branches call
  `decodeProtVer @era`. Same reader-trap as HIS-19.
- **Consequence if wrong**: either the block fails to deserialise (sync stops) or the enacted
  protocol parameters differ from the historical ones. `flattenCostModels` re-serialises unknown
  and valid entries identically, so the ledger-state bytes match; what differs is a
  `costModelsValid`/`costModelsUnknown` split that is invisible on the wire. The
  `ScriptIntegrityHash` consequence claimed by the first pass does **not** follow for Conway:
  `eraMaxLanguage = PlutusV3` (`eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:98`) and
  `toPlutusScript` returns `Nothing` for `SPlutusV4`, so no Conway transaction can carry a
  PlutusV4 script and `getLanguageView` is never asked for it.
- **Mainnet exposure**: **UNKNOWN**, probably NONE — and the enacted-parameter table cannot close
  it. `bench/cardano-profile/data/db-sync/cost_model.json` holds the full mainnet `cost_model`
  table and contains PlutusV1, PlutusV2 and PlutusV3 only, with **no key 3**; but this finding
  turns on a *proposed* `ParameterChange` inside a block that must still decode, and an enacted
  table cannot reach a proposal that never met quorum. Settling query (db-sync):
  `SELECT gap.id, gap.description FROM gov_action_proposal gap WHERE gap.type = 'ParameterChange'
   AND gap.description::text LIKE '%costModels%';` then inspect each for a key `3` entry. Also
  check the Conway genesis and every enacted `epoch_param.cost_model_id`.
- **Test vector**: Conway PV9 `ParameterChange` with `cost_models = {3: [1,2,3]}`.
  Historical: decodes, `costModelsUnknown = {3 ↦ [1,2,3]}`, `costModelsValid` untouched.
  Current source: `fail "CostModel construction failure: …"` — the transaction does not decode.
- **Existing golden data**: NONE.

### HIS-27: Cost-model parameters were narrowed from `Integer` to `Int64`, at every protocol version
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07 — the narrowing is real and ungated. The
  exposure verdict is strengthened but not settled: all 2967 parameters in the full mainnet
  `cost_model` table (`bench/cardano-profile/data/db-sync/cost_model.json`) lie between −900 and
  2.0e10, so no *enacted* value is outside `Int64` — but this finding turns on a *proposal*
  inside a block that must still decode, which an enacted table cannot reach.
- **Deviation**: REPORT-UPSTREAM — the `Integer`→`Int64` narrowing of cost-model parameters is ungated at every version, so a historical proposal outside `Int64` no longer decodes.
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
  own parameter sets, and every enacted parameter is confirmed inside `Int64` (2967 scanned,
  min −900, max 2.0e10, `bench/cardano-profile/data/db-sync/cost_model.json`). That is not
  conclusive: an enacted table says nothing about a proposal that never reached quorum but was
  recorded in a block that must still decode. Settling method: byte-level scan of pre-Conway
  `ProposedPPUpdates` key 18 (`costmdls`) and Conway `ParameterChange` actions for any integer
  outside `Int64`.
- **Test vector**: Alonzo `ProposedPPUpdates` with a `costmdls` entry containing `2^70`.
  Historical: decodes; the value reaches Plutus. Current: decoder error.
- **Existing golden data**: NONE.

### HIS-28: Babbage's pointer-address decoder was changed from hard-failing to normalising, and the `Ptr` a Plutus script sees is now clamped to 32/16/16 bits
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the code claims and the gate move hold, but one
  of the three cited hashes is **not an ancestor of `HEAD`**: `79c45797f4` is a pre-rebase
  duplicate of `e9a8eab79e` (same author, date and subject, different hash) and is not reachable
  from `master`. It has been removed; cite `e9a8eab79e` alone. This is the one place where the
  file's own method claim — that every hash was checked with `git merge-base --is-ancestor` —
  did not hold.
- **Deviation**: REPORT-UPSTREAM — the pointer decoder changed from hard-failing to normalising with no gate, and the clamped `Ptr` a Plutus script now sees can flip its result on a pre-Conway block.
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
  - `e9a8eab79e` (2025-03-03, "Make TxOut decoding more lenient for eras prior to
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
- **Verified**: CONFIRMED by review 2026-09-07 — commit, citations and the "both paths reject"
  argument all hold.
- **Deviation**: REPORT-UPSTREAM — the redeemer-pointer index narrowed with no gate, turning a historical `ExtraRedeemers` predicate failure into a decoder failure at a different layer.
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
- **Verified**: CORRECTED by review 2026-09-07 — the narrowing is real and the exposure verdict
  is contingent exactly as this finding already says. The correction is a qualification the
  review flagged but did not spell out (its Corrections section carries no entry for this
  finding): **the masking argument is Alonzo-only**. Babbage's `babbageMissingScripts`
  (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:208-223`) computes
  `extra = sReceived \ (sNeeded \ sRefs)` over the *witness set*, so a Plutus script supplied
  through a **reference input** is never an extraneous witness and cannot be caught there — which
  is precisely what `ce6ea30bd3` ("integrity hash not needed for all ref scripts") is about.
  Reference scripts do not exist in Alonzo, so the mask is complete there; it would not have been
  complete in Babbage. The exposure verdict survives on timing alone — PV7+ never ran the wide
  form — not on the mask.
- **Deviation**: REPORT-UPSTREAM — the language set feeding `ScriptIntegrityHash` was narrowed from provided to needed scripts with no gate; the change is masked only by the extraneous-script rule, which is a contingency, not a proof.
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
- **Mainnet exposure**: **NONE**, contingent on two things, not one: the extraneous-script rule
  in Alonzo, *and* the fact that both commits landed before the Babbage fork, so PV7+ never ran
  the wide form. The second is what carries the verdict — the first does not extend to Babbage,
  where a reference script is provided but never a witness. Worth confirming with a real Alonzo
  replay if you want certainty.
- **Test vector**: not constructible while `validateMissingScripts` stands.
- **Existing golden data**: NONE.

### HIS-31: `collectTwoPhaseScriptInputs` dropped `NoWitness` and reversed the certificate ordering
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — commits, citations and the "both paths reject"
  argument all hold.
- **Deviation**: REPORT-UPSTREAM — `NoWitness` was dropped and the certificate order reversed with no gate; both paths reject, so what differs is the `CollectErrors` content and order a historical node produced.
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
- **Verified**: UNVERIFIABLE as at 2026-09-07 — the code claim is CONFIRMED and the contingency
  it rests on is now settled, but only to the standard of a checked-in fixture rather than the
  chain. `SELECT DISTINCT key_deposit, pool_deposit FROM epoch_param` over
  `bench/cardano-profile/data/db-sync/epoch_param.json` returns exactly one row —
  `(2000000, 500000000)` — for all 338 epochs, 208–545. What would settle it against the chain
  itself: the same query against a live mainnet db-sync, or a byte-level pass over the enacted
  `PParams` at every epoch boundary, extended past epoch 545 (the fixture stops there, so PV11 is
  untouched by it). The second half of this finding — deregistration of a never-registered
  credential — is not settled by any of that and stays open.
- **Deviation**: REPORT-UPSTREAM — refunds now come from the deposit recorded at registration rather than the current parameter, ungated; the two coincide only because mainnet never changed `keyDeposit` (one distinct row for epochs 208–545, review-17).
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
- **Mainnet exposure**: **NONE**, contingent on one fact, **verified for epochs 208–545**.
  Settling query (db-sync): `SELECT DISTINCT key_deposit, pool_deposit FROM epoch_param ORDER BY 1,2;`
  — run against `bench/cardano-profile/data/db-sync/epoch_param.json` it returns exactly one row,
  `(2000000, 500000000)`, for all 338 epochs. Since protocol parameters change only at epoch
  boundaries, this is conclusive for that range: `length deregistrations × current keyDeposit`
  and the per-credential recorded-deposit lookup coincide numerically for all of it. Bounds:
  a checked-in fixture rather than the chain, and nothing after epoch 545.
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
- **Verified**: CONFIRMED by review 2026-09-07 — the second `DeRegKey` fails DELEG under both
  versions, so no accepted transaction distinguishes them; commit and citations hold.
- **Deviation**: REPORT-UPSTREAM — the double refund was fixed with no gate; DELEG rejects the second deregistration either way, so only the `ValueNotConservedUTxO` payload differs.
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
- **Verified**: CORRECTED by review 2026-09-07 — the commits, the equivalence argument and the
  liveness precondition all hold, but the exposure verdict was stated too strongly. "Every
  mainnet epoch has blocks in the final two stability windows" is a claim about block density
  that neither ledger repository nor the `epoch_param` fixture can answer — it needs
  `block.slot_no`. The reasoning is sound *if* the premise holds; the premise is unverified.
- **Deviation**: REPORT-UPSTREAM — parameter adoption moved to compute-eagerly-then-solidify with no gate, adding a liveness precondition the old rule did not have; the review could not verify the premise that every epoch has blocks in its last two stability windows.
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
- **Mainnet exposure**: **NONE, contingent on a premise not checked here** — that every mainnet
  epoch has blocks in the final two stability windows. That is a block-density claim, and
  nothing in the two ledger repositories or in the `epoch_param` fixture can establish it; it
  needs `block.slot_no`. Settling query: `SELECT epoch_no, count(*) FROM block WHERE slot_no >=
  (SELECT max(slot_no) FROM block WHERE epoch_no = e.epoch_no) - 259200 GROUP BY 1;` per epoch —
  or simply confirm no mainnet epoch has a 3-day gap in `block.slot_no`.
- **Test vector**: not constructible from mainnet data.
- **Existing golden data**: NONE.

### HIS-35: `BHBody.bsize` and three size parameters were narrowed from `Natural` to fixed-width words
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — the narrowing is real and ungated, and the
  exposure verdict is now verified rather than assumed: enacted mainnet `max_block_size` never
  exceeded 90112 and `max_bh_size` was 1100 throughout epochs 208–545
  (`bench/cardano-profile/data/db-sync/epoch_param.json`), both far inside their new types.
- **Deviation**: REPORT-UPSTREAM — `bsize` and three size parameters were narrowed with no gate, so an out-of-range historical header is refused at the decoder instead of by `BlockSizeTooLargeCHAIN`.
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
- **Mainnet exposure**: **NONE**, verified — see Verified.
- **Test vector**: header with `bsize = 2^33`. Historical: decodes, `BlockSizeTooLargeCHAIN`.
  Current: decoder error.
- **Existing golden data**: NONE.

---

## H. Found by the review of 2026-09-07

Ungated changes of exactly the shape this file hunts, which the first pass did not report, plus
one defect in the file's own provenance.

### HIS-36: Babbage and Conway build the Plutus script context with the **un-extended** `EpochInfo` while `OutsideForecast` still uses the extended one — the reference contradicts itself
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (`reviews/review-17-historical.md` GAP-1)
- **Deviation**: REPORT-UPSTREAM — this looks like a refactoring regression rather than a rule
  change: the reference tree is internally inconsistent for Babbage and Conway, and
  `04e535fa1e`'s own rationale ("we perform this extension universally, since its use is guarded
  by the earlier check") no longer holds there. Bean should implement the *coherent* rule — both
  paths extended, as every era did until 2026-05-22 — and report the split upstream rather than
  reproduce it.
- **Applies to**: Babbage PV7/PV8, Conway PV9–PV11 and Dijkstra, for any transaction carrying a
  redeemer. The split appeared on 2026-05-22; before that the extension was universal.
- **Behaviour**: until `973493bade^` the script context for **every** Alonzo-and-later era was
  built through the shared Alonzo UTXOS helper — `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:207`
  at that commit was
  `scriptsWithContext = collectPlutusScriptsWithContext (unsafeLinearExtendEpochInfo slot ei) sysSt pp tx utxo`.
  `275df11290` (2026-05-22, "Introduce `LEDGERS` for Alonzo and pass `unsafeLinearExtendEpochInfo`")
  and `e78cb80643` (same day, "Use precomputed plutus contexts in Alonzo UTXOS") moved the
  extension into the **Alonzo** LEDGERS rule only. The three paths now diverge:

  | Path | Alonzo | Babbage / Conway / Dijkstra |
  |---|---|---|
  | Block validation (LEDGERS → `mkStAnnTx`) | `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Ledgers.hs:129` — extended | `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Ledgers.hs:133` — raw `ei` |
  | `ApplyTx` / mempool | `eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:88` — extended | `eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:285` `defaultApplyTxWithValidation` — `epochInfo globals`, un-extended |
  | `OutsideForecast` (UTXO) | extended | extended (shared, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:395`) |

  `type instance EraRule "LEDGERS" ConwayEra = Babbage.LEDGERS ConwayEra`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:244`), so Conway inherits the un-extended
  path. The `EpochInfo` reaches the script through `mkAlonzoStAnnTx`'s `ltiEpochInfo = ei`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:145`) and is consumed at
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:142` and `:205`.
- **Naive-implementation trap**: copying today's Haskell literally. HIS-07 establishes that from
  `3c602e12b4` (2022-11-21) onward a Babbage or Conway transaction whose validity upper bound
  lies past the forecast horizon **passes** `validateOutsideForecast`, because that check uses
  the extended `EpochInfo` at every version. Under current source the same transaction then has
  its script context built with the *un-extended* `EpochInfo`, so `transValidityInterval` returns
  `Left`, producing `TimeTranslationPastHorizon` → `CollectErrors` → rejection. A reimplementer
  who copies this inherits a second, newer inconsistency on top of the one HIS-02 describes.
- **Evidence**: `275df11290` and `e78cb80643` (both 2026-05-22); the pre-split shared helper at
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:207` at `973493bade^`. Not gated on
  any protocol version. See also HIS-02 (the compensation this removes for Babbage/Conway) and
  HIS-07 (the relaxation that admits the transaction in the first place).
- **Consequence if wrong**: a Babbage or Conway block containing such a transaction is rejected
  by current source at the script-context step, having passed the validity-interval check a step
  earlier. Sync stops there.
- **Mainnet exposure**: **UNKNOWN**. It requires a PV7+ block containing a transaction with a
  redeemer and an `invalidHereafter` past that block's forecast horizon — HIS-07's settling
  query, widened past Babbage:
  ```sql
  SELECT b.block_no, tx.hash, tx.invalid_hereafter, b.slot_no
  FROM tx JOIN block b ON tx.block_id = b.id
  WHERE b.epoch_no >= 365 AND tx.invalid_hereafter > b.slot_no + 129600
    AND EXISTS (SELECT 1 FROM redeemer r WHERE r.tx_id = tx.id);
  ```
  Cannot be known offline.
- **Test vector**: Babbage tx at PV `(7,0)` with one redeemer and
  `invalidHereafter = blockSlot + 200000` (past `3k/f = 129600`). Reference before 2026-05-22 and
  the deployed network: accepted, script context built with the linearly extended `EpochInfo`.
  Current source: passes `validateOutsideForecast`, then fails with
  `CollectErrors [BadTranslation (TimeTranslationPastHorizon …)]`.
- **Existing golden data**: NONE.

### HIS-37: `applyTick` runs with `ValidateNone`, so **no** TICK-subrule predicate is evaluated on the block-application path
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (`reviews/review-17-historical.md` GAP-2)
- **Deviation**: MAY-HARDEN — evaluating the TICK predicates changes no verdict on a correct
  chain, and it is what turns a silently-wrong epoch-boundary computation into a loud failure.
  Bean should keep them live; the reference's are decorative.
- **Applies to**: every era, from 2025-02-12 onward — i.e. it governs every block a modern node
  replays, at every protocol version.
- **Behaviour**: `3c97d156f5` switched `applyTick` to `asoValidation = ValidateNone` and deleted
  `applyTickOpts`'s `err msg = error $ "Panic! applyTick failed: " <> show msg`. Under
  `ValidateNone` the STS interpreter returns `val` without evaluating any `Predicate` clause
  (`libs/small-steps/src/Control/State/Transition/Extended.hs:703-708` is the accumulating
  branch that no longer runs), so from that date no TICK-subrule predicate is evaluated at all.
  Before it, a TICK predicate failure crashed the node.
- **Naive-implementation trap**: reading the current tree and concluding that the TICK predicates
  it still contains are checks. They are not reachable. This is broader than HIS-14's
  `CorruptRewardUpdate`: it covers every predicate under TICK, including any a reimplementer
  might rely on as a self-test of the epoch boundary.
- **Evidence**: `3c97d156f5` (2025-02-12, Alexey Kuleshevich, "Change `ApplyBlock` validatioon
  interface"). Before: `eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:77-90` and
  `:161-167` at `c6942ff6be^`, which is where the `error "Panic! applyTick failed"` lived. Not
  gated. This, and not `224b3c8205`, is where the tripwire HIS-14 describes actually went.
- **Consequence if wrong**: none for a correct implementation — but an implementation whose
  epoch-boundary arithmetic is wrong drifts silently instead of halting, which is how HIS-14's
  ada-conservation invariant stopped protecting anything.
- **Mainnet exposure**: **NONE** — no predicate can fire if none is evaluated, and the same
  argument shows none fired before 2025-02-12 either (a firing would have crashed every node;
  mainnet did not halt). See HIS-14.
- **Test vector**: not constructible from valid chain data — the observable difference is a node
  crash versus silent acceptance on *invalid* internal state.
- **Existing golden data**: NONE.

### HIS-38: `DelplFailure` was renumbered from DELEGS tag 2 to tag 1, so every historical pre-Conway POOL and DELEG failure mis-decodes
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (`reviews/review-17-historical.md` GAP-3)
- **Deviation**: REPORT-UPSTREAM — an ungated CBOR tag renumbering on a wire type. No state
  diverges, but a historical `ApplyTxError` blob no longer round-trips, and a modern blob
  mis-decodes on an old node as a *different constructor* rather than failing.
- **Applies to**: Shelley PV2 through Babbage PV8 — every pre-Conway `ApplyTxError` that wraps a
  DELPL failure, which is every POOL failure and every DELEG failure.
- **Behaviour**: historical `ShelleyDelegsPredFailure` tags
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Delegs.hs:156-186` at `4f62c34c0d`) were
  `0 = DelegateeNotRegisteredDELEG`, `1 = WithdrawalsNotInRewardsDELEGS`, `2 = DelplFailure`.
  HEAD has only `1 = DelplFailure`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Delegs.hs:157-176`). HIS-15 reports the
  *deletion* of tags 0 and 1; this is the *renumbering* of tag 2, which is the wider-reaching
  half. `ShelleyLedgerPredFailure` gained tags 2 and 3 in the same change
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:235-236`).
- **Naive-implementation trap**: deriving the DELEGS tag numbering from current source and using
  it to decode or reproduce a historical error blob. Old blobs at tag 2 do not decode at all;
  new blobs at tag 1 decode on an old node as `WithdrawalsNotInRewardsDELEGS` — a **type** error
  rather than a decode error, so nothing announces the mistake.
- **Evidence**: `b39fca8334` (2025-10-16, Aniket Deshpande, "Move withdrawals-draining from
  DELEGS to LEDGER"). Not gated on the pre-Conway path; the Conway equivalent *is* gated at PV11
  by `hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:283-284`). See HIS-15.
- **Consequence if wrong**: a different `ApplyTxError` over node-to-client, or a silently
  mis-typed decode of a stored one. No state divergence.
- **Mainnet exposure**: **NONE** for replay — no block carries an `ApplyTxError`.
- **Test vector**: Allegra tx whose pool registration fails POOL. Historical CBOR:
  `LedgerFailure (DelegsFailure (DelplFailure (PoolFailure …)))` with DELEGS **tag 2**. Current:
  the same nesting at DELEGS **tag 1**. Feeding the current blob to a pre-`b39fca8334` decoder
  yields `WithdrawalsNotInRewardsDELEGS`, not a decode failure.
- **Existing golden data**: NONE; both shapes are recoverable from `git show b39fca8334^`.

### HIS-39: The era ⇄ protocol-major map was asserted with no source, and the search boundary excluded the repository that holds the answer
- **Severity**: COSMETIC (a provenance defect in this catalogue, not in the ledger — but it is
  the defect that produced four wrong "cannot be known offline" verdicts)
- **Verified**: NEW 2026-09-07, from the review's Gaps (`reviews/review-17-historical.md` GAP-4)
- **Deviation**: NONE — this records a method failure of this file, not a behaviour Bean
  implements. It changes how the *next* pass draws its search boundary.
- **Applies to**: this file's own method, and by extension any conformance pass that fixes its
  search boundary at `cardano-ledger` plus `ouroboros-consensus`.
- **Behaviour**: the era ⇄ protocol-major table above asserted nine mainnet hard-fork epochs with
  no citation, in a file whose entire value is provenance, and hedged the one row it could not
  fix ("exact boundary unverified offline"). Fifteen findings were declared unanswerable offline.
  Four of them are answerable from `bench/cardano-profile/data/db-sync/epoch_param.json` and
  `bench/cardano-profile/data/db-sync/cost_model.json` in the `cardano-node` repository — a
  third repository the method section never names. The table turned out to be exactly right,
  and both of the findings it settles (HIS-05's minor versions, HIS-32's deposits) resolve in
  the file's favour.
- **Naive-implementation trap**: the generalisable one — a search confined to the repositories
  that contain the *code* will conclude "cannot be known offline" about questions whose answer
  sits in a fixture in a sibling repository. That is a false negative, and it is invisible from
  inside the boundary that produced it.
- **Evidence**: `bench/cardano-profile/data/db-sync/epoch_param.json` (338 rows, epochs 208–545)
  and `bench/cardano-profile/data/db-sync/cost_model.json` (8 rows) in `cardano-node` at
  `a38eac60b`, with the generating SQL checked in beside them as `db-sync.sql`. Consequences
  applied above: the PV6 row's hedge removed, the source line added under the table, HIS-01's
  window pinned to epochs 290–297, HIS-05's minor-version question settled NONE, HIS-32's
  contingency verified, HIS-35's bound verified, and HIS-21/HIS-26/HIS-27 strengthened but
  explicitly *not* settled (the fixture holds enacted values only).
- **Consequence if wrong**: nothing on chain. The cost is wasted work and overstated
  uncertainty in a document whose purpose is to tell a reimplementer where to look.
- **Mainnet exposure**: **NONE** — not a chain property.
- **Test vector**: not applicable.
- **Existing golden data**: not applicable; the fixture itself is the data.

---

## Summary

39 findings, by the era whose blocks they affect. "Exposure" is whether a mainnet block is
known to exercise the difference: **C** = confirmed, **U** = unknown offline, **N** = none
(either the historical rule rejected the transaction so it cannot be on chain, or the difference
is provably unreachable).

| Era (protocol major) | Consensus-critical | Validity | Interop | Cosmetic | Findings |
|---|---|---|---|---|---|
| Byron (0–1) | — | — | — | — | none found; the Byron packages have had no semantic change since 2020 |
| Shelley (2) | 2 | 2 | 6 | 2 | HIS-03 U, HIS-04 U, HIS-05 U, HIS-09 U, HIS-08 U, HIS-21 U, HIS-11 N, HIS-13 N, HIS-15 N, HIS-33 N, HIS-34 N, HIS-38 N |
| Allegra (3), Mary (4) | 3 | 2 | 6 | — | same set as Shelley minus HIS-05 and HIS-09, plus HIS-32 N |
| Alonzo (5) | 5 | 2 | 3 | — | HIS-01 U, HIS-02 **C**, HIS-16 U, HIS-17 U, HIS-28 U, HIS-27 U, HIS-30 N, HIS-12 N, HIS-29 N, HIS-31 N |
| Alonzo (6) | 4 | 2 | 3 | — | as Alonzo 5 without HIS-01 |
| Babbage (7–8) | 6 | 3 | 3 | — | HIS-03 U, HIS-04 U, HIS-16 U, HIS-28 U, HIS-32 N, HIS-36 U, HIS-07 N, HIS-08 U, HIS-27 U, HIS-12 N, HIS-29 N, HIS-31 N |
| Conway (9) | 4 | 3 | 2 | — | HIS-10 U, HIS-20 U, HIS-26 U, HIS-36 U, HIS-18 N, HIS-19 U, HIS-27 U, HIS-29 N, HIS-31 N |
| Conway (10–11) | 3 | 2 | 2 | — | HIS-10 U, HIS-26 U (PV10 only), HIS-36 U, HIS-19 U, HIS-27 U, HIS-29 N, HIS-31 N |
| Cross-era (chain selection, HFC, epoch boundary) | 2 | — | 5 | 2 | HIS-06 U, HIS-22 U, HIS-14 N, HIS-23 N, HIS-24 N, HIS-35 N, HIS-37 N, HIS-25 N, HIS-39 N |

By severity: **14 consensus-critical, 7 validity, 14 interop, 4 cosmetic.**
By exposure: **1 confirmed** (HIS-02), **18 unknown**, **20 none**.

Both tallies moved at the review of 2026-09-07, and the arithmetic is worth spelling out because
the first pass got it wrong. The original exposure line read *"2 confirmed (HIS-02, HIS-09), 15
unknown, 18 none"*; counting the per-finding labels as they then stood gives **2 / 16 / 17**, so
the line was simply mis-added. Applying the review's exposure corrections then moves HIS-09 from
CONFIRMED to UNKNOWN (its argument named the one case the code excludes) — **1 / 17 / 17** for the
original 35 — and the four findings added from the review's Gaps (HIS-36 U, HIS-37 N, HIS-38 N,
HIS-39 N) bring it to **1 / 18 / 20**. On the severity side, HIS-05 and HIS-09 move from
CONSENSUS-CRITICAL to COSMETIC with the demotion, and the four new findings add one
consensus-critical, two interop and one cosmetic. Two per-row counts in the table above were also
wrong before this pass (Babbage omitted HIS-32 from its consensus-critical column; Conway 10–11
counted two interop findings without listing them) and are corrected here.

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
perfectly reasonable. Two of the three are genuine source-vs-chain divergences; HIS-05 is not —
its gate moved into the decoder and is still keyed on version 2, so the reference is right and
only an implementation that follows the CDDL is wrong.

The fourth Shelley-era entry, HIS-09, was ranked first by the first pass and has dropped out of
that list. At protocol version 2 a credential earning both a leader and a member reward keeps the
**leader** reward, and the only comment left in the tree explaining the ordering describes the
opposite — but the code is correct, the gate `hardforkAllegraAggregatedRewards` is still there,
and the exposure argument was wrong: a pool owner delegating to their own pool receives no member
reward from that pool, because member rewards are filtered by `notPoolOwner`. So the case the
first pass called "the normal case" is the one case that cannot occur. What remains is a real
trap for anyone who implements the comment instead of the code, over a narrower and unestablished
set of credentials.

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
first such block. Both of these are invisible from the current tree. And since 2026-05-22 the
same mechanism is *missing from Babbage and Conway in the reference itself* (HIS-36): the
`OutsideForecast` check still extends the `EpochInfo` in every era, but the script context is
extended only in Alonzo, so a transaction those eras admit at the validity-interval check is
rejected a step later at script translation. A reimplementer who copies today's Haskell inherits
a second, newer inconsistency on top of the first.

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
the reward gate is a `hardfork*` predicate that is easy to miss because the surrounding comment
is stale (HIS-09); and the pointer gate moved from version 7 to version 9 (HIS-28). Any inventory
of "the conditional rules" built by reading the current tree is therefore incomplete by
construction. The only reliable inventory is `git log`, which is what this file is. The mirror
lesson from the review is that a *moved* gate is as easy to over-report as to miss: two findings
here were filed as deleted switches when the switch had only changed layers.

**What this means practically.** A from-scratch node built from current source alone will sync
Byron, will very probably sync Shelley through Mary, and will stop somewhere in Alonzo. In the
order a syncing node would hit them, the three that break it first are: **HIS-03** (`Coin` lost
`decodeInteger` — a decoder-level over-rejection reachable from the transaction-body `fee` at the
very first Shelley block that carries a non-canonical `Coin`); **HIS-04** (IPv4/IPv6 relay
addresses lost trailing-byte tolerance — same class, same era, and the strongest documentary case
in this file); and **HIS-02 with HIS-36** (the forecast-horizon problem, the only one confirmed by
first-hand testimony to exist on chain, now compounded by the reference's own Babbage/Conway
inconsistency). Eighteen of the thirty-nine findings remain unknown offline, and for eight of them
db-sync is not enough because it stores decoded values rather than the original CBOR — but note
HIS-39: four questions the first pass called unanswerable were answered from a mainnet db-sync
fixture in a third repository, so "cannot be known offline" should be read as "not from the two
repositories this pass searched". The cheapest way to close most of the remaining gap is not more
archaeology: it is a differential replay — run the Java implementation and a Haskell node over the
same epoch ranges and diff the ledger state at each epoch boundary. This file tells you where to
look first when the diff is non-empty.
