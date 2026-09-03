# Review of catalogue 10 — chain selection, HFC, slot/time/epoch translation

Reviewed: `conformance/catalogue/10-chain-selection-hfc-time.md` (SEL-01 .. SEL-57).
Ground truth: `ouroboros-consensus` @ `0ce94ef21` (confirmed `git rev-parse`), `cardano-ledger`
(as checked out), `cardano-node` @ `a38eac60b`. Every cited `file:line` was opened. Paths below are
relative to `/Users/angerman/Projects/iohk/` unless stated; `OC` = `ouroboros-consensus`,
`C` = `OC/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus`,
`CC` = `OC/ouroboros-consensus-cardano/src`,
`CP` = `OC/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol`.

Mainnet constants in the catalogue header re-derived from
`cardano-node/configuration/cardano/mainnet-{byron,shelley}-genesis.json`: Byron `protocolConsts.k = 2160`,
`slotDuration = 20000`; Shelley `securityParam = 2160`, `activeSlotsCoeff = 0.05`, `epochLength = 432000`,
`slotLength = 1`. `ceil(3k/f) = 129600`, `ceil(4k/f) = 172800`, `2k = 4320`. All correct.

## Verdict summary

| Bucket | Count | IDs |
|---|---|---|
| CONFIRMED | 48 | 01, 02, 03, 04, 05, 06, 07, 10, 11, 12, 13, 14, 15, 17, 18, 20, 21, 22, 23, 24, 25, 26, 27, 28, 30, 32, 33, 34, 35, 36, 37, 38, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 56, 57 |
| CORRECTED | 8 | 08, 09, 16, 19, 29, 31, 39, 55 |
| REFUTED | 0 | — |
| UNVERIFIABLE | 0 findings; 4 sub-claims | see below |
| DUPLICATE | 1 | 40 (fold into 39) |

Sub-claims that cannot be verified from the two ground-truth trees:

- SEL-24 "block 4490511" for the first mainnet Shelley block: external chain fact, not in either tree.
- SEL-30 "Ground truth: `cardano-cli query slot-number`": external tool.
- SEL-50 "the telescope extension is iterated": `Telescope.extend` lives in `sop-extras`, which is a
  Hackage/CHaP dependency, not vendored (`git ls-files | rg sop-extras` is empty). The in-tree
  documentation at `C/HardFork/Combinator/State.hs:203-218` does describe a single tick translating
  era1 → era2 → era3, so the claim is documented, just not provable from in-tree code.
- SEL-05 "`OutputVRF` compares as an unsigned big-endian byte string": the `Ord` instance is in
  `cardano-base` (outside the ground-truth set). Checked locally anyway:
  `cardano-base/cardano-crypto-class/src/Cardano/Crypto/VRF/Class.hs:213-214` —
  `newtype OutputVRF v = OutputVRF {getOutputVRFBytes :: ByteString} deriving (Eq, Ord, …)`, i.e.
  `ByteString`'s lexicographic unsigned `memcmp` order. The claim holds.

The ten "highest-risk" items the coordinator flagged (SEL-01, 04, 05, 06, 07, 08, 09, 11, 13, 20) are all
correct in substance. Two of them need wording fixes (SEL-08 dates, SEL-09 "range extension").

## Citation drift

The catalogue's citations are in far better shape than the "four drifted" warning suggested. Every
cited line exists and is in the right function. Four are off by one or two lines because they point at
a comment rather than the code the snippet shows:

| ID | Cited | Correct | Note |
|---|---|---|---|
| SEL-04 | `CP/Praos/Common.hs:152` | `:154-156` | :152-153 is the comment; `issueNoArmed` starts at :154 |
| SEL-08 | `C/Block/SupportsDiffusionPipelining.hs:132` | `:131-137` | comment block starts at :131; the PR link is at :135-137 |
| SEL-12 | `C/HardFork/Combinator/Protocol/ChainSel.hs:158` | `:159-162` | :158 is `where`; `maybeFlip` is :159 |
| SEL-19 | `C/Storage/ChainDB/Impl/ChainSel.hs:1311` | `:1312` (and see the correction — wrong code path) | :1311 is the comment; `error` is :1312 |

Acceptable (snippet begins with the comment the citation points at): SEL-23 `Ledger.hs:378` (function
head at :375), SEL-44 `Cardano/Node.hs:166` (code at :168-176), SEL-50 `State.hs:272` (guard at :286),
SEL-38 `Shelley/Ledger/Ledger.hs:300` (newtype at :299).

Path check: SEL-35's `changelog.d/20260728_180216_agustin.mista_rework_summary.md` exists at the
`ouroboros-consensus` repo root (not under `ouroboros-consensus/ouroboros-consensus/`); the quoted
sentence is verbatim.

## Corrections

### SEL-08 — dates and provenance of the self-issued removal
- Catalogue: "Removal commit … `6bfeaf687` … (2022-04-20)"; "from `ouroboros-network` PR 3688 (2022-04)";
  "historically present from 2020-07".
- Actual (`git log` in `OC`): `6bfeaf687 "Shelley: remove isSelfIssued tiebreaker"` — author date
  **2022-03-23** (Alexander Esgen), committer date 2022-04-20 (rebase), merged by `1f6433d0d Merge #3688`
  on **2022-04-20**. Introduced by `6ea23ff84 "Shelley: prefer self-produced blocks during chain
  selection"` authored 2020-06-30, merged `3f54b95df Merge #2348` on 2020-07-01.
- The claimed diff content is exact: the commit deletes `SelfIssued`/`NotSelfIssued`, the field
  `csvSelfIssued`, and `whenSame csvSlotNo (compare `on` csvSelfIssued)` from
  `TPraosChainSelectView` (`git show 6bfeaf687 -- '*Protocol/TPraos.hs'`).
- Replacement text: "Removal commit `6bfeaf687` (authored 2022-03-23, merged 2022-04-20 as part of
  ouroboros-network PR #3688). The rule had been introduced by `6ea23ff84` (merged 2020-07-01, PR #2348)."

### SEL-09 — TPraos does not use a range-extended value
- Catalogue: "TPraos: `certifiedOutput . bheaderL . bhbody` — the **leader** VRF output (the value used
  for slot election, after range extension)."
- Actual: in Shelley..Alonzo headers `bheaderEta` and `bheaderL` are two *independent* VRF evaluations
  over different seeds — `cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:151-153`
  (`bheaderEta :: CertifiedVRF (VRF c) Nonce`, `bheaderL :: CertifiedVRF (VRF c) Natural`), seeds
  `seedEta = mkNonceFromNumber 0`, `seedL = mkNonceFromNumber 1` (`:404-408`) and
  `mkSeed ucNonce slot eNonce` (`:411-430`). There is no range extension in TPraos. Range extension
  (`vrfLeaderValue`/`vrfNonceValue`, `cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/Praos/VRF.hs:10-17`)
  exists only for Praos, where the single `hbVrfRes :: CertifiedVRF (VRF crypto) InputVRF`
  (`…/Praos/BlockHeader.hs:98`) is expanded into the leader value used by `meetsLeaderThreshold`
  (`CP/Praos.hs:553-554`) and the nonce value (`CP/Praos.hs:535`).
- Both citations are exact (`CC/shelley/…/Protocol/TPraos.hs:139`, `…/Protocol/Praos.hs:142`) and the
  core claim (different fields, different bytes) stands.
- Replacement text: "TPraos: `certifiedOutput . bheaderL . bhbody` — the *leader* VRF output, a
  separate VRF evaluation over `mkSeed seedL slot epochNonce` (it is the value compared against the
  leader threshold; nothing is range-extended in TPraos). Praos: `certifiedOutput . hbVrfRes . headerBody`
  — the single *unified* VRF output **before** range extension; the leader value used for election is
  `vrfLeaderValue hbVrfRes` and is **not** the tiebreak value."

### SEL-16 — vector is off by one, and the ImmutableDB copy is asynchronous
- Catalogue vector: "`getCurrentChain` must return a 2160-block fragment anchored at block #1 (0-indexed:
  the block at height `tipHeight - 2160`), and block #0 must have been copied to the ImmutableDB."
- Actual: `getCurrentChain` = `takeVolatileSuffix weights k` (`C/Storage/ChainDB/Impl/Query.hs:155-159`)
  = `AF.anchorNewest k` when Peras is disabled (`C/Peras/Weight.hs:369-372`). With blocks #0..#2160 and
  `k = 2160` the fragment is #1..#2160 **anchored at #0** (the immutable tip). "Anchored at block #1" and
  "block at height `tipHeight − 2160`" contradict each other; the latter is right.
  Copying to the ImmutableDB is done by a background thread, not by chain selection
  (`C/Storage/ChainDB/Impl/ChainSel.hs:687-690`), so "must have been copied" is a liveness property.
- Replacement vector: "selection of 2161 blocks #0..#2160, `k = 2160` → `getCurrentChain` is the
  2160-block fragment #1..#2160 with anchor = #0; `AF.anchorBlockNo == 0`. Block #0 is *eventually*
  present in the ImmutableDB (background copy); assert with a wait, not synchronously."

### SEL-19 — the cited `error` is an unreachable-case guard, not the rejection path
- Catalogue: evidence `ChainSel.hs:1311` `error "found candidate requiring rolling back past the immutable tip"`;
  vector expects the fork to be "rejected".
- Actual: that `error` (`:1312`) sits under `ValidateExceededRollBack{}` with the comment "Impossible: …
  the candidates we construct must connect to the immutable tip" (`:1308-1311`). The real mechanism is
  earlier: candidates are only built from `Paths.isReachable lookupBlockInfo curChain p`
  (`:753`), whose contract is "A `ChainDiff` is returned iff P is on the chain fragment"
  (`C/Storage/ChainDB/Impl/Paths.hs:385-393`); a block not reachable from the current fragment
  (anchored at the immutable tip) produces **no candidates** (`| otherwise -> pure []`, `:765-766`) and
  the block is traced `StoreButDontChange` (`:671`, `:685`). Nothing is "rejected" — the block stays in
  the VolatileDB.
- Replacement evidence: `C/Storage/ChainDB/Impl/ChainSel.hs:751-766` and `Paths.hs:385-393`; keep
  `Client.hs:1807-1809` for the ChainSync-side invariant. Replacement vector expectation:
  "`k = 5`, selection of 10 blocks (#0..#9), current fragment #5..#9 anchored at #4; a block whose
  predecessor is #3 → `TrySwitchToAFork` is *not* traced, no `ChainDiff` is built, trace is
  `StoreButDontChange`; the selection is unchanged."

### SEL-29 — item 9 (Peras) is inaccurate
- Catalogue: "(Peras only) the era has `NoPerasEnabled`, or the round number is outside
  `[boundNextPerasRound eraStart, boundNextPerasRound end)`."
- Actual (`C/HardFork/History/Qry.hs`): the Peras expressions do not share one rule.
  - `EAbsToRelPerasRoundNo` (`:313-318`): fails if `NoPerasEnabled` or `r < boundNextPerasRound eraStart`.
  - `ERelToAbsPerasRoundNo` (`:344-355`): fails if `NoPerasEnabled` or not
    (`r < boundNextPerasRound end || (r == boundNextPerasRound end && slotInPerasRound == 0)`) — the
    same *inclusive-at-zero-offset* shape as slots/epochs, not a half-open interval.
  - `EPerasRoundLength` (`:418-423`): strict `<` upper bound (era parameter, like `ESlotLength`).
  - `ERelPerasRoundNoToSlot` (`:378-382`): fails only on `NoPerasEnabled`.
  - `ERelSlotToPerasRoundNo` (`:383-396`): **never** fails on `NoPerasEnabled`; it returns
    `NoPerasEnabled` as a value.
- Replacement text: the five bullets above. Everything else in SEL-29 (items 1-8, `guardEnd`, the
  unguarded relative conversions) is exact. Note for implementers: the source comment at
  `Qry.hs:359-360` says the `RelToAbs` conversions "implement a strict upper bound check"; that comment
  is stale — the code (`:325-343`) and the proof comment (`:322-323`, `:147-161`) are inclusive.

### SEL-31 — the `max (next ledgerTip) (boundSlot lo)` formula is `summarize`, which the node never runs
- Catalogue: "for the final (unknown-transition) era the end bound is `mkUpperBound params lo
  (slotToEpochBound params lo (max (next ledgerTip) (boundSlot lo) + safeFromTip))`".
- Actual: that is `summarize` (`C/HardFork/History/Summary.hs:425-459`), and the file says "In practice,
  when using the hard fork combinator, we never ever call `summarize`" (`:380-382`). The node uses
  `reconstructSummary` / `applySafeZone` (`C/HardFork/Combinator/State/Infra.hs:291-300`):
  `EraEnd . mkUpperBound params start . slotToEpochBound params start . addSlots safeFromTip`, applied to
  - `next ledgerTip` for `TransitionUnknown` (`:258-270`) — **no `max` with the era start**;
  - `boundSlot nextStart` for the appended next era under `TransitionKnown` (`:226-235`);
  - `boundSlot currentStart` for `TransitionImpossible` (`:276-286`).
  `ledgerTip` here is `ledgerTipSlot` of the *current-era* state (`C/HardFork/Combinator/State.hs:124-140`),
  which right after a tick across an era boundary is still the last block of the previous era, i.e. can be
  `< boundSlot currentStart`. The two formulas then differ unless `next ledgerTip + safeFromTip >=
  boundSlot currentStart` (otherwise `countSlots` at `C/HardFork/History/Util.hs:36` is an assert-only
  subtraction). On mainnet this needs a 129600-slot block gap at the end of an era, so it is academic, but
  a Java port that copies `summarize` and a port that copies `reconstructSummary` are not the same function.
- `slotToEpochBound` (`Summary.hs:164-171`), the exclusive-bound note (`:440-453`) and the three vector
  values are correct.
- Replacement text: cite `Infra.hs:291-300` as the operative arithmetic, drop the `max`, and add: "the
  `max` exists only in the reference `summarize`; the node's `reconstructSummary` applies the safe zone
  from `next ledgerTip` / `boundSlot nextStart` / `boundSlot currentStart` per SEL-37."

### SEL-39 — Byron's "from Origin" branch is dead code
- Catalogue: "Byron … `maxFor = lastSlot + 1 + 2k` (or `2k` from Origin)".
- Actual: Byron sets `at = NotOrigin lastSlot` unconditionally with `lastSlot = fromByronSlotNo
  (CC.cvsLastSlot st)` (`CC/byron/…/Byron/Ledger/Ledger.hs:316-317`); `cvsLastSlot` of the genesis state is
  slot 0, so `at` is never `Origin` and the `Origin -> SlotNo (2*k)` alternative (`:322`) is unreachable.
  From a genesis Byron state the forecast is `at = NotOrigin 0`, `maxFor = 0 + 1 + 4320 = 4321`, and
  `forecastFor 0` hits the `for == lastSlot` branch. Note the asymmetry with `ledgerTipSlot`, which *is*
  `Origin` at genesis. The Shelley half of SEL-39 (`CC/shelley/…/Ledger/SupportsProtocol.hs:100-127`) and
  both vectors are exact.
- Replacement text: "Byron: `at = NotOrigin cvsLastSlot` always (slot 0 at genesis); `maxFor =
  lastSlot + 1 + 2k`; the `Origin` branch in the source is unreachable."

### SEL-55 — `ub` for an idling peer is not 0, and header-less peers are skipped
- Catalogue vector: "peer2 sends none and is idling … peer2: `lb = 0`, `ub = 0` (idling)".
- Actual (`C/Genesis/Governor.hs`):
  - Peers with `csLatestSlot = Nothing` are dropped from `densityBounds` entirely ("Skip peers that
    haven't sent any headers yet. They should be disconnected by timeouts instead", `:395-397`), so a
    peer that has literally sent nothing cannot be GDD-disconnected; the Note's peer must have a
    `latestSlot` (e.g. from an `MsgAwaitReply`/idle transition).
  - `upperBound = lowerBound + potentialSlots` where `potentialSlots = unknownTrailingSlots =
    firstSlotAfterGenesisWindow − succWithOrigin(headSlot clippedFragment)` unless `hasBlockAfter`
    (`:400-425`). For the example that is `2 − 0 = 2`, so `ub0 = 2`, not 0. Idling does not zero `ub`;
    it makes the comparison use `lb0` instead of `ub0` (`:486`).
  - The "peer0 has sent something (or is idling)" guard is exactly
    `idling0 || not (AF.null frag0) || hasBlockAfter0` (`:467`).
- Citations `:433`, `:476`, `:500`, `:238-259`, `:503` are exact; `offersMoreThanK = totalBlockCount >
  unNonZero k` is strict as claimed.
- Replacement vector: "`sgen = 2`, `k = 1`, LoE tip `Origin`. peer1: headers at slots 0 and 1
  (`lb1 = 2`, `ub1 = 2`, `offersMoreThanK` since 2 > 1). peer2: `csLatestSlot = Just …`, empty fragment,
  `idling = True` → `lb0 = 0`, `ub0 = 0 + (2 − 0) = 2`. Guards: `idling0` ✓; `lastPoint` differ ✓;
  `offersMoreThanK` ✓; `lb1 (2) >= lb0 (0)` (idling → use `lb0`) ✓ → peer2 disconnected. Variant:
  peer2 not idling → comparison is `lb1 (2) >= ub0 (2)` ✓ still disconnected; with `sgen = 3` and peer2
  not idling, `ub0 = 3` and `2 >= 3` fails → peer2 kept."

## Refutations

None. No finding states a rule that would partition a correctly-implemented node. The closest calls
were SEL-09's "after range extension" (wrong parenthetical, right rule) and SEL-19's evidence (wrong
code path, right behaviour); both are recorded as corrections above.

## Severity re-grades

| ID | Current | Proposed | Why |
|---|---|---|---|
| SEL-14 | VALIDITY | INFO | The finding's own text says `compareHeadBlockNo` is *not* the selection rule and the consequence is "only suboptimal fetch/priority decisions" (`C/Util/AnchoredFragment.hs:41-56`). It is a warning, not a conformance requirement. |
| SEL-18 | VALIDITY | CONSENSUS-CRITICAL | A `>=` filter (`C/Fragment/Diff.hs:90-93`, used at `ChainSel.hs:761`) silently disables the VRF tiebreaker for every real fork; the catalogue itself calls that "chronic divergence". It has the same blast radius as SEL-05/06, which are CONSENSUS-CRITICAL. |
| SEL-19 | VALIDITY | CONSENSUS-CRITICAL | The consequence stated is "immutable history rewritten". Rolling back past the immutable tip is the one thing `k` exists to forbid. |
| SEL-40 | VALIDITY | INFO (or fold into SEL-39) | `constantForecastInRange` is "primarily useful for tests" (`C/Forecast.hs:51-55`); mainnet never runs it. Only the *shape* of `OutsideForecastRange` matters and SEL-39 already pins it. |
| SEL-57 | CONSENSUS-CRITICAL | VALIDITY | It is a start-up configuration check (`C/HardFork/Combinator/Node/SanityCheck.hs:21-25`, `C/Block/SupportsSanityCheck.hs:35,160`), not a runtime chain rule; the runtime uses the single `hardForkConsensusConfigK` regardless. |

## Duplicates

- **SEL-39 / SEL-40** — same forecast-range shape (`succWithOrigin at + window`, exclusive, `>=` fails).
  Keep SEL-39; move SEL-40's note about the documented-but-unenforced precondition
  (`C/Forecast.hs:26`) into SEL-39 and drop SEL-40.
- **SEL-27 / SEL-29** — SEL-27's three guard lines are a strict subset of SEL-29's list. Keep both but
  make SEL-27 the *rationale + vector* item and SEL-29 the *normative list*; delete the guard bullets
  from SEL-27 so there is one place to fix.
- **SEL-31 / SEL-37** — both describe the safe-zone end bound; after the SEL-31 correction they cite
  the same `applySafeZone`. Keep SEL-37 as the normative state machine and reduce SEL-31 to the
  `slotToEpochBound` rounding rule and its vector.
- **SEL-44 / SEL-48** — same tag table. Keep both (SEL-48 adds `PrefixLen 2`), but SEL-48 should
  reference SEL-44's table instead of restating it.
- **SEL-08 vector / SEL-04 vector (a)** — identical inputs and verdict (same slot, same issuer, higher
  `n` → switch). See the improved SEL-08 vector below.
- **SEL-51 / SEL-52** — SEL-52 is the implementation note for SEL-51's `isNewEpoch`. Keep both; they
  already cross-reference cleanly.

## Vector quality

Chain-selection vectors that are already discriminating (two concrete views, expected verdict, checked
by hand against `comparePraos` at `CP/Praos/Common.hs:130-168`): SEL-01, 03, 04 (a)(b)(c), 05, 06
(a)(b)(c), 10, 11, 12, 13, 15, 17, 18. Detailed traces:

- SEL-05: `(compare `on` Down . ptvTieBreakVRF) ours cand` ≡ `compare (vrf cand) (vrf ours)`; `LT`
  ⇒ candidate's VRF smaller ⇒ `ShouldSwitch (VRFTiebreak …)` (`:134`, `:148`). Vector correct.
- SEL-04 (c): slots 100/101 ⇒ `issueNoArmed = False`; `compare 0x20 0x10 = GT` ⇒
  `ShouldNotSwitch GT` (`:146`). Correct under both flavours (distance 1 ≤ 5); say so explicitly.
- SEL-06 (c): `slotDist 106 100 = 6` (`:164-168`) ⇒ `vrfArmed = False` ⇒ `ShouldNotSwitch EQ` (`:150`).
- SEL-11: Conway config (`RestrictedVRFTiebreaker 5`) is the later era's config because `goOne KeepArgs a
  cfgs fs b` passes the *tail* configs (`C/HardFork/Combinator/Protocol/ChainSel.hs:188, 212-213`) and
  `acrossEras` documents its `cfg` as "the later block/era" (`:131-133`).
- SEL-12: correct, but note that two blocks in the same slot cannot be in different eras on a real
  chain; the vector tests the SOP plumbing only. Fine as a unit vector — label it so.

Non-discriminating or inconsistent vectors, with replacements:

- **SEL-02** — text says "one an EBB and one not" then compares `EBB` vs `EBB`. Replacement (three pairs,
  all must be `ShouldNotSwitch EQ`, i.e. an implementation that switches on `compare <= 0` fails):
  1. Byron: `ours = SelectView 100 (PBftTiebreakerView IsEBB)`, `cand` identical.
  2. Praos, Unrestricted: `ours = (bn 500; slot 100, issuer P, n 3, vrf 0x10)`, `cand` identical.
  3. Praos, `RestrictedVRFTiebreaker 5`: `ours = (bn 500; slot 100, A, 1, vrf 0x30)`,
     `cand = (bn 500; slot 110, B, 1, vrf 0x01)` → `ShouldNotSwitch EQ` even though `cand < ours` by
     `Ord`; a "switch on ties / switch when Ord says LT" implementation switches here.
- **SEL-07** — "exactly the table in the Haddock" is not a vector. Replacement, `cfg =
  RestrictedVRFTiebreaker 5`, `svBlockNo` equal, issuers A/B/C distinct, `n = 1`:
  `a = (slot 0, A, vrf 3)`, `b = (slot 3, B, vrf 2)`, `c = (slot 6, C, vrf 1)`.
  Expect `preferCandidate cfg a b = ShouldSwitch (VRFTiebreak (Comparing 3 2))`,
  `preferCandidate cfg b c = ShouldSwitch (VRFTiebreak (Comparing 2 1))`,
  `preferCandidate cfg a c = ShouldNotSwitch EQ`, and `compare a c = LT`. Also assert that sorting
  `[c, a, b]` by `Ord` gives `[a, b, c]` (total order) — the property the Java `Comparator` must use.
- **SEL-08** — its vector is SEL-04 (a) and cannot tell a "prefer own block at equal slot" implementation
  apart from the reference unless the harness marks `ours` as self-minted. Replacement (harness passes a
  `selfIssued = true` flag for `ours` that the implementation must ignore): `ours = (bn 500; slot 100,
  issuer A, n 1, vrf 0x40, selfIssued)`, `cand = (bn 500; slot 100, issuer B, n 1, vrf 0x20)` →
  `ShouldSwitch (VRFTiebreak …)`. The 2020-2022 order (`whenSame csvSlotNo (compare `on` csvSelfIssued)`
  before the ocert and VRF steps) keeps `ours`; the current order switches. Keep SEL-04 (a) as the
  same-issuer variant.
- **SEL-09** — no candidate views; it is an extraction test. Make it concrete: read
  `OC/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_Alonzo` and
  `Header_Babbage` (both exist; they begin `82 04 d8 18 59 03 e4 …` and `82 05 d8 18 59 03 51 …`),
  decode, and assert `tiebreakVRF(hdr) == certifiedOutput (bheaderL (bhbody hdr))` for Alonzo and
  `== certifiedOutput (hbVrfRes (headerBody hdr))` for Babbage, and that the two extracted values differ
  from `vrfLeaderValue (hbVrfRes …)` for Babbage. The expected byte strings must be generated once with
  the Haskell decoder and committed.
- **SEL-10** — give the views: `ours = SelectView 4490000 (PBftTiebreakerView IsNotEBB)`,
  `cand = SelectView 4490000 (PraosTiebreakerView slot 4492800 issuer P n 1 vrf 0x00…)` →
  `ShouldNotSwitch EQ`; swap roles → `ShouldNotSwitch EQ`; `compare` → `EQ` both ways
  (`C/HardFork/Combinator/Protocol/ChainSel.hs:144-149`).
- **SEL-16, SEL-19, SEL-55** — fixed under Corrections.
- **SEL-29** — "for each of the nine conditions, one query that must throw" is a plan, not vectors.
  Minimum concrete set (single era `eraStart = (0 s, slot 0, epoch 0)`, `epochSize 100`, `slotLength 1 s`,
  `eraEnd = (500 s, slot 500, epoch 5)`): `slotToEpoch' 500 → (5, 0)`; `epochToSlot' 5 → 500`;
  `epochToSlot' 6 → PastHorizon`; `slotToSlotLength 500 → PastHorizon`; `epochToSize 5 → PastHorizon`;
  `wallclockToSlot 500 s → (500, 0, 1 s)` fails in this era (needs `ESlotLength 500`) → `PastHorizon`;
  `slotToWallclock 499 → (499 s, 1 s)`; `slotToEpoch' 0`, `slotToWallclock 0` succeed; with `eraStart`
  at slot 100: `slotToEpoch' 99 → PastHorizon` (lower bound). Add the two-era case from SEL-28.
- **SEL-37** — "`[F, F + roundUpToEpoch(129600))`" is under-specified. With `F` an epoch boundary and
  Conway `epochSize = 432000`: `slotToEpochBound params nextStart (F + 129600)` gives
  `(0, 129600)` → `epochs + 1 = 1` → the appended Conway summary ends at **`F + 432000`**. For
  `TransitionUnknown (NotOrigin S)` in Babbage starting at `B` (epoch boundary): end epoch =
  `boundEpoch B + ceil((S + 1 + 129600 − B) / 432000)`.
- **SEL-34** — "a client compiled for 7 eras receiving a summary of 8" needs bytes: encode an 8-element
  `Summary` with the Haskell encoder, decode with `xs` of length 7, assert 7 `EraSummary`s and that
  queries in era 7 (index 6) still answer; also assert an empty list fails with
  `"Summary: expected at least one era summary"` (`Summary.hs:673-675`).
- **SEL-46** — has no vector. Add: with `HardForkNodeToNodeDisabled`, encoding a Shelley header throws
  `HardForkEncoderFutureEra` (`C/HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:65-66`) and
  decoding always yields the Byron (`Z`) branch (`:95-96`).
- **SEL-26** — "valid" is correct only for the consensus envelope check: `hbProtVer` is read nowhere in
  consensus except when *forging* the header view (`CC/shelley/…/Protocol/Praos.hs:118`), so a
  Babbage header declaring `(99,0)` passes `envelopeCheck` with `maxpv = 10` when the ledger view says
  `(8,0)`. Say "passes `envelopeChecks`" rather than "valid".

## Missing golden data

Every path the catalogue claims exists:

- `OC/ouroboros-consensus-protocol/test/protocol-test/Test/Consensus/Protocol/Praos/SelectView.hs` ✓
- `OC/ouroboros-consensus/src/unstable-consensus-testlib/Test/Ouroboros/Consensus/Protocol.hs` (`tests_chainOrder` at :16-33) ✓
- `OC/ouroboros-consensus/test/consensus-test/Test/Consensus/HardFork/{History,Summary,Forecast}.hs` ✓
  (History.hs property names at :102-110 and the `isPastHorizonIf` skeleton at :159-163 match the citations)
- `OC/ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Genesis/Tests/` ✓
- `OC/docs/website/contents/explanations/ticking.md` (":99 Tip invariance", ":101 Totality") ✓
- `OC/changelog.d/20260728_180216_agustin.mista_rework_summary.md` ✓
- `OC/ouroboros-consensus-cardano/golden/cardano/disk/{AnnTip,Block,ChainDepState,ExtLedgerState,HeaderHash,LedgerState}_*` ✓
- `OC/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/{Header,Block,GenTx,GenTxId,SerialisedBlock}_*` ✓
- `OC/ouroboros-consensus-cardano/golden/cardano/QueryVersion{2,3}/CardanoNodeToClientVersion{12..15}` ✓

Golden bytes re-checked with `xxd` and all match the catalogue tables (SEL-25, SEL-44, SEL-45, SEL-47):
`AnnTip_Byron 82 00 84 18 25 5820 … 17 f4` (slot 37, blockNo 23, `IsEBB = false`);
`AnnTip_Shelley 82 01 83 0e 5820 … 06` (the catalogue's "`14 06`" is the last hash byte followed by
blockNo 6 — reword); `AnnTip_Conway 82 06 83 …`; `Block_Byron_EBB 82 00 83 85`; `Block_Byron_regular
82 01 83 85`; `Block_Shelley 82 02 84`; `Block_Conway 82 07 85`; `Block_Dijkstra 82 08 86`;
`Header_Byron_regular 82 00 82 82 01 19 03 65 d8 18`; `Header_Shelley 82 01 d8 18 59 03 e4`;
`Header_Conway 82 06 d8 18 59 03 51`; `Header_Dijkstra 82 07 d8 18 59 03 51`; `LedgerState_Conway` and
`ChainDepState_Conway` begin `87`; `ExtLedgerState_Conway` begins `82 87`.

What `SelectView.hs` pins and does not pin. It runs `tests_chainOrder (Proxy @(SelectView (Praos
StandardCrypto)))` with 50× the QuickCheck budget and size ÷ 10 (`:31-40`). The generator draws
`svBlockNo`, `ptvSlotNo` in `[1, size]`, one of 10 fixed issuers, `ptvIssueNo` in `[1, 10]`, and a VRF that
is a deterministic hash of `(issuer, slot)` (`:42-83`); the `ChainOrderConfig` is drawn as
`UnrestrictedVRFTiebreaker` or `RestrictedVRFTiebreaker (1..size)` (`:86-99`). The two properties are
`prop_lawfulEqAndTotalOrd` and `shouldSwitch (preferCandidate cfg a b) ==> a < b`
(`Test/Ouroboros/Consensus/Protocol.hs:30-32`). So it pins:
(a) `Ord SelectView` is a lawful total order; (b) `preferCandidate` never switches to something that is
not `Ord`-greater, for both flavours and arbitrary `maxDist`. It does **not** pin: the *direction* of the
VRF comparison (a consistently reversed `Ord` + reversed `preferCandidate` passes), `maxDist = 5`, `<=`
vs `<`, that the ocert rule needs equal slots, the non-transitivity example, the exact `ShouldNotSwitch`
orderings, that `blockNo` is compared first, cross-era behaviour, or the TPraos/Praos field choice. It
cannot generate distinct VRFs for the same `(issuer, slot)` and never generates `maxDist = 0`. None of the
catalogue's chain-selection vectors are covered by an existing golden file; they all have to be generated.

## Gaps

1. **How the ChainDB chooses among several preferable candidates.** `chainSelection` sorts candidates
   with `sortBy (flip compareChainDiffs …)` (`C/Storage/ChainDB/Impl/ChainSel.hs:1141-1143`), validates
   the best first, and when only a proper prefix is valid re-inserts the prefix and re-sorts
   (`:1145-1160`). The sort uses `Ord` (`compareAnchoredFragments`, `C/Util/AnchoredFragment.hs:101-149`),
   not `preferCandidate` — this is the operational reason for SEL-03/SEL-07. Risk: a port that validates
   in arrival order, or that sorts with `preferCandidate`, selects a different chain when two candidates
   tie under `Ord`.
2. **`compareAnchoredFragments` empty-fragment cases** (`C/Util/AnchoredFragment.hs:118-137`) mirror
   SEL-15 but return `Ordering`; they are what BlockFetch/candidate sorting see. Not in the catalogue.
3. **ChainSync client `ForkTooDeep`.** A candidate whose intersection with our chain is more than `k`
   blocks back is a protocol violation (`C/MiniProtocol/ChainSync/Client.hs:874`, `:2198`, via
   `forksAtMostKWeight` at `C/Util/AnchoredFragment.hs:70-89`). The catalogue covers the ChainDB side
   (SEL-19) but not the peer-facing rule. Risk: a port that keeps such peers is eclipse-prone; one that
   disconnects at `< k` loses honest peers.
4. **Wrong-era header at the protocol level.** SEL-23 covers the ledger-view/envelope side; the protocol
   side is `update` in `C/HardFork/Combinator/Protocol.hs:327-340` — a `ValidateView` whose era does not
   match the ticked `HardForkChainDepState` is `HardForkValidationErrWrongEra`. Different error type,
   different layer.
5. **TPraos → Praos `ChainDepState` translation at the Alonzo→Babbage boundary**
   (`CP/Praos.hs:769-779`): `praosStatePreviousEpochNonce = epochNonce`,
   `praosStateLastEpochBlockNonce = ticknStatePrevHashNonce csTickn`, `praosStateLastSlot =
   tpraosStateLastSlot`, `praosStateOCertCounters` keyed by coerced hashes. A wrong carry-over of the
   nonces here is a total partition at mainnet epoch 365, and nothing in the catalogue mentions it.
6. **Wall clock past the horizon.** `BlockchainTime` answers `CurrentSlotUnknown` and backs off when
   `wallclockToSlot now` is `PastHorizon` (`C/BlockchainTime/WallClock/HardFork.hs:166-176`) and throws
   `SystemClockMovedBack` on backwards clock jumps (`:150-151`). The catalogue's time section stops at the
   query layer; a port that guesses a slot when the interpreter cannot answer will forge in the wrong slot.
7. **Envelope-before-protocol ordering** is asserted in SEL-20 but not cited: `validateHeader` runs
   `validateEnvelope` (`C/HeaderValidation.hs:522-523`) before `updateChainDepState` (`:529-530`). Add the
   citation. Also `validateIfCheckpoint` only fires when the header's `blockNo` is a key of the
   checkpoint map (`:436-441`) — worth a vector (mainnet ships checkpoints).
8. **Peras-weighted selection path.** `preferAnchoredCandidate`'s `otherwise` branch compares
   `weightedSelectView` of the two suffixes after the intersection (`C/Util/AnchoredFragment.hs:204-213`)
   and `takeVolatileSuffix` becomes weight-based (`C/Peras/Weight.hs:373-374`). Not live on mainnet;
   flag it so nobody bakes `length == weight` into a type.
9. **`ledgerTipSlot` vs forecast `at` for Byron** (see SEL-39 correction): Byron's `Forecast.forecastAt`
   is `NotOrigin 0` at genesis while `ledgerTipSlot` is `Origin`. Consumers that compare the two (e.g.
   the `_lemma_ledgerViewForecastAt_applyChainTick` guard `NotOrigin for >= ledgerTipSlot st`,
   `C/Ledger/SupportsProtocol.hs:86`) must not assume they agree.
10. **Stale source comment** at `C/HardFork/History/Qry.hs:359-364` ("strict upper bound") contradicts
    the code; a port that "implements the comment" reintroduces exactly the bug SEL-27 warns about.
