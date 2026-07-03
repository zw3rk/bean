---
type: Research
title: "Praos chain selection — the exact, source-grounded order"
---

# Praos chain selection — the exact, source-grounded order

> Phase 5 / Stage A1 of [chain-selection-multi-peer.md](../../plan/chain-selection-multi-peer.md).
> Source: `IntersectMBO/ouroboros-consensus`, branch **`main`** (default; `master`
> 404s), fetched 2026-06-14 via `raw.githubusercontent.com` — NOT the stale local
> checkout (see [[ground-in-upstream-github]]). Two independent passes; the
> safety-critical claims are reconciled and signed off in [REVIEW.md](REVIEW.md).
> Line numbers are `main`-tip blobs as of that date — treat as ±a few and re-confirm
> against a pinned commit when it matters.

This is **the rule bean's `ChainOrder` comparator must implement exactly.** Getting
clause 2 wrong silently follows minority forks → orphaned blocks (the #1 risk in the
plan), so every clause below is quoted verbatim from source.

## Naming caveat (upstream renamed the record)

What older revs / the local checkout call `PraosChainSelectView` / `csvTieBreakVRF`
/ `preferCandidate :: … -> Bool` is **gone** on `main`. The current model splits into
two layers:

- an **outer `SelectView p`** = `(svBlockNo, svTiebreakerView)` — block-number first,
  then a tiebreaker;
- an **inner `PraosTiebreakerView c`** (the Praos-specific tiebreaker), whose VRF
  field is now **`ptvTieBreakVRF`**.

`preferCandidate` no longer returns `Bool`; it returns `ShouldSwitch reason`. The
*semantics* are unchanged; only the shape moved. bean names its records to match the
**meaning** (`SelectView`, `PraosTiebreaker`), not the Haskell field spelling.

## 1. The records (verbatim)

Outer view — `ouroboros-consensus/.../Ouroboros/Consensus/Protocol/Abstract.hs` (≈ 321–324):

```haskell
data SelectView p = SelectView
  { svBlockNo :: !BlockNo
  , svTiebreakerView :: !(TiebreakerView p)
  }
  deriving stock Generic
```

with `type TiebreakerView (Praos c) = PraosTiebreakerView c`.

Praos tiebreaker — `.../Protocol/Praos/Common.hs` (≈ 83–88):

```haskell
data PraosTiebreakerView c = PraosTiebreakerView
  { ptvSlotNo :: SlotNo
  , ptvIssuer :: SL.VKey BlockIssuer
  , ptvIssueNo :: Word64
  , ptvTieBreakVRF :: VRF.OutputVRF (VRF c)
  }
  deriving (Show, Eq, Generic, NoThunks)
```

| Field | Type | bean source (Conway header_body) |
|---|---|---|
| `svBlockNo` | `BlockNo` (`Word64`) | field 0, `block_number` |
| `ptvSlotNo` | `SlotNo` (`Word64`) | field 1, `slot` |
| `ptvIssuer` | `VKey BlockIssuer` | field 3, issuer cold vkey (identity ⇔ same key; bean keys on the Blake2b-224 `issuerPoolId`) |
| `ptvIssueNo` | `Word64` | field 8, `operational_cert`, nested element `[1]` = `ocertN` counter |
| `ptvTieBreakVRF` | `OutputVRF (VRF c)` | field 5, `vrf_result` → **the raw 64-byte certified VRF output** (see §4) |

**Block length is NOT in the tiebreaker** — it is the outer `svBlockNo`, compared first.

## 2. The `ChainOrder` instances (verbatim)

### 2a. Outer `SelectView` — block-number first

`Abstract.hs` (≈ 333–358):

```haskell
instance Ord (TiebreakerView p) => Ord (SelectView p) where
  compare =
    mconcat
      [ compare `on` svBlockNo
      , compare `on` svTiebreakerView
      ]

instance ChainOrder (TiebreakerView p) => ChainOrder (SelectView p) where
  type ChainOrderConfig (SelectView p) = ChainOrderConfig (TiebreakerView p)
  type ReasonForSwitch (SelectView p) = SelectViewReasonForSwitch p

  preferCandidate cfg ours cand = case compare (svBlockNo ours) (svBlockNo cand) of
    LT -> ShouldSwitch (Longer …)                       -- candidate strictly longer ⇒ SWITCH
    EQ -> case preferCandidate cfg (svTiebreakerView ours) (svTiebreakerView cand) of
      ShouldSwitch r    -> ShouldSwitch (SelectViewTiebreak r)
      ShouldNotSwitch e -> ShouldNotSwitch e            -- fall through to the tiebreaker
    GT -> ShouldNotSwitch GT                            -- ours strictly longer ⇒ KEEP
```

`mconcat` over `Ordering` is left-biased: **`svBlockNo` decides first; the tiebreaker
is consulted only at equal block number.**

### 2b. Inner Praos tiebreaker — the actual decision

`Common.hs` — the instance (≈ 267–271) and `comparePraos` (≈ 125–166):

```haskell
comparePraos tiebreakerFlavor ours cand =
  case ( issueNoArmed ours cand
       , (compare `on` ptvIssueNo) ours cand
       , vrfArmed ours cand
       , (compare `on` Down . ptvTieBreakVRF) ours cand
       ) of
    -- IssueNo armed: compare OCert issue numbers
    (True, LT, _, _)      -> ShouldSwitch (HigherOCert …)      -- cand higher opcert ⇒ SWITCH
    (True, GT, _, _)      -> ShouldNotSwitch GT                -- ours higher opcert ⇒ KEEP
    -- IssueNo armed, equal issue numbers, VRF armed: VRF tiebreaker
    (True, EQ, True, GT)  -> ShouldNotSwitch GT                -- ours has better (smaller) VRF
    (True, EQ, True, EQ)  -> ShouldNotSwitch EQ
    (True, EQ, True, LT)  -> ShouldSwitch (VRFTiebreak …)      -- cand has smaller VRF ⇒ SWITCH
    -- IssueNo armed and equal, VRF not armed: no tiebreaker
    (True, EQ, False, _)  -> ShouldNotSwitch EQ
    -- IssueNo not armed, VRF armed: VRF tiebreaker
    (False, _, True, GT)  -> ShouldNotSwitch GT                -- ours has better (smaller) VRF
    (False, _, True, EQ)  -> ShouldNotSwitch EQ
    (False, _, True, LT)  -> ShouldSwitch (VRFTiebreak …)      -- cand has smaller VRF ⇒ SWITCH
    -- IssueNo not armed, VRF not armed: no tiebreaker
    (False, _, False, _)  -> ShouldNotSwitch EQ
 where
  -- Only compare the issue numbers when the issuers and slots are identical.
  -- Note that this case implies the VRFs also coincide.
  issueNoArmed v1 v2 =
    ptvSlotNo v1 == ptvSlotNo v2
      && ptvIssuer v1 == ptvIssuer v2

  vrfArmed v1 v2 = case tiebreakerFlavor of
    UnrestrictedVRFTiebreaker      -> True
    RestrictedVRFTiebreaker maxDist -> slotDist (ptvSlotNo v1) (ptvSlotNo v2) <= maxDist

  slotDist s t                       -- unsigned-safe |s - t|
    | s >= t    = s - t
    | otherwise = t - s
```

`ShouldSwitch _` ⇒ prefer the candidate; `ShouldNotSwitch o` ⇒ keep ours.

## 3. Clause-by-clause English (matches the code exactly)

`preferCandidate cfg ours cand` — `ours` = our current selection's tip, `cand` = the
candidate tip:

1. **Block number first.** `svBlockNo ours < cand` ⇒ **switch** (candidate strictly
   longer); `>` ⇒ **keep**; equal ⇒ fall to the tiebreaker. Praos is **longest-chain,
   not density.**
2. **Praos tiebreaker** (`comparePraos`), a 4-tuple decision:
   - **opcert (`issueNo`) — armed only when `ptvSlotNo` equal AND `ptvIssuer` equal.**
     Then prefer the **higher `ptvIssueNo`** (`LT` ⇒ cand higher ⇒ switch; `GT` ⇒
     keep). Equal opcert (or not armed) → fall to VRF. *(This is the self-issue /
     opcert-rotation case: same producer, same slot, different opcert number.)*
   - **VRF tiebreak — gated by `vrfArmed`** (the restricted window, §5). Compare
     `Down . ptvTieBreakVRF`, i.e. **the numerically SMALLER raw VRF output is
     preferred.** `GT` (ours smaller) ⇒ keep; `EQ` ⇒ keep; `LT` (cand smaller) ⇒
     switch.
   - **VRF not armed** (window exceeded): `ShouldNotSwitch EQ` ⇒ **equally preferable,
     keep ours** (first-seen wins).

There is **no third "incomparable" verdict** in the type — beyond the window the two
become `ShouldNotSwitch EQ` (keep current). The consequence is that the order is
**non-transitive** under `RestrictedVRFTiebreaker`; `Common.hs` (≈ 186–227) gives this
worked example (`maxDist = 5`):

```
        | a | b | c |
  Slot  | 0 | 3 | 6 |
  VRF   | 3 | 2 | 1 |
```

`prefer a b` and `prefer b c` hold, but **not** `prefer a c` (slots 0 vs 6 differ by
6 > 5 ⇒ VRF not consulted), even though `a < c` by the unrestricted `Ord`. Hence
`PraosTiebreakerView` is deliberately **not** a `SimpleChainOrder`; its `Ord` instance
uses the *Unrestricted* flavor only as a total order for sorting/tests, flagged "not a
complete picture of the Praos chain order."

## 4. How `ptvTieBreakVRF` is derived from the header

Construction (`ouroboros-consensus-cardano/.../Shelley/Ledger/Protocol.hs`,
`tiebreakerView` of `BlockSupportsProtocol`):

```haskell
PraosTiebreakerView
  { ptvSlotNo      = blockSlot hdr
  , ptvIssuer      = hdrIssuer
  , ptvIssueNo     = pHeaderIssueNo shdr
  , ptvTieBreakVRF = pTieBreakVRFValue shdr }
```

Accessors (`.../Shelley/Protocol/Praos.hs`):

```haskell
pHeaderIssuer  = hbVk . headerBody
pHeaderIssueNo = SL.ocertN . hbOCert . headerBody
pTieBreakVRFValue = certifiedOutput . hbVrfRes . headerBody
  -- This is the "unified" VRF value, prior to range extension which yields e.g.
  -- the leader VRF value used for slot election.
```

So precisely: **`ptvTieBreakVRF = certifiedOutput (hbVrfRes headerBody)`** — the raw
certified **VRF output** of the single Praos VRF (Conway uses one VRF), **before**
range extension.

> **bean mapping — load-bearing:** the tiebreak value is the **raw 64-byte VRF output**
> straight off header_body field 5 — the same bytes bean already extracts. Compare them
> as an **unsigned big-endian magnitude, LOWER preferred.** Do **NOT** hash them, do
> **NOT** use the 80-byte proof, and do **NOT** use the leader value
> `Blake2b256("L"‖output)` or the nonce double-hash — those are for *leadership/nonce*
> derivation, a different value. (bean's `LeaderElection.leaderValue` is the leader
> value; chain selection must use the raw output instead.)

Header body fields (`.../Praos/Header.hs`): `hbBlockNo, hbSlotNo, hbPrev, hbVk,
hbVrfVk, hbVrfRes, hbBodySize, hbBodyHash, hbOCert, hbProtVer` → indices 0..9, matching
bean's `BlockHeader.readConwayFields`.

## 5. `VRFTiebreakerFlavor` + maxDist — Conway = `RestrictedVRFTiebreaker 5`

Definition (`Common.hs` ≈ 97–122):

```haskell
data VRFTiebreakerFlavor
  = UnrestrictedVRFTiebreaker          -- all eras before Conway
  | RestrictedVRFTiebreaker SlotNo     -- compare VRF only when slots differ by ≤ N
```

The concrete value, set per-era in `mkShelleyBlockConfig`
(`ouroboros-consensus-cardano/.../Shelley/Ledger/Config.hs`):

```haskell
shelleyVRFTiebreakerFlavor
  | isBeforeConway (Proxy @era) = UnrestrictedVRFTiebreaker
  | otherwise =
      -- 5 slots is the "usual" value we consider when talking about the maximum
      -- propagation delay.
      RestrictedVRFTiebreaker 5
```

**For Conway-and-later — all bean cares about — `maxDist = 5` slots.** Pre-Conway used
`UnrestrictedVRFTiebreaker`; irrelevant to bean (we never implement pre-Conway). bean
hard-defaults to `RestrictedVRFTiebreaker 5`.

## 6. Strictness + folding across N candidates

- **Strict, ours-vs-candidate.** `preferCandidate` returns `ShouldSwitch` only when the
  candidate is *strictly* preferable; ties (`ShouldNotSwitch EQ`) keep the current chain
  (non-reflexive; first-seen / anti-Frankfurt). bean's comparator returns `boolean
  preferCandidate(ours, cand)` = "switch to cand?", false on a tie.
- **ChainDB fold.** `preferAnchoredCandidate` / `compareAnchoredFragments`
  (`.../Util/AnchoredFragment.hs`); with **Peras disabled** (the current Cardano
  reality, `isEmptyPerasWeightSnapshot weights`) it reduces to comparing the
  `selectView` of the two fragment tips — exactly the `SelectView` ChainOrder above.
  `ChainSel.hs` filters candidates to those strictly preferable to the current chain
  (`ShouldSwitch reason <- [preferAnchoredCandidate …]`) then picks the best.
  bean implements the **empty-Peras path** (block-number → Praos tiebreaker); the
  weighted Peras path is future work and not on the current consensus/wire.

## 7. k-bound / max-rollback

`k = unNonZero (maxRollbacks (configSecurityParam …))`. Two mechanisms:

1. **Structural:** candidate fragments are anchored at the ImmutableDB tip, exactly **k
   behind** the volatile tip, so selection physically cannot roll back > k.
2. **Explicit filters:** `switchToAFork` drops candidates whose rollback is too deep
   (`rollbackExceedsSuffix`); `trimToLoE` / `maximalCandidates … (Just k)` cap fragment
   length at k.

For bean: **never consider a fork requiring a rollback of more than `k` blocks from the
current tip; deeper forks are filtered out before comparison and the peer is
suspected.** `k = 2160` on mainnet/Preview/Preprod (from genesis `securityParam`; bean
already uses `SECURITY_PARAM_K = 2160`). `ChainDb` already refuses rollback into the
settled (immutable) chain, which encodes this bound.

## Files cited (upstream `main`)

- `ouroboros-consensus-protocol/.../Protocol/Praos/Common.hs` — records, `comparePraos`,
  `VRFTiebreakerFlavor`, non-transitivity note.
- `ouroboros-consensus/.../Protocol/Abstract.hs` — `SelectView`, `ChainOrder`,
  `ShouldSwitch`/`Comparing`, block-number-first `mconcat`.
- `ouroboros-consensus-cardano/.../Shelley/Ledger/Protocol.hs` — `tiebreakerView`
  construction.
- `ouroboros-consensus-cardano/.../Shelley/Protocol/Praos.hs` —
  `pHeaderIssuer`/`pHeaderIssueNo`/`pTieBreakVRFValue`.
- `ouroboros-consensus-cardano/.../Shelley/Ledger/Config.hs` — `RestrictedVRFTiebreaker 5`.
- `ouroboros-consensus-protocol/.../Protocol/Praos/Header.hs` — `HeaderBody` fields.
- `ouroboros-consensus/.../Util/AnchoredFragment.hs` — `preferAnchoredCandidate`,
  empty-Peras fast path.
- `ouroboros-consensus/.../Storage/ChainDB/Impl/ChainSel.hs` — k-bound, candidate
  folding.

## Single-peer fork choice (#170 — the real fix for #114)

The multi-peer follow (`MultiPeerFollower.selectAndMaybeSwitch`) applies this order over
per-peer candidate fragments. The **single-peer `--target` follow** (`NodeFollower.follow`,
used by the magic-164 producer) originally had **no reorg**: `ChainDb.addBlock` extends the
current tip only, so once a producer forges onto its own tip and loses the height race, the
upstream's network blocks fork **below** that tip (at the forge's parent) and no longer link
— they were silently skipped (`inOurChain=false`). Bean stranded on its private fork (100%
orphan on magic-164). The peer never sends a ChainSync `RollBackward` (its cursor just serves
forward from the fork point), so nothing rolled bean back.

`SinglePeerForkReorg` closes this: in `flushBatch` a followed block is **routed by linkage** —
extends-tip / already-held → adopt normally; forks-below-tip → **buffer** the competing branch
and, once it is **strictly longer** (clause 1, longest chain — the operative case, bean many
blocks behind), reorg onto it through the **same `ReorgCoordinator`** the multi-peer path uses
(`ChainDb.switchToFork` + sink rollback/re-apply → UTxO + CertState re-fold). Equal-length ties
defer to the full `ChainOrder` VRF tiebreak (era-agnostic projection admits Dijkstra headers,
which `SelectView.from`'s `requireConway` would reject). The producer's next `mayForge` reads
the reorged (network) tip. Gated to the single-peer path (null off `--target`); multi-peer is
untouched. Regression: `Regression_170_single_peer_forge_reorg`.

**Residuals (documented, bounded):** (1) the reorg path does **not** re-run the phase-1
`BlockValidator` / Praos `HeaderMonitor` on switched blocks — both are keyed to our chain's
live state, so running them against a below-tip fork would compare against the wrong state
(the multi-peer `ReorgCoordinator` likewise does not re-validate). (2) On a **reconnect** after
orphaning, the single-point `findIntersect(orphanTip)` still falls back to an origin re-walk
before the fork reorg re-anchors; a multi-point `findIntersect(recentCheckpoints)` would let
the peer re-anchor at the fork point directly (an optimization, not required for correctness).
