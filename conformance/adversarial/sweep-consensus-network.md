# Adversarial sweep — consensus and network

**Question asked here:** not "what would a reimplementer get wrong?" (that is the main
catalogue) but **"what would an attacker send?"** Everything below is reachable by a peer that
speaks the protocols correctly enough to be accepted, or that deliberately does not.

Companion to `conformance/catalogue/09..13`. Where a finding sharpens an existing catalogue
entry, the ID is named. Where it is new, `NONE`.

---

> ## ⚠ PROVENANCE WARNING — no constant in this file has been checked against what the node builds
>
> **Read this before using any number below.** Every constant in this file was read from
> `ouroboros-consensus` **4.0.0.0** (the local checkout at commit `0ce94ef21`) and from
> `ouroboros-network` **1.1.0.0** / `network-mux` **0.10.1.0** / `cardano-diffusion` **1.0.0.0**
> (the `/nix/store` tree named in the table below).
>
> **`cardano-node` does not build against any of those versions.**
> `cardano-node/cardano-node.cabal:179-181` requires `ouroboros-consensus ^>= 4.1`,
> `ouroboros-network ^>= 1.2` and `cardano-diffusion ^>= 1.1.1`, resolved from CHaP at the
> `index-state` pinned in `cabal.project:15-17` (`cardano-haskell-packages 2026-08-25T16:32:51Z`).
>
> **So no constant in this file has been checked against the code the node actually builds.**
> Not one. Every number below reads "as of 4.0.0.0 / 1.1.0.0"; the gap to 4.1 / 1.2 / 1.1.1 is
> unmeasured. Findings whose *shape* is version-independent (partial functions, unsigned
> overflow, missing bounds, the chain-order relation) are far more durable than findings that
> turn on a specific number. Before acting on any single constant, re-read it in the pinned tree.
>
> **The bound on the search that established this.** A glob over `/nix/store` **top-level names
> only** for `ouroboros-network-1.2*`, `ouroboros-consensus-4.*` and `cardano-diffusion-1.1*`
> returned **no matches** — the built artefacts for the pinned versions are not in this machine's
> store, so there was nothing to diff against. That search did not descend into store paths, did
> not consult CHaP, and does not rule out the pinned sources being obtainable elsewhere. It
> establishes only that they were *not available here*, which is why the check was not performed.

## Source provenance — read this before trusting any constant

Three trees were read. **Two of them are behind what `cardano-node` master actually pins.**

| Tree | What was read | Version | What cardano-node pins |
|---|---|---|---|
| network | `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76` | `ouroboros-network` **1.1.0.0** + 24 unreleased `changelog.d` fragments dated to 2026-06-26; `network-mux` 0.10.1.0; `cardano-diffusion` 1.0.0.0 | `ouroboros-network:{...} ^>= 1.2` (`cardano-node/cardano-node.cabal:180`), from CHaP at `index-state: cardano-haskell-packages 2026-08-25T16:32:51Z` |
| consensus | `/Users/angerman/Projects/iohk/ouroboros-consensus` @ `0ce94ef215312633d44d049ea1a7e30eb4b3deb6` (2026-09-01) | `ouroboros-consensus` **4.0.0.0** | `ouroboros-consensus:{...} ^>= 4.1` (`cardano-node/cardano-node.cabal:179`) |
| node | `/Users/angerman/Projects/iohk/cardano-node` @ `a38eac60b` | — | — |

**Consequence:** every numeric constant below is "as of ouroboros-network 1.1.0.0 + dev
fragments" or "as of ouroboros-consensus 4.0.0.0". None of them has been confirmed against the
1.2 / 4.1 series. The findings whose *shape* is version-independent (partial functions,
unsigned-arithmetic overflow, missing bounds, the chain-order relation) are much more durable
than the findings that turn on a specific number. Each finding says which it is.

Additionally: the store tree contains `ObjectDiffusion` / Peras mini-protocols and a
`cardano-diffusion` package split. **Corrected by review 2026-09-07: the package split *does*
exist in the shipped line.** `cardano-node/cardano-node.cabal:181` pins
`cardano-diffusion:{api, cardano-diffusion, tracing, orphan-instances} ^>=1.1.1` explicitly,
so the split is real and current; it is only the **version** read here (1.0.0.0) that is
behind. The `ObjectDiffusion` / Peras mini-protocols were read but not swept — that omission
is now recorded as ADV-N-35, and it narrows ADV-N-01/02/03 to one of two chain-order
relations.

---

## The single most important configuration fact

`cardano-node`'s shipped mainnet configuration sets `"ConsensusMode": "PraosMode"`
(`cardano-node/configuration/cardano/mainnet-config.json:8`,
`cardano-node/configuration/cardano/mainnet-config.yaml:69`). That routes through
`POM.hs:907-912` to `mkGenesisConfig Nothing`, which is:

```haskell
mkGenesisConfig Nothing =
  -- disable Genesis
  GenesisConfig
    { gcBlockFetchConfig = GenesisBlockFetchConfiguration { gbfcGracePeriod = 0 }
    , gcChainSyncLoPBucketConfig = ChainSyncLoPBucketDisabled
    , gcCSJConfig = CSJDisabled
    , gcLoEAndGDDConfig = LoEAndGDDDisabled
    , gcHistoricityCutoff = Nothing
    }
```
`ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/Genesis.hs:108-120`

So on a default mainnet node **the Limit on Patience, ChainSync Jumping, the Limit on
Eagerness / Genesis Density Disconnect, the historicity cutoff, and the BlockFetch starvation
grace period are all off.** A reimplementer who reads the Genesis papers and implements the LoP
bucket as *the* defence against a slow ChainSync server will have built a defence the reference
node does not run, and will not have built the ones it does (the network-layer per-state
timeouts). This colours ADV-N-10, ADV-N-11, ADV-N-12 and ADV-N-18 below.

---
---

## Review status

Every finding below has been through the adversarial review of 2026-09-07 and carries a
`Verified` bullet recording that verdict. Across the original ADV-N-01 … ADV-N-30:
**16 CONFIRMED** (01, 02, 05, 06, 13, 14, 16, 18, 19, 20, 21, 26, 27, 28, 29, 30),
**10 CORRECTED** (03, 07, 08, 10, 11, 15, 17, 22, 23, 25), **3 OVERSTATED**
(04, 09, 12) and **1 REFUTED** (24 — part **(a)** only; part **(b)** is confirmed).
ADV-N-31 … ADV-N-40 are new, added from the review's gap analysis, and **not yet swept**.

Three sub-claims the review could not settle from source are marked **UNVERIFIABLE** in place:
ADV-N-12 (whether `roforkerReadTables` is materially slower than the timed part on a
`V2InMemory` versus an on-disk backend), ADV-N-18 (`defaultTimeWaitTimeout = 60`, cited with no
file or line) and ADV-N-17's practical construction, which the sweep itself already marked
**UNVERIFIED**.

Each finding also carries a **Reachability class** bullet. The sweep as written did not
distinguish what an arbitrary *inbound* connection can drive from what only a peer we *promoted
to hot* can drive; that omission is recorded as its own method gap, ADV-N-39, and the
classification is applied per finding below.


# Findings

## Divergence

### ADV-N-01: Chain selection is a fold over *arrival order* of a non-transitive relation; an attacker who controls delivery order picks which of two honest nodes lands on which chain
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — all three claims (non-transitive `RestrictedVRFTiebreaker 5`, fold over
  arrival, no hash tiebreak) verified and the vector arithmetic re-derived; scope narrowed to the
  `isEmptyPerasWeightSnapshot` branch
- **Deviation**: MUST-INHERIT — selection is the acceptance set at this altitude: fold
  `preferCandidate` over arrival events rather than taking a maximum over a set, and
  reproduce the non-transitive `RestrictedVRFTiebreaker 5` exactly.
- **Threat class**: DIVERGENCE
- **Reachability class**: unclassified — the review did not place this finding in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: ChainSync + BlockFetch. The attacker needs one elected slot triple (three
  valid blocks at the same block number, pairwise different issuers, slots spread so that the
  outer pair is more than 5 slots apart) and two victim nodes to which it delivers those blocks
  in different orders. No invalid data is sent; nothing is punished.
- **Behaviour**: `preferCandidate` for Conway uses `RestrictedVRFTiebreaker 5`
  (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Config.hs:86-93`),
  which arms the VRF comparison only when `slotDist v1 v2 <= maxDist`
  (`ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:158-168`
  — **corrected from `:158-164`**, which stops at `slotDist`'s type signature at `:164`; the
  unsigned-safe body is `:165-168`, `slotDist s t | s >= t = s - t | otherwise = t - s`,
  carrying the in-source comment "slot numbers are unsigned, so have to take care with
  subtraction")
  and is *documented* to be non-transitive.
  **Scope (review 2026-09-07):** this finding analyses only the
  `isEmptyPerasWeightSnapshot` branch of `Util/AnchoredFragment.hs:114-142`. The other
  branch (`:143-149`) intersects the two fragments and compares `weightedSelectView` of the
  *suffixes* — a different relation, not analysed here. See ADV-N-35.
  `ChainSel` only ever considers candidates that
  contain the newly arrived block, and only those preferable to the **current** selection:
- **Naive-implementation trap**: a Java implementation that keeps all known candidates and picks
  `max` under a comparator (or worse, `Collections.sort` with that comparator — which is not a
  valid total order and will throw `IllegalArgumentException: Comparison method violates its
  general contract!` from TimSort) will not reproduce the Haskell result and will diverge on
  exactly the inputs an attacker constructs. The reference behaviour is a *fold over arrival
  events*, not a maximum over a set.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:213-228`
  ```haskell
  -- === Non-transitivity of 'RestrictedVRFTiebreaker'
  -- When using @cfg = 'RestrictedVRFTiebreaker' maxDist@, the chain order is not
  -- transitive. As an example, suppose @maxDist = 5@ ...
  -- |      | a | b | c |
  -- | Slot | 0 | 3 | 6 |
  -- | VRF  | 3 | 2 | 1 |
  -- Then we have @'preferCandidate' cfg a b@ and @'preferCandidate' b c@, but
  -- __not__ @'preferCandidate' a c@ (despite @a < c@).
  ```
  and `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:772-777`
  ```haskell
  pure
    [ (chain, reason)
    | chain <- fragments
    , -- Only keep candidates preferable to the current chain.
    ShouldSwitch reason <- [preferAnchoredCandidate bcfg weights curChain $ Diff.getSuffix chain]
    ]
  ```
- **Consequence if wrong**: two implementations on the same block set select different chains
  and each treats the other's blocks as a fork. Sustained, this is a network split with no
  invalid data anywhere. This is the highest-value finding in this sweep.
  **Scoped conclusion (review 2026-09-07):** this holds for the
  `isEmptyPerasWeightSnapshot` branch of `Util/AnchoredFragment.hs:114-142` only. The
  `otherwise` branch (`:143-149`) compares `weightedSelectView` over the *intersected
  suffixes* — a different relation, not analysed — so the conclusion does not carry to a node
  running with a non-empty Peras weight snapshot. See ADV-N-35.
- **Test vector**: parent `P` at block number `n`, three children all at `n+1`, pairwise
  different pool issuers, equal opcert issue numbers: `a` (slot 100, tiebreak VRF 3), `b` (slot
  103, VRF 2), `c` (slot 106, VRF 1). Feed node A `a, b, c` — A must select `c`. Feed node B
  `a, c, b` — B must select `b` (at the `c` step, `slotDist(100,106) = 6 > 5`, the VRF is not
  armed, issuers differ so the issue-number tiebreaker is not armed either, so
  `ShouldNotSwitch EQ` and `c` is stored but not selected; the later `b` step only considers
  candidates through `b`). Both nodes hold `{P,a,b,c}`.
- **Existing catalogue entry**: sharpens SEL-07 and SEL-58 — those state that the order is
  non-transitive and that candidates are validated in `Ord` order. Neither states that the
  *node-level* selection is therefore a function of arrival order.
- **Already bounded by**: NONE. There is no hash tiebreak of last resort — `comparePraos`
  bottoms out at `ShouldNotSwitch EQ` (`Praos/Common.hs:141,144,147,150` — **corrected**;
  the original citation omitted `:144`, `(True, EQ, False, _) -> ShouldNotSwitch EQ`, which
  is a fourth `EQ` sink and the one that fires for same-issuer/same-slot siblings when the
  VRF is unarmed) and the incumbent wins.

### ADV-N-02: Restart is not a fixed point of chain selection — a node can silently switch chains on restart with no new blocks
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — `initialChainSelection` anchors an empty `curChain` so the filter passes
  vacuously, and the restart genuinely flips `b` to `c`; scope narrowed to the
  `isEmptyPerasWeightSnapshot` branch
- **Deviation**: MUST-INHERIT — startup runs a *different* comparison (`Ord`, unrestricted)
  from steady state, and the chain a node holds after a restart is chain data; neither
  re-running normal selection nor restoring a persisted tip reproduces it.
- **Threat class**: DIVERGENCE
- **Reachability class**: unclassified — the review did not place this finding in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: the same construction as ADV-N-01, plus any node restart (operator
  action, crash, OOM kill — several of which an attacker can also provoke, see ADV-N-06).
- **Behaviour**: `initialChainSelection` rebuilds *all* maximal candidates from the VolatileDB
  against an **empty** current chain anchored at the immutable tip, so every candidate passes
  the `preferAnchoredCandidate` filter vacuously and the winner is decided by the `Ord`
  instance. `Ord (PraosTiebreakerView c)` hard-codes `UnrestrictedVRFTiebreaker`, i.e. the
  *total, transitive* comparison, not the configured restricted one.
  **Scope (review 2026-09-07):** this finding analyses only the
  `isEmptyPerasWeightSnapshot` branch of `Util/AnchoredFragment.hs:114-142`. The other
  branch (`:143-149`) intersects the two fragments and compares `weightedSelectView` of the
  *suffixes* — a different relation, not analysed here. See ADV-N-35.
- **Naive-implementation trap**: a Java implementation that re-runs its normal selection routine
  at startup (the obvious thing to do) will pick a different chain from the Haskell node, which
  runs a *different* comparison at startup than at steady state. Conversely, an implementation
  that persists "the selected chain" and restores it verbatim will also differ.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:181-185`
  ```haskell
  instance Crypto c => Ord (PraosTiebreakerView c) where
    compare x y =
      case comparePraos UnrestrictedVRFTiebreaker x y of
        ShouldSwitch{} -> LT
        ShouldNotSwitch o -> o
  ```
- **Consequence if wrong**: node B in the ADV-N-01 vector, sitting on `b`, moves to `c` on the
  next restart with no new input. A reimplementation that does not reproduce this will disagree
  with the Haskell node after any restart in a contested window.
  **Scoped conclusion (review 2026-09-07):** this holds for the
  `isEmptyPerasWeightSnapshot` branch of `Util/AnchoredFragment.hs:114-142` only. The
  `otherwise` branch (`:143-149`) compares `weightedSelectView` over the *intersected
  suffixes* — a different relation, not analysed — so the conclusion does not carry to a node
  running with a non-empty Peras weight snapshot. See ADV-N-35.
- **Test vector**: run the ADV-N-01 `a, c, b` sequence; assert the selection is `b`; restart;
  assert the selection is now `c`.
- **Existing catalogue entry**: NONE (SEL-03 notes that `Ord` and `preferCandidate` differ; it
  does not identify the restart path as the place where that difference decides the chain).
- **Already bounded by**: NONE.

### ADV-N-03: Within one `chainSelection` call the *sort key* and the *admission filter* are different relations
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the test vector is replaced — order-independence of the answer, not the
  single-order assertion, is the discriminating half; scope narrowed to the
  `isEmptyPerasWeightSnapshot` branch
- **Deviation**: MUST-INHERIT — the admission filter (restricted) and the sort key
  (unrestricted) are two different relations and both decide which candidate is adopted; one
  comparator for both jobs selects a different chain.
- **Threat class**: DIVERGENCE
- **Reachability class**: unclassified — the review did not place this finding in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: any arrival that makes several candidates preferable at once — in
  particular the attacker delivering a fork's shared parent *after* its children.
- **Behaviour**: candidates are filtered by `preferCandidate curChain ·` (restricted,
  non-transitive) and then ordered by `compareChainDiffs`, which routes through
  `compareAnchoredFragments` → `compare` on `SelectView` → the `Ord` instance → *unrestricted*
  VRF. The first element of that sort that validates wins.
  **Scope (review 2026-09-07):** this finding analyses only the
  `isEmptyPerasWeightSnapshot` branch of `Util/AnchoredFragment.hs:114-142`. The other
  branch (`:143-149`) intersects the two fragments and compares `weightedSelectView` of the
  *suffixes* — a different relation, not analysed here. See ADV-N-35.
- **Naive-implementation trap**: an implementation that uses one comparator for both jobs (the
  natural design) will pick a different candidate in exactly the cases where the two disagree.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:1137-1155`
  ```haskell
    $ go (sortCandidates (NE.toList chainDiffs))
   where
    sortCandidates = sortBy ((flip $ compareChainDiffs bcfg weights curChain) `on` fst)
    -- 1. Take the first candidate from the list of sorted candidates
    -- 2. Validate it
    go ((candidate, reason) : candidates0) = do
  ```
- **Consequence if wrong**: divergence in the same class as ADV-N-01, on a narrower input.
  **Scoped conclusion (review 2026-09-07):** this holds for the
  `isEmptyPerasWeightSnapshot` branch of `Util/AnchoredFragment.hs:114-142` only. The
  `otherwise` branch (`:143-149`) compares `weightedSelectView` over the *intersected
  suffixes* — a different relation, not analysed — so the conclusion does not carry to a node
  running with a non-empty Peras weight snapshot. See ADV-N-35.
- **Test vector**: **replaced by review 2026-09-07** — the original single-order assertion can
  pass by accident. Our selection is on chain `S`. Deliver `a`, `b`, `c` (three siblings at
  `n+1`) while they are **not yet reachable** from the selection: `chainSelectionForBlock`
  takes the `| otherwise -> pure []` arm (`ChainSel.hs:765-766`) and stores them without
  constructing candidates. Then deliver the block that connects their subtree to the
  selection. That single `addBlock` enumerates `[P,a]`, `[P,b]`, `[P,c]` in one
  `Paths.maximalCandidates` call (`ChainSel.hs:745`) and all three pass the filter at
  `:772-777`. Required: `c` — **and `c` regardless of the order in which `a`, `b`, `c` were
  previously stored**, because `sortCandidates` (`:1143`) is a *total* order (unrestricted
  `Ord`), not a fold. The second half is what discriminates: a fold-over-`preferCandidate`
  implementation gets `b` for some storage orders and `c` for others, so a single-order
  assertion does not distinguish the two designs.
- **Existing catalogue entry**: sharpens SEL-03 / SEL-58.
- **Already bounded by**: NONE.

### ADV-N-04: Equivocated blocks are stored, never punished, and there is no equivocation detection at all
- **Severity**: VALIDITY
- **Verified**: OVERSTATED by review 2026-09-07 — consequence (b) and the 10 000-sibling test vector are **not reachable
  attack surface** and were deleted; the divergence/strictness trap is the whole finding
- **Deviation**: MUST-INHERIT — the sibling is a *valid* block the Haskell stores and can
  select, so the "obviously correct" anti-equivocation rule rejects blocks the network
  accepts; that is a self-inflicted eclipse, not a hardening.
- **Threat class**: DIVERGENCE — *re-graded by review 2026-09-07 from DIVERGENCE /
  EXHAUSTION; the exhaustion half is not reachable attack surface, see below*
- **Reachability class**: **ChainSync-then-BlockFetch** — reached only by a peer that first gets a header
  accepted on ChainSync and then answers the fetch it provokes
- **Reachable from**: ChainSync `MsgRollForward` / `MsgRollBackward` from one peer, repeated:
  offer sibling header `B_1`, roll back one, offer `B_2`, … The attacker must have been
  elected in the slot (it signs each header body with its own KES key).
  **Corrected (review 2026-09-07): one elected slot does *not* yield unboundedly many
  fetched siblings, and not every sibling reaches the VolatileDB.** Two independent filters
  cut it down.
  (a) A sibling that compares `EQ` is **never fetched at all**. BlockFetch filters candidates
  through consensus' plausibility predicate *before* any request —
  `ouroboros-network/lib/Ouroboros/Network/BlockFetch/Decision.hs:309-312` and `:410-417`,
  `guard (plausibleCandidateChain currentChain chain) ?! FetchDeclineChainNotPlausible` — and
  `plausibleCandidateChain` is `shouldSwitch $ preferAnchoredCandidate`
  (`ouroboros-consensus/.../MiniProtocol/BlockFetch/ClientInterface.hs:262-284`). For a second
  block at the same slot from the same issuer with the same opcert counter, `issueNoArmed` is
  `True`, the issue numbers are equal, `slotDist = 0` so the VRF *is* armed, and the VRF is
  identical (it is deterministic in issuer VRF key, slot and epoch nonce), giving
  `(True, EQ, True, EQ) -> ShouldNotSwitch EQ` (`Praos/Common.hs:141`). Not plausible, so
  `FetchDeclineChainNotPlausible`: never requested, never stored.
  (b) There are at most **two preference tiers** per `(slot, issuer)`. The only way to make a
  sibling *preferable* is a higher opcert issue number, and Praos permits exactly one
  increment over the last seen counter —
  `ouroboros-consensus-protocol/.../Protocol/Praos.hs:652-653`,
  `m <= n ?! CounterTooSmallOCERT m n` and `n <= m + 1 ?! CounterOverIncrementedOCERT m n`.
  Against a fixed ancestor `ChainDepState` (all siblings extend the same parent) `m` is fixed,
  so counters `m` and `m+1` are the only valid values; `m+2` is rejected at **header**
  validation in the ChainSync client and the peer is dropped.
  The corrected reachable bound is therefore: **two preference tiers per elected slot per
  selection state from one peer**, plus whatever distinct siblings are simultaneously in
  flight from *different* peers before the selection advances (the decision loop reruns every
  `bfcDecisionLoopIntervalPraos = 0.01` s and `filterNotAlreadyInFlightWithOtherPeers` does
  not dedup siblings). That is O(number of hot peers), not "unboundedly many".
- **Behaviour**: dedup is by block hash only; the second block at the same slot from the same
  issuer has a different body hash, so it is a different block, is stored, and chain selection
  runs on it. `InvalidBlockPunishment` fires only for *ledger-invalid* blocks. Grepping the
  consensus tree for `equivocat` hits only Peras certificates and votes, never headers or
  blocks. A zero-depth `MsgRollBackward` is explicitly never "historical", so it is free and
  unrate-limited (see **ADV-N-24(b)** — the original cross-reference to ADV-N-26 was wrong;
  ADV-N-26 is `CandidateTooSparse`, not the zero-depth rollback).
- **Naive-implementation trap**: an implementation that rejects a second block at the same
  (slot, issuer) — the "obviously correct" anti-equivocation rule — will refuse blocks the
  Haskell node accepts and stores, and will diverge on the fork that follows. This is a
  self-inflicted eclipse, not a hardening.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:427-452`
  ```haskell
      | isMember (blockHash b) -> do
          lift $ traceWith addBlockTracer $ IgnoreBlockAlreadyInVolatileDB (blockRealPoint b)
      ...
      | otherwise -> do
          ... VolatileDB.putBlock cdbVolatileDB b
          chainSelectionForBlock cdb (BlockCache.singleton b) hdr blockPunish
  ```
- **Consequence if wrong**: a strict implementation eclipses itself off the honest chain.
  Storing two *distinct* blocks at the same `(slot, issuer)` **is** reachable — counter `m`,
  then counter `m+1` — so an implementation that rejects the second refuses a block the
  Haskell node accepts and selects.
  **Deleted by review 2026-09-07.** The second consequence this finding used to claim —
  unbounded VolatileDB growth from unboundedly many stored siblings — **is not reachable
  attack surface and must not be counted as such.** Siblings that compare `EQ` are declined
  by the BlockFetch plausibility filter and never reach the VolatileDB at all, and the opcert
  counter rule caps the preferable ones at two per elected slot (see **Reachable from**). The
  sweep's own test vector was self-contradictory: it asserted both "all 10 000 are accepted,
  fetched and stored" and "all compare `EQ`". The divergence/strictness trap is the whole
  finding now.
- **Test vector**: **replaced by review 2026-09-07** — the 10 000-sibling vector is deleted
  with consequence (b); it was not reachable and was self-contradictory. From one peer, four
  steps, all siblings of `P` at the same slot from the same issuer:
  1. `MsgRollForward B1` (opcert counter `m`) — **must** be fetched and selected.
  2. `MsgRollBackward P`; `MsgRollForward B2` (same slot, same issuer, counter `m+1`,
     different body) — **must** be fetched and selected, because `preferCandidate` gives
     `ShouldSwitch (HigherOCert …)`.
  3. `MsgRollBackward P`; `MsgRollForward B3` (counter `m+1` again, different body again) —
     **must not** be fetched (`FetchDeclineChainNotPlausible`), and the connection stays up.
  4. `MsgRollForward B4` (counter `m+2`) — **must** be rejected at header validation with
     `CounterOverIncrementedOCERT`, and the peer dropped.
  That vector discriminates the anti-equivocation strictness bug **and** the plausibility
  filter **and** the counter rule.
- **Existing catalogue entry**: NONE for equivocation. Storage side sharpens STO-17/STO-19.
- **Already bounded by**: the BlockFetch plausibility filter and the Praos opcert counter rule
  (both under **Reachable from**) — these are the real bounds, and they are what makes the
  exhaustion half unreachable. Then VolatileDB GC by slot: the file-level predicate is `canGC`
  at `Storage/VolatileDB/Impl.hs:504-505` (**corrected**; the original citation `:496-503`
  stopped short of it), with `volMaxBlocksPerFile = 1000` at `:186`. Then the
  ChainSync/BlockFetch throughput. In Genesis mode the LoP bucket also applies, but it is off
  by default (see the configuration note above).

---

## Exhaustion

### ADV-N-05: `MsgFindIntersect` has no bound on the number of points, and each miss can force a full ImmutableDB chunk-index load
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07 — every citation exact, and the amplification is **understated** rather than
  overstated — ~3 670x, not ">2 000x"
- **Deviation**: MAY-HARDEN — a point-count cap changes no verdict, so bound it; but the
  honest client sends only ~18 fibonacci-spaced points while the reference serves up to
  ~1 638 (corrected 2026-09-07 from ~1 670: a point is 40 bytes, not ~39, so the message
  holds (65535 − 5) / 40), so set the cap far above honest use (≥ 64) and refuse the over-long *message*
  rather than answering over a prefix — a truncated search returns a false
  `MsgIntersectNotFound` and eclipses an honest peer.
- **Threat class**: EXHAUSTION
- **Reachability class**: **inbound-reachable** — drivable by any inbound connection (the responder starts on
  demand, so the remote peer chooses)
- **Reachable from**: any peer that has completed the node-to-node handshake and opened the
  ChainSync *responder*. It sends `MsgFindIntersect` with a maximal point list of
  plausible-but-nonexistent `(slot, hash)` pairs, slots chosen ≤ our tip and spread across
  distinct ImmutableDB chunks. Repeat back to back; `StIdle` has no per-message rate limit.
- **Behaviour**: the consensus ChainSync server passes the list straight to
  `ChainDB.followerForward`, with an in-source `TODO`. `forward` runs `findM
  checkIfPointOnChain`; for a point outside the last-`k` in-memory fragment it calls
  `ImmutableDB.streamAfterPoint`, which reaches `getSlotInfo` → `Index.readOffset` →
  `getChunkInfo`. A cache miss runs `loadPastChunkInfo`, which reads **the entire primary index
  and the entire secondary index** for that chunk. The LRU holds `pastChunksToCache = 250`
  chunks (`Storage/ImmutableDB/Impl.hs:191`) out of **~9 100** on mainnet (**corrected from
  ~7 400**: a chunk is `kEpochSlots = 10k = 21 600` slots and Byron's `ChunkInfo` is used
  chain-wide — `HardFork/Combinator/Node/InitStorage.hs:22-26`, `Byron/Node.hs:277-284` — at
  a current slot of ~1.97e8), so an attacker that rotates chunks misses essentially always.
- **Naive-implementation trap**: a Java implementation with a smaller or absent index cache, or
  one that memory-maps and parses per lookup, has the same amplification or worse. An
  implementation that *adds* a point-count cap risks refusing an honest client — but note the
  honest client sends ~18 fibonacci-spaced points
  (`MiniProtocol/ChainSync/Client.hs:1056-1061`, `mkOffsets` at `:2039`), so a cap of, say, 64
  is safe. That cap does not exist upstream.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Server.hs:157-165`
  ```haskell
    handleFindIntersect ::
      [Point blk] ->
      m (ServerStIntersect b (Point blk) (Tip blk) m ())
    handleFindIntersect points = do
      -- TODO guard number of points
      changed <- ChainDB.followerForward flr points
  ```
  and `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ImmutableDB/Impl/Index/Cache.hs:605-612`
  ```haskell
  loadPastChunkInfo hasFS chunkInfo chunk = do
    (primaryIndex, firstIsEBB) <- readPrimaryIndex (Proxy @blk) hasFS chunkInfo chunk
    entries <- readSecondaryIndex hasFS chunk firstIsEBB
  ```
- **Consequence if wrong**: **all sizing corrected upward by review 2026-09-07 — the sweep was
  conservative, not wrong.** The `StIdle` byte limit is `smallByteLimit = 0xffff`
  (`Protocol/ChainSync/Codec.hs:38-44`, `Protocol/Limits.hs:131-132`); a point is **40 bytes**
  (`encodePoint = encodeListLen 2` = 1, slot = 5 at slot ~2e8, 32-byte hash = 2+32 —
  `ouroboros-network/api/lib/Ouroboros/Network/Block.hs:410-415`; corrected from ~39), so
  **~1 638** points fit in one message ((65 535 − 5 message-frame bytes) / 40; corrected from
  ~1 670). On mainnet a primary index for a 21 600-slot chunk is **~84 KiB** (1 + 21 602 × 4;
  corrected from ~86 KB) and the secondary index **~59 KB** (~1 080 blocks × `entrySize` =
  8+2+2+4+32+8 = **56 B**, `Index/Secondary.hs:138-145`; corrected from ~50 KB), i.e.
  **~147 KB per chunk miss**, so one 64 KB request costs on the order of **~241 MB** of disk
  read and parse (corrected from 200 MB). That is a **~3 670×** read amplification (corrected
  from ">2 000×"), per message, per connection, with up to 512 inbound connections.
  **State both halves of the 512 figure.** It is true as a headline, but the *per-connection
  rate* self-limits: the responder cannot read the next message while doing the I/O for the
  current one. The node-wide effect is not 512 × 241 MB in flight — it is a single shared
  250-entry LRU thrashed on behalf of every peer. This is still the strongest pure-exhaustion
  finding in the sweep and it costs the attacker nothing.
- **Test vector**: `MsgFindIntersect` with **1 638** points (corrected from 1 670), slot
  `s_i = i * 21600 + 7` for `i = 0..1637`, hashes random. Required: `MsgIntersectNotFound`. Measure the I/O. Then repeat
  with `i` offset by 1 to defeat the cache.
- **Existing catalogue entry**: NONE. (NET-20 covers the *encoding* of the point list.)
- **Already bounded by**: only the 65 535-byte per-message limit and the ChainSync idle timeout
  (`defaultChainSyncIdleTimeout = ChainSyncIdleTimeout 3373` in
  `cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs`, overridable via
  `ChainSyncIdleTimeout` in the node config, `cardano-node/src/Cardano/Node/Run.hs:513`), which
  does not limit the *rate* of requests.

### ADV-N-06: An `FsError` raised in any peer-driven thread is classified `ShutdownNode` — file-descriptor exhaustion is therefore a node-kill primitive
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07 — `FsError` to `shutdownNode` verified and the reachability correctly left
  UNVERIFIED; a second node-fatal `FsError` route was missed and is now ADV-N-36
- **Deviation**: MAY-HARDEN — error classification touches no verdict, so map a peer-thread
  `FsError` / `IOException` onto close-the-connection instead of the reference's node-fatal
  path; diverge here deliberately and trace it.
- **Threat class**: EXHAUSTION / CRASH
- **Reachability class**: unclassified — the review did not place this finding in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: opening inbound connections up to `acceptedConnectionsHardLimit = 512`
  and driving each into a state that holds ImmutableDB file handles (a ChainSync follower in
  `FollowerInImmutableDB`, a BlockFetch iterator mid-batch), so that the process hits its
  `RLIMIT_NOFILE`. Any subsequent `hOpen` in a peer thread raises `FsError`.
- **Behaviour**: the consensus rethrow policy treats **every** `FsError` as node-fatal, on the
  documented theory that storage failures require a restart with recovery. The connection
  handler then `throwTo`s the main thread.
- **Naive-implementation trap**: a Java implementation that maps `IOException` from a socket or
  a chunk file onto the same fatal path inherits the bug; one that maps it onto a
  close-the-connection path diverges from the Haskell node's *operational* behaviour but is
  strictly safer. Worth diverging here deliberately, and saying so.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/RethrowPolicy.hs:78`
  ```haskell
      <> mkRethrowPolicy (\_ctx (_ :: FsError) -> shutdownNode)
  ```
  with `ShutdownNode -> throwTo mainThreadId` at
  `.../ouroboros-network/framework/lib/Ouroboros/Network/ConnectionHandler.hs:300-306`. The
  accept loop has the same shape: `.../framework/lib/Ouroboros/Network/Server.hs:229-231`
  treats every accept error other than `ECONNABORTED` as fatal to the whole process, and
  `EMFILE` is in that bucket.
  **Added by review 2026-09-07:** there is a **second** route from an `FsError` to
  `shutdownNode` that this finding missed. The ledger DB wraps it as `ChainDbFailure`'s
  `LgrDbFailure FsError` (`Storage/ChainDB/API.hs:954-956`), and `RethrowPolicy.hs:65`
  (`mkRethrowPolicy (\_ctx (_ :: ChainDbFailure blk) -> shutdownNode)`) maps every
  `ChainDbFailure` to `shutdownNode`. So `:65` via `LgrDbFailure` and `:78` directly are two
  paths, not one. Recorded separately as ADV-N-36.
- **Consequence if wrong**: node termination, i.e. a remotely triggerable liveness failure for
  a block producer. The severity is contingent on the operator's `RLIMIT_NOFILE` relative to
  512 connections × (1 socket + iterator handles) + the LedgerDB's own handles, which is why
  this is VALIDITY and not CONSENSUS-CRITICAL.
- **Test vector**: set `RLIMIT_NOFILE` to 1024, open 512 inbound connections, drive each
  ChainSync follower to a point older than `k` so it holds an ImmutableDB iterator, then open
  one more. Required behaviour for a hardened implementation: the *connection* fails, the node
  survives.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: `acceptedConnectionsHardLimit = 512` / soft 384 / delay 5 s
  (`ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs:76-81`) — a bound on
  connections, not on descriptors. **UNVERIFIED** whether the descriptor budget is actually
  reachable at 512 connections on a stock deployment; measuring open fds at 512 established
  peers with followers past `k` would settle it.

### ADV-N-07: The BlockFetch client never enforces the expected block size, and the byte accounting uses a header field the peer chooses
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — there are **two** size checks and neither is at `MsgBlock` receipt; the
  "consensus envelope check at ledger validation" phrasing conflated them
- **Deviation**: MAY-HARDEN — refusing at `MsgBlock` receipt reaches the same outcome as the
  later exact-size envelope check, so bound the read by the header's declared size; do not
  invent a bound tighter than the one that check already enforces.
- **Threat class**: EXHAUSTION
- **Reachability class**: **ChainSync-then-BlockFetch** — reached only by a peer that first gets a header
  accepted on ChainSync and then answers the fetch it provokes
- **Reachable from**: BlockFetch `MsgBlock`. The peer announces a header whose
  `hbBodySize` is small, and delivers a body up to the codec limit.
- **Behaviour**: acknowledged in-source as an open resource-consumption issue. The only bound
  on the delivered bytes is the `BFStreaming` byte limit of `largeByteLimit = 2 500 000` **per
  `MsgBlock`** (`Protocol/BlockFetch/Codec.hs:35-45`, `Protocol/Limits.hs:128-129`), while the
  in-flight budget (`inFlightBytesHighWatermark`, ≥ 393 216 bytes, derived per-peer from DeltaQ
  at `BlockFetch/DeltaQ.hs:116-138`) is debited by `estimateBlockSize`, i.e. by the header's
  declared `pHeaderBlockSize`. Under-declaring lets a peer be granted far more blocks per
  request than the watermark intends, and then send oversized bodies for each. The body *is*
  checked against the header hash (`blockMatchesHeader`,
  `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Block.hs:220-226`),
  but the *size* is not. **Corrected (review 2026-09-07): there are two distinct size checks
  and neither is at `MsgBlock` receipt.**
  (a) The header-declared body size is checked `<=` against `ccMaxBBSize` at **header**
  validation — i.e. in the ChainSync client, *before any fetch* —
  `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/EnvelopeChecks.hs:89-91`,
  `unless (ehvBodySize <= ccMaxBBSize ccd) $ throwError $ BlockSizeTooLarge ehvBodySize (ccMaxBBSize ccd)`.
  So the peer cannot **over**-declare; it can only **under**-declare, which is the attack.
  (b) The exact equality between the delivered body and the declared size is the **ledger's**
  BBODY rule,
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Bbody.hs:261-273` —
  `actualSize == sizeInBlockHeader ?! injectFailure (WrongBlockBodySizeBBODY …)`, with
  `actualSize = blockBodySize protVer $ blockBody block` at `:272` and
  `sizeInBlockHeader = fromIntegral @Word32 @Int $ block ^. blockBodySizeBlockHeaderL` at
  `:273` — which runs at block validation, after the bytes are on the heap and in the
  VolatileDB. The sweep's original phrasing ("consensus' own `BlockSize` envelope check
  (`==`, exact — PRA-33) runs later, at ledger validation") conflated the two: the `==` is the
  ledger's, not consensus'.
- **Naive-implementation trap**: a Java implementation that pre-allocates a buffer of
  `hbBodySize` and then reads until the message ends will either truncate silently or grow
  unboundedly. One that pre-allocates from the *mux* SDU length is bounded at 65 535 (see
  ADV-N-15); one that pre-allocates from the CBOR byte-string length prefix is bounded only by
  2 500 000 and only if it checks the running limit between chunks.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/lib/Ouroboros/Network/BlockFetch/Client.hs:239-245`
  ```haskell
            (MsgBlock block, header:headers') -> ReceiverEffect $ do
              now <- getCurrentTime
              nowMono <- getMonotonicTime
              --TODO: consider how to enforce expected block size limit.
              -- They've lied and are sending us a massive amount of data.
              -- Resource consumption attack.
  ```
  The peer-chosen field the in-flight budget is debited by is read at
  `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Node/Serialisation.hs:134-145`,
  `bodySize = fromIntegral . pHeaderBlockSize . shelleyHeaderRaw $ hdr`.
- **Consequence if wrong**: memory pressure proportional to (2.5 MB × number of concurrently
  streaming peers), and a permanently mis-scaled in-flight budget for that peer. That peer is
  eventually dropped when the block fails the exact-size envelope check at validation, so the
  steady-state cost is bounded; the transient is not.
- **Test vector**: announce a header with `hbBodySize = 1024`; deliver a 2 400 000-byte body
  whose body hash matches the header. Required: `blockMatchesHeader` passes at the network
  layer (this is not a protocol failure), and the block is rejected later by the **ledger's**
  `WrongBlockBodySizeBBODY` — **not** by a consensus envelope check, which only bounds the
  *declared* size against `ccMaxBBSize` at header validation and therefore never fires on an
  under-declaration. A hardened implementation should refuse at `MsgBlock` receipt instead.
- **Existing catalogue entry**: sharpens NET-26 (which gives the 2 500 000 limit) and PRA-33.
- **Already bounded by**: the 2 500 000-byte `BFStreaming` per-message limit; the tx-submission
  path has an analogous but *enforced* check (`const_MAX_TX_SIZE_DISCREPANCY = 32`), which is
  the contrast worth noting. Both numbers reproduce (review 2026-09-07): 2 500 000 is
  `largeByteLimit` (`Protocol/Limits.hs:128-129`) for `SingBFStreaming`
  (`BlockFetch/Codec.hs:41`) — but the decoder lets the **last chunk overshoot**
  (`Driver/Limits.hs:319-320`), so the true peak is 2.5 MB + one SDU ≤ 64 KiB; and
  `inFlightBytesHighWatermark ≥ 393 216` holds because it is
  `inFlightBytesLowWatermark * 2` with `minLowWaterMark = 3 * 64 * 1024 = 196 608`
  (`DeltaQ.hs:116-138`).

### ADV-N-08: BlockFetch byte and time limits are per *message*, so a batch can be drip-fed indefinitely while holding the only fetch slot
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — one active fetch peer is the *nominal* limit, not a hard one — the single
  best-`PeerGSV` peer bypasses both concurrency guards
- **Deviation**: MAY-HARDEN — a batch-level deadline that rotates to another peer changes no
  verdict; applying the per-message 60 s / 2.5 MB limits to the *whole batch* is the wrong
  tightening, since it drops honest peers on slow links.
- **Threat class**: EXHAUSTION / ECLIPSE
- **Reachability class**: **ChainSync-then-BlockFetch** — reached only by a peer that first gets a header
  accepted on ChainSync and then answers the fetch it provokes
- **Reachable from**: BlockFetch. Answer `MsgRequestRange` with `MsgStartBatch`, then send one
  `MsgBlock` every 59 s forever.
- **Behaviour**: `runDecoderWithLimit` restarts its byte accumulator at 0 for each message
  (`runDecoderWithLimit limit … = go 0 …`,
  `framework/lib/Ouroboros/Network/Driver/Limits.hs:295-296`, with `longWait = Just 60` at
  `Protocol/Limits.hs:137-138`), and the time limit is measured from
  *entering the state*, which `MsgBlock` re-enters. There is no cap on batch duration, batch
  byte total, or batch block count. Meanwhile `bfcMaxConcurrencyBulkSync = 1` and
  `bfcMaxConcurrencyDeadline = 1`
  (`cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs:85-95`), so the
  **nominal** limit is one active fetch peer. **Corrected (review 2026-09-07): it is not a
  hard limit.** The single top-`PeerGSV` peer is passed `0` for `nConcurrentFetchPeers` and
  bypasses both concurrency guards — `Decision.hs:959-961`, "Permit the preferred peers to by
  pass any concurrency limits", `(if elem peer nPreferedPeers then 0 else
  nConcurrentFetchPeers)`, with
  `nPreferedPeers = take (fromIntegral maxConcurrentFetchPeers) . sortBy comparePeerGSV` at
  `:1028-1035`. So up to **two** peers can be streaming at once: the highest-priority chain
  and the best-GSV peer.
- **Naive-implementation trap**: an implementation that applies the 60 s timeout to the whole
  batch will disconnect honest peers on a slow link during bulk sync; one that applies the
  2.5 MB limit to the whole batch will refuse legitimate multi-block batches. Both are
  self-inflicted eclipses. The correct reading is strictly per message.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/BlockFetch/Codec.hs:56-64`
  ```haskell
  timeLimitsBlockFetch = ProtocolTimeLimits stateToLimit
    where
      stateToLimit SingBFIdle      = waitForever
      stateToLimit SingBFBusy      = longWait
      stateToLimit SingBFStreaming = longWait
  ```
- **Consequence if wrong**: block fetching stalls. In Genesis mode the 10 s
  `gbfcGracePeriod` starvation check (`BlockFetch/Decision/Genesis.hs:277-292`) rotates away
  from the offender; **in Praos mode `gbfcGracePeriod = 0` and there is no equivalent**, so the
  only recovery is peer churn.
- **Test vector**: request a 100-block range; reply `MsgStartBatch`, then `MsgBlock` at t=59 s,
  118 s, 177 s… Required: the connection stays up (this is conformant) and — for a hardened
  implementation — a *batch-level* deadline exists and rotates to another peer.
- **Existing catalogue entry**: sharpens NET-26 and NET-44.
- **Already bounded by**: the per-message 60 s / 2.5 MB limits, **and** — omitted by the sweep,
  added by review 2026-09-07 — `maxInFlightReqsPerPeer` (`Decision.hs:59`, marked in source as
  "A protocol constant", enforced by the guard at `:1087-1089`), which is the per-peer bound
  that caps this accumulation. Recorded separately as ADV-N-37.

### ADV-N-09: `MsgNoBlocks` is explicitly not policed — a peer can announce a chain and never deliver it, forever
- **Severity**: VALIDITY
- **Verified**: OVERSTATED by review 2026-09-07 — the eclipse is conditional: the attacker must also hold the single
  `nPreferedPeers` (best-`PeerGSV`) slot
- **Deviation**: MAY-HARDEN — bounding the retries against a peer that never delivers is
  free peer handling; treating `MsgNoBlocks` itself as a protocol violation is not, because
  an honest peer sends it whenever its chain forked after the announcement.
- **Threat class**: ECLIPSE
- **Reachability class**: **hot-peer-only** — drivable only against a peer *we* promoted to hot, because the
  mechanism sits in one of our initiator-side clients; an arbitrary inbound connection cannot
  reach it
- **Reachable from**: ChainSync announces headers; every `MsgRequestRange` is answered
  `MsgNoBlocks`. **Precondition added by review 2026-09-07:** the attacker must be **both**
  the best-chain peer **and** the best-`PeerGSV` peer — it must occupy the single
  `nPreferedPeers` slot (`Decision.hs:1028-1035`, `take 1` by `comparePeerGSV`; the bypass it
  buys is at `:959-961`). The first half is free (one elected slot); the second requires it to
  actually be the lowest-latency / highest-bandwidth peer we have.
- **Behaviour**: the fetch client resets its in-flight accounting and returns to idle; the
  failure point is not recorded, so the decision logic (which reruns every
  `bfcDecisionLoopIntervalPraos = 0.01` s) may immediately choose the same peer and the same
  range again.
- **Naive-implementation trap**: an implementation that treats `MsgNoBlocks` as a protocol
  violation will disconnect honest peers whose chain forked between the ChainSync announcement
  and the fetch — the very case the comment describes. An implementation that copies the
  Haskell exactly inherits a potential busy loop.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/lib/Ouroboros/Network/BlockFetch/Client.hs:206-214`
  ```haskell
          -- FIXME: For now we will not do the detailed error checking to check
          -- that the peer is not cheating us. Nor will we track these failure
          -- points to make sure we do not ask for extensions of this again.
          MsgNoBlocks   ->
            ReceiverEffect $ do
              -- Update our in-flight stats and our current status
              rejectedFetchBatch tracer blockFetchSize inflightlimits
                                 range headers stateVars
  ```
- **Consequence if wrong**: **conditional — the sweep overstated this (review 2026-09-07).**
  With `maxConcurrencyDeadline = 1`, one peer offering a strictly better chain (which requires
  it to hold an elected slot, or to relay an honest tip first) can keep us from fetching
  anything while never delivering **only if it also holds the single `nPreferedPeers` slot**.
  If it does not, the highest-GSV honest peer is passed `0` for `nConcurrentFetchPeers`
  (`Decision.hs:959-961`) and keeps fetching normally. Recovery is by churn, not by protocol.
  For a peer that merely relays the honest tip fastest, `prioritisePeerChains` round-robins
  peers with the *same* head point (the
  `concatMap ( concat . transpose . groupBy … . sortBy … )` block at `Decision.hs:749-757` —
  **corrected from `:748-756`**), so the eclipse requires a genuinely better chain.
- **Test vector**: announce a valid header one block ahead of the honest tip (attacker's own
  elected slot); answer every `MsgRequestRange` with `MsgNoBlocks`. Required: bounded number of
  retries against that peer, then rotation.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: peer churn; in Genesis mode, the 10 s grace period.

### ADV-N-10: The per-peer ChainSync candidate fragment is bounded by the *forecast horizon*, not by `k`
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the comment citation was wrong by ~48 lines, the peer count is ~25 not 20,
  and the `HeaderStateHistory` term is far smaller than "an equally long list of full
  `HeaderState`s"
- **Deviation**: MUST-INHERIT — the forecast horizon is the bound, not `k`: a `k`-cap on the
  candidate fragment stalls bulk sync against every honest peer, so the ~8 640 headers per
  peer are a memory budget to size, not a limit to impose. Reworded 2026-09-07: this clause
  used to say "header and `HeaderState` pairs", which overstates it. The `HeaderStateHistory`
  is the same *length*, but its `ChainDepState`s share structure (`praosStateOCertCounters` is
  a persistent `Map`), so the incremental cost per entry is O(log n) path copying, not a whole
  `HeaderState`. The headers dominate the budget.
- **Threat class**: EXHAUSTION
- **Reachability class**: **hot-peer-only** — drivable only against a peer *we* promoted to hot, because the
  mechanism sits in one of our initiator-side clients; an arbitrary inbound connection cannot
  reach it
- **Reachable from**: ChainSync `MsgRollForward`, repeatedly, from a peer serving headers our
  ledger cannot yet validate against — the code's own list of causes includes "when an attacker
  is serving us headers from the future".
- **Behaviour**: there is no `anchorNewest`, no `trimToInvariant` and no `k`-cap anywhere in the
  ChainSync client. The candidate fragment is trimmed only when *our own* selection advances
  past its anchor. The real bound is `checkTime` blocking at the forecast horizon.
- **Naive-implementation trap**: a Java implementation that caps the candidate at `k` headers
  will disconnect or mis-handle honest peers during bulk sync; one that caps at nothing will
  hold the same ~8 640 headers per peer the Haskell does, times the active-peer count, plus a
  `HeaderStateHistory` of the same length. **Corrected (review 2026-09-07):** that history is
  *not* "an equally long list of full `HeaderState`s" — the entries' `ChainDepState`s share
  structure (`praosStateOCertCounters` is a persistent `Map`), so the incremental cost per
  entry is O(log n) path copying, not `sizeof(HeaderState)`. **The headers dominate.** Holding
  the headers is the correct behaviour and is a genuine memory budget item that must be sized.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:590-604`
  (**corrected from `:542-549`**, which is the "Candidate fragment size" heading — the
  original citation was wrong by ~48 lines, the largest citation error in this sweep)
  ```haskell
  590: -- For PBFT this is @2160 + 4320 = 6480@ headers, for TPraos this is @2160 +
  591: -- 6480 = 8640@ headers. The header state history will have the same length.
  593: -- This worst case can happen when:
  595: -- * We are more than 6480 or respectively 8640 blocks behind, bulk syncing,
  600: -- * When our clock is running behind such that we are not adopting the
  604: -- * When an attacker is serving us headers from the future.
  ```
- **Consequence if wrong**: ~8 640 headers per peer × **~25 peers** (**corrected from 20**:
  `targetNumberOfActivePeers = 20` plus `targetNumberOfActiveBigLedgerPeers = 5`,
  `ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs:69,72`), plus a
  `HeaderStateHistory` of the same length whose per-entry cost is O(log n) rather than a full
  `HeaderState` (above). Not a crash, but it is the dominant per-peer memory term and it must
  be budgeted, not discovered. Reachable only while we are more than 8 640 blocks behind.
- **Test vector**: from one peer, serve 8 640 valid headers whose slots run to the forecast
  horizon and then stop. Required: memory grows to the documented bound and then the client
  blocks rather than growing further.
- **Existing catalogue entry**: NONE (SEL-16 covers `k` on the *selection*; this is the
  candidate).
- **Already bounded by**: the forecast horizon `retry` in `readLedgerStateHelper`
  (`Client.hs:1814-1819`); in Genesis mode also the LoP bucket, which is off by default.

### ADV-N-11: `MsgAwaitReply` pauses the Limit on Patience and buys 601–911 s; for a `IsTrustable` peer it buys unbounded time
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — two citation ranges truncated the quoted code (`:1397-1407` for the
  `onMsgAwaitReply` block, `:51-60` for the timeout constants)
- **Deviation**: MAY-HARDEN — timeouts are peer handling, but 601–911 s is the honest-peer
  floor (ChainSync legitimately goes quiet) and the per-connection uniform draw is
  deliberate; a fixed or shorter timeout drops honest peers, predictably.
- **Threat class**: EXHAUSTION / ECLIPSE
- **Reachability class**: **hot-peer-only** — drivable only against a peer *we* promoted to hot, because the
  mechanism sits in one of our initiator-side clients; an arbitrary inbound connection cannot
  reach it
- **Reachable from**: ChainSync. Send one cheap header, then `MsgAwaitReply`, then stall.
  Repeat forever.
- **Behaviour**: `onMsgAwaitReply` sets idling, calls `lbPause loPBucket` (so the 200 s patience
  budget stops draining), and disengages the peer from CSJ — forcing an O(#peers) STM
  transaction if it was the dynamo. The `StNext StMustReply` timeout is uniform in
  `[minChainSyncTimeout, maxChainSyncTimeout] = [601, 911]` s for untrusted peers and `Nothing`
  — no timeout at all — for `IsTrustable` peers.
- **Naive-implementation trap**: two traps. (a) Implementing the `StMustReply` timeout as a
  fixed constant instead of a per-entry uniform draw makes the node's disconnect times
  correlated and predictable — the randomisation is deliberate. (b) Implementing the LoP bucket
  without the pause makes honest peers that legitimately have nothing to send get disconnected.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1397-1407`
  (**corrected from `:1397-1406`**; the quoted `Jumping.jgOnAwaitReply jumping` is on `:1407`)
  ```haskell
          onMsgAwaitReply = do
            HistoricityCheck.judgeMessageHistoricity ...
            idlingStart idling
            lbPause loPBucket
            Jumping.jgOnAwaitReply jumping
  ```
  Timeout constants at
  `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/ChainSync/Codec.hs:51-60`
  (**corrected from `:53-58`**, which does not contain 911): `minChainSyncTimeout = 601` at
  `:53-54`, `maxChainSyncTimeout = 911` at `:59-60`.
- **Consequence if wrong**: a peer holds its candidate fragment, header-state history, jumping
  state, mux ingress slot and BlockFetch registration for ~15 minutes per cycle, at the cost of
  two messages. Repeatable indefinitely. With `IsTrustable` (topology-declared trusted peers)
  it is unbounded — which is a deliberate trust decision, but a reimplementation must not
  extend that leniency to non-trusted peers.
- **Test vector**: `MsgRollForward h; MsgAwaitReply;` then silence for 600 s; then
  `MsgRollForward h'`. Required: not disconnected at 600 s; disconnected somewhere in
  [601, 911] s if the silence continues; and the LoP bucket must not have drained during the
  silence.
- **Existing catalogue entry**: sharpens NET-24 (which gives the 601–911 s range) — the new part
  is that the LoP is *paused* and that the cycle is repeatable.
- **Already bounded by**: the 601–911 s `StMustReply` timeout only. Note the Haddock table at
  `cardano-diffusion/protocols/lib/Cardano/Network/Protocol/ChainSync/Codec/TimeLimits.hs` still
  documents "135 – 269" — the comment is stale; implement the constants.

### ADV-N-12: A remote peer can make the node spend up to `mempoolTimeoutHard` of exclusive mempool-lock time per transaction, at zero cost to itself, and is never disconnected for it
- **Severity**: VALIDITY
- **Verified**: OVERSTATED by review 2026-09-07 — the 1.2 s transaction is **not buildable** — the whole mainnet
  per-transaction script budget is ~10 ms — and the buildable version, the untimed LedgerDB read
  under the mempool state lock, was missed
- **Deviation**: MAY-HARDEN — mempool admission and peer scoring are local policy, so a
  per-peer validation-*rate* limit and validation outside the state lock are free; keep the
  capacity budget charged to accepted transactions only, as the reference does; **and the
  LedgerDB table read must be inside the deadline and outside the state lock**
  (`Mempool/Update.hs:236-238`) — clause extended by review 2026-09-07.
- **Threat class**: EXHAUSTION
- **Reachability class**: **inbound-reachable** — drivable by any inbound connection (the responder starts on
  demand, so the remote peer chooses)
- **Reachable from**: TxSubmission2 on the **inbound / responder** side, so reachable from any
  inbound peer that starts the initiator.
  **Corrected premise (review 2026-09-07): the ~1.2 s transaction is NOT buildable.** The
  original text asked for transactions "whose Plutus scripts *succeed* but take ~1.2 s to
  evaluate — between `mempoolTimeoutSoft` and `mempoolTimeoutHard`". Mainnet `maxTxExUnits`
  is `{exUnitsMem: 10000000, exUnitsSteps: 10000000000}` (`mainnet-alonzo-genesis.json`), and
  Plutus `ExCPU` is calibrated in **picoseconds** of reference-machine time, so the **entire**
  per-transaction script budget is ~10^7 ns ≈ **10 ms**, not 1 200 ms. Even generous allowance
  for real hardware being slower than the calibration, and for unbudgeted overheads (script
  deserialisation, CEK setup), does not reach 1.2 s. Upstream says so itself
  (`Mempool/API.hs:251-271`): the timeouts are "lightweight defensive programming" because
  "the overall Praos design assumes that `TxLimits` strongly bounds how much CPU&allocation it
  will cost to determine whether a given tx is valid or invalid", and "the June 2024 incident
  proved that such performance bugs might can slip through". The 1.5 s hard timeout is a
  backstop against an **ExUnits-costing defect**, not against a routinely constructible slow
  transaction.
  **What is reachable instead:** advertise transactions at the full `maxTxExUnits` budget —
  ~10 ms of validation each, held under the mempool state lock, with no per-peer rate limit
  and no capacity charge when rejected — and/or transactions with many distinct inputs, whose
  LedgerDB table read is under the lock and **untimed** (see **Behaviour**).
- **Behaviour**: `doAddTx` runs the whole validation inside `withTMVarAnd istate`, i.e. holding
  the single mempool state lock, under `timeout (mempoolTimeoutHard toCfg)`. Node defaults are
  soft 1 s / hard 1.5 s / capacity 5 s
  (`cardano-node/src/Cardano/Node/Configuration/POM.hs:893-897`,
  `(Nothing, Nothing, Nothing) -> pure (1, 1.5, 5)`), always `Just`-wrapped at
  `cardano-node/src/Cardano/Node/Run.hs:388-392`. A tx over the *soft* timeout is rejected
  (`MempoolTxTooSlow`) and the peer stays connected; only the *hard* timeout throws and drops
  the peer. Crucially, **a rejected transaction never enters `isTxs`, so it consumes none of
  `mempoolTimeoutCapacity`** — the capacity dimension is computed from `TxSeq.toSize (isTxs
  is)`, the accepted set. And because the tx is rejected everywhere, it never lands in a block,
  so no fee and no collateral is ever paid.
  **Added by review 2026-09-07 — the buildable version this sweep missed.** The LedgerDB
  table read runs **inside** the mempool state lock and **outside** the timeout
  (`Mempool/Update.hs:204-243`). `eRes <- withTMVarAnd istate additionalCheck $ …` at `:204`
  takes the lock; `frkr <- readMVar forker` at `:236` and
  `tbs <- roforkerReadTables frkr (getTransactionKeySets tx)` at `:237` run while holding it;
  and `before <- getMonotonicTime` — the clock from which **both** the soft and the hard
  timeout are measured — is only taken at `:238`, after that read has already happened. With
  `maxTxSize = 16384` a transaction can name on the order of a few hundred distinct `TxIn`s,
  each a point read against the LedgerDB backend, none of it timed.
  **UNVERIFIABLE from source:** whether that read is materially slower than the timed part on
  a `V2InMemory` backend (`mainnet-config.json`, `"LedgerDB": {"Backend": "V2InMemory"}`)
  versus an on-disk backend. What would settle it: a measurement of `roforkerReadTables`
  latency against input count on each backend.
- **Naive-implementation trap**: an implementation that omits the timeouts (they are a `Maybe`
  in the API and `Nothing` in every test harness) has *no* bound at all on per-tx validation
  work from a peer. An implementation that validates concurrently but still commits under one
  lock has the same head-of-line blocking. An implementation that charges rejected txs against
  a capacity budget diverges from the reference on mempool fullness.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:239-243`
  ```haskell
                  mbX <- do
                    let f m = case mbToCfg of
                          Nothing -> Just <$> m
                          Just toCfg -> timeout (mempoolTimeoutHard toCfg) m
                    f $ do
                      x <- evaluate $ pureTryAddTx mpEnv cfg wti tx is tbs txsz1
  ```
  Capacity is measured on accepted txs only:
  `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:422-425`
  ```haskell
            | Just toCfg <- mbToCfg
            , let MkTxMeasureWithDiffTime _txssz txsdifftime = currentSize
            , not $ txsdifftime Measure.<= FiniteDiffTimeMeasure (mempoolTimeoutCapacity toCfg) ->
                NotEnoughSpaceLeft
  ```
  Forging reads the same lock: `Mempool/Query.hs:30` `is <- atomically $ readTMVar istate`.
- **Consequence if wrong**: **magnitude corrected by review 2026-09-07 — the original claim was
  off by about two orders of magnitude.** The per-transaction lock hold is **~10 ms** of timed
  validation plus an **untimed** table read, not 1.5 s. The 1.5 s figure is the **ceiling the
  timeout permits**, not a cost an attacker can reach with a well-formed transaction; reaching
  it requires an ExUnits-costing defect, which is exactly the scenario the timeout was added
  for. Occupancy is limited by the peer's request rate and by `maxUnacknowledgedTxIds = 10`,
  not by any validation-*time* rate limit. The forging thread still reads the same lock, so on
  a block producer this remains a production-liveness lever — on the strength of the untimed
  read and the missing rate limit, not of the 1.2 s premise. The network-layer punishment is
  negligible: the peer's score rises 1 per rejection, clamps at `scoreMax = 900`, and the only
  effect is a claim delay in `[0.010, maxPeerClaimDelay = 0.250]` s
  (`TxSubmission/Inbound/V2/State.hs:757-759`,
  `TxSubmission/Inbound/V2/Policy.hs:99-104`). **A peer that offers nothing but invalid or slow
  transactions is never disconnected.**
- **Test vector**: **replaced by review 2026-09-07** (the 1.2 s-script vector is not
  buildable). From one peer, advertise 10 txids (the `maxUnacknowledgedTxIds` window), deliver
  10 phase-1-valid transactions **at the maximum permitted `ExUnits`** *and* with the maximum
  number of distinct inputs a 16 384-byte transaction admits; ack; repeat. Required: **none**
  is rejected by the soft timeout under normal costing — this is the discriminating part,
  because a reimplementation whose script costing is wrong **will** trip the soft timeout
  here; the connection survives; and — for a hardened implementation — the LedgerDB read is
  performed **outside** the mempool state lock and **inside** the validation deadline, and
  there is a per-peer *rate* limit on validation time, not only a per-tx one.
- **Existing catalogue entry**: sharpens MEM-12, MEM-13 and MEM-15. New part: rejected txs are
  free of the capacity budget, the lock is held for the whole validation, and the peer-side
  punishment is bounded at 250 ms.
- **Already bounded by**: `mempoolTimeoutHard = 1.5` s per tx; `maxUnacknowledgedTxIds = 10`
  (`ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V2/Policy.hs:94`) on the
  peer's request window; and — omitted by the sweep, added by review 2026-09-07 — the
  **mempool capacity rule**, `isCapacity = computeMempoolCapacity cfg st capacityOverride`
  (`Mempool/Impl/Common.hs:223`, documented at `:160-171`: "The mempool is assuming /all/ its
  transactions will be in the next block"), which is the bound that caps the storage side.
  Recorded separately as ADV-N-33. Nothing bounds the validation *rate*.

### ADV-N-13: The ChainDB `addBlock` queue is 10 entries node-wide and the fetch client blocks on it while holding in-flight budget
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-07 — `cdbsBlocksToAddSize = 10`, the node-wide `TBQueue` and the sharing with
  Peras certs and LoE reprocessing all verified; the evidence range widened to `:119-124`
- **Deviation**: MAY-HARDEN — the depth of 10 is a sizing constant Bean may change; the
  *global serialisation* it enforces is not, because selection is a fold over arrival order
  (ADV-N-01), so do not split the queue per peer.
- **Threat class**: EXHAUSTION
- **Reachability class**: **ChainSync-then-BlockFetch** — reached only by a peer that first gets a header
  accepted on ChainSync and then answers the fetch it provokes
- **Reachable from**: BlockFetch. Any peer whose blocks are slow to chain-select (large fork
  graph, expensive ledger validation) fills the queue and stalls every other peer's fetch
  client.
- **Behaviour**: `cdbsBlocksToAddSize = 10`, a `TBQueue` shared by all peers *and* by Peras
  cert/vote messages and LoE reprocessing — the queue's element type is
  `ChainSelAddBlock | ChainSelAddPerasCert | ChainSelReprocessLoEBlocks`
  (`Storage/ChainDB/Impl/Types.hs:586-595`) and it is created by
  `newTBQueueIO (fromIntegral chainSelQueueCapacity)` at `:602`. `addBlockToAdd` blocks when
  full; the caller is the
  BlockFetch client thread, which at that moment still holds its in-flight reservation and is
  not awaiting a message, so the 60 s `BFStreaming` timer is not running either.
- **Naive-implementation trap**: an implementation with an unbounded queue converts this
  backpressure into memory growth; one with a *per-peer* queue loses the global serialisation
  the single ChainSel thread assumes.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Args.hs:119-124`
  (**corrected from `:120-124`**; the quoted `defaultSpecificArgs =` is on `:119`)
  ```haskell
  defaultSpecificArgs =
    ChainDbSpecificArgs
      { cdbsBlocksToAddSize = 10
      , cdbsGcDelay = secondsToDiffTime 60
      , cdbsGcInterval = secondsToDiffTime 10
  ```
  `cardano-node` does not override it.
- **Consequence if wrong**: throughput, not safety. Say plainly: this is backpressure working as
  designed; the finding is that the queue is *node-wide* and 10 deep, which a reimplementer will
  otherwise size wrong.
- **Test vector**: n/a as an attack; it is a sizing constant to reproduce.
- **Existing catalogue entry**: sharpens STO-32.
- **Already bounded by**: itself.

### ADV-N-14: The mux accepts a declared SDU payload length of up to 65 535 regardless of the negotiated SDU size of 12 288
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — `mhLength :: Word16` is unchecked against `sduSize`, and both ingress
  numbers (462 000 / 23 068 694) reproduce exactly
- **Deviation**: MAY-HARDEN — bounding the per-SDU allocation is free; enforcing the
  negotiated 12 288 on ingress is not, because the reference accepts any 16-bit length and
  honest peers batch up to 65 535, with `maximumIngressQueue` as the real limit.
- **Threat class**: EXHAUSTION
- **Reachability class**: **inbound-reachable** — drivable by any inbound connection (the responder starts on
  demand, so the remote peer chooses)
- **Reachable from**: any post-handshake SDU. Set the 16-bit length field to 0xffff.
- **Behaviour**: `mhLength :: Word16`; the socket bearer reads exactly that many bytes with
  `recvLen'`. `sduSize = SDUSize 12_288` is referenced **only on the egress path** to chop
  outbound data; nothing on ingress compares the declared length to it. The backstop is the
  per-protocol `maximumIngressQueue`, applied *after* the full payload is in memory.
- **Naive-implementation trap**: a Java implementation that allocates `new byte[len]` on the
  header is fine at 64 KB, but one that *rejects* a length above 12 288 will drop conformant
  traffic from any peer that batches; one that trusts the length for a larger field width will
  be worse. The correct rule is: 16-bit length, no upper check beyond the field width, and the
  ingress queue is the real limit.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/network-mux/src/Network/Mux/Bearer/Socket.hs:85-95`
  ```haskell
            recvRem !h0 = do
                hbuf <- recvLen' (Mx.msHeaderLength - BL.length h0) [h0]
                case Mx.decodeSDU hbuf of
                     Left  e ->  throwIO e
                     Right header@Mx.SDU { Mx.msHeader } -> do
                         traceWith tracer $ Mx.TraceRecvHeaderEnd msHeader
                         !blob <- recvLen' (fromIntegral $ Mx.mhLength msHeader) []
  ```
- **Consequence if wrong**: 5.3× more per-SDU buffering than the negotiated size suggests.
  Bounded by the ingress queue, which for block-fetch is 23 068 694 bytes and for chain-sync
  462 000 bytes (`cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:344-345, 366-367`), so
  this is a sizing surprise, not a break. Both numbers reproduce **exactly** (review
  2026-09-07): chain-sync is `addSafetyMargin (300 × 1400)` and block-fetch is
  `addSafetyMargin (max (10 × 2097154) (100 × 90112))`.
- **Test vector**: send a chain-sync SDU with `mhLength = 0xffff` and 65 535 bytes of payload.
  Required: accepted at the mux layer, then rejected by the ChainSync codec's 65 535-byte state
  limit or the ingress queue — never by an SDU-size check.
- **Existing catalogue entry**: sharpens NET-03 and NET-06.
- **Already bounded by**: `maximumIngressQueue` per mini-protocol; overflow throws
  `IngressQueueOverRun` in the demuxer, which tears down the **whole bearer**, not one protocol
  (`network-mux/src/Network/Mux/Ingress.hs:122-134`, `network-mux/src/Network/Mux.hs:477-487`).

### ADV-N-15: The mux SDU read timeout does not cover the first byte, and a batched write can hang for 3 000 s
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the evidence range was off by one line at each end, and
  `sduHandshakeTimeout = 10` is *neutralised*, not dead
- **Deviation**: MAY-HARDEN — tighten the 3 000 s batched-write timeout freely; do not add a
  read timeout on the first byte, which disconnects idle-but-healthy peers that ChainSync
  legitimately leaves quiet for up to 911 s.
- **Threat class**: EXHAUSTION
- **Reachability class**: **inbound-reachable** — drivable by any inbound connection (the responder starts on
  demand, so the remote peer chooses)
- **Reachable from**: connect, complete the handshake, then send nothing at all (first case); or
  complete the handshake, request a large BlockFetch range, and advertise a zero TCP window
  (second case).
- **Behaviour**: `readSocket` waits for the first header chunk with **no timeout**, then applies
  `sduTimeout = 30` s to the rest of the SDU. This is documented, not accidental
  (`network-mux/src/Network/Mux/Bearer.hs:49-52`). On the write side, `Socket.hs:224` applies
  `length sdus * sduTimeout` to a batched write, and `maxSDUsPerBatch = 100`
  (`network-mux/src/Network/Mux/Egress.hs:164-165`), so one write can block for
  100 × 30 = 3 000 s before `SDUWriteTimeout`. **Added by review 2026-09-07:** that
  composition is on the **non-Windows branch only** (`Socket.hs:218-225`); the `mingw32`
  branch at `:213-217` maps `writeSocket` and gets 30 s per SDU.
- **Naive-implementation trap**: an implementation that puts a read timeout on the first byte
  will disconnect idle-but-healthy peers (ChainSync legitimately goes quiet for up to 911 s).
  One that copies the 3 000 s write timeout inherits a 50-minute resource pin per slow reader.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/network-mux/src/Network/Mux/Bearer/Socket.hs:70-77`
  (**corrected from `:69-75`**)
  ```haskell
  70:       readSocket tracer timeout = do
  71:           traceWith tracer Mx.TraceRecvHeaderStart
  73:           -- Wait for the first part of the header without any timeout
  74:           h0 <- recvAtMost True Mx.msHeaderLength
  76:           -- Optionally wait at most sduTimeout seconds for the complete SDU.
  77:           r_m <- timeout sduTimeout $ recvRem h0
  ```
- **Consequence if wrong**: a silent connection is held indefinitely at the mux layer; it is
  reclaimed only by the mini-protocol time limits above it (which for ChainSync `StIdle` is
  `defaultChainSyncIdleTimeout = 3373` s, and for TxSubmission2 `StIdle` is `waitForever`). A
  zero-window reader pins a connection's threads and buffers for up to 50 minutes.
- **Test vector**: complete the handshake; send zero bytes; hold. Required: the connection is
  reclaimed by a mini-protocol timeout, not by the SDU timeout, and the node's inbound slot
  count reflects it.
- **Existing catalogue entry**: sharpens NET-04.
- **Already bounded by**: the per-mini-protocol time limits and, for connections that never
  negotiate, the handshake `shortWait = 10` s. **Corrected (review 2026-09-07):**
  `sduHandshakeTimeout = 10` (`framework/lib/Ouroboros/Network/ConnectionHandler.hs:101-102`)
  is **not dead** — it *is* passed to the handshake bearer (`:335` and `:412`,
  `mkMuxBearer sduHandshakeTimeout socket Nothing`). It is **neutralised**: the handshake runs
  over `Mx.bearerAsChannel` (`framework/lib/Ouroboros/Network/Protocol/Handshake.hs:175, 222,
  275`), whose `TimeoutFn` discards the duration —
  `noTimeout :: TimeoutFn m` / `noTimeout _ r = Just <$> r`
  (`network-mux/src/Network/Mux/Types.hs:304-305, 321-322`). The 10 s bound that actually
  applies to NTN handshakes is the mini-protocol `timeLimitsHandshake` (`shortWait`), not this
  constant.

### ADV-N-16: The invalid-block cache is a plain `Map` bounded only by the GC slot horizon
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-07 — `Background.hs:444-448` exact and the pruning rule is as described
- **Deviation**: MAY-HARDEN — the invalid-block cache is local storage: an LRU costs only a
  re-fetch and a re-validation rather than a different verdict, while an unbounded map
  without the slot-based prune grows forever.
- **Threat class**: EXHAUSTION
- **Reachability class**: unclassified — the review did not place this finding in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: delivering blocks that pass `blockMatchesHeader` at the network layer and
  then fail ledger validation. Each insertion stores the full `ExtValidationError`.
- **Behaviour**: entries are pruned only by `garbageCollectBlocks`, filtered on
  `invalidBlockSlotNo >= slotNo`. Entries at or above the GC slot persist. Every insertion also
  bumps a fingerprint, invalidating downstream caches keyed on it.
- **Naive-implementation trap**: an implementation using an LRU here will forget an invalid
  block and re-fetch it; one using an unbounded map without the slot-based prune will grow
  forever.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Background.hs:444-448`
  ```haskell
  garbageCollectBlocks CDB{..} slotNo = do
    VolatileDB.garbageCollect cdbVolatileDB slotNo
    atomically $ do
      modifyTVar cdbInvalid $ fmap $ Map.filter ((>= slotNo) . invalidBlockSlotNo)
  ```
- **Consequence if wrong**: bounded in practice by the punishment policy — an invalid *parent*
  always disconnects (`MiniProtocol/BlockFetch/ClientInterface.hs:216-224`), so the attacker
  gets few insertions per connection. Say plainly: that peer is disconnected and little else
  happens. The finding is the pruning rule, which must be reproduced exactly.
- **Test vector**: deliver an invalid block at a slot above the GC horizon; assert the entry
  survives GC; deliver one below; assert it is pruned.
- **Existing catalogue entry**: sharpens STO-34 (which covers implicit poisoning of descendants,
  not the cache bound).
- **Already bounded by**: the GC slot filter and `InvalidBlockPunishment`.

### ADV-N-17: `maximalCandidates` has no size limit on the block-arrival path, although the startup path was explicitly limited for adversarial reasons
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the laziness claim is wrong — both arrival-path branches force the whole
  candidate list; only the *ledger validation* short-circuits
- **Deviation**: MUST-INHERIT — the candidate set decides which chain is selected, so the
  arrival path must pass no limit and the startup path `Just k` under LoE. Corrected
  2026-09-07: this clause used to name "enumerating lazily" as the free part. It is not free,
  because the reference does not do it — both arrival branches force the whole candidate list
  (`ChainSel.hs:742-743`, `:757`) before `chainSelection` runs. What is free, and what Bean
  must reproduce, is that **ledger validation** stops at the first fully-valid candidate in the
  sorted order (`ChainSel.hs:1160-1163`). Materialising the candidate list eagerly matches the
  reference rather than costing extra.
- **Threat class**: EXHAUSTION
- **Reachability class**: **ChainSync-then-BlockFetch** — reached only by a peer that first gets a header
  accepted on ChainSync and then answers the fetch it provokes
- **Reachable from**: any block arrival whose VolatileDB subtree is large. The enumeration
  produces one list per root-to-leaf path in the subtree below the newly added block, each of
  length equal to its depth, so the cost is O(leaves × depth) — quadratic in the worst
  (caterpillar) shape, on the single ChainSel thread, with no cap.
- **Behaviour**: the *initial* selection path passes `Just k` when the LoE is on, with a comment
  naming the adversarial motivation. The arrival path passes `Nothing` in both call sites
  (`ChainSel.hs:745` and, via `extendWithSuccessors`, `Paths.hs:124` — **corrected from
  `:126`**).
- **Naive-implementation trap**: **replaced by review 2026-09-07 — do not claim laziness saves
  the enumeration.** Both arrival-path branches force the whole candidate list *before*
  `chainSelection` runs: `ChainSel.hs:742-743`
  (`mapM (mapM $ getKnownHeaderThroughCache cdbVolatileDB)`) and `:757`
  (`mapM translateToHeaders`). The Haskell therefore reads every candidate's headers
  **eagerly**. What short-circuits is only the **ledger validation** — `go` stops at the first
  `FullyValid` (`ChainSel.hs:1160-1163`). A Java implementation that materialises the candidate
  list eagerly is therefore **matching** the reference, not paying an extra cost. The thing to
  reproduce is that ledger validation stops at the first fully-valid candidate in the sorted
  order.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:199-206`
  ```haskell
        -- We now prevent selecting more than k blocks in maximalCandidates
        -- when the LoE is enabled to avoid circumventing the LoE on startup.
        -- Shutting down a syncing node and then restarting it should not cause
        -- it to select the longest chain the VolDB, since that chain might be
        -- adversarial (ie the LoE did not allow the node to select it when it
        -- arrived).
        suffixesAfterI :: [NonEmpty (HeaderHash blk)]
        suffixesAfterI = Paths.maximalCandidates succsOf (unNonZero <$> limit) (AF.anchorToPoint i)
  ```
- **Consequence if wrong**: ChainSel-thread stall, which with the 10-slot queue (ADV-N-13)
  backs up into every peer's BlockFetch client.
- **Test vector**: **UNVERIFIED** as a practical attack. Building a large subtree *below a
  block that arrives late* is constrained by ChainSync's in-order header delivery and by
  BlockFetch delivering blocks in the order we request them. What would settle it: a simulation
  that delivers a fork graph across several peer identities and measures whether any single
  `addBlock` sees a subtree of more than a few hundred leaves. The *absence of the limit* and the
  asymmetry with the startup path are verified facts regardless.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: the VolatileDB's own contents (blocks must have passed header
  validation, so building a wide graph requires stake — see ADV-N-04) and GC.

### ADV-N-18: No per-IP or per-subnet connection limiting; one source address can occupy all 512 inbound slots
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07 — the flat 512, the absent per-address grouping and the blocking accept loop
  all verified; one imprecision in the prune-order description corrected
- **Deviation**: MAY-HARDEN — per-IP or per-subnet admission is pure peer handling and the
  reference's flat 512 is a known weakness; size it so a legitimate multi-homed relay behind
  NAT is not the peer it refuses.
- **Threat class**: EXHAUSTION
- **Reachability class**: **inbound-reachable** — drivable by any inbound connection (the responder starts on
  demand, so the remote peer chooses)
- **Reachable from**: opening connections from varying source ports on one IP.
- **Behaviour**: the connection manager is keyed on `ConnectionId { localAddress, remoteAddress
  }` where `remoteAddress` includes the source port, and `countIncomingConnections` is a flat
  count with no grouping by address. `acceptedConnectionsHardLimit = 512` blocks the accept loop
  entirely once reached, so legitimate inbound peers are starved. A connection that only
  completes TCP and then stalls costs one slot for the handshake `shortWait = 10` s plus
  `defaultTimeWaitTimeout = 60` s in `TerminatingState`, ≈70 s per attempt; ~7 conn/s of junk
  saturates the table — 512 / 70 ≈ **7.3 conn/s**, so the arithmetic checks out.
  **UNVERIFIABLE as cited (review 2026-09-07):** `defaultTimeWaitTimeout = 60` was given with
  no file and no line, and was not confirmed in this tree; the `shortWait = 10` + 60
  composition is plausible but unverified. Treat the ≈70 s as an estimate.
- **Naive-implementation trap**: an implementation that adds per-IP limiting is *more* robust
  but will refuse a legitimate multi-homed relay behind NAT; one that copies the flat limit
  inherits the weakness. This is a place to diverge deliberately.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/framework/lib/Ouroboros/Network/ConnectionManager/Core.hs:809-814`
  ```haskell
            numberOfCons <- atomically $ countIncomingConnections state
            let -- Check if after accepting this connection we get above the
                -- hard limit
                canAccept = numberOfCons + 1 <= fromIntegral hardLimit
  ```
- **Consequence if wrong**: inbound peer starvation. Outbound (initiator) peers are unaffected,
  so a relay keeps its own view of the chain; the damage is to the peers that wanted to connect
  to it. **Corrected (review 2026-09-07):** pruning when over the soft limit sorts **inbound
  before outbound**, then by a *random score*, then by `ConnectionType` —
  `sortOn (\((_, connType), score) -> (isUpstream connType, score, connType))`
  (`ouroboros-network/lib/Ouroboros/Network/Diffusion/Policies.hs:241`, with `isUpstream` at
  `:245-254`). Unnegotiated-versus-negotiated is only a **tertiary** key, behind the random
  score, so the bias is inbound-first, not unnegotiated-first. It is still the right bias.
- **Test vector**: 512 concurrent TCP connections from one IP, each completing the handshake and
  then idling. Required: a 513th connection from a different IP is still accepted, for a
  hardened implementation.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: `AcceptedConnectionsLimit { hard = 512, soft = 384, delay = 5 }`
  (`ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs:76-81`), overridable in
  the node config.

### ADV-N-19: The PeerSharing server has no rate limit and sorts its whole share set per request
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-07 — all three constants exact — 823 s sticky time, the 10-peer cap, the
  5 760-byte queue
- **Deviation**: MAY-HARDEN — rate-limiting `MsgShareRequest` is free; caching the sorted
  share set across requests is not, because it defeats the deliberate 823 s salt rotation
  that decides which peers are shared.
- **Threat class**: EXHAUSTION
- **Reachability class**: **inbound-reachable** — drivable by any inbound connection (the responder starts on
  demand, so the remote peer chooses)
- **Reachable from**: `MsgShareRequest` repeated back to back; `StIdle` is `waitForever`.
- **Behaviour**: each request runs an `O(n log n)` `sortBy` over `availableToShare`, computing
  `hashWithSalt` per comparison, before taking at most `min 10 amount`.
- **Naive-implementation trap**: caching the sorted list across requests would change which
  peers are shared and break the deliberate `ps_POLICY_PEER_SHARE_STICKY_TIME = 823` s salt
  rotation.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/lib/Ouroboros/Network/PeerSharing.hs:229-234`
  ```haskell
    let availableToShareSet = availableToShare publicState
        randomList = take (fromIntegral psPolicyPeerShareMaxPeers `min` fromIntegral amount)
                   $ sortBy (\a b -> compare (hashWithSalt salt a) (hashWithSalt salt b))
                   $ Set.elems availableToShareSet
  ```
- **Consequence if wrong**: with `n` in the low hundreds this is tens of microseconds per
  request; the honest answer is that this costs the attacker a round trip and costs us less.
  Report it because the *missing rate limit* is the pattern, not the cost.
- **Test vector**: 10 000 `MsgShareRequest` messages back to back. Required: all answered, each
  with ≤10 peers, connection stays up.
- **Existing catalogue entry**: sharpens NET-36.
- **Already bounded by**: the 5 760-byte peer-sharing ingress queue and TCP round trips. All
  three constants reproduce **exactly** (review 2026-09-07): the queue is `4 * 1440`
  (`cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:444-453`),
  `ps_POLICY_PEER_SHARE_STICKY_TIME = 823` (`PeerSharing.hs:169`) and the ≤ 10-peer cap
  (`PeerSharing.hs:174`).

---

## Crash rather than reject

### ADV-N-20: `MsgRequestRange` with `Origin` as an endpoint, or with start after end, throws from the BlockFetch server
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — `Server.hs:107-112` and `RethrowPolicy.hs:84-90` exact, and
  `theyBuggyOrEvil = ShutdownPeer` confirmed at `:133-134`
- **Deviation**: MECHANISM-FREE — the reference throws and kills exactly this connection, so
  a clean protocol rejection reaches the same outcome; what must be reproduced is the
  *confinement* to one connection, not the exception.
- **Threat class**: CRASH
- **Reachability class**: **inbound-reachable** — drivable by any inbound connection (the responder starts on
  demand, so the remote peer chooses)
- **Reachable from**: BlockFetch `MsgRequestRange [[],[slot,hash]]` (origin as the start point),
  or a range whose start is newer than its end.
- **Behaviour**: `receiveReq'` pattern-matches only `(BlockPoint, BlockPoint)` and throws
  `NoGenesisBlock` otherwise. A nonsensical range reaches `newIterator`, which throws
  `InvalidIteratorRange`. Both are contained: `BlockFetchServerException -> distantPeer` and
  `ChainDbError`'s `InvalidIteratorRange{} -> theyBuggyOrEvil`, both `ShutdownPeer`.
- **Naive-implementation trap**: a Java implementation that dereferences the origin point (which
  has no hash) will NPE; if that NPE is not confined to the connection handler it takes down
  more than the connection. The reference behaviour is: throw, kill exactly this connection,
  node unaffected.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/BlockFetch/Server.hs:107-112`
  ```haskell
    receiveReq' (ChainRange start end) =
      case (start, end) of
        (BlockPoint s h, BlockPoint s' h') ->
          receiveReq (RealPoint s h) (RealPoint s' h')
        _otherwise ->
          throwIO NoGenesisBlock
  ```
  and `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/RethrowPolicy.hs:84-90`
  ```haskell
      <> mkRethrowPolicy
        ( \_ctx (e :: ChainDbError blk) ->
            case e of
              ClosedDBError{} -> shutdownNode
              ClosedFollowerError{} -> ourBug
              InvalidIteratorRange{} -> theyBuggyOrEvil
        )
  ```
- **Consequence if wrong**: in the reference, that peer is disconnected and nothing else
  happens. Stated plainly so it is not over-weighted. The value here is the *classification*: a
  reimplementation must confine it.
- **Test vector**: `MsgRequestRange` with start = `[]` (origin). Required: this connection dies,
  every other connection and the node survive.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: the rethrow policy.

### ADV-N-21: ChainSync Jumping calls `succ` on a peer-supplied `SlotNo` before any validation
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — `Jumping.hs:488-490` and `Abstract.hs:330-331` exact, and the reachability
  correctly qualified (CSJ is off in `PraosMode`)
- **Deviation**: MECHANISM-FREE — the peer is dropped before the header is validated either
  way, so detect the `SlotNo` overflow and drop cleanly; Java's silent `long` wrap is the
  one answer that differs, because it mis-schedules the jump instead of failing.
- **Threat class**: CRASH
- **Reachability class**: unclassified — the review did not place this finding in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: Genesis mode only (`CSJEnabled`). A peer that is the CSJ dynamo sends
  `MsgRollForward` with a header at slot `2^64 - 1`.
- **Behaviour**: `rollForward` calls `Jumping.jgOnRollForward` *before* `checkTime` and
  `checkValid`. `succWithOrigin = withOrigin minBound succ`, and `SlotNo` derives `Enum` from
  `Word64`, so `succ maxBound` raises `Prelude.Enum.Word64.succ: bad argument` inside an STM
  transaction. On the same line, `jumpSize context + succWithOrigin lastJumpSlot` is wrapping
  `Word64` addition with no overflow check.
- **Naive-implementation trap**: Java `long` arithmetic wraps silently rather than throwing, so
  a direct translation produces a *different* outcome — the jump boundary becomes negative, the
  comparison flips, and CSJ jump scheduling goes wrong instead of the connection dying.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client/Jumping.hs:488-490`
  ```haskell
      Dynamo _ lastJumpSlot
        | let jumpBoundaryPlus1 = jumpSize context + succWithOrigin lastJumpSlot
        , succWithOrigin (pointSlot point) > jumpBoundaryPlus1 -> do
  ```
  with `succWithOrigin = withOrigin minBound succ` at
  `.../Ouroboros/Consensus/Block/Abstract.hs:330-331`.
- **Consequence if wrong**: an `ErrorCall` is not in the consensus rethrow policy's list, so it
  falls through to `mempty = ShutdownPeer` — that peer is disconnected and nothing else
  happens. The finding matters because the Java translation *does not* fail the same way.
- **Test vector**: with CSJ enabled, become the dynamo and send `MsgRollForward` at slot
  `0xFFFFFFFFFFFFFFFF`. Required: the connection is dropped before the header is validated.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: CSJ is disabled in `PraosMode` (the shipped default), and by the
  header envelope check on any path that reaches validation.

### ADV-N-22: Unsigned arithmetic in in-flight accounting is guarded by `assert`, which is compiled out
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the evidence range started five lines early, and the quoted assert is
  governed by the **network** cabal flag, not the consensus one
- **Deviation**: MAY-HARDEN — in-flight and txid accounting is local state: make every one
  of these subtractions a checked operation rather than an assertion the shipped build
  compiles out.
- **Threat class**: CRASH / EXHAUSTION
- **Reachability class**: unclassified — the review did not place this finding in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: not directly by a message — it requires an internal accounting
  inconsistency. Listed because the *guard* is not a check.
- **Behaviour**: `deleteHeaderInFlight` subtracts `blockFetchSize header` from
  `peerFetchBytesInFlight` under an `assert` that the former is not larger; `SizeInBytes` and
  `Word` are unsigned. With `-O` and no `-fno-ignore-asserts` the assert is gone and the
  subtraction underflows to ~2^64, permanently pinning the peer at `PeerFetchStatusBusy`. The
  same shape appears in `TxSubmission/Inbound/V2/State.hs:1334-1336`
  (`assert (requestedTxIds <= peerRequestedTxIds peerState) (peerRequestedTxIds peerState -
  requestedTxIds)`) and in the consensus `assertWithMsg` family, which is gated by a cabal flag
  `asserts` that defaults to `False` (`ouroboros-consensus.cabal:34-37` — **corrected from
  `:34-38`**), wired by `ouroboros-consensus.cabal:65-66`
  (`if flag(asserts)` / `ghc-options: -fno-ignore-asserts`), and *not* enabled by
  cardano-node's `cabal.project`. **Added by review 2026-09-07:** the **network** asserts are
  governed by a *separate* flag with the same default
  (`ouroboros-network/ouroboros-network.cabal:18-21` and `:63-64`), and the quoted
  `deleteHeaderInFlight` assert lives in `ouroboros-network` — so it is the **network** flag
  that governs it, not the consensus one. Both default `False`.
- **Naive-implementation trap**: a Java implementation using `int`/`long` will go *negative*
  rather than wrap to a huge positive, so the same bug produces the opposite symptom (the peer
  looks permanently idle instead of permanently busy). Either way the accounting must be
  reconciled with real checks, not assertions.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/lib/Ouroboros/Network/BlockFetch/ClientState.hs:304-309`
  (**corrected from `:299-306`**; `:299-303` is the type signature, and the quoted record
  update runs to `:309`)
  ```haskell
  deleteHeaderInFlight blockFetchSize header inflight =
      assert (peerFetchBytesInFlight inflight >= blockFetchSize header) $
      assert (blockPoint header `Set.member` peerFetchBlocksInFlight inflight) $
      inflight {
        peerFetchBytesInFlight  = peerFetchBytesInFlight inflight
                                - blockFetchSize header,
  ```
- **Consequence if wrong**: a peer that is never asked for blocks again, or one that is asked
  without limit. Not remotely triggerable on its own; it is the failure mode of any *other* bug
  in this area.
- **Test vector**: n/a — this is a "do not rely on assertions" note. The concrete requirement:
  every one of these subtractions must be a checked operation in the reimplementation.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: the invariants the asserts document, none of which are enforced at
  runtime in a release build.

---

## Peer-level protocol abuse

### ADV-N-23: The TxSubmission2 outbound guard `unackedNo - ackNo + reqNo > maxUnacked` is `Word16` arithmetic and overflows
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the `= 10` citation pointed at a comment rather than the definition, and
  the finding is reachable only against a peer we promoted to hot
- **Deviation**: MAY-HARDEN — evaluating the guard in a width that cannot wrap is free,
  since the txid window is not consensus; keep the boundary at `maxUnacked = 10` exactly, or
  honest peers are disconnected at the wrong point.
- **Threat class**: PROTOCOL-ABUSE / EXHAUSTION
- **Reachability class**: **hot-peer-only** — drivable only against a peer *we* promoted to hot, because the
  mechanism sits in one of our initiator-side clients; an arbitrary inbound connection cannot
  reach it
- **Reachable from**: TxSubmission2, our *outbound* (client) side. `NumTxIdsToReq` is decoded
  with a bare `CBOR.decodeWord16` and is not range-checked
  (`Protocol/TxSubmission2/Codec.hs:397-398`). The peer first makes a blocking request for 1
  txid so `unackedSeq` is non-empty, then sends
  `MsgRequestTxIds NonBlocking ack=0 req=65535`.
  **Scope added by review 2026-09-07:** `txSubmissionOutbound` is the **initiator**
  application (`ouroboros-consensus-diffusion/.../Network/NodeToNode.hs:336-347`,
  `hTxSubmissionClient = … txSubmissionOutbound`, run from `aTxSubmission2Client` at
  `:945-961`), so this **runs only against peers we have promoted to hot** — not against an
  arbitrary inbound connection. An attacker must first get itself into our hot set (topology
  entry, ledger peer, or propagation via peer sharing). That is materially different from
  ADV-N-05, 12, 14, 15, 18, 19, 20 and 29, which any inbound connection can drive.
- **Behaviour**: with `unackedNo = 1`, `ackNo = 0`, `reqNo = 65535`, the sum `1 - 0 + 65535`
  wraps to `0` in `Word16`, which is `<= maxUnacked = 10`, so the guard **passes**. The
  non-blocking branch then evaluates `take (fromIntegral reqNo) txs` over
  `mempoolTxIdsAfter lastIdx` and appends every returned txid to `unackedSeq`. Because the peer
  never acknowledges, `unackedSeq` accumulates every txid we ever advertise on that connection;
  the attacker re-picks `reqNo = 65536 - unackedNo + j` each round to keep wrapping. Note also
  that `unackedNo = fromIntegral (Seq.length unackedSeq) :: Word16` itself truncates once the
  sequence exceeds 65 535.
- **Naive-implementation trap**: a Java implementation using `int` for these counters does *not*
  wrap and will correctly reject the request — diverging from the reference by being stricter,
  which here is safe. But one using `short`/`char` reproduces the bug, and one that reads the
  guard as written without noting the width will get the boundary wrong in the other direction
  and disconnect honest peers.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Outbound.hs:100-108`
  ```haskell
          when (getNumTxIdsToAck ackNo > fromIntegral (Seq.length unackedSeq)) $
            throwIO ProtocolErrorAckedTooManyTxids

          let unackedNo = fromIntegral (Seq.length unackedSeq)
          when (  unackedNo
                - getNumTxIdsToAck ackNo
                + getNumTxIdsToReq reqNo
                > getNumTxIdsToAck maxUnacked) $
            throwIO (ProtocolErrorRequestedTooManyTxids reqNo unackedNo maxUnacked)
  ```
  `NumTxIdsToAck`/`NumTxIdsToReq` are `Word16` newtypes
  (`Protocol/TxSubmission2/Type.hs:140-152`), decoded with a bare `decodeWord16`
  (`Protocol/TxSubmission2/Codec.hs:397-398`). The bound of 10 is **defined** at
  `ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V2/Policy.hs:94`
  (`maxUnacknowledgedTxIds = 10, -- must be the same as txSubmissionMaxUnacked`).
  **Corrected (review 2026-09-07):** the sweep cited
  `cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:430`, which is a **comment**, not the
  definition. Everything else reproduces: `1 - 0 + 65535 = 0 :: Word16`, and `0 > 10` is
  `False`, so the guard passes.
- **Consequence if wrong**: the immediate reply is bounded by our mempool size (a few hundred
  txids ≈ 10 KB), so there is no single large allocation. The real cost is that `unackedSeq`
  grows without bound for the life of the connection — every txid we ever advertise, roughly
  one per second on mainnet, at ~50–80 bytes per entry with `Seq` overhead. **~6 MB** per peer
  per day at 1 txid/s (86 400 entries × ~70 B; **corrected from "around 7 MB"**), and since
  mainnet runs at ~0.5–1.5 tx/s the real range is **3–9 MB/day** — the order is right. A
  handful of long-lived attacker connections make that hundreds of megabytes.
  `recvMsgRequestTxs` then does a linear `find` over that sequence *per requested txid*
  (`Outbound.hs:177-180`, with the comment "The window size is expected to be small (currently
  10) so the find is acceptable"), turning a documented O(10) scan into O(|unackedSeq|).
- **Test vector**: blocking `MsgRequestTxIds ack=0 req=1`; collect one txid; then
  `MsgRequestTxIds NonBlocking ack=0 req=65535`. Required for a hardened implementation: the
  guard is evaluated in a width that cannot wrap, and the request is refused with
  `ProtocolErrorRequestedTooManyTxids`.
- **Existing catalogue entry**: sharpens NET-61 (which records that the check uses the *pre-ack*
  outstanding count). The overflow is new.
- **Already bounded by**: NONE.

### ADV-N-24: A rollback past the candidate anchor is a graceful `MsgDone`, not a disconnect — and zero-depth rollbacks are free and unlimited
- **Severity**: VALIDITY
- **Verified**: REFUTED by review 2026-09-07 — part **(a) only**: the other hot mini-protocols do **not** survive — ChainSync,
  BlockFetch and TxSubmission2 are all in the hot bundle and a clean hot-protocol return demotes
  the peer hot to warm, stopping all three. Part **(b)** — zero-depth rollbacks free and
  unrate-limited — is **CONFIRMED**
- **Deviation**: MAY-HARDEN — no verdict changes, but
  rate-limiting zero-depth rollbacks drops peers the reference tolerates. Bound the storage
  they feed (ADV-N-04) instead.
  *(Review 2026-09-07 deleted the clause "tearing down the whole connection costs the peer's
  BlockFetch and TxSubmission too" — it is backwards as a contrast, because the reference
  **already** costs them: see **Behaviour** (a). The lead-in "both available tightenings are
  wrong:" went with it, since only one tightening remains wrong. Bean must reproduce the
  hot→warm demotion, not the survival.)*
- **Threat class**: PROTOCOL-ABUSE / ECLIPSE
- **Reachability class**: **hot-peer-only** — drivable only against a peer *we* promoted to hot, because the
  mechanism sits in one of our initiator-side clients; an arbitrary inbound connection cannot
  reach it
- **Reachable from**: ChainSync `MsgRollBackward`.
- **Behaviour**: two distinct leniencies.
  **(a) REFUTED by review 2026-09-07 — "the mux connection and every other mini-protocol
  survive" is false.** A rollback to a point not on the candidate fragment does terminate the
  ChainSync *mini-protocol* with `RolledBackPastIntersection`, and the **bearer** plus the
  *established* protocols (keep-alive, peer-sharing) do survive. But ChainSync, BlockFetch and
  TxSubmission2 are **all in the hot bundle**
  (`cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:254-278`,
  `WithHot $ [MiniProtocol{… chainSyncProtocol}, {… blockFetchProtocol}, {… txSubmissionProtocol}]`;
  `WithWarm []` at `:301`; `WithEstablished` = keep-alive + peer-sharing at `:304-321`), and a
  **clean return** from a hot protocol drives `peerMonitoringLoop` to demote the peer:
  `Just (WithSomeProtocolTemperature (WithHot MiniProtocolSuccess{})) -> deactivatePeerConnection pch`
  (`ouroboros-network/lib/Ouroboros/Network/PeerSelection/PeerStateActions.hs:744-748`, whose
  own comment reads "A /hot/ protocol terminated, we deactivate the connection and keep
  monitoring /warm/ and /established/ protocols"). `deactivatePeerConnection` then terminates
  the **whole hot bundle** (`:997-1013`:
  `PeerHot -> writeTVar (getControlVar SingHot pchAppHandles) Terminate`,
  `writeTVar (getControlVar SingWarm pchAppHandles) Continue`, tracing `HotToWarm`). So the
  peer is demoted **hot → warm**, which stops BlockFetch and TxSubmission2 as well;
  `RepromoteDelay 180` (`ExitPolicy.hs:31-34`) then governs re-promotion. The in-source
  comment "just disconnect" is **closer to the truth than this sweep allowed**: the peer loses
  all three hot protocols. What it keeps is the TCP connection and the warm/established
  protocols.
  **(b) CONFIRMED.** A rollback of depth zero produces `mOldestRewound = Nothing`, so the
  historicity check never fires — `HistoricityCheck.hs:56-57` states this explicitly, the
  parenthetical "rollbacks of depth zero are hence never historical" being on `:57`
  (**citation corrected from `:56`**) — and `TODO #423 rate-limit switching chains`
  (`Client.hs:534-537`) is unimplemented. Zero-depth rollbacks are free and unrate-limited.
- **Naive-implementation trap**: **corrected by review 2026-09-07.** The reference *already*
  stops the peer's BlockFetch and TxSubmission2 on (a), via the hot → warm demotion, so
  "tearing down the whole connection loses their BlockFetch and TxSubmission service as well"
  is not the contrast it was written as. The only remaining difference between the reference
  and tearing down the connection is the bearer plus keep-alive/peer-sharing, and the 180 s
  repromotion path. The real trap runs the other way: an implementation that **keeps**
  BlockFetch and TxSubmission2 running after a rollback past the anchor diverges from the
  reference, which demotes. An implementation that rate-limits (b) will still drop peers the
  reference tolerates — that half remains a self-inflicted eclipse.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1545-1578`
  (elided; the `Nothing ->` case opens at :1548, the quoted comment ends at :1559, and
  `terminateAfterDrain` is at :1574)
  ```haskell
           in case attemptRollback rollBackPoint (theirFrag, theirHeaderStateHistory) of
                Nothing ->
                  -- ... it rolled back to some point that is not on the
                  -- fragment ... We could never switch to this fork anyway,
                  -- so just disconnect.
                  terminateAfterDrain n $
                    RolledBackPastIntersection rollBackPoint (ourTipFromChain ourFrag) theirTip
  ```
  and `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/ExitPolicy.hs:25-34`
  ```haskell
  returnPolicy NoInitiatorResult = RepromoteDelay 10
  returnPolicy (ChainSyncInitiatorResult result) = case result of
    CSClient.ForkTooDeep _ _ourTip _theirTip -> RepromoteDelay 120
    CSClient.NoMoreIntersection _ourTip _theirTip -> RepromoteDelay 120
    CSClient.RolledBackPastIntersection _ _ourTip _theirTip -> RepromoteDelay 180
  ```
  **Quote note (review 2026-09-07):** the `ExitPolicy.hs:25-34` block above is a **reflow**,
  not verbatim — the source spreads the `RolledBackPastIntersection` case over `:31-34`. By
  contrast the inline pointers in the `Client.hs:1545-1578` evidence (`Nothing ->` at `:1548`,
  the comment ending at `:1559`, `terminateAfterDrain` at `:1574`) are all **exact** — the
  best-cited item in this sweep.
- **Consequence if wrong**: (a) a reimplementation that leaves BlockFetch and TxSubmission2
  running after a rollback past the candidate anchor keeps serving a peer the reference has
  demoted, and will not reproduce the 180 s repromotion gap. (b) is the enabler for ADV-N-04 —
  unlimited free rollbacks are what let one peer keep re-offering equivocated siblings —
  though, as ADV-N-04 now records, the number that actually get **fetched** is capped at two
  preference tiers per elected slot, not unbounded.
- **Test vector**: **(a) replaced by review 2026-09-07.**
  (b) `MsgRollBackward` to the current candidate tip, 100 000 times in a row. Required: no
  disconnect, no historicity error, no rate limit.
  (a) Then `MsgRollBackward` to a point before the candidate anchor. Required: ChainSync ends
  with `MsgDone`; **BlockFetch and TxSubmission2 on the same connection are ALSO stopped**, by
  the hot → warm demotion; keep-alive and peer-sharing continue on the same bearer; and the
  peer is eligible for re-promotion after 180 s. *(The original vector required BlockFetch and
  TxSubmission2 to be "still running". That requirement was wrong — it asserts the refuted
  claim — and is replaced.)*
- **Existing catalogue entry**: sharpens SEL-60.
- **Already bounded by**: for (a), the 180 s repromotion delay. For (b), nothing.

### ADV-N-25: `MsgIntersectFound` need only name a point on our fragment, not one of the points we offered
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the evidence range began three lines early, on an unrelated comment about
  `withTime`
- **Deviation**: MAY-HARDEN — checking the reply against the offered point set is a low-risk
  tightening an honest server never trips, but it is still a divergence from
  `attemptRollback`'s fragment-membership test; make it deliberate and record which side
  Bean took.
- **Threat class**: PROTOCOL-ABUSE
- **Reachability class**: **hot-peer-only** — drivable only against a peer *we* promoted to hot, because the
  mechanism sits in one of our initiator-side clients; an arbitrary inbound connection cannot
  reach it
- **Reachable from**: ChainSync. Reply to `MsgFindIntersect` with any point on our current chain
  fragment other than the ~18 fibonacci-spaced offsets we sent.
- **Behaviour**: the check is `attemptRollback` = `AF.rollback (castPoint p) frag`, which
  accepts any point within the fragment bounds. The in-source comment asserts a stronger
  property than the code enforces.
- **Naive-implementation trap**: an implementation that checks membership in the *offered* set
  (the natural reading of the comment) is stricter than the reference. That is probably safe —
  an honest server has no reason to answer with an unoffered point — but it is a divergence, and
  it should be a deliberate one.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1131-1140`
  (**corrected from `:1128-1140`**; `:1128-1130` is an unrelated comment about `withTime`, and
  the quoted `Nothing ->` case opens at `:1131`)
  ```haskell
            Nothing ->
              -- The @intersection@ is not on our fragment, even
              -- though we sent only points from our fragment to find
              -- an intersection with. The node must have sent us an
              -- invalid intersection point.
              disconnect $
                InvalidIntersection intersection (ourTipFromChain ourFrag) theirTip
  ```
  Contrast the CSJ path, which *is* exact: `Client.hs:1324-1336`, `pt == dynamoTipPt` else
  `throwIO InvalidJumpResponse`.
- **Consequence if wrong**: minimal on its own — the peer must already know a hash on our chain,
  so it gains at most a differently-anchored candidate. Report it because the comment misleads.
- **Test vector**: offer 18 points; reply `MsgIntersectFound` with a 19th point that lies on our
  fragment. Required (reference): accepted. Required (hardened, if you choose to diverge):
  `InvalidIntersection`. Pick one and document it.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: fragment membership.

### ADV-N-26: `CandidateTooSparse` disconnects an honest peer whose chain has a slot gap larger than a forecast window
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — `checkPreferTheirsOverOurs` / `CandidateTooSparse` and the removal TODO
  verified at `Client.hs:1832-1833, 1841`
- **Deviation**: MAY-HARDEN — a ChainSync disconnect decision, not a verdict; but the
  reference check is already over-tight and upstream-marked for removal, so reproduce it as
  pinned and invent no sparseness rule of Bean's own.
- **Threat class**: PROTOCOL-ABUSE (self-inflicted eclipse)
- **Reachability class**: **hot-peer-only** — drivable only against a peer *we* promoted to hot, because the
  mechanism sits in one of our initiator-side clients; an arbitrary inbound connection cannot
  reach it
- **Reachable from**: any peer whose chain legitimately contains a long empty-slot run — and,
  adversarially, a peer that positions itself so that we block at the horizon.
- **Behaviour**: when the client blocks at the forecast horizon it additionally requires the
  peer's fragment to be preferable to our selection, and throws `CandidateTooSparse` otherwise.
  The code flags its own cost and the check is marked for removal.
- **Naive-implementation trap**: this is one to *not* implement eagerly. A reimplementation that
  invents its own sparseness rule will disconnect peers the Haskell keeps, or vice versa.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1830-1841`
  ```haskell
    -- In particular, this means that we will disconnect from peers who offer us
    -- a chain containing a slot gap larger than a forecast window.
    ...
    -- TODO: remove this entire check, see https://github.com/tweag/cardano-peras/issues/64
  ```
- **Consequence if wrong**: losing honest peers, which is an eclipse the attacker did not have
  to pay for.
- **Test vector**: serve a valid chain with a 4 000-slot empty gap while our selection is
  behind. Required: reproduce the reference decision exactly, whichever it is at the pinned
  version.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: n/a — this *is* the bound, and it is over-tight.

### ADV-N-27: Byron relaxes both the block-number and the slot-number monotonicity rules, so duplicate-looking headers must be accepted
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — the Byron `expectedNextBlockNo` / `minimumNextSlotNo` overrides and the
  `prevBlockNo` EBB caveat are all exact
- **Deviation**: MUST-INHERIT — this is header validation: an EBB shares its predecessor's
  block number and its successor shares the EBB's slot, so strict monotonicity rejects real
  mainnet blocks and Bean cannot sync from genesis at all.
- **Threat class**: PROTOCOL-ABUSE (self-inflicted eclipse)
- **Reachability class**: unclassified — the review did not place this finding in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: replaying the Byron portion of the chain during bulk sync.
- **Behaviour**: the default `expectedNextBlockNo = succ` and `minimumNextSlotNo = succ`
  (`HeaderValidation.hs:324, 342`) are overridden for Byron: an EBB shares its block number with
  its predecessor, and a regular block following an EBB shares the EBB's slot.
- **Naive-implementation trap**: an implementation that hard-codes "strictly increasing slot,
  block number exactly +1" cannot sync mainnet from genesis at all. This is a hard bulk-sync
  blocker, not a subtle divergence.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/HeaderValidation.hs:43-52` — the
  `(IsNotEBB, IsEBB) -> b` and `(IsEBB, IsNotEBB) -> s` cases.
- **Consequence if wrong**: cannot sync. Also worth noting alongside: `prevBlockNo` in
  `Storage/ChainDB/Impl/Paths.hs:349-362` carries an in-code caveat that consecutive EBBs make
  its prediction *silently wrong* rather than throwing.
- **Test vector**: replay Byron blocks around any epoch boundary. Required: EBB and its
  successor are both accepted.
- **Existing catalogue entry**: sharpens SEL-21 and SEL-22.
- **Already bounded by**: n/a.

### ADV-N-28: Diffusion pipelining deliberately forgives an invalid block at the candidate tip
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — `ClientInterface.hs:216-224` exact, including the surrounding TODO at
  `:209-215`
- **Deviation**: MAY-HARDEN — peer punishment, not block validity: the invalid block is
  rejected either way, but disconnecting on an invalid *tip* drops honest peers on every
  contested slot, which is exactly what pipelining forgiveness exists to prevent.
- **Threat class**: PROTOCOL-ABUSE
- **Reachability class**: **ChainSync-then-BlockFetch** — reached only by a peer that first gets a header
  accepted on ChainSync and then answers the fetch it provokes
- **Reachable from**: BlockFetch delivering one ledger-invalid block whose *parent* is valid,
  with `DiffusionPipeliningOn` (the Cardano default).
- **Behaviour**: `InvalidBlockPunishment.branch` disconnects unconditionally for an invalid
  *prefix* but, when pipelining is on, applies `pipeliningPunishment` for the block itself,
  which forgives it if it is better than the previous invalid block from that peer. Symmetrically
  `invalidBlockRejector` skips the candidate tip and `checkKnownInvalid` only scrutinises
  `headerPrevHash`.
- **Naive-implementation trap**: an implementation that disconnects on any invalid block will
  drop honest peers that pipelined a block whose validity they had not yet confirmed — this is
  exactly what diffusion pipelining is for. Getting this wrong costs peers during every
  contested slot.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/BlockFetch/ClientInterface.hs:216-224`
  ```haskell
        let punishment = InvalidBlockPunishment.branch $ \case
              -- invalid parents always cause a disconnect
              InvalidBlockPunishment.BlockPrefix -> disconnect
              -- when pipelining, we forgive an invalid block itself if it's
              -- better than the previous invalid block this peer delivered
              InvalidBlockPunishment.BlockItself -> case enabledPipelining of
                DiffusionPipeliningOff -> disconnect
                DiffusionPipeliningOn -> pipeliningPunishment bcfg (getHeader blk) disconnect
  ```
- **Consequence if wrong**: peer loss under normal operation, or (in the other direction)
  tolerating an attacker that feeds a stream of invalid tips. The upstream TODO at
  `ClientInterface.hs:209-215` acknowledges the residual.
- **Test vector**: deliver one invalid block at the tip whose parent is valid, twice, the second
  strictly better by the tiebreaker. Required: not disconnected.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: `pipeliningPunishment`'s "better than the previous" rule.

### ADV-N-29: The handshake holds an unauthenticated connection for 20 s in query mode, and the node-to-client handshake has no time limit at all
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-07 — `handshake_QUERY_SHUTDOWN_DELAY = 20`, `noTimeLimitsHandshake` for NTC and
  `maxTransmissionUnit = 4 * 1440` are all exact
- **Deviation**: MAY-HARDEN — handshake timeouts are peer handling: shorten the 20 s query
  hold freely, but do not put the node-to-node limit on the node-to-client handshake, which
  breaks slow local clients.
- **Threat class**: PROTOCOL-ABUSE
- **Reachability class**: **inbound-reachable** — drivable by any inbound connection (the responder starts on
  demand, so the remote peer chooses)
- **Reachable from**: `MsgProposeVersions` with `query = true`, then silence.
- **Behaviour**: after answering `MsgQueryReply` the server holds the connection for
  `handshake_QUERY_SHUTDOWN_DELAY = 20` s
  (`framework/lib/Ouroboros/Network/Protocol/Handshake.hs:282-283`, used at
  `ConnectionHandler.hs:456-457`). Node-to-node uses `timeLimitsHandshake` (`shortWait = 10` s
  per state); node-to-client uses `noTimeLimitsHandshake`
  (`cardano-diffusion/lib/Cardano/Network/NodeToClient.hs:244, 293`).
- **Naive-implementation trap**: implementing the NTC handshake with the NTN time limit will
  break slow local clients; implementing NTN without it leaves an unauthenticated hold.
- **Evidence**: as cited. Handshake byte limit is `maxTransmissionUnit = 4 * 1440 = 5760` for
  both states (`framework/lib/Ouroboros/Network/Protocol/Handshake/Codec.hs:51-65`).
- **Consequence if wrong**: 20 s × one inbound slot per query, plus the 60 s TIME-WAIT. Combined
  with ADV-N-18 this is the cheapest way to hold the inbound table. That peer is otherwise
  harmless.
- **Test vector**: `query = true` handshake, read the reply, then hold the socket. Required: the
  connection is closed at 20 s.
- **Existing catalogue entry**: sharpens NET-15 and NET-53.
- **Already bounded by**: the 20 s delay and the 512-connection limit.

### ADV-N-30: Node-to-client mini-protocols have a ~4 GiB mux ingress queue
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — `maximumIngressQueue = 0xffffffff` exact, and correctly labelled as outside
  the remote-peer threat model
- **Deviation**: MAY-HARDEN — a sizing constant on a trusted local socket: choose a bound a
  JVM can survive rather than copying `0xffffffff` into a 4 GiB per-protocol buffer.
- **Threat class**: EXHAUSTION
- **Reachability class**: unclassified — the review did not place this finding in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: anything that can open the local node socket. Out of the "hostile remote
  peer" threat model, but in scope for a reimplementation's sizing decisions.
- **Behaviour**: `maximumIngressQueue = 0xffffffff` (0x7fffffff on wasm32) for
  local-chain-sync, local-tx-submission, local-state-query and local-tx-monitor.
- **Naive-implementation trap**: copying this constant into a Java implementation gives a
  4 GiB per-protocol buffer bound; a JVM will OOM long before reaching it, and the OOM will not
  be confined to the connection.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/cardano-diffusion/lib/Cardano/Network/NodeToClient.hs:192-200`
  ```haskell
  maximumMiniProtocolLimits =
      MiniProtocolLimits {
        maximumIngressQueue = 0xffffffff
      }
  ```
- **Consequence if wrong**: the local socket is a trusted interface, so this is a sizing note,
  not an attack. Stated so it is not copied blindly.
- **Test vector**: n/a.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: local socket permissions.

---

## From the review's gap analysis — ADV-N-31 … ADV-N-40

These ten entries come from the 2026-09-07 review's gap analysis (its gaps G1 … G10), not from
the original sweep. **They have not themselves been swept.** Each says plainly what is verified
(the cited code) and what is not (the attack, where one is even claimed). Two of them —
ADV-N-39 and ADV-N-40 — are gaps about this document's own method and coverage rather than
behaviours of the reference, and say so.

### ADV-N-31: Header validation does the expensive signature work before the cheapest rejecting check
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 1)
- **Deviation**: MECHANISM-FREE — every reachable input reaches the same verdict whatever the
  order, so Bean MAY check stake-distribution membership first and skip the signature work
  entirely; it should record that it deliberately did, because the *tracing* and the cost profile
  then differ from the reference even though the verdict does not.
- **Threat class**: EXHAUSTION
- **Reachability class**: unclassified — the review did not place this entry in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: ChainSync `MsgRollForward` carrying a header signed by a self-generated,
  zero-stake issuer. It costs the attacker one keypair and one header.
- **Behaviour**: `validateKESSignature` runs **before** `validateVRFSignature`
  (`ouroboros-consensus-protocol/.../Protocol/Praos.hs:487-494`, with the in-source ordering
  comment "First, we check the KES signature … Then we examing the VRF proof"). Inside it, the
  opcert DSIGN verify and the KES verify run at `:643-646`
  (`DSIGN.verifySignedDSIGN () vkcold (OCert.ocertToSignable oc) tau ?!: InvalidSignatureOCERT`,
  then `KES.verifySignedKES () vk_hot t (Views.hvSigned b) (Views.hvSignature b)`) **before** the
  `currentIssueNo` lookup at `:648-650` throws `NoCounterForKeyHashOCERT hk`. `currentIssueNo`
  (`:664-671`) returns `Nothing` when the issuer is in neither `praosStateOCertCounters` nor the
  stake distribution. So a header from an unknown, zero-stake issuer costs a full Ed25519 opcert
  verify **plus** a full Sum6KES verify before the cheapest available check rejects it.
- **Naive-implementation trap**: reordering is safe on verdicts — that is what makes this
  MECHANISM-FREE — but an implementation that reorders and then reports a *different* error
  diverges in tracing and in peer punishment, and one that assumes the reference rejects such
  headers cheaply will mis-budget its header-validation cost.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:487-494`, `:643-653`, `:664-671`
- **Consequence if wrong**: **this is not a DoS and must not be reported as one.** The
  amplification is ~1× — one signature verify per header — and one bad header ends the
  connection. It is an ordering fact worth recording, and the reason it is recorded is that the
  ordering is *free to change*.
- **Test vector**: n/a as an attack. As a conformance item: a header whose issuer is absent from
  both `praosStateOCertCounters` and the stake distribution must be rejected with
  `NoCounterForKeyHashOCERT` — in whatever order the implementation checks — and the peer dropped.
- **Existing catalogue entry**: NONE records the *order* of these checks.
- **Already bounded by**: one header per connection; the peer is dropped on the first failure.

### ADV-N-32: Mempool revalidation is capped at `syncDeltaCap = 256` over `syncMaxIters = 8`, and the bulk of it runs off the state lock
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 2) — Deviation label assigned by the
  applier to keep the bullet set complete, not by the deviation pass
- **Deviation**: MAY-HARDEN — revalidation scheduling is local mempool policy and the two caps are
  sizing constants Bean may change; but the off-lock / on-lock split is the design property that
  keeps ADV-N-12 from being far worse, so reproduce *that*.
- **Threat class**: EXHAUSTION
- **Reachability class**: unclassified — the review did not place this entry in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: indirectly — any ledger-state change, i.e. any peer that gets us to switch
  chains. Not driven by a message of its own.
- **Behaviour**: `syncDeltaCap :: Int = 256` (`Mempool/Update.hs:515-516`) and
  `syncMaxIters :: Int = 8` (`:522-523`). `implSyncWithLedger` (`:526-594`) does the bulk
  revalidation **off** the mempool state lock, and takes the lock only for a residual bounded by
  `syncDeltaCap`, for at most `syncMaxIters` iterations.
- **Naive-implementation trap**: an implementation that revalidates the whole mempool *under* the
  state lock turns every chain switch into a lock hold proportional to mempool size — and makes
  ADV-N-12 materially worse than it is in the reference. One that picks different caps gets a
  different residual and a different worst-case hold.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:510-523`, `:526-594`
- **Consequence if wrong**: not an attack in itself. This is the bound that keeps the mempool lock
  hold bounded across a chain switch, and it is exactly the pair of sizing constants a
  reimplementer gets wrong.
- **Test vector**: **not yet swept.** What would settle it: measure the lock hold across a chain
  switch with a full mempool, at the reference caps and at Bean's.
- **Existing catalogue entry**: sharpens the MEM-* revalidation entries; none records these two
  constants or the off-lock split.
- **Already bounded by**: `syncDeltaCap = 256` and `syncMaxIters = 8` themselves.

### ADV-N-33: The mempool capacity rule is never stated, although it is what caps the storage side of ADV-N-12
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 3) — Deviation label assigned by the
  applier to keep the bullet set complete, not by the deviation pass
- **Deviation**: MAY-HARDEN — mempool capacity is local admission policy and no verdict turns on
  it; but the reference's rule ("assume all transactions will be in the next block") decides
  mempool fullness, and a different rule changes which transactions Bean forwards and forges.
- **Threat class**: EXHAUSTION
- **Reachability class**: unclassified — the review did not place this entry in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: TxSubmission2 — the same surface as ADV-N-12.
- **Behaviour**: `isCapacity = computeMempoolCapacity cfg st capacityOverride`
  (`Mempool/Impl/Common.hs:223`), documented at `:160-171`: "The mempool is assuming /all/ its
  transactions will be in the next block". That is the bound that caps the *storage* side of
  ADV-N-12; ADV-N-12's "Already bounded by" did not name it, and now does.
- **Naive-implementation trap**: an implementation that sizes the mempool by a byte budget of its
  own choosing, rather than by the next block's capacity as computed from the current ledger
  state, will accept and forward a different set of transactions than the reference.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:223`, `:160-171`
- **Consequence if wrong**: a mempool that is fuller or emptier than the reference's on the same
  input, which changes propagation and forging behaviour without any invalid data anywhere.
- **Test vector**: **not yet swept.** What would settle it: fill the mempool to the reference's
  computed capacity and assert the first rejection lands on the same transaction.
- **Existing catalogue entry**: sharpens MEM-*; the rule itself is not recorded in this sweep.
- **Already bounded by**: the capacity computation itself.

### ADV-N-34: The LedgerDB table read runs inside the mempool state lock and outside the validation timeout
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 4) — Deviation label assigned by the
  applier to keep the bullet set complete, not by the deviation pass
- **Deviation**: MAY-HARDEN — mempool internals are local policy, so moving the read outside the
  state lock and inside the validation deadline is free; the reference's placement is not a
  behaviour to inherit.
- **Threat class**: EXHAUSTION
- **Reachability class**: unclassified — the review did not classify this entry, though it shares
  ADV-N-12's surface, which the review classified as inbound-reachable (see ADV-N-39)
- **Reachable from**: TxSubmission2, inbound/responder side — a transaction naming many distinct
  `TxIn`s.
- **Behaviour**: `Mempool/Update.hs:204-243`. `eRes <- withTMVarAnd istate additionalCheck $ …`
  (`:204`) takes the mempool state lock. `frkr <- readMVar forker` (`:236`) and
  `tbs <- roforkerReadTables frkr (getTransactionKeySets tx)` (`:237`) run while holding it. Only
  then, at `:238`, is `before <- getMonotonicTime` taken — and `before` is the clock from which
  **both** `mempoolTimeoutSoft` and `mempoolTimeoutHard` are measured (`:239-242`). The table read
  is therefore under the lock and **untimed**. With `maxTxSize = 16384` a transaction can name on
  the order of a few hundred distinct `TxIn`s, each a point read against the LedgerDB backend.
- **Naive-implementation trap**: an implementation that performs its UTxO lookup outside the lock
  is **safer** than the reference and diverges from it only in timing; one that copies the
  placement inherits an untimed lock hold that its own deadline does not cover.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:204-243`
- **Consequence if wrong**: an unbounded-by-the-deadline lock hold proportional to the number of
  distinct inputs. **UNVERIFIABLE from source** whether that is material: it depends on the
  backend (`mainnet-config.json` sets `"LedgerDB": {"Backend": "V2InMemory"}`, which is fast; an
  on-disk backend is not). This is the buildable half of ADV-N-12 and is why that finding keeps
  its VALIDITY severity after its 1.2 s premise was withdrawn.
- **Test vector**: **not yet swept.** What would settle it: measure `roforkerReadTables` latency
  against input count on the `V2InMemory` and the on-disk backend.
- **Existing catalogue entry**: sharpens MEM-12/MEM-13; see ADV-N-12.
- **Already bounded by**: `maxTxSize = 16384` on the number of inputs a single transaction can
  name. Nothing bounds the read's duration.

### ADV-N-35: Peras / ObjectDiffusion is excluded, and the exclusion silently narrows ADV-N-01/02/03
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 5) — Deviation label assigned by the
  applier to keep the bullet set complete, not by the deviation pass
- **Deviation**: MUST-INHERIT — chain selection is the acceptance set at this altitude, and in
  this tree it is **two** relations, not one; an implementation that reproduces only the
  empty-snapshot branch will diverge the moment a Peras weight snapshot is non-empty.
- **Threat class**: DIVERGENCE
- **Reachability class**: unclassified — the review did not place this entry in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: the ObjectDiffusion mini-protocols, which this sweep did not read at all.
- **Behaviour**: the tree carries
  `ouroboros-consensus/.../MiniProtocol/ObjectDiffusion/{Inbound,Outbound,PerasCert,PerasVote}.hs`,
  `Storage/PerasCertDB/`, `Storage/PerasVoteDB/` and `Peras/`, and `cardano-diffusion` exports
  `perasCertDiffusionProtocolLimits` / `perasVoteDiffusionProtocolLimits`
  (`cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:25-26, 455+`). Chain selection is
  correspondingly two relations — `Util/AnchoredFragment.hs:114-149`: at `:116`
  `| isEmptyPerasWeightSnapshot weights =` leads to the `compare (selectView …) (selectView …)`
  at `:138-140` that ADV-N-01/02/03 analyse; at `:143` the `| otherwise =` branch runs
  `AF.intersect frag1 frag2` and compares
  `weightedSelectView cfg weights oursSuffix` against `weightedSelectView cfg weights candSuffix`
  (`:147-148`) — a **different relation over the suffixes**, not over the tips.
- **Naive-implementation trap**: implementing only the tip comparison is correct **today** and
  wrong the moment Peras is enabled. `cardano-node/src/Cardano/Node/Configuration/POM.hs` contains
  no Peras configuration at all (grepping it for `Peras` returns nothing), so the empty-snapshot
  branch is the live one on mainnet — but that is a caveat that has to survive into the
  conclusion, which is why ADV-N-01, ADV-N-02 and ADV-N-03 now carry it in their
  "Consequence if wrong" and not only in their "Behaviour".
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/AnchoredFragment.hs:114-149`
- **Consequence if wrong**: if Bean targets this tree, the ObjectDiffusion mini-protocols are
  **unreviewed attack surface** and the weighted chain-order relation is unimplemented. Neither
  is a claim that an attack exists — it is a claim that nobody looked.
- **Test vector**: **not yet swept.** What would settle it: a sweep of the ObjectDiffusion
  inbound/outbound protocols on the same terms as ADV-N-05 … ADV-N-30, and a differential test of
  the two `compareAnchoredFragments` branches.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: on mainnet today, by Peras being unconfigured — which is a deployment
  fact, not a code bound.

### ADV-N-36: A second peer-adjacent path from `FsError` to `ShutdownNode`, via `ChainDbFailure`'s `LgrDbFailure`
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 6) — Deviation label assigned by the
  applier to keep the bullet set complete, not by the deviation pass
- **Deviation**: MAY-HARDEN — error classification touches no verdict, so map a peer-thread
  storage failure onto close-the-connection rather than the reference's node-fatal path; diverge
  deliberately and trace it, exactly as ADV-N-06 says.
- **Threat class**: EXHAUSTION / CRASH
- **Reachability class**: unclassified — the review did not place this entry in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: the same construction as ADV-N-06 — resource exhaustion that makes a
  storage operation in a peer-driven thread fail.
- **Behaviour**: the ledger DB wraps a file-system error as `ChainDbFailure`'s
  `LgrDbFailure FsError` (`Storage/ChainDB/API.hs:954-956`, "the ledger DB threw a file-system
  error"), and the consensus rethrow policy maps **every** `ChainDbFailure` to `shutdownNode`
  (`RethrowPolicy.hs:65`,
  `mkRethrowPolicy (\_ctx (_ :: ChainDbFailure blk) -> shutdownNode)`). That is a *second* route,
  independent of the direct `FsError` mapping at `:78` that ADV-N-06 records.
- **Naive-implementation trap**: an implementation that hardens only the direct storage-error path
  and leaves a wrapped one node-fatal has closed one of two doors. Enumerate the wrappers, not
  just the leaf exception type.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/API.hs:954-956`
  and `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/RethrowPolicy.hs:65`
- **Consequence if wrong**: this is why the sweep's summary claim "nothing a ChainSync, BlockFetch
  or TxSubmission peer can send reaches `ShutdownNode`" had to be restated with scope. The claim
  holds for the exception types the sweep enumerated; it does not hold for storage-layer
  exceptions provoked by resource exhaustion, which reach `shutdownNode` by two routes.
- **Test vector**: **not yet swept.** What would settle it: the ADV-N-06 construction, driven
  until a *LedgerDB* operation rather than an ImmutableDB one is the first to fail.
- **Existing catalogue entry**: NONE; extends ADV-N-06.
- **Already bounded by**: the same deployment-dependent `RLIMIT_NOFILE` budget as ADV-N-06.

### ADV-N-37: `maxInFlightReqsPerPeer` is the per-peer BlockFetch bound and is never stated
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 7) — Deviation label assigned by the
  applier to keep the bullet set complete, not by the deviation pass
- **Deviation**: MAY-HARDEN — a per-peer in-flight request cap is peer handling and changes no
  verdict; it is a sizing constant to reproduce, not a rule to inherit.
- **Threat class**: EXHAUSTION
- **Reachability class**: unclassified — the review did not place this entry in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: BlockFetch — it is the bound on the accumulation ADV-N-08 describes.
- **Behaviour**: `maxInFlightReqsPerPeer :: Word` is declared in the fetch decision policy with
  the in-source annotation "A protocol constant."
  (`ouroboros-network/lib/Ouroboros/Network/BlockFetch/Decision.hs:59`) and is enforced by the
  guard at `:1087-1089`.
- **Naive-implementation trap**: an implementation without this cap lets one peer accumulate
  outstanding fetch requests without limit, which is the accumulation ADV-N-08's drip-feed relies
  on; one that sets it differently gets a different worst case.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/ouroboros-network/lib/Ouroboros/Network/BlockFetch/Decision.hs:59`, `:1087-1089`
- **Consequence if wrong**: a per-peer bound missing from ADV-N-08's "Already bounded by" (now
  added there). Not an attack of its own.
- **Test vector**: **not yet swept.** What would settle it: drive a peer past the cap and assert
  no further request is issued until one is retired.
- **Existing catalogue entry**: sharpens NET-26; the constant is not recorded in this sweep.
- **Already bounded by**: itself.

### ADV-N-38: The `k` bound on the ChainSync intersection, and `ForkTooDeep`, are never covered
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 8) — Deviation label assigned by the
  applier to keep the bullet set complete, not by the deviation pass
- **Deviation**: MAY-HARDEN — which points we offer and when we give up on a peer is peer
  handling; but offering a set that does not span the last `k` blocks of our chain loses
  intersections the reference finds, which is a self-inflicted eclipse.
- **Threat class**: PROTOCOL-ABUSE
- **Reachability class**: unclassified — the review did not place this entry in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: ChainSync — any peer whose chain forks more than `k` back.
- **Behaviour**: the offered point set is bounded by `k`, with the reasoning in source
  (`MiniProtocol/ChainSync/Client.hs:1053-1061`: "if an intersection is found for one of these
  points, it was an intersection within the last @k@ blocks of our current chain. If not, we could
  never switch to this candidate chain anyway", with `maxOffset = fromIntegral (AF.length ourFrag)`
  at `:1056` and `offsets = mkOffsets k maxOffset` at `:1058`), `mkOffsets` at `:2039-2043`, and
  the failure at `:874` raising `ForkTooDeep`, which the exit policy answers with
  `RepromoteDelay 120` (`ExitPolicy.hs:29`).
- **Naive-implementation trap**: an implementation that offers a fixed number of points regardless
  of its own fragment length, or that treats `ForkTooDeep` as a protocol violation rather than a
  timed demotion, will drop or fail to re-promote peers the reference keeps.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1053-1061`, `:2039-2043`, `:874`
  and `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/ExitPolicy.hs:29`
- **Consequence if wrong**: the sweep covers the forecast horizon (ADV-N-10) and the rollback
  (ADV-N-24) but never the `k` bound on the intersection, which is the third bound of the same
  family and the one that decides whether a peer is reachable at all.
- **Test vector**: **not yet swept.** What would settle it: a peer whose chain forks `k+1` blocks
  back must produce `ForkTooDeep` and a 120 s repromotion delay, not a disconnect-and-forget.
- **Existing catalogue entry**: sharpens SEL-16 (which covers `k` on the selection).
- **Already bounded by**: `k` itself.

### ADV-N-39: This sweep does not distinguish inbound-reachable from hot-peer-reachable
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 9)
- **Deviation**: n/a — this entry records a **method gap in this document's own threat model**,
  not a behaviour of the reference. There is nothing to inherit, harden or leave free; there is a
  distinction to draw and then to keep drawing.
- **Threat class**: n/a — method gap
- **Reachability class**: n/a — this entry *is* the reachability classification
- **Reachable from**: n/a.
- **Behaviour**: "reachable by a peer" is not one property. Responders start on demand, so for
  some findings the **remote** chooses to open the protocol and any inbound connection can drive
  the mechanism. For others the mechanism lives in one of *our* initiator-side clients, and only a
  peer we have already promoted to hot can drive it — which costs the attacker a topology entry, a
  ledger-peer slot, or propagation via peer sharing. The classification the review applied, now
  carried on every finding as a `Reachability class` bullet:
  **inbound-reachable** — ADV-N-05, 12, 14, 15, 18, 19, 20, 29;
  **hot-peer-only** — ADV-N-09, 10, 11, 23, 24, 25, 26;
  **ChainSync-then-BlockFetch** — ADV-N-04, 07, 08, 13, 17, 28.
  Findings the review did not classify carry `unclassified`.
- **Naive-implementation trap**: n/a — this is a documentation property, not a code one. The
  practical cost of not drawing the distinction is that a hot-peer-only finding reads as if any
  attacker could drive it, which over-states it (ADV-N-23 was over-stated in exactly this way).
- **Evidence**: none — this entry is a statement about this document, not about the reference
  tree. The per-finding evidence is in the findings themselves.
- **Consequence if wrong**: severity inflation. A finding an attacker can only reach after we
  choose to promote it is not the same class of risk as one any stranger can reach by connecting.
- **Test vector**: n/a — the requirement is that every finding carries the classification, which
  is now enforced by the `Reachability class` bullet being present on all of them.
- **Existing catalogue entry**: NONE.
- **Already bounded by**: n/a.

### ADV-N-40: Advisory-versus-enforced limits are only half covered — a named gap, not a finding
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 10) — Deviation label assigned by the
  applier to keep the bullet set complete, not by the deviation pass
- **Deviation**: MAY-HARDEN — ingress-queue sizing is local resource policy; but whether a limit
  is *enforced on the wire* or merely *used to size a buffer* is a behaviour, and getting that
  backwards either drops conformant peers or leaves a buffer unbounded.
- **Threat class**: EXHAUSTION
- **Reachability class**: unclassified — the review did not place this entry in the
  inbound / hot-peer / ChainSync-then-BlockFetch taxonomy (see ADV-N-39)
- **Reachable from**: unknown — that is the gap.
- **Behaviour**: this sweep covers two members of the "advertised limit that may or may not be
  enforced" class: the SDU size in ADV-N-14 and the block size in ADV-N-07. Three more appear in
  ingress-queue **sizing formulas** — used to *compute* a bound rather than to *enforce* one —
  and were not checked: `chainSyncPipeliningHighMark`, `blockFetchPipeliningMax` and
  `perasCertDiffusionMaxObjectsUnacknowledged`
  (`cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:338-345`, `:348-368`, `:455+`).
- **Naive-implementation trap**: assuming a constant that appears in a sizing formula is also
  checked on ingress. ADV-N-14 is the worked example of that assumption being false for the SDU
  size; whether it is false for these three is **unchecked**.
- **Evidence**: `/nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76/cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:338-345`, `:348-368`
- **Consequence if wrong**: **unknown, and deliberately left unknown.** The reviewer did not
  verify whether each of the three is separately enforced on the wire, so this is a **named gap,
  not a finding**, and it is written that way: nothing here claims an attack exists.
- **Test vector**: **not yet swept.** What would settle it: for each of the three constants, send
  a message that exceeds it and record whether the peer is refused at the protocol layer, at the
  ingress queue, or not at all.
- **Existing catalogue entry**: sharpens NET-03/NET-06 in kind; not covered.
- **Already bounded by**: the per-protocol `maximumIngressQueue`, in the same after-the-fact way
  as ADV-N-14.

---

## Summary

Counted by the finding's **primary** class (the first one named in its header); secondary
classes are listed separately below the table. **40 findings, ADV-N-01 … ADV-N-40** — the
original sweep's ADV-N-01 … ADV-N-30, plus ADV-N-31 … ADV-N-40 added from the 2026-09-07
review's gap analysis and **not yet swept**.

| Threat class | Primary | IDs |
|---|---:|---|
| DIVERGENCE | 5 | ADV-N-01, 02, 03, 04, 35 |
| EXHAUSTION | 22 | ADV-N-05, 06, 07, 08, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 30, 31, 32, 33, 34, 36, 37, 40 |
| CRASH | 3 | ADV-N-20, 21, 22 |
| PROTOCOL-ABUSE | 8 | ADV-N-23, 24, 25, 26, 27, 28, 29, 38 |
| ECLIPSE | 1 | ADV-N-09 |
| n/a (method gap) | 1 | ADV-N-39 |

ADV-N-04's primary class was **DIVERGENCE / EXHAUSTION** and is now **DIVERGENCE** only: the
review established that its exhaustion half is not reachable attack surface.

Secondary classes: EXHAUSTION also in 22, 23; CRASH also in 06 and 36; ECLIPSE also in 08, 11,
24, and — as *self-inflicted* eclipse, i.e. a strict implementation dropping honest peers — in
04, 09, 26, 27, 28.

By severity: **2 CONSENSUS-CRITICAL, 18 VALIDITY, 12 INTEROP, 8 COSMETIC** across all 40. The
original 30 were 2 / 15 / 9 / 4; the ten gap entries add 3 VALIDITY (34, 35, 36), 3 INTEROP
(33, 38, 40) and 4 COSMETIC (31, 32, 37, 39).

Review verdicts across the original ADV-N-01 … ADV-N-30: **16 CONFIRMED** (01, 02, 05, 06, 13,
14, 16, 18, 19, 20, 21, 26, 27, 28, 29, 30), **10 CORRECTED** (03, 07, 08, 10, 11, 15, 17, 22,
23, 25), **3 OVERSTATED** (04, 09, 12) and **1 REFUTED** (24, part (a) only — part (b) is
confirmed).

Genuinely reachable today, with the mechanism verified end to end in source: ADV-N-01, 02, 03,
04, 05, 07, 08, 09, 10, 11, 12, 13, 14, 15, 16, 18, 19, 20, 23, 24, 25, 26, 27, 28, 29 — 25 of
30. Reachability is qualified for ADV-N-06 (depends on the deployment's `RLIMIT_NOFILE`),
ADV-N-17 (marked **UNVERIFIED**; the missing limit is verified, the practical construction is
not), ADV-N-21 (Genesis mode only, off by default), ADV-N-22 (needs another bug to trigger it)
and ADV-N-30 (local socket, outside the remote-peer model). The review added four further
qualifications: **ADV-N-04** is reachable as a *divergence* trap but **not** as exhaustion —
the sibling flood is filtered before it reaches storage; **ADV-N-09** additionally requires the
attacker to hold the single `nPreferedPeers` (best-`PeerGSV`) slot; **ADV-N-12**'s 1.2 s
premise is not buildable, and what remains reachable is the untimed LedgerDB read under the
mempool lock plus the absent validation-rate limit; **ADV-N-23** runs only against a peer we
promoted to hot. ADV-N-31 … ADV-N-40 are gap entries and are **not yet swept**, so none of
them is claimed as reachable here.

**Reachability classes.** The sweep as written did not distinguish what an arbitrary inbound
connection can drive from what only a hot peer can; the review's classification is now carried
on every finding and recorded as a method gap in ADV-N-39. Drivable by **any inbound
connection**: ADV-N-05, 12, 14, 15, 18, 19, 20, 29. Drivable only against a peer **we promoted
to hot**: ADV-N-09, 10, 11, 23, 24, 25, 26. Reachable via **ChainSync then BlockFetch**:
ADV-N-04, 07, 08, 13, 17, 28. The rest are unclassified.

**How much of this is genuinely exploitable.** Most of it is not, and it is worth saying so
plainly. The great majority of protocol misbehaviour in this stack ends the same way: the
offending peer's connection is torn down, every other connection and the node itself keep
running, and the attacker has spent a TCP connection and a handshake to achieve nothing. The
consensus rethrow policy is the reason — every `ChainSyncClientException`, every
`BlockFetchProtocolFailure`, every `TxSubmissionProtocolError`, every `ProtocolLimitFailure`,
every `DecoderFailure`, and (via `mempty = ShutdownPeer`) every unclassified `ErrorCall` maps to
`ShutdownPeer`. **Restated with its scope by the review 2026-09-07:** *no exception type raised
by protocol-message handling itself maps to `ShutdownNode`* — **but storage-layer exceptions
provoked by resource exhaustion do.** The sweep's original flat claim, "nothing a ChainSync,
BlockFetch or TxSubmission peer can send reaches `ShutdownNode`", was a **bounded negative**:
it holds for the exception types enumerated above, and not beyond them. An `FsError` reaches
`shutdownNode` by **two** routes — `RethrowPolicy.hs:65` via `ChainDbFailure`'s
`LgrDbFailure FsError` (`Storage/ChainDB/API.hs:954-956`), and `RethrowPolicy.hs:78` directly —
and ADV-N-06's whole point is that file-descriptor exhaustion manufactures an `FsError` from
the network. See ADV-N-36. ADV-N-20, ADV-N-21, ADV-N-22 and ADV-N-29 do belong in the
confine-it bucket: report them so a Java implementation confines the same failures, not because
they are dangerous in the reference. ADV-N-06 and ADV-N-36 are the exceptions worth watching.

Three things are genuinely different in kind.

The first is **ADV-N-01/02/03**, the chain-order findings. These are not resource problems; they
are correctness problems, they are free for the attacker, they require no invalid data, and
nothing in the stack detects or punishes them. The Conway tiebreaker is deliberately
non-transitive, chain selection is a fold over arrival order rather than a maximum over a set,
the sort key and the admission filter are different relations, and restart is not a fixed point.
An attacker with one elected slot triple gets one attacker-chosen bit of chain identity per
victim. A reimplementation that models selection as "keep candidates, sort, take the best" —
the obvious design — will diverge from the Haskell node on exactly these inputs, and will
additionally crash in Java's TimSort, which validates comparator transitivity at runtime.

The second is **ADV-N-05**, the unbounded `MsgFindIntersect` point list. This one has a real
amplification factor — **~3 670×** read amplification from a 64 KB message, about **241 MB** of
index I/O per message (the sweep's original ">2 000×" was conservative, not wrong), per
connection, with 512 connections available and no rate limit — and upstream has an in-source
`TODO` acknowledging the missing guard. Two qualifications the review added: the *per-connection
rate* self-limits, because the responder cannot read the next message while doing the I/O for
the current one; and the node-wide effect is not 512 simultaneous reads but a single shared
250-entry LRU thrashed on behalf of every peer. It is still the one finding here where a single
unprivileged peer imposes a cost on us that is orders of magnitude larger than its own.

The third is **ADV-N-12**, the mempool validation asymmetry — **restated after the review
2026-09-07, which found the original magnitude off by about two orders of magnitude.** The
reference *permits* up to 1.5 s of exclusive mempool-lock time per transaction, but the
on-mainnet cost of a **well-formed** transaction is **~10 ms**: mainnet
`maxTxExUnits.exUnitsSteps` is 10^10 `ExCPU`, and `ExCPU` is calibrated in picoseconds of
reference-machine time, so the entire per-transaction script budget is about ten milliseconds.
The 1.5 s ceiling is **reachable only if an ExUnits-costing defect exists** — which is exactly
the scenario the timeout was added for, as `Mempool/API.hs:251-271` says in as many words. What
is reachable *today* is (i) the **untimed** LedgerDB table read that runs under the mempool
state lock and before the timeout clock starts (`Mempool/Update.hs:236-242`, recorded as
ADV-N-34), and (ii) the absence of any per-peer validation-*rate* limit. The rest of the
asymmetry stands unchanged: the attacker is charged nothing (the transaction is rejected, so it
never lands in a block and no fee or collateral is paid), the rejected work consumes none of
the `mempoolTimeoutCapacity` budget, and the network-layer punishment tops out at a 250 ms
claim delay — the peer is never disconnected. The forging thread reads the same lock. On a
block producer that is still a production-liveness lever, and the `Maybe MempoolTimeoutConfig`
that every test harness in the tree sets to `Nothing` is still the only backstop.

Everything else is untidy rather than exploitable: unbounded-in-principle structures that are
bounded in practice by GC or by the cost of producing valid headers (ADV-N-16, 17 — ADV-N-04
was in this list, and the review moved it out of the exhaustion class altogether), missing
rate limits whose per-request cost is microseconds (ADV-N-19), timeouts that are longer than
they look but still finite (ADV-N-08, 11, 15), and a set of leniencies that matter far more as
*strictness traps* than as attacks — ADV-N-04, 09, 24, 26, 27 and 28 are all places where a
Java implementation that is "more correct" than the Haskell will disconnect honest peers and
eclipse itself. For a from-scratch reimplementation, those leniencies are probably the highest
expected cost in this document, because they will fire in normal operation rather than only
under attack.
