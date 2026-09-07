# Chain selection, the Hard Fork Combinator, and slot/time/epoch translation

Conformance edge cases for a from-scratch Java reimplementation (`cardano-bean`).

**Trees read (read-only):**

- `/Users/angerman/Projects/iohk/ouroboros-consensus` @ `0ce94ef21` (module layout is the
  *post-refactor* one: `SelectView = { svBlockNo, svTiebreakerView }`, `TiebreakerView`,
  `PraosTiebreakerView`, `ShouldSwitch`/`ReasonForSwitch`, Peras scaffolding present)
- `/Users/angerman/Projects/iohk/cardano-ledger`
- `/Users/angerman/Projects/iohk/cardano-node` @ `a38eac60b` (mainnet genesis in
  `configuration/cardano/`)

**Mainnet constants used throughout the test vectors** (from
`cardano-node/configuration/cardano/mainnet-{byron,shelley}-genesis.json`):
`k = 2160`, `f = 0.05`, Shelley `epochLength = 432000` slots of `1 s`,
Byron `k = 2160`, `slotDuration = 20000 ms`, Byron epoch = `10k = 21600` slots.
Derived: `stabilityWindow = ceil(3k/f) = 129600`,
`randomnessStabilisationWindow = ceil(4k/f) = 172800`, Byron safe zone `2k = 4320`.

Naming note: older releases (and much third-party documentation) call these types
`PraosChainSelectView` / `TPraosChainSelectView` with fields `csvChainLength`,
`csvSlotNo`, `csvIssuer`, `csvIssueNo`, `csvTieBreakVRF`. In this tree they are
`SelectView.svBlockNo` plus `PraosTiebreakerView.{ptvSlotNo, ptvIssuer, ptvIssueNo,
ptvTieBreakVRF}`. The wire/consensus semantics are what matter; the field names are
noted here so the mapping is unambiguous.

---

## Chain selection

### SEL-01: The chain order is `blockNo` first, and only *then* the protocol tiebreaker
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — `blockNo` before the tiebreaker decides which of two *valid* chains Bean follows, so a different order leaves it on a fork of its own.
- **Applies to**: all protocols, all eras
- **Behaviour**: `SelectView` is a pair of the tip's `BlockNo` and the protocol's
  `TiebreakerView`. `preferCandidate` compares `svBlockNo` first; only on `EQ` does it
  consult the tiebreaker. There is **no** slot-number comparison at the top level and no
  "total chain work"; length is measured in *blocks*, not slots.
- **Naive-implementation trap**: comparing slot numbers, or comparing `(blockNo, slotNo)`
  lexicographically, or treating the VRF tiebreaker as a global ordering that can beat a
  longer chain.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Protocol/Abstract.hs:380`
  ```haskell
  preferCandidate cfg ours cand = case compare (svBlockNo ours) (svBlockNo cand) of
    LT -> ShouldSwitch (Longer (Comparing (At (svBlockNo ours)) (At (svBlockNo cand))))
    EQ -> case preferCandidate cfg (svTiebreakerView ours) (svTiebreakerView cand) of
      ShouldSwitch r -> ShouldSwitch (SelectViewTiebreak r)
      ShouldNotSwitch e -> ShouldNotSwitch e
    GT -> ShouldNotSwitch GT
  ```
- **Consequence if wrong**: wrong chain chosen; network partition.
- **Test vector**: `ours = SelectView 100 (tb slot=50 issuerA n=1 vrf=0xFF…)`,
  `cand = SelectView 101 (tb slot=10 issuerB n=1 vrf=0x00…)` → **switch** (candidate is
  longer, tiebreaker never consulted). Reverse the block numbers → **do not switch**.
  Ground truth: `preferCandidate` in the module above; QuickCheck harness in
  `ouroboros-consensus-protocol/test/protocol-test/Test/Consensus/Protocol/Praos/SelectView.hs`.
- **Existing golden data**: NONE (property tests only).

### SEL-02: "Strictly better" — equal-preference chains never cause a switch
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — the strictly-better rule decides whether Bean switches at all; switching on `EQ` makes it oscillate between tips its peers hold still on.
- **Applies to**: all protocols
- **Behaviour**: `preferCandidate` returns `ShouldSwitch` only when the candidate is
  *strictly* preferable. Any `ShouldNotSwitch _` (including `ShouldNotSwitch EQ`) means we
  keep our current selection. The node therefore keeps whichever equally-preferable chain
  it saw first — chain selection is order-dependent, by design.
- **Naive-implementation trap**: implementing `if compare(ours, cand) <= 0 then switch`,
  i.e. switching on ties. This makes the selection depend on arrival order in a *different*
  way to the reference and lets an adversary flip a node back and forth.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Protocol/Abstract.hs:245`
  ```haskell
  -- | Compare a candidate chain to our own.
  --
  -- This method defines when a candidate chain is /strictly/ preferable to our
  -- current chain. If both chains are equally preferable, the Ouroboros class
  -- of consensus protocols /always/ sticks with the current chain.
  ```
- **Consequence if wrong**: gratuitous chain switching, block loss, divergence from the
  Frankfurt-problem mitigation the VRF tiebreaker was introduced for.
- **Test vector**: three pairs, each of which must yield `ShouldNotSwitch EQ` — an
  implementation that switches on `compare <= 0` fails all three.
  (a) Byron: `ours = SelectView 100 (PBftTiebreakerView IsEBB)`, `cand` identical.
  (b) Praos, `UnrestrictedVRFTiebreaker`: `ours = SelectView 500 (tb slot=100 issuerP n=3
      vrf=0x10)`, `cand` identical.
  (c) Praos, `RestrictedVRFTiebreaker 5`: `ours = SelectView 500 (tb slot=100 issuerA n=1
      vrf=0x30)`, `cand = SelectView 500 (tb slot=110 issuerB n=1 vrf=0x01)` →
      `ShouldNotSwitch EQ` **even though `cand < ours` under `Ord`** (SEL-03): the slots are 10
      apart, so the VRF tiebreaker is not armed. A "switch when `Ord` says `LT`"
      implementation switches here and is wrong.
- **Existing golden data**: NONE.

### SEL-03: `Ord SelectView` is **not** the same relation as `preferCandidate`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — two deliberately different relations decide switching and ranking; collapsing them changes the chain selected, not the blocks accepted.
- **Applies to**: Praos/TPraos with `RestrictedVRFTiebreaker` (Conway onwards)
- **Behaviour**: the class only requires `ours ⊏ cand ⇒ ours < cand`, not the converse.
  `Ord (PraosTiebreakerView c)` is defined by running `comparePraos` with
  `UnrestrictedVRFTiebreaker` *unconditionally*, whereas `preferCandidate` uses the
  configured flavour. `Ord` is used for prioritising/sorting candidates (initial chain
  selection, BlockFetch); `preferCandidate` decides whether to actually switch.
- **Naive-implementation trap**: implementing one `compareTo` and using it for both. A
  single relation either breaks the restricted tiebreaker (switching on far-apart slots) or
  breaks candidate sorting.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:181`
  ```haskell
  instance Crypto c => Ord (PraosTiebreakerView c) where
    compare x y =
      case comparePraos UnrestrictedVRFTiebreaker x y of
        ShouldSwitch{} -> LT
        ShouldNotSwitch o -> o
  ```
  and `…/Common.hs:187`: "IMPORTANT: This is not a 'SimpleChainOrder'; rather, there are
  'PraosTiebreakerView's @a, b@ such that @a < b@, but @'not' $ 'preferCandidate' cfg a b@".
- **Consequence if wrong**: wrong chain chosen (if `Ord` semantics leak into the switch
  decision); or degraded sync performance.
- **Test vector**: `maxDist = 5`; `a = (slot 0, issuerA, n=1, vrf=3)`,
  `c = (slot 6, issuerC, n=1, vrf=1)`, equal block numbers.
  `compare a c` (Ord) → `LT` (a < c). `preferCandidate (RestrictedVRFTiebreaker 5) a c` →
  `ShouldNotSwitch EQ`. Ground truth: the two definitions cited.
- **Existing golden data**: `ouroboros-consensus-protocol/test/protocol-test/Test/Consensus/Protocol/Praos/SelectView.hs`
  (property `Consistency with Ord`, plus `tests_chainOrder` in
  `ouroboros-consensus/src/unstable-consensus-testlib/Test/Ouroboros/Consensus/Protocol.hs:31`).

### SEL-04: The opcert-issue-number tiebreaker is armed **only** when *both* the slot and the issuer are identical
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — the arming condition decides which of two valid equal-length tips wins the tie.
- **Applies to**: Praos and TPraos, all Shelley-based eras; behaviour changed in
  `ouroboros-consensus-protocol-0.9.0.0`
- **Behaviour**: `issueNoArmed v1 v2 = ptvSlotNo v1 == ptvSlotNo v2 && ptvIssuer v1 ==
  ptvIssuer v2`. If both hold, the higher `ptvIssueNo` wins and the VRF is never consulted
  (the comment notes this case implies the VRFs coincide anyway). If only the issuer
  matches but the slots differ, the issue number is *ignored* and we fall through to the
  VRF rule.
- **Naive-implementation trap**: implementing the rule as documented in older material
  ("if the tip of each chain was issued by the same agent, prefer the higher ocert issue
  number") — that is the **pre-0.9.0.0** behaviour and is non-transitive. Also: comparing
  issuer by key *hash* vs. by raw `VKey` — the reference compares the `SL.VKey BlockIssuer`
  value itself.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:154`
  (the two comment lines below are `:152`–`:153`)
  ```haskell
  -- Only compare the issue numbers when the issuers and slots are identical.
  -- Note that this case implies the VRFs also coincide.
  issueNoArmed v1 v2 =
    ptvSlotNo v1 == ptvSlotNo v2
      && ptvIssuer v1 == ptvIssuer v2
  ```
  and `ouroboros-consensus/ouroboros-consensus-protocol/CHANGELOG.md:96` ("`A` is now
  preferred over `B` only if `A` has a higher issue number *and* (new) `A` and `B` are in
  the same slot").
- **Consequence if wrong**: network partition on the exact scenario the rule exists for
  (compromised hot key / duplicate pool identity).
- **Test vector**: equal `svBlockNo = 500`.
  (a) `ours = (slot 100, issuer P, n=3, vrf=0x10)`, `cand = (slot 100, issuer P, n=4,
      vrf=0x10)` → **switch** (`HigherOCert`).
  (b) `ours = (slot 100, issuer P, n=4, …)`, `cand = (slot 100, issuer P, n=3, …)` →
      `ShouldNotSwitch GT`.
  (c) `ours = (slot 100, issuer P, n=3, vrf=0x10)`, `cand = (slot 101, issuer P, n=9,
      vrf=0x20)` → issue number **ignored**; decided by VRF: `0x20 > 0x10` so ours has the
      lower (better) VRF → `ShouldNotSwitch GT` (do **not** switch despite `n=9`). The slot
      distance is 1, so this outcome holds under **both** flavours —
      `UnrestrictedVRFTiebreaker` and `RestrictedVRFTiebreaker 5`.
  Ground truth: `comparePraos` at `Common.hs:130`.
- **Existing golden data**: NONE (property tests only).

### SEL-05: The VRF tiebreaker prefers the **lower** VRF output
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — preferring the higher VRF output partitions Bean from the network on every multi-leader slot, with both blocks valid on both sides.
- **Applies to**: Praos and TPraos, all Shelley-based eras
- **Behaviour**: the comparison is `compare `on` Down . ptvTieBreakVRF`, i.e. the candidate
  wins when its VRF output is numerically **smaller**. `OutputVRF` compares as an unsigned
  big-endian byte string of fixed length. (UNVERIFIABLE as at 2026-09-03 from the two
  ground-truth trees: the `Ord OutputVRF` instance lives in `cardano-base`, outside them.
  Checked there anyway — `cardano-base/cardano-crypto-class/src/Cardano/Crypto/VRF/Class.hs:213-214`
  derives `Ord` on the wrapped `ByteString`, i.e. lexicographic unsigned `memcmp` order. What
  would settle it in-tree: a committed golden pair of `OutputVRF` values straddling a leading
  `0x80` byte, with the expected `Ordering`.)
- **Naive-implementation trap**: preferring the higher VRF (the "more lucky" value), or
  comparing the VRF bytes as signed values / as a `BigInteger` sign-extended from a leading
  `0x80` byte. In Java, `new BigInteger(bytes)` is **signed**; you must use
  `new BigInteger(1, bytes)` or an unsigned lexicographic byte comparison.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:134`
  ```haskell
       , (compare `on` Down . ptvTieBreakVRF) ours cand
  ...
      (False, _, True, GT) -> ShouldNotSwitch GT -- ours has better VRF
      (False, _, True, EQ) -> ShouldNotSwitch EQ
      (False, _, True, LT) -> ShouldSwitch (VRFTiebreak (Comparing …))
  ```
- **Consequence if wrong**: network partition on every multi-leader slot.
- **Test vector**: equal `svBlockNo`, different issuers, slots 100 and 102, `maxDist = 5`.
  `ours.vrf = 0x80 00 … 00`, `cand.vrf = 0x7F FF … FF` → candidate's VRF is smaller →
  **switch**. (A signed-BigInteger implementation gets this backwards, because
  `0x80…` reads as negative.)
- **Existing golden data**: NONE, and note what the one existing property test does *not* cover.
  `ouroboros-consensus-protocol/test/protocol-test/Test/Consensus/Protocol/Praos/SelectView.hs`
  runs only `tests_chainOrder`, i.e. `prop_lawfulEqAndTotalOrd` plus
  `shouldSwitch (preferCandidate cfg a b) ==> a < b`
  (`ouroboros-consensus/src/unstable-consensus-testlib/Test/Ouroboros/Consensus/Protocol.hs:30-32`):
  the ordering is a lawful `Ord` and is consistent with itself. A **consistently reversed**
  `Ord` together with a reversed `preferCandidate` passes both properties, so the test does
  **not** pin the direction of the VRF comparison. That direction has to be pinned by a vector.

### SEL-06: `RestrictedVRFTiebreaker 5` — the exact bound, and that it is symmetric and inclusive
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — the inclusive, symmetric five-slot bound decides whether the VRF tiebreak applies at all.
- **Applies to**: Conway and later Shelley-based eras (the flavour is chosen per-era by
  `isBeforeConway`); Babbage and earlier use `UnrestrictedVRFTiebreaker`
- **Behaviour**: the VRF comparison happens only when
  `slotDist(ptvSlotNo ours, ptvSlotNo cand) <= maxDist`, where `slotDist` is the *absolute*
  difference computed with unsigned-safe subtraction, and `maxDist = 5` for Conway+.
  Distance exactly 5 **does** arm the tiebreaker (`<=`, not `<`). Otherwise the result is
  `ShouldNotSwitch EQ`.
- **Naive-implementation trap**: (a) using `<` instead of `<=`; (b) computing
  `cand.slot - ours.slot` in unsigned arithmetic and underflowing when `ours` is later;
  (c) applying the restriction to *all* eras (breaks historical Byron→Babbage replay); (d)
  hard-coding "Δ = 5 seconds" rather than 5 *slots*.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:159`
  ```haskell
  vrfArmed v1 v2 = case tiebreakerFlavor of
    UnrestrictedVRFTiebreaker -> True
    RestrictedVRFTiebreaker maxDist ->
      slotDist (ptvSlotNo v1) (ptvSlotNo v2) <= maxDist

  slotDist :: SlotNo -> SlotNo -> SlotNo
  slotDist s t
    -- slot numbers are unsigned, so have to take care with subtraction
    | s >= t = s - t
    | otherwise = t - s
  ```
  and `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Config.hs:87`
  ```haskell
  shelleyVRFTiebreakerFlavor
    | isBeforeConway (Proxy @era) = UnrestrictedVRFTiebreaker
    | otherwise =
        -- See 'RestrictedVRFTiebreaker' for context. 5 slots is the "usual" value
        -- we consider when talking about the maximum propagation delay.
        RestrictedVRFTiebreaker 5
  ```
  `isBeforeConway` is `eraProtVerLow @era < eraProtVerLow @ConwayEra`
  (`…/shelley/Ouroboros/Consensus/Shelley/Eras.hs:153`).
- **Consequence if wrong**: network partition (a wrong tiebreak silently forks).
- **Test vector**: equal block numbers, different issuers, Conway config.
  (a) `ours.slot = 100`, `cand.slot = 105`, `cand.vrf < ours.vrf` → distance 5 → **switch**.
  (b) `ours.slot = 100`, `cand.slot = 106`, `cand.vrf < ours.vrf` → distance 6 →
      `ShouldNotSwitch EQ`.
  (c) `ours.slot = 106`, `cand.slot = 100` → distance 6 (not `SlotNo` underflow) →
      `ShouldNotSwitch EQ`.
- **Existing golden data**: NONE, and the existing property test pins neither constant.
  `…/Test/Consensus/Protocol/Praos/SelectView.hs:86-99` draws the flavour as
  `UnrestrictedVRFTiebreaker` or `RestrictedVRFTiebreaker (1..size)`, so it never pins
  `maxDist = 5`, never generates `maxDist = 0`, and — because `prop_lawfulEqAndTotalOrd` and
  the `Ord`-consistency property hold for `<` just as they do for `<=` — never distinguishes
  `<=` from `<` at a distance of exactly `maxDist`. Both must be pinned by a vector.

### SEL-07: The restricted tiebreaker makes the chain order **non-transitive** — deliberately
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) for the relation — Bean must reproduce the non-transitive order pairwise against its current chain — and MECHANISM-FREE for the implementation, with one prohibition: `preferCandidate` must never be handed to a `Comparator`, `TreeSet` or sort, all of which require transitivity.
- **Applies to**: Conway+
- **Behaviour**: with `maxDist = 5`, three views `a(slot 0, vrf 3)`, `b(slot 3, vrf 2)`,
  `c(slot 6, vrf 1)` (pairwise different issuers) satisfy `preferCandidate a b` and
  `preferCandidate b c` but **not** `preferCandidate a c`.
- **Naive-implementation trap**: putting candidate chains into a Java `TreeSet` /
  `Collections.sort` with `preferCandidate` as the comparator. `java.util.Comparator`
  requires transitivity; `TimSort` throws `IllegalArgumentException: Comparison method
  violates its general contract!` or silently mis-sorts. Sorting must use the *`Ord`*
  relation (SEL-03), which **is** a total order; only the final "should I switch?" decision
  uses `preferCandidate`.
  Stated as a prohibition, because this is what the non-transitivity forbids: **an
  implementation must never use `preferCandidate` as a `java.util.Comparator`** — not in
  `Collections.sort`/`List.sort`, not in `TreeSet`/`TreeMap`, not in a `PriorityQueue`, not
  behind `Comparator.comparing`. Every one of those contracts requires a transitive order, and
  this order is deliberately not transitive. Candidates are compared **pairwise against the
  current chain** and never sorted by `preferCandidate`; where the reference does sort
  candidates it sorts by `Ord` (SEL-58), which is total.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:213`
  ```haskell
  -- === Non-transitivity of 'RestrictedVRFTiebreaker'
  --
  -- When using @cfg = 'RestrictedVRFTiebreaker' maxDist@, the chain order is not
  -- transitive. …
  -- Then we have @'preferCandidate' cfg a b@ and @'preferCandidate' b c@, but
  -- __not__ @'preferCandidate' a c@ (despite @a < c@).
  ```
- **Consequence if wrong**: crash (`TimSort` contract violation) or wrong chain chosen.
- **Test vector**: `cfg = RestrictedVRFTiebreaker 5`, equal `svBlockNo`, three pairwise
  distinct issuers A/B/C, `ptvIssueNo = 1` throughout:
  `a = (slot 0, A, vrf 3)`, `b = (slot 3, B, vrf 2)`, `c = (slot 6, C, vrf 1)`.
  - `preferCandidate cfg a b` → `ShouldSwitch (VRFTiebreak (Comparing 3 2))` (distance 3, armed)
  - `preferCandidate cfg b c` → `ShouldSwitch (VRFTiebreak (Comparing 2 1))` (distance 3, armed)
  - `preferCandidate cfg a c` → `ShouldNotSwitch EQ` (distance 6, **not** armed)
  - `compare a c` (the `Ord` relation of SEL-03) → `LT`, and sorting `[c, a, b]` by `Ord`
    gives `[a, b, c]` — the total order a Java `Comparator` may legitimately use.
  The same triple is already worked out in `conformance/vectors/chainsel/SEL-06.json`, case
  `the-order-is-deliberately-non-transitive`; keep the two in step.
- **Existing golden data**: NONE, and the existing property test cannot reach this case.
  `SelectView.hs:71-83` derives each generated VRF deterministically from `(issuer, slot)`, and
  neither `prop_lawfulEqAndTotalOrd` (a property of `Ord`, which *is* transitive) nor the
  `Ord`-consistency property is falsified by `preferCandidate` being non-transitive. The
  non-transitivity is untested in the reference tree.

### SEL-08: There is **no** self-issued tiebreaker any more — but there used to be
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the self-issued tiebreaker was introduced 2020-07-01 (PR #2348) and removed 2022-04-20 (PR #3688, authored 2022-03-23)
- **Deviation**: MUST-INHERIT (selection) — self-issuance no longer breaks ties, so reinstating it selects a different chain from every peer at equal length.
- **Applies to**: all Shelley-based eras from `ouroboros-network` PR #3688 (merged
  **2022-04-20**) onwards; the rule was present from PR #2348 (merged **2020-07-01**) until
  then
- **Behaviour**: the current `PraosTiebreakerView` has **no** self-issued field. The
  `isSelfIssued` / `WhetherSelfIssued` machinery that survives in the tree is used purely
  for *metrics* (`BlockSupportsMetrics`), never for chain selection. The rule was removed
  because chain selection must be **objective** — every node must reach the same verdict on
  the same pair of headers, which a "did *I* mint this?" predicate cannot be.
- **Naive-implementation trap**: reading older documentation or the 2020–2022 source and
  implementing the four-level order
  `(1) length, (2) prefer own block when slots equal, (3) ocert issue no, (4) VRF`. A node
  that prefers its own blocks at equal length is subjectively biased and will disagree with
  every other node.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Block/SupportsMetrics.hs:24`
  ```haskell
  -- For example, we use 'isSelfIssued' to help Stake Pool Operators monitor how
  ```
  and the rationale at
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Block/SupportsDiffusionPipelining.hs:131`
  ```haskell
  -- The 'TentativeHeaderState' must have bounded size, and
  -- 'applyTentativeHeaderView' must be efficient and /objective/ (different nodes
  -- must agree on its result for the same header and state).
  --
  -- As a historical example for establishing objectivity, see the [removal of the
  -- isSelfIssued tiebreaker in the chain order](…/pull/3688/commits/6bfeaf687…).
  ```
  Removal commit in this repo's history: `6bfeaf687 "Shelley: remove isSelfIssued
  tiebreaker"`, **authored 2022-03-23** (Alexander Esgen) and **merged 2022-04-20** as part of
  ouroboros-network PR #3688 (`1f6433d0d Merge #3688`); the 2022-04-20 committer date on
  `6bfeaf687` is the rebase, not the authorship. The diff deletes `SelfIssued`/`NotSelfIssued`,
  the field `csvSelfIssued` and `whenSame csvSlotNo (compare `on` csvSelfIssued)` from
  `TPraosChainSelectView`. The rule had been **introduced** by `6ea23ff84 "Shelley: prefer
  self-produced blocks during chain selection"`, authored 2020-06-30 and merged **2020-07-01**
  as `3f54b95df Merge #2348`.
- **Consequence if wrong**: network partition; the node's selection is not reproducible by
  its peers.
- **Test vector**: equal `svBlockNo = 500`. The harness marks `ours` with a
  `selfIssued = true` flag that a conforming implementation must **ignore**:
  `ours = (slot 100, issuer A, n=1, vrf=0x40, selfIssued)`,
  `cand = (slot 100, issuer B, n=1, vrf=0x20)` → **switch** (`VRFTiebreak`; `0x20 < 0x40`).
  This is the discriminating case: the 2020–2022 order — `whenSame csvSlotNo (compare `on`
  csvSelfIssued)` ahead of the ocert and VRF steps — keeps `ours` here, while the current
  order switches. SEL-04 (a) cannot tell the two implementations apart, because there the two
  issuers are equal; keep it as the same-issuer variant.
  Ground truth: absence of any self-issued field in `PraosTiebreakerView`
  (`…/Praos/Common.hs:83`).
- **Existing golden data**: NONE.

### SEL-09: TPraos and Praos tiebreak on **different** VRF values
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — TPraos's `bheaderL` is a separate VRF evaluation, not a range-extended value; range extension exists only in Praos
- **Deviation**: MUST-INHERIT (selection) — each protocol family tiebreaks on a different VRF field, so using one field for both puts Bean on the other fork at every Shelley–Alonzo or Babbage+ tie.
- **Applies to**: TPraos (Shelley, Allegra, Mary, Alonzo) vs Praos (Babbage, Conway,
  Dijkstra)
- **Behaviour**: the tiebreaker VRF is `pTieBreakVRFValue`, and it is a *different field of
  a differently-shaped header* in each protocol:
  - TPraos (Shelley..Alonzo): `certifiedOutput . bheaderL . bhbody` — the **leader** VRF
    output. In these headers that is a **separate VRF evaluation**, not a derivative of any
    other field: the header carries two independent certified VRF values, `bheaderEta ::
    CertifiedVRF (VRF c) Nonce` over the seed `mkSeed seedEta slot epochNonce` and `bheaderL ::
    CertifiedVRF (VRF c) Natural` over `mkSeed seedL slot epochNonce`, with
    `seedEta = mkNonceFromNumber 0` and `seedL = mkNonceFromNumber 1`. **Nothing is
    range-extended in TPraos**; `bheaderL` *is* the value compared against the leader
    threshold.
  - Praos (Babbage+): `certifiedOutput . hbVrfRes . headerBody` — the single **unified** VRF
    output, taken **before** range extension. A Babbage+ header carries exactly one certified
    VRF value, `hbVrfRes :: CertifiedVRF (VRF crypto) InputVRF`, from which range extension
    derives `vrfLeaderValue` (used by `meetsLeaderThreshold`) and `vrfNonceValue` (the evolving
    nonce). The tiebreak value is the raw `hbVrfRes` output — it is **not**
    `vrfLeaderValue hbVrfRes`.
  Range extension is therefore a Praos-only construction, and the two protocols tiebreak on
  values that are not merely different fields but different *kinds* of value: a second VRF
  evaluation in TPraos, an un-extended first one in Praos.
- **Naive-implementation trap**: using one "the VRF in the header" accessor for both header
  formats; range-extending the Babbage/Conway `hbVrfRes` and tiebreaking on
  `vrfLeaderValue` (that is a different byte string — the leader value is a hash *of* the VRF
  output); or, in the other direction, assuming TPraos's `bheaderL` can be recovered from
  `bheaderEta` by some extension (it cannot: they are two independent VRF evaluations over
  different seeds). The TPraos choice was also unintentional (it biases small pools) but is now
  consensus-relevant history.
- **Evidence**:
  `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/TPraos.hs:139`
  ```haskell
  -- As this is the leader VRF value, which is used for slot election in the
  -- first place, it gives an advantage to smaller pools in a multi-leader slot.
  -- This was not an intentional decision, see …/issues/4051 …
  pTieBreakVRFValue = certifiedOutput . SL.bheaderL . SL.bhbody
  ```
  `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/Praos.hs:142`
  ```haskell
  -- This is the "unified" VRF value, prior to range extension which yields e.g.
  -- the leader VRF value used for slot election.
  pTieBreakVRFValue = certifiedOutput . hbVrfRes . headerBody
  ```
  The two header shapes, in the ledger:
  `cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:151-153`
  (`bheaderEta` and `bheaderL` as two separate `CertifiedVRF` fields), `:406-409`
  (`seedEta`/`seedL`) and `:410-430` (`mkSeed`), with the leader evaluation itself at
  `cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/API.hs:632`
  (`VRF.evalCertified () (mkSeed seedL slotNo epochNonce) key`) and the corresponding check at
  `cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:177`
  and `:185`; versus
  `cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:98`
  (the single `hbVrfRes`). Range extension is defined only for Praos:
  `cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/Praos/VRF.hs:10-17` (module
  header) with `vrfLeaderValue` at `:110-117` and `vrfNonceValue` at `:121-134`; consensus uses
  them at
  `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:535`
  (nonce) and `:553-554` (leader threshold).
- **Consequence if wrong**: network partition on every Shelley..Alonzo replay tie and on
  every Babbage+ tie.
- **Test vector**: decode the two golden headers that already exist in the tree —
  `ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_Alonzo`
  (begins `82 04 d8 18 59 03 e4 …`) and `…/Header_Babbage` (begins `82 05 d8 18 59 03 51 …`)
  — and assert:
  - Alonzo: `tiebreakVRF(hdr) == certifiedOutput (bheaderL (bhbody hdr))`, **and** that it is
    *not* `certifiedOutput (bheaderEta (bhbody hdr))`;
  - Babbage: `tiebreakVRF(hdr) == certifiedOutput (hbVrfRes (headerBody hdr))`, **and** that it
    differs from both `vrfLeaderValue (hbVrfRes …)` and `vrfNonceValue (hbVrfRes …)`.
  The four expected byte strings are not golden today; generate them once with the Haskell
  decoder and commit them.
- **Existing golden data**: `ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_*`
  (headers only; the extracted VRF values are not themselves golden).

### SEL-10: Cross-era ties between **Byron and any Shelley-based era** are always `EQ`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — a Byron-versus-Shelley tie must resolve `EQ`, i.e. no switch, at the most-replayed boundary on the chain.
- **Applies to**: the Byron/Shelley boundary of `CardanoBlock`
- **Behaviour**: `hardForkChainSel` for Cardano pairs Byron with every Shelley-based era
  using `NoTiebreakerAcrossEras`, which short-circuits to `EQ` / `ShouldNotSwitch EQ`
  without looking at either tiebreaker. Every Shelley-based pair (including
  TPraos-vs-Praos, e.g. Alonzo vs Babbage) uses `SameTiebreakerAcrossEras`.
- **Naive-implementation trap**: (a) trying to compare a `PBftTiebreakerView` with a
  `PraosTiebreakerView` by some invented rule such as "newer era wins"; (b) crashing on the
  mixed case.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/CanHardFork.hs:175`
  ```haskell
  hardForkChainSel =
    -- Byron <-> Shelley, ...
    TCons (SOP.hpure NoTiebreakerAcrossEras)
    -- Inter-Shelley-based
    $ Tails.hcpure (Proxy @(HasPraosTiebreakerView c)) SameTiebreakerAcrossEras
  ```
  and `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Protocol/ChainSel.hs:144`
  ```haskell
    NoTiebreakerAcrossEras ->
      -- We would compare NoTiebreak vs NoTiebreak but this will always result
      -- in EQ and ShouldNotSwitch
      case mode of
        AcrossEraCompare -> EQ
        AcrossEraPreferCandidate -> ShouldNotSwitch EQ
  ```
- **Consequence if wrong**: wrong chain chosen right at the Byron→Shelley hard fork
  (mainnet epoch 208, slot 4492800) — the most-replayed boundary in the chain.
- **Test vector**: `ours = SelectView 4490000 (PBftTiebreakerView IsNotEBB)` (a Byron tip),
  `cand = SelectView 4490000 (PraosTiebreakerView { ptvSlotNo = 4492800, ptvIssuer = P,
  ptvIssueNo = 1, ptvTieBreakVRF = 0x00… })` (a Shelley tip) → `ShouldNotSwitch EQ`. Swap the
  roles → `ShouldNotSwitch EQ` again, and `compare` → `EQ` in both directions
  (`…/HardFork/Combinator/Protocol/ChainSel.hs:144-149`). The candidate's VRF is the smallest
  representable value and its slot is far ahead of ours: any implementation that reaches for a
  tiebreaker across the Byron boundary switches here.
- **Existing golden data**: NONE.

### SEL-11: Cross-era Shelley ties use the **newer** era's `ChainOrderConfig`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — the newer era's config decides whether the restricted tiebreaker is armed for a tie that straddles the boundary.
- **Applies to**: the Babbage/Conway boundary (the only place where the flavour differs
  between two Shelley-based eras)
- **Behaviour**: when the two tips are in different eras, `acrossEras` uses the
  `ChainOrderConfig` of the **later** era. So a Babbage tip compared with a Conway tip uses
  Conway's `RestrictedVRFTiebreaker 5`, even though a Babbage-vs-Babbage comparison uses
  `UnrestrictedVRFTiebreaker`. When both tips are in the same era, that era's config is
  used (`goBoth`'s `(Z a, Z b)` case).
- **Naive-implementation trap**: using the config of *our* tip's era, or of the candidate's
  era, or of the node's current era.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Protocol/ChainSel.hs:38`
  ```haskell
  -- | Two eras using the same 'TiebreakerView', so use the corresponding
  -- (identical) tiebreaker.
  --
  -- We use the 'ChainOrderConfig' of the 'TiebreakerView' in the newer era
  -- (with the intuition that newer eras are generally "preferred") when
  -- invoking 'compareChains'. However, this choice is arbitrary; …
  ```
  and the argument-flipping at `…/ChainSel.hs:188`
  ```haskell
    (Z a, S b) -> goOne KeepArgs a cfgs fs b
    (S a, Z b) -> goOne FlipArgs b cfgs fs a
  ```
- **Consequence if wrong**: network partition at the Babbage→Conway boundary.
- **Test vector**: equal block numbers; `ours = Babbage tip (slot 100, vrf 0x20)`,
  `cand = Conway tip (slot 110, vrf 0x10)`. With Conway's config (correct) → slot distance
  10 > 5 → `ShouldNotSwitch EQ`. With Babbage's config (wrong) → **switch**.
- **Existing golden data**: NONE.

### SEL-12: The `FlipArgs` path must preserve `ours`/`cand` orientation
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — flipping the arguments inverts the preference, so the SOP plumbing decides the tip at an era boundary.
- **Applies to**: HFC cross-era selection
- **Behaviour**: when `ours` is in a later era than `cand`, the SOP walk reaches the pair
  with the arguments swapped, and `maybeFlip` restores the orientation before calling
  `preferCandidate`/`compare`. `preferCandidate` is *asymmetric*, so the flip is
  load-bearing: `preferCandidate cfg x y` is not `invert (preferCandidate cfg y x)`.
- **Naive-implementation trap**: writing `compare(a, b)` in a symmetric helper and forgetting
  which of the two arguments is "ours"; or assuming `ShouldNotSwitch GT` and `ShouldSwitch`
  are mirror images.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Protocol/ChainSel.hs:159`
  (`:158` is the `where` shown below)
  ```haskell
   where
    maybeFlip :: (b -> b -> r) -> b -> b -> r
    maybeFlip = case flipArgs of
      KeepArgs -> id
      FlipArgs -> flip
  ```
- **Consequence if wrong**: wrong chain chosen exactly at era boundaries.
- **Test vector**: a *unit* vector for the SOP plumbing, not a reachable chain state — two
  blocks in the same slot cannot be in different eras on a real chain. `ours = Conway
  (slot 100, issuer P, n=4)`, `cand = Babbage (slot 100, issuer P, n=3)` →
  `ShouldNotSwitch GT` (ours is better). Swapping the roles must give
  `ShouldSwitch (HigherOCert …)`.
- **Existing golden data**: NONE.

### SEL-13: Byron's tiebreaker is "EBB beats non-EBB at equal block number"
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — the EBB preference decides which tip a Byron replay settles on.
- **Applies to**: Byron (PBFT)
- **Behaviour**: `PBftTiebreakerView` carries only `IsEBB`. Because an EBB shares its block
  number with its predecessor, a chain ending in an EBB with block number `n` is *longer*
  than a chain ending in a regular block with block number `n`, so `IsEBB` scores 1 and
  `IsNotEBB` scores 0, higher wins. It is a `SimpleChainOrder`, so `preferCandidate` is just
  `ours < cand`.
- **Naive-implementation trap**: giving Byron `NoTiebreaker`, which makes an EBB-tipped
  chain and a regular-block-tipped chain at the same block number equally preferable and
  loses a block.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Protocol/PBFT.hs:157`
  ```haskell
  instance Ord PBftTiebreakerView where
    compare (PBftTiebreakerView lIsEBB) (PBftTiebreakerView rIsEBB) =
      score lIsEBB `compare` score rIsEBB
     where
      score :: IsEBB -> Int
      score IsEBB = 1
      score IsNotEBB = 0
  ```
- **Consequence if wrong**: wrong chain chosen during Byron replay.
- **Test vector**: `ours = (blockNo 100, IsNotEBB)`, `cand = (blockNo 100, IsEBB)` →
  **switch**. Reverse → `ShouldNotSwitch GT`.
- **Existing golden data**: `ouroboros-consensus-cardano/golden/cardano/disk/Block_Byron_EBB`
  and `Block_Byron_regular`.

### SEL-14: `compareHeadBlockNo` on fragments is knowingly wrong for EBBs
- **Severity**: COSMETIC (the review graded this "INFO"; it is a warning, not a conformance requirement)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — this helper never decides selection; the finding is a prohibition on reusing it as the selection predicate, and Bean's own fragment-priority helper may be exact.
- **Applies to**: Byron
- **Behaviour**: `compareHeadBlockNo = compare `on` AF.headBlockNo` compares only the head
  block numbers and therefore reports `EQ` for an EBB-tipped fragment versus a
  regular-block-tipped fragment with the same block number, even though one should be
  preferred. This is documented as an accepted imprecision, *not* the chain-selection rule
  — the real decision goes through `preferAnchoredCandidate`/`selectView`.
- **Naive-implementation trap**: reusing a "compare fragments by head block number" helper
  as the chain-selection predicate.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/AnchoredFragment.hs:47`
  ```haskell
  -- Note that an EBB can share its @BlockNo@ with another regular block. If
  -- such an EBB is the head of one fragment and the regular block with the same
  -- @BlockNo@ is the head of the other fragment, then this function will say
  -- they are 'EQ', while in fact one fragment should be preferred over the
  -- other.
  ```
- **Consequence if wrong**: (only) suboptimal fetch/priority decisions; but using it for
  selection would cause a wrong chain choice.
- **Test vector**: N/A — assert that your fragment-priority helper is *not* the selection
  predicate.
- **Existing golden data**: NONE.

### SEL-15: Empty-fragment cases in `preferAnchoredCandidate` are not "length 0 vs length n"
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — the empty-fragment cases decide switch-or-stall against an anchor, and a length comparison gets them backwards.
- **Applies to**: ChainDB chain selection, all eras
- **Behaviour**: fragments are *anchored*; comparing them requires the precondition that
  they intersect. The four cases are:
  - both empty → `ShouldNotSwitch EQ`;
  - candidate empty (ours non-empty) → `ShouldNotSwitch GT` (never switch to an empty
    candidate);
  - ours empty, candidate non-empty → switch **iff** the candidate's tip is not exactly our
    anchor point (otherwise the two fragments denote the same chain → `ShouldNotSwitch EQ`);
  - both non-empty → compare `selectView` of the two tips.
- **Naive-implementation trap**: comparing `fragment.size()`; or treating "ours is empty"
  as "ours has length 0, so anything wins" — that switches to a chain we are already on.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/AnchoredFragment.hs:186`
  ```haskell
  preferAnchoredCandidate cfg weights ours cand
    | isEmptyPerasWeightSnapshot weights =
        assertWithMsg (precondition ours cand) $
          case (ours, cand) of
            (Empty _, Empty _) -> ShouldNotSwitch EQ
            (_, Empty _) -> ShouldNotSwitch GT
            (Empty ourAnchor, _ :> theirTip) ->
              if blockPoint theirTip /= castPoint (AF.anchorToPoint ourAnchor)
                then ShouldSwitch (Right $ Longer …)
                else ShouldNotSwitch EQ
  ```
- **Consequence if wrong**: stall or spurious re-selection loop.
- **Test vector**: `ours = Empty (anchor = point P)`, `cand = fragment whose tip is exactly
  P` → `ShouldNotSwitch EQ`. Same `ours`, `cand` tip = successor of P → **switch**.
- **Existing golden data**: NONE.

---

## `k`, rollback, the immutable tip

### SEL-16: `k` counts **blocks**, never slots, and the immutable tip is the anchor of a fragment of length ≤ `k`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the `k`-block fragment is anchored at block #0, and the ImmutableDB copy is asynchronous
- **Deviation**: MUST-INHERIT (selection) — `k` counted in blocks bounds which rollbacks Bean will follow, so counting slots either refuses a chain the network took or follows one past the immutable tip.
- **Applies to**: all eras
- **Behaviour**: `SecurityParam { maxRollbacks :: NonZero Word64 }`; `k = 1` means "we can
  roll back at most one block". The ChainDB's *current chain* is the suffix of the selection
  that is at most `k` blocks long; its **anchor** is the immutable tip `i`. `chainSelectionForBlock`
  asserts `AF.length curChain <= k`. The current chain may be *shorter* than `k` when the
  whole chain is shorter or the VolatileDB was truncated.
- **Naive-implementation trap**: interpreting `k` as slots (mainnet `k = 2160` blocks
  ≈ 43200 slots at `f = 0.05`, a 20× error); or asserting the fragment is always exactly
  `k` long; or treating the immutable tip as "`k` slots ago".
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Config/SecurityParam.hs:27`
  ```haskell
  -- NOTE: This talks about the number of /blocks/ we can roll back, not
  -- the number of /slots/.
  newtype SecurityParam = SecurityParam {maxRollbacks :: NonZero Word64}
  ```
  and `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:635`
  ```haskell
  -- The current chain we're working with here is not longer than @k@ blocks
  -- (see 'getCurrentChain' and 'cdbChain'), which is easier to reason about
  -- when doing chain selection, etc.
  assert (fromIntegral (AF.length curChain) <= unNonZero k) pure ()
  ```
  `getCurrentChain` is `takeVolatileSuffix weights k` applied to the in-memory chain
  (`…/Storage/ChainDB/Impl/Query.hs:155-159`), which with Peras disabled is exactly
  `AF.anchorNewest k` (`…/Peras/Weight.hs:369-372`). Copying the blocks that fall off the
  front into the ImmutableDB is done by a **background thread**, not by chain selection
  (`…/Storage/ChainDB/Impl/ChainSel.hs:687-690`).
- **Consequence if wrong**: either an unbounded VolatileDB / unsafe deep rollbacks, or
  refusing legitimate rollbacks (stall).
- **Test vector**: a selection of 2161 blocks #0..#2160 with `k = 2160`. `getCurrentChain` must
  return the 2160-block fragment **#1..#2160 anchored at #0** — assert
  `AF.length == 2160` and `AF.anchorBlockNo == 0`. ("Anchored at block #1" is wrong; the anchor
  is the immutable tip, which is the block at height `tipHeight − 2160`.) Block #0 is
  *eventually* present in the ImmutableDB, because the copy is asynchronous: assert it with a
  wait, never synchronously after the `addBlock` returns.
- **Existing golden data**: NONE.

### SEL-17: A block whose block number is **weakly** ≤ the immutable tip's is ignored — except for an EBB at equality
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — the weak `<=` with its EBB exception decides which blocks can still enter the candidate set at all.
- **Applies to**: all eras (the EBB carve-out matters for Byron)
- **Behaviour**: `olderThanImmTip hdr immBlockNo` returns `True` (ignore) when
  `NotOrigin bNo <= immBlockNo`, i.e. equality also counts as too old — *unless* the header
  is an EBB whose block number equals the immutable tip's, in which case it is accepted.
- **Naive-implementation trap**: using `<` instead of `<=`, or omitting the EBB carve-out
  (which then makes an empty/corrupt VolatileDB unrecoverable at a Byron epoch boundary).
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:574`
  ```haskell
  olderThanImmTip hdr immBlockNo
    | NotOrigin bNo == immBlockNo
    , headerToIsEBB hdr == IsEBB =
        False
    | otherwise =
        NotOrigin bNo <= immBlockNo
   where
    bNo = blockNo hdr
  ```
- **Consequence if wrong**: stall (cannot adopt the EBB after VolatileDB corruption) or
  wasted work on already-immutable blocks.
- **Test vector**: `immBlockNo = 100`. Regular header with `blockNo = 100` → ignored.
  EBB with `blockNo = 100` → **not** ignored. Regular header with `blockNo = 101` → not
  ignored.
- **Existing golden data**: NONE.

### SEL-18: A candidate is discarded when the rollback is heavier than the new suffix — the check is `>`, not `>=`
- **Severity**: CONSENSUS-CRITICAL (re-graded from VALIDITY by the review of 2026-09-03)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — the strict `>` decides whether the VRF tiebreaker ever applies to a real fork, so `>=` diverges chronically at equal length.
- **Applies to**: all eras
- **Behaviour**: `rollbackExceedsSuffix weights curChain (ChainDiff nbRollback suffix)` is
  `weightOf (AF.anchorNewest nbRollback curChain) > weightOf suffix`. With Peras disabled,
  "weight" is just length, so a fork that rolls back `n` blocks and adds exactly `n` is
  **kept** as a candidate (it may still win on the tiebreaker) — only a strictly shorter
  result is filtered out here.
- **Naive-implementation trap**: filtering with `>=` (dropping equal-length forks, so the
  VRF tiebreaker can never fire across a fork) — the single most likely way to silently
  disable the tiebreaker entirely.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Fragment/Diff.hs:90`
  ```haskell
  rollbackExceedsSuffix weights curChain (ChainDiff nbRollback suffix) =
    weightOf suffixToRollBack > weightOf suffix
   where
    suffixToRollBack = AF.anchorNewest nbRollback curChain
  ```
- **Consequence if wrong**: the Praos VRF tiebreaker never applies to real forks → chronic
  divergence from the rest of the network at equal length.
- **Test vector**: current chain `… A B` (2 blocks after the intersection); candidate
  `… A' B'` (rollback 2, suffix 2) → **not** filtered; it then goes to
  `preferAnchoredCandidate`. Candidate `… A'` (rollback 2, suffix 1) → filtered.
- **Existing golden data**: NONE.

### SEL-19: `switchTo` is allowed to roll back only within the current fragment; deeper is a hard error
- **Severity**: CONSENSUS-CRITICAL (re-graded from VALIDITY by the review of 2026-09-03)
- **Verified**: CORRECTED by review 2026-09-03 — the cited `error` is an unreachable-case guard; an unreachable block yields no candidate and is traced `StoreButDontChange`
- **Deviation**: MUST-INHERIT (selection) — the rollback bound is what makes the immutable prefix immutable; exceeding it rewrites history no peer will follow.
- **Applies to**: all eras
- **Behaviour**: a rollback past the immutable tip is prevented **by construction**, not by a
  rejection. Candidates are only ever built from
  `Paths.isReachable lookupBlockInfo curChain p`, where `curChain` is the current-chain
  fragment — capped at `k` blocks and anchored at the immutable tip (SEL-16). `isReachable`
  returns a `ChainDiff` **iff** the block is on that fragment; a block whose ancestry leaves the
  fragment produces **no candidates** (`| otherwise -> pure []`), so `TrySwitchToAFork` is never
  traced, no `ChainDiff` is built, and the block is traced `StoreButDontChange` and simply stays
  in the VolatileDB. Nothing is "rejected" and no rollback is attempted.
  The `error` further down `validateCandidate` is an **unreachable-case guard**, not the
  rejection path: it sits under `ValidateExceededRollBack{}` with the comment "Impossible: …
  the candidates we construct must connect to the immutable tip".
- **Naive-implementation trap**: allowing a rollback past the immutable tip because the
  ImmutableDB still has the blocks; or building candidates first and *then* checking the
  rollback depth, which turns an impossible state into a reachable error path (and, if the
  check is wrong, into a deep rollback).
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:751-766`
  ```haskell
        -- The block is reachable from the current selection and it doesn't fit
        -- after the current selection
        | Just diff <- Paths.isReachable lookupBlockInfo curChain p -> do
            lift $ traceWith addBlockTracer $ TrySwitchToAFork p diff
            …
        -- We cannot reach the block from the current selection.
        | otherwise -> pure []
  ```
  with `isReachable`'s contract at
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Paths.hs:385-393`
  ("A 'ChainDiff' is returned iff @P@ is on the chain fragment") and the `StoreButDontChange`
  trace at `…/ChainSel.hs:671` and `:685`. The unreachable-case guard is at
  `…/ChainSel.hs:1308-1312`
  ```haskell
      ValidateExceededRollBack{} ->
        -- Impossible: we asked the LedgerDB to roll back past the immutable
        -- tip, which is impossible, since the candidates we construct must
        -- connect to the immutable tip.
        error "found candidate requiring rolling back past the immutable tip"
  ```
  and the ChainSync client's analogous peer-facing invariant at
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1807-1809`
  (`"intersection not within last k blocks: "`); see SEL-60 for the peer-facing rule itself.
- **Consequence if wrong**: catastrophic — immutable history rewritten.
- **Test vector**: `k = 5`, a selection of 10 blocks #0..#9, so the current fragment is
  #5..#9 anchored at #4. Add a block whose predecessor is #3 (i.e. a fork intersecting 6 blocks
  back). Expected: **no** `ChainDiff` is built, `TrySwitchToAFork` is **not** traced, the trace
  is `StoreButDontChange`, the selection is unchanged, and the block remains in the VolatileDB
  (it may become reachable later). Do **not** expect an exception or a "rejected" verdict.
- **Existing golden data**: NONE.

---

## Header validation

### SEL-20: `validateEnvelope` check order is blockNo, then slotNo, then prevHash, then checkpoints, then era-specific
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — every order rejects the same headers; only which envelope error is reported, and hence how the peer is punished, depends on it.
- **Applies to**: all eras
- **Behaviour**: exactly this order, short-circuiting on the first failure:
  1. `actualBlockNo == expectedBlockNo` else `UnexpectedBlockNo expected actual`
  2. `actualSlotNo >= expectedSlotNo` else `UnexpectedSlotNo expected actual`
  3. `checkPrevHash'` else `UnexpectedPrevHash oldTipHash actualPrevHash`
  4. checkpoint match (`CheckpointMismatch blockNo expected actual`)
  5. `additionalEnvelopeChecks` wrapped in `OtherHeaderEnvelopeError`
  Then, in `validateHeader`, the protocol part (`updateChainDepState`) runs — envelope
  errors always precede protocol errors.
- **Naive-implementation trap**: checking the previous hash first (the intuitive order), so
  a header with a wrong block number *and* a wrong prev hash reports a different error —
  which matters for the ChainSync client's peer-punishment and for test conformance.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:377`
  ```haskell
  validateEnvelope cfg ledgerView oldTip hdr = do
    unless (actualBlockNo == expectedBlockNo) $ throwError $ UnexpectedBlockNo …
    unless (actualSlotNo >= expectedSlotNo) $ throwError $ UnexpectedSlotNo …
    unless (checkPrevHash' (annTipHash <$> oldTip) actualPrevHash) $ throwError $ UnexpectedPrevHash …
    validateIfCheckpoint (topLevelConfigCheckpoints cfg) hdr
    withExcept OtherHeaderEnvelopeError $ additionalEnvelopeChecks cfg ledgerView hdr
  ```
  The envelope-before-protocol ordering is `validateHeader` itself, at
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:521-535`:
  ```haskell
  validateHeader cfg ledgerView hdr st = do
    withExcept HeaderEnvelopeError $
      validateEnvelope cfg ledgerView (untickedHeaderStateTip st) hdr
    chainDepState' <-
      withExcept HeaderProtocolError $
        updateChainDepState … (validateView (configBlock cfg) hdr) (blockSlot hdr) …
  ```
  Step 4 is conditional; see SEL-64 for when it fires at all.
- **Consequence if wrong**: differing error classification → wrong peer punishment; tests
  disagree.
- **Test vector**: header with `blockNo = tip.blockNo + 2` *and* `prevHash = 0x00…` →
  must be `UnexpectedBlockNo (tip.blockNo+1) (tip.blockNo+2)`, not `UnexpectedPrevHash`.
- **Existing golden data**: NONE.

### SEL-21: Slot monotonicity is **not strict** in general — it is `>= minimumNextSlotNo`, and Byron EBBs make it non-strict in practice
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — slot monotonicity is a header acceptance predicate, and making it strict rejects every Byron EBB.
- **Applies to**: all eras; the EBB carve-out is Byron-only
- **Behaviour**: the check is `actualSlotNo >= expectedSlotNo`, where `expectedSlotNo` is
  `minimumNextSlotNo p oldTipInfo newTipInfo (annTipSlotNo tip)`. The **default**
  `minimumNextSlotNo` is `succ`, making the check effectively strict (`newSlot > tipSlot`).
  Byron overrides it: an EBB **shares its slot number with its successor**, so after an EBB
  the next regular block may reuse the same slot:
  `(IsEBB, IsNotEBB) -> s ; _otherwise -> succ s`. Symmetrically an EBB **shares its block
  number with its predecessor**: `(IsNotEBB, IsEBB) -> b ; _otherwise -> succ b`.
- **Naive-implementation trap**: hard-coding `newSlot > tipSlot && newBlockNo == tipBlockNo + 1`.
  That rejects every Byron EBB and every block immediately after one — i.e. it cannot sync
  mainnet past slot 0.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/HeaderValidation.hs:42`
  ```haskell
  -- EBB shares its block number with its predecessor
  expectedNextBlockNo _ (TipInfoIsEBB _ prevIsEBB) (TipInfoIsEBB _ curIsEBB) b =
    case (prevIsEBB, curIsEBB) of
      (IsNotEBB, IsEBB) -> b
      _otherwise -> succ b

  -- EBB shares its slot number with its successor
  minimumNextSlotNo _ (TipInfoIsEBB _ prevIsEBB) (TipInfoIsEBB _ curIsEBB) s =
    case (prevIsEBB, curIsEBB) of
      (IsEBB, IsNotEBB) -> s
      _otherwise -> succ s
  ```
  Defaults at `…/Ouroboros/Consensus/HeaderValidation.hs:324` and `:342`.
- **Consequence if wrong**: cannot sync Byron; stall at slot 0 / every epoch boundary.
- **Test vector**: tip = regular block `(slot 21599, blockNo 999)`. EBB header
  `(slot 21600, blockNo 999)` → valid. Then regular header `(slot 21600, blockNo 1000)`
  with prev = the EBB → valid (slot **equal** to the EBB's). A second regular block at slot
  21600 → `UnexpectedSlotNo 21601 21600`.
- **Existing golden data**: `ouroboros-consensus-cardano/golden/cardano/disk/Block_Byron_EBB`,
  `Block_Byron_regular`, `AnnTip_Byron`.

### SEL-22: Byron additionally rejects an EBB in a non-epoch-boundary slot
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an EBB outside an epoch-boundary slot is invalid, so this decides acceptance rather than preference.
- **Applies to**: Byron
- **Behaviour**: `additionalEnvelopeChecks` throws `UnexpectedEBBInSlot slot` when the
  header is an EBB and `slot mod epochSlots /= 0`, where `epochSlots` comes from the Byron
  block config (mainnet: `10k = 21600`).
- **Naive-implementation trap**: accepting EBBs anywhere, or using the *Shelley* epoch
  length.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/HeaderValidation.hs:57`
  ```haskell
  additionalEnvelopeChecks cfg _ledgerView hdr =
    when (fromIsEBB newIsEBB && not (canBeEBB actualSlotNo)) $
      throwError $ UnexpectedEBBInSlot actualSlotNo
   where
    canBeEBB (SlotNo s) = s `mod` epochSlots == 0
  ```
- **Consequence if wrong**: accepting invalid blocks.
- **Test vector**: EBB at slot 21601 with `epochSlots = 21600` → `UnexpectedEBBInSlot 21601`.
- **Existing golden data**: NONE.

### SEL-23: HFC envelope: a header from an era other than the ledger view's era is `HardForkEnvelopeErrWrongEra`
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the era check decides whether a header is validated under the right era's rules, which is acceptance, not selection.
- **Applies to**: `CardanoBlock`
- **Behaviour**: the HFC's `additionalEnvelopeChecks` matches the header's era index against
  the era of the *ticked* `HardForkLedgerView`'s tip. A mismatch is
  `HardForkEnvelopeErrWrongEra (MismatchEraInfo …)`; a match delegates to the era's own
  `additionalEnvelopeChecks`. Note the check compares against the **ledger view**, not the
  node's current era or the header's slot.
- **Naive-implementation trap**: deriving the expected era from the header's slot via the
  era summary — that is only correct while the transition is known, and it duplicates a
  decision the ticked ledger state already made.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:378`
  ```haskell
      \(HardForkHeader (OneEraHeader hdr)) ->
        case Match.matchNS hdr (State.tip hardForkView) of
          Left mismatch ->
            throwError $
              HardForkEnvelopeErrWrongEra . MismatchEraInfo $ …
  ```
- **Consequence if wrong**: accepting a Conway header on a Babbage ledger view (or the
  reverse) — invalid blocks adopted.
- **Test vector**: tick a Babbage ledger state to a slot before the Conway transition;
  offer a Conway header → `HardForkEnvelopeErrWrongEra`.
- **Existing golden data**: NONE.

### SEL-24: Cross-era block/slot continuity falls back to `succ` — a documented gap
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `succ` fallback decides whether the first block of a new era is accepted.
- **Applies to**: HFC era boundaries
- **Behaviour**: when the old tip and the new header are in *different* eras, the HFC cannot
  match the two `TipInfo`s and simply uses `succ b` / `succ s`. This is correct today
  because no era after Byron has EBBs, and the reference code says so explicitly.
- **Naive-implementation trap**: trying to be clever and applying the *new* era's
  `expectedNextBlockNo` across the boundary (differs for Byron→Shelley), or applying the
  *old* era's (which would allow a Shelley block to share a slot with a Byron EBB).
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Block.hs:245`
  ```haskell
  -- TODO: If the block is from a different era as the current tip, we just
  -- expect @succ b@. This may not be sufficient: if we ever transition /to/
  -- an era with EBBs, this is not correct.
  expectedNextBlockNo _ (OneEraTipInfo oldTip) (OneEraTipInfo newBlock) b =
    case Match.matchNS oldTip newBlock of
      Right matched -> hcollapse $ hcmap proxySingle aux matched
      Left _mismatch -> succ b
  ```
- **Consequence if wrong**: rejecting the first Shelley block (mainnet slot 4492800,
  block 4490511) or accepting an invalid one. (UNVERIFIABLE as at 2026-09-03: `4490511` is an
  external chain fact, present in neither ground-truth tree. What would settle it: a mainnet
  ImmutableDB or explorer lookup of the block at slot 4492800. The rule itself — `succ b` /
  `succ s` across an era mismatch — is confirmed.)
- **Test vector**: Byron tip = last Byron block (a regular block, not an EBB) at
  `blockNo N`, slot 4492799. First Shelley header must be accepted with
  `blockNo = N + 1` and any slot `>= 4492800`.
- **Existing golden data**: NONE.

### SEL-25: `AnnTip` is `(slotNo, blockNo, tipInfo)` in memory but `[slotNo, hash, blockNo]` on the wire
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — `AnnTip` framing is on-disk `HeaderState` layout that no peer reads; getting it wrong costs a replay, never a verdict.
- **Applies to**: on-disk `HeaderState`, `AnnTip` serialisation
- **Behaviour**: `defaultEncodeAnnTip` writes a 3-element list `[slotNo, hash, blockNo]` —
  slot, **hash**, block, not the record order. Byron uses `encodeAnnTipIsEBB`, a 4-element
  list `[slotNo, hash, blockNo, isEBB]`. Under the HFC each is wrapped as
  `[eraIndex, annTip]` with the *plain* NS index (Byron = 0, Shelley = 1, … Dijkstra = 7).
- **Naive-implementation trap**: emitting `[slot, blockNo, hash]` (record order), or using
  the CardanoBlock disk tag numbering (see SEL-31) for the era index here.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:676`
  ```haskell
  defaultEncodeAnnTip encodeHash AnnTip{..} =
    mconcat
      [ encodeListLen 3
      , encode annTipSlotNo
      , encodeHash annTipInfo
      , encode annTipBlockNo
      ]
  ```
  Golden bytes confirm: `golden/cardano/disk/AnnTip_Shelley` = `82 01 83 0e 5820 … 06` —
  era 1, then the 3-element list `[slot = 0x0e = 14, hash, blockNo = 6]`. (The trailing `06` is
  the block number and the `14` before it is the *last byte of the 32-byte hash*; an earlier
  draft read `14 06` as a pair, which it is not.) `AnnTip_Conway` = `82 06 83 …` (era 6);
  `AnnTip_Byron` = `82 00 84 18 25 5820 … ` (era 0, 4-element with `IsEBB`).
- **Consequence if wrong**: on-disk `HeaderState` unreadable → full replay or crash.
- **Test vector**: three cases, all checked with `tools/cbor_inspect.py`.
  1. *Shelley `AnnTip`, correct wire order.* `8201830e58200102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f2006`
     → `[1, [14, h'0102…20', 6]]`: era 1, slot 14, **hash second**, blockNo 6.
  2. *Discriminator against record order.* An implementation that writes `[slot, blockNo, hash]`
     emits `8201830e0658 2001020304…` — same length, different shape, and reading case 1
     as record order yields a 32-byte string where `blockNo` is expected, so it fails loudly
     rather than silently. Assert the exact bytes of case 1, not just a successful decode.
  3. *Discriminator against the SEL-31 disk-tag numbering.* A Conway `AnnTip` is
     `8206830e58200102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f2006` — era index **6**, the plain NS index. The block tag
     numbering of SEL-44 would put Conway at **7** (0 = Byron EBB, 1 = Byron regular,
     2 = Shelley, … 7 = Conway). An implementation that reuses one numbering for both emits
     `8207…` here and is caught by a single byte. This is the case worth having: cases 1 and 2
     differ in shape, but 6 vs 7 is the mistake that decodes cleanly and means something else.
- **Existing golden data**: `ouroboros-consensus-cardano/golden/cardano/disk/AnnTip_*`.

### SEL-26: The "obsolete node" protocol-version check reads a *different* version in TPraos and Praos
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — which protocol version the obsolete check reads decides whether headers are still accepted after a fork the node does not support.
- **Applies to**: TPraos (Shelley..Alonzo) vs Praos (Babbage+)
- **Behaviour**: `envelopeCheck maxpv ccd EnvelopeHeaderView{ehvProtVer, …}` runs three
  checks in order — `ObsoleteNode`, then `HeaderSizeTooLarge`, then `BlockSizeTooLarge` —
  all with `<=`. But `ehvProtVer` is:
  - TPraos: `SL.bprotver (bhbody hdr)` — the **header-declared** protocol version.
  - Praos: `plvProtocolVersion lv` — the **ledger view's** protocol version.
- **Naive-implementation trap**: using the header's `hbProtVer` for Babbage+ headers. A
  Babbage/Conway header can declare any version; the check must consult the ledger.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/EnvelopeChecks.hs:82`
  ```haskell
  envelopeCheck maxpv ccd EnvelopeHeaderView{ehvProtVer, ehvHeaderSize, ehvBodySize} = do
    unless (ehvProtVer <= maxpv) $ throwError $ ObsoleteNode ehvProtVer maxpv
    unless (ehvHeaderSize <= fromIntegral @Word16 @Int (ccMaxBHSize ccd)) $ …
    unless (ehvBodySize <= ccMaxBBSize ccd) $ …
  ```
  TPraos source: `…/Shelley/Protocol/TPraos.hs:76` (`ProtVer m _ = SL.bprotver bhb`).
  Praos source: `…/Shelley/Protocol/Praos.hs:69` (`ProtVer m _ = plvProtocolVersion lv`).
- **Consequence if wrong**: node fails to shut itself out of a hard fork it does not
  support, or spuriously rejects valid headers.
- **Test vector**: Babbage header declaring `protVer = (99, 0)` on a ledger view with
  `protVer = (8, 0)` and `maxpv = 10` → **passes `envelopeChecks`** (Praos reads
  `plvProtocolVersion` from the ledger view, never the header's `hbProtVer`). Say "passes
  `envelopeChecks`", not "valid": consensus reads `hbProtVer` nowhere else except when
  *forging* the header view (`…/shelley/Ouroboros/Consensus/Shelley/Protocol/Praos.hs:118`),
  and the block body still has to pass the ledger rules.
  The same header in an Alonzo (TPraos) context → `ObsoleteNode 99 10`.
- **Existing golden data**: NONE.

---

## Time / slot / epoch translation (`Ouroboros.Consensus.HardFork.History`)

### SEL-27: Era bounds — lower inclusive, upper exclusive — but the *query* guards treat the upper bound as inclusive for the four "pure" translations
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the inclusive upper bound decides whether an ordinary conversion answers or the ledger throws mid-rule, and the answer feeds every epoch-dependent check.
- **Applies to**: all eras
- **Behaviour**: `EraSummary { eraStart :: Bound (inclusive), eraEnd :: EraEnd (exclusive) }`.
  Yet `evalExprInEra`'s guards for the relative→absolute conversions deliberately admit the
  boundary value:
  - `ERelToAbsTime`: `absTime <= boundTime end`
  - `ERelToAbsSlot`: `absSlot < boundSlot end || (absSlot == boundSlot end && timeInSlot == 0)`
  - `ERelToAbsEpoch`: `absEpoch < boundEpoch end || (absEpoch == boundEpoch end && slotInEpoch == 0)`
  The lower-bound guards are `>=` on `boundTime`/`boundSlot`/`boundEpoch` of `eraStart`.
  The *era-parameter* lookups (`ESlotLength`, `EEpochSize`, `EGenesisWindow`) use a strict
  `<` upper bound, because returning the wrong era's parameters would be incorrect.
  SEL-29 is the **normative list** of every guard; this finding is the rationale and the
  worked vector for the inclusive/strict split. Fix guards in SEL-29, not here.
- **Naive-implementation trap**: using a single half-open `[start, end)` interval test for
  every query. Then `epochToSlot (first epoch of the next era)` — a completely normal
  ledger query — raises `PastHorizon` when the safe zone happens to end exactly at that
  boundary, even though the reference answers it.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Qry.hs:330`
  ```haskell
  go (ERelToAbsSlot expr) = do
    (s, t) <- go expr
    let absSlot = addSlots (getSlotInEra s) (boundSlot eraStart)
    guardEnd $ \end ->
      absSlot < boundSlot end
        || absSlot == boundSlot end && getTimeInSlot t == 0
    return absSlot
  ```
  strict variant at `…/Qry.hs:403`
  ```haskell
  go (ESlotLength expr) = do
    s <- go expr
    guard $ s >= boundSlot eraStart
    guardEnd $ \end -> s < boundSlot end
    return eraSlotLength
  ```
  Rationale at `…/Qry.hs:147`–`161` ("Rather than imposing an unnecessary limitation on the
  ledger, we therefore treat the upper bound as inclusive").
- **Consequence if wrong**: spurious `PastHorizonException` crashes deep inside ledger rules
  (the ledger uses `epochInfoPure`, which *throws*).
- **Test vector**: single era, `eraStart = (t=0, s=0, e=0)`, `epochSize = 100`,
  `eraEnd = (t=…, s=500, e=5)`. `epochToSlot' (EpochNo 5)` → `SlotNo 500` (allowed,
  `slotInEpoch = 0`). `epochToSlot' (EpochNo 6)` → `PastHorizon`.
  `slotToSlotLength (SlotNo 500)` → `PastHorizon` (strict guard).
  `slotToEpoch' (SlotNo 500)` → `(EpochNo 5, 0)` (allowed).
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/HardFork/History.hs`
  (properties `eventSlotToEpoch`, `eventEpochToSlot`, `eventSlotToWallclock`,
  `eventWallclockToSlot`, `queryVsExprConsistency`).

### SEL-28: A `Qry` must be answered **entirely within one era**, and the first era that can answer it wins
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — which era answers a query fixes the slot length and epoch size every ledger rule then uses.
- **Applies to**: all queries
- **Behaviour**: `runQueryEraIndexed` walks the `Summary` **oldest first** and returns the
  result from the *first* `EraSummary` in which **every** `Expr` of the query evaluates.
  If no single era can answer all of them, the result is `PastHorizonException` carrying the
  offending expression and the whole summary. Note that composite queries must therefore not
  mix eras, and — because several queries have lax bound checks — a query can legitimately
  resolve in an era you did not expect.
- **Naive-implementation trap**: locating the era by slot/epoch first and then evaluating,
  which gives the *last* matching era at a boundary rather than the first; or evaluating
  sub-expressions in different eras.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Qry.hs:482`
  ```haskell
  go :: NonEmpty xs' EraSummary -> Either PastHorizonException (NS (K a) xs')
  go (NonEmptyOne era) = Z . K <$> tryEra era qry
  go (NonEmptyCons era eras) = case tryEra era qry of
    Left _ -> S <$> go eras
    Right x -> Right (Z (K x))
  ```
  and `…/Qry.hs:472`
  ```haskell
  -- NOTE: Be careful, several queries have lax bound checks for era, so they
  -- may succeed in an era that is not the one you expect.
  ```
- **Consequence if wrong**: wrong slot length / epoch size returned at era boundaries; or a
  spurious `PastHorizon`.
- **Test vector**: two eras, era A `[slot 0, 500)` `slotLen 20s`, era B `[slot 500, ∞)`
  `slotLen 1s`. `slotToWallclock (SlotNo 500)`: era A can compute the *time* (inclusive
  upper bound) but **not** the slot length (strict upper bound), so the whole query fails in
  A and is answered by B → `(t_B_start, SlotLength 1s)`. An implementation that answers
  per-sub-expression would return `(t_B_start, SlotLength 20s)`.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/HardFork/History.hs:110`
  (`testProperty "query vs expr" queryVsExprConsistency`, described as a regression test for
  exactly this).

### SEL-29: The complete list of `PastHorizon` conditions
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the five Peras expressions do not share one guard; item 9 replaced
- **Deviation**: MUST-INHERIT — the horizon conditions decide when a conversion may be answered at all, and a wrong answer is the wrong era's parameters applied to real blocks.
- **Applies to**: all eras
- **Behaviour**: an `Expr` fails in an `EraSummary` iff any of:
  1. `EAbsToRelTime`: `t < boundTime eraStart`
  2. `EAbsToRelSlot`: `s < boundSlot eraStart`
  3. `EAbsToRelEpoch`: `e < boundEpoch eraStart`
  4. `ERelToAbsTime`: `eraEnd = EraEnd b` and `absTime > boundTime b`
  5. `ERelToAbsSlot`: `eraEnd = EraEnd b` and not (`absSlot < boundSlot b` or
     (`absSlot == boundSlot b` and `timeInSlot == 0`))
  6. `ERelToAbsEpoch`: `eraEnd = EraEnd b` and not (`absEpoch < boundEpoch b` or
     (`absEpoch == boundEpoch b` and `slotInEpoch == 0`))
  7. `ESlotLength` / `EGenesisWindow`: `s < boundSlot eraStart` or
     (`eraEnd = EraEnd b` and `s >= boundSlot b`)
  8. `EEpochSize`: `e < boundEpoch eraStart` or (`eraEnd = EraEnd b` and `e >= boundEpoch b`)
  9. (Peras only) the five Peras expressions do **not** share one rule — each has its own:
     - `EAbsToRelPerasRoundNo` (`Qry.hs:313-318`): fails if the era has `NoPerasEnabled`, or if
       `r < boundNextPerasRound eraStart`.
     - `ERelToAbsPerasRoundNo` (`Qry.hs:344-355`): fails if `NoPerasEnabled`, or if **not**
       (`r < boundNextPerasRound end` or (`r == boundNextPerasRound end` and
       `slotInPerasRound == 0`)) — the same *inclusive-at-zero-offset* shape as conditions
       5 and 6, **not** a half-open interval.
     - `EPerasRoundLength` (`Qry.hs:418-423`): fails if `NoPerasEnabled`, or outside
       `[boundNextPerasRound eraStart, boundNextPerasRound end)` — a strict `<` upper bound,
       like `ESlotLength`, because it is an era parameter (condition 7).
     - `ERelPerasRoundNoToSlot` (`Qry.hs:378-382`): fails **only** on `NoPerasEnabled`; it is
       a relative→relative conversion and carries no bound guards.
     - `ERelSlotToPerasRoundNo` (`Qry.hs:386-396`): **never** fails on `NoPerasEnabled` — it
       returns `NoPerasEnabled` as a *value*, deliberately (see the comment at `:383-385`).
  When `eraEnd = EraUnbounded`, **all** upper-bound guards pass unconditionally
  (`guardEnd` returns `()`).
  The relative↔relative conversions (`ERelTimeToSlot`, `ERelSlotToTime`, `ERelSlotToEpoch`,
  `ERelEpochToSlot`) have **no** guards at all — they are always safe because a
  `RelToAbs…` always follows.
  A `Qry` then fails iff *no* era answers all its `Expr`s (SEL-28).
- **Naive-implementation trap**: adding bounds checks to the relative conversions (rejecting
  legitimate queries), or forgetting that `EraUnbounded` disables the upper bound entirely.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Qry.hs:270`
  ```haskell
  guardEnd :: (Bound -> Bool) -> Maybe ()
  guardEnd p =
    case eraEnd of
      EraUnbounded -> return ()
      EraEnd b -> guard $ p b
  ```
  and `…/Qry.hs:357`
  ```haskell
  -- Convert between relative values
  --
  -- It may seems paradoxical, but no guards are strictly necessary here: …
  ```
  **The comment immediately below that one is stale.** `…/Qry.hs:359-364` says the
  `RelToAbs___` conversions "implement a strict upper bound check"; the code (`:325-343`) and
  the proof comment it points at (`:322-323`, `:147-161`) are **inclusive**. Implement the
  code, not the comment — see SEL-67.
- **Consequence if wrong**: crash (ledger rules throw on `PastHorizon`) or, worse, silently
  answering with the wrong era's parameters.
- **Test vector**: single era, `eraStart = (t = 0 s, slot 0, epoch 0)`, `epochSize = 100`,
  `slotLength = 1 s`, `eraEnd = (t = 500 s, slot 500, epoch 5)`. The minimum concrete set:
  | query | expected | pins condition |
  |---|---|---|
  | `slotToEpoch' 500` | `(EpochNo 5, 0)` | 6 (inclusive at zero offset) |
  | `epochToSlot' 5` | `SlotNo 500` | 5 (inclusive at zero offset) |
  | `epochToSlot' 6` | `PastHorizon` | 5 |
  | `slotToSlotLength 500` | `PastHorizon` | 7 (strict) |
  | `epochToSize 5` | `PastHorizon` | 8 (strict) |
  | `wallclockToSlot 500 s` | `PastHorizon` | 7 — the composite query needs `ESlotLength 500`, which this era refuses, and there is no later era to answer it (SEL-28) |
  | `slotToWallclock 499` | `(499 s, SlotLength 1 s)` | the neighbouring success |
  | `slotToEpoch' 0`, `slotToWallclock 0` | succeed | lower bound is inclusive |
  With the same era shifted to start at slot 100: `slotToEpoch' 99` → `PastHorizon` (conditions
  1/2/3). Add the two-era case from SEL-28 for the "first era that can answer wins" rule, and
  an `EraUnbounded` variant in which every one of 4–8's upper-bound failures becomes a success.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/HardFork/History.hs:161`
  (`isPastHorizonIf (not $ eventIsPreHorizon arbitraryEventIx) …`).

### SEL-30: `slotToEpoch` / `epochToSlot` arithmetic "lines up all slots" across eras with different epoch sizes
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — slot/epoch arithmetic places every epoch-dependent rule, so an off-by-one epoch diverges rewards, nonces and governance deadlines together.
- **Applies to**: Byron (21600 slots/epoch) → Shelley (432000 slots/epoch)
- **Behaviour**: given `EraSummary { eraStart = Bound{boundTime=t, boundSlot=s, boundEpoch=e}, eraParams = { eraEpochSize = sz, eraSlotLength = len } }`:
  - `slotToEpoch' S` = `(e + (S - s) / sz, (S - s) mod sz)`
  - `epochToSlot' E` = `s + (E - e) * sz`
  - `slotToWallclock S` = `(t + (S - s) * len, len)`
  - `wallclockToSlot T` = `(s + floor((T - t) / len), (T - t) mod len, len - that)`
  All divisions are `Word64` integer divisions; `(S - s)` etc. are guarded to be
  non-negative by the `AbsToRel` checks. Epoch numbering is **continuous** across eras (it
  does not restart), and this is done *independently* of `minimumPossibleSlotNo`.
- **Naive-implementation trap**: computing `epoch = slot / epochLength` globally (wrong the
  moment epoch size changes at Shelley), or restarting epoch numbering per era, or using
  floating-point for the wallclock arithmetic.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Summary.hs:387`
  ```haskell
  -- NOTE (on epoch to slot translation). In order to translate 'SlotNo' to
  -- 'EpochNo', we simply "line up" all slots. For example, suppose we have
  -- an initial 'EpochSize' of 10, and then an 'EpochSize' of 20 from 'EpochNo'
  -- 3 onwards. We end up with something like
  --
  -- > Epoch | 0      | 1        | 2        | 3        | 4        | ..
  -- > Slot  | 0 .. 9 | 10 .. 19 | 20 .. 29 | 30 .. 49 | 50 .. 69 | ..
  ```
  and the primitives at `…/Qry.hs:372` / `:375`
  ```haskell
  go (ERelSlotToEpoch expr) = do
    s <- go expr
    return $ bimap EpochInEra SlotInEpoch $ getSlotInEra s `divMod` epochSize
  go (ERelEpochToSlot expr) = do
    e <- go expr
    return $ SlotInEra (getEpochInEra e * epochSize)
  ```
- **Consequence if wrong**: every epoch-dependent ledger rule (rewards, nonces, governance
  deadlines) fires in the wrong epoch → complete divergence.
- **Test vector**: (mainnet) Byron era `eraStart = (t=0, s=0, e=0)`, `epochSize=21600`,
  `slotLength=20s`; Shelley era `eraStart = (t=89 856 000 s, s=4 492 800, e=208)`,
  `epochSize=432000`, `slotLength=1s`.
  - `slotToEpoch' 4492800` → `(208, 0)`
  - `slotToEpoch' 4492799` → `(207, 21599)`
  - `epochToSlot' 209` → `4 492 800 + 432 000 = 4 924 800`
  - `slotToWallclock 4492800` → `systemStart + 89 856 000 s`
  - `slotToWallclock 4492801` → `systemStart + 89 856 001 s` (1 s, not 20 s)
  Ground truth: the arithmetic above applied to the mainnet era summary. (UNVERIFIABLE as at
  2026-09-03: `cardano-cli query slot-number` is an external tool, in neither ground-truth
  tree. What would settle it: running that command, or `QueryHardForkInterpreter` against a
  synced mainnet node, and diffing the five numbers above.)
- **Existing golden data**: NONE for the numbers; the property test at
  `ouroboros-consensus/test/consensus-test/Test/Consensus/HardFork/History.hs:165` covers
  the relations.

### SEL-31: `mkUpperBound` and `slotToEpochBound` — the exact safe-zone arithmetic
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the `max (next ledgerTip) (boundSlot lo)` formula belongs to `summarize`, which the node never calls; the node uses `applySafeZone`
- **Deviation**: MUST-INHERIT — the safe-zone arithmetic fixes the horizon, and so decides both which headers can be validated and which slot the node believes it may forge in.
- **Applies to**: all eras with `StandardSafeZone`
- **Behaviour**: the end bound the node computes is `applySafeZone`:
  ```
  end = EraEnd . mkUpperBound params start . slotToEpochBound params start . addSlots safeFromTip $ from
  ```
  There is **no `max`** in it. `start` is the era's own start bound, and `from` is chosen by the
  transition state (SEL-37): `next ledgerTip` under `TransitionUnknown`, `boundSlot nextStart`
  for the next era appended under `TransitionKnown`, `boundSlot currentStart` under
  `TransitionImpossible`; `next Origin = SlotNo 0`, `next (NotOrigin s) = succ s`. And
  ```
  slotToEpochBound params lo hiSlot =
    let (epochs, inEpoch) = (hiSlot - boundSlot lo) divMod epochSize
    in boundEpoch lo + (if inEpoch == 0 then epochs else epochs + 1)
  ```
  i.e. the safe-zone end slot is rounded **up** to the next epoch boundary (staying put only
  when it is already exactly on one), because era transitions happen only at epoch
  boundaries. `mkUpperBound` then converts that epoch back to a slot and a time using the
  *current* era's parameters.
  The formula `max (next ledgerTip) (boundSlot lo) + safeFromTip` — which handles cases (i) and
  (iii) in one expression — belongs to `summarize` (`Summary.hs:454`), and **the hard fork
  combinator never calls `summarize`**: "In practice, when using the hard fork combinator, we
  never ever call `summarize`, and instead read off a summary from the `HardForkState`. In that
  case, this serves primarily as a reference implementation" (`Summary.hs:380-382`). The node
  runs `reconstructSummary`/`applySafeZone`, which dispatches on the transition state instead.
  The two agree whenever `next ledgerTip + safeFromTip >= boundSlot currentStart`; they differ
  otherwise, because `ledgerTip` here is `ledgerTipSlot` of the *current-era* state
  (`…/HardFork/Combinator/State.hs:124-140`), which right after a tick across an era boundary is
  still the last block of the **previous** era and so can be `< boundSlot currentStart` — and
  then `countSlots` (`…/HardFork/History/Util.hs:36`) is an assert-only subtraction. On mainnet
  that needs a 129600-slot block gap at the end of an era, so it is academic; it is still two
  different functions. **Port `applySafeZone`, not `summarize`.**
- **Naive-implementation trap**: (a) rounding *down* to the epoch boundary, or not rounding
  at all; (b) using `ledgerTip` rather than `ledgerTip + 1` (the upper bound is exclusive);
  (c) copying `summarize`'s `max (next ledgerTip) (boundSlot lo)` into the node's path. It is
  not a harmless extra guard: under `TransitionKnown` the node applies the safe zone from
  `boundSlot nextStart` and never consults the ledger tip at all, so the `max` is a different
  function of a different input (SEL-37).
- **Evidence**: the operative arithmetic is
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/State/Infra.hs:291-300`
  ```haskell
  applySafeZone :: EraParams -> Bound -> SlotNo -> EraEnd
  applySafeZone params@EraParams{..} start =
    case eraSafeZone of
      UnsafeIndefiniteSafeZone -> const EraUnbounded
      StandardSafeZone safeFromTip ->
        EraEnd
          . History.mkUpperBound params start
          . History.slotToEpochBound params start
          . History.addSlots safeFromTip
  ```
  applied from `next ledgerTip` (`:258-270`), `boundSlot nextStart` (`:226-235`) or
  `boundSlot currentStart` (`:276-286`). The rounding rule itself is
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Summary.hs:164`
  ```haskell
  slotToEpochBound EraParams{eraEpochSize = EpochSize epochSize} lo hiSlot =
    addEpochs (if inEpoch == 0 then epochs else epochs + 1) (boundEpoch lo)
   where
    slots = countSlots hiSlot (boundSlot lo)
    (epochs, inEpoch) = slots `divMod` epochSize
  ```
  and `…/Summary.hs:440`
  ```haskell
  -- NOTE: The upper bound is /exclusive/:
  --
  -- o Suppose the ledger tip is at slot 10, and 'safeFromTip' is 2.
  --   Then we should be able to make accurate predictions for slots
  --   10 (of course), as well as (the safe zone) slots 11 and 12.
  --   Since the upper bound is /exclusive/, this means that the
  --   upper bound becomes 13. (Case i)
  ```
- **Consequence if wrong**: the node either refuses legitimate time conversions (stall,
  cannot forge) or answers conversions it has no right to answer (wrong slot→time → blocks
  minted in the wrong slot, or headers wrongly judged "from the future").
- **Test vector**: single era, `eraStart = (t=0,s=0,e=0)`, `epochSize = 10`,
  `slotLength = 1 s`, `safeFromTip = 2`.
  - `ledgerTip = NotOrigin 10` → safe-zone slot `11 + 2 = 13` → `13 divMod 10 = (1, 3)` →
    `inEpoch /= 0` → `eraEnd.boundEpoch = 2` → `boundSlot = 20`, `boundTime = 20 s`.
  - `ledgerTip = NotOrigin 7` → `8 + 2 = 10` → `10 divMod 10 = (1, 0)` → `inEpoch == 0` →
    `eraEnd.boundEpoch = 1` → `boundSlot = 10`. (Note the discontinuity: rounding *up* only
    when not already on a boundary.)
  - `ledgerTip = Origin` → `next Origin = 0`, `0 + 2 = 2` → epoch 1 → `boundSlot = 10`.
  (SEL-37 is the normative state machine for *which* slot the safe zone is applied from; this
  finding pins the `slotToEpochBound` rounding and `mkUpperBound` conversion.)
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/HardFork/History.hs`
  and `…/Test/Consensus/HardFork/Summary.hs`.

### SEL-32: `safeFromTip` values, and `safeBeforeEpoch` no longer exists (but its CBOR does)
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `safeFromTip` (`2k` for Byron, `ceil(3k/f)` after) is the horizon every forecast is bounded by, so truncating instead of ceiling moves which headers can be validated; the vestigial `safeBeforeEpoch` list carries no meaning but must still be emitted for the `Interpreter` reply to round-trip.
- **Applies to**: all eras
- **Behaviour**: `SafeZone` has exactly two constructors today:
  `StandardSafeZone !Word64` (the number of slots from the tip) and
  `UnsafeIndefiniteSafeZone` (→ `EraUnbounded`, "pretend the transition never happens").
  The historical `safeBeforeEpoch` field is gone from the type but is **still encoded** for
  backwards compatibility: `StandardSafeZone n` serialises as
  `[3, 0, n, [1, 0]]` and `UnsafeIndefiniteSafeZone` as `[1, 1]`. The decoder additionally
  accepts the legacy `[2, 1, epochNo]` sub-form and discards it.
  Concrete `safeFromTip` values: Byron `2k` (mainnet 4320 slots = 1 day);
  every Shelley-based era `computeStabilityWindow k f = ceil(3k/f)` (mainnet 129600 slots
  = 1.5 days). The `eraGenesisWin` is set to the same number for Shelley eras and to `2k`
  for Byron.
- **Naive-implementation trap**: omitting the vestigial `safeBeforeEpoch` list from the
  encoding (the `Interpreter`/`EraParams` CBOR then fails to round-trip against a Haskell
  node), or computing `3k/f` with truncation instead of `ceiling`.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/EraParams.hs:216`
  ```haskell
  instance Serialise SafeZone where
    encode = \case
      StandardSafeZone safeFromTip ->
        mconcat
          [ encodeListLen 3, encodeWord8 0, encode safeFromTip
          , -- For backward compatibility we still encode safeBeforeEpoch
            encodeSafeBeforeEpoch
          ]
      UnsafeIndefiniteSafeZone -> mconcat [encodeListLen 1, encodeWord8 1]
  ```
  `ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Ledger.hs:331`
  (`eraSafeZone = HardFork.StandardSafeZone (2 * k)`),
  `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:173`
  (`eraSafeZone = HardFork.StandardSafeZone stabilityWindow`),
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/StabilityWindow.hs:18`
  (`computeStabilityWindow k asc = ceiling $ (3 * fromIntegral k) /. f`).
- **Consequence if wrong**: `QueryHardForkInterpreter` responses unparseable by/from real
  clients; horizon off by one slot.
- **Test vector**: `StandardSafeZone 4320` must encode to
  `83 00 19 10E0 81 00` (list(3), 0, 4320, list(1) 0). Mainnet: assert
  `computeStabilityWindow 2160 (1/20) == 129600` and
  `computeStabilityWindow 2160 (1/21) == ceil(136080) == 136080`, but with e.g.
  `k=1, f=3/10`: `ceil(10) == 10` while `k=1, f=7/10` gives `ceil(30/7) = 5` (not 4).
- **Existing golden data**: NONE dedicated; `Interpreter` appears inside the
  `QueryVersion*/CardanoNodeToClientVersion*` golden files.

### SEL-33: `UnsafeIndefiniteSafeZone` is only legal for the **final** era, and `EraUnbounded` disables *all* horizon checks
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — treating a non-final era as unbounded answers conversions past a horizon nobody can know, which then dates blocks wrongly.
- **Applies to**: single-era configurations (`ProtocolShelley`, Byron-only) and
  `unsafeExtendSafeZone`
- **Behaviour**: `invariantSummary` rejects "Unbounded non-final era". `neverForksSummary`
  builds exactly one era with `eraSafeZone = UnsafeIndefiniteSafeZone` /
  `eraEnd = EraUnbounded`. `unsafeExtendSafeZone` rewrites only the last `EraSummary`'s
  `eraEnd` to `EraUnbounded`, making the interpreter answer everything — and possibly
  answer wrongly.
- **Naive-implementation trap**: defaulting the last Cardano era (Dijkstra) to unbounded.
  For `CardanoBlock` the final era's safe zone is a real `StandardSafeZone`; the node must
  refuse to translate past it, otherwise it will mis-date slots after the *next* (unknown)
  hard fork.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Summary.hs:508`
  ```haskell
    case mCurEnd of
      EraUnbounded ->
        unless (null next) $ throwError "Unbounded non-final era"
  ```
  and `…/Qry.hs:551`
  ```haskell
  -- | UNSAFE: extend the safe zone of the current era of the given 'Interpreter'
  -- to be /unbounded/, ignoring any future hard forks.
  ```
- **Consequence if wrong**: silently wrong wall-clock answers after a future hard fork.
- **Test vector**: a two-era summary where era 0 is `EraUnbounded` must fail
  `invariantSummary` with `"Unbounded non-final era"`.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/HardFork/History.hs:102`
  (`testProperty "summarizeInvariant" summarizeInvariant`).

### SEL-34: `Summary` decoding **truncates** to the number of eras the client knows about
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: CLIENT-CONTRACT — no chain state depends on the interpreter reply, but this is a node-to-client query codec: "hardening" it into a refusal of a longer summary breaks exactly the forward compatibility the truncation exists for.
- **Applies to**: `QueryHardForkInterpreter` over node-to-client
- **Behaviour**: `decode` for `Summary xs` reads a plain CBOR list and does
  `take |xs|`, silently discarding era summaries for eras the client does not know. It then
  fails only if the list is empty. Encoding is a bare list of `EraSummary` (no length tag,
  no era index).
- **Naive-implementation trap**: failing on "too many eras" (breaks every client whenever
  the node is upgraded ahead of it), or failing on "too few".
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Summary.hs:669`
  ```haskell
  decode = do
    -- Drop all eras we don't know about
    eraSummaries <- take nbXs <$> decode
    case Summary <$> nonEmptyFromList eraSummaries of
      Just summary -> return summary
      Nothing -> fail "Summary: expected at least one era summary"
  ```
  with the full case analysis at `…/Summary.hs:635`–`:668`.
- **Consequence if wrong**: client cannot talk to an upgraded node (or crashes) after a
  hard fork it does not know about.
- **Test vector**: a client compiled for 7 eras receiving a summary of 8 must keep the first
  7 and answer queries about them.
- **Existing golden data**: `ouroboros-consensus-cardano/golden/cardano/QueryVersion*/CardanoNodeToClientVersion*`.

### SEL-35: `Bound` gained a fourth field (`boundNextPerasRound`); its decoder accepts 3 **or** 4 elements
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: CLIENT-CONTRACT — the 3-or-4 leniency is what lets a client (and an older on-disk summary) still be read after the Peras field was added; enforcing size 4 breaks the decode with no chain effect either way.
- **Applies to**: this tree onwards (Peras scaffolding)
- **Behaviour**: `Bound` encodes as a 4-element list
  `[boundTime, boundSlot, boundEpoch, boundNextPerasRound]`; the decoder accepts a legacy
  3-element list and defaults `boundNextPerasRound = PerasRoundNo 0`. `EraParams` likewise
  encodes 4 or 5 elements depending on `eraPerasRoundLength`. `EraSummary` is always
  `[eraStart, eraEnd, eraParams]` (enforced size 3), and `EraEnd` is `null` for
  `EraUnbounded`, otherwise the `Bound` inline.
- **Naive-implementation trap**: enforcing size 4 on `Bound` (cannot read older on-disk
  state) or size 4 on `EraParams` (cannot read Peras-enabled configs).
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Summary.hs:597`
  ```haskell
      case len of
        3 -> pure (PerasRoundNo 0)
        4 -> decode
        _ -> cborError (DecoderErrorCustom "Bound" "unexpected list length")
  ```
  and `…/HardFork/History/EraParams.hs:275`
  ```haskell
      case len of
        4 -> pure NoPerasEnabled
        5 -> PerasEnabled . PerasRoundLength <$> decode
        _ -> cborError (DecoderErrorCustom "EraParams" "unexpected list length")
  ```
  Also `changelog.d/20260728_180216_agustin.mista_rework_summary.md`: "Replace the optional
  `boundPerasRound` field of `Bound` with a mandatory `boundNextPerasRound`, changing its
  CBOR encoding."
- **Consequence if wrong**: cannot decode `Interpreter` responses / on-disk summaries.
- **Test vector**: decode `83 <time> <slot> <epoch>` → `boundNextPerasRound = 0`;
  decode `84 <time> <slot> <epoch> <round>` → that round.
- **Existing golden data**: NONE dedicated.

### SEL-36: `countSlots`/`countEpochs`/`subSlots` are *asserted* non-negative, not clamped
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — the guards establish the precondition on every well-formed summary, so Bean may check where the reference asserts; what it must not do is clamp, which answers with a value the reference never produces.
- **Applies to**: all history arithmetic
- **Behaviour**: `countSlots to fr = assert (to >= fr) $ to - fr` on `Word64`. In a release
  build the assertion is compiled out and the subtraction **wraps**. The reference relies on
  the `AbsToRel` guards (SEL-29) to establish the precondition *before* the subtraction ever
  runs.
- **Naive-implementation trap**: in Java, `long` subtraction also wraps silently; if the
  lower-bound guard is missing you get a slot number near `2^64` rather than an exception,
  and the era search then picks a wrong era. Add an explicit check.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Util.hs:35`
  ```haskell
  -- | @countSlots to fr@ counts the slots from @fr@ to @to@ (@to >= fr@)
  countSlots :: HasCallStack => SlotNo -> SlotNo -> Word64
  countSlots (SlotNo to) (SlotNo fr) = assert (to >= fr) $ to - fr
  ```
- **Consequence if wrong**: absurd epoch numbers, wrong era chosen, or a crash far from the
  cause.
- **Test vector**: query `slotToEpoch (SlotNo 0)` against a summary whose first era starts
  at slot 100 → must be `PastHorizon`, never epoch `2^64/epochSize`.
- **Existing golden data**: NONE.

### SEL-37: `reconstructSummary` — three transition states, and the "known transition, unknown next era" corner
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — which of the three transition states holds decides whether the node can forecast into the new era, and with which parameters.
- **Applies to**: HFC
- **Behaviour**: the summary the node actually uses is not `summarize` but
  `reconstructSummary shape transitionInfo hardForkState`. For the *current* (tip) era:
  - `TransitionKnown epoch` → this era ends exactly at `mkUpperBound params start epoch`,
    **and** a second `EraSummary` for the next era is appended whose safe zone is applied
    from that era's *start slot* (case iii). If the code does not know a next era, only the
    bounded current era is emitted.
  - `TransitionUnknown ledgerTip` → safe zone applied from `next ledgerTip`
    (`Origin ↦ SlotNo 0`, `NotOrigin s ↦ succ s`).
  - `TransitionImpossible` → safe zone applied from `boundSlot currentStart`
    (final era, or a future era that has not begun).
  All *past* eras contribute `EraSummary pastStart (EraEnd pastEnd) params` verbatim.
- **Naive-implementation trap**: always applying the safe zone from the ledger tip (wrong
  for case iii — it makes the horizon land inside the *previous* era), or omitting the
  appended next-era summary when the transition is known (the node then cannot translate the
  first slots of the new era, and cannot forecast across the boundary).
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/State/Infra.hs:210`
  ```haskell
    case transition of
      TransitionKnown epoch ->
        -- We haven't reached the next era yet, but the transition is
        -- already known. The safe zone applies from the start of the
        -- next era.
        let currentEnd = History.mkUpperBound params currentStart epoch
            nextStart = currentEnd
  ```
  and `…/State/Infra.hs:258`
  ```haskell
      TransitionUnknown ledgerTip ->
        NonEmptyOne $ EraSummary { … eraEnd = applySafeZone params currentStart
                  -- Even if the safe zone is 0, the first slot at
                  -- which the next era could begin is the /next/
                  (next ledgerTip) }
  ```
- **Consequence if wrong**: stall at every hard fork (cannot forecast into the new era) or
  wrong wall-clock times around the boundary.
- **Test vector**: Babbage tip at slot `S`; Conway's first slot `F`, an epoch boundary; Conway
  `epochSize = 432000` and `safeFromTip = stabilityWindow = 129600`.
  - `TransitionKnown (EpochNo E)` → **two** entries. Babbage ends exactly at
    `mkUpperBound babbageParams babbageStart E`, which is `F`. Conway starts at `F` and its
    safe zone is applied from `boundSlot nextStart = F`, so
    `slotToEpochBound conwayParams F (F + 129600)` = `129600 divMod 432000` = `(0, 129600)` →
    `inEpoch /= 0` → `epochs + 1 = 1` → Conway's end is `boundEpoch F + 1`, i.e. slot
    **`F + 432000`** — a whole Conway epoch, **not** `F + 129600`.
  - `TransitionUnknown (NotOrigin S)` in Babbage starting at `B` (an epoch boundary) → **one**
    entry, ending at epoch `boundEpoch B + ceil((S + 1 + 129600 − B) / 432000)`.
  - `TransitionImpossible` → **one** entry, safe zone applied from `boundSlot currentStart`.
- **Existing golden data**: NONE.

### SEL-38: A hard fork transition only becomes *known* once the update is `k` blocks deep
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a transition becomes known only `k` deep, so a node that acts on an unstable transition date judges blocks "from the future" that the network accepts.
- **Applies to**: Shelley-based eras with `TriggerHardForkAtVersion`
- **Behaviour**: `shelleyTransition` returns `Just epoch` only when the scheduled
  `pparams` bump matches the next era's major version **and**
  `shelleyAfterVoting >= k`, where `shelleyAfterVoting` counts blocks in this epoch past the
  voting deadline and is reset to 0 at every epoch transition. Only then does the HFC treat
  the transition as certain (`TransitionKnown`) and extend the horizon into the next era.
  With `TriggerHardForkAtEpoch e` (test/dev configs) the transition is known immediately;
  with `TriggerHardForkNotDuringThisExecution` it is never known.
- **Naive-implementation trap**: reporting the transition as soon as the update proposal is
  enacted in the ledger. Time conversions would then be subject to rollback — the exact
  headache the safe-zone design exists to avoid.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/ShelleyHFC.hs:219`
  ```haskell
    isTransition (ShelleyUpdatedPParams maybePParams newPParamsEpochNo) = do
      SL.SJust pp <- Just maybePParams
      let protVer = pp ^. SL.ppProtocolVersionL
      transitionMajorVersion <- SL.mkVersion transitionMajorVersionRaw
      guard $ SL.pvMajor protVer == transitionMajorVersion
      guard $ shelleyAfterVoting >= fromIntegral k
      return newPParamsEpochNo
  ```
  with the rationale at
  `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:300`
  ("3. If we count how many blocks we have seen post deadline, and we have reached k of
  them, we know that that last pre-deadline block won't be rolled back anymore").
  Reset on epoch change at `…/Ledger/Ledger.hs:555`.
- **Consequence if wrong**: rollback-sensitive time conversions → blocks wrongly marked
  "from the future"/invalid; divergence across the hard fork.
- **Test vector**: after the pparams update is enacted, `singleEraTransition` must return
  `Nothing` for the first `k−1` post-deadline blocks and `Just newPParamsEpochNo` from the
  `k`-th onward.
- **Existing golden data**: NONE.

---

## Forecasting

### SEL-39: The forecast range is `[tipSlot+1, tipSlot+1+stabilityWindow)` — with the tip slot itself always answerable
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — Byron's `Origin` branch is unreachable, and SEL-40 is folded in here
- **Deviation**: MUST-INHERIT — the forecast range decides which headers can be validated and against which ledger view; over-reaching accepts headers on an unstable view.
- **Applies to**: all Shelley-based eras (TPraos and Praos are identical here)
- **Behaviour**:
  ```
  at     = ledgerTipSlot st                     -- WithOrigin SlotNo
  maxFor = succWithOrigin at + stabilityWindow  -- exclusive
  forecastFor for
    | NotOrigin for == at = currentForecast     -- the tip slot itself, always OK
    | for < maxFor        = futureForecast for
    | otherwise           = OutsideForecastRange { at, maxFor, for }
  ```
  `succWithOrigin Origin = SlotNo 0`, so from Origin the range is `[0, stabilityWindow)`.
  Byron is the same shape with `2k` instead of `stabilityWindow`, and its "tip" case is
  `for == lastSlot` (Byron's `cvsLastSlot`), with `maxFor = lastSlot + 1 + 2k`. Byron sets
  `at = NotOrigin lastSlot` **unconditionally**, and `cvsLastSlot` of a genesis Byron state is
  slot 0, so `at` is never `Origin` and the `Origin -> SlotNo (2 * k)` alternative in the source
  is **dead code**. From a genesis Byron state the forecast is `at = NotOrigin 0`,
  `maxFor = 0 + 1 + 4320 = 4321`, and `forecastFor 0` takes the `for == lastSlot` branch. Note
  the asymmetry: `ledgerTipSlot` of that same state *is* `Origin` — see SEL-66.
  The generic `constantForecastInRange` (test/mock protocols) has the same shape:
  `outsideForecastMaxFor = succWithOrigin at + range`, and the error fires when
  `for >= outsideForecastMaxFor`. The field is documented as the *exclusive* upper bound and
  clients compare against it, so it must never be reported inclusive. The `Forecast` record
  also carries a precondition that is documented but **not enforced**: `At s >= forecastAt`.
  (Both folded in from SEL-40.)
- **Naive-implementation trap**: (a) using `<=` (off by one — one slot too far);
  (b) computing `maxFor = tipSlot + stabilityWindow` (off by one the other way);
  (c) forgetting the `for == at` special case, so you cannot even get the *current* ledger
  view when `stabilityWindow` is small; (d) using `randomnessStabilisationWindow` (4k/f)
  instead of `stabilityWindow` (3k/f).
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/SupportsProtocol.hs:100`
  ```haskell
  ledgerViewForecastAt cfg ledgerState = Forecast at $ \for ->
    if
      | NotOrigin for == at -> return $ Praos.forecastToPraosLedgerView (SL.currentForecast shelleyLedgerState)
      | for < maxFor -> return $ futureLedgerView for
      | otherwise -> throwError $ OutsideForecastRange { outsideForecastAt = at, outsideForecastMaxFor = maxFor, outsideForecastFor = for }
   where
    swindow = SL.stabilityWindow globals
    at = ledgerTipSlot ledgerState
    -- Exclusive upper bound
    maxFor = addSlots swindow $ succWithOrigin at
  ```
  Byron: `ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Ledger.hs:300`–`:323`
  ```haskell
    lastSlot = fromByronSlotNo $ CC.cvsLastSlot st
    at = NotOrigin lastSlot                     -- :316-317, never Origin
    maxFor = case at of
      Origin -> SlotNo $ 2 * k                  -- :322, unreachable
      NotOrigin s -> SlotNo $ unSlotNo s + 1 + (2 * k)
  ```
  The generic shape and the unenforced precondition (folded in from SEL-40):
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Forecast.hs:26`
  (`-- Precondition: @At s >= forecastAt@`) and `…/Forecast.hs:66`
  ```haskell
  forecastForWithRange (Just range) = \for ->
    let outsideForecastMaxFor = succWithOrigin at + range
     in if for >= outsideForecastMaxFor
          then throwError $ OutsideForecastRange { … }
          else forecastForWithRange Nothing for
  ```
- **Consequence if wrong**: the ChainSync client stalls one slot early (sync grinds to a
  halt at every horizon) or validates a header against an unstable ledger view (accepting
  invalid headers).
- **Test vector**: (mainnet, `stabilityWindow = 129600`) ledger tip at slot 100 000 000.
  - `forecastFor 100 000 000` → OK (the `for == at` case).
  - `forecastFor 100 129 600` → OK (`100000001 + 129600 - 1`).
  - `forecastFor 100 129 601` → `OutsideForecastRange { at = 100000000, maxFor = 100129601, for = 100129601 }`.
  From `Origin`: `forecastFor 129 599` OK, `forecastFor 129 600` → outside.
  Byron, from a **genesis** state (`k = 2160`, `2k = 4320`): `at = NotOrigin 0` (not `Origin`),
  `maxFor = 4321`; `forecastFor 0` → OK via the `for == lastSlot` branch, `forecastFor 4320`
  → OK, `forecastFor 4321` → `OutsideForecastRange { at = NotOrigin 0, maxFor = 4321,
  for = 4321 }`.
  Generic shape (folded in from SEL-40): `at = NotOrigin 10`, `range = 5` → `maxFor = 16`;
  `for = 15` OK, `for = 16` outside.
- **Existing golden data**: NONE.

### SEL-40: Folded into SEL-39
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into SEL-39; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: n/a — see SEL-39.
- **Behaviour**: The `succWithOrigin at + range` bound, the `>=`-on-an-exclusive-bound test and
  the documented-but-unenforced `At s >= forecastAt` precondition are the same forecast-range
  shape SEL-39 already pins; they now live there. (The review's alternative to folding was to
  re-grade this "INFO", because `constantForecastInRange` is "primarily useful for tests" and
  mainnet never runs it; folding keeps the one true statement in one place instead.)
- **Naive-implementation trap**: see SEL-39.
- **Evidence**: see SEL-39.
- **Consequence if wrong**: see SEL-39.
- **Test vector**: see SEL-39.
- **Existing golden data**: see SEL-39.

### SEL-41: Cross-era forecast bound is `min` of two independent constraints — and drops the current era's when the tip is at the boundary
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `min` of the two constraints is the horizon across a hard fork, and dropping the wrong one either stalls at the boundary or validates against a view a later block can still change.
- **Applies to**: Shelley→Shelley era transitions
- **Behaviour**:
  ```
  crossEraForecastBound currentTip transitionSlot currentLookahead nextLookahead =
    let tipSucc = succWithOrigin currentTip
        boundFromCurrentEra = if tipSucc < transitionSlot
                              then Just (tipSucc + currentLookahead) else Nothing
        boundFromNextEra    = transitionSlot + nextLookahead
    in maybe boundFromNextEra (min boundFromNextEra) boundFromCurrentEra
  ```
  Note the guard is `tipSucc < transitionSlot` (strict): if the next block would already be
  in the new era, the *current* era imposes no constraint at all. The next era's lookahead
  is measured from the **transition slot**, not from the tip.
- **Naive-implementation trap**: always taking `min`, or always taking the current era's
  bound, or measuring the next era's window from the tip.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Forecast.hs:184`
  ```haskell
  crossEraForecastBound currentTip transitionSlot currentLookahead nextLookahead =
    maybe boundFromNextEra (min boundFromNextEra) boundFromCurrentEra
   where
    tipSucc = succWithOrigin currentTip
    boundFromCurrentEra = do
      guard (tipSucc < transitionSlot)
      return $ addSlots currentLookahead tipSucc
    boundFromNextEra = addSlots nextLookahead transitionSlot
  ```
  used at `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/ShelleyHFC.hs:337`.
- **Consequence if wrong**: cannot validate headers across the hard fork → stall at the
  boundary; or validating them against a ledger view that a not-yet-seen block could change.
- **Test vector**: `transitionSlot = 1000`, both stability windows 100.
  - `currentTip = NotOrigin 800` → `min (901) (1100) = 901`.
  - `currentTip = NotOrigin 999` → `tipSucc = 1000`, not `< 1000` → bound `= 1100`.
  - `currentTip = NotOrigin 1050` (tip already past) → bound `= 1100`.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/HardFork/Forecast.hs`.

### SEL-42: Byron→Shelley forecasting throws away the Byron view and starts the window at the Shelley era's **first slot**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — starting the window at the new era's first slot is what makes the Byron→Shelley boundary crossable at all.
- **Applies to**: the Byron→Shelley boundary only
- **Behaviour**: `crossEraForecastByronToShelleyWrapper` ignores the Byron ledger view
  entirely, returns `mkInitialShelleyForecast` from the Shelley genesis, and uses
  `maxFor = boundSlot transitionBound + stabilityWindow` — **not** the general
  `crossEraForecastBound`, and not measured from the Byron tip. If Shelley's stability
  window were 0 the node could not forecast into Shelley at all.
- **Naive-implementation trap**: reusing the generic Shelley→Shelley cross-era rule here,
  or trying to translate the Byron `PBftLedgerView` (delegation map) into a Shelley
  `PoolDistr`.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/CanHardFork.hs:400`
  ```haskell
  forecast cfgShelley bound forecastFor currentByronState
    | forecastFor < maxFor =
        return $ WrapLedgerView $ SL.forecastToTPraosLedgerView $
          SL.mkInitialShelleyForecast (toFromByronTranslationContext (shelleyLedgerGenesis cfgShelley))
    | otherwise = throwError $ OutsideForecastRange { … }
   where
    swindow = SL.stabilityWindow globals
    maxFor = addSlots swindow (boundSlot bound)
  ```
- **Consequence if wrong**: cannot cross the mainnet Byron→Shelley boundary at slot
  4 492 800.
- **Test vector**: Byron tip at slot 4 492 700, `boundSlot = 4 492 800`,
  `stabilityWindow = 129600` → `maxFor = 4 622 400`. `forecastFor 4 622 399` OK,
  `forecastFor 4 622 400` → `OutsideForecastRange`.
- **Existing golden data**: NONE.

### SEL-43: The HFC picks the era for a forecast by comparing against the era's **known end**, and `PNil` means "past the last era we know"
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the era chosen for a forecast fixes the rules the next headers are validated under.
- **Applies to**: HFC
- **Behaviour**: `oneForecast` decides:
  - `annForecastEnd = Nothing` (transition not yet known) → delegate to the current era,
    report `TransitionUnknown annForecastTip`;
  - `Just end` and `sno < boundSlot end` → delegate to the current era, report
    `TransitionKnown (boundEpoch end)`;
  - `Just end` and `sno >= boundSlot end` → use the user-supplied `CrossEraForecaster`;
  - `Just end`, `sno >= boundSlot end`, but no next era in the type list →
    `OutsideForecastRange { maxFor = boundSlot end }`.
- **Naive-implementation trap**: deciding the era from the era *summary* (which is extended
  by the safe zone) rather than from the era's known end bound; the two differ exactly when
  the transition is not yet known.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:542`
  ```haskell
  oneForecast sno pairs (Current start AnnForecast{..}) =
    case annForecastEnd of
      Nothing -> endUnknown <$> forecastFor annForecast sno
      Just end ->
        if sno < boundSlot end
          then beforeKnownEnd end <$> forecastFor annForecast sno
          else case pairs of
            PCons translate _ -> afterKnownEnd end <$> crossEraForecastWith translate end sno annForecastState
            PNil -> throwError OutsideForecastRange { … outsideForecastMaxFor = boundSlot end, … }
  ```
- **Consequence if wrong**: forecasting with the wrong era's rules across a hard fork.
- **Test vector**: `end.boundSlot = 1000`. `forecastFor 999` → current era's forecaster;
  `forecastFor 1000` → cross-era forecaster with `bound = end`.
- **Existing golden data**: NONE.

---

## HFC block / header / tx wrapping and era indices

### SEL-44: There are **two** era-index numberings on the wire, and they differ
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an era index is how a block's era is read, so the wrong numbering makes Bean interpret Conway data as Babbage and emit blocks peers read as another era.
- **Applies to**: `CardanoBlock`, all node-to-node/node-to-client versions with the HFC
  enabled, and the on-disk databases
- **Behaviour**:
  - **Generic `encodeNS`** — used for headers, `GenTx`, `GenTxId`, `AnnTip`,
    `SerialisedHeader`, `MismatchEraInfo`, `ChainDepState`, `LedgerState` (via telescope
    tips) — writes `[listLen 2, word8 nsToIndex, payload]` with
    **Byron = 0, Shelley = 1, Allegra = 2, Mary = 3, Alonzo = 4, Babbage = 5, Conway = 6,
    Dijkstra = 7**.
  - **`CardanoBlock`'s bespoke `encodeDiskHfcBlock`** — used for whole *blocks* on disk and
    (wrapped in CBOR-in-CBOR) on the wire — writes `[listLen 2, word tag, payload]` with
    **Byron EBB = 0, Byron regular block = 1, Shelley = 2, Allegra = 3, Mary = 4,
    Alonzo = 5, Babbage = 6, Conway = 7, Dijkstra = 8**, and for Byron emits the *bare*
    Byron encoding (which already is a `[0|1, …]` pair) with no extra envelope.
- **Naive-implementation trap**: using one era-index table everywhere. Every Shelley-era
  block would be off by one and every Byron EBB/regular distinction lost.
- **Evidence**: generic —
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/AcrossEras.hs:133`
  ```haskell
  encodeNS es ns =
    mconcat
      [ Enc.encodeListLen 2
      , Enc.encodeWord8 (nsToIndex ns)
      , hcollapse (hzipWith apFn es ns)
      ]
  ```
  Cardano-specific —
  `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:166`
  ```haskell
      -- We are backwards compatible with Byron and thus use the exact same encoding.
      BlockByron   blockByron     ->                encodeDisk ccfgByron    blockByron
      -- For Shelley and later eras, we need to prepend the hard fork envelope.
      BlockShelley blockShelley   -> prependTag 2 $ encodeDisk ccfgShelley  blockShelley
      …
      BlockDijkstra blockDijkstra -> prependTag 8 $ encodeDisk ccfgDijkstra blockDijkstra
  ```
- **Consequence if wrong**: cannot read the chain database; peers reject our blocks; we
  mis-decode theirs.
- **Test vector** (verified byte-for-byte against the golden files in this tree):
  | file | first bytes | meaning |
  |---|---|---|
  | `golden/cardano/disk/Block_Byron_EBB` | `82 00 83 85 …` | tag 0 = Byron EBB |
  | `golden/cardano/disk/Block_Byron_regular` | `82 01 83 85 …` | tag 1 = Byron block |
  | `golden/cardano/disk/Block_Shelley` | `82 02 84 …` | tag 2 = Shelley |
  | `golden/cardano/disk/Block_Conway` | `82 07 85 …` | tag 7 = Conway |
  | `golden/cardano/disk/Block_Dijkstra` | `82 08 86 …` | tag 8 = Dijkstra |
  | `golden/cardano/CardanoNodeToNodeVersion2/Header_Byron_regular` | `82 00 82 82 01 19 0365 d818 …` | index 0 |
  | `golden/cardano/CardanoNodeToNodeVersion2/Header_Shelley` | `82 01 d818 5903e4 …` | index 1 |
  | `golden/cardano/CardanoNodeToNodeVersion2/Header_Conway` | `82 06 d818 590351 …` | index 6 |
  | `golden/cardano/CardanoNodeToNodeVersion2/Header_Dijkstra` | `82 07 d818 590351 …` | index 7 |
  | `golden/cardano/disk/AnnTip_Conway` | `82 06 83 …` | index 6 |
- **Existing golden data**: `ouroboros-consensus-cardano/golden/cardano/disk/*` and
  `ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/*`.

### SEL-45: Shelley-era payloads are CBOR-in-CBOR (`tag 24` byte string); Byron is not
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the CBOR-in-CBOR envelope decides whether a peer's block decodes, and a block that does not decode is a block rejected.
- **Applies to**: `CardanoBlock` headers over node-to-node
- **Behaviour**: a Shelley+ header on the wire is `[eraIndex, tag24(bytes(realHeader))]`;
  a Byron header is `[0, byronHeaderEncoding]` where the Byron encoding itself is
  `[nestedCtxt, tag24(bytes)]`. Whole *blocks* over node-to-node are additionally wrapped:
  `encodeNodeToNode ccfg _ = wrapCBORinCBOR (encodeDiskHfcBlock ccfg)` — so the outer layer
  is a `tag 24` byte string containing the disk-tagged block.
- **Naive-implementation trap**: forgetting the outer CBOR-in-CBOR on blocks, or applying it
  to headers, or applying it to Byron headers a second time.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:122`
  ```haskell
    encodeNodeToNode ccfg _ = wrapCBORinCBOR (encodeDiskHfcBlock ccfg)
    decodeNodeToNode ccfg _ = unwrapCBORinCBOR (decodeDiskHfcBlock ccfg)
  ```
  Golden confirmation: `Header_Shelley` begins `82 01 d8 18 59 03 e4` (`d818` = tag 24,
  `5903e4` = byte string of length 996).
- **Consequence if wrong**: peers cannot parse our headers/blocks.
- **Test vector**: a Shelley header on the wire wraps its payload in tag 24; a Byron one, at
  the same nesting level, does not.
  1. *Shelley header.* `8201d81843010203` → `[1, tag24(h'010203')]`. The golden
     `Header_Shelley` has exactly this prefix shape (`82 01 d8 18 59 03 e4`, tag 24 over a
     996-byte string); this is the same structure at a size a test can assert whole.
  2. *Discriminator — envelope omitted.* `820143010203` → `[1, h'010203']`. This is what an
     implementation that forgets `wrapCBORinCBOR` emits, and it is the failure the finding
     exists to catch. It must be **rejected**.
  3. *Discriminator — envelope applied twice.* `8201d818d81843010203` must also be rejected;
     double-wrapping is the other half of the trap.
  Note the asymmetry that makes this worth a vector at all: whole *blocks* over node-to-node
  get the outer `wrapCBORinCBOR` and headers do not, so an implementation that applies one
  rule to both is wrong in one direction or the other whichever rule it picks.
- **Existing golden data**: as SEL-44.

### SEL-46: `HardForkNodeToNodeDisabled` removes the era envelope entirely — and *throws* for non-first-era values
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — a Byron-only negotiated version can carry nothing else, so the outcome is fixed; whether Bean throws as the reference does or declines to negotiate that version is free.
- **Applies to**: legacy node-to-node/client versions (Byron-only `CardanoNodeToNodeVersion1`)
- **Behaviour**: when the negotiated version disables the HFC, the payload is the **bare
  first-era encoding** with no `[index, …]` wrapper. Encoding a value from any later era
  throws `HardForkEncoderFutureEra`; decoding always produces `Z`.
- **Naive-implementation trap**: always emitting the era envelope. A peer negotiating the
  legacy version then fails to decode every message.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:63`
  ```haskell
        (c0 :* _, HardForkNodeToNodeDisabled v0, Z x0) -> encodeNodeToNode c0 v0 x0
        (_, HardForkNodeToNodeDisabled _, S later) -> throw $ futureEraException (notFirstEra later)
        (_, HardForkNodeToNodeEnabled _ versions, _) -> encodeNS (hczipWith pSHFC aux ccfgs versions) ns
  ```
- **Consequence if wrong**: cannot interoperate with legacy peers.
- **Test vector**: with `HardForkNodeToNodeDisabled v0`, encoding a **Shelley** header must
  throw `HardForkEncoderFutureEra`
  (`…/HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:65-66`), encoding a **Byron**
  header must produce the bare Byron encoding with no `[index, …]` wrapper, and decoding any
  payload must always yield the `Z` (first-era) branch (`…/SerialiseNodeToNode.hs:95-96`) —
  including a payload that would decode as Shelley under the enabled variant.
- **Existing golden data**: `ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/*`
  (the enabled variant); the disabled variant is exercised by the byron-only golden dirs.

### SEL-47: `HardForkState` (telescope) is encoded as a CBOR list whose **length encodes the current era index**
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the telescope length is on-disk ledger-snapshot layout; a mismatch costs a full replay, never a verdict.
- **Applies to**: on-disk `LedgerState`/`ChainDepState` for `HardForkBlock`
- **Behaviour**: `encodeTelescope` writes `encodeListLen (1 + nsToIndex tip)` followed by
  one `Past` encoding per completed era and finally one `Current`. So a ledger state in
  Conway (index 6) is a 7-element list: 6 `Past`s then the `Current`. The decoder reads
  the list length `ix`, fails if `ix < 1`, and then reads `ix - 1` `Past`s.
- **Naive-implementation trap**: writing an explicit era index plus a list, or using
  indefinite-length encoding.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Serialisation/Common.hs:374`
  ```haskell
  encodeTelescope es (HardForkState st) =
    mconcat [ Enc.encodeListLen (1 + fromIntegral ix), … ]
   where
    -- The tip of the telescope also tells us the length
    ix :: Word8
    ix = nsToIndex (Telescope.tip st)
  ```
- **Consequence if wrong**: on-disk ledger snapshots unreadable → full chain replay.
- **Test vector**: a Conway `LedgerState` must begin with major type 4, length 7 (`0x87`).
- **Existing golden data**: `ouroboros-consensus-cardano/golden/cardano/disk/LedgerState_*`,
  `ExtLedgerState_*`, `ChainDepState_*`.

### SEL-48: `NestedCtxt` framing: `reconstructPrefixLen = 2` for Cardano, and byte 1 is the tag
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the nested-context prefix is the ImmutableDB's own framing for extracting a header from a stored block, so it constrains storage and not acceptance.
- **Applies to**: ImmutableDB/VolatileDB header extraction
- **Behaviour**: to slice a header out of a stored block without decoding it, the storage
  layer reads the first `PrefixLen` bytes and reconstructs a `NestedCtxt`. Cardano fixes
  `reconstructHfcPrefixLen _ = PrefixLen 2` and reads the era tag from
  `Short.index prefix 1` (byte offset 1), using the **block** tag numbering of SEL-44
  (0 = Byron EBB, 1 = Byron regular, 2 = Shelley, …, 8 = Dijkstra). The generic HFC
  implementation instead uses `2 + max(per-era prefix len)`.
  `encodeNestedCtxt` writes `[listLen 2, word8 index, eraSpecificCtxt]` using the *generic*
  `npWithIndices` numbering.
- **Naive-implementation trap**: mixing the two numberings again, or assuming the prefix
  length is the generic `2 + max(...)` for Cardano.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:205`
  ```haskell
    reconstructHfcPrefixLen _ = PrefixLen 2

    reconstructHfcNestedCtxt _ prefix blockSize =
      case Short.index prefix 1 of
        0 -> SomeSecond $ NestedCtxt (NCZ (Byron.CtxtByronBoundary blockSize))
        1 -> SomeSecond $ NestedCtxt (NCZ (Byron.CtxtByronRegular blockSize))
        2 -> SomeSecond $ NestedCtxt (NCS (NCZ Shelley.CtxtShelley))
        …
  ```
- **Consequence if wrong**: header extraction from the ImmutableDB returns garbage.
- **Test vector**: take the first `PrefixLen 2` bytes of a stored block and assert the era is
  read from **byte 1**, under the **block** numbering.
  1. *Stored Conway block prefix.* `8207` → `Short.index prefix 1 == 7` → Conway.
  2. *Discriminator against byte 0.* Byte 0 is `0x82`, the CBOR array header, and is the same
     for every era; an implementation reading it gets 130 and must fail rather than default.
  3. *Discriminator against the `AnnTip` numbering.* Conway's plain NS index is **6**
     (see SEL-25 case 3). A prefix of `8206` must reconstruct **Babbage**, not Conway. Assert
     the era each prefix maps to across `8200`…`8208`, since this is the numbering collision
     the finding warns about and a single-era test cannot see it.
  4. *Discriminator against the generic HFC prefix length.* Cardano fixes `PrefixLen 2`; the
     generic implementation is `2 + max(per-era prefix len)`. Assert the length is exactly 2,
     or a reader consuming more bytes still passes cases 1–3 and corrupts the block body.
- **Existing golden data**: `ouroboros-consensus-cardano/golden/cardano/disk/Block_*`
  (first two bytes are exactly this prefix).

### SEL-49: `OneEraHash` erases the era — hashes are compared as raw bytes across eras
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — cross-era hashes compare as raw bytes, and that comparison is what links the last Byron block to the first Shelley header.
- **Applies to**: `HardForkBlock` points, prev-hashes, `HeaderHash`
- **Behaviour**: `HeaderHash (HardForkBlock xs) = OneEraHash xs`, a bare `ShortByteString`
  with newtype-derived `Eq`/`Ord`/`Serialise`. `getHeaderFields` and `headerPrevHash` both
  project the era hash through `toShortRawHash`. Consequently a Byron hash and a Shelley
  hash with the same bytes are `==`, and the prev-hash check at the Byron→Shelley boundary
  works precisely because the era tag is dropped.
- **Naive-implementation trap**: tagging hashes with an era discriminator, so the first
  Shelley block's `prevHash` never matches the last Byron block's hash.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/AcrossEras.hs:436`
  ```haskell
  newtype OneEraHash (xs :: [k]) = OneEraHash {getOneEraHash :: ShortByteString}
    deriving newtype (Eq, Ord, NoThunks, Serialise, NFData, FromCBOR, ToCBOR)
  ```
  and `…/HardFork/Combinator/Block.hs:120`
  ```haskell
      case headerPrevHash hdr of
        GenesisHash -> GenesisHash
        BlockHash h -> BlockHash (OneEraHash $ toShortRawHash (Proxy @blk) h)
  ```
- **Consequence if wrong**: stall at every hard fork boundary (`UnexpectedPrevHash`).
- **Test vector**: last Byron block hash `H` (32 bytes); first Shelley header's
  `prevHash` must compare equal to `OneEraHash H`.
- **Existing golden data**: `ouroboros-consensus-cardano/golden/cardano/disk/HeaderHash_*`.

---

## Ticking

### SEL-50: Ticking to a slot at or past the next era's first slot performs the era transition — and can cross several eras at once
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — ticking across the boundary decides which era's rules validate the first block of the new era.
- **Applies to**: HFC
- **Behaviour**: `applyChainTick` on `HardForkBlock` first calls
  `State.extendToSlot cfg slot st`, whose per-era predicate is
  `guard (slot >= History.boundSlot endBound)` — **`>=`, not `>`**. The telescope extension
  is iterated, so a single tick can cross more than one era boundary. (That last clause is
  UNVERIFIABLE as at 2026-09-03 from the two ground-truth trees: `Telescope.extend` lives in
  `sop-extras`, a CHaP dependency that is not vendored here. The in-tree documentation at
  `…/HardFork/Combinator/State.hs:203-218` does describe a single tick translating
  era1 → era2 → era3, so the claim is documented but not provable from in-tree code. What would
  settle it: reading `sop-extras`' `Telescope.extend`, or a test that ticks a two-boundary
  span in one call.) Only *after* all
  translations does it run one `applyChainTickLedgerResult` in the resulting era.
  The `TransitionInfo` recorded in the ticked state is derived from the *extended* state.
- **Naive-implementation trap**: using `>` (the first slot of the new era is then still
  processed with the old era's rules), or handling only one transition per tick.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/State.hs:272`
  ```haskell
  whenExtend pcfg (K eraParams) cur =
    Comp $ K <$> do
      transition <- singleEraTransition' pcfg eraParams (currentStart cur) (unFlip $ currentState cur)
      let endBound = History.mkUpperBound eraParams (currentStart cur) transition
      guard (slot >= History.boundSlot endBound)
      return endBound
  ```
  and `…/HardFork/Combinator/Ledger.hs:203`
  ```haskell
    extended :: HardForkState (Flip LedgerState DiffMK) xs
    extended = State.extendToSlot cfg slot st
  ```
- **Consequence if wrong**: the first block of a new era is validated with the previous
  era's rules → invalid chain adopted, or the correct chain rejected.
- **Test vector**: Babbage ledger with a known Conway transition at slot `F`.
  `applyChainTick F` → the ticked state must be in **Conway**. `applyChainTick (F-1)` →
  still Babbage.
- **Existing golden data**: NONE.

### SEL-51: `tickChainDepState` rotates the Praos nonces **exactly once**, no matter how many epochs are skipped
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — rotating once per tick, however many epochs are skipped, fixes the epoch nonce every leader check uses.
- **Applies to**: Praos (Babbage+); TPraos has the analogous single `TICKN`
- **Behaviour**: `isNewEpoch ei lastSlot slot` is a *boolean*; if true, exactly one rotation
  is performed:
  `epochNonce ← candidateNonce ⭒ lastEpochBlockNonce`, `previousEpochNonce ← epochNonce`,
  `lastEpochBlockNonce ← labNonce`. If the target slot is two epochs ahead, the rotation
  still happens only once. Note also that `isNewEpoch` from `Origin` uses `EpochNo 0` as the
  reference, so ticking from Origin into epoch 0 is **not** a new epoch.
  `praosStateLastSlot` is updated only by `reupdateChainDepState` (header application), not
  by ticking — so ticking the same unticked state twice is idempotent in result.
- **Naive-implementation trap**: looping "for each epoch boundary crossed, rotate", which
  diverges as soon as a whole epoch passes without a block.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:452`
  ```haskell
      newEpoch = isNewEpoch (History.toPureEpochInfo praosEpochInfo) (praosStateLastSlot st) slot
      st' =
        if newEpoch
          then st { praosStateEpochNonce = praosStateCandidateNonce st ⭒ praosStateLastEpochBlockNonce st
                  , praosStatePreviousEpochNonce = praosStateEpochNonce st
                  , praosStateLastEpochBlockNonce = praosStateLabNonce st }
          else st
  ```
  and `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Ledger/Util.hs:29`
  ```haskell
  isNewEpoch ei reference newSlot = runIdentity $ do
    oldEpoch <- case reference of
      Origin -> return $ EpochNo 0
      NotOrigin s -> epochInfoEpoch ei s
    …
    pure $ newEpoch > oldEpoch
  ```
- **Consequence if wrong**: wrong epoch nonce → every VRF leader check disagrees → total
  partition.
- **Test vector**: `praosStateLastSlot = NotOrigin 431999` (last slot of epoch 0,
  `epochSize = 432000`). Tick to slot 432000 → one rotation. Tick the *same* state to slot
  1 296 000 (epoch 3) → still exactly **one** rotation.
- **Existing golden data**: `ouroboros-consensus-cardano/golden/cardano/disk/ChainDepState_*`.

### SEL-52: `isNewEpoch` deliberately avoids `epochInfoEpoch newSlot` — the target slot may be past the horizon
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — the `True`/`False` answer is fixed; avoiding `epochInfoEpoch` is how the reference reaches it without throwing past the horizon, and Bean must reach the same answer without throwing either.
- **Applies to**: Praos/TPraos ticking near an era boundary
- **Behaviour**: instead of asking the `EpochInfo` for the *target* slot's epoch (which
  could throw `PastHorizon`), it computes
  `epochsAfter = (newSlot - firstSlotOf(oldEpoch)) / epochSizeOf(oldEpoch)` and adds that to
  the old epoch. The stated precondition is that both slots are in the same era.
- **Naive-implementation trap**: calling the epoch-info lookup on the target slot, which
  throws for slots inside the safe zone but beyond the last era's known end.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Ledger/Util.hs:38`
  ```haskell
  -- Note that we don't call:
  -- > epochInfoEpoch ei newSlot
  -- because the 'EpochInfo' might have limited range. The precondition
  -- justifies the calculation that we do here.
  ```
- **Consequence if wrong**: crash (`PastHorizonException` escaping from a pure function).
- **Test vector**: `EpochInfo` whose horizon ends at slot 500 000; `lastSlot = 431 999`,
  tick to slot 460 000 → must return `True`, not throw.
- **Existing golden data**: NONE.

### SEL-53: Ticking preserves the ledger tip; the `LedgerView` may only be projected from a *ticked* state
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a `LedgerView` projected from an unticked state makes header validation and block application disagree about the same slot.
- **Applies to**: all eras
- **Behaviour**: `Ticked` is a data family enforcing the alternation tick → apply-block.
  `ledgerTipPoint (applyChainTick cfg slot st) == ledgerTipPoint st`. Ticking is total (it
  cannot fail). The forecast/tick agreement law is
  `forecastFor (ledgerViewForecastAt cfg st) slot == protocolLedgerView cfg (applyChainTick cfg slot st)`
  whenever the forecast succeeds.
- **Naive-implementation trap**: mutating the tip slot during a tick (so the *next* tick
  starts from the wrong reference and skips an epoch rotation), or letting a tick throw.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Ticked.hs:30`
  ```haskell
  -- Also note that a successful forecast … must equal … 'protocolLedgerView' cfg
  -- ('applyChainTick' cfg slot st). Thus a 'LedgerView' can only be projected
  -- from a 'Ticked' state, but cannot itself be ticked.
  ```
  the law at
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Ledger/SupportsProtocol.hs:76`
  (`_lemma_ledgerViewForecastAt_applyChainTick`), and the invariants in
  `ouroboros-consensus/docs/website/contents/explanations/ticking.md`
  ("**Tip invariance.** Ticking does not change the ledger tip…";
  "**Totality.** `applyChainTickLedgerResult` cannot fail.").
- **Consequence if wrong**: nonce/epoch drift; forecast and tick disagree → headers accepted
  that blocks then reject.
- **Test vector**: for a random ledger state and a slot inside the forecast range, assert
  `forecastFor(...) == protocolLedgerView(applyChainTick(...))` and
  `tipPoint(tick(st,s)) == tipPoint(st)`.
- **Existing golden data**: NONE (the lemma is stated but not wired into a test in this tree).

---

## Genesis (GDD) and the Limit on Eagerness

### SEL-54: The LoE caps the selection at `k` blocks past the LoE tip — and the trim is a *prefix* operation
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — the trim is applied to the candidate before it becomes the selection, so a different trim puts Bean on a different tip while it syncs; the k-cap on start-up is what stops a restart circumventing it.
- **Applies to**: nodes running Ouroboros Genesis (syncing); disabled when caught up
- **Behaviour**: the LoE fragment is the youngest header present on *all* candidate
  fragments. `trimToLoE` intersects the candidate with the (immutable-tip-anchored) LoE
  fragment and then:
  - if the LoE suffix is empty (the candidate contains the LoE tip) → keep the candidate
    prefix plus **at most `k`** blocks of its suffix (`AF.takeOldest k candSuffix`);
  - otherwise (the candidate diverges before the LoE tip) → keep only `candPrefix`.
  On startup, `maximalCandidates` is additionally limited to `k` when the LoE is enabled, so
  that a restart cannot circumvent the LoE.
- **Naive-implementation trap**: applying the trim to the diff *suffix* rather than the
  applied candidate — the diff suffix is anchored somewhere on the current chain and may not
  intersect the LoE fragment at all (the code documents exactly this).
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:839`
  ```haskell
          Just (candPrefix, _, candSuffix, loeSuffix) ->
            let trimmedCandSuffix = AF.takeOldest (fromIntegral k) candSuffix
                trimmedCand =
                  if AF.null loeSuffix
                    then fromJust $ AF.join candPrefix trimmedCandSuffix
                    else candPrefix
             in Diff.diff curChain trimmedCand
  ```
  and `…/ChainSel.hs:199`
  ```haskell
      -- We now prevent selecting more than k blocks in maximalCandidates
      -- when the LoE is enabled to avoid circumventing the LoE on startup.
  ```
  LoE definition: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/API.hs:1019`
  ("The LoE restrains the current selection of the node to be on the same chain as the LoE
  tip, and to not extend more than k blocks from it.").
- **Consequence if wrong**: a syncing node can be led onto an adversarial chain (the whole
  point of Genesis), or stalls because it trims too aggressively.
- **Test vector**: `k = 3`; LoE tip at block `L`; candidate `L → b1 → b2 → b3 → b4` →
  trimmed to `L → b1 → b2 → b3`. Candidate that forks *before* `L` → trimmed to its prefix
  up to the fork point.
- **Existing golden data**: NONE (`ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Genesis/*`
  has scenario tests).

### SEL-55: The genesis density rule: window is `succWithOrigin(loeTip) + sgen`, ties lose, and `>= k` blocks are required to compete
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — an idling peer's `ub` is 2, not 0, and header-less peers are skipped by the density rule entirely
- **Deviation**: MAY-HARDEN — the density rule decides which peers to disconnect, never which chain is valid; it is a defence, so a stricter rule drops honest peers and a looser one keeps an eclipsing peer.
- **Applies to**: Genesis-enabled syncing
- **Behaviour**: `firstSlotAfterGenesisWindow = succWithOrigin (AF.headSlot loeFrag) + SlotNo sgen`.
  Each peer's candidate suffix is clipped at that slot. Then:
  - `lowerBound` = number of headers in the clipped fragment;
  - `upperBound` = `lowerBound + potentialSlots`, where `potentialSlots` is 0 if the peer
    already has a header at or beyond the window's end, else the number of unknown trailing
    slots `firstSlotAfterGenesisWindow - succWithOrigin(headSlot clippedFragment)`;
  - `offersMoreThanK` = the peer's *total* suffix length `> k` (strictly).
  A peer whose `csLatestSlot` is `Nothing` — one that has sent **no headers at all** — is
  dropped from `densityBounds` before any of this ("Skip peers that haven't sent any headers
  yet. They should be disconnected by timeouts instead"), so such a peer can never be
  GDD-disconnected; that is the timeouts' job, not the density rule's.
  Peer0 is then disconnected iff there is a peer1 such that: `idling0 || not (AF.null frag0)
  || hasBlockAfter0`; the two fragments' last points differ; (`peer1.offersMoreThanK` or
  `peer0.lowerBound == peer0.upperBound`); and `peer1.lowerBound >= (idling0 ? lb0 : ub0)`.
  **Equal density is enough to disconnect peer0** — the honest chain is expected to be
  strictly denser. Note that idling does **not** zero peer0's `ub`: `ub0` is always
  `lb0 + potentialSlots`; idling only changes *which* of `lb0`/`ub0` the last guard compares
  against.
- **Naive-implementation trap**: requiring peer1 to be *strictly* denser (adversarial dynamo
  and objector then both survive); or using `>= k` for `offersMoreThanK`; or measuring the
  window from the LoE tip's slot rather than its successor; or assuming an idling peer's upper
  bound collapses to its lower bound (it does not — see the vector); or including
  header-less peers in the density computation, which lets the rule disconnect a peer the
  reference leaves to the timeouts.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Genesis/Governor.hs:500`
  ```haskell
  firstSlotAfterGenesisWindow = succWithOrigin loeIntersectionSlot + SlotNo sgen
  ```
  `…/Governor.hs:395-397`
  ```haskell
    -- Skip peers that haven't sent any headers yet.
    -- They should be disconnected by timeouts instead.
    latestSlot <- toList (csLatestSlot state)
  ```
  `…/Governor.hs:400-425` (`hasBlockAfter`, `potentialSlots`, `unknownTrailingSlots`,
  `lowerBound`, `upperBound = lowerBound + potentialSlots`), `…/Governor.hs:433`
  (`offersMoreThanK = totalBlockCount > unNonZero k`), `…/Governor.hs:467`
  (`guard $ idling0 || not (AF.null frag0) || hasBlockAfter0`) and
  `…/Governor.hs:476`
  ```haskell
              guard $ offersMoreThanK || lb0 == ub0
              -- peer1 has the same or better density than peer0
              …
              guard $ lb1 >= (if idling0 then lb0 else ub0)
  ```
  `sgen` comes from `eraGenesisWin` via `slotToGenesisWindow` evaluated at
  `succWithOrigin (AF.headSlot loeFrag)` against the **immutable** ledger state
  (`…/Governor.hs:238`-`:259`), which on mainnet equals the stability window (129600 for Shelley
  eras, 4320 for Byron).
- **Consequence if wrong**: honest peers disconnected (loss of connectivity) or adversarial
  peers retained (eclipse during sync).
- **Test vector**: `sgen = 2`, `k = 1`, LoE tip at `Origin`, so
  `firstSlotAfterGenesisWindow = succWithOrigin Origin + 2 = 2`.
  - peer1: headers at slots 0 and 1 → `lb1 = 2`, `ub1 = 2`, and `offersMoreThanK` holds
    (`2 > 1`).
  - peer2: `csLatestSlot = Just …` (it *must* have one — a peer with `Nothing` is skipped
    entirely), empty clipped fragment, `idling = True` → `lb0 = 0` and
    `ub0 = 0 + (2 − succWithOrigin Origin) = 2`. **`ub0` is 2, not 0.**
  Guards: `idling0` ✓; last points differ ✓; `offersMoreThanK` ✓; `lb1 (2) >= lb0 (0)` because
  peer0 is idling ✓ → peer2 is disconnected.
  Two variants that pin the rest of the rule: peer2 **not** idling → the last guard becomes
  `lb1 (2) >= ub0 (2)` ✓, still disconnected; and with `sgen = 3` and peer2 not idling,
  `ub0 = 3` and `2 >= 3` fails → peer2 is **kept**.
  Ground truth: the worked example in `Note [Chain disagreement]` at `…/Governor.hs:502-523`,
  which says in as many words that "the upperbound of the density of peer1 is also 2".
- **Existing golden data**: `ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Genesis/Tests/*`.

### SEL-56: A candidate that has no intersection with the current selection is treated as *empty*, not skipped
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — the fallback fragment feeds the LoE, which caps the selection, so filtering such peers out lets Bean select past a point a peer disagrees with.
- **Applies to**: GDD with ChainSync Jumping
- **Behaviour**: `sharedCandidatePrefix`'s `splitAfterImmutableTip` returns
  `AF.takeOldest 0 curChain` (the empty fragment anchored at the immutable tip) when a
  peer's fragment does not intersect the selection — rather than dropping the peer from the
  density computation. Likewise `sanitizeLoEFrag` falls back to the empty fragment anchored
  at the immutable tip.
- **Naive-implementation trap**: filtering such peers out. That lets the LoE advance past a
  point some peer disagrees with, defeating the LoE.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Genesis/Governor.hs:306`
  ```haskell
  splitAfterImmutableTip (peer, frag) =
    case AF.splitAfterPoint frag immutableTip of
      -- When there is no intersection, we assume the candidate fragment is
      -- empty and anchored at the immutable tip.
      -- See Note [CSJ truncates the candidate fragments].
      Nothing -> (peer, AF.takeOldest 0 curChain)
      Just (_, suffix) -> (peer, suffix)
  ```
  and `…/ChainSel.hs:793`.
- **Consequence if wrong**: the LoE advances too eagerly during sync.
- **Test vector**: two peers, one whose fragment does not intersect the selection → the LoE
  fragment must be the empty fragment at the immutable tip, not the other peer's fragment.
- **Existing golden data**: NONE.

---

## Configuration invariants

### SEL-57: `k` must be identical in every era
- **Severity**: VALIDITY (re-graded from CONSENSUS-CRITICAL by the review of 2026-09-03: a start-up configuration check, not a runtime chain rule)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the runtime rollback bound is the single `hardForkConsensusConfigK` in every era, so reading `k` per era diverges; only whether a mismatched genesis pair is refused at start-up is Bean's choice.
- **Applies to**: `CardanoBlock`
- **Behaviour**: the HFC's `protocolSecurityParam` is a single `hardForkConsensusConfigK`,
  not a per-era projection. Byron's `protocolConsts.k` and Shelley's `securityParam` must
  agree (mainnet: both 2160); the node's sanity checks enforce this.
- **Naive-implementation trap**: reading `k` from whichever era's genesis file is convenient
  at the point of use.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Protocol.hs:132`
  ```haskell
    -- Security parameter must be equal across /all/ eras
    protocolSecurityParam = hardForkConsensusConfigK
  ```
  The enforcement is a **start-up** check, not a runtime chain rule: `configAllSecurityParams`
  for a `HardForkBlock` is `hardForkConsensusConfigK :| perEraConsensusConfigSecurityParams …`
  (`ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Node/SanityCheck.hs:21-25`),
  and `checkSecurityParamConsistency` reports `InconsistentSecurityParam` when those are not all
  equal (`ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Block/SupportsSanityCheck.hs:35`
  and `:155-163`, run from `sanityCheckConfig` at `:169-174`). At runtime the node uses the
  single `hardForkConsensusConfigK` regardless — which is why this is graded VALIDITY rather
  than CONSENSUS-CRITICAL.
  Mainnet values: `cardano-node/configuration/cardano/mainnet-byron-genesis.json`
  `protocolConsts.k = 2160`; `mainnet-shelley-genesis.json` `securityParam = 2160`.
- **Consequence if wrong**: inconsistent rollback limits across the hard fork.
- **Test vector**: a config with Byron `k = 2160` and Shelley `securityParam = 432` must be
  rejected at startup.
- **Existing golden data**: NONE.

---

## Behaviours the catalogue did not state (added by the review of 2026-09-03)

### SEL-58: When several candidates are preferable, the ChainDB validates them in **`Ord` order** — not `preferCandidate` order
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT (selection) — the `Ord` sort decides which of several preferable candidates is validated and adopted first, so a different ranking selects a different fork with no invalid block anywhere in it.
- **Applies to**: ChainDB chain selection, all eras
- **Behaviour**: `chainSelection` receives *all* the candidate `ChainDiff`s that
  `preferAnchoredCandidate` already judged preferable to the current chain, and then decides
  between them in a completely different way: it **sorts** them with
  `sortBy ((flip $ compareChainDiffs bcfg weights curChain) `on` fst)` — i.e. best first — and
  validates the head of the list. If only a proper prefix of that candidate is valid, the
  prefix is re-tested against the current chain with `preferAnchoredCandidate`, put back into
  the list if it still wins, and the list is **re-sorted**; then the loop repeats. The first
  fully valid candidate is selected.
  `compareChainDiffs` applies both diffs to the current chain (they all share its anchor, which
  is how the intersection precondition is met) and compares the resulting fragments with
  `compareAnchoredFragments`, which — with Peras disabled — bottoms out in
  `compare (selectView cfg tip) (selectView cfg tip')`, i.e. the **`Ord` relation of SEL-03**,
  never `preferCandidate`.
  **How this coexists with SEL-07.** The two relations have different jobs and different
  requirements. `preferCandidate` answers one question — "is this candidate strictly better
  than *the chain I am on*?" — and is only ever applied pairwise against the current chain, so
  its non-transitivity is harmless there. Ranking several candidates *against each other*
  requires a transitive order, and that is exactly what `Ord` is: `Ord (PraosTiebreakerView c)`
  runs `comparePraos` with `UnrestrictedVRFTiebreaker` unconditionally (SEL-03), which restores
  transitivity by ignoring the slot-distance restriction. So the reference never sorts with the
  non-transitive relation, and never switches with the transitive one. A port must keep the
  same split.
- **Naive-implementation trap**: (a) validating candidates in arrival order, or in the order a
  `HashMap` iterates them — with two candidates that tie under `Ord` this silently selects a
  different chain from the reference; (b) sorting with `preferCandidate` (SEL-07 — the sort
  contract is violated); (c) forgetting the **re-sort** after a candidate is truncated to a
  valid prefix, which can select a worse chain than the reference when the truncated prefix is
  no longer the best; (d) dropping the truncated prefix unconditionally instead of re-testing
  it with `preferAnchoredCandidate` (or keeping it unconditionally — an empty truncation must
  be dropped).
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:1137-1143`
  ```haskell
    $ go (sortCandidates (NE.toList chainDiffs))
   where
    sortCandidates = sortBy ((flip $ compareChainDiffs bcfg weights curChain) `on` fst)
  ```
  the truncate/re-sort loop at `…/ChainSel.hs:1160-1183`
  ```haskell
            candidates1 <- truncateRejectedBlocks candidates0
            let newReason = preferAnchoredCandidate bcfg weights curChain (Diff.getSuffix candidate')
            let candidates2 = case newReason of
                  ShouldSwitch reason' -> (candidate', reason') : candidates1
                  ShouldNotSwitch{} -> candidates1
            go (sortCandidates candidates2)
  ```
  and `compareChainDiffs` at `…/ChainSel.hs:1420-1438`, which delegates to
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/AnchoredFragment.hs:101-149`.
- **Consequence if wrong**: two honest nodes given the same set of candidate chains select
  different ones — a fork with no invalid block anywhere in it.
- **Test vector**: `k = 10`, current chain `… A`; two candidates that both extend `A` by one
  block, equal `blockNo`, different issuers, slots 100 and 103, VRFs `0x20` and `0x10`, Conway
  config. Both are preferable to the current chain. `Ord` ranks the `0x10` candidate first, so
  it must be the one validated first and — being valid — selected, *whatever order the two were
  added in*. Repeat with the arrival order swapped and assert the same selection. Second case:
  make the `0x10` candidate's second block invalid so it truncates to a prefix that is no
  longer preferable, and assert the `0x20` candidate is then selected.
- **Existing golden data**: NONE (`ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/ChainDB/*`
  has model-based tests of the ChainDB, but nothing pins this ordering as a golden).

### SEL-59: `compareAnchoredFragments`' empty cases mirror `preferAnchoredCandidate`'s but return an `Ordering`
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT (selection) — these empty cases produce the `Ordering` that ranks candidates in SEL-58, so they decide which chain is adopted.
- **Applies to**: candidate sorting (SEL-58) and BlockFetch priority, all eras
- **Behaviour**: the `Ord`-side twin of SEL-15, with the same intersect precondition and the
  same four cases, but yielding `LT`/`EQ`/`GT` instead of `ShouldSwitch`/`ShouldNotSwitch`:
  - both empty → `EQ` (the fragments intersect and are both empty, so their anchors are equal
    and they denote the same chain);
  - `frag1` empty, `frag2` non-empty → `EQ` if `frag2`'s tip **is** `frag1`'s anchor point
    (same chain), otherwise `LT` (a strict extension);
  - the symmetric case → `EQ` or `GT`;
  - both non-empty → `compare (selectView tip1) (selectView tip2)`.
- **Naive-implementation trap**: comparing fragment lengths, or returning `LT`/`GT` in the
  "candidate's tip is exactly our anchor" case. Both make two representations of *the same
  chain* compare unequal, which perturbs the candidate sort of SEL-58 and can select a
  different chain.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/AnchoredFragment.hs:114-149`
  ```haskell
          (Empty _, Empty _) -> EQ
          (Empty anchor, _ :> tip') ->
            if blockPoint tip' == AF.castPoint (AF.anchorToPoint anchor) then EQ else LT
          (_ :> tip, Empty anchor') ->
            if blockPoint tip == AF.castPoint (AF.anchorToPoint anchor') then EQ else GT
          (_ :> tip, _ :> tip') ->
            compare (selectView cfg (getHeader1 tip)) (selectView cfg (getHeader1 tip'))
  ```
  with the precondition documented at `:92-100` ("the fragments must intersect"; the ChainDB
  establishes it by enlarging every candidate to the immutable-tip anchor).
- **Consequence if wrong**: a different candidate is validated first (SEL-58), or BlockFetch
  prioritises the wrong peer.
- **Test vector**: `ours = Empty (anchor = point P)`, `cand` a fragment whose tip is exactly
  `P` → `EQ` in both argument orders. Same `ours`, `cand` tip = the successor of `P` → `LT`
  one way and `GT` the other. Both empty at the same anchor → `EQ`.
- **Existing golden data**: NONE.

### SEL-60: The ChainSync client only ever offers intersection points **within its current fragment**, and terminates with `ForkTooDeep` when none matches
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — the offered intersection points and the `ForkTooDeep` termination are peer handling; no block's validity turns on them, though offering points past `k` keeps peers the ChainDB can never follow.
- **Applies to**: the ChainSync client, all eras
- **Behaviour**: SEL-19 is the ChainDB side of "no rollback past the immutable tip"; this is the
  peer-facing side. When the client looks for an intersection it sends
  `MsgFindIntersect` with `AF.selectPoints (mkOffsets k maxOffset) ourFrag`, where `ourFrag` is
  `getCurrentChain` — at most `k` blocks (SEL-16) — and
  `mkOffsets k maxOffset = [0] ++ takeWhile (< l) [fib n | n <- [2..]] ++ [l]` with
  `l = min k maxOffset`. So every offered point is within the last `k` blocks *and* the offsets
  are Fibonacci-spaced, ending with the fragment's anchor. If the server finds none of them on
  its chain, `recvMsgIntersectNotFound` fires and the client **terminates the protocol** with
  `ForkTooDeep intersection ourTip theirTip` — the peer forked more than `k` blocks back and is
  useless to us. Once an intersection is known, a later change to our own chain that destroys it
  yields `NoMoreIntersection` instead.
- **Naive-implementation trap**: (a) offering points from the whole ImmutableDB, which invites a
  deep rollback the ChainDB will then refuse to apply (SEL-19) and keeps a peer that can never
  serve us; (b) disconnecting at a depth `< k`, which drops honest peers that are legitimately
  `k` blocks behind; (c) offering a dense list of every point in the fragment (correct, but
  `k = 2160` points per intersection round-trip); (d) treating "no intersection" as a
  *protocol violation* to be punished rather than a normal termination.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1053-1078`
  ```haskell
    let maxOffset = fromIntegral (AF.length ourFrag)
        k = protocolSecurityParam (configConsensus cfg)
        offsets = mkOffsets k maxOffset
        points = map castPoint $ AF.selectPoints (map fromIntegral offsets) ourFrag
    …
          , recvMsgIntersectNotFound = \theirTip' ->
              terminate $ mkResult (ourTipFromChain ourFrag) (Their theirTip')
  ```
  `mkOffsets` at `…/Client.hs:2039-2043`, the initial `mkResult = ForkTooDeep GenesisPoint` at
  `…/Client.hs:869-874`, and the result type at `…/Client.hs:2196-2210`. Note that
  `forksAtMostKWeight`
  (`ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/AnchoredFragment.hs:70-89`)
  states the same "at most `k` weight of rollback" property but is used **only** by the ChainDB
  model tests, not by the client; the client enforces it by *which points it offers*.
- **Consequence if wrong**: an eclipse-prone node that keeps peers it can never follow, or one
  that disconnects honest peers a few blocks behind.
- **Test vector**: `k = 5`, our chain #0..#9 so `ourFrag` is #5..#9 anchored at #4.
  `maxOffset = 5`, `l = 5`, `mkOffsets` = `[0, 1, 2, 3, 5]` (`fib 2..fib 5` = 1,2,3,5, taking
  those `< 5`, then `5`) → the offered points are the tip and its 1st, 2nd, 3rd and 5th
  ancestors, i.e. #9, #8, #7, #6 and the anchor #4. A server whose chain forks at #3 matches
  none → the client terminates with `ForkTooDeep`. A server forking at #6 matches → sync
  proceeds.
- **Existing golden data**: NONE.

### SEL-61: A header from the wrong era fails **twice**, with two different error types in two different layers
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MECHANISM-FREE — the wrong-era header is rejected either way; the two error types only record which layer caught it, and the envelope always wins the race.
- **Applies to**: `CardanoBlock`
- **Behaviour**: SEL-23 covers the ledger/envelope side (`HardForkEnvelopeErrWrongEra`, raised
  by matching the header against the ticked `HardForkLedgerView`). The **protocol** side is
  separate: `update` for `HardForkProtocol` matches the `OneEraValidateView` against the ticked
  `HardForkChainDepState` and throws `HardForkValidationErrWrongEra (MismatchEraInfo …)` on a
  mismatch. Different error constructor, different type
  (`HardForkValidationErr` vs `HardForkEnvelopeErr`), different wrapper in `HeaderError`
  (`HeaderProtocolError` vs `HeaderEnvelopeError`), and — because `validateHeader` runs the
  envelope first (SEL-20) — the envelope error is the one a node actually reports for a
  well-formed wrong-era header. The protocol-side check is the backstop.
- **Naive-implementation trap**: implementing one "wrong era" error and reporting it from
  whichever check happens to run first. The two are distinguishable on the wire in traces and
  in tests, and a port that collapses them will disagree with a conformance harness that
  asserts the error classification (SEL-20's concern).
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Protocol.hs:315-340`
  ```haskell
    | -- | We tried to apply a block from the wrong era
      HardForkValidationErrWrongEra (MismatchEraInfo xs)
  …
      case State.match view chainDepState of
        Left mismatch ->
          throwError $ HardForkValidationErrWrongEra . MismatchEraInfo $ …
  ```
- **Consequence if wrong**: misclassified errors → wrong peer punishment, and a test suite that
  cannot tell the two layers apart.
- **Test vector**: tick a Babbage `ExtLedgerState` to a slot before the Conway transition and
  offer a Conway header: the reported error must be `HeaderEnvelopeError
  (HardForkEnvelopeErrWrongEra …)` (SEL-23), **not** the protocol one. Then call
  `updateChainDepState` directly with a Conway `ValidateView` against a ticked Babbage
  `HardForkChainDepState` → `HardForkValidationErrWrongEra`.
- **Existing golden data**: NONE.

### SEL-62: Crossing Alonzo→Babbage **translates the `ChainDepState`**, and the two nonce fields do not map one-to-one
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the Alonzo→Babbage `ChainDepState` translation fixes the nonces every later leader check is computed against.
- **Applies to**: the Alonzo→Babbage boundary (mainnet epoch 365) — the TPraos→Praos protocol
  change
- **Behaviour**: this is the only era boundary in Cardano's history at which the *protocol*
  changes, so the `ChainDepState` itself is translated by `TranslateProto (TPraos c) (Praos c)`.
  The mapping is:
  - `praosStateLastSlot = tpraosStateLastSlot`
  - `praosStateOCertCounters = Map.mapKeysMonotonic coerce certCounters` (the counters from
    `PrtclState`, re-keyed by coercing the key hashes — same bytes, different phantom type)
  - `praosStateEvolvingNonce = evolvingNonce` and `praosStateCandidateNonce = candidateNonce`
    (the second and third fields of `PrtclState`)
  - `praosStateEpochNonce = ticknStateEpochNonce csTickn`
  - `praosStatePreviousEpochNonce = ticknStateEpochNonce csTickn` **as well** — the source
    comments it "same as current epoch nonce", because TPraos's `TicknState` has no
    previous-epoch field to carry over
  - `praosStateLabNonce = csLabNonce`
  - `praosStateLastEpochBlockNonce = ticknStatePrevHashNonce csTickn` — note the **crossed**
    naming: Praos's *last epoch block* nonce comes from TPraos's *prev hash* nonce.
  The ledger view is translated in the same instance: `plvPoolDistr` from `tplvPoolDistr`, and
  `plvMaxHeaderSize`/`plvMaxBodySize`/`plvProtocolVersion` out of `tplvChainChecks` — which is
  what makes SEL-26's "Praos reads the version from the ledger view" work at the boundary.
- **Naive-implementation trap**: (a) initialising `praosStatePreviousEpochNonce` to
  `NeutralNonce` or to `ticknStatePrevHashNonce` instead of duplicating the epoch nonce;
  (b) matching the two nonce fields by name (`lastEpochBlockNonce` ← `labNonce`) rather than by
  the mapping above; (c) rebuilding the state from the ledger instead of translating it, which
  loses the in-flight `evolvingNonce`/`candidateNonce`; (d) dropping the opcert counters, which
  makes every pool's next block fail the counter check.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:760-785`
  ```haskell
  instance TranslateProto (TPraos c) (Praos c) where
    …
    translateChainDepState _ tpState =
      PraosState
        { praosStateLastSlot = tpraosStateLastSlot tpState
        , praosStateOCertCounters = Map.mapKeysMonotonic coerce certCounters
        , praosStateEvolvingNonce = evolvingNonce
        , praosStateCandidateNonce = candidateNonce
        , praosStateEpochNonce = epochNonce
        , praosStatePreviousEpochNonce = epochNonce -- same as current epoch nonce
        , praosStateLabNonce = csLabNonce
        , praosStateLastEpochBlockNonce = SL.ticknStatePrevHashNonce csTickn
        }
     where
      SL.ChainDepState{SL.csProtocol, SL.csTickn, SL.csLabNonce} = tpraosStateChainDepState tpState
      SL.PrtclState certCounters evolvingNonce candidateNonce = csProtocol
      epochNonce = SL.ticknStateEpochNonce csTickn
  ```
- **Consequence if wrong**: every VRF leader check disagrees from the first Babbage epoch
  boundary onwards — a total partition at mainnet epoch 365, unrecoverable without a resync.
- **Test vector**: take the golden `ChainDepState_Alonzo` (a TPraos state), run
  `translateChainDepState`, and assert field-by-field against the eight-way mapping above; in
  particular assert `praosStatePreviousEpochNonce == praosStateEpochNonce` and
  `praosStateLastEpochBlockNonce == ticknStatePrevHashNonce` of the source, and that the opcert
  counter map is byte-identical after the key coercion. Then tick the translated state across
  an epoch boundary (SEL-51) and check the rotation produces the same `epochNonce` as the
  Haskell node.
- **Existing golden data**: `ouroboros-consensus-cardano/golden/cardano/disk/ChainDepState_*`
  (the per-era states; the *translation* between two of them is not golden).

### SEL-63: When the interpreter cannot answer, the wall clock reports `CurrentSlotUnknown` and backs off — it never guesses
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — refusing to guess a slot costs at most a forging opportunity and never changes what Bean accepts; the reference's back-off already *is* the hardened behaviour, and extrapolating is the unsafe direction.
- **Applies to**: `BlockchainTime` on a `HardForkBlock`
- **Behaviour**: the catalogue's time section stops at the query layer; this is what the node
  does with a `PastHorizon` at the *top* of that layer. `getCurrentSlot'` runs
  `HF.wallclockToSlot now` against the cached summary and, on `Left ex`, traces
  `TraceCurrentSlotUnknown now ex`, waits a `BackoffDelay`, and returns `CurrentSlotUnknown` —
  it does **not** extrapolate a slot number. Separately, when the slot recomputed after a delay
  is not greater than the previous one, the clock is treated as having moved back: a rewind
  within `maxClockRewind` traces `TraceSystemClockMovedBack` and **re-reports the previous
  slot** (the slot number never goes backwards), while a larger rewind throws
  `SystemClockMovedBack m n`.
- **Naive-implementation trap**: (a) extrapolating "current slot" from the last known era's
  slot length when the interpreter refuses — the node then forges in a slot it has no right to
  compute, and its blocks are rejected as from the future; (b) letting the reported slot number
  decrease after an NTP adjustment; (c) treating any backwards clock movement as fatal (small
  rewinds are tolerated) or none of them as fatal.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/BlockchainTime/WallClock/HardFork.hs:166-176`
  ```haskell
  getCurrentSlot' tracer SystemTime{..} run getBackoffDelay = do
    now <- systemTimeCurrent
    mSlot <- atomically $ HF.cachedRunQuery run $ HF.wallclockToSlot now
    case mSlot of
      Left ex -> do
        traceWith tracer $ TraceCurrentSlotUnknown now ex
        BackoffDelay delay <- getBackoffDelay
        return (CurrentSlotUnknown, now, delay)
      Right (slot, _inSlot, timeLeft) -> return (CurrentSlot slot, now, timeLeft)
  ```
  and the clock-rewind handling at `…/WallClock/HardFork.hs:140-151`.
- **Consequence if wrong**: blocks forged in the wrong slot (rejected by every peer), or a node
  that stalls permanently instead of backing off and retrying after the horizon moves.
- **Test vector**: an `Interpreter` whose last era ends at slot 500 with a bounded safe zone;
  ask for the current slot at a wall-clock time corresponding to slot 600 → `CurrentSlotUnknown`
  plus one `TraceCurrentSlotUnknown`, never `CurrentSlot 600`. Then: read slot `n`, move the
  system clock back by less than `maxClockRewind`, read again → the same slot `n` and a
  `TraceSystemClockMovedBack`; move it back by more → `SystemClockMovedBack`.
- **Existing golden data**: NONE.

### SEL-64: The checkpoint check fires **only** for block numbers present in the checkpoint map
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — a header at a checkpointed block number whose hash differs is rejected, and treating a missing entry as a failure rejects every header instead.
- **Applies to**: all eras; mainnet ships a non-empty checkpoint map
- **Behaviour**: step 4 of SEL-20 is conditional. `validateIfCheckpoint` looks the header's
  **`blockNo`** up in the `CheckpointsMap`; if there is no entry it does nothing at all, and if
  there is one it throws `CheckpointMismatch blockNo expectedHash actualHash` unless the header
  hash matches exactly. The key is the block number, not the slot and not the hash, and an
  empty map disables the check entirely.
- **Naive-implementation trap**: (a) keying the map by slot number; (b) rejecting any header
  whose block number is *between* two checkpoints (the map is sparse — only listed block
  numbers are checked); (c) treating a missing checkpoint as a failure; (d) running the check
  before the prev-hash check and so reporting `CheckpointMismatch` where the reference reports
  `UnexpectedPrevHash` (SEL-20 fixes the order).
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:431-441`
  ```haskell
  validateIfCheckpoint checkpointsMap hdr =
    whenJust (Map.lookup (blockNo hdr) $ unCheckpointsMap checkpointsMap) $
      \checkpoint ->
        when (headerHash hdr /= checkpoint) $
          throwError $ CheckpointMismatch (blockNo hdr) checkpoint (headerHash hdr)
  ```
- **Consequence if wrong**: either every header is rejected once a checkpoint map is
  configured, or the long-range-attack protection checkpoints exist for is silently absent.
- **Test vector**: `CheckpointsMap = { BlockNo 100 ↦ H }`. Header with `blockNo = 100` and hash
  `H` → passes. Header with `blockNo = 100` and hash `H'` → `CheckpointMismatch 100 H H'`.
  Header with `blockNo = 101` and any hash → passes (no entry). Header with `blockNo = 100`,
  hash `H'` **and** a wrong prev-hash → `UnexpectedPrevHash`, because the prev-hash check runs
  first (SEL-20).
- **Existing golden data**: NONE in the consensus tree; mainnet's checkpoints ship in the
  `cardano-node` configuration.

### SEL-65: With Peras enabled, selection compares **weights of the suffixes after the intersection**, not fragments
- **Severity**: VALIDITY (becomes CONSENSUS-CRITICAL if Peras is ever activated)
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT (selection), prospectively — the weighted and unweighted paths agree while every block weighs 1 and select different chains the day Peras arms, so the weight type has to exist before then.
- **Applies to**: `PerasWeightSnapshot` non-empty; **not live on mainnet today**
- **Behaviour**: every comparison in SEL-15, SEL-18, SEL-58 and SEL-59 has a second branch that
  the catalogue's "with Peras disabled, weight is just length" shorthand hides. When the weight
  snapshot is non-empty, `preferAnchoredCandidate` and `compareAnchoredFragments` **intersect**
  the two fragments and compare `weightedSelectView cfg weights` of the two *suffixes after the
  intersection* — there is no empty-fragment case analysis at all, and a non-intersecting pair
  is an `error`, not an `EQ`. `takeVolatileSuffix` likewise stops being `AF.anchorNewest k` and
  becomes `takeLongestSuffix (totalWeightOfFragment snap) (<= k)`, i.e. `k` is interpreted as a
  **weight** budget, so the current chain fragment is no longer bounded by `k` *blocks*
  (SEL-16). The `ReasonForSwitch'` type is correspondingly an `Either`: `Left` for the weighted
  path, `Right` for the unweighted one.
- **Naive-implementation trap**: modelling weight as `int length` — writing
  `fragment.size()` where the reference writes `weightOf`, or typing the security parameter as
  "number of blocks" in a way that cannot later carry a weight. The two paths agree today
  (every block has weight 1), so the mistake is invisible until Peras activates and then forks
  the chain.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/AnchoredFragment.hs:204-213`
  ```haskell
    | otherwise =
        case AF.intersect ours cand of
          Nothing -> error "precondition violated: fragments must intersect"
          Just (_oursPrefix, _candPrefix, oursSuffix, candSuffix) ->
            case preferCandidate (projectChainOrderConfig cfg)
                   (weightedSelectView cfg weights oursSuffix)
                   (weightedSelectView cfg weights candSuffix) of …
  ```
  the same shape for `compareAnchoredFragments` at `…/Util/AnchoredFragment.hs:143-149`, and
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Peras/Weight.hs:369-376`
  ```haskell
  takeVolatileSuffix snap secParam
    | Map.null $ getPerasWeightSnapshot snap = AF.anchorNewest (unPerasWeight k)
    | otherwise = takeLongestSuffix (totalWeightOfFragment snap) (<= k)
  ```
- **Consequence if wrong**: nothing today; a fork on the day Peras activates, plus a type
  system that cannot express the fix.
- **Test vector**: assert the disabled path first — with an empty `PerasWeightSnapshot`, every
  vector in SEL-15/SEL-18/SEL-58 must go through the `AF.anchorNewest`/length branch. Then, with
  a snapshot giving one block weight 2, assert that `takeVolatileSuffix` with `k = 3` keeps a
  *shorter* fragment than three blocks, and that a 2-block candidate suffix can beat a 3-block
  one. Keep this vector marked "not exercised on mainnet".
- **Existing golden data**: NONE.

### SEL-66: Byron's forecast `at` is `NotOrigin 0` at genesis while its `ledgerTipSlot` is `Origin` — they must not be assumed equal
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the forecast anchor at Byron genesis fixes the range headers may be validated in, one slot of which is the whole Byron era's first slot.
- **Applies to**: Byron, at genesis (and any Byron state before the first block)
- **Behaviour**: two things that look like "the tip" disagree for Byron.
  `ledgerViewForecastAt` builds `Forecast at` with `at = NotOrigin (fromByronSlotNo
  (cvsLastSlot st))`, and `cvsLastSlot` of a genesis Byron state is slot 0 — so `at` is
  `NotOrigin 0` (SEL-39). `ledgerTipSlot` of the same state is `Origin`, because no block has
  been applied. Consumers that compare the two must not assume they agree: the ticking lemma's
  own guard is `NotOrigin for >= ledgerTipSlot st`, which is satisfied by every `for` at
  genesis, while the forecast's own `for == at` fast path needs `for == 0`.
- **Naive-implementation trap**: writing `forecastAt = ledgerTipSlot state` for Byron "because
  that is what Shelley does" (Shelley's `at` *is* `ledgerTipSlot`, SEL-39). For Byron that
  changes `maxFor` from `0 + 1 + 2k` to `0 + 2k` and moves the `for == at` special case from
  slot 0 to nothing at all — an off-by-one at the very first slot of the chain.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Ledger.hs:300-323`
  (`at = NotOrigin lastSlot`, `lastSlot = fromByronSlotNo $ CC.cvsLastSlot st`) against the
  lemma that relates the two, `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Ledger/SupportsProtocol.hs:85-96`
  ```haskell
  _lemma_ledgerViewForecastAt_applyChainTick cfg st forecast for
    | NotOrigin for >= ledgerTipSlot st
    , let lhs = forecastFor forecast for
          rhs = protocolLedgerView cfg . applyChainTick OmitLedgerEvents cfg for … $ st
  ```
- **Consequence if wrong**: the first Byron slot cannot be forecast (stall at genesis), or the
  forecast range is one slot short for the whole Byron era.
- **Test vector**: a genesis Byron ledger state. Assert `ledgerTipSlot st == Origin` **and**
  `forecastAt (ledgerViewForecastAt cfg st) == NotOrigin 0` — the two differ. Then
  `forecastFor 0` succeeds via the `for == lastSlot` branch, `forecastFor 4320` succeeds, and
  `forecastFor 4321` is outside (`k = 2160`).
- **Existing golden data**: NONE.

### SEL-67: The "strict upper bound" comment in `Qry.hs` is stale — implement the code, not the comment
- **Severity**: COSMETIC (a source-comment hazard: implementing the comment reproduces a CONSENSUS-CRITICAL bug — see SEL-27)
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the behaviour to reproduce is the code's inclusive bound (SEL-27); the stale comment describes a strict bound the reference does not implement and the ledger throws on.
- **Applies to**: anyone porting `evalExprInEra`
- **Behaviour**: the comment introducing the relative→relative conversions justifies their
  absence of guards by asserting that "All the `RelToAbs___` conversions implement a **strict**
  upper bound check". They do not. `ERelToAbsTime` uses `<=`, and `ERelToAbsSlot` /
  `ERelToAbsEpoch` / `ERelToAbsPerasRoundNo` use the inclusive-at-zero-offset form
  (`x < end || (x == end && offset == 0)`) — which is the whole point of SEL-27, and is what
  the *other* comment, twenty lines above, says: "As justified by the proof above, the guards
  treat the upper bound as inclusive". The conclusion the stale comment draws (that the
  relative conversions need no guards of their own) is still correct; only its stated reason is
  wrong.
- **Naive-implementation trap**: a port that reads the comment first and "implements the spec"
  writes a strict `<` upper bound into the three `RelToAbs` conversions, reintroducing exactly
  the spurious `PastHorizonException` SEL-27 exists to prevent — and the ledger *throws* on
  those.
- **Evidence**: the stale comment,
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Qry.hs:357-364`
  ```haskell
  -- Convert between relative values
  --
  -- It may seems paradoxical, but no guards are strictly necessary here:
  -- All the RelToAbs___ conversions implement a strict upper bound check, and
  -- relative values are only used internally in this module. …
  ```
  against the code at `…/Qry.hs:325-343` (`absSlot < boundSlot end || absSlot == boundSlot end
  && getTimeInSlot t == 0`), the accurate comment at `…/Qry.hs:320-323` ("As justified by the
  proof above, the guards treat the upper bound as inclusive") and the proof at
  `…/Qry.hs:147-161`.
- **Consequence if wrong**: `PastHorizonException` on ordinary ledger queries at era
  boundaries — see SEL-27's consequence.
- **Test vector**: SEL-27's and SEL-29's vectors already discriminate; this finding exists so a
  reader who hits the comment does not "fix" the code to match it. Assert
  `epochToSlot' 5 == SlotNo 500` where `boundEpoch eraEnd == 5` — a strict implementation
  raises `PastHorizon` here.
- **Existing golden data**: NONE.

---

## Summary of the highest-risk items

1. **SEL-44** — two different era-index numberings on the wire/disk (blocks use
   0=ByronEBB,1=ByronBlock,2=Shelley…8=Dijkstra; headers/txs/AnnTip use
   0=Byron,1=Shelley…7=Dijkstra). Verified byte-for-byte against golden files.
2. **SEL-09** — TPraos tiebreaks on the *leader* VRF (`bheaderL`), Praos on the *unified*
   VRF (`hbVrfRes`). Same conceptual rule, different bytes.
3. **SEL-04 / SEL-06 / SEL-05** — the ocert tiebreaker needs *slot and issuer* equal (not
   just issuer); the VRF tiebreaker is `RestrictedVRFTiebreaker 5` from Conway with an
   inclusive, symmetric slot-distance bound; lower VRF wins, compared as **unsigned** bytes.
4. **SEL-27 / SEL-29** — the era-bound guards are inclusive for slot/epoch/time translation
   but strict for era-parameter lookups; a uniform `[start, end)` test produces spurious
   `PastHorizonException`s inside ledger rules that *throw*.
5. **SEL-08** — there is no self-issued tiebreaker any more; implementing the pre-2022
   four-level order makes the node's selection subjective and unreproducible by peers.
