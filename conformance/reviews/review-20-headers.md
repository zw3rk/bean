# Review — `catalogue/20-header-block-boundaries.md`

Adversarial review, first pass on this file. Every claim below was checked by reading source in
the two read-only trees at the commits recorded here; nothing was taken from the catalogue's own
citations without re-opening the file.

**Trees searched, and to what depth**

| Tree | Path | Commit |
|---|---|---|
| `ol/` | `/Users/angerman/Projects/iohk/ouroboros-consensus` | `0ce94ef215312633d44d049ea1a7e30eb4b3deb6` (2026-09-01) |
| `cl/` | `/Users/angerman/Projects/iohk/cardano-ledger` | `a8202cd7f36e7be1029a581c21c75ed85ecabc55` (2026-09-02) |
| `cn/` (undeclared in the file's prefix legend) | `/Users/angerman/Projects/iohk/cardano-node` | working tree, branch `master` |

`ouroboros-network` is **not** checked out anywhere under `/Users/angerman/Projects/iohk` (I listed
that directory in full; there is no `ouroboros-network` entry, and `ouroboros-consensus/cabal.project`
consumes it as a Hackage/CHaP package, not a `source-repository-package`). Every claim that lands in
the mini-protocol codec or the BlockFetch client proper is therefore genuinely unsettleable here, and
is listed under UNVERIFIABLE rather than guessed at.

---

## Verdict summary

| Verdict | Count | Ids |
|---|---|---|
| Total findings | 28 | HDR-01 … HDR-28 |
| **CONFIRMED** | 19 | HDR-01, HDR-03, HDR-07, HDR-08, HDR-09, HDR-10, HDR-11, HDR-12, HDR-13, HDR-15, HDR-17, HDR-18, HDR-19, HDR-20, HDR-22, HDR-25, HDR-26, HDR-27, HDR-28 |
| **CORRECTED** | 9 | HDR-02, HDR-04, HDR-05, HDR-06, HDR-14, HDR-16, HDR-21, HDR-23, HDR-24 |
| **REFUTED** | 0 whole findings; 3 sub-claims | HDR-02 bullet 3 (duplicate `isValid`), HDR-24 (Dijkstra "really re-serialises"), HDR-06 ("never rejected") |
| **UNVERIFIABLE** | 0 whole findings; 4 sub-claims | HDR-01 (codec/connection consequence), HDR-19 (BlockFetch disconnect), boundary 24 (`taylorExpCmp` bisection), boundary 38 (trailing bytes) |

Separately, the **Summary section** carries three errors of its own that are not attributable to any
single finding (pipeline stage 2, stage 4, and the failure-ordering paragraph) and the boundary table
carries two (rows 19 and 37). Those are in Corrections.

The file's `file:line` discipline is unusually good. Of ~60 distinct citations I re-opened, **51 land
exactly** on the quoted construct. The failures are all ±1–3 lines on a range endpoint, with two
exceptions worth fixing (HDR-03's slice range, Conway's `transitionRules` line).

---

## Pipeline verification

I re-derived the whole order from source rather than checking the file's version against itself.
Result: **the order is right in every stage; two stages are missing a rejecting exit, and one stage
is missing an intermediate step.** Details per stage.

### Stage 0 — wire decode

Order inside the block-body decoder, Alonzo+ (`cl/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs`):

| # | Step | `file:line` |
|---|---|---|
| 0a | outer `decodeRecordNamed "Block" (const 5)` | `Alonzo/Block.hs:42` (Shelley `:42` `const 4`; Dijkstra `Block.hs:39` `const 2`) |
| 0b | `withSlice decCBOR` — bodies | `Alonzo/BlockBody/Internal.hs:223` |
| 0c | `withSlice decCBOR` — wits | `:224` |
| 0d | `withSlice (decCBOR >>= auxDataSeqDecoder bodiesLength)` → **aux-data range** | `:228-230`, predicate at `Shelley/BlockBody/Internal.hs:230-238` |
| 0e | `withSlice decCBOR` — isValid | `:232` |
| 0f | `unless (bodiesLength == witsLength)` | `:234-240` (Shelley `:265-273`) |
| 0g | `unless (all inRange isValIdxs)` | `:241-246` |

Agrees with HDR-02's stated order (aux-data range **before** the count check, isValid range last).
Confirmed by reading, not inferred: `auxDataSeqDecoder` is invoked inside the `withSlice` at `:228`,
which is sequenced before the `unless` at `:234`.

### Stage 1 — ChainSync `rollForward`

`ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1489-1520`:

| # | Step | `file:line` | Can reject? |
|---|---|---|---|
| 1 | `recordHeaderArrival hdr` | `:1491` | no |
| 1b | `arrivalTime <- getMonotonicTime` (metrics only, `:1520`) | `:1492` | no |
| 2 | `checkKnownInvalid` | `:1496`, body `:1658-1663`, **scrutinee `:1684-1687`** | disconnect `InvalidBlock` |
| 3 | `Jumping.jgOnRollForward`; `setLatestSlot` | `:1498-1499` | no |
| 4a | `checkArrivalTime` → `judgeHeaderArrival`; `PastHorizon` ⇒ `Nothing` ⇒ **STM retry** | `:1720`, `:1789-1794`; retry `:1815-1817` | blocks — **or `CandidateTooSparse`** |
| 4b | `handleHeaderArrival` — clock skew, then `threadDelay` | `InFutureCheck.hs:154-175`; disconnect `Client.hs:1775` | disconnect `InFutureHeaderExceedsClockSkew` |
| 4c | `projectLedgerView` → `OutsideForecastRange ⇒ Nothing` ⇒ **STM retry** | `:1861-1880`; retry `:1815-1817` | blocks — **or `CandidateTooSparse`** |
| 5 | `checkValid` → `HeaderStateHistory.validateHeader` | `:1513`, `:1919-1926` | disconnect `HeaderError` |
| 5a | *(missing from the file)* `tickHeaderState` before validation | `HeaderStateHistory.hs:237-247` | no |
| 6 | `checkLoP` | `:1514`, `:1980-…` | disconnect `EmptyBucket` |

**Disagreement 1 (major).** HDR-04 step 2 and Summary stage 2 both say the check is on
`getIsInvalidBlock (headerHash hdr)`. That is only the `DiffusionPipeliningOff` branch:

```haskell
-- Client.hs:1682-1687
  -- When pipelining, the tip of the candidate is forgiven for being an
  -- invalid block, but not if it extends any invalid blocks.
  scrutinee = case getDiffusionPipeliningSupport of
    DiffusionPipeliningOff -> BlockHash (headerHash hdr)
    -- Disconnect if the parent block of `hdr` is known to be invalid.
    DiffusionPipeliningOn -> headerPrevHash hdr
```

and a real node is **hard-wired** to `DiffusionPipeliningOn` — it is not configurable:
`ol/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node.hs:598`
passes the literal `DiffusionPipeliningOn` into `mkNodeKernelArgs`. So in the shipping node this step
looks at the header's **parent** hash. HDR-04's test vector is wrong as written.

**Disagreement 2 (major).** Steps 4a and 4c do not only block. `readLedgerStateHelper` runs
`checkPreferTheirsOverOurs` *before* `retry`:

```haskell
-- Client.hs:1814-1817
        case prj lst of
          Nothing -> do
            checkPreferTheirsOverOurs kis'
            retry
```

and `checkPreferTheirsOverOurs` (`:1834-1856`) throws `CandidateTooSparse` when their fragment is not
preferable to ours, with the in-source comment at `:1831-1833`: *"this means that we will disconnect
from peers who offer us a chain containing a slot gap larger than a forecast window."* So "the peer is
not disconnected … it is never rejected" (HDR-06) is false in general. See Corrections.

**Disagreement 3 (minor).** Step 5a (`tickHeaderState`) is absent from both HDR-04 and the Summary.
It is where the epoch-nonce rotation of HDR-27 happens on the header-only path.

**Disagreement 4 (minor).** HDR-04's title says "three of its five steps"; the body lists six steps,
of which four can terminate the connection (2, 4, 5, 6). Internally inconsistent.

Everything else in stage 1 — the relative order, the blocking semantics, `NoLongerIntersects`
restarting intersection finding, `pauseBucket` around `checkTime` — holds.

### Stage 2 — `validateEnvelope`

`ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:377-389`,
a plain `Except`, so first-failure-wins:

| # | Failure | `file:line` |
|---|---|---|
| 1 | `UnexpectedBlockNo` (`==`, default `succ` at `:324`, `Origin` → `expectedFirstBlockNo` `:421`) | `:378-380` |
| 2 | `UnexpectedSlotNo` (`>=`, default `succ` at `:342`, `Origin` → `SlotNo 0` `:331`) | `:381-383` |
| 3 | `UnexpectedPrevHash` (constructor match at `:395-397`) | `:384-386` |
| 4 | `CheckpointMismatch` (keyed on `blockNo`, compared on `headerHash`) | `:387`, `validateIfCheckpoint :429-…` |
| 5 | `OtherHeaderEnvelopeError` = `additionalEnvelopeChecks` | `:388-389` |
| 5a | HFC era match → `HardForkEnvelopeErrWrongEra` | `HardFork/Combinator/Ledger.hs:375-385` |
| 5b | per-era `envelopeChecks` (Shelley delegation `Shelley/Ledger/Ledger.hs:751-752`) | — |
| 5b-i | `ObsoleteNode` (`<=`) | `Shelley/Protocol/EnvelopeChecks.hs:83-85` |
| 5b-ii | `HeaderSizeTooLarge` (`<=`) | `:86-88` |
| 5b-iii | `BlockSizeTooLarge` (`<=`) | `:89-91` |

**No disagreement.** Order, inclusivity and masking are exactly as the file states, and every cited
line lands. Agrees with PRA-32 and SEL-20.

### Stage 3 — `updateChainDepState`

`HeaderValidation.hs:521-535` runs envelope then protocol on the ChainSync path — confirmed.

**Praos** (`ol/ouroboros-consensus-protocol/.../Protocol/Praos.hs:479-497`):
`validateKESSignature` (`:489`) → `validateVRFSignature` (`:492`) → `reupdateChainDepState` (`:494`).
Inside `doValidateKESSignature` (`:634-671`): `c0 <= kp` → `kp < c0+maxKESEvo` → DSIGN → KES →
`currentIssueNo` → `m <= n` → `n <= m+1`. Inside `doValidateVRFSignature` (`:584-600`): pool lookup →
VRF key match → proof → leader value. Short-circuiting is real, and worth pinning: `?!` here is
**not** the STS operator, it is a locally-defined `Bool -> e -> Except e ()` at `Praos.hs:792` (and
`?!:` at `:797`). The file never says this; a reader who recognises `?!` from `small-steps` will draw
the wrong conclusion.

**TPraos**: `PRTCL` (`cl/libs/cardano-protocol-tpraos/.../Rules/Prtcl.hs:154-180`) runs `UPDN`
(`:165-171`) then `OVERLAY` (`:172-174`); `OVERLAY` (`Rules/Overlay.hs:263-282`) branches on the
schedule and then runs `OCERT` as a **sub-transition** at `:282`. `UPDN` genuinely cannot fail —
`data UpdnPredicateFailure c` at `Rules/Updn.hs:32` has no constructors.

**Disagreement 5 (minor, Summary only).** Summary stage 4 writes the TPraos chain as
`UPDN → OVERLAY → OCERT`, which reads as three siblings. `OCERT` is nested *inside* `OVERLAY`, and
that nesting is exactly what produces the ordering in HDR-14. HDR-14's own body gets it right.

**Disagreement 6 (major).** Both HDR-14 and the Summary assign Alonzo to Praos. It is TPraos —
see Refutations.

### Stage 4 — BlockFetch delivery

`blockMatchesHeader` at `ol/ouroboros-consensus-cardano/src/shelley/.../Ledger/Block.hs:220-226`,
wired into `BlockFetchConsensusInterface` at `MiniProtocol/BlockFetch/ClientInterface.hs:161-162`.
`verifyBlockIntegrity` at `Ledger/Integrity.hs:20-22`, wired only into
`immCheckIntegrity` / `volCheckIntegrity` at `Storage/ChainDB/Impl/Args.hs:203,211`. No disagreement.

### Stage 5 — ChainDB admission

`Storage/ChainDB/Impl/ChainSel.hs:414-452`, guards in order: `olderThanImmTip` (`:428`, definition
`:574-581`, anchor `:423`) → `isMember` (`:431`) → `cdbInvalid` (`:434`, punish `:440-443`) →
`putBlock` + `chainSelectionForBlock` (`:446-452`). No disagreement.

### Stage 6 — block application

`Ledger/Extended.hs:189-202`. Ledger first (`:190-196`), header second (`:197-202`). Confirmed;
see HDR-21 under Corrections for the consequence half.

Inside the ledger arm, BBODY per era:

| Era | Rule | Order | `file:line` |
|---|---|---|---|
| Shelley–Mary | `bbodyTransition` | size → hash → LEDGERS | `cl/eras/shelley/impl/.../Rules/Bbody.hs:229-249` |
| Alonzo–Babbage | `alonzoBbodyTransition` | size → hash → LEDGERS → `TooManyExUnits` | `cl/eras/alonzo/impl/.../Rules/Bbody.hs:195-223`; Babbage reuses it via `Babbage/Era.hs:84` |
| Conway | `conwayBbodyTransition >> alonzoBbodyTransition` | `HeaderProtVerTooHigh` → `BodyRefScriptsSizeTooBig` → size → hash → LEDGERS → `TooManyExUnits` | `cl/eras/conway/impl/.../Rules/Bbody.hs:276`, `:293-324` |
| **Dijkstra** | `dijkstraBbodyTransition` (its **own** rule) | size → hash → LEDGERS → `TooManyExUnits` → `BodyRefScriptsSizeTooBig` → **`PerasCertValidationFailed`** | `cl/eras/dijkstra/impl/.../Rules/Bbody.hs:321`, `:344-380` |

**Disagreement 7 (major).** The file groups "Conway–Dijkstra" and gives them one order. Dijkstra has
a different rule, a different order, no `HeaderProtVerTooHigh` at all — `conwayToDijkstraBbodyPredFailure`
at `Bbody.hs:391` says `error "Impossible: HeaderProtVerTooHigh cannot be triggered in Dijkstra era"` —
and an extra Peras-certificate predicate the file never mentions.

### Stage 7 — chain selection

Out of this file's scope by construction; the cross-references to SEL-01…SEL-13 / SEL-54 / SEL-55 /
SEL-65 are consistent with what file 10 records. Not re-derived.

---

## Boundary verification

Every row of the 38-row table, with the two straddling values recomputed from source.

| # | Boundary | Straddle (accept / reject) | My recomputation | Verdict |
|---|---|---|---|---|
| 1 | Block array arity | `85 …` / `84 …` (Alonzo) | `Alonzo/Block.hs:42` `const 5`; Shelley/Allegra/Mary `const 4` (`Shelley/Block.hs:42`, `Allegra/BlockBody.hs:58`, `Mary/BlockBody.hs:58`); Babbage/Conway `const 5`; Dijkstra `const 2` | agree |
| 2 | Aux-data index | `k = bodiesLength-1` / `k = bodiesLength`; and `{}` / `{0:…}` at `bodiesLength = 0` | `inRange x = (0 <= x) && (x <= bodiesLength-1)`, `Shelley/BlockBody/Internal.hs:238`. At 0 bodies the range is `0..-1` = empty | agree |
| 3 | Bodies vs witnesses | `2/2` / `2/3` | `:265-273` exact `==` | agree |
| 4 | Actual body size | n/a | `Σ len(slices)`; Dijkstra `len(memoised body bytes)` — see row 33 note | agree (with HDR-24 correction) |
| 5 | Clock skew | `t-2.000000000000` / `t-2.000000000001` | `tooEarly = 2 < negate(-2) = 2` → `False` (accept); `2 < 2.000000000001` → `True` (reject). `NominalDiffTime` is picosecond-resolution, so 1e-12 is representable | agree |
| 6 | Forecast horizon | `s+129600` / `s+129601` | `maxFor = s+1+129600 = s+129601`; `for < maxFor` ⇒ `s+129600` OK, `s+129601` outside. `stabilityWindow = ceiling(3k/f) = 129600` (`cl/eras/shelley/impl/.../StabilityWindow.hs:18`) | agree on the bound; **disagree on the disposition** (row says "blocks, does not reject") |
| 7 | Block number | `101` / `102` and `100`, tip `BlockNo 100` | `expectedBlockNo = succ 100 = 101`, `==` | agree |
| 8 | Slot number | `501` (and `900`) / `500`, tip `SlotNo 500` | `expectedSlotNo = succ 500 = 501`, `>=` | agree |
| 9 | Prev hash at genesis | `f6` / 32×`00` at `Origin` | `checkPrevHash' Origin GenesisHash = True`; `checkPrevHash' _ _ = False` (`:395-397`) | agree |
| 10 | Checkpoint | in-map blockNo / out-of-map | `Map.lookup (blockNo hdr)`, `whenJust` | agree |
| 11 | Header size | `maxBHSize = 996` / `995`, header 996 B | golden `Header_Shelley` is `82 01 d8 18 59 03 e4 …`, `0x03e4 = 996` inner bytes in a 1003-byte file. `996 <= 996` accept; `996 <= 995` reject | agree |
| 12 | Declared body size | `90112` / `90113` | `ehvBodySize <= ccMaxBBSize`, `EnvelopeChecks.hs:89` | agree |
| 13 | Actual vs declared | `3`/`4` (Shelley empty), `4`/`5` (Alonzo empty) | `actualSize == sizeInBlockHeader`, `Bbody.hs:261-273`; `mismatchSupplied = actualSize`, `mismatchExpected = declared` — the file's `Mismatch {supplied = 3, expected = 4}` is the right way round | agree |
| 14 | Obsolete node | `11` / `12` at `maxpv = 11` | `ehvProtVer <= maxpv`, `:83`; `maxpv` from `Cardano/Node.hs:673-674` ← `cardano-node/.../Protocol/Cardano.hs:192-194` | agree |
| 15 | Conway header protver | `curMajor+1` / `curMajor+2` | `guard (bhProtVerMajor > nextProtVerMajor)` with `nextProtVerMajor = succ curProtVerMajor` (`Conway/Rules/Bbody.hs:302-313`) | agree on the predicate; the gate is `netId == Mainnet **or** curProtVerMajor >= 12` (`:318`), not network alone |
| 16 | KES window start | `kp = c0` / `kp = c0-1` | `c0 <= kp`, `Praos.hs:636` / `OCert.hs:86` | agree |
| 17 | KES window end | slot `9331199` (`kp=71`) / slot `9331200` (`kp=72`), `c0=10`, `maxKESEvo=62` | `9331199 div 129600 = 71`; `71 < 72` accept. `9331200 div 129600 = 72`; `72 < 72` reject | agree |
| 18 | Counter lower | `n=6` / `n=4` at `m=5` | `m <= n`, `Praos.hs:652` | agree |
| 19 | Counter upper | `n=6` / `n=7` at `m=5` | `n <= m+1`, `Praos.hs:653`; absent from `OCert.hs:101-107` | agree on the predicate; **the era gate in the row's "(Praos only)" is misread downstream** — see Corrections |
| 20 | Unknown issuer counter | in `pd` → `Just 0` / absent → `Nothing` | `Praos.hs:664-671` | agree (TPraos also falls back for genesis delegates — `OCert.hs` `currentIssueNo`, per PRA-22; HDR-16 omits it, harmless given its "Applies to: Praos") |
| 21 | Pool in distribution | present / absent | `case Map.lookup hk pd of Nothing -> throwError $ VRFKeyUnknown hk`, `Praos.hs:585-586` — first statement of the function | agree |
| 22 | `sigma = 0` | rejecting | `x = -0*c = 0`; `taylorExpCmp 3 recip_q 0`: first iteration has `err' = 0`, `errorTerm = 0`, `acc' = 1`; guard `cmp >= acc' + errorTerm` is `recip_q >= 1`, always true ⇒ `ABOVE` ⇒ `False` (`NonIntegral.hs:197-209`, `BlockHeader.hs:389-392`) | agree |
| 23 | `f = 1` | `activeSlotVal f == maxBound` exactly | `BlockHeader.hs:381-388` | agree |
| 24 | `sigma = 1` exact threshold | — | requires running the Haskell at `FixedPoint` precision | **UNVERIFIED — honestly scoped, keep** |
| 25 | Overlay non-active slot | unconditional | `Just NonActiveSlot -> failBecause $ NotActiveSlotOVERLAY`, `Overlay.hs:266-267` | agree |
| 26 | Overlay active-slot leader value | not checked | `pbftVrfChecks` (`:228-236`) has no `checkLeaderValue`; `praosVrfChecks` (`:203-214`) does | agree |
| 27 | Epoch boundary | one rotation regardless of span | `isNewEpoch` (`Protocol/Ledger/Util.hs:29-42`) returns `Bool`; `if newEpoch then … else st` (`Praos.hs:457-469`) | agree |
| 28 | Hard-fork boundary | header era vs ledger-view era | `Match.matchNS hdr (State.tip hardForkView)`, `HardFork/Combinator/Ledger.hs:379`; the view's era advances via `oneForecast`'s `sno < boundSlot end` test at `:546-551` | agree |
| 29 | Byron EBB block number | repeats predecessor's | `(IsNotEBB, IsEBB) -> b`, `Byron/Ledger/HeaderValidation.hs:43-46` | agree |
| 30 | Byron EBB slot | `21600` / `21601` | `s mod epochSlots == 0`, `:68-69`; `21600 mod 21600 = 0`, `21601 mod 21600 = 1` | agree |
| 31 | Immutable-tip drop | `blockNo 1001` / `blockNo 1000` at anchor 1000 | `NotOrigin bNo <= immBlockNo`, `ChainSel.hs:579`, with the EBB escape at `:575-577` | agree |
| 32 | Empty body hash | n/a | `hashShelleySegWits` = `H(H(bodies) ‖ H(wits) ‖ H(md))` (`Shelley/BlockBody/Internal.hs:218-228`); `hashAlonzoSegWits` adds `H(isValid)` (`Alonzo/BlockBody/Internal.hs:197-202`) | agree |
| 33 | Empty body size | 3 / 4 | `80 80 a0` = 3; `80 80 a0 80` = 4 | agree; **Dijkstra unaddressed** — its body is one memoised CBOR value, so its empty-body size is `len(the received body bytes)` including its own array header |
| 34 | Max transactions per block | none | no count predicate in any BBODY rule read | agree |
| 35 | Same slot, same chain | rejected by row 8 | `hdrSlot >= tipSlot+1` | agree |
| 36 | Same slot, different chains | accepted | no slot-occupancy predicate in `HeaderValidation.hs:377-389`, `Praos.hs:479-497`, or `Bbody.hs:229-249`; counter state is chain-local (`Praos.hs:522-523`) | agree |
| 37 | Duplicate `isValid` indices | — | **settled by reading, contrary to the row** — see Refutations | **disagree with the UNVERIFIED framing** |
| 38 | Trailing bytes after a block | — | lives in `ouroboros-network`, absent from this machine | **UNVERIFIED — correctly scoped, keep** |

35 of 38 rows agree outright. Row 6 disagrees on disposition, row 33 is incomplete, row 37 is
mismarked. Rows 24 and 38 are honestly scoped and should stay `UNVERIFIED`.

---

## Failure-ordering verification

I worked four concrete multi-failure cases against the two accumulation mechanics in
`cl/libs/small-steps/src/Control/State/Transition/Extended.hs`:

```haskell
-- :703-708   a failing Predicate PREPENDS its (reversed) error list
    runClause (Predicate cond orElse val) =
      case vp of
        ValidateNone -> pure val
        _ -> case cond of
          Success x -> pure x
          Failure errs -> modify (first (map orElse (reverse (NE.toList errs)) <>)) >> pure val
-- :713-723   a SubTrans prepends the sub-list ONE AT A TIME, in that list's order
      traverse_ (\a -> modify (first (a :))) $ wrapFailed @sub @s <$> sfails
```

`?!` builds a single-element `Failure` (`:394-398`), so within one rule successive `?!` failures come
out reverse-chronological; `traverse_ … (a :)` over `[a1,a2,a3]` yields `[a3,a2,a1] <> acc`, so each
nesting level reverses the sub-rule's list once. No further reversal happens at the top:
`applySTSOptsEither` (`:598-608`) just splits the accumulator into a `NonEmpty` in place.

### Case A — TPraos `PRTCL`, one OVERLAY failure + one OCERT failure

Header in a non-overlay slot with `VRFLeaderValueTooBig` **and** a stale counter.

```
OCERT   acc = [CounterTooSmallOCERT m n]
OVERLAY acc = [VRFLeaderValueTooBig]                       -- Overlay.hs:265, ?!: id
              → [OcertFailure (CounterTooSmallOCERT), VRFLeaderValueTooBig]   -- SubTrans :282
PRTCL   acc = [OverlayFailure (VRFLeaderValueTooBig),
               OverlayFailure (OcertFailure (CounterTooSmallOCERT))]          -- SubTrans :173
```

**Matches HDR-14's worked example exactly.** VRF first. Note that this order is *chronological* —
the VRF check ran first and is listed first.

### Case B — TPraos `PRTCL`, three failures all inside OCERT

`c0 = 10`, `kp = 5`, bad KES signature, `m = 5`, `n = 4`.

```
OCERT   [KESBeforeStartOCERT]                              -- OCert.hs:86
        → [InvalidKesSignatureOCERT, KESBeforeStartOCERT]  -- :99 (t collapses to 0 at :92)
        → [CounterTooSmallOCERT, InvalidKesSignatureOCERT, KESBeforeStartOCERT]  -- :106
OVERLAY → [OcertFailure KESBeforeStart, OcertFailure InvalidKes, OcertFailure CounterTooSmall]
PRTCL   → [OverlayFailure (OcertFailure CounterTooSmall),
           OverlayFailure (OcertFailure InvalidKes),
           OverlayFailure (OcertFailure KESBeforeStart)]
```

Here the top-level order is **reverse chronological**. Together with Case A this proves the Summary's
"all failures as a reverse-ordered `NonEmpty`" and "report all of them, newest first" are both wrong:
the observable order depends on how the failures are distributed across nesting levels. HDR-14's own
body says exactly this ("it is not simply 'chronological' or 'reverse chronological'"); the Summary
contradicts it.

### Case C — Conway `BBODY`, size + hash + one bad transaction

```
BBODY  [WrongBlockBodySizeBBODY]                           -- Alonzo/Bbody.hs:203 → Shelley:261
       → [InvalidBodyHashBBODY, WrongBlockBodySizeBBODY]   -- :205 → Shelley:284
       → [LedgersFailure f, InvalidBodyHashBBODY, WrongBlockBodySizeBBODY]  -- SubTrans :213-219
```

**Matches HDR-23's test vector exactly**, including the three-element order and the two-element
result after fixing the hash. `applyBlockEither` (`Shelley/API/Validation.hs:155-157`) turns this
list into `BlockTransitionError (f :| fs)` without reordering.

### Case D — Conway `BBODY`, two failing transactions

`LEDGERS` (`cl/eras/shelley/impl/.../Rules/Ledgers.hs:208-222`) folds `trans @LEDGER` over the txs in
order, so each is its own `SubTrans`:

```
LEDGERS acc = [LedgerFailure f1] → [LedgerFailure f2, LedgerFailure f1]
BBODY   acc = [LedgersFailure (LedgerFailure f1), LedgersFailure (LedgerFailure f2), …]
```

The two LEDGERS failures emerge in **chronological** transaction order at the head of the BBODY list,
while the size/hash failures below them are reverse-chronological. So HDR-23's "its top-level list
comes out reverse chronological — the last check to fail is the head" is only true when LEDGERS
contributes at most one failure. Correction below.

**Praos side, for contrast.** `Praos.hs:479-497` is an `Except` do-block over a *locally defined*
`?!` — `(?!) :: Bool -> e -> Except e ()` at `Praos.hs:792` — so it genuinely short-circuits and a
doubly-bad header yields exactly one error. Confirmed. This is the single most trap-laden line in the
file's subject matter and it is uncited.

---

## Corrections

### C1 — HDR-04 (and Summary stage 2): `checkKnownInvalid` scrutinises the *parent* hash

**Claim.** "if `getIsInvalidBlock (headerHash hdr)` is `Just reason`, **disconnect** with
`InvalidBlock`. This fires on a header whose *hash* is already in the ChainDB's invalid set."

**Truth.** Only under `DiffusionPipeliningOff`. The shipping node is hard-wired to
`DiffusionPipeliningOn`, where the scrutinee is `headerPrevHash hdr`.

**`file:line`.** `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1684-1687`;
`ol/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node.hs:598`.

**Replacement text** for HDR-04 step 2:

> 2. `checkKnownInvalid` — looks up **one** hash in the ChainDB's invalid map and, on a hit,
>    **disconnects** with `InvalidBlock point hash reason`. *Which* hash depends on
>    `getDiffusionPipeliningSupport`: with pipelining **off** it is the header's own hash; with
>    pipelining **on** — which is what a real node does, the value is the literal
>    `DiffusionPipeliningOn` at `Node.hs:598` and is not configurable — it is
>    `headerPrevHash hdr`. So on mainnet the tip of a candidate is *forgiven* for being a known
>    invalid block and only its descendants are refused here.

and for the test vector:

> **Test vector**: with pipelining on (the only mode a node ships in), a header whose *parent* hash
> is in the invalid set must produce `InvalidBlock`, whatever else is wrong with the header. A
> header whose *own* hash is in the invalid set but whose parent is not must **not** be caught here;
> it proceeds to `checkValid` and reports its own `HeaderError`. With pipelining off the two swap.

Also fix the title's arithmetic: six steps are listed, four of which can terminate the connection
(2, 4, 5, 6), three of which are validity verdicts (2, 4, 5).

### C2 — HDR-06 (and Summary stage 2, boundary row 6): past the horizon is not unconditionally a block

**Claim.** "The peer is not disconnected, no error is recorded, and the header is neither accepted
nor rejected"; "it is never rejected"; boundary row 6 "**blocks, does not reject**".

**Truth.** Blocking is the *common* case, not the only one. Before each `retry`, the client checks
whether their fragment is still preferable to ours and throws `CandidateTooSparse` if not. The
in-source comment is explicit that this disconnects peers whose chain has a slot gap larger than a
forecast window — precisely the scenario the finding describes.

**`file:line`.** `.../ChainSync/Client.hs:1814-1817` (the `retry` site), `:1834-1856`
(`checkPreferTheirsOverOurs`, throwing `CandidateTooSparse` at `:1846-1850`), `:1821-1833` (the
`Note [Candidate comparing beyond the forecast horizon]` comment).

**Replacement text** for the first paragraph of HDR-06's Behaviour:

> `projectLedgerView slot lst` runs `forecastFor (ledgerViewForecastAt cfg lst) slot`.
> `OutsideForecastRange{}` is turned into `Nothing`, which sends `readLedgerStateHelper` down the
> `Nothing` branch. That branch is **not** an unconditional `retry`: it first runs
> `checkPreferTheirsOverOurs`, which throws `CandidateTooSparse mostRecentIntersection ourTip theirTip`
> — a `ChainSyncClientException`, i.e. a disconnection — when the peer's fragment is no longer
> preferable to our own selection. Only if it *is* still preferable does the STM transaction `retry`
> and wait for our chain to advance. The same guard covers the `PastHorizon{}` case one step earlier
> (HDR-04 step 4a), because both go through `readLedgerState`. So the disposition is: **block while
> the candidate is still worth waiting for; disconnect with `CandidateTooSparse` once it is not.**
> In particular a chain containing a slot gap larger than one forecast window is *rejected*, not
> merely stalled.

Boundary row 6's "Status" cell should read
`established (HDR-06) — **blocks while the candidate is preferable; `CandidateTooSparse` once it is not**`.

This also plugs a hole across the whole catalogue: `CandidateTooSparse` appears in **no** file
(`grep -rn "CandidateTooSparse" conformance/catalogue/` returns nothing).

### C3 — HDR-14, HDR-16, Summary stage 4, boundary row 19: Alonzo is TPraos, not Praos

**Claim.** HDR-14 "TPraos (Shelley, Allegra, Mary) vs Praos (Alonzo onward)"; HDR-16 "Applies to:
Praos (Alonzo onward)"; Summary "Praos (Alonzo+)" / "TPraos (Shelley–Mary)"; HDR-14's test vector
"The equivalent **Alonzo** header must yield the single `CounterTooSmallOCERT`".

**Truth.** Alonzo runs **TPraos**. Praos begins at **Babbage**.

**`file:line`.** `ol/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Block.hs:250-256`

```haskell
  '[ ShelleyBlock (TPraos c) ShelleyEra
   , ShelleyBlock (TPraos c) AllegraEra
   , ShelleyBlock (TPraos c) MaryEra
   , ShelleyBlock (TPraos c) AlonzoEra
   , ShelleyBlock (Praos c) BabbageEra
   , ShelleyBlock (Praos c) ConwayEra
   , ShelleyBlock (Praos c) DijkstraEra
```

**Replacement text.** Everywhere in this file, `Alonzo onward` → `Babbage onward`, and
`Shelley, Allegra, Mary` → `Shelley, Allegra, Mary, Alonzo`. Specifically:

- HDR-14 **Applies to**: `TPraos (Shelley, Allegra, Mary, Alonzo) vs Praos (Babbage onward)`
- HDR-14 Behaviour, Praos bullet: `**Praos** (Babbage+)`
- HDR-14 Test vector last sentence: `The equivalent **Babbage** header must yield the single
  `CounterTooSmallOCERT` (Praos runs KES/opcert before VRF, PRA-35).`
- HDR-16 **Applies to**: `Praos (Babbage onward). TPraos (Shelley–Alonzo) runs the same list minus
  step 6 (PRA-21)`
- HDR-16 Test vector: `Same two counter vectors on a **Mary** (or **Alonzo**) header` …
- Summary stage 4: `**Praos** (Babbage+)` and `**TPraos** (Shelley–Alonzo)`
- Boundary row 19: `n <= m + 1` (**Praos only, i.e. Babbage+**)

### C4 — HDR-21: the reason reaches the invalid map, but does not drive punishment

**Claim.** "the two are recorded in the ChainDB's invalid-block map with different reasons and drive
different peer punishment".

**Truth.** The first half is exactly right and I confirmed the whole path. The second half is not
supported: the punishment decision reads only whether the invalid point is the added point, and then
the pipelining tiebreaker. The `ExtValidationError` value never enters it.

**Evidence.**

```haskell
-- ol/.../Storage/ChainDB/Impl/ChainSel.hs:1313-1316
      ValidateLedgerError (AnnLedgerError lastValid pt e) -> do
        let chainDiff' = Diff.truncate (castPoint lastValid) chainDiff
        traceWith validationTracer (InvalidBlock e pt)
        addInvalidBlock e pt
-- :1360-1366
  addInvalidBlock :: ExtValidationError blk -> RealPoint blk -> m ()
  addInvalidBlock e (RealPoint slot hash) = atomically $
    modifyTVar varInvalid $ \(WithFingerprint invalid fp) ->
      WithFingerprint (Map.insert hash (InvalidBlockInfo e slot) invalid) (succ fp)
```

so the `ExtValidationErrorLedger` value is what `getIsInvalidBlock` returns
(`Storage/ChainDB/API.hs:397`: `HeaderHash blk -> Maybe (ExtValidationError blk)`) and what the
ChainSync client puts in the thrown `InvalidBlock point hash reason` (`Client.hs:1663`). But the
punishment at `ChainSel.hs:1325-1334` branches only on `addedPt == pt` and slot comparison, and the
punishment *function* itself (`MiniProtocol/BlockFetch/ClientInterface.hs:216-224`) branches only on
`BlockPrefix` vs `BlockItself` and `DiffusionPipeliningOn/Off`.

**Replacement text** for HDR-21's **Naive-implementation trap**, last sentence:

> Since the two are recorded in the ChainDB's invalid-block map under different reasons
> (`ChainSel.hs:1316`, `:1360-1366`) and that reason is exactly what `getIsInvalidBlock` returns and
> what the ChainSync client re-throws as `InvalidBlock point hash reason` (`Client.hs:1663`), the
> class of error is observable to the peer and in the traces. It does **not** change the punishment
> decision: `InvalidBlockPunishment.enact` reads only `BlockItself` vs `BlockPrefix`
> (`ChainSel.hs:1325-1334`) and, for `BlockItself`, the diffusion-pipelining tiebreaker
> (`BlockFetch/ClientInterface.hs:216-224`) — never the reason.

Everything else in HDR-21 is confirmed: `Extended.hs:189-202` binds `ledgerResult` first, and the
Haddock at `Shelley/Ledger/Ledger.hs:590-598` really does list `validateHeader` before
`applyBlockLedgerResult`. Both citations land exactly.

### C5 — HDR-23: Dijkstra is not Conway's rule

**Claim.** "**Conway–Dijkstra** (`conwayBbodyTransition >> alonzoBbodyTransition`):
`HeaderProtVerTooHigh` (gated, HFK-51) → `BodyRefScriptsSizeTooBig` → size → hash → `LEDGERS` →
`TooManyExUnits`."

**Truth.** That is Conway only. Dijkstra has its own `dijkstraBbodyTransition` with a different
order, no `HeaderProtVerTooHigh`, and an extra Peras predicate.

**`file:line`.** `cl/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:321`
(`transitionRules = [dijkstraBbodyTransition @era]`), `:344-380` (the rule), `:391`
(`Conway.HeaderProtVerTooHigh {} -> error "Impossible: HeaderProtVerTooHigh cannot be triggered in
Dijkstra era"`). Also `cl/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:**276**`, not
`:277`, for Conway's `transitionRules`.

**Replacement text** for the per-era composition list:

>   - **Shelley–Mary** (`bbodyTransition`): size → hash → `LEDGERS`.
>   - **Alonzo–Babbage** (`alonzoBbodyTransition`): size → hash → `LEDGERS` → `TooManyExUnits`.
>   - **Conway** (`conwayBbodyTransition >> alonzoBbodyTransition`): `HeaderProtVerTooHigh`
>     (gated on `netId == Mainnet || curProtVerMajor >= 12`, HFK-51) → `BodyRefScriptsSizeTooBig` →
>     size → hash → `LEDGERS` → `TooManyExUnits`. Conway's two checks run **first**, ahead of the
>     size and hash checks every other era does first.
>   - **Dijkstra** (`dijkstraBbodyTransition`, a rule of its own): size → hash → `LEDGERS` →
>     `TooManyExUnits` → `BodyRefScriptsSizeTooBig` → `PerasCertValidationFailed`. Dijkstra moves
>     `BodyRefScriptsSizeTooBig` to the **end**, drops `HeaderProtVerTooHigh` entirely
>     (`Bbody.hs:391` marks it unreachable), and adds a Peras-certificate check keyed on the
>     header's `prevNonce` (`:374-378`).

### C6 — HDR-23: "reverse chronological" holds only for a single LEDGERS failure

**Claim.** "`BBODY` has exactly one nesting level (to `LEDGERS`), so by the mechanics in HDR-14 its
top-level list comes out **reverse chronological** — the last check to fail is the head."

**Truth.** BBODY's own predicates are reverse-chronological, and a *single* LEDGERS failure lands at
the head, so the file's three-element vector is right. But LEDGERS is itself an accumulating rule that
sub-transitions once per transaction (`cl/eras/shelley/impl/.../Rules/Ledgers.hs:212-222`), so its
list is re-reversed on the way up and **multiple transaction failures appear in chronological
transaction order** at the head of the BBODY list. See Case D.

**Replacement text**, appended to the Ordering sentence:

> … so its own predicates come out reverse chronological — the last of them to fail is the head. The
> `LEDGERS` contribution sits above them as a block, and *within* that block the order is
> **chronological by transaction**, because `LEDGERS` accumulates one `SubTrans` per transaction
> (`Rules/Ledgers.hs:212-222`) and BBODY's own `SubTrans` re-reverses that list. A Conway block with
> a bad size, a bad hash and two bad transactions therefore reports
> `[LedgersFailure tx1, LedgersFailure tx2, InvalidBodyHashBBODY, WrongBlockBodySizeBBODY]`.

### C7 — Summary: "reverse-ordered" / "newest first" is wrong for `PRTCL`

**Claim.** Stage 4: "**TPraos** … STS, **all** failures as a reverse-ordered `NonEmpty`"; and the
closing paragraph: "TPraos's `PRTCL` and every era's `BBODY` **accumulate** and report all of them,
newest first."

**Truth.** Cases A and B above give the same rule two opposite orders. HDR-14's body already says the
list is "neither chronological nor a blanket reversal"; the Summary contradicts its own finding.

**Replacement text** for the Summary's TPraos bullet:

>   - **TPraos** (Shelley–Alonzo), STS, **all** failures as a `NonEmpty` whose order is set by
>     prepend-per-predicate and re-reverse-per-nesting-level (HDR-14) — *not* a blanket reversal:
>     `UPDN` (cannot fail, `Rules/Updn.hs:32`) → `OVERLAY` (schedule branch: `NotActiveSlotOVERLAY` /
>     `UnknownGenesisKeyOVERLAY` / `WrongGenesisColdKeyOVERLAY` / `praosVrfChecks` / `pbftVrfChecks`)
>     → **nested** `OCERT` (same list as Praos minus the over-increment bound).

and for the closing paragraph's last sentence:

> Against that, TPraos's `PRTCL` and every era's `BBODY` **accumulate** and report all of them, in an
> order that is reverse-chronological *within* a rule and re-reversed at each nesting boundary — so a
> failure raised in `OVERLAY` precedes one raised in its `OCERT` sub-rule, while two failures raised
> inside the same `OCERT` come out newest-first.

### C8 — HDR-05: the arrival timestamp is wall-clock, not monotonic; the onset comes from *our* ledger

**Claims.** "`arrival` = the local **monotonic** time at which the header was received"; onset
"obtained from the hard-fork summary of *the peer's* chain at the intersection".

**Truth.** `recordHeaderArrival` uses `systemTimeCurrent systemTime`, which is UTC minus
`SystemStart` — a `RelativeTime`, explicitly a wall clock
(`ol/.../BlockchainTime/WallClock/Types.hs:56-62`). The genuinely monotonic value
(`getMonotonicTime`, `Client.hs:1492`) is a *different* variable used only for
`headerMetricsTracer` at `:1520`. And `judgeHeaderArrival` is handed `lst` by
`readLedgerStateHelper`, which reads `getPastLedger mostRecentIntersection` — **our own** past
ledger state, from our ChainDB.

**`file:line`.** `ol/.../ChainSync/Client/InFutureCheck.hs:145-146`, `:147-153`;
`ol/.../BlockchainTime/WallClock/Types.hs:56-62`; `ol/.../ChainSync/Client.hs:1492`, `:1789-1794`,
`:1805-1813`.

**Replacement text**:

> With `onset` = the wall-clock start of the header's slot, obtained by running `slotToWallclock`
> against the hard-fork summary of **our own** ledger state at the most recent intersection
> (`Client.hs:1805-1813` fetches it via `getPastLedger mostRecentIntersection`; the intersection is a
> point on both chains, so the summary is common to both), and `arrival` = the local **wall-clock**
> time of receipt expressed as a `RelativeTime` — UTC minus `SystemStart`, *not* a monotonic clock
> (`InFutureCheck.hs:145-146`; `WallClock/Types.hs:56-62`). The monotonic timestamp taken at
> `Client.hs:1492` is a separate value and feeds only the header-metrics tracer.

A Java implementation reading this as `System.nanoTime()` would compute a meaningless difference.

### C9 — HDR-02: the aux-data/isValid citation ranges

`Alonzo/BlockBody/Internal.hs:225-241` covers neither the aux-data call (`:228-230`) fully nor the
isValid failure message (`:241-246`). Replace with `:222-246`. Shelley's two citations
(`:230-238`, `:265-273`) are exact.

### C10 — HDR-03: the slice range

"slices bound at `:221-230` (`withSlice decCBOR` × 4)" catches only three. The four `withSlice`
calls are at `Alonzo/BlockBody/Internal.hs:223`, `:224`, `:228`, `:232`. Replace the range with
`:222-233`. The `EncCBORGroup` citation `:180-185` is exact, as is the Dijkstra one at `:119`.

### C11 — minor line-number drift (no semantic change)

| Finding | Cited | Actual |
|---|---|---|
| HDR-06 | `SupportsProtocol.hs:52-78` | `:51-77` (TPraos instance). The **Praos** instance — the one that covers Babbage onward — is a separate copy at `:100-127`; cite both, as SEL-39 does |
| HDR-16 | `Praos.hs:634-668` | `:634-671` (`currentIssueNo` runs to `:671`) |
| HDR-14 | `Extended.hs:702-722` | `:703-723` |
| HDR-22 | `Extended.hs:637-650` | `:637-649` |
| HDR-23 | `Conway/Rules/Bbody.hs:277` | `:276`; and `:294-325` → `:293-324` |
| HDR-27 | `Praos.hs:442-467` | `:442-469` (the `else st` is at `:469`) |
| HDR-04 | `checkValid` at `:1918-1927` | `:1919-1926` |
| HDR-01 | summary row "`BHeader`/`Header` arity 2" | the record *names* in the failure message are `BHeaderRaw` (`TPraos/BlockHeader.hs:240`) and `HeaderRaw` (`Praos/BlockHeader.hs:225`) — matters for the expected error string |
| — | the file's prefix legend defines only `ol/` and `cl/` | HDR-12 cites `cardano-node/src/Cardano/Node/Protocol/Cardano.hs:192-194` with no prefix; add a `cn/` entry |

---

## Refutations

### R1 — HDR-02 bullet 3: duplicate `isValid` indices do not "collapse"

**Claim.** "Duplicates are *not* rejected here; a repeated index simply collapses when
`alignedValidFlags` re-expands it, and the re-encoded `isValid` segment would then differ from the
received one, which surfaces later as `WrongBlockBodySizeBBODY`."

**Proof it is false, in two independent ways.**

*(a) There is no re-encoding.* HDR-03, in this same file, establishes that the `isValid` segment is a
`withSlice` byte slice (`Alonzo/BlockBody/Internal.hs:232`) re-emitted verbatim by
`encodePreEncoded` (`:180-185`). `blockBodySize` therefore measures the **received** bytes. Duplicate
indices cannot change the measured size, so `WrongBlockBodySizeBBODY` can never be the observable.
The two findings contradict each other.

*(b) `alignedValidFlags` is partial, not total.*

```haskell
-- cl/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:282-289
alignedValidFlags :: Int -> [Int] -> Seq.Seq IsPhase2Valid
alignedValidFlags = alignedValidFlags' (-1)
  where
    alignedValidFlags' _ n [] = Seq.replicate n Phase2Valid
    alignedValidFlags' prev n (x : xs) =
      Seq.replicate (x - prev - 1) Phase2Valid
        Seq.>< Phase2Invalid
        Seq.<| alignedValidFlags' x (n - (x - prev)) xs
```

`Seq` here is `Data.Sequence` (`import qualified Data.Sequence as Seq` at `:60`), whose `replicate`
`error`s on a negative count. Trace the two vectors the boundary-37 row proposes:

- `isValIdxs = [0,0]`, `bodiesLength = 1`: outer call has `x = 0`, `prev = -1`, so
  `replicate (0-(-1)-1) = replicate 0` — fine; the recursive call is
  `alignedValidFlags' 0 0 [0]`, where `x - prev - 1 = 0 - 0 - 1 = -1` ⇒ **`Seq.replicate (-1)`**.
- `isValIdxs = [1,0]`, `bodiesLength = 2`: recursive call is `alignedValidFlags' 1 0 [0]`, where
  `x - prev - 1 = 0 - 1 - 1 = -2` ⇒ **`Seq.replicate (-2)`**.

By contrast a strictly increasing in-range list is total: `[0,1]` with `n = 2` gives
`[] >< Invalid <| ([] >< Invalid <| [])` = two elements; `[1]` with `n = 2` gives `[Valid, Invalid]`.

So `alignedValidFlags` is total **exactly** on strictly increasing lists within `0 .. bodiesLength-1`,
and is `⊥` on any duplicate or out-of-order index — including a *sorted* list with duplicates, which
is precisely what boundary row 37 asserts it handles ("total on a sorted list with duplicates").

**Replacement text** for HDR-02 bullet 3:

> 3. **isValid index range** (Alonzo+) — every index in the phase-2-invalid list must satisfy
>    `0 <= x && x <= bodiesLength - 1`. This check does **not** enforce strict monotonicity, and
>    duplicates and out-of-order indices are not rejected here — but `alignedValidFlags`
>    (`Alonzo/BlockBody/Internal.hs:282-289`) is only total on a strictly increasing in-range list.
>    On a duplicate (`[0,0]`) or a descent (`[1,0]`) it calls `Data.Sequence.replicate` with a
>    negative count, which is `error`, not a decoder `fail`. The exact observable — whether that
>    bottom is forced inside the decoder or later when the annotator runs, and whether it surfaces
>    as an `ErrorCall` or as a `DeserialiseFailure` — is not settleable by reading and needs a
>    round-trip test. It is **not** a `WrongBlockBodySizeBBODY`: HDR-03 establishes that the
>    `isValid` segment is a received byte slice that is never re-encoded, so its measured length is
>    unaffected by index duplication.

and boundary row 37 becomes:

> | 37 | Duplicate / unsorted `isValid` indices | not rejected at decode; `alignedValidFlags` is partial and calls `Seq.replicate` with a negative count | n/a | established (HDR-02) that the function is `⊥`; **UNVERIFIED** which exception the caller observes and when it is forced — settled by a round-trip test with `isValIdxs = [1,0]` and `[0,0]` |

### R2 — HDR-24: `encCBOR` does not re-serialise in Dijkstra

**Claim.** "The size measured by `blockBodySize protVer` takes the `ProtVer` from the ledger's
current parameters … but since the segments are pre-encoded byte slices the version argument is
inert for Shelley–Conway. It becomes live in Dijkstra, where `encCBOR` really re-serialises."

**Proof.** Dijkstra's body is a `MemoBytes`:

```haskell
-- cl/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:146,156
newtype DijkstraBlockBody era = MkDijkstraBlockBody (MemoBytes (DijkstraBlockBodyRaw era))
deriving newtype instance EncCBOR (DijkstraBlockBody era)
```

and

```haskell
-- cl/libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:167-168
instance EncCBOR (MemoBytes t) where
  encCBOR (MemoBytes _ bytes _hash) = encodePreEncoded (fromShort bytes)
```

So `blockBodySize (ProtVer v _) = BS.length . serialize' v . encCBOR`
(`Dijkstra/BlockBody/Internal.hs:119`) measures the **memoised original bytes** of the body. Nothing
is re-serialised, and the `ProtVer` is just as inert in Dijkstra as everywhere else.

The *outcome* HDR-03 states for Dijkstra — that the body's own array header **is** counted — is
nevertheless correct, because those memoised bytes include it. Only the mechanism is wrong.

**Replacement text** for HDR-24's second paragraph:

> The size measured by `blockBodySize protVer` takes the `ProtVer` from the **ledger's current
> parameters** (`pp ^. ppProtocolVersionL`, `Bbody.hs:233`), not from the header — but the argument
> is **inert in every era**. For Shelley–Conway the body encodes as `encodePreEncoded` of the four
> received segment slices; for Dijkstra the body is a `MemoBytes` whose `EncCBOR` is also
> `encodePreEncoded` of the memoised original bytes (`cl/libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:167-168`).
> What changes in Dijkstra is the *span* of bytes measured, not the encoder: the memoised value is
> the whole body CBOR, so its own array header is counted, whereas the Shelley–Conway slices are the
> four elements only.

### R3 — HDR-06's "never rejected" — see C2.

---

## Contradictions with other catalogues

### X1 — HDR-14 / HDR-16 vs **PRA-21**, **PRA-35**, **PRA-49** (file 09): the TPraos→Praos era boundary

| Id | File | Says |
|---|---|---|
| **HDR-14** | 20 | "TPraos (Shelley, Allegra, Mary) vs Praos (Alonzo onward)"; "The equivalent **Alonzo** header must yield the single `CounterTooSmallOCERT`" |
| **HDR-16** | 20 | "Applies to: Praos (Alonzo onward)" |
| **PRA-21** | 09 | "era-gated. Shelley–Alonzo: only `m <= n`. Babbage+: `m <= n` **and** `n <= m + 1`" |
| **PRA-35** | 09 | "a **Babbage** header with both a bad opcert counter and a bad leader value must return `CounterTooSmallOCERT` … The equivalent **Alonzo** header returns the VRF failure" |
| **PRA-49** | 09 | "era-gated (Shelley–Alonzo vs Babbage+)" |

**File 09 is right; file 20 is wrong** — `Cardano/Block.hs:250-256`. HDR-14's Alonzo test vector is
the *exact inverse* of PRA-35's, so a harness built from both files would contain two contradictory
Alonzo vectors. This is the single most damaging error in the file, because it silently mislabels
which era boundary the "one error vs many errors" and "two-sided vs one-sided counter" rules switch
at, and Alonzo is a real mainnet era with real historical blocks. Fix per C3.

### X2 — HDR-02 vs **HDR-03** (internal to file 20)

HDR-02 predicts a duplicate `isValid` index "surfaces later as `WrongBlockBodySizeBBODY`", which
requires re-encoding; HDR-03 establishes that the segments are never re-encoded. Both cannot hold.
HDR-03 is right (`Alonzo/BlockBody/Internal.hs:180-185`, `:232`). Fix per R1.

### X3 — Summary vs **HDR-14** / **HDR-23** (internal to file 20)

The Summary's "reverse-ordered `NonEmpty`" and "newest first" contradict HDR-14's own statement that
the order is "not simply 'chronological' or 'reverse chronological'". Fix per C7.

### X4 — boundary row 15 vs **HFK-51** (file 08): the Conway protver gate

Row 15 says the check is "gated on network". HFK-51's title is "switched off on every non-mainnet
network **until protocol version 12**". The code is
`when (netId == Mainnet || curProtVerMajor >= natVersion @12)` (`Conway/Rules/Bbody.hs:318`) — a
disjunction of both conditions. Row 15 is an under-statement of HFK-51, not a contradiction, but the
"Predicate" cell should say `gated on netId == Mainnet || curProtVerMajor >= 12`.

**No contradiction found** with PRA-22, PRA-23, PRA-24, PRA-31/SEL-26, PRA-32, PRA-33, PRA-39/SEL-39,
SEL-17, SEL-20, SEL-21, SEL-23, SEL-24, SEL-51, SEL-52, SEL-64, or MEM-28. The half-open KES window
`[c0, c0+maxKESEvo)` and the two-sided Praos counter bound `{m, m+1}` in HDR-16 agree with PRA-23 and
PRA-21 predicate-for-predicate; only the era label differs (X1). The forecast bound in HDR-06 agrees
with SEL-39 exactly, including the exclusive `maxFor`; only the disposition differs (C2).

---

## Gaps — checks in the pipeline this file misses

1. **`CandidateTooSparse`** (`Client.hs:1846-1850`). A rejecting exit from stage 2 that appears
   nowhere in the file, and nowhere in the catalogue. This is a real disconnection cause on the sync
   path and the mirror image of HDR-06's headline. Highest-value gap.
2. **`tickHeaderState` on the ChainSync path** (`HeaderStateHistory.hs:237-247`). `checkValid` ticks
   the header state — running `tickChainDepState`, hence the epoch-nonce rotation of HDR-27 — before
   `validateEnvelope`. The pipeline jumps straight from stage 2 to `validateEnvelope`. Ticking is a
   precondition of the protocol check and a Java node that omits it validates against the previous
   epoch's nonce.
3. **Praos's local `?!`** (`Praos.hs:792-800`). `(?!) :: Bool -> e -> Except e ()` and
   `(?!:) :: Either e1 a -> (e1 -> e2) -> Except e2 ()` are defined in the Praos module itself and
   are *not* the `small-steps` combinators of the same name. This one line is the whole reason
   HDR-14's Praos/TPraos split exists, and the file never cites it. Add it to HDR-14's Evidence.
4. **Dijkstra's `PerasCertValidationFailed`** (`Dijkstra/Rules/Bbody.hs:374-378`). A BBODY predicate
   in a supported era, unmentioned anywhere in the file, keyed on the header's `prevNonce`.
5. **`checkLoP` / `EmptyBucket`** is in HDR-04 step 6 but is dropped from Summary stage 2. It is a
   disconnection, so the stage-2 list is incomplete as written.
6. **Empty-body constants for Dijkstra.** Boundary rows 32 and 33 stop at Conway. Dijkstra's body is
   one CBOR value with a `StrictMaybe LeiosCert` and a `StrictMaybe PerasCert`
   (`Dijkstra/BlockBody/Internal.hs:161-174`), and `hashBlockBody` is `getMemoBytesHash`
   (`:118`) — a hash of the body's own bytes, *not* a hash-of-segment-hashes. Both the empty-body
   size and the empty-body hash are structurally different there, and neither is recorded.
7. **`prtlSeqChecks` short-circuits.** HDR-13 gives its order correctly but does not say that it uses
   `MonadError`/`throwError` (`Prtcl.hs:222-233`) and so reports **one** failure, unlike the STS
   rules around it. That is the other half of why a spec-derived implementation diverges.
8. **`decodeRecordNamed "BHBody"` uses a size *function*, not a constant**
   (`TPraos/BlockHeader.hs:194`, function at `:221`). The arity is computed from the decoded value
   (`9 + listLen OCert + listLen ProtVer = 15`), so the check happens *after* the fields are decoded,
   unlike the `const n` cases. Worth one sentence in HDR-01 for an implementer writing a streaming
   decoder.

---

## UNVERIFIABLE

Listed rather than guessed at.

1. **HDR-01's consequence** — that a CBOR failure "is raised by the codec inside the mini-protocol
   codec and terminate[s] the connection with a `DeserialiseFailure`". The codec and its failure
   handling live in `ouroboros-network`, which is not checked out on this machine (searched:
   `/Users/angerman/Projects/iohk` top level; `ouroboros-consensus/cabal.project`, which consumes it
   as a package, not a source repository). The *decoder* half — arities, sizes, record names — is
   fully confirmed in `cl/`.
2. **HDR-19's consequence** — that a `blockMatchesHeader` mismatch tears down the BlockFetch
   connection and leaves the hash out of the invalid map. The `BlockFetchConsensusInterface` field and
   its wiring are confirmed (`ClientInterface.hs:161-162`); the client that *consumes* it is in
   `ouroboros-network`. The negative half ("the hash is never recorded as invalid") is consistent with
   what I could read — nothing in `ChainSel.hs` writes `cdbInvalid` except `addInvalidBlock` at
   `:1360`, reached only from `validateCandidate` — but the disconnection itself is out of tree.
3. **Boundary 24** (`sigma = 1` exact `certNat` threshold). Correctly marked; needs the Haskell run.
4. **Boundary 38** (trailing bytes after a block). Correctly marked; same tree gap as 1 and 2.
5. **R1's residue** — *when* the `alignedValidFlags` bottom is forced (inside the `Decoder`, or when
   the `Annotator` runs) and therefore which exception a caller observes. The partiality itself is
   settled by reading; the observable is not.

---

## Note on process

Nothing outside this file was modified. The errors I found in file 09 — none; file 09 is correct on
every point where the two disagree — and the corrections above are for the coordinator to apply to
file 20, not for me. `catalogue/20-header-block-boundaries.md` was opened read-only.
