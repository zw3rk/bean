# Adversarial review — `conformance/adversarial/sweep-ledger.md`

Reviewer stance: hostile. The question asked of every finding was *is the mechanism real, is it
reachable from peer bytes, and is the consequence proportionate* — in that order, with the third
weighted hardest, because a sweep that inflates teaches its reader to discount the rest.

Ground truth read: `cardano-ledger` @ `a8202cd7f3` (the commit the sweep pins) and
`cardano-base` (working tree at `5d20803c`, plus the tags `cardano-crypto-class-2.2.0.0` and
`cardano-crypto-class-2.5.1.0`, which is what the ledger's cabal bounds actually resolve).
Overlap checked against `conformance/catalogue/*.md`, `conformance/CATALOGUE.md` and
`conformance/adversarial/THREAT-INDEX.md`.

**The headline.** The sweep's three flagship findings survive: `ADV-L-03`, `ADV-L-04` and
`ADV-L-23` are all real, and `ADV-L-23` is as strong as claimed. But the sweep is systematically
wrong about its own novelty — **eight of its "Existing catalogue entry: NONE" claims are false**,
including for the finding it calls "the highest-value finding in the sweep". And one sub-claim
(`ADV-L-22`(a)) describes source that was changed before the pinned commit.

---

## Verdict summary

| Verdict | Count | IDs |
|---|---|---|
| **Total** | 31 | `ADV-L-01` … `ADV-L-31` |
| **CONFIRMED** | 15 | `ADV-L-02`, `04`, `10`, `13`, `16`, `17`, `19`, `20`, `24`, `25`, `26`, `27`, `28`, `29`, `30` |
| **CORRECTED** | 11 | `ADV-L-01`, `03`, `05`, `07`, `08`, `09`, `14`, `15`, `21`, `23`, `31` |
| **REFUTED** | 2 | `ADV-L-11` (as peer-reachable), `ADV-L-22`(a) (sub-claim; (b)/(c) stand) |
| **OVERSTATED** | 2 | `ADV-L-06`, `ADV-L-12` |
| **UNVERIFIABLE** | 1 | `ADV-L-18` |

Secondary flags (a finding can carry one on top of its primary verdict):

- **Overstated at the summary level, not in the finding body**: `ADV-L-04`, `ADV-L-28`
  (the closing "each splits the chain … with no special position" sentence).
- **Understated**: `ADV-L-08`, `ADV-L-13`, `ADV-L-22`(c).
- **Novelty claim false**: `ADV-L-01`, `03`, `09`, `10`, `11`, `14`, `15`, `21`
  (all say "Existing catalogue entry: NONE"; all have one).

---

## Reachability audit

"Holds" means: I traced the path from bytes a peer controls to the cited code, in this tree.

| ID | Claimed path from peer bytes | Holds? | Where it stops |
|---|---|---|---|
| 01 | inline datum / metadatum / native script → recursive decoder, no depth counter | **Yes** | Nothing stops it inside the ledger. But the *second* datum decode is lazy — see Corrections. |
| 02 | native script anywhere → `DecCBOR (Annotator (MemoBytes t))` → `mkMemoBytesForce` per node | **Yes** | Cost is shared with the reference; not a divergence. Sweep says so. |
| 03 | pool-registration `margin` (or any `PParamsUpdate` rational) → `decodeRationalWithTag` | **Yes** | Nothing. `sppMargin :: !UnitInterval` at `State/StakePool.hs:459`; `UnitInterval` newtype-derives `DecCBOR` from `BoundedRatio UnitInterval Word64` (`BaseTypes.hs:544-556`). |
| 04 | witness-set key 0/2 → `validateVerifiedWits` | **Yes** | Nothing. All five era call sites confirmed exact. |
| 05 | witness-set keys 3/6/7 and the tx's own output `script_ref` → `validateScriptsWellFormedTxOuts` | **Yes** | `runTestOnSignal` carries label `static`, so the check is **skipped on block re-apply** (`Rules/ValidationMode.hs:103-104`). Sweep does not say this. |
| 06 | any CBOR length header | **In the Java node only** | The reference never allocates from a header. `decodeVector`, the one bulk allocator, has **no callers in the ledger** (THREAT-INDEX already established this for `CBOR-50`). |
| 07 | `Url`/`DnsName`/`Anchor` under a Dijkstra decoder | **Yes** | The v12 gate is real for those fields (`Decoder.hs:1555-1561`). It is **not** real for `Metadatum`, which calls `decodeStringIndefLen` ungated at every version (`Metadata.hs:172,182`). |
| 08 | any `TxOut` `Value` → `decodeMultiAsset` | **Yes, and it is rejected** | `Mary/Value.hs:337` fails the decode unconditionally at every version. The `assert` at `:599` is not the guard. |
| 09 | `ParameterChange` proposal → `ppuWellFormed` | **Yes for acceptance**; enactment needs ratification | `cppNOpt` is a plain `Word16` (`Conway/PParams.hs:662`), so 0 decodes. `error` at `Rewards.hs:384` needs a ratified + enacted action. |
| 10 | one `UnRegDRepTxCert` → `clearDRepDelegations` | **Yes** | Nothing, but the D delegators are pre-paid at 2 ADA each. |
| 11 | `RegDRep`/`UpdateDRep` → `computeDRepExpiry` underflow | **No** | `numDormantEpochs` starts at 0, is `succ`-ed at most once per epoch (`Epoch.hs:204`) and is reset to 0 by any proposal (`Certs.hs:327`), so `numDormantEpochs <= currentEpoch` holds by construction. |
| 12 | `certificates` field → non-tail CERTS recursion | **Yes, but shallow** | ~490 certs inside `maxTxSize`, ~2 700 inside a block body — not 4 000 / 22 000. Min certificate is ~33 bytes, not ~4. |
| 13 | `TreasuryWithdrawals` map → `compactCoinOrError` | **No, by decoder** | `FromCBOR Coin = Plain.decodeWord64` (`Coin.hs:108-109`). Sweep says exactly this; the finding *is* the reason. |
| 14 | 65 536 proposals in one transaction | **No** | ~207 minimal proposals fit `maxTxSize`; the overflow needs ~4.7–5.2 MB. |
| 15 | one proposal / one `UnRegDRepTxCert` → whole-map rewrite | **Yes** | Both guards present; claim 1 additionally self-resets. |
| 16 | governance state maintenance | **Unproven** | Sweep marks it UNVERIFIED; I did not break the forest invariant either. |
| 17 | block-body segment 5 `invalid_transactions` | **Yes, with a KES-signed header** | Requires a stake pool. Sweep says so. |
| 18 | header `slot` → `epochInfoPure` | **Unsettled here** | The bound is `ouroboros-consensus`'s future-slot check, which is in **neither** ground-truth repository. See UNVERIFIABLE. |
| 19 | 65 536+ transactions or outputs | **No** | Not constructible at mainnet parameters. Sweep says so plainly. |
| 20 | opcert `c0` in a header | **Yes, and it is rejected** | The `c0 <= kp` predicate on the preceding line. Sweep says so. |
| 21 | header `slot` → UPDN `(+*)` wrap | **Same gate as 18** | And TPraos-only: UPDN is not the live Babbage+ path. |
| 22 | `bprotver` / VRF output / KES preimage | **(a) No, (b)(c) Yes** | (a) `pvMinor` is `Word32` and range-enforced at decode. |
| 23 | `bheaderEta` / `bheaderL` output bytes | **Yes; rejected by the crypto layer** | `verifyCertified` derives and compares — re-verified at `cardano-crypto-class-2.5.1.0`. |
| 24 | header `bhash` one-bit flip | **Yes, with a KES-signed header** | Consensus validates the header first. Sweep says so. |
| 25 | oversized block or header | **Yes** | `chainChecks` is not in any STS rule; its only in-repo caller is the *test* CHAIN rule. |
| 26 | any block | **Yes, costs two copies** | COSMETIC, correctly graded. |
| 27 | redeemers-map `ex_units` | **Yes** | Nothing bounds the sum; the reference's safety is an ordering invariant. |
| 28 | redeemer-map key index (3 bytes) | **Yes** | `AsIx` derives `DecCBOR` from `Word32`; `fromIndex` widens to a 64-bit `Int` and returns `SNothing`. |
| 29 | `cost_models` in a `ParameterChange` | **Yes** | `cmEvalCtx :: !P.EvaluationContext` (`CostModels.hs:114`); lenient path live from decoder version 9 (`:313-315`). |
| 30 | `is_valid = True` + failing scripts | **Yes, in the mempool only** | Such a transaction is phase-1-invalid, so it never reaches a block. Sweep says so. |
| 31 | any certificate + a Plutus script | **No** | Three `error` sites exist; each is closed by the decoder/translator tag correspondence, and the Alonzo one additionally by a *type-level* era bound. |

---

## Overstated

### `ADV-L-06` — this is implementation guidance, not ledger attack surface
The mechanism is right: no ledger decoder allocates from a length header, and the source comment
documents why. But the sweep grades it VALIDITY / EXHAUSTION and counts it among the "19 reachable
from untrusted input, verified", with the consequence "a single malformed transaction offered over
TxSubmission kills the node with an OOM before any validation runs."

That consequence is entirely about the *Java* node. The sweep concedes it two lines later ("the
cost is entirely on the naive decoder"), which is the honest answer and should have been the
grading. `THREAT-INDEX.md` already reached this conclusion for the catalogue's `CBOR-50`, and
stated the reason: `decodeVector` has no callers in the ledger, and `CBOR-50`'s own `appliesTo`
says *"no ledger wire type — general implementation guidance only"*.

**Honest consequence**: the reference has no such surface. This is a decoder-discipline rule, and
belongs in `JAVA-TRAPS.md`, not in a count of reachable findings.

### `ADV-L-12` — the recursion is ~490 deep, not ~4 000
The sweep says "a minimal Conway certificate is ~4 bytes, so 16 KiB holds ~4 000 and a 90 KiB
block body holds ~22 000", and prescribes a test vector of "20 000 distinct `UnRegTxCert`
certificates".

Every Conway certificate is a definite array of at least two elements carrying at least one
28-byte hash, and `Credential` is itself `[tag, bytes28]` = 32 encoded bytes
(`libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:327-339`). The cheapest certificate is
`RetirePool` at **33 bytes**; `UnRegTxCert` is **34**. So:

- inside `maxTxSize` (16 384): **~490** certificates, recursion depth ~490;
- inside `maxBlockBodySize` (90 112), decoding before the size rule: **~2 700**;
- the prescribed 20 000-certificate vector needs **~680 KB** and cannot be built.

At ~2 700 `applySTS` frames the JVM stack claim is marginal at best, and at ~490 it is not a
hazard at all. The recursion shape is still worth recording as a conformance requirement (the
left-to-right order over the `OSet`), which is what the finding's own trap paragraph says. The
crash framing is not supported.

**Honest consequence**: a non-tail recursion whose depth a peer can drive to ~2 700. Fold
iteratively because it is free to do so, not because a `StackOverflowError` is waiting.

### `ADV-L-04` and `ADV-L-28` — the summary's "no special position" claim
The finding bodies are careful. The closing summary is not:

> The three that a hostile peer can use today, cheaply, with no special position and no
> governance, are **ADV-L-03** …, **ADV-L-04** …, and **ADV-L-28** …. Each is a single ordinary
> transaction, each splits the chain against a plausible Java implementation.

That is true of `ADV-L-03` and only `ADV-L-03`. The direction matters:

- `ADV-L-03`: Java **rejects** what Haskell **accepts**. Honest Haskell block producers will
  happily include a `margin = 30([-1,-2])` pool registration, so an ordinary block splits the
  Java node off. No special position required. Correct.
- `ADV-L-04`: Java **accepts** what Haskell **rejects**. No honest producer will mint the block,
  so the divergence needs either a hostile stake pool to forge it, or the Java node to be the
  producer (in which case it forges blocks the network throws away). Serious, but not "no special
  position".
- `ADV-L-28`: the **crash** half is genuinely reachable with no position — three bytes over
  TxSubmission2 and the node's validation thread takes an `IndexOutOfBoundsException`. The
  **mis-binding** half diverges only in the accepting direction, so it carries the same
  producer caveat as `ADV-L-04`.

**Honest replacement for that sentence**: one finding (`ADV-L-03`) is a one-transaction split with
no position; `ADV-L-28` is a one-transaction *crash* with no position; `ADV-L-04` is a
one-transaction divergence that becomes a split only once a producer mints it.

### `ADV-L-03` — "this is the highest-value finding in the sweep … it is not currently in the catalogue"
The mechanism and consequence are right (see Corrections for the verification). The novelty claim
is false: `CDL-04` in `conformance/catalogue/15-cddl-vs-code.md:189` is the same finding, graded
CONSENSUS-CRITICAL, with the same evidence, the same ordering rule and a cheaper vector
(`ppuRho`, body key 10, five bytes: `a10ad81e822021`). See **Already covered**.

---

## Understated

### `ADV-L-08` silently corrects a CONSENSUS-CRITICAL catalogue entry and does not say so
The sweep's framing note 2 is right, and I verified it:

- `flag asserts / default: False` at `eras/mary/impl/cardano-ledger-mary.cabal:26-28`;
- `-fno-ignore-asserts` only under that flag, at `:103-104` (likewise
  `eras/conway/impl/cardano-ledger-conway.cabal:136`, `eras/shelley/…:152`,
  `libs/cardano-ledger-core/…:159`);
- `cabal.project:84,87,90,93` turns it on for `-core`, `-shelley`, `-mary`, `-conway` **in this
  repo only**;
- GHC implies `-fignore-asserts` under `-O`, so a CHaP-built node has the asserts erased.

`FEE-09` (`conformance/catalogue/02-fees-value-arithmetic.md:191`) says the opposite: *"The
`assert` is kept live in release builds by `-fno-ignore-asserts`
(`cardano-ledger-mary.cabal:104`)"* — reading line 104 without the `if flag(asserts)` guard on
line 103. `THREAT-INDEX.md` class 2 then carries `FEE-09` forward as a crash row on that basis.

The sweep is correct and `FEE-09` is wrong, but `ADV-L-08` lists `FEE-09` under "sharpens" as if
it agreed with it. It should say it **corrects** it, and the threat index's class-2 `FEE-09` row
should be withdrawn. Flagging rather than editing, per the brief.

### `ADV-L-22`(c) — the same self-selected version governs the **live** Praos header, and its hash
The sweep analyses `getSignableRepresentation` only on the legacy TPraos `BHBody`
(`libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:171`), and calls the
consequence "honestly only a *latent* break".

The Praos header — the one Babbage+ mainnet actually uses — does the same thing, in two places:

```
libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:119
  getSignableRepresentation hb = serialize' (pvMajor (hbProtVer hb)) hb
libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:160
  Header body sig = mkMemoized (pvMajor (hbProtVer body)) $ HeaderRaw body sig
```

Line 160 is the stronger one: the header's own claimed `pvMajor` selects the serialisation used to
memoise the header's bytes, and those bytes are what the header hash is taken over (`PRA-29`). The
"latent" grading is right only because no `HeaderBody` field currently has a version-gated encoder
— which I also checked and confirmed — but the exposure is on the live path, not the legacy one.

### `ADV-L-13` — there *is* one Coin-family decoder that accepts negatives and bignums
The finding's argument is "`DecCBOR Coin` is `decodeWord64`, so no negative and no bignum `Coin`
can ever come off the wire". True for `Coin`, `CompactForm Coin`, `decodePositiveCoin` and
`Withdrawals` (which newtype-derives through `DecCBOR Coin`). The exception is
`newtype DeltaCoin = DeltaCoin Integer` with `deriving newtype (…, DecCBOR, …)`
(`libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:115-119`) — its decoder *is*
`DecCBOR Integer`. It appears in ledger-state serialisation
(`Shelley/RewardUpdate.hs:138,140`) and in MIR, and MIR certificates are rejected outright in
Conway (`Conway/TxCert.hs:724`), so there is no live transaction path. Worth naming precisely,
because "decode `Coin` as an unsigned 64-bit value, everywhere, with no exceptions" is the
finding's prescription and there is exactly one type in the family where that is wrong.

### `ADV-L-06` — `decodeVector`'s guard compares elements to bytes
The sweep presents `decodeContainerSkelWithReplicate`'s chunking as the deliberate mitigation, and
it is. But `chunkSize = max limit 128` where `limit = peekAvailable` allocates `limit`
*elements* per chunk against that many available *bytes* — for a boxed `Vector` that is ~8 bytes of
pointer array per input byte, plus a free 128-element floor. Moot in this repo (no callers), but if
the finding is going to be the canonical statement of the rule, the rule should be
"never derive an allocation from a length header **or from a byte count**".

---

## Corrections

| ID | Claim as written | Truth | `file:line` | Exact replacement |
|---|---|---|---|---|
| 01 | "`Metadata.hs:221-228`" for `decodeListN` | The function is at 223-229 | `libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:223-229` | `libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:223-229` |
| 01 | "`Allegra/Scripts.hs:239-241`" for `decRaw 1/2/3` | 239 is `decRaw 0`, the *non*-recursive leaf | `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:240-242` | `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:240-242` |
| 01 | "an inline datum … is fully decoded **twice** — `decodeBinaryData` validates it, then `binaryDataToData` decodes it again" (listed under "decoded eagerly") | Only the first decode is eager. `binaryDataToData`'s only non-test callers are `Babbage/TxOut.hs:714,716` and `Babbage/TxInfo.hs:158` / `Dijkstra/TxInfo.hs:725`, i.e. on projection during Plutus `TxInfo` construction | `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:220-249` | "an **inline datum**…, which is validated by a full decode at transaction-decode time (`decodeBinaryData`, result discarded) and decoded a **second** time later, lazily, when `binaryDataToData` is forced during Plutus script-context construction" |
| 01 | "Existing catalogue entry: NONE" | `BND-25` states the identical claim, CONSENSUS-CRITICAL, same date | `conformance/catalogue/18-decoder-boundaries.md:1075` | "Existing catalogue entry: **duplicates BND-25**; also `CDL-40` (Plutus `Data` depth) and `SCR-49` (native-script depth in the evaluator)" |
| 03 | "the PV-12 swap at `BaseTypes.hs:415-425`" | 415-418 are the instance-head constraints; the quoted `decCBOR = ifDecoderVersionAtLeast …` is at 419-428 | `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:419-428` | `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:419-428` |
| 03 | "`ppMargin` in a stake-pool registration certificate (`StakePoolParams`, cert tag 3)" | The field is `sppMargin` | `libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:459` | "`sppMargin :: !UnitInterval` in `StakePoolParams` (`State/StakePool.hs:459`), cert tag 3" |
| 03 | "it is not currently in the catalogue" | `CDL-04` is the same finding | `conformance/catalogue/15-cddl-vs-code.md:189` | "Existing catalogue entry: **duplicates CDL-04**, which found it independently on the same date and gives a cheaper vector (`ppuRho`, body key 10)" |
| 05 | "`ppMaxRefScriptSizePerTxG` = 204 800 bytes caps the reference-script side (`Conway/PParams.hs:981`)" | Line is 982, the literal is `200 * 1024`, and the bound applies to reference scripts **resolved from the UTxO** (`Conway/UTxO.hs:166-170` via `validateRefScriptSize`), not to the scripts in this transaction's own outputs, which is what `validateScriptsWellFormedTxOuts` iterates | `eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:982`; `eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:166-170` | "Already bounded by: `maxTxSize` only. `ppMaxRefScriptSizePerTxG` (`Conway/PParams.hs:982`, `200 * 1024`) bounds reference scripts resolved *from the UTxO*, not the ones this transaction creates in its own outputs." |
| 05 | "`isValidScript` on a Plutus script runs `isValidPlutus v = isValidPlutusRunnable . decodePlutusRunnable v`, i.e. a full flat decode" | True only on a cache miss. `asatPlutusRunnableCache` (`Alonzo/Tx.hs:562`, built by `Alonzo/UTxO.hs:442-465`) memoises one flat decode per distinct *provided* script; reference scripts in the tx's own outputs are not in `ScriptsProvided` and always take the full-decode branch | `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:506-515` | "…at most one flat decode per distinct provided script (`TxAuxData.hs:509-510` is the cache hit); reference scripts in the transaction's own outputs are never cached and always decode in full" |
| 05 | (omission) | The check is scheduled with `runTestOnSignal`, whose label is `static` — so it is **skipped when a block is re-applied** | `libs/cardano-ledger-core/src/Cardano/Ledger/Rules/ValidationMode.hs:103-104`; `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:394` | add: "`runTestOnSignal` carries the `static` label, so this predicate does not run on re-application; a Java node must reproduce that asymmetry or it will do more work than the reference on replay." |
| 06 | "`Metadata.hs:181-186`" for the quoted comment | The comment is at 187-192; 181-186 is the `TypeStringIndef` branch | `libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:187-192` | `libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:187-192` |
| 06 | "`Decoder.hs:1106-1124`" for the chunking | Function is 1099-1126; the quoted body is 1107-1125 | `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1107-1125` | `…/Decoder.hs:1107-1125` |
| 07 | "each chunk must therefore be independently well-formed UTF-8" (implied as a ledger quirk) | It is RFC 8949 §3.2.3, which requires exactly this of indefinite-length text strings | `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1573-1581` | add: "This is not a ledger quirk — RFC 8949 §3.2.3 requires each chunk of an indefinite-length text string to be well-formed UTF-8 on its own. The trap is that a naive Java decoder concatenates first." |
| 07 | "The indefinite form is only accepted from decoder version 12 (Dijkstra)." | True for `DecCBOR Text` and therefore `Url`/`DnsName`/`Anchor` (`Decoder.hs:1555-1561`). **False for `Metadatum`**, which calls `decodeStringIndefLen`/`decodeByteArrayIndefLen` directly and ungated at every version | `libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:172,182` | "The indefinite form is accepted from decoder version 12 for `Url`/`DnsName`/`Anchor`; inside `Metadatum` it is accepted at **every** version (`Metadata.hs:172,182`) — see CBOR-30." |
| 08 | Test vector: "Boundary control: 1 489 names (65 544 — still over) and a value shaped so `44n + 28p == 65535` exactly → accept." | `44n + 28p` is always **even**; 65535 is odd, so that shape does not exist. And neither stated control passes: at `p = 1` the boundary is `n = 1488` (65 500, accept) / `n = 1489` (65 544, reject) | `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:721-723` | "Boundary controls at `p = 1`: **1 488** names (`44·1488 + 28 = 65 500`) → **accept**; **1 489** names (`65 544`) → **reject**. Note `44n + 28p` is always even, so no input can hit 65 535 exactly." |
| 08 | Test vector says "1 490 distinct **32-byte** asset names" | The predicate is `44 * (total asset count) + 28 * (policy count)`; actual name lengths do not enter it. 32 bytes is the worst case the *coefficient* encodes, not an input requirement | `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:721-723` | drop "32-byte"; the vector behaves identically with 1-byte names |
| 08 | "sharpens FEE-09" | It **contradicts** `FEE-09`, which asserts the `assert` is live in release builds | `conformance/catalogue/02-fees-value-arithmetic.md:191` | "corrects FEE-09, which reads `cardano-ledger-mary.cabal:104` without the `if flag(asserts)` guard on `:103` and therefore claims the `assert` is live in release builds; it is not" |
| 09 | "`Conway/PParams.hs:936-953`" | The function runs 936-963; the `nOpt` clause is at 953-954 | `eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:936-963` | `eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:936-963` |
| 09 | "Existing catalogue entry: NONE" | `GOV-50` is `ppuWellFormed`'s no-zero list and its two version-gated clauses; `catalogue/08-era-translation-hardfork.md:709` quotes the `nOpt` clause verbatim | `conformance/catalogue/04-conway-governance.md:1799`; `conformance/catalogue/08-era-translation-hardfork.md:709` | "Existing catalogue entry: **sharpens GOV-50** and the PV-11 gate recorded in catalogue 08; new part is the `Rewards.hs:384` `error` on the other end" |
| 09 | (omission) | The sibling caller already has a safe fallback — `SnapShots.hs:157` uses `nonZeroOr (knownNonZeroBounded @1)`. Only the consensus reward path chose `error` | `libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:157` | add as corroboration |
| 14 | "a minimal proposal is ~60 bytes, so ~3.9 MB would be needed" and "bounded by `maxTxSize` … by a factor of ~240" | A `ProposalProcedure` is a 4-element record whose `Anchor` is not nullable: 1 + 1 + 31 + 2 + 36 = **71 bytes** minimum, **79** with a real mainnet deposit. 65 536 × 71…79 = **4.7–5.2 MB**; the margin is ~**317×** | `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:535-571` | "a minimal proposal is 71 bytes (79 with a mainnet deposit), so ~4.7–5.2 MB would be needed … bounded by `maxTxSize` by a factor of ~317" |
| 14 | "Existing catalogue entry: NONE" | `catalogue/04-conway-governance.md:660-676` quotes `indexedGovProps`/`enumerateProps` verbatim; `catalogue/18-decoder-boundaries.md:2262` records `GovActionIx \| Word16 \| 0 .. 65535` | as cited | "Existing catalogue entry: sharpens the `indexedGovProps` write-up in catalogue 04 and the `GovActionIx` row in `BND`'s width table" |
| 15 | The two evidence citations | **They are swapped.** `updateDormantDRepExpiries` (the proposal-triggered DRep rewrite) is in CERTS; `cleanupProposalVotes` (the `UnRegDRep`-triggered proposal rewrite) is in GOV | `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:272-276` (and `:317-337`); `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:619-625` | swap the two citations; the prose is already correct |
| 15 | (omission) | Under `hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule`, `updateDormantDRepExpiries`/`updateVotingDRepExpiries` are invoked from **LEDGER** instead | `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:405-406` | add the second call site |
| 15 | "Existing catalogue entry: NONE" | `catalogue/04-conway-governance.md:1483,1518,1577-1584` covers both functions and the `Set.null` guard; `catalogue/06-utxo-witness-rules.md:2329-2349` covers the expiry composition | as cited | "Existing catalogue entry: sharpens the GOV/CERTS expiry write-ups in catalogue 04 and 06" |
| 16 | "`Data.OMap.Strict` is partial in five places" | 3 `error` calls (`:216` `uncons`, `:225` `unsnoc`, `:330` `adjust`) and 7 partial `Map.!` (`:256`, `:264`, and the five `Foldable` methods at `:408,410,412,414,416`) — 10 expressions across 8 functions | `libs/cardano-data/src/Data/OMap/Strict.hs` | "partial in eight functions — three `error` calls (`:216`, `:225`, `:330`) and seven `Map.!` lookups (`:256`, `:264`, `:408`, `:410`, `:412`, `:414`, `:416`)" |
| 17 | "`Alonzo/BlockBody/Internal.hs:281-288`" for `alignedValidFlags` | 282-289 | `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:282-289` | `…/BlockBody/Internal.hs:282-289` |
| 21 | "Existing catalogue entry: NONE (catalogue 09 covers nonce composition, not this branch)" | `PRA-15` is *exactly* this branch, including the `Word64` overflow, and it has a vector; `THREAT-INDEX.md` class 2 lists it | `conformance/catalogue/09-praos-vrf-nonces-opcert.md:525` | "Existing catalogue entry: **duplicates PRA-15**, which already states both the predicate and the `(+*)` overflow. New part: `UpdnPredicateFailure` has no constructors, and `(-*)` computes an absolute difference." |
| 23 | "an invariant that changed in `cardano-base` 2.2.1.0" (title, and repeated in the body and in `CATALOGUE.md`) | The derive-and-compare shape landed in commit `1a21d864` ("Add VRF support for the SPO polling use case"); the cabal version at that commit was `2.2.0.0` and the first tag containing it is `cardano-crypto-class-2.2.0.0`. The 2.2.1.0 changelog entry is a `NoThunks` constraint on `UnsoundPureSignKeyKES` | `cardano-base` `cardano-crypto-class/CHANGELOG.md:12-14`; `git tag --contains 1a21d864` | "…an invariant that changed in `cardano-crypto-class` **2.2.0.0** (commit `1a21d864`)" |
| 23 | "`cardano-protocol` and `cardano-protocol-tpraos` both require `cardano-crypto-class >= 2.5 && < 2.6` … I verified `verifyCertified` in the local `cardano-base` 2.2.2.0 checkout" | Those two statements are inconsistent: the working tree is 2.2.2.0, which is **not** in `[2.5, 2.6)`. I re-verified at tag `cardano-crypto-class-2.5.1.0` and the property holds: `verifyCertified … case verifyVRF … of Nothing -> False; Just output -> output == certifiedOutput` | `cardano-base` @ `cardano-crypto-class-2.5.1.0`, `cardano-crypto-class/src/Cardano/Crypto/VRF/Class.hs:366-369` | "…I verified `verifyCertified` at tag `cardano-crypto-class-2.5.1.0`, which is what the cabal bound `>= 2.5 && < 2.6` resolves to (`VRF/Class.hs:366-369`); the local working tree is 2.2.2.0 and is *not* the resolved version." |
| 23 | "`assertBoundedNatural` … `BlockHeader.hs:319-323`" | 319-324 is the type signature; the quoted body is 325-328 | `libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:325-328` | `…/BlockHeader.hs:325-328` |
| 23 | "the `vrfChecks`-before-`checkLeaderValue` ordering in `…/Overlay.hs:203-209`" | 203-209 is the pool-distr lookup and VRF-key-hash check; the ordering is `vrfChecks` at `:211` and `checkLeaderValue` at `:213` | `libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:211-214` | `…/Rules/Overlay.hs:211-214` |
| 23 | "`OutputVRF`'s `FromCBOR` derives straight from `ByteString`" | At the resolved version it is `newtype OutputVRF v = OutputVRF { getOutputVRFByteArray :: ByteArray }` with `deriving (…, ToCBOR, FromCBOR)` | `cardano-base` @ 2.5.1.0, `cardano-crypto-class/src/Cardano/Crypto/VRF/Class.hs:253-254` | "…derives straight from `ByteArray`" (the substance — no length check — is unchanged) |
| 28 | "`Alonzo/TxBody.hs:552-559`" and "the `Map` instance at `:573-578`" | `Set` instance is 550-558; `Map` instance is 569-577 | `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxBody.hs:550-558`, `:569-577` | as given |
| 31 | "The same shape appears in the Conway and Dijkstra translators." | Correct, but the message string differs, which matters for anyone grepping: Alonzo says `"Impossible: All certificates should have been accounted for"`, Conway and Dijkstra say `"Impossible: All TxCerts should have been accounted for"` | `eras/alonzo/impl/…/Plutus/TxInfo.hs:392`; `eras/conway/impl/…/TxInfo.hs:625`; `eras/dijkstra/impl/…/TxInfo.hs:574` | quote all three lines with their exact strings |
| 31 | "**UNVERIFIED** as reachable — I did not enumerate every `ConwayTxCert` tag against the translator's cases. What would settle it: a certificate tag that `DecCBOR (TxCert era)` accepts and that no branch … matches" | Settled: no such tag. The Alonzo site is closed **by type** — `transTxCert :: (ShelleyEraTxCert era, AtMostEra "Babbage" era) => …`, and `ShelleyTxCert` has exactly four constructors, all covered. The Conway V3 `transTxCert` enumerates all 13 `ConwayTxCert` pattern synonyms | `eras/alonzo/impl/…/Plutus/TxInfo.hs:384`; `eras/shelley/impl/…/TxCert.hs:393-398`; `eras/conway/impl/…/TxInfo.hs:590-625` | "Not reachable. The Alonzo translator carries an `AtMostEra \"Babbage\"` constraint and `ShelleyTxCert` is a closed four-constructor type, so its fall-through is dead code; the Conway/Dijkstra V3 translators enumerate every accepted tag. It remains a conformance requirement because the two sets must stay in lockstep." |
| 31 | "an `error` there is an uncaught exception, not a `TranslationError` predicate failure — even though the surrounding machinery has a perfectly good `BadTranslation` channel" | True for the **V3** path. The **V1/V2** sibling *does* use that channel: `transTxCertV1V2 … \| otherwise -> Left $ inject $ CertificateNotSupported txCert` | `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:406-413` (Dijkstra: `TxInfo.hs:364-385`) | add: "The V1/V2 translator on the same certificate returns `Left (CertificateNotSupported txCert)` — a clean `ContextError`. The two languages therefore behave differently on the same input, and both must be reproduced." |

---

## Refutations

### `ADV-L-22`(a) — `pvMinor` is not a `Natural`; it is a range-checked `Word32`

**Claim.** *"`pvMinor :: Natural` goes through `decodeNatural` → `decodeInteger`, which accepts CBOR
bignums of arbitrary byte length."* Test vector: *"a header with `pvMinor` encoded as
`c2 49 01 00 00 00 00 00 00 00 00` (bignum 2^64) … Required behaviour: decode successfully."*

**Proof.**

```
libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:212
  data ProtVer = ProtVer {pvMajor :: !Version, pvMinor :: !Word32}
libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:166-167
  instance DecCBOR Word32 where
    decCBOR = decodeWord32
```

`decodeWord32` rejects negatives, bignum tags and any value ≥ 2^32. The change is recorded in
`cardano-ledger` commit `873cab0739 "Switch minor protocol version to Word32"`, which predates the
pinned `a8202cd7f3`.

**Consequences for the sweep.** The test vector must be inverted — `c2 49 …` is a **decode
failure**, not an acceptance. The Java trap paragraph is wrong in the same direction: the correct
guidance is *read `pvMinor` as an unsigned 32-bit integer and reject anything wider*, not "Haskell
stores an arbitrary `BigInteger`". Sub-claims (b) and (c) are unaffected and stand; (c) is in fact
understated (see above). The `pvMajor` range `[0, 13]` is correct — `type MaxVersion = 13`,
`type MinVersion = 0` at `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:59,63`,
enforced by `mkVersion32` at `:111-127`.

### `ADV-L-11` — the underflow is not reachable, and the invariant is maintained by construction

The sweep marks reachability UNVERIFIED and asks for "a path that increments
`vsNumDormantEpochsL` more than once per epoch, or that decreases `currentEpoch`". There is
none, and the invariant is not merely unasserted — it is structural:

- `numDormantEpochs` starts at `EpochNo 0`;
- it is `succ`-ed at most **once per epoch boundary**, in EPOCH
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:201-205`);
- it is **reset to 0** by any transaction carrying a proposal
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:327`,
  `vsNumDormantEpochsL .~ EpochNo 0`).

So `numDormantEpochs ≤ (epochs since the Conway hard fork) ≤ currentEpoch`, and since
`ppDRepActivity ≥ 0`, `(currentEpoch + ppDRepActivity) − numDormantEpochs ≥ 0` always.
`addEpochInterval` is confirmed safe — it widens `Word32 → Word64` before adding
(`cardano-slotting`, `Cardano/Slotting/Slot.hs:140-141`), exactly as the sweep says.

This is a code-hygiene issue, not an attack surface. And it is already recorded: `GOV-58`
(`conformance/catalogue/04-conway-governance.md:2044`) states the same `Word64` requirement, gives
the same "must yield 18446744073709551612, not 0 and not an exception" test, **already has a
vector**, and `THREAT-INDEX.md` class 4 carries it with the note "reachable only through
governance, so not cheap".

---

## Already covered

Eight findings say "Existing catalogue entry: NONE" and have one. Two more understate the overlap.

| ID | Duplicates / sharpens | Where |
|---|---|---|
| `ADV-L-01` | **`BND-25`** — "There is NO nesting-depth limit anywhere — not in `cborg`, not in the ledger; the practical ceiling is `maxTxSize`", CONSENSUS-CRITICAL, same `appliesTo` (metadata, Timelock/MultiSig, Plutus `Data`). Also `CDL-40` (Plutus `Data` depth as a stack-overflow surface) and `SCR-49` (native-script depth in the *evaluator*, already in `THREAT-INDEX` classes 2 and 3 with a vector) | `catalogue/18-decoder-boundaries.md:1075`; `catalogue/15-cddl-vs-code.md:1819`; `THREAT-INDEX.md` |
| `ADV-L-03` | **`CDL-04`** — same mechanism, same evidence, same decode/reduce/bound ordering, CONSENSUS-CRITICAL, dated the same day. `CDL-04`'s vector is cheaper (`a10ad81e822021`, a `protocol_param_update` key 10) than a pool registration, which additionally costs a 500 ADA deposit unless the pool already exists | `catalogue/15-cddl-vs-code.md:189` |
| `ADV-L-06` | **`CBOR-50`**, which `THREAT-INDEX.md` explicitly classifies as *not* attack surface ("`decodeVector` has no callers in the ledger"; `appliesTo` = "no ledger wire type — general implementation guidance only") | `THREAT-INDEX.md`, "Not reachable because the code path does not exist" |
| `ADV-L-07` | **`CBOR-30`** ("Chunked bytestrings are accepted only from PV 12 in ordinary fields — but at *every* version inside `Metadatum`") and **`CBOR-92`**. Both are in `THREAT-INDEX` class 1a. The genuinely new part is the split-code-point case and the `new String(bytes, UTF_8)` U+FFFD substitution | `THREAT-INDEX.md` class 1a; `catalogue/01-cbor-serialisation.md` |
| `ADV-L-09` | **`GOV-50`** ("`ppuWellFormed` — the 'no zero' list, and its two protocol-version-gated clauses") and `catalogue/08-era-translation-hardfork.md:709`, which quotes the `nOpt` clause verbatim. `THREAT-INDEX.md` already grades `GOV-50` "reachable but the attacker pays more than we do" | `catalogue/04-conway-governance.md:1799`; `catalogue/08-era-translation-hardfork.md:709` |
| `ADV-L-10` | The state effect is catalogued: "Unregistering also clears `dRepDelegationAccountStateL` for every account in `drepDelegs`". The cost framing is new; the mechanism is not | `catalogue/04-conway-governance.md:1364` |
| `ADV-L-11` | **`GOV-58`** — verbatim the same requirement, with a vector; `THREAT-INDEX.md` class 4 | `catalogue/04-conway-governance.md:2044` |
| `ADV-L-14` | `indexedGovProps`/`enumerateProps` are quoted verbatim in catalogue 04; the `Word16` width of `GovActionIx` is in the decoder-boundary width table | `catalogue/04-conway-governance.md:660-676`; `catalogue/18-decoder-boundaries.md:2262` |
| `ADV-L-15` | Both functions, both guards and the `Set.null` short-circuit are already written up | `catalogue/04-conway-governance.md:1483,1518,1577-1584`; `catalogue/06-utxo-witness-rules.md:2329-2349` |
| `ADV-L-21` | **`PRA-15`** — "Candidate-nonce freeze predicate is `slot + W < firstSlotNextEpoch` (strict `<`)", plus the `THREAT-INDEX` class-2 row "`(+*)` is plain `Word64` addition, so `slot + W` overflows for a header with an absurd slot". Has a vector | `catalogue/09-praos-vrf-nonces-opcert.md:525`; `THREAT-INDEX.md` class 2 |

Correctly self-declared as overlapping (no complaint, recorded for completeness):
`ADV-L-17` → `CBOR-18` (a `THREAT-INDEX` "three to read first" entry, with a vector);
`ADV-L-27` → `SCR-16` (`THREAT-INDEX` classes 3 and 4, with a vector — the new half is the
`txscriptfee` multiplication and the ordering argument);
`ADV-L-13` → `FEE-34`; `ADV-L-08` → `FEE-09`/`FEE-53`.

One uncited neighbour: **`ADV-L-20`** cites `ADR-38` but not **`PRA-23`**
(`THREAT-INDEX.md` class 5), which states the same KES window `c0 <= kp < c0 + maxKESEvo` and
warns about the upper comparison. The `Word` overflow is genuinely new; the window is not.

`ADV-L-23` is the sweep's one unambiguously novel high-value finding, and it lands precisely where
`THREAT-INDEX.md` says the catalogue has a hole: *"There is no equivalent finding for the VRF
verifier's acceptance set… A malleable-input analysis of the libsodium VRF fork — which* is *a
fork, unlike Ed25519 — has not been done."*

---

## Gaps

Attack surface this sweep does not touch. Grepping the sweep: `VotingProcedures` 0 hits,
`SNAP` 0, `POOLREAP` 0, `AuxDataHash` 0, `collateral` 2.

1. **Epoch-boundary work driven by attacker-created state.** `ADV-L-10` and `ADV-L-15` look at
   DReps. Nothing looks at stake credentials or pools, where the same argument is much stronger:
   SNAP/POOLREAP/RUPD are O(registered accounts) *every epoch, forever*, and the 2 ADA key deposit
   is fully refundable. Certificates batch ~230–490 per transaction, so the setup is two orders of
   magnitude cheaper than `ADV-L-10`'s prose suggests.
2. **`VotingProcedures`.** A nested `Map Voter (Map GovActionId VotingProcedure)` on the wire,
   uncapped in both dimensions, feeding GOV's vote processing. `ADV-L-14` notes votes are uncapped
   and then drops the thread.
3. **Collateral.** `collateralReturn` / `totalCollateral` arithmetic, `maxCollateralInputs`, and
   the phase-2 collateral-consumption path are absent. `FEE-22`/`FEE-23`/`FEE-43` exist, but no
   adversarial pass over them.
4. **The auxiliary-data hash.** `ADV-L-01` decodes metadata; nothing checks the
   `auxiliary_data_hash` ↔ segment correspondence or the "absent vs present-but-empty" cases.
5. **Dijkstra's new surface.** The sweep mentions Dijkstra 11 times, always as "the era where the
   rules get stricter". `SubUtxow`, the `subTransactions` `OMap`, `Guard` credentials,
   `DirectDeposits` and `AccountBalanceIntervals` are new peer-reachable structures with no
   adversarial reading at all. (I did check one thing: `DijkstraSubTxBodyRaw` has no
   `subTransactions` field of its own — `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:194-212`
   — so sub-transactions do **not** nest, and `ADV-L-01`/`ADV-L-12` are not compounded by them.)
6. **Container-level acceptance rules**, which `THREAT-INDEX.md` names as an open gap via `ADR-54`:
   whether a duplicate-key `withdrawals` map is rejected, last-wins, or version-gated is still
   unanswered, and the same question is open for several other `Map`-shaped body fields.
7. **KES verification's acceptance set.** `ADV-L-23` fills the VRF half of the gap
   `THREAT-INDEX.md` names; the KES half ("no equivalent finding … beyond the period bound") is
   still open, and `ADV-L-20`/`ADV-L-22`(c) circle it without addressing it.
8. **The Plutus evaluator.** Out of scope for the catalogue and out of scope here; the sweep does
   not say so, and a reader could take the sweep's coverage of `ExUnits` and cost models for
   coverage of script execution. It is not.

---

## UNVERIFIABLE

- **`ADV-L-18`, and the reachability half of `ADV-L-21`.** Both hinge on whether a peer can get a
  slot past consensus's future-slot check that is outside the current `EpochInfo` summary range.
  That bound lives in `ouroboros-consensus`, which is in **neither** ground-truth repository
  supplied for this review (`cardano-ledger`, `cardano-base`). I searched both to full depth for
  the gate and did not find it; the sweep's UNVERIFIED grading is the correct one and I cannot
  improve on it here. **This caveat is load-bearing: `ADV-L-18` and `ADV-L-21` are graded on
  mechanism only, and a third repository is required to close them.**
  A related scoping caveat that *is* settleable and the sweep omits: `OVERLAY`, `UPDN`, `OCERT`
  and the `BHBody` type all live in `libs/cardano-protocol-tpraos` / `libs/cardano-protocol`'s
  TPraos tree, which is the **Shelley–Alonzo** protocol. Babbage+ mainnet runs Praos, whose rules
  are in `ouroboros-consensus`. So `ADV-L-18` (the UPDN/OVERLAY sites), `ADV-L-20`, `ADV-L-21` and
  `ADV-L-22`(a)/(c)-on-`BHBody` are **historical-replay** surface, not live surface. `ADV-L-23`
  is the exception: `verifyCertified` and `checkLeaderNatValue` are shared, and
  `Cardano/Protocol/Praos/BlockHeader.hs` is in this repo, so it applies to both.
- **`ADV-L-16`** — I could not construct a transaction that breaks the `Proposals` forest
  invariant either. The five `assert False` sites are real and correctly counted
  (`Proposals.hs:281,458,476,480,539`); the release-build semantics (silent fallback) is a genuine
  conformance requirement regardless.
- **`ADV-L-29`'s amplification factor and `ADV-L-30`'s realised cost.** Both are marked UNVERIFIED
  in place with the right reasons; I confirm the structural halves
  (`CostModels.hs:114` strict `cmEvalCtx`; `Evaluate.hs:146-149` both `ScriptFailure` fields
  non-strict) and cannot measure either without building and running the node.
- **`cborg`'s own decoder.** Only compiled artifacts are present locally, so "cborg carries no
  depth limit" (`ADV-L-01`) is strongly indicated — neither `deserialiseIncremental` nor
  `decodeTerm` takes a limit argument, and the catalogue's `BND-25` reports a source grep — but I
  did not read cborg's source in this review.

---

## What actually changes how the Java node is written

Ranked by consequence, after the corrections above:

1. **`ADV-L-23`** — derive `beta` from the VRF proof and compare it bytewise to the header's
   claimed output. IETF draft-03's `ECVRF_verify` returns a validity bit over `(pk, alpha, pi)`
   only; a Java verifier written faithfully to that reading reproduces the pre-2.2.0.0 bug and
   accepts attacker-chosen nonce contributions and leader values. Verified at the version the tree
   resolves.
2. **`ADV-L-03`** — decode tag-30 rationals as arbitrary precision, reject `d == 0`, reduce and
   move the sign, *then* bound-check against `[0, 2^64−1]`. Any other order rejects a valid pool
   registration. Already `CDL-04`; the two agree, which is the best possible outcome for it.
3. **`ADV-L-04`** — verify **every** supplied vkey and bootstrap witness, not only the needed
   ones. This is the optimisation a reimplementer reaches for first and it is wrong in the
   accepting direction.

`ADV-L-28` (three bytes, `(int) 0xFFFFFFFF == -1`) is a close fourth and is the cheapest crash in
the file. `ADV-L-25` (`chainChecks` is not an STS rule and the ledger never calls it) is the one
architectural omission a rule-by-rule port would silently inherit.
