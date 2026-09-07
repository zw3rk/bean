# Conformance edge cases: staking, rewards, pools, epoch boundary

Scope: `cardano-ledger` (HEAD `a8202cd7f36e7be1029a581c21c75ed85ecabc55`, 2026-09-02),
`ouroboros-consensus` (working copy). All paths below are absolute-relative to
`/Users/angerman/Projects/iohk/<repo>/`.

Terminology note: this checkout has already renamed the historical
`Cardano.Ledger.Shelley.HardForks` module; the version-gated predicates now live in
`eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs` and
`eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs` as `hardfork*` functions. The historical
module (with two predicates that no longer exist as switches) can be recovered with
`git show 91ecd56d83^:eras/shelley/impl/src/Cardano/Ledger/Shelley/HardForks.hs`.

**Index of every protocol-version-gated predicate that touches this area** (all use
`pvMajor pv > N`, i.e. strictly greater):

| predicate | trigger | file:line |
| --- | --- | --- |
| `hardforkAllegraAggregatedRewards` | `pvMajor > 2` | `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:232` |
| `hardforkAlonzoAllowMIRTransfer` | `pvMajor > 4` | `.../Shelley/Era.hs:244` |
| `hardforkAlonzoValidatePoolAccountAddressNetID` | `pvMajor > 4` | `.../Shelley/Era.hs:251` |
| `hardforkBabbageForgoRewardPrefilter` | `pvMajor > 6` | `.../Shelley/Era.hs:257` |
| `hardforkConwayDisallowDuplicatedVRFKeys` | `pvMajor > 10` | `.../Shelley/Era.hs:262` |
| `hardforkConwayBootstrapPhase` | `pvMajor == 9` | `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:258` |
| `hardforkConwayDELEGIncorrectDepositsAndRefunds` | `pvMajor > 10` | `.../Conway/Era.hs:267` |
| `SoftForks.restrictPoolMetadataHash` | `pv > ProtVer 4 0` | `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/SoftForks.hs:13` |
| (removed switch) `allowScriptStakeCredsToEarnRewards` | `pvMajor > 4` | `git show 2592ec83a5` |
| (removed switch) `forgoPointerAddressResolution` | `pvMajor > 8` | `git show 91ecd56d83^:.../HardForks.hs` |

---

### RWD-01: Pre-protocol-version-3, a stake credential receives exactly ONE reward — the minimum under `Ord Reward`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `Set` minimum decides which single reward a credential is paid for mainnet epochs 209-236 and how much flows back to the reserves; it is a defect kept on purpose
- **Applies to**: Shelley era, protocol major version <= 2 (mainnet epochs 208-235). Behaviour is switched off from Allegra (pv 3) onwards.
- **Behaviour**: The reward update `rs` is a `Map (Credential Staking) (Set Reward)`. At
  application time, `filterRewards` splits the set: for `pvMajor <= 2` it keeps only
  `Set.deleteFindMin`'s first component (the minimum element under `Ord Reward`) and discards the
  rest. `Ord Reward` orders **all** `LeaderReward`s before **all** `MemberReward`s, and within one
  type by ascending pool `KeyHash` — the reward *amount* is not part of the ordering. So the
  delivered reward is: the leader reward from the numerically smallest pool hash if any leader
  reward exists, otherwise the (unique) member reward. The discarded coins are never paid: they
  remain in `_R` and flow back to the **reserves** via `deltaR2`, because `sumRewards` /
  `deltaR2` use the same filtered `aggregateRewards`.
- **Naive-implementation trap**: Summing all rewards for a credential (the pv>=3 behaviour) in every
  era. This inflates payouts and under-credits the reserves for every mainnet epoch from 208 to 235.
  A second trap is assuming the *largest* reward wins, or that the amount breaks ties.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:176`
  ```haskell
  filterRewards pv rewards =
    if hardforkAllegraAggregatedRewards pv
      then (rewards, Map.empty)
      else
        let mp = Map.map Set.deleteFindMin rewards
         in (Map.map (Set.singleton . fst) mp, Map.filter (not . Set.null) $ Map.map snd mp)
  ```
  and `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:80`
  ```haskell
  instance Ord Reward where
    compare (Reward MemberReward _ _) (Reward LeaderReward _ _) = GT
    compare (Reward LeaderReward _ _) (Reward MemberReward _ _) = LT
    compare (Reward _ pool1 _) (Reward _ pool2 _) = compare pool1 pool2
  ```
- **Consequence if wrong**: Wrong reward amounts and wrong reserves for every Shelley-era epoch;
  chain divergence on replay from genesis.
- **Test vector**: credential `C` with
  `{Reward LeaderReward poolB 100, Reward LeaderReward poolA 50, Reward MemberReward poolA 900}`
  where `poolA < poolB` as byte strings.
  `aggregateRewards (ProtVer 2 0)` -> `C |-> Coin 50`;
  `aggregateRewards (ProtVer 3 0)` -> `C |-> Coin 1050`.
  Boundary case: swap so `poolB < poolA`; pv2 result becomes `Coin 100`.
  Ground truth: `Test.Cardano.Ledger.Shelley.Imp.PoolSpec` "Two Pools" asserts exactly this
  (`legacyAgg` == `rewardAmount (Set.findMin carlRewards)`).
  Note this vector does **not** discriminate the current rule from the historical one: it yields 50
  under both (`poolA` is the smallest pool involved and the leader reward from it overrides the member
  reward within that same pool either way). To exercise the disputed ordering, add RWD-04's two
  configurations: (a) `{Reward MemberReward A 700, Reward LeaderReward Z 300}` with `A < Z` — current
  ledger pays 300, the 2020 code paid 700; (b) `{Reward LeaderReward A 0, Reward MemberReward B 1000}`
  with `A < B` — current ledger pays 0, the 2020 code paid 1000.
- **Existing golden data**: `cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:420-536`

---

### RWD-02: `Ord Reward` ignores the amount, so a `Set Reward` deduplicates by `(type, pool)` and set-union silently drops entries
- **Severity**: INTEROP (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: the collision is
  unreachable while one credential has one delegation and one pool has one reward account, as this
  entry itself notes; keep it as a modelling constraint)
- **Verified**: CORRECTED by review 2026-09-03 — the `Set.fromList`/`Set.union` vector was self-contradictory; severity re-graded to INTEROP
- **Deviation**: MUST-INHERIT — when two rewards collide on `(type, pool)` the retained one is the amount actually paid, so the set semantics decide an account balance
- **Applies to**: all eras
- **Behaviour**: Because `compare` never looks at `rewardAmount`, two `Reward` values with the same
  `RewardType` and the same pool hash but different amounts compare `EQ`. `Set.insert` /
  `Set.union` keep only one of them (left-biased for `Set.union`). The reward union in
  `completeRupd` is `Map.unionWith Set.union rs' lrewards` with the member map on the left. In
  practice a credential can hold at most one member reward (one delegation) and at most one leader
  reward per pool, so this is currently benign — but any reimplementation that models the set as a
  multiset/list and sums duplicates will diverge if the invariant is ever violated.
- **Naive-implementation trap**: Modelling `Set Reward` as a Java `List<Reward>` or as a
  `HashSet` keyed on all three fields.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:76`
  ```haskell
  -- | Note that this Ord instance is chosen to align precisely
  --  with the Allegra reward aggregation, as given by the
  --  function 'aggregateRewards' so that 'Set.findMax' returns
  --  the expected value.
  ```
  (the comment still says `findMax`; the code has since flipped to `deleteFindMin` plus a flipped
  `Ord` — see RWD-04) and
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:262`
  ```haskell
    let rs'' = Map.unionWith Set.union rs' lrewards
  ```
- **Consequence if wrong**: Wrong reward amounts if the model ever produces two rewards with the
  same `(type, pool)` key.
- **Test vector**: `Set.fromList [Reward LeaderReward p 5, Reward LeaderReward p 7]` has size 1 with
  amount **7** — `fromList` folds `insert`, and `Data.Set.insert` documents that an equal element
  already present "is replaced with the new value", so the last insert wins.
  `Set.union (Set.singleton (Reward LeaderReward p 5)) (Set.singleton (Reward LeaderReward p 7))`
  has amount **5** — `union` is left-biased. The two are different, which is the point.
  Which one the ledger exercises: it only ever builds these sets with `Set.singleton` combined by
  `Map.insertWith Set.union` / `Map.unionWith Set.union`
  (`.../LedgerState/PulsingReward.hs:182, :262`), so the **new** leader set is always the left
  operand and therefore wins.
  (An earlier revision of this entry claimed size 1 with amount 5 for `fromList` and then contradicted
  itself in the same sentence.) Not executed here — the semantics are taken from the `containers`
  documentation; run it once against GHC before relying on it.
- **Existing golden data**: NONE

---

### RWD-03: Zero-valued LEADER rewards are deliberately NOT filtered out — they exist to suppress member rewards pre-pv3
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the deliberately unfiltered zero leader reward is what suppresses a member reward at pv<=2, so dropping it changes the payout
- **Applies to**: all eras (the zero entries are produced in all eras; they only *matter* for pv <= 2)
- **Behaviour**: `rewardOnePoolMember` drops a member reward when `r == Coin 0`. `collectLRs`, by
  contrast, inserts the leader reward **unconditionally** (subject only to the pv<=6 registration
  prefilter), including when the amount is zero (e.g. `poolR <= cost`, or an unmet pledge giving
  `maxP = 0`). A zero leader reward is still the `Set` minimum under `Ord Reward`, so at pv <= 2 it
  *overrides* a non-zero member reward and the credential receives 0. The original fix carries the
  rationale verbatim.
- **Naive-implementation trap**: "Optimise away" zero rewards before aggregation. At pv <= 2 that
  turns a payout of 0 into the full member reward; at pv >= 3 it is harmless for the coin total but
  changes the `RestrainedRewards`/`TotalRewardEvent` contents that db-sync consumes.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:177`
  ```haskell
      collectLRs acc poolRI =
        let account = unAccountId $ spssAccountId $ poolPs poolRI
            packageLeaderReward = Set.singleton . leaderRewardToGeneral . poolLeaderReward
         in if hardforkBabbageForgoRewardPrefilter (pr ^. ppProtocolVersionL)
              || isAccountRegistered account accounts
              then Map.insertWith Set.union account (packageLeaderReward poolRI) acc
              else acc
  ```
  Historical rationale, `git show 5d1ed3ec00` ("fix pre-aggregated reward ordering"):
  `-- We do not filter out zero valued Leader rewards since prior to protocol version 3 the zero`
  `-- values can serve as evidence that a member reward was overridden.`
- **Consequence if wrong**: Wrong reward amounts at pv <= 2; wrong ledger events elsewhere.
- **Test vector**: pool `P` with `cost > poolR` so the leader reward floors to 0; the pool's account
  credential `C` also delegates to a different pool `Q` earning `Coin 1000` as a member.
  pv2 -> `C` receives `Coin 0`. pv3 -> `C` receives `Coin 1000`.
- **Existing golden data**: NONE (the `TwoPools` CHAIN example that covered this was deleted in
  `49ff0124b0`; recover with `git show 5d1ed3ec00:shelley/chain-and-ledger/shelley-spec-ledger-test/test/Test/Shelley/Spec/Ledger/Examples/TwoPools.hs`)

---

### RWD-04: The current pv<=2 rule (`Set` minimum) differs from the code that actually ran during mainnet's Shelley era in TWO configurations
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: UNVERIFIABLE as at 2026-09-03 — the code-level discrepancy is confirmed and extended to a second configuration, but whether either was ever paid out on mainnet needs a db-sync or replay query over reward updates whose `prevPParams` major is <= 2 (those built during epochs 209-236)
- **Deviation**: REPORT-UPSTREAM — the pv<=2 rule was changed in 2021 (`5d1ed3ec00`) with no protocol-version gate, so current source no longer describes the code that paid mainnet epochs 209-236; whether any payout actually differed is still unverified
- **Applies to**: pv <= 2 only
- **Behaviour**: The *current* code takes the `Set` minimum under `Ord Reward` (RWD-01), so a leader
  reward from **any** pool beats a member reward from **any** pool, and a **zero** leader reward beats
  a non-zero member reward from a different pool.
  The code that actually ran for the whole of mainnet's Shelley era — `Rewards.hs` at `e06a1b1c98`
  (2020-09-14; identical in shape at `f8f7bd0552`, 2020-07-29, and `a041bd1c24`, 2020-10-14;
  `6e30ecf73c`, 2020-12-15, only adds the `aggregatedRewards` switch) — did three things instead:
  1. **within** a pool, `potentialRewards = Map.insert rewardAccount lReward mRewards` (`:412-416`),
     so the leader reward overrode a member reward *of the same credential in that same pool*;
  2. **per pool**, `rewards' = Map.filter (/= Coin 0) potentialRewards` (`:417`) — zero rewards,
     **including zero leader rewards**, were dropped *before* any cross-pool combination;
  3. **across** pools, `fold $ catMaybes …` over `Map.toList poolParams` in ascending pool-id order,
     where `Map`'s `Monoid` is the left-biased `union`, so the **smallest pool id won**.
  The two rules agree whenever the credential holds a leader reward from the smallest-id pool
  involved. They disagree in exactly two configurations:
  - **(a) leader-beats-member across pools**: member of pool `A`, leader of pool `Z` only, `A < Z`.
    History paid the member reward (the leader override applied only within `Z`, and `A` sorted
    first); the current rule pays the leader reward because `LeaderReward` sorts before
    `MemberReward` regardless of pool.
  - **(b) zero leader reward from another pool**: a `Coin 0` leader reward from pool `A` and a
    non-zero member reward from a different pool `B` (either id order). History paid the member
    reward, because the zero was filtered out per pool at step 2 before the union; the current rule
    pays 0, because the zero `LeaderReward` is the `Set` minimum. This is precisely the case the
    rationale recorded in `5d1ed3ec00` was written for ("zero values can serve as evidence that a
    member reward was overridden") — but that reasoning is only valid *within* one pool.
  The `5d1ed3ec00` flip (2021-03-02: `Ord Reward` reversed and `Set.findMax` changed to
  `Set.findMin`) moved the `TwoPools` expectation from `carlLeaderRewardsFromBob` to
  `carlLeaderRewardsFromAlice` — i.e. it fixed the smallest-pool tie-break, but not (a) or (b).
- **Naive-implementation trap**: Either behaviour is defensible from the sources; implement the
  *current* ledger (`Set.deleteFindMin`), because that is what the node uses to replay history. The
  second trap is assuming there is only one divergent configuration and testing only (a).
- **Evidence**: current — `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:176-181`
  with `Ord Reward` at `libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:80-83` (both quoted in
  RWD-01). Historical — `git show e06a1b1c98:shelley/chain-and-ledger/executable-spec/src/Shelley/Spec/Ledger/Rewards.hs`
  (`:412-417` for the per-pool insert-then-filter; the cross-pool `fold` over `Map.toList poolParams`
  below it), and `git show 31083fc5ce^:.../Rewards.hs` for the later switch shape:
  ```haskell
        aggregate =
          if HardForks.aggregatedRewards pp
            then Map.unionWith (<>)
            else Map.union
  -- ...
  foldListM accum ans (k : more) = do ans1 <- foldListM accum ans more; accum k ans1
  ```
  The test-suite reference still encodes the historical rule — `Map.unions` over `VMap.toAscList` and
  a per-pool `Map.filter (/= Coin 0)`:
  `cardano-ledger/eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rewards.hs:438, :466-520`
  ```haskell
      f =
        if hardforkAllegraAggregatedRewards pv
          then Map.unionsWith (<>)
          else Map.unions
  ```
  but nothing runs it at pv 2 any more: the `oldEqualsNew` property that existed at `5d1ed3ec00`
  (random 200-block chains, `new = Map.filter (/= Coin 0) new_with_zeros`) was removed in
  `2814c7a4b7`, and the current suite compares only at v3 and v7 (`.../Rewards.hs:815-818`).
- **Consequence if wrong**: chain divergence on replay of mainnet epochs 209-236 — but only if
  configuration (a) or (b) ever occurred. **UNVERIFIED**: whether either did. That cannot be settled
  from the sources; it needs a db-sync (or replay) query over the reward updates computed with
  `prevPParams` major <= 2 — those built during epochs **209..236** and applied at the boundaries into
  210..237 (mind the one-epoch `prevPParams` lag, RWD-07) — looking for any credential that held
  (a) a member reward plus a leader reward from a different, larger-id pool, or (b) a zero leader
  reward plus a member reward from another pool. Absent that query the only available inference is
  indirect: a divergent reward changes an account balance and `deltaR2`, and every mainnet withdrawal
  must drain the account exactly (`Ledger.hs:338`, RWD-39), so a node that syncs mainnet today is
  strong but not conclusive evidence that neither configuration was ever paid out.
- **Test vector**: two vectors, both at `ProtVer 2 0`:
  (a) credential `C`, member of pool `A` earning 700, leader of pool `Z` earning 300, `A < Z`.
      Current ledger -> `Coin 300`. Historical code -> `Coin 700`.
  (b) credential `C`, leader of pool `A` earning `Coin 0`, member of pool `B` earning 1000, `A < B`
      (and again with `B < A`). Current ledger -> `Coin 0`. Historical code -> `Coin 1000`.
  Ground truth: run `Test.Cardano.Ledger.Shelley.Rewards.rewardOld` against `createRUpd` at
  `ProtVer 2 0`; the existing property tests only exercise v3 and v7
  (`eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rewards.hs:815-818`).
- **Existing golden data**: NONE (the deleted `TwoPools` CHAIN example is recoverable at
  `git show 5d1ed3ec00:shelley/chain-and-ledger/shelley-spec-ledger-test/test/Test/Shelley/Spec/Ledger/Examples/TwoPools.hs`,
  but it covers neither (a) nor (b))

---

### RWD-05: From protocol version 7 the reward calculation stops pre-filtering unregistered stake credentials (Shelley Ledger Errata 17.2)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the prefilter decides whether a deregistered credential's share returns to the reserves or the treasury
- **Applies to**: `pvMajor > 6` (Babbage onwards). Shelley..Alonzo use the prefilter.
- **Behaviour**: `rewardOnePoolMember`'s `prefilter` is
  `hardforkBabbageForgoRewardPrefilter pv || hk `Set.member` addrsRew`, where `addrsRew` is the set
  of registered account credentials **frozen at `startStep` time** (the stability point inside the
  epoch, i.e. `Map.keysSet (accounts ^. accountsMapL)` at
  `PulsingReward.hs:201`). Pre-pv7, a credential deregistered before that instant produces no reward
  entry at all, so its share stays in `_R` and returns to the **reserves** via `deltaR2`. From pv7,
  the entry is produced, survives to the epoch boundary, and is then re-partitioned by *current*
  registration; unregistered entries go to the **treasury**. Same switch applies to `collectLRs`
  for leader rewards.
- **Naive-implementation trap**: Implementing only the pv7 behaviour (no prefilter) makes pre-Vasil
  epochs credit the treasury where the real chain credited the reserves.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:310`
  ```haskell
  rewardOnePoolMember pv totalStake addrsRew rewardInfo hk (Coin c) =
    if prefilter && notPoolOwner (spssSelfDelegatedOwners (poolPs rewardInfo)) hk && r /= Coin 0
      then Just r
      else Nothing
    where
      prefilter = hardforkBabbageForgoRewardPrefilter pv || hk `Set.member` addrsRew
  ```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:253`
  (`-- See the Shelley Ledger Errata 17.2.`)
- **Consequence if wrong**: Treasury/reserves split diverges (a "money moves between pots" bug that
  the AdaPots invariant will not catch, because total ada is preserved either way).
- **Test vector**: credential `C` delegated to a block-producing pool in the `go` snapshot, holding
  a 1000 lovelace share; `C` is deregistered in a transaction one slot **before**
  `firstSlot(e) + randomnessStabilisationWindow`. pv6 -> reserves gain 1000; treasury unchanged.
  pv7 -> treasury gains 1000; reserves unchanged (relative to the pv6 run).
- **Existing golden data**: NONE

---

### RWD-06: Rewards for credentials that are unregistered *at the epoch boundary* go to the TREASURY, not the reserves
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether an undeliverable reward lands in the treasury or the reserves
- **Applies to**: all eras
- **Behaviour**: `applyRUpdFiltered` partitions `rs ru` by current registration.
  `frTotalUnregistered = fold (aggregateRewards protVer unregisteredRewardsUpdate)` (note: the
  *filtered* aggregation, so at pv<=2 only the min reward of each unregistered credential reaches
  the treasury and the remainder returns to the reserves). The treasury update is
  `casTreasury = addDeltaCoin (casTreasury as) (deltaT ru) <> frTotalUnregistered`.
- **Naive-implementation trap**: Returning undeliverable rewards to the reserves (symmetric with
  `deltaR2`), or dropping them (ada not conserved).
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/IncrementalStake.hs:119`
  ```haskell
      as' =
        as
          { casTreasury = addDeltaCoin (casTreasury as) (deltaT ru) <> frTotalUnregistered
          , casReserves = addDeltaCoin (casReserves as) (deltaR ru)
          }
  ```
  and `.../IncrementalStake.hs:163`
  ```haskell
      (registeredRewardsUpdate, unregisteredRewardsUpdate) =
        Map.partitionWithKey (\cred _ -> isAccountRegistered cred (dState ^. accountsL)) rewards
      totalUnregistered = fold $ aggregateRewards protVer unregisteredRewardsUpdate
  ```
- **Consequence if wrong**: Treasury and reserves both wrong from that epoch onward; every
  subsequent `deltaR1 = rho * reserves` compounds the error.
- **Test vector**: `C` earns `Coin 12345`, is registered at `startStep` but deregisters (with zero
  balance) before the boundary. Expected: `treasury += deltaT1 + 12345`, `C` gets nothing, and the
  `RestrainedRewards` event lists `C` in `frUnregistered`.
- **Existing golden data**: NONE

---

### RWD-07: The protocol version and protocol parameters that govern a reward update are `prevPParams`, i.e. those in force TWO epoch boundaries earlier
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `prevPParams` selects which branch of every version-gated reward rule runs, hence every reward amount
- **Applies to**: all eras
- **Behaviour**: `startStep` reads every reward parameter from `pr = es ^. prevPParamsEpochStateL`
  (`rho`, `tau`, `d`, `a0`, `nOpt`, and `ProtVer`). `EPOCH` sets `prevPParams := pp` (the params in
  force during the epoch that just ended) and `curPParams := pp'`. So a reward update built during
  epoch `e` (for blocks made in `e-1`) uses the parameters of epoch `e-1`. `updateRewards` and
  `applyRUpdFiltered` likewise read `prevPParamsEpochStateL` at the *next* boundary, which is still
  the epoch-`e-1` value because `EPOCH` has not run yet at that point.
- **Naive-implementation trap**: Using the current protocol version/parameters when computing or
  applying the update. At any hard-fork boundary this selects the wrong branch of RWD-01/RWD-05.
  Concretely: the reward update *paid out* at the Vasil (pv 7) boundary was computed under pv 6
  rules.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:120`
  ```haskell
      pr = es ^. prevPParamsEpochStateL
  ```
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Epoch.hs:179`
  ```haskell
  pure $
    EpochState chainAccountState' ls' ss' nm
      & esLStateL . lsUTxOStateL .~ utxoSt'''
      & prevPParamsEpochStateL .~ pp
      & curPParamsEpochStateL .~ pp'
  ```
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/IncrementalStake.hs:110`
- **Consequence if wrong**: chain divergence at every hard fork that changes reward behaviour
  (pv2->3, pv6->7) and whenever `d`, `rho`, `tau`, `a0` or `nOpt` change.
- **Test vector**: schedule a `rho` change from 0.003 to 0.001 effective at the boundary into epoch
  `e`. The `deltaR1` of the update built during epoch `e` must still use `rho = 0.003`.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/Updates.hs`

---

### RWD-08: `maxPool'` — exact `a0`/`z0` saturation formula, evaluated in exact `Rational` and floored once
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `maxP` is the per-pool pot, so a single rounding difference changes every delegator's payout
- **Applies to**: all eras (the `maxPledgeLeverage` extra term is Dijkstra-only, see RWD-48)
- **Behaviour**: with `z0 = 1/nOpt`, `s' = min sigma z0`, `p' = min pR z0`:
  ```
  factor1 = R / (1 + a0)
  factor4 = (z0 - s') / z0
  factor3 = (s' - p' * factor4) / z0
  factor2 = s' + p' * a0 * factor3
  maxP    = floor (factor1 * factor2)
  ```
  All intermediates are `Rational` (unbounded); the single `floor` happens at the very end via
  `rationalToCoinViaFloor`. `sigma` here is pool stake / **total stake** (= circulation), and `pR`
  is pledge / total stake.
- **Naive-implementation trap**: Using `double`, or rounding intermediates, or applying
  `floor`/`round` per factor. A `double` mantissa (53 bits) cannot represent `R` (up to
  4.5e16 lovelace) times a ratio exactly; errors of 1-2 lovelace per pool per epoch are typical and
  are consensus-critical.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:128`
  ```haskell
  maxPool' a0 nOpt r sigma pR maxPledgeLeverage = rationalToCoinViaFloor $ factor1 * factor2
    where
      nonZeroZ0 = recipNonZero . toRatioNonZero $ toIntegerNonZero nOpt
      z0 = unNonZero nonZeroZ0
      sigma' = min sigma z0 -- original Shelley behavior
      p' = min pR z0
      factor1 = coinToRational r / (1 + unboundRational a0)
      factor2 = sigma' + p' * unboundRational a0 * factor3
      factor3 = (sigma' - p' * factor4) /. nonZeroZ0
      factor4 = (z0 - sigma') /. nonZeroZ0
  ```
- **Consequence if wrong**: wrong per-pool pot, hence wrong leader and member rewards for every
  delegator of that pool, hence chain divergence.
- **Test vector**: `a0 = 3/10`, `nOpt = 500` (`z0 = 1/500`), `R = 1_000_000_000`,
  `sigma = 1/1000`, `pR = 1/2000` -> **`maxP = 812500`** (exact; `1e10/13 * 0.00105625 = 10562500/13`).
  Saturation boundary: same params with `sigma = 1/500` (= z0) -> **`1653846`**; and with
  `sigma = 1/200` (> z0, over-saturated) -> **`1653846`** (identical, because `sigma' = min sigma z0`).
  Ground truth: exact rational arithmetic (Python `fractions.Fraction`, or Java `BigInteger`
  numerator/denominator), then floor.
- **Existing golden data**: NONE for `maxPool'` alone; end-to-end in
  `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/PoolLifetime.hs:663`

---

### RWD-09: `sigma` (circulation) and `sigmaA`/`individualPoolStake` (snapshot total active stake) use two different denominators; the latter two share a formula but come from different snapshots
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — there are two denominator formulas, not three
- **Deviation**: MUST-INHERIT — the two denominators feed `maxPool'` and apparent performance, hence every reward amount
- **Applies to**: all eras
- **Behaviour**: There are **two** denominator formulas, not three:
  - `sigma  = poolTotalStake %? totalStake` where `totalStake = circulation = maxLovelaceSupply -
    casReserves` of the *current* `EpochState` at `startStep`
    (`.../LedgerState/PulsingReward.hs:144`, `circulation` at `:304-306`). Used in `maxPool'` and as
    the denominator of both reward-split formulas. `%?` returns 0 for a zero denominator.
  - `sigmaA = poolTotalStake %. unCoinNonZero totalActiveStake` (`Rewards.hs:394`) and
    `individualPoolStake = spssStakeRatio = unCoin (fromCompact stakePoolStake) %.
    unCoinNonZero totalActiveStake` (`SnapShots.hs:207`) are the **same formula with the same guard**.
    `%.` divides by a `NonZero`, and `sumAllActiveStake` clamps the total to >= 1 lovelace
    (`libs/cardano-ledger-core/src/Cardano/Ledger/State/Stake.hs:157-160`, RWD-49), so neither can
    divide by zero.
  What separates the last two is **which snapshot supplies the total**, not the arithmetic:
  - `sigmaA` uses `ssTotalActiveStake (ssStakeGo ss)` — the **go** snapshot, the one the reward
    calculation is running on (`PulsingReward.hs:100, :152`). Used **only** by
    `mkApparentPerformance`.
  - `individualPoolStake` uses the `ssTotalActiveStake` of the snapshot `calculatePoolDistr` was run
    on (`SnapShots.hs:471-488`) — the **mark** snapshot at `SNAP`, which becomes `nesPd` one boundary
    later. Used for leader election, **not** for rewards.
  Those two snapshots are two epochs apart, so the same pool generally has a different ratio in each.
  Note also the asymmetric zero guards between the two *formulas*: `sigma` uses `%?` (returns 0 when
  the denominator is 0) while both others use `%.` on a `NonZero`. `poolRelativePledge`, alone among
  the four ratios on that line, uses raw `%` — see RWD-18.
- **Naive-implementation trap**: Using one `sigma` everywhere. Using the active-stake ratio in
  `maxPool'` inflates every pool's pot by `circulation / activeStake` (typically 1.3-1.6x on
  mainnet). Using the circulation ratio for apparent performance under-reports performance by the
  same factor.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:391`
  ```haskell
        poolRelativePledge = pledge % totalStake
        poolOwnerRelativeStake = selfDelegatedOwnersStake %? totalStake
        sigma = poolTotalStake %? totalStake
        sigmaA = poolTotalStake %. unCoinNonZero totalActiveStake
  ```
  and `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:206`
  (`spssStakeRatio = unCoin (fromCompact stakePoolStake) %. unCoinNonZero totalActiveStake`)
- **Consequence if wrong**: every reward amount wrong; chain divergence.
- **Test vector**: `maxLovelaceSupply = 45e15`, `reserves = 10e15` -> `totalStake = 35e15`.
  `ssTotalActiveStake = 22e15`. Pool stake `70e12`. Then `sigma = 1/500` and `sigmaA = 7/2200`.
  Feed both into `maxPool'`/`mkApparentPerformance` and assert they are not interchangeable — but
  **not** with RWD-08's `nOpt = 500`: at `z0 = 1/500` both ratios saturate at `z0` and give the
  identical `maxP = 1653846`, so that parameter set does not discriminate. Use `nOpt = 150`
  (`z0 = 1/150`), `a0 = 3/10`, `R = 1e9`, `pR = 1/2000`:
  `maxP(sigma = 1/500) = 1567019` versus `maxP(sigmaA = 7/2200) = 2498098`. Likewise
  `mkApparentPerformance 0 sigma 20 10000 = 1` versus `mkApparentPerformance 0 sigmaA 20 10000 = 22/35`.
- **Existing golden data**: NONE

---

### RWD-10: `mkApparentPerformance` — `d >= 0.8` forces performance to 1; `beta` divides by `max 1 blocksTotal`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the strict `d < 0.8` boundary and the `max 1` guard set the pool pot directly
- **Applies to**: all eras (only exercised while `d > 0`, i.e. Shelley through the Alonzo-era
  decentralisation ramp; `d = 0` since mainnet epoch 234)
- **Behaviour**:
  ```
  mkApparentPerformance d sigmaA blocksN blocksTotal
    | sigmaA == 0            = 0
    | unboundRational d < 0.8 = (blocksN / max 1 blocksTotal) / sigmaA
    | otherwise               = 1
  ```
  Exact `Rational`. The comparison is on the *unbounded rational* value of `d`, strictly `< 0.8`;
  `d == 0.8` takes the `otherwise` branch (performance 1).
- **Naive-implementation trap**: (a) using `<=` for the 0.8 test; (b) dividing by `blocksTotal`
  without the `max 1` guard (division by zero in a zero-block epoch); (c) using `sigma` instead of
  `sigmaA`; (d) rounding `beta / sigmaA` before multiplying by `maxP`.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:92`
  ```haskell
  mkApparentPerformance d_ sigma blocksN blocksTotal
    | sigma == 0 = 0
    | unboundRational d_ < 0.8 = beta / sigma
    | otherwise = 1
    where
      beta = toInteger blocksN % toInteger (max 1 blocksTotal)
  ```
- **Consequence if wrong**: wrong pool pots for the whole Shelley/Allegra/Mary/Alonzo period.
- **Test vector**: `d = 4/5` exactly, `sigmaA = 1/100`, `blocksN = 1`, `blocksTotal = 1000` ->
  performance `1` (not `0.1`). With `d = 79999/100000` -> performance `(1/1000)/(1/100) = 1/10`.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/PoolLifetime.hs` uses `d = 0.5`

---

### RWD-11: `poolR` is NOT capped at `maxP` — apparent performance can exceed 1
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a defensive `min maxP` clamp would underpay every over-performing pool
- **Applies to**: all eras with `d < 0.8`
- **Behaviour**: `poolR = rationalToCoinViaFloor (appPerf * fromIntegral maxP)` with no upper clamp.
  A pool that produced more blocks than its `sigmaA` predicts has `appPerf > 1` and receives more
  than `maxPool'`. This is normal, expected, and load-bearing: the sum over pools is bounded
  because `sum_i beta_i = 1`.
- **Naive-implementation trap**: Adding `min maxP` "for safety" — a very tempting defensive clamp
  that silently under-pays lucky pools in every epoch.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:363`
  ```haskell
            appPerf = mkApparentPerformance pp_d sigmaA numBlocksMade blocksTotal
            poolR = rationalToCoinViaFloor (appPerf * fromIntegral maxP)
  ```
- **Consequence if wrong**: under-payment to over-performing pools, over-crediting the reserves.
- **Test vector**: `sigmaA = 1/100`, `blocksTotal = 1000`, `blocksN = 30` -> `appPerf = 3`,
  `maxP = 812500` -> `poolR = 2437500`.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rewards.hs:304` ("Sum of rewards is bounded by reward pot")

---

### RWD-12: The pledge test uses only owner stake that is DELEGATED TO THIS POOL, and failing it zeroes the whole pot
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a failed pledge test zeroes an entire pool's pot, hence every delegator's reward and `deltaR2`
- **Applies to**: all eras
- **Behaviour**: `spssSelfDelegatedOwners = Set.filter (\o -> KeyHashObj o `Set.member` spsDelegators) spsOwners`;
  `spssSelfDelegatedOwnersStake` sums the snapshot stake of exactly those credentials. If
  `pledge > selfDelegatedOwnersStake`, `maxP = mempty = Coin 0`, so `poolR = 0`, the leader reward
  is `Coin 0` (still emitted — see RWD-03) and every member reward is 0 and therefore dropped. The
  pool's whole share flows back to the reserves via `deltaR2`. The pool still counts in
  `blocksTotal` and still gets a `Likelihood` entry.
- **Naive-implementation trap**: (a) summing the stake of all declared owners regardless of where
  they delegate; (b) scaling the pot down proportionally instead of zeroing it; (c) skipping the
  pool entirely (which would also drop its zero leader reward and change pv<=2 aggregation).
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:359`
  ```haskell
        let Coin maxP =
              if pledge <= selfDelegatedOwnersStake
                then maxPool' pp_a0 pp_nOpt r sigma poolRelativePledge pp_maxPledgeLeverage
                else mempty
  ```
  and `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:234`
  ```haskell
      selfDelegatedOwners =
        Set.filter (\ownerKeyHash -> KeyHashObj ownerKeyHash `Set.member` spsDelegators) spsOwners
  ```
- **Consequence if wrong**: whole-pool reward divergence; also affects `deltaR2` and the reserves.
- **Test vector**: pool with `pledge = 1_000_000_000`, two owners; owner1 delegates elsewhere with
  `2_000_000_000` stake, owner2 delegates to this pool with `999_999_999`. Expected: pledge NOT met,
  `poolR = 0`, and every delegator of the pool receives nothing that epoch.
- **Existing golden data**: `cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:575` (`registerPoolWithZeroPledge`, with the comment explaining the trap)

---

### RWD-13: Operator (leader) reward formula and its `f <= cost` short-circuit
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides the operator's payout, including the whole-pot `f <= cost` case
- **Applies to**: all eras
- **Behaviour**:
  ```
  calcStakePoolOperatorReward f cost margin s sigma
    | f <= cost = f                                            -- the WHOLE pot, not `cost`
    | otherwise = cost + floor ((f - cost) * (m + (1-m) * s / sigma))
  ```
  `s` = self-delegated-owner relative stake (over **total** stake), `sigma` = pool relative stake
  (over total stake). `m = unboundRational margin`. Exact `Rational` inside; one `floor`.
- **Naive-implementation trap**: Returning `cost` (or `min f cost`) in the `f <= cost` branch — a
  low-pot pool must receive the *entire* pot as the operator reward, including when `f = 0`.
  Second trap: computing `s / sigma` as owner-stake / pool-stake — algebraically equal but only if
  both use the same denominator; if one is over active stake and the other over total stake the
  ratio is wrong.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:122`
  ```haskell
  calcStakePoolOperatorReward f cost margin (StakeShare s) (StakeShare sigma)
    | f <= cost = f
    | otherwise =
        cost <> rationalToCoinViaFloor (coinToRational (f <-> cost) * (m + (1 - m) * s / sigma))
    where
      m = unboundRational margin
  ```
- **Consequence if wrong**: wrong operator payouts.
- **Test vector**: `f = 812500`, `cost = 12500`, `margin = 1/10`, `s = 1/4000`, `sigma = 1/1000`
  -> **`272500`** (`12500 + floor(800000 * (0.1 + 0.9*0.25)) = 12500 + 260000`).
  Boundary: `f = 12500`, `cost = 12500` -> **`12500`**; `f = 0`, `cost = 340_000_000` -> **`0`**.
- **Existing golden data**: `.../Examples/PoolLifetime.hs:663` (`aliceRAcnt8 = Coin 11654787878`)

---

### RWD-14: Member reward formula, its `f <= cost` short-circuit, and the owner exclusion
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides each delegator's payout and whether the credential appears in the reward map at all
- **Applies to**: all eras
- **Behaviour**:
  ```
  calcStakePoolMemberReward f cost margin t sigma
    | f <= cost = 0
    | otherwise = floor ((f - cost) * (1 - m) * t / sigma)
  ```
  `t` = the member's stake / **total** stake. Additionally, `rewardOnePoolMember` returns `Nothing`
  (no reward entry at all) when the credential is a self-delegated owner of the pool, or when the
  computed reward floors to 0. Script-hash credentials are **never** treated as owners
  (`notPoolOwner (ScriptHashObj _) = True`).
- **Naive-implementation trap**: paying `cost`-sized crumbs when `f <= cost`; forgetting the owner
  exclusion (owners are paid through the leader reward instead); emitting zero member rewards.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:152`
  ```haskell
  calcStakePoolMemberReward (Coin f) (Coin cost) margin (StakeShare t) (StakeShare sigma)
    | f <= cost = mempty
    | otherwise =
        rationalToCoinViaFloor $ fromIntegral (f - cost) * (1 - m) * t / sigma
  ```
  and `.../Rewards.hs:286`
  ```haskell
  notPoolOwner owners = \case
    KeyHashObj hk -> hk `Set.notMember` owners
    ScriptHashObj _ -> True
  ```
- **Consequence if wrong**: wrong delegator payouts; wrong `deltaR2`.
- **Test vector**: `f = 812500`, `cost = 12500`, `margin = 1/10`, `t = 1/8000`, `sigma = 1/1000`
  -> **`90000`**. Boundary: same but `t` such that the product floors to 0 -> the credential must
  be **absent** from the reward map, not present with `Coin 0`.
- **Existing golden data**: `.../Examples/PoolLifetime.hs:666` (`bobRAcnt8 = Coin 1038545454`)

---

### RWD-15: Script-hash staking credentials earned no member rewards before protocol version 5 (switch since deleted)
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: REPORT-UPSTREAM — `allowScriptStakeCredsToEarnRewards` was deleted outright rather than gated, so current source no longer describes the pv<=4 rule for any chain on which a script stake credential delegated
- **Applies to**: `pvMajor <= 4` (Shelley, Allegra, Mary)
- **Behaviour**: `notPoolOwner` used to return `HardForks.allowScriptStakeCredsToEarnRewards pp`
  for a `ScriptHashObj`, i.e. `False` for `pvMajor <= 4`, excluding every script-locked stake
  credential from member rewards. The switch was removed in `2592ec83a5` with the justification
  "since it was verified that removing it creates the same ledger state, proving the switch
  unnecessary" — i.e. no script staking credential delegated to a block-producing pool on mainnet
  before Alonzo.
- **Naive-implementation trap**: None if you follow current master; but if you build a
  bug-compatible replayer from the *specification* rather than current code you may reintroduce it.
  Recorded here so the discrepancy is not mistaken for a bug.
- **Evidence**: `git show 2592ec83a5` (removal), current code at
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:292` (quoted in RWD-14).
- **Consequence if wrong**: only on a testnet/private chain where script stake creds delegated
  pre-Alonzo; then wrong reward amounts.
- **Test vector**: pre-Alonzo chain, script credential `S` delegated to a producing pool. Current
  ledger pays `S`; the historical switch did not.
- **Existing golden data**: NONE

---

### RWD-16: Epoch pot arithmetic — `eta`, `deltaR1`, `deltaT1`, `_R` (exact integer/rational, all floors)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — sets the whole epoch's reward pot and the treasury/reserves split
- **Applies to**: all eras
- **Behaviour**:
  ```
  expectedBlocks = floor ((1 - d) * activeSlotCoeff * epochSize)          -- Integer
  eta            = 1                    if d >= 0.8
                 = blocksMade / expectedBlocks  otherwise                 -- Rational, UNCAPPED here
  deltaR1        = floor (min 1 eta * rho * reserves)
  rPot           = ssFee + deltaR1                                        -- ssFee is the SNAPSHOT fee
  deltaT1        = floor (tau * rPot)
  _R             = rPot - deltaT1
  ```
  `blocksMade` is `sum` of the `nesBprev` map (overlay blocks excluded, see RWD-31). The `min 1` is
  applied to `eta` inside `deltaR1` only. `d` here is `prevPParams`'s `d`.
- **Naive-implementation trap**: (a) capping `eta` at the definition site and reusing it elsewhere;
  (b) using the *live* fee pot instead of `ssFee` (see RWD-19); (c) `round` instead of `floor`;
  (d) computing `(1-d)*f*epochSize` in floating point — `expectedBlocks` must be an exact floor
  (e.g. `f = 1/20`, `epochSize = 432000`, `d = 0` -> exactly `21600`).
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:121`
  ```haskell
      deltaR1 =
        rationalToCoinViaFloor $
          min 1 eta
            * unboundRational (pr ^. ppRhoL)
            * fromIntegral reserves
      d = unboundRational (pr ^. ppDG)
      expectedBlocks =
        floor $
          (1 - d) * unboundRational (activeSlotVal asc) * fromIntegral (unEpochSize slotsPerEpoch)
  ```
  and `.../PulsingReward.hs:139`
  ```haskell
      Coin rPot = ssFee ss <> deltaR1
      deltaT1 = floor $ unboundRational (pr ^. ppTauL) * fromIntegral rPot
      _R = Coin $ rPot - deltaT1
  ```
- **Consequence if wrong**: the whole epoch's reward pot is wrong; chain divergence.
- **Test vector**: `d = 0`, `f = 1/20`, `epochSize = 432000` -> `expectedBlocks = 21600`.
  `blocksMade = 21000`, `rho = 3/1000`, `reserves = 10_000_000_000_000_000` ->
  `eta = 21000/21600 = 35/36`, `deltaR1 = floor(35/36 * 3/1000 * 1e16) = 29_166_666_666_666`.
  `ssFee = 1_000_000`, `tau = 1/5` -> `rPot = 29_166_667_666_666`,
  `deltaT1 = 5_833_333_533_333`, `_R = 23_333_334_133_333`.
  Boundary: `blocksMade = 30000 > expectedBlocks` -> `min 1 eta = 1`.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/PoolLifetime.hs:670-682`
  (`deltaT8' = Coin 317333333333`, `rewardPot8 = Coin 1269333333333`). Mind the naming: that
  example's `rewardPot8` is `_R` (it is stored as `rewardPotNM`, `PoolLifetime.hs:695-698`), **not**
  `rPot`. With `testGlobals` (`activeSlotCoeff 0.9`, `EpochSize 100`) and `ppEx` (`d = 0.5`,
  `tau = 0.2`, `rho = 0.0021`), `reserves7 = 33999999999999900` and one block:
  `expectedBlocks = floor(0.5 * 0.9 * 100) = 45`, `eta = 1/45`,
  `rPot = deltaR1 = 1586666666666` (`ssFee = 0`), `deltaT1 = 317333333333 = deltaT8'`,
  `_R = 1269333333333 = rewardPot8`.

---

### RWD-17: The reward-update conservation identity `deltaT + deltaR + totalRewards + deltaF == 0`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the identity fixes how much ada moves between the pots; violating it creates or destroys ada
- **Applies to**: all eras
- **Behaviour**: `deltaR = -deltaR1 + deltaR2` where `deltaR2 = _R - sumRewards pv rs''`, and
  `deltaF = -ssFee`. `NEWEPOCH.updateRewards` asserts
  `Val.isZero (dt <> dr <> toDeltaCoin totRs <> df)`. Crucially `totRs` and `deltaR2` both use the
  **filtered** `sumRewards`, so at pv <= 2 the "restrained" coins are automatically returned to the
  reserves. `deltaF` zeroes the fee pot; the fee pot is debited by exactly the *snapshot* fee
  (`ssFee`), never simply set to zero.
- **Naive-implementation trap**: computing `deltaReserves` as `availableRewards - rewardsPaid`
  (dropping the `deltaR1` monetary-expansion draw), or zeroing the fee pot instead of subtracting
  `ssFee`. Both break ada conservation in a way that only shows up epochs later.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:265`
  ```haskell
    let deltaR2 = oldr <-> sumRewards protVer rs''
  -- ...
          { deltaT = DeltaCoin deltaT1
          , deltaR = invert (toDeltaCoin deltaR1) <> toDeltaCoin deltaR2
          , rs = rs''
          , deltaF = invert (toDeltaCoin feesSS)
  ```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/NewEpoch.hs:233`
  ```haskell
  updateRewards es e ru'@(RewardUpdate dt dr rs_ df _) = do
    let totRs = sumRewards (es ^. prevPParamsEpochStateL . ppProtocolVersionL) rs_
     in assert (Val.isZero (dt <> (dr <> toDeltaCoin totRs <> df))) (pure ())
  ```
- **Consequence if wrong**: ada is created or destroyed; `TotalAdaPotsEvent` diverges immediately.
- **Test vector**: any epoch; assert `deltaT1 + deltaR2 + totRs == rPot` and
  `deltaR1 + ssFee == rPot`.
- **Existing golden data**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/AdaPots.hs:74` (`sumAdaPots`)

---

### RWD-18: `poolRelativePledge` uses raw `%` while its neighbours use the zero-guarded `%?`
- **Severity**: COSMETIC (re-graded from VALIDITY by review 2026-09-03: it needs `totalStake == 0`,
  i.e. reserves equal to `maxLovelaceSupply` and no UTxO at all, and the negative-reward path below is
  unreachable; keep it as a robustness note)
- **Verified**: CORRECTED by review 2026-09-03 — the negative operator reward is unreachable; severity re-graded to COSMETIC
- **Deviation**: MECHANISM-FREE — the only distinguishable behaviour is an exception on a degenerate zero-`totalStake` chain that no reachable path turns into a different reward, so Bean may reject cleanly where the Haskell raises
- **Applies to**: all eras
- **Behaviour**: `poolRelativePledge = pledge % totalStake` — a `Data.Ratio` division that throws
  `Ratio has zero denominator` if `totalStake == 0` (i.e. `reserves == maxLovelaceSupply`). The
  adjacent `poolOwnerRelativeStake` and `sigma` use `%?`, which returns `0` for a zero denominator.
  So the exception, not the zero, is the behaviour in the degenerate case.
  A **negative** `maxP` is *not* reachable, contrary to what an earlier revision of this entry said.
  The negative-`factor3` arithmetic would need `sigma == 0` with a non-zero `p'`, and both branches
  are cut off first:
  - if `totalStake == 0`, forcing `maxP` forces `p' = min pR z0` (`SnapShots.hs:137,142`), which
    forces `poolRelativePledge = pledge % 0` (`Rewards.hs:391`) and throws — except when the pledge
    test fails first, in which case `maxP = mempty = Coin 0` and `maxPool'` is never forced at all;
  - if `totalStake /= 0` and `sigma == 0`, then `poolTotalStake == 0`, so `sigmaA == 0` too, and
    `mkApparentPerformance … | sigma == 0 = 0` (`Rewards.hs:92-93`) makes
    `poolR = floor (0 * maxP) = 0` (`:364`); `calcStakePoolOperatorReward 0 cost …` then returns
    `Coin 0` via the `f <= cost` branch (RWD-13).
  What survives is the `%` versus `%?` asymmetry and the exception path.
- **Naive-implementation trap**: Java `BigInteger`/`long` division would throw or silently yield 0
  in different places. A reimplementation that "hardens" all four ratios uniformly will not
  reproduce the ledger's exception/negative-coin behaviour in the degenerate case. On a chain
  bootstrapped from genesis with approximate reserves this is reachable in tests.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:388`
  ```haskell
        -- warning: In theory `totalStake` and `totalActiveStake` could be zero, but that would imply no
        -- active stake pools and no delegators, which would mean PoS would be dead!
        poolRelativePledge = pledge % totalStake
        poolOwnerRelativeStake = selfDelegatedOwnersStake %? totalStake
        sigma = poolTotalStake %? totalStake
  ```
  and `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes/NonZero.hs:150`
  ```haskell
  (%?) :: Integral a => a -> a -> Ratio a
  x %? y
    | y == 0 = 0
    | otherwise = x % y
  ```
- **Consequence if wrong**: divergent behaviour (crash vs. silent value) only in a degenerate
  configuration; keep the widths wide (`BigInteger`) so an intermediate oversized `maxP` does not
  wrap.
- **Test vector**: `totalStake = 0` and a pool that meets its pledge, with a block. The Haskell node
  raises `Ratio has zero denominator`; document whatever your implementation does. Second vector:
  `totalStake /= 0` with `poolTotalStake = 0` ⇒ `sigma = sigmaA = 0` ⇒ `appPerf = 0` ⇒ `poolR = 0` ⇒
  operator reward `Coin 0` (never negative).
- **Existing golden data**: NONE

---

### RWD-19: The reward pot consumes the FEE SNAPSHOT frozen at the previous SNAP, not the live fee pot
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the frozen snapshot fee is what the reward pot consumes and what the fee pot is debited by
- **Applies to**: all eras
- **Behaviour**: `SNAP` stores `ssFee = fees` (the live fee pot at that boundary). `startStep` uses
  `ssFee ss`; `deltaF = -ssFee`. So the update built during epoch `e` consumes the fees that were
  in the pot at the boundary into `e` (i.e. the fees of epoch `e-1`), and at the boundary into
  `e+1` the live pot — which by then also holds epoch `e`'s fees — is debited by exactly that
  frozen amount, never zeroed.
- **Naive-implementation trap**: `fees = 0` at the boundary, or using the current fee pot in
  `rPot`. Both destroy or double-count exactly one epoch of fees.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Snap.hs:94`
  ```haskell
  pure $
    SnapShots
      { ssStakeMark = istakeSnap
      , ssStakeMarkPoolDistr = calculatePoolDistr istakeSnap
      , ssStakeSet = ssStakeMark s
      , ssStakeGo = ssStakeSet s
      , ssFee = fees
      }
  ```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/IncrementalStake.hs:126`
  (`& lsUTxOStateL . utxosFeesL %~ (`addDeltaCoin` deltaF ru)`)
- **Consequence if wrong**: fee pot drifts every epoch; ada conservation violated.
- **Test vector**: epoch `e-1` collects 1000 fees, epoch `e` collects 2000. At the boundary into
  `e+1`: `rPot` uses 1000, and the fee pot goes `3000 -> 2000` (not `-> 0`).
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/PoolLifetime.hs` (`newSnapshot snapEx5 (Coin 0)` calls carry the fee snapshot)

---

### RWD-20: The three-snapshot pipeline — exactly which epoch each of mark/set/go is used in
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the mark/set/go assignment decides which stake elects and which stake is paid
- **Applies to**: all eras
- **Behaviour**: `SNAP` rotates `mark := <computed now>`, `set := old mark`, `go := old set`.
  Let `snap(n)` be the distribution computed at the boundary into epoch `n`. After that boundary:
  `mark = snap(n)`, `set = snap(n-1)`, `go = snap(n-2)`.
  - `nesPd` (leader election for epoch `n`) is set in `NEWEPOCH` to
    `ssStakeMarkPoolDistr (esSnapshots es)` **of the pre-EPOCH state**, i.e. `poolDistr(snap(n-1))`.
  - The reward update built during epoch `n` uses `ssStakeGo = snap(n-2)` together with
    `nesBprev` = blocks made in epoch `n-1` — and epoch `n-1`'s leader election used
    `poolDistr(snap(n-2))`. The stake used to pay is exactly the stake used to elect.
  - Rewards computed during epoch `n` are applied at the boundary into `n+1`.
  Net: a stake change visible at the boundary into epoch `n` first affects leader election in epoch
  `n+1` and is first paid out at the boundary into epoch `n+3`.
- **Naive-implementation trap**: Off-by-one everywhere. The two most common: using `set` for
  rewards (one epoch too new), or using `mark` (i.e. the post-SNAP value) for `nesPd`.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Snap.hs:94`
  (quoted above) and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/NewEpoch.hs:169`
  ```haskell
      let pd' = ssStakeMarkPoolDistr (esSnapshots es)
      -- The spec sets pd' with:
      -- pd' = calculatePoolDistr (ssStakeSet $ esSnapshots es'''),
      -- This is equivalent to:
      -- pd' = ssStakeMarkPoolDistr (esSnapshots es)
  ```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:100`
  (`SnapShot activeStake totalActiveStake stakePoolSnapShots = ssStakeGo ss`)
- **Consequence if wrong**: every reward and every leader election off by one epoch.
- **Test vector**: register a fresh delegation at slot 0 of epoch 10 (so it is in `snap(11)`).
  Assert: absent from `nesPd` during epochs 10 and 11; present from epoch 12; first reward paid at
  the boundary into epoch 14.
- **Existing golden data**: `cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:420` ("Two Pools" walks the pipeline block by block)

---

### RWD-21: `SNAP` runs BEFORE `POOLREAP`, so a retired pool survives an extra epoch in the leader distribution and two more in the reward snapshot — Dijkstra moves `SNAP` last
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the SNAP/POOLREAP order decides whether a retiring pool is still in the next epoch's leader distribution
- **Applies to**: Shelley..Conway (SNAP first); Dijkstra (SNAP last)
- **Behaviour**: In `Shelley.EPOCH` and `Conway.EPOCH`, `SNAP` is applied to the *pre-reap* ledger
  state, so a pool retiring at this very boundary is still present in the freshly computed `mark`
  snapshot together with all its delegators. Consequently it stays in `nesPd` for the following
  epoch and in `ssStakeGo` (hence in the reward calculation) for two more. `Dijkstra.EPOCH` reorders
  the rule so that `SNAP` runs after `POOLREAP`, after enactment, after treasury withdrawals and
  after gov-deposit refunds.
- **Naive-implementation trap**: Reaping first "because it is tidier". You then drop a retired
  pool from the leader schedule one epoch early — an instant consensus split.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Epoch.hs:157`
  ```haskell
    ss' <-
      trans @(EraRule "SNAP" era) $ TRC (SnapEnv ls pp, ss, ())

    PoolreapState utxoSt' chainAccountState' adjustedCertState <-
      trans @(EraRule "POOLREAP" era) $
        TRC ((), PoolreapState utxoSt chainAccountState certState, e)
  ```
  vs `cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs:167` (POOLREAP
  first) and `:232` (SNAP last).
  Behavioural assertions:
  `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/SnapSpec.hs:221`
  ("A reaped pool remains in the leader-election distribution for an extra epoch") and `:228`
  ("...in the reward stake snapshot for an extra epoch"); the Dijkstra counterparts at
  `cardano-ledger/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SnapSpec.hs:73,78`.
- **Consequence if wrong**: chain divergence (wrong leader schedule) and wrong rewards.
- **Test vector**: register pool `P`, delegate, pass 3 epochs, submit `RetirePool P (cur+1)`,
  pass 1 epoch (`P` reaped). Assert `Map.member P (unPoolDistr nesPd)` is `True` for the next epoch
  and `False` the epoch after (Conway); one epoch earlier in Dijkstra.
- **Existing golden data**: the two `SnapSpec` tests above

---

### RWD-22: `nesPd` is memoized as `ssStakeMarkPoolDistr` and a pool with delegators but ZERO stake is still in the distribution
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `PoolDistr` domain is serialised into `NewEpochState` and hashed into `LedgerView`, so a filtered map is different ledger state
- **Applies to**: all eras
- **Behaviour**: `calculatePoolDistr'` includes a pool iff `spssNumDelegators spss > 0`, where
  `spssNumDelegators = Set.size spsDelegators` counts *registered delegators* from the
  `StakePoolState`, **not** the number of credentials with non-zero stake. A pool all of whose
  delegators hold zero stake therefore appears with `individualPoolStake = 0` and
  `individualTotalPoolStake = 0`. The comment says this exists "to preserve older behavior".
  Conversely, a pool with **no** delegator records is omitted entirely.
- **Naive-implementation trap**: Filtering on `poolStake > 0`. That removes zero-stake pools from
  the distribution, changing the map's domain (which is serialised, hashed into `LedgerView`, and
  compared by consensus) even though it cannot change the leader schedule.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:471`
  ```haskell
  calculatePoolDistr' includeHash (SnapShot _ activeStake stakePoolSnapShot) =
    let toIndividualPoolStake poolId spss = do
          guard (includeHash poolId)
          guard (spssNumDelegators spss > 0)
          Just
            IndividualPoolStake
              { individualPoolStake = spssStakeRatio spss
              , individualTotalPoolStake = spssStake spss
  ```
- **Consequence if wrong**: differing `PoolDistr` domain -> differing serialised `NewEpochState`
  and `LedgerView`; db-sync and any state hash diverge.
- **Test vector**: register pool `P`, register credential `C`, delegate `C -> P`, but never send
  `C` any funds. After the boundary `P` must be present in `nesPd` with stake ratio `0`.
- **Existing golden data**: NONE

---

### RWD-23: The stake distribution is UTxO stake PLUS reward-account balances, restricted to registered AND delegated credentials
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — determines every credential's snapshot stake, hence every `sigma` and `sigmaA`
- **Applies to**: all eras
- **Behaviour**: `resolveActiveInstantStakeCredentials` merges the incremental UTxO stake map with
  the accounts map:
  - credential in UTxO stake but not registered -> dropped (`Map.dropMissing`);
  - registered but no UTxO stake -> included with just its account balance, **and only if that
    balance is non-zero and it has a pool delegation**;
  - both -> `stake <> balance`, again only if delegated.
  So the reward balance counts as stake. Zero-stake registered credentials never appear.
- **Naive-implementation trap**: Snapshotting only UTxO stake (missing accumulated rewards, which
  on mainnet are a large fraction of some pools' stake), or including registered-but-undelegated
  credentials in `ssTotalActiveStake`.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/Stake.hs:225`
  ```haskell
  resolveActiveInstantStakeCredentials instantStake accounts =
    Map.merge
      Map.dropMissing -- ignore non-registered stake credentials
      (Map.mapMaybeMissing (const getNonZeroActiveStakeWithDelegation)) -- use the account balance, unless it is zero
      (Map.zipWithMaybeAMatched addInstantActiveStakeWithDelegation) -- combine the stake with the account balance
      (instantStake ^. instantStakeCredentialsL)
      (accounts ^. accountsMapL)
  ```
- **Consequence if wrong**: every `sigma`, `sigmaA` and `individualPoolStake` wrong.
- **Test vector**: credential `C` with 0 UTxO and `Coin 5` reward balance, delegated -> present with
  stake 5. Same with `Coin 0` balance -> absent. Same with no delegation -> absent.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/PoolLifetime.hs:769` (`mkSwd $ bobInitCoin <> bobRAcnt8`)

---

### RWD-24: Pointer-address stake is resolved and counted through Babbage; Conway drops both the pointer stake and the pointer map
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — pointer stake enters the snapshot through Babbage, so resolving or ignoring it changes the leader schedule and the rewards
- **Applies to**: Shelley..Babbage (resolved); Conway onwards (ignored). Historically gated by
  `forgoPointerAddressResolution pv = pvMajor pv > 8`; now baked into the era's `InstantStake` type.
- **Behaviour**: `ShelleyInstantStake` keeps a separate `sisPtrStake :: Map Ptr (CompactForm Coin)`.
  `resolveShelleyInstantStake` folds it into the credential map: look up the `Ptr` in
  `saPtrs`, then the account, then require a pool delegation; the pointer coin is *added* to the
  credential's existing stake (creating an entry if there was none). `ConwayInstantStake` has no
  pointer field at all — a `StakeRefPtr` output contributes nothing — and `ConwayAccounts` has no
  `saPtrs` map, so pointers become permanently unresolvable at the Conway translation.
- **Naive-implementation trap**: Implementing only the Conway rule and replaying Shelley-Babbage
  history; or keeping pointer resolution alive in Conway.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Stake.hs:158`
  ```haskell
  resolveShelleyInstantStake instantStake@ShelleyInstantStake {sisPtrStake} sas =
    ActiveStake $ VMap.fromMap $ Map.foldlWithKey' addPtrStake credentialStakeMap sisPtrStake
    where
      !credentialStakeMap = resolveActiveInstantStakeCredentials instantStake sas
      addPtrStake !acc ptr ptrStake = fromMaybe acc $ do
        cred <- Map.lookup ptr (saPtrs sas)
        accountState <- lookupAccountState cred sas
        poolId <- accountState ^. stakePoolDelegationAccountStateL
  ```
  vs `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/State/Stake.hs:113`
  ```haskell
      accum ans@(ConwayInstantStake {cisCredentialStake}) out =
        let cc = out ^. compactCoinTxOutL
         in case out ^. addrTxOutL of
              Addr _ _ (StakeRefBase stakingKeyHash) -> ...
              _other -> ans
  ```
  and the historical switch: `git show 91ecd56d83^:.../HardForks.hs`
  (`forgoPointerAddressResolution pv = pvMajor pv > natVersion @8`); design note at
  `cardano-ledger/docs/adr/2022-12-05_005-remove-ptr-addresses.md`.
- **Consequence if wrong**: wrong stake distribution -> wrong leader schedule and wrong rewards.
- **Test vector**: a UTxO of 1000 at an address with `StakeRefPtr p`, where `p` resolves to
  registered+delegated credential `C`. Babbage: `C`'s snapshot stake includes the 1000.
  Conway: it does not (and the same output's coin is invisible to staking forever).
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/PoolLifetime.hs:769` (`aliceCoinEx2Ptr` is pointer stake)

---

### RWD-25: Byron/bootstrap addresses, enterprise addresses and `StakeRefNull` contribute nothing to the instant stake
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — which outputs contribute to the instant stake sets the total active stake and the serialised `InstantStake`
- **Applies to**: all eras
- **Behaviour**: `applyUTxOShelleyInstantStake` matches only `Addr _ _ (StakeRefPtr _)` and
  `Addr _ _ (StakeRefBase _)`; everything else (`AddrBootstrap`, `Addr _ _ StakeRefNull`) falls
  through to `_other -> ans`. Also note the map maintains the invariant "never store zero": adding
  or subtracting to exactly `CompactCoin 0` deletes the key.
- **Naive-implementation trap**: Trying to attribute Byron redeem/bootstrap UTxO to some stake key,
  or leaving zero entries in the map (which changes nothing numerically but changes the serialised
  `InstantStake` and its hash).
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Stake.hs:120`
  ```haskell
      keepOrDeleteCompact new = \case
        Nothing ->
          case new of
            CompactCoin 0 -> Nothing
            final -> Just final
        Just old ->
          case old `f` new of
            CompactCoin 0 -> Nothing
            final -> Just final
  ```
- **Consequence if wrong**: wrong total active stake; serialised-state mismatch.
- **Test vector**: a UTxO at a Byron address and one at an enterprise (payment-only) Shelley address
  -> `InstantStake` unchanged by both.
- **Existing golden data**: NONE

---

### RWD-26: A `Ptr`'s slot component is truncated to 32 bits when the pointer is created
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the truncated slot is the pointer key, so it decides which credential a pointer output's stake resolves to
- **Applies to**: Shelley..Babbage (where pointers still resolve)
- **Behaviour**: `DELEGS` builds the pointer for each certificate as
  `Ptr (SlotNo32 (fromIntegral @Word64 @Word32 slot64)) txIx certIx`, silently wrapping the slot
  modulo 2^32. Certificate index is `CertIx (fromIntegral @Int @Word16 (length gamma))` — the
  index of the certificate within the transaction, assigned by a right-to-left recursion but
  numerically equal to the left-to-right position.
- **Naive-implementation trap**: Storing the full 64-bit slot in the pointer key. Two pointers from
  slots `s` and `s + 2^32` must collide.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Delegs.hs:199`
  ```haskell
      gamma :|> txCert -> do
        certState' <-
          trans @(DELEGS era) $ TRC (env, certState, gamma)
        -- It is impossible to have 65535 number of certificates in a transaction.
        let certIx = CertIx (fromIntegral @Int @Word16 $ length gamma)
            ptr = Ptr (SlotNo32 (fromIntegral @Word64 @Word32 slot64)) txIx certIx
  ```
- **Consequence if wrong**: pointer resolution mismatch (unreachable on mainnet before ~year 2160
  at 1 s/slot, but reachable in synthetic tests).
- **Test vector**: register a stake credential at slot `2^32 + 7`; the pointer must be `(7, txIx, certIx)`.
- **Existing golden data**: NONE

---

### RWD-27: `RUPD` timing — the window is `(firstSlot + rsw, firstSlot + 2*rsw]`, and "too early" RESETS the pulser to `SNothing`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the start slot freezes `addrsRew` and `es`, and `nesRu` is serialised state
- **Applies to**: all eras
- **Behaviour**: with `rsw = randomnessStabilisationWindow`, `startAfter = firstSlot(e) + rsw`,
  `end = startAfter + rsw`:
  - `s <= startAfter` -> `RewardsTooEarly` -> the rule returns `SNothing`, discarding any pulser;
  - `startAfter < s <= end` -> `RewardsJustRight` -> start or advance the pulser;
  - `s > end` -> `RewardsTooLate` -> start (if needed) and **force completion** in one step.
  Because `TICK` runs `NEWEPOCH` first and `RUPD` second with the pre-boundary `bprev`/`es`, the
  boundary tick itself is always "too early" and leaves `nesRu = SNothing`.
- **Naive-implementation trap**: Using `>=` for the start test (one slot early), or treating the
  window as "start at `2k/f`". Also: forgetting that the result is completely independent of the
  pulse schedule — only *when* it starts matters, because `startStep` freezes all its inputs.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Rupd.hs:101`
  ```haskell
  determineRewardTiming currentSlot startAfterSlot endSlot
    | currentSlot > endSlot = RewardsTooLate
    | currentSlot <= startAfterSlot = RewardsTooEarly
    | otherwise = RewardsJustRight
  ```
  and `.../Rupd.hs:112-119`
  ```haskell
      sr <- asks randomnessStabilisationWindow
      let e = epochInfoEpoch ei s
          slotsPerEpoch = epochInfoSize ei e
          slot = epochInfoFirst ei e +* Duration sr
  ```
  `sr` is `Globals.randomnessStabilisationWindow`, which is **4k/f in every era including Babbage**
  (`Genesis.hs:788-789`) — this is `RUPD`'s only reader, and nothing overrides it per era. See RWD-28
  and PRA-14/PRA-48.
  The `TICK` ordering that makes the boundary tick itself "too early":
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Tick.hs:259-276`
  ```haskell
  bheadTransition = do
    TRC ((), nes0@(NewEpochState _ bprev _ es _ _ _), slot) <- judgmentContext
    nes1 <- validatingTickTransition @TICK nes0 slot     -- NEWEPOCH runs here
    …
    ru'' <- trans @(EraRule "RUPD" era) $ TRC (RupdEnv bprev es, nesRu nes1, slot)
  ```
  Note `bprev` and `es` are bound from the **pre-tick** `nes0`, so even a tick that crosses the
  boundary and starts the pulser in the same step would feed `RUPD` the pre-boundary blocks and
  epoch state.
- **Consequence if wrong**: `nesRu` differs across nodes -> serialised state mismatch; and if the
  start slot is wrong the *frozen* `addrsRew` set (pv<=6) and `es` differ -> wrong rewards.
- **Test vector**: `k = 2160`, `f = 1/20`, so `rsw = 4k/f = 172800`. Epoch first slot `S`.
  At `S + 172800` -> `SNothing`. At `S + 172801` -> pulser starts. At `S + 345601` -> forced
  completion.
- **Existing golden data**: NONE

---

### RWD-28: In the BABBAGE era only, the **candidate-nonce freeze** window is 3k/f — this does NOT move `RUPD`, which starts at 4k/f in every era
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the TPraos and RUPD claims are wrong; only the Babbage nonce-window claim stands
- **Deviation**: MUST-INHERIT — the Babbage nonce window decides the epoch nonce, hence the next epoch's leader schedule
- **Applies to**: Candidate-nonce freeze window: 3k/f in Shelley..Alonzo (TPraos `UPDN`, via
  `Globals.stabilityWindow`) **and** in Babbage (Praos, via the `PraosParams` override); 4k/f from
  Conway. `RUPD` uses `Globals.randomnessStabilisationWindow` = 4k/f in **every** era, Babbage
  included.
- **Behaviour**: The consensus layer supplies **two different** fields whose names both contain
  "randomnessStabilisationWindow", and they reach different consumers:
  - `Globals.randomnessStabilisationWindow` is set to `computeRandomnessStabilisationWindow k f =
    ceiling (4k/f)` at `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:788-789`
    for **every era, with no Babbage exception**, and its only reader is `RUPD`
    (`.../Rules/Rupd.hs:112`).
  - `PraosParams.praosRandomnessStabilisationWindow` is 4k/f in the shared `praosParams`
    (`Node.hs:720-725`) and is **overridden to 3k/f for Babbage only** (`Node.hs:818-828`)
    "for backwards-compatibility. See erratum 17.3". Its only reader is the Praos candidate-nonce
    freeze (`.../Protocol/Praos.hs:519`).
  TPraos eras are governed by neither: `UPDN` freezes the candidate nonce with
  `Globals.stabilityWindow` = 3k/f (`.../TPraos/Rules/Updn.hs:64`).
  So the Babbage override moves **only** the epoch nonce. It cannot move the reward-update start,
  because it never touches `Globals`. (Two earlier claims in this entry were wrong: that TPraos eras
  freeze the nonce at 4k/f — they freeze at 3k/f — and that the override "changes both when `RUPD`
  starts pulsing and when the epoch nonce is frozen" — it changes only the latter.)
  Full per-era table and consumer map: PRA-14 and PRA-48.
- **Naive-implementation trap**: Deriving one window from `k` and `f` for all eras and all consumers.
  With `k = 2160, f = 1/20`, the Babbage *nonce* window is `129600` and Conway's is `172800` — a
  43200-slot (12 hour) difference in what gets folded into the epoch nonce. Applying that same
  override to `RUPD` is the second trap: it would move the freeze of `addrsRew`/`es` by 43200 slots
  in Babbage, which the real node does not do.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:818-828`
  ```haskell
    partialConsensusConfigBabbage =
      praosParams
        { -- For Praos in Babbage (just as in all TPraos eras) we use the
          -- smaller (3k/f vs 4k/f slots) stability window here for
          -- backwards-compatibility. See erratum 17.3 in the Shelley ledger
          -- specs for context.
          praosRandomnessStabilisationWindow =
            SL.computeStabilityWindow
              (SL.unNonZero $ SL.sgSecurityParam genesisShelley)
              (SL.mkActiveSlotCoeff $ SL.sgActiveSlotsCoeff genesisShelley)
        }
  ```
  Contrast the shared default at `Node.hs:720-725` (Conway `:845-847` and Dijkstra `:864-866` take
  `praosParams` unchanged), the sole reader
  `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:519`,
  and the untouched ledger field:
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:788-789`
  ```haskell
      randomnessStabilisationWindow =
        computeRandomnessStabilisationWindow (unNonZero k) (sgActiveSlotCoeff genesis)
  ```
  read only at `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Rupd.hs:112`.
  The TPraos consensus `Globals` set both fields the same way
  (`.../Protocol/TPraos.hs:417-418`), and the TPraos nonce freeze reads the 3k/f one
  (`cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Updn.hs:64`).
- **Consequence if wrong**: the epoch nonce is wrong in Babbage ⇒ chain divergence one epoch later.
  Wrongly propagating the override to `RUPD` diverges the frozen reward inputs and `nesRu` instead.
- **Test vector**: `k = 2160`, `f = 0.05`, epoch first slot `S`.
  Candidate nonce last updated at `S + 302399` in Shelley..**Babbage** (3k/f = 129600) and at
  `S + 259199` in Conway+ (4k/f = 172800). For epoch 208 (`S = 4492800`): 4795199 vs 4751999.
  `RUPD` is unaffected by era: first pulse at `S + 172801` (4665601 for epoch 208) in Shelley,
  Babbage and Conway alike, forced completion from `S + 345601`.
- **Existing golden data**: NONE

---

### RWD-29: The pulse schedule does not affect the result, but `neverpulsed` changes the emitted events
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — the final `RewardUpdate` is provably independent of the pulse schedule, so Bean may compute it in one step; only the emitted event contents are fixed
- **Applies to**: all eras
- **Behaviour**: `pulseSize = max 1 (ceiling (numStakeCreds / (4 * k)))`, and each pulse consumes
  that many entries of the `go` snapshot's active-stake `VMap` in ascending key order. Because
  `startStep` freezes every input, the final `RewardUpdate` is independent of how many pulses ran.
  However `completeRupd` checks `neverpulsed = Map.null prev` and, if the pulser never ran,
  re-emits **all** computed rewards in the `RupdEvent`. Consumers (db-sync) depend on this.
- **Naive-implementation trap**: Reimplementing the pulser faithfully (unnecessary), or emitting
  the delta events differently.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:114`
  ```haskell
      pulseSize = max 1 (ceiling (numStakeCreds %. (knownNonZero @4 `mulNonZero` k)))
  ```
  and `.../PulsingReward.hs:266`
  ```haskell
    let neverpulsed = Map.null prev
        !newevent =
          if neverpulsed -- If we have never pulsed then everything in the computed needs to added to the event
            then Map.unionWith Set.union rs' events'
            else events'
  ```
- **Consequence if wrong**: only events/indexers diverge; ledger state is identical.
- **Test vector**: force `RewardsTooLate` from `SNothing` (a block gap spanning the whole window);
  the single emitted `RupdEvent` must contain the complete reward map.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rewards.hs:821` ("delta events mirror reward updates")

---

### RWD-30: `NEWEPOCH` is a complete no-op unless the signalled epoch is exactly `succ nesEL`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — applying the boundary once per epoch rather than once per jump decides the entire post-gap state
- **Applies to**: all eras
- **Behaviour**: `if eNo /= succ eNoL then pure src`. Nothing rotates: no snapshot, no reward
  application, no `nesBprev` update, no MIR. In Conway the no-op branch still pulses the DRep
  pulser and predicts future pparams. Consensus guarantees `TICK` is applied for every slot, so
  `eNo` advances by one; but a reimplementation that "fast-forwards" the ledger to the slot of the
  next block must apply the boundary once per epoch, not once per jump.
- **Naive-implementation trap**: Ticking straight from slot `s` to slot `s'` several epochs later
  and calling the boundary logic once (or with `eNo = epoch(s')`). With this rule, that either
  silently does nothing or collapses N boundaries into one.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/NewEpoch.hs:155`
  ```haskell
    if eNo /= succ eNoL
      then pure src
      else do
  ```
  Conway variant with the extra pulsing:
  `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/NewEpoch.hs:161`
  ```haskell
    if eNo /= succ eL
      then
        pure $
          nes
            & newEpochStateDRepPulsingStateL %~ pulseDRepPulsingState
            & newEpochStateGovStateL %~ predictFuturePParams
  ```
- **Consequence if wrong**: catastrophic divergence after any long block gap.
- **Test vector**: from `nesEL = 10`, apply `NEWEPOCH` with signal `12`. Expected: the state is
  returned unchanged except (in Conway) for the pulser. Then apply `11` then `12` and compare.
- **Existing golden data**: NONE

---

### RWD-31: Blocks minted in OVERLAY (OBFT) slots are NOT counted in `blocksMade`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — overlay slots change `blocksTotal`, hence every pool's apparent performance and pot
- **Applies to**: all eras (only non-trivial while `d > 0`)
- **Behaviour**: `incrBlocks` increments the issuer's counter only when the slot is not an overlay
  slot. `isOverlaySlot firstSlot d slot = ceiling (s*d) < ceiling ((s+1)*d)` where
  `s = slot - firstSlot`, computed in exact `Rational`. With `d = 0` no slot is an overlay slot;
  with `d = 1` every slot is. Both `blocksN` (the per-pool count) and `blocksTotal` (the sum) are
  therefore counts of *non-overlay* blocks only, and `expectedBlocks` uses the matching `(1-d)`
  factor.
- **Naive-implementation trap**: Counting every block. During the Shelley-to-Alonzo decentralisation
  ramp (d from 1.0 down to 0) this inflates `blocksTotal`, deflating every `beta` and hence every
  apparent performance.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:303`
  ```haskell
  incrBlocks block firstSlot d blocksMade@(BlocksMade blocksMadeMap)
    | isOverlay = blocksMade
    | otherwise = BlocksMade $ Map.insertWith (+) hkAsStakePool 1 blocksMadeMap
    where
      bhSlot = block ^. slotNoBlockHeaderL
      isOverlay = isOverlaySlot firstSlot d bhSlot
  ```
  and `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:125`
  ```haskell
  isOverlaySlot firstSlotNo dval slot = step s < step (s + 1)
    where
      s = fromIntegral $ slot -* firstSlotNo
      d = unboundRational dval
      step :: Rational -> Integer
      step x = ceiling (x * d)
  ```
- **Consequence if wrong**: wrong apparent performance -> wrong pool pots for every pre-Alonzo epoch.
- **Test vector**: `d = 1/2`, `firstSlot = 0`. `isOverlaySlot` is `True` for `s = 0, 2, 4, ...`
  (`ceiling(0)=0 < ceiling(0.5)=1`; `ceiling(0.5)=1 == ceiling(1)=1` -> `s=1` is False).
  So exactly the even offsets are overlay slots.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/PoolLifetime.hs` (`ppEx` sets `d = 0.5`)

---

### RWD-32: `blocksMade` is keyed by the raw block-issuer key coerced to a pool hash — genesis delegates land in the same map
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — genesis-delegate blocks are counted in `blocksTotal`, so filtering them changes every `beta` and every pot
- **Applies to**: all eras
- **Behaviour**: `hkAsStakePool = coerceKeyRole $ block ^. blockIssuerBlockHeaderG`. The ledger
  makes no attempt to distinguish a stake-pool cold key from a genesis-delegate key. The comment
  says the overhead is "7 counts" and is accepted. Those entries are never looked up in
  `mkPoolRewardInfo` (they are not in the snapshot's pool map) but they **do** contribute to
  `blocksTotal` and therefore to every pool's `beta`.
- **Naive-implementation trap**: Filtering `blocksMade` to known pools when computing `blocksTotal`.
  Under `d > 0` a genesis delegate can also mint in a *non*-overlay slot (it holds real stake), and
  such a block must be counted in the total.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:308`
  ```haskell
      -- Note that this may not actually be a stake pool - it could be a
      -- genesis key delegate. However, this would only entail an overhead
      -- of 7 counts, and it's easier than differentiating here.
      hkAsStakePool = coerceKeyRole $ block ^. blockIssuerBlockHeaderG
  ```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:132`
  ```haskell
      blocksMade = fromIntegral $ Map.foldr (+) 0 b' :: Integer
  ```
- **Consequence if wrong**: `blocksTotal` too small -> every `beta` too large -> all pots too large.
- **Test vector**: a `BlocksMade` map with one entry for a key hash that is not a registered pool.
  `blocksTotal` must include it; `mkPoolRewardInfo` is never called for it.
- **Existing golden data**: NONE

---

### RWD-33: `POOLREAP` activates `futureStakePoolParams` BEFORE selecting the retiring set, and silently drops futures with no current pool
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the activate-then-retire order sets the pool parameters that pay a whole epoch of rewards and the deposit that is refunded
- **Applies to**: all eras (Conway and Dijkstra reuse `Shelley.POOLREAP`)
- **Behaviour**: order inside `poolReapTransition`:
  1. compute `danglingVRFKeyHashes` (VRF hashes replaced by a re-registration);
  2. `psStakePools := merge dropMissing preserveMissing (futures overwrite current)` and
     `psFutureStakePoolParams := empty` — a future entry whose pool is **not** in `psStakePools` is
     dropped (`Map.dropMissing` on the future side);
  3. `retired = { k | psRetiring ! k == e }` — computed from the **post-activation** state;
  4. refunds, delegation clearing, VRF-map bookkeeping.
  Re-registration preserves the existing deposit and delegator set
  (`mkStakePoolState (currentState ^. spsDepositL) (currentState ^. spsDelegatorsL) futureParams`),
  so a `poolDeposit` protocol-parameter change never retroactively changes an existing pool's
  deposit.
- **Naive-implementation trap**: Applying retirement before activating future params, or replacing
  the whole `StakePoolState` (thereby resetting the deposit or losing the delegator set).
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:150`
  ```haskell
      ps =
        ps0
          { psStakePools =
              Map.merge
                Map.dropMissing
                Map.preserveMissing
                ( Map.zipWithMatched $ \_ futureParams currentState ->
                    mkStakePoolState
                      (currentState ^. spsDepositL)
                      (currentState ^. spsDelegatorsL)
                      futureParams
                )
  ```
- **Consequence if wrong**: wrong pool parameters for the entire following epoch (cost, margin,
  pledge, account address all feed the reward calculation), or a deposit accounting mismatch that
  trips the `POOLREAP` post-condition "Deposit pot must equal obligation".
- **Test vector**: pool `P` registered with `poolDeposit = 500`; raise `poolDeposit` to 1000;
  re-register `P` with new margin; at the next boundary `P`'s deposit must still be 500 and its
  margin the new one.
- **Existing golden data**: `cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:109` ("new pool parameters are adopted at the epoch boundary after re-registration")

---

### RWD-34: Pool deposit refunds go to the account if it is registered, otherwise to the TREASURY; several pools sharing one account are summed
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether a refund reaches an account or the treasury, and by how much the deposit pot falls
- **Applies to**: all eras
- **Behaviour**: `accountRefunds = Map.fromListWith (<>) [(unAccountId (spsAccountId sps), spsDeposit sps) | sps <- retiringPools]`.
  Partitioned by `isAccountRegistered`: `refunds` are added to the account balances
  (`addToBalanceAccounts`); `unclaimedDeposits` are added to the **treasury**. `utxosDeposited` is
  reduced by `unclaimed <> refunded` (the whole amount, both branches).
- **Naive-implementation trap**: (a) sending unclaimed refunds to the reserves; (b) refunding
  per-pool without summing when two retiring pools name the same account (a `Map.fromList` would
  keep only one); (c) forgetting to reduce the deposit pot for the unclaimed half.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:180`
  ```haskell
      accountRefunds :: Map.Map (Credential Staking) (CompactForm Coin)
      accountRefunds =
        Map.fromListWith
          (<>)
          [(unAccountId $ spsAccountId sps, spsDeposit sps) | sps <- Map.elems retiringPools]
  ```
  and `.../PoolReap.hs:214`
  ```haskell
      PoolreapState
        us {utxosDeposited = utxosDeposited us <-> fromCompact (unclaimed <> refunded)}
        a {casTreasury = casTreasury a <+> fromCompact unclaimed}
  ```
- **Consequence if wrong**: treasury/reserves split wrong; deposit-pot invariant assertion fires.
- **Test vector**: two pools `P1`, `P2` with the same account credential `C`, both retiring at epoch
  `e`, deposits 500 each. If `C` registered -> `C.balance += 1000`. If `C` deregistered ->
  `treasury += 1000`, `C` unchanged. In both cases `utxosDeposited -= 1000`.
- **Existing golden data**: the `RetiredPools` event carries `refundPools`/`unclaimedPools`
  (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:196`)

---

### RWD-35: Retirement epoch must satisfy `currentEpoch < e <= currentEpoch + eMax` (both bounds strict/inclusive as written)
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether a retirement certificate is accepted, and the failure's asymmetric CBOR shape is what clients decode
- **Applies to**: all eras
- **Behaviour**: `(cEpoch < e && e <= limitEpoch) ?! StakePoolRetirementWrongEpochPOOL ...` with
  `limitEpoch = addEpochInterval cEpoch (pp ^. ppEMaxL)`. So retiring in the current epoch or any
  past epoch is invalid, and `e == cEpoch + eMax` is valid while `cEpoch + eMax + 1` is not. The
  failure carries two `Mismatch` records (a "greater than" one against `cEpoch` and a
  "less than or equal" one against `limitEpoch`) — note the CBOR encoding drops the first
  `mismatchSupplied` and the decoder reconstructs it from the second (`Pool.hs:157`/`:179`).
- **Naive-implementation trap**: Allowing `e == cEpoch` ("retire now"), or using `<` for the upper
  bound. Also: the failure's serialised shape is asymmetric, so a naive round-trip of the error
  will not match.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:307`
  ```haskell
      RetirePool sppId e -> do
        Map.member sppId psStakePools ?! injectFailure (StakePoolNotRegisteredOnKeyPOOL sppId)
        let maxEpoch = pp ^. ppEMaxL
            limitEpoch = addEpochInterval cEpoch maxEpoch
        (cEpoch < e && e <= limitEpoch)
          ?! injectFailure
            ( StakePoolRetirementWrongEpochPOOL ... )
  ```
- **Consequence if wrong**: a transaction is accepted or rejected differently -> chain divergence.
- **Test vector**: `cEpoch = 100`, `eMax = 18`. `e = 100` -> invalid; `e = 101` -> valid;
  `e = 118` -> valid; `e = 119` -> invalid.
- **Existing golden data**: `cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:282,300`

---

### RWD-36: Re-registering a pool CANCELS a pending retirement and overwrites any pending `futureStakePoolParams`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether a pool retires and which parameters pay the following epoch
- **Applies to**: all eras
- **Behaviour**: `RegPool` for an already-registered `sppId` does three things:
  `psFutureStakePoolParams := Map.insert sppId params` (overwriting an earlier re-registration in
  the same epoch), `psRetiring := Map.delete sppId` (un-retiring it), and (from pv 11) VRF-map
  bookkeeping that removes the VRF of the overwritten future registration. The current
  `psStakePools` entry is untouched, so the *old* parameters remain in force for the rest of the
  epoch and are what the snapshot taken at the boundary records for reward purposes... except that
  `SNAP` runs before `POOLREAP`, so `mark` uses the **old** params and the new params first apply
  to the snapshot taken one boundary later.
- **Naive-implementation trap**: Applying new pool parameters immediately; or letting a
  re-registration leave a scheduled retirement in place.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:296`
  ```haskell
            tellEvent $ injectEvent $ ReregisterPool sppId
            -- This `sppId` is already registered, so we want to reregister it.
            -- That means adding it to the futureStakePoolParams or overriding it  with the new 'poolParams'.
            -- We must also unretire it, if it has been scheduled for retirement.
            -- The deposit does not change.
            pure $
              ps
                & psFutureStakePoolParamsL %~ Map.insert sppId stakePoolParams
                & psRetiringL %~ Map.delete sppId
  ```
- **Consequence if wrong**: a pool that should have retired keeps producing (or vice versa); wrong
  cost/margin used for a whole epoch of rewards.
- **Test vector**: register `P`; `RetirePool P (cur+1)`; in the same epoch re-register `P` with a
  new margin. Expected: `psRetiring` no longer contains `P`; at the next boundary `P` is still
  registered with the new margin; no deposit refund occurred.
- **Existing golden data**: `cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:314,332,340`

---

### RWD-37: Reaping a pool CLEARS the stake-pool delegation of every one of its delegators
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — clearing the delegations sets the next epoch's active stake and every `sigmaA`
- **Applies to**: all eras
- **Behaviour**: `removeStakePoolDelegations (delegsToClear cs retired)` sets
  `stakePoolDelegationAccountStateL := Nothing` for every credential in the retiring pools'
  `spsDelegators`. Those credentials keep their registration, deposit and reward balance but stop
  being *active* stake: they vanish from the next `ActiveStake`, from `ssTotalActiveStake`, and
  earn no further rewards until they re-delegate.
- **Naive-implementation trap**: Leaving the delegation pointing at a now-nonexistent pool. The
  ledger's `resolveActiveInstantStakeCredentials` would then keep counting the stake and
  `mkPoolRewardInfo` would never pay it, silently inflating `ssTotalActiveStake` (and thus
  deflating every `sigmaA`).
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:218`
  ```haskell
        ( cs
            & certDStateL . accountsL
              %~ removeStakePoolDelegations (delegsToClear cs retired)
                . addToBalanceAccounts refunds
            & certPStateL . psStakePoolsL %~ (`Map.withoutKeys` retired)
            & certPStateL . psRetiringL %~ (`Map.withoutKeys` retired)
  ```
  and the assertion at `.../PoolReap.hs:122` ("PoolReap may not create or remove account addresses").
- **Consequence if wrong**: wrong active stake -> wrong `sigmaA` for every pool -> all rewards wrong.
- **Test vector**: pool `P` with delegators `C1`, `C2`; retire `P`. After the boundary,
  `lookupStakePoolDelegation C1 == Nothing`, `C1` still registered, `C1`'s balance unchanged, and
  `C1`'s stake absent from the next snapshot.
- **Existing golden data**: `cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:373` ("retiring a pool clears its delegations")

---

### RWD-38: Delegating to an unregistered pool is a predicate failure; certificate effects are sequential within a transaction and across transactions in a block
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — sequential certificate application decides which transactions are valid
- **Applies to**: all eras (Shelley `DelegStakeTxCert`, Conway `ConwayDelegCert`/`ConwayRegDelegCert`)
- **Behaviour**: Shelley's `DELEG` checks `Map.member stakePool (psStakePools ...)` against the
  **current, incrementally updated** `PState` — so a `RegPool` certificate earlier in the *same*
  transaction makes a later `DelegStake` valid. `DELEGS` applies certificates strictly in list
  order (implemented as a right-recursive descent that processes the prefix first). `LEDGERS`
  applies transactions in block order. A pool that is *scheduled to retire* is still in
  `psStakePools`, so delegating to it succeeds. A pool that has been *reaped* is not.
- **Naive-implementation trap**: Validating all certificates against the transaction's initial
  state (batch validation), or against the block's initial state. Both change which transactions
  are valid.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:328`
  ```haskell
      DelegStakeTxCert cred stakePool -> do
        -- validate that target pool is registered
        Map.member stakePool (psStakePools (certState ^. certPStateL))
          ?! DelegateeNotRegisteredDELEG stakePool
  ```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Delegs.hs:197`
  ```haskell
    case certificates of
      Empty -> pure certState
      gamma :|> txCert -> do
        certState' <-
          trans @(DELEGS era) $ TRC (env, certState, gamma)
  ```
- **Consequence if wrong**: differing transaction validity -> chain divergence.
- **Test vector**: one transaction with certificates `[RegPool P, RegStake C, DelegStake C P]` ->
  valid. Reorder to `[DelegStake C P, RegPool P, RegStake C]` -> invalid with
  `DelegateeNotRegisteredDELEG P` **and** `StakeDelegationImpossibleDELEG C`.
- **Existing golden data**: `cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/DelegSpec.hs`

---

### RWD-39: De-registering a stake credential with a non-zero reward balance is INVALID; withdrawals are drained before certificates run
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides transaction validity and whether ada is created or destroyed
- **Applies to**: all eras
- **Behaviour**: `UnRegTxCert` fails with `StakeKeyNonZeroAccountBalanceDELEG` if the account
  balance is non-zero. The `LEDGER` rule drains withdrawals from the accounts **before** invoking
  `DELEGS`, so the canonical "withdraw everything and deregister" transaction works. Withdrawals
  must additionally drain the account *completely*: a partial withdrawal is rejected
  (`ShelleyIncompleteWithdrawals`), and a withdrawal naming an unregistered account is rejected
  (`ShelleyWithdrawalsMissingAccounts`). Conway keeps the same balance rule
  (`StakeKeyHasNonZeroAccountBalanceDELEG`) and adds refund-amount checks.
- **Naive-implementation trap**: Allowing de-registration and sweeping the balance somewhere
  (treasury/reserves); or applying certificates before withdrawals, which would make the standard
  wallet transaction invalid.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:337`
  ```haskell
    let withdrawals = tx ^. bodyTxL . withdrawalsTxBodyL
    testIncompleteAndMissingWithdrawals (certState ^. certDStateL . accountsL) withdrawals
    certState' <-
      trans @(EraRule "DELEGS" era) $
        TRC
          ( DelegsEnv slot curEpochNo txIx pp tx account
          , certState & certDStateL . accountsL %~ drainAccounts withdrawals
  ```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:316`
  (`failOnJust checkStakeKeyHasZeroRewardBalance StakeKeyNonZeroAccountBalanceDELEG`).
- **Consequence if wrong**: differing transaction validity; or ada created/destroyed.
- **Test vector**: account `C` with balance 700. Tx A: `[UnRegTxCert C]`, no withdrawal -> invalid.
  Tx B: withdrawal `{C -> 700}` + `[UnRegTxCert C]` -> valid, `C` removed, deposit refunded.
  Tx C: withdrawal `{C -> 300}` -> invalid (`ShelleyIncompleteWithdrawals`).
- **Existing golden data**: `cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/DelegSpec.hs`

---

### RWD-40: MIR to unregistered credentials is SILENTLY DROPPED at the epoch boundary, and the whole MIR is all-or-nothing
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides who is paid from the MIR pots and whether the pots move at all
- **Applies to**: Shelley..Babbage (`MIR` rule; Conway has no MIR rule at all)
- **Behaviour**: `MIR` intersects the pending instantaneous-rewards maps with the *current* accounts
  map — entries for credentials that were registered when the certificate was posted but have since
  deregistered are dropped, and their coin simply stays in the pot. Then a single guard
  `totR <= availableReserves && totT <= availableTreasury` (computed on the **filtered** totals and
  on `pot + delta`) decides: if it holds, both pots are debited and `addToBalanceAccounts` credits
  `Map.unionWith (<>) irwdR irwdT` (a credential receiving from both pots gets the sum); if it
  fails, **nothing** is paid, the pot-to-pot deltas are also discarded, and `dsIRewards` is reset to
  empty either way.
- **Naive-implementation trap**: Paying unregistered targets (creating accounts — explicitly
  forbidden by the rule's post-condition "MIR may not create or remove account addresses"); or
  paying the reserves part when only the treasury part overflows.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Mir.hs:116`
  ```haskell
        irwdR = iRReserves (dsIRewards ds) `Map.intersection` accountsMap
        irwdT = iRTreasury (dsIRewards ds) `Map.intersection` accountsMap
        totR = fold irwdR
        totT = fold irwdT
        availableReserves = reserves `addDeltaCoin` deltaReserves (dsIRewards ds)
        availableTreasury = treasury `addDeltaCoin` deltaTreasury (dsIRewards ds)
        update = Map.unionWith (<>) irwdR irwdT :: Map.Map (Credential Staking) Coin
    if totR <= availableReserves && totT <= availableTreasury
  ```
- **Consequence if wrong**: reserves/treasury and account balances all wrong.
- **Test vector**: MIR of `{C1 -> 100, C2 -> 200}` from reserves plus `{C1 -> 50}` from treasury,
  where `C2` deregisters before the boundary. Expected: `C1` gains 150, `C2` gains nothing,
  reserves fall by 100 (not 300), treasury falls by 50.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/Mir.hs`

---

### RWD-41: MIR certificate accumulation semantics change at protocol version 5 (override -> add, negatives allowed, pot-to-pot transfers)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — override-versus-add decides the MIR payout and the pot balances either side of pv 5
- **Applies to**: `pvMajor <= 4` vs `pvMajor > 4` (`hardforkAlonzoAllowMIRTransfer`)
- **Behaviour**:
  - pv <= 4: `all (>= mempty) credCoinMap ?! MIRNegativesNotCurrentlyAllowed`, then
    `Map.union credCoinMap' instantaneousRewards` — a **left-biased** union, so a new certificate
    **overrides** any pending amount for the same credential. `available = potAmount` (the raw pot,
    ignoring pending pot-to-pot deltas, which cannot exist). `SendToOppositePotMIR` always fails
    with `MIRTransferNotCurrentlyAllowed`.
  - pv > 4: `Map.unionWith (<>)` — amounts are **added**, negatives are allowed as long as the sum
    per credential stays `>= 0` (`MIRProducesNegativeUpdate`). `available = potAmount + delta`.
    `SendToOppositePotMIR c` requires `c >= 0` (`MIRNegativeTransfer`) and
    `c <= availableAfterMIR pot ...` (`InsufficientForTransferDELEG`), and adjusts
    `iRDeltaReserves`/`iRDeltaTreasury` symmetrically.
  In both cases the guard is on the **total of the whole accumulated map**
  (`requiredForRewards = fold combinedMap <= available`), not on the increment.
- **Naive-implementation trap**: Always adding. In Shelley/Allegra/Mary two MIR certificates for the
  same credential in the same epoch must *not* be summed.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:392`
  ```haskell
            if hardforkAlonzoAllowMIRTransfer pv
              then do
                let cm = Map.unionWith (<>) credCoinMap' instantaneousRewards
                all (>= mempty) cm ?! MIRProducesNegativeUpdate
                pure (cm, potAmount `addDeltaCoin` delta)
              else do
                all (>= mempty) credCoinMap ?! MIRNegativesNotCurrentlyAllowed
                pure (Map.union credCoinMap' instantaneousRewards, potAmount)
  ```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/NewEpochState.hs:37`
  ```haskell
  availableAfterMIR ReservesMIR as ir =
    casReserves as `addDeltaCoin` deltaReserves ir <-> fold (iRReserves ir)
  ```
- **Consequence if wrong**: wrong MIR payouts and wrong pot balances.
- **Test vector**: two MIR-from-reserves certs in the same epoch, both `{C -> 100}`.
  pv4 -> `C` receives 100. pv5 -> `C` receives 200.
  Boundary: pv5, certs `{C -> 100}` then `{C -> -100}` -> `C` receives 0 (valid);
  `{C -> 100}` then `{C -> -101}` -> `MIRProducesNegativeUpdate`.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/MirTransfer.hs`

---

### RWD-42: MIR certificates have a hard slot deadline of ONE stability window before the next epoch
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the deadline decides whether a MIR-carrying transaction is accepted
- **Applies to**: Shelley..Babbage
- **Behaviour**: `checkSlotNotTooLate` requires
  `slot < epochInfoFirst(currentEpoch + 1) - stabilityWindow`, where `stabilityWindow` is `3k/f`
  (not the `4k/f` randomness window). Note the subtraction uses `*-` (saturating at 0).
- **Naive-implementation trap**: Using `randomnessStabilisationWindow`, or `2 * stabilityWindow`
  (which is the `pointOfNoReturn` used for protocol-parameter updates —
  `getTheSlotOfNoReturn` at `libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:113`), or `<=`.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:438`
  ```haskell
  checkSlotNotTooLate slot curEpochNo = do
    sp <- liftSTS $ asks stabilityWindow
    ei <- liftSTS $ asks epochInfoPure
    let firstSlot = epochInfoFirst ei newEpoch
        tooLate = firstSlot *- Duration sp
        newEpoch = addEpochInterval curEpochNo (EpochInterval 1)
    tellEvent (DelegNewEpoch newEpoch)
    slot < tooLate ?! MIRCertificateTooLateinEpochDELEG (Mismatch slot tooLate)
  ```
- **Consequence if wrong**: differing transaction validity.
- **Test vector**: `k = 2160`, `f = 1/20` -> `stabilityWindow = 129600`. Epoch `e+1` first slot
  `S`. A MIR cert at slot `S - 129601` is valid; at `S - 129600` it is not.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/Mir.hs`

---

### RWD-43: `Likelihood`/`LogWeight` use 32-bit `Float`, `applyDecay` multiplies by the `Float` constant 0.9, and `<>` normalises by subtracting the minimum
- **Severity**: INTEROP (serialised in `NewEpochState`; not consensus-relevant by itself)
- **Verified**: CONFIRMED by review 2026-09-03; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — no rule reads `esNonMyopic`: `EPOCH` and `MIR` only carry the field through (`Rules/Epoch.hs:149`, `Rules/Mir.hs:104`) and its sole consumer is `getNonMyopicMemberRewards` in `API/Wallet.hs:217`, the field being documented in-source as absent from the formal specification (`LedgerState/Types.hs:71-73`). No reward amount, no pot and no verdict moves; a `double` port hands a wallet different pool-ranking numbers and a harness a different serialised `NewEpochState`.
- **Applies to**: all eras
- **Behaviour**: `LogWeight` wraps a `Float`. `likelihood` computes
  `l x = n * log x + m * log (1 - t*x)` in `Double` at the 100 sample points
  `(i + 0.5)/100, i = 0..99`, then `realToFrac`s each to `Float`. `Likelihood`'s `Semigroup` is
  pointwise `Float` addition followed by `normalizeLikelihood` (subtract the minimum element).
  `applyDecay 0.9` multiplies every `Float` log-weight by `0.9 :: Float`. `updateNonMyopic` decays
  the previous epoch's likelihood and appends the new one; a pool with no history starts from
  `mempty` (100 zeros). `m = slotsPerEpoch - blocks`, computed as `Word64` subtraction.
- **Naive-implementation trap**: Using `double` throughout, or computing `log` with a different
  libm. The `NonMyopic` field is part of the serialised `NewEpochState`, so any bit difference
  shows up in state hashes / snapshot comparisons even though it never affects a reward amount.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/PoolRank.hs:134`
  ```haskell
  samplePositions :: StrictSeq Double
  samplePositions = (\x -> (x + 0.5) / 100.0) <$> StrictSeq.fromList [0.0 .. 99.0]
  ```
  `.../PoolRank.hs:168`
  ```haskell
      n = fromIntegral blocks
      m = fromIntegral $ unEpochSize slotsPerEpoch - fromIntegral blocks
      l :: Double -> Double
      l x = n * log x + m * log (1 - t * x)
      sample position = LogWeight (realToFrac $ l position)
  ```
  `.../PoolRank.hs:175`
  ```haskell
  applyDecay decay (Likelihood logWeights) = Likelihood $ mul decay <$> logWeights
    where
      mul x (LogWeight f) = LogWeight (x * f)
  ```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:308`
  (`decayFactor :: Float ; decayFactor = 0.9`).
- **Consequence if wrong**: serialised-state / snapshot mismatch; incorrect wallet pool rankings.
- **Test vector**: `blocks = 1`, `slotsPerEpoch = 100`, `t = 0.01`. Compute
  `l 0.005 = 1*log 0.005 + 99*log(1 - 0.01*0.005)` in `double`, narrow to `float`. Then
  `applyDecay 0.9` and check the exact IEEE-754 single-precision bit pattern.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/PoolLifetime.hs:684` (`alicePerfEx8`) and `:916` (`applyDecay decayFactor alicePerfEx8 <> epoch4Likelihood`)

---

### RWD-44: `leaderProbability` for the likelihood uses `sigma` over TOTAL stake, not the active-stake ratio used for actual leader election
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the under-estimating `sigma` is wrong, but it is what the serialised `NonMyopic` contains; "fixing" it changes ledger state
- **Applies to**: all eras
- **Behaviour**: `startStep` calls `leaderProbability asc sigma (pr ^. ppDG)` where `sigma` is
  `poolRelativeStake = poolStake / totalStake` (circulation). Actual leader election uses
  `individualPoolStake = poolStake / ssTotalActiveStake`. The two differ by the ratio
  circulation/active-stake (~1.3-1.6 on mainnet), so the stored `Likelihood` systematically
  under-estimates each pool's chance of minting. This only affects `NonMyopic` (wallet ranking and
  serialised state), never a reward amount.
- **Naive-implementation trap**: "Fixing" it to use the active-stake ratio. That changes the
  serialised `NonMyopic` and any state hash.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:161`
  ```haskell
      getSigma = unStakeShare . poolRelativeStake
      makeLikelihoods = \case
        -- This pool produced no blocks this epoch
        Left (StakeShare sigma) ->
          likelihood 0 (leaderProbability asc sigma $ pr ^. ppDG) slotsPerEpoch
        -- This pool produced at least one block this epoch
        Right info ->
          likelihood (poolBlocks info) (leaderProbability asc (getSigma info) $ pr ^. ppDG) slotsPerEpoch
  ```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/PoolRank.hs:126`
  ```haskell
  leaderProbability activeSlotCoeff relativeStake decentralizationParameter =
    (1 - (1 - asc) ** s) * (1 - d')
  ```
  (note: `**` here is Haskell's `Double` power, **not** the `non-integral` `(***)`.)
- **Consequence if wrong**: serialised-state mismatch.
- **Test vector**: pool with `poolStake/totalStake = 0.001` and `poolStake/activeStake = 0.0016`.
  The likelihood must be built from `0.001`.
- **Existing golden data**: `.../Examples/PoolLifetime.hs:684` computes `relativeStake` as
  `stake % (maxLLSupply - reserves7)` — i.e. over circulation.

---

### RWD-45: `non-integral` `exp'`/`ln'`/`(***)` operate on a 34-decimal-digit fixed-point type with a hand-rolled continued fraction and Taylor series
- **Severity**: CONSENSUS-CRITICAL (via the VRF leader check; the reward code itself uses `Double`)
- **Verified**: CORRECTED by review 2026-09-03 — the corpus has six fields with a two-valued `GT`/`LT` verdict, and the rounding is floor, not truncation
- **Deviation**: MUST-INHERIT — the fixed-point `exp'`/`ln'` error *is* the leader-election threshold; a more accurate implementation elects different leaders
- **Applies to**: all eras
- **Behaviour**: `FixedPoint = Data.Fixed.Fixed E34` (`resolution = 10^34`), so every arithmetic
  operation rounds toward **negative infinity** to 1e-34 — GHC's `Data.Fixed` instances go through
  `div` for `*` and `/` and through `floor` for `fromRational`. See PRA-03, which is the finding that
  states this; an earlier revision of this entry said "truncates toward zero", which contradicted it
  and was wrong. (The distinction only bites on negative operands, which is exactly where the leader
  check lives: `x = -fromRational sigma * c`.) The library's own epsilon is `eps = 1e-24`
  (`NonIntegral.hs:59`), used as the convergence threshold for both the continued fraction and the
  Taylor series, with a hard iteration cap of 1000.
  - `a *** b = exp' (b * ln' a)`, with short-circuits `b == 0 -> 1`, `a == 0 -> 0`, `a == 1 -> 1`.
  - `ln' x = n + lncf 1000 x'` where `(n, x') = splitLn x`, `n = findE (exp' 1) x` found by
    doubling bounds then bisection, `x' = x / e^n - 1`.
  - `exp' x = ipow x' n` where `(n, x_) = scaleExp x = (ceiling x, x / ceiling x)` and
    `x' = taylorExp 1000 1 x_ 1 1 1`; negative `x` is handled as `1 / exp' (-x)`.
  - `taylorExpCmp bound cmp x` early-exits with `ABOVE`/`BELOW` using a Lagrange error term, and
    returns `MaxReached` after 1000 iterations. The consensus leader check maps
    `MaxReached -> False` (not a leader).
- **Naive-implementation trap**: `Math.pow`/`Math.exp`/`Math.log` on `double`. `double` has ~15-16
  significant decimal digits; the fixed-point type has 34 and the algorithm's own error bound is
  1e-24. For the VRF leader check the comparison is against `certNatMax / (certNatMax - certNat)`
  with `certNatMax = 2^512` for the standard VRF output size — a `double` cannot represent the
  operands at all. Second trap: forgetting `MaxReached -> False`.
- **Evidence**: `cardano-ledger/libs/non-integral/src/Cardano/Ledger/NonIntegral.hs:24`
  ```haskell
  (***) :: (RealFrac a, Enum a, Show a) => a -> a -> a
  a *** b
    | b == 0 = 1
    | a == 0 = 0
    | a == 1 = 1
    | otherwise = exp' (b * ln' a)
  ```
  `.../NonIntegral.hs:176`
  ```haskell
  exp' x
    | x < 0 = 1 / exp' (-x)
    | otherwise = ipow x' n
    where
      (n, x_) = scaleExp x
      x' = taylorExp 1000 1 x_ 1 1 1
  ```
  and `cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:389`
  ```haskell
      else case taylorExpCmp 3 recip_q x of
        ABOVE _ _ -> False
        BELOW _ _ -> True
        MaxReached _ -> False
  ```
- **Consequence if wrong**: wrong leader-election decisions -> chain divergence (the most severe
  possible failure mode).
- **Test vector**: use the shipped 100k-line golden corpus. Input file lines are `x a b`, each an
  integer scaled by 1e34. **Result file lines have SIX whitespace-separated fields**, not five:
  ```
  exp'(x)   -ln'(a)   1-(1-f)***b   <Taylor approximation>   <GT|LT>   <iterations>
  ```
  with `f` hard-wired to `1/10` by the corpus generator and the first four printed with exactly 34
  fractional digits. The third field is the leader-election threshold itself; the fourth is the Taylor
  accumulator at the moment the comparison decided.
  The verdict field is **two-valued: only `LT` or `GT` ever appear** (`LT` means "is leader", and
  100 000 of 100 000 rows are one or the other). It is *not* `ABOVE`/`BELOW`/`MaxReached`: the
  generator prints `res.estimate == LT ? "LT" : "GT"`
  (`reference/non_integral_test.cpp:159-161`), folding every non-`LT` outcome — including a
  genuinely undecided comparison — into `GT`. **So this corpus gives no coverage of the comparison's
  third state.** Passing all 100 000 rows says nothing about how an implementation handles an
  undecided result; test that separately, and check what the caller does with it (the leader check
  maps `MaxReached` to "not leader").
  Second caveat: the printed digits come from `mpz_tdiv_qr` (`non_integral_test.cpp:10-29`), which
  truncates sign-magnitude, while the computation floors. Every value in this corpus is non-negative,
  so the two agree here — do **not** infer the computation's rounding direction from the printed
  text (see PRA-03).
  Example first input line:
  `316062503231783982496461919898042368 5865013193009163321692591692447744 1895918630561931913234392819957760`
  Example first output line (all six fields):
  `53262323617465.7447904084995145700716043256147105 0.5335803614437092257576190187695274 0.0197773080577809000171249624626691 1.0199754964561285025944175825768071 GT 1`
  A floor-semantics model reproduces this line digit for digit, so for non-negative operands the C
  reference and GHC `Data.Fixed` agree; the corpus is not a witness for negative-dividend division,
  which the leader check never performs.
  A committed 200-case sample and the full field/verdict description live at
  `conformance/vectors/rewards/RWD-45.json`, extracted by
  `conformance/generators/extract_non_integral.py`.
- **Existing golden data**: `cardano-ledger/libs/non-integral/reference/golden_tests.txt` and
  `cardano-ledger/libs/non-integral/reference/golden_tests_result.txt` (100 000 cases each;
  94 900 `GT` / 5 100 `LT`); generator at
  `cardano-ledger/libs/non-integral/reference/non_integral_test.cpp` over `non_integral.c` (GMP).
  Note **no Haskell test consumes this corpus** — there is no reference to `golden_tests` anywhere
  under `libs/non-integral` — so agreement between `Cardano.Ledger.NonIntegral` and the corpus is
  itself worth asserting rather than assuming. Haskell-side coverage is property tests only:
  `cardano-ledger/libs/non-integral/test/Tests/Cardano/Ledger/NonIntegral.hs`
  (`epsD = 1e-12` for `Double`, `epsFP = 1e-16` for `FixedPoint`).

---

### RWD-46: Folded into PRA-02
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into PRA-02; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: nothing — this entry duplicated PRA-02 (`09-praos-vrf-nonces-opcert.md`), same
  claim and same evidence line (`BaseTypes.hs:742`).
- **Behaviour**: See **PRA-02**, which carries the recomputed constants, the exact-floor comparison
  and the consumer map. Nothing in this entry was wrong; it was simply the same finding twice.
- **Naive-implementation trap**: See PRA-02.
- **Evidence**: See PRA-02 (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:742`).
- **Consequence if wrong**: See PRA-02.
- **Test vector**: See PRA-02 (`unActiveSlotLog` for `f` in `{1/20, 1/10, 1/2, 1}`, each paired with
  the exact floor a correct `ln` would give).
- **Existing golden data**: See PRA-02. The `golden_tests_result.txt` second column is `-ln'(a)` and
  can be used to validate `ln'` at arbitrary points (RWD-45).

---

### RWD-47: In Conway, treasury withdrawals, gov-action deposit refunds and donations are applied AFTER `SNAP`, so SPO voting stake lags DRep voting stake by one epoch (issue #5014)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the Conway SNAP-ordering bug (#5014) sets the SPO voting stake and the mark snapshot, and must be reproduced rather than fixed
- **Applies to**: Conway (bug present); Dijkstra (fixed by moving `SNAP` last)
- **Behaviour**: `Conway.EPOCH` runs `SNAP` first, then `POOLREAP`, then `applyEnactedWithdrawals`
  (crediting registered accounts from the treasury), then `returnProposalDeposits`. Everything
  after `SNAP` is invisible to the `mark` snapshot just taken, so it first appears one boundary
  later. Because SPO voting stake is derived from `ssStakeMarkPoolDistr` while DRep voting stake is
  derived from the live accounts, they disagree by exactly the refunded/withdrawn amount for one
  epoch. Withdrawals to *unregistered* accounts are silently skipped and the coin stays in the
  treasury.
- **Naive-implementation trap**: Computing the snapshot at the very end of the boundary (the
  Dijkstra behaviour) in a Conway node.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:290`
  (SNAP), `:293` (POOLREAP), `:304` (`applyEnactedWithdrawals`), and `:227`
  ```haskell
        successfulWithdrawls =
          Map.mapMaybeWithKey
            (\cred w -> compactCoinOrError w <$ guard (isAccountRegistered cred accounts))
            enactedWithdrawals
        chainAccountState' =
          chainAccountState
            & casTreasuryL %~ (<-> fromCompact (fold successfulWithdrawls))
  ```
  vs `cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs:232` (SNAP last).
  Reproductions: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/SnapSpec.hs:187,199,205,211`.
- **Consequence if wrong**: wrong SPO voting stake (governance outcomes) and wrong stake snapshot
  -> wrong rewards two epochs later.
- **Test vector**: `setupWithdrawalScenario` in the cited spec: enact a 1 000 000 treasury
  withdrawal to a credential delegated to pool `P`. Immediately after the boundary,
  `drepVotingStake - spoVotingStake == Coin 1_000_000`; one epoch later they are equal.
- **Existing golden data**: the four `SnapSpec` "Reproduces #5014" tests plus their Dijkstra
  counterparts.

---

### RWD-48: Dijkstra adds a `maxPledgeLeverage` cap to `maxPool'` (CIP-50); it is `SNothing` in every earlier era
- **Severity**: CONSENSUS-CRITICAL (Dijkstra), COSMETIC earlier
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the leverage cap changes `sigma'` and hence every Dijkstra pool pot
- **Applies to**: Dijkstra onwards
- **Behaviour**: `maxPool'` takes a `MaxPledgeLeverage = StrictMaybe NonNegativeInterval`.
  `SNothing` leaves `sigma' = min sigma z0` (original Shelley behaviour); `SJust l` additionally
  applies `min (unboundRational l * pR)` — i.e. the pool's effective relative stake is capped at
  `l` times its relative pledge. `EraPParams`'s default `ppMaxPledgeLeverageG` is
  `const (MaxPledgeLeverage SNothing)` for every era `AtMostEra "Conway"`, and the parameter is
  encoded as a nullable CBOR field.
- **Naive-implementation trap**: Hard-coding `sigma' = min sigma z0` and then having to retrofit
  when Dijkstra ships; or applying the cap when the parameter is unset.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:132`
  ```haskell
      sigma' =
        min sigma z0 -- original Shelley behavior
          & case unMaxPledgeLeverage maxPledgeLeverage of
            SNothing -> id
            SJust l -> min (unboundRational l * pR) -- Dijkstra CIP-50 behavior
  ```
  and `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:509`
  ```haskell
    ppMaxPledgeLeverageG :: SimpleGetter (PParams era) MaxPledgeLeverage
    default ppMaxPledgeLeverageG ::
      AtMostEra "Conway" era => SimpleGetter (PParams era) MaxPledgeLeverage
    ppMaxPledgeLeverageG = L.to (const (MaxPledgeLeverage SNothing))
  ```
  Changelog: `cardano-ledger/eras/shelley/impl/CHANGELOG.md:9` ("Cap the reward pot of an
  over-leveraged stake pool in `mkPoolRewardInfo`").
- **Consequence if wrong**: over-leveraged pools paid too much (Dijkstra) or all pools underpaid
  (if applied too early).
- **Test vector**: `l = 10`, `pR = 1/20000`, `z0 = 1/500`, `sigma = 1/1000`.
  `min sigma z0 = 1/1000`; `l * pR = 1/2000` -> `sigma' = 1/2000`. With `SNothing`,
  `sigma' = 1/1000`. Both feed `maxPool'` as in RWD-08.
- **Existing golden data**: NONE yet

---

### RWD-49: `ssTotalActiveStake` is clamped to a minimum of 1 lovelace, and the empty snapshot uses that clamp
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the 1-lovelace clamp is the denominator of every stake ratio, and the omitted field must be recomputed on decode to match the serialised form
- **Applies to**: all eras
- **Behaviour**: `sumAllActiveStake` returns `NonZero Coin`, defaulting to `knownNonZeroCoin @1`
  when the active-stake map is empty. `emptySnapShot` uses the same default. This value is the
  denominator of `sigmaA` and of `spssStakeRatio`, so on a snapshot with no active stake every
  ratio is `poolStake / 1` rather than a division by zero. Note also that `ssTotalActiveStake` is
  **not serialised** — the `SnapShot` CBOR encoder writes only `ssActiveStake` and
  `ssStakePoolsSnapShot`, and the value is recomputed on decode.
- **Naive-implementation trap**: Serialising the total, or using 0 and guarding at each use site
  (which yields ratio 0 instead of ratio `poolStake`).
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/Stake.hs:157`
  ```haskell
  sumAllActiveStake :: ActiveStake -> NonZero Coin
  sumAllActiveStake (ActiveStake m) =
    VMap.foldMap (fromCompact . unNonZero . swdStake) m `nonZeroOr` knownNonZeroCoin @1
  ```
  and `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:312`
  ```haskell
  instance EncCBOR SnapShot where
    encCBOR ss@(SnapShot _ _ _) =
      let SnapShot {..} = ss
       in encodeListLen 2
            <> encCBOR ssActiveStake
            -- `ssTotalActiveStake` is ommitted on purpose
            <> encCBOR ssStakePoolsSnapShot
  ```
- **Consequence if wrong**: division-by-zero crash or wrong ratios on an empty/near-empty chain;
  serialisation mismatch.
- **Test vector**: empty `ActiveStake` -> `ssTotalActiveStake == Coin 1`. Round-trip a `SnapShot`
  through CBOR and check the total is recomputed, not read.
- **Existing golden data**: the legacy 3-field `SnapShot` decoder at
  `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:332` documents the
  older on-disk shape (`[Stake, Delegations, StakePoolsSnapShot]`) that a reimplementation must
  still be able to read.

---

### RWD-50: `mark`/`markPoolDistr` are deliberately LAZY and are forced only by `TICK`, never by `TICKF`
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — laziness is an evaluation strategy, not a value: Bean may force the mark snapshot eagerly as long as `ssStakeMarkPoolDistr` equals `calculatePoolDistr ssStakeMark` and `nesPd` is the pre-SNAP mark
- **Applies to**: all eras
- **Behaviour**: `SnapShots` keeps `ssStakeMark` and `ssStakeMarkPoolDistr` lazy
  (`AllowThunksIn '["ssStakeMark", "ssStakeMarkPoolDistr"]`), and `TICK` explicitly forces both so
  the cost is paid once per epoch on the block-application path. `TICKF` (the consensus
  ledger-view forecast path) deliberately does **not** force them, so that a forecast across an
  epoch boundary need not compute the snapshot. `ssStakeMarkPoolDistr` is also not serialised and
  is recomputed by `calculatePoolDistr` on decode.
- **Naive-implementation trap**: In a strict language this is a pure performance concern, but the
  *semantic* consequence matters: `ssStakeMarkPoolDistr` must be exactly
  `calculatePoolDistr ssStakeMark`, and `nesPd` must be taken from the memoized field rather than
  recomputed from `ssStakeSet` at a different point in the rule (they are equal only because of
  the SNAP rotation — see the comment quoted in RWD-20).
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Tick.hs:265`
  ```haskell
    -- Here we force the evaluation of the mark snapshot
    -- and the per-pool stake distribution.
    -- We do NOT force it in the TICKF and TICKN rule
    -- so that it can remain a thunk when the consensus
    -- layer computes the ledger view across the epoch boundary.
    let !_ = ssStakeMark . esSnapshots . nesEs $ nes1
        !_ = ssStakeMarkPoolDistr . esSnapshots . nesEs $ nes1
  ```
  and `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:396`
  ```haskell
      let ssStakeMarkPoolDistr = calculatePoolDistr ssStakeMark
      pure SnapShots {ssStakeMark, ssStakeMarkPoolDistr, ssStakeSet, ssStakeGo, ssFee}
  ```
  See also ADR-7 (`cardano-ledger/docs/adr/2022-12-12_007-optimize-ledger-view.md`).
- **Consequence if wrong**: recomputed pool distr differs from the memoized one -> `LedgerView`
  mismatch across the epoch boundary.
- **Test vector**: after any boundary, assert
  `ssStakeMarkPoolDistr ss == calculatePoolDistr (ssStakeMark ss)` and
  `nesPd == ssStakeMarkPoolDistr (snapshots before this boundary's SNAP)`.
- **Existing golden data**: NONE

---

### RWD-51: The `prevPParams` lag means the reward update built in the FIRST epoch after a hard fork still uses the PRE-fork major version
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the one-epoch lag decides which reward rule pays out at every reward-affecting hard fork
- **Applies to**: every hard fork that changes reward behaviour — pv 2 -> 3 (RWD-01) and pv 6 -> 7
  (RWD-05)
- **Behaviour**: RWD-07 states that reward parameters come from `prevPParams`. This finding spells
  out the consequence at a fork boundary, which is one epoch later than the intuitive reading.
  `EPOCH` sets `prevPParams := pp` (the parameters in force during the epoch that just ended) and
  `curPParams := pp'` (`Epoch.hs:179-182`). `startStep` reads `prevPParams` (`PulsingReward.hs:120`)
  and `RUPD` runs *during* the epoch. So a major-version bump that takes effect at the boundary into
  epoch `e` reaches `prevPParams` only at the boundary into `e+1`, and the update built during `e`
  — paid out at the boundary into `e+1` — still runs the **pre-fork** branch.
  On mainnet:
  - Allegra took pv 3 at the boundary into epoch 236. The update built during 236 and paid at the
    boundary into **237** still used `pvMajor = 2`, i.e. the `filterRewards`/`Set.deleteFindMin`
    single-reward rule of RWD-01. (This is why RWD-01's window is "updates built during 209..236",
    not "..235".)
  - Vasil took pv 7 at the boundary into epoch 365. The update built during 365 and paid at the
    boundary into **366** still used the pv-6 registration prefilter of RWD-05, crediting the
    reserves rather than the treasury for deregistered credentials.
- **Naive-implementation trap**: switching reward behaviour on `curPParams` (or on "the era of the
  block being applied"). That diverges for exactly one boundary after every reward-affecting fork —
  a single-epoch discrepancy that a spot check at an arbitrary epoch will not find.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Epoch.hs:179-182`
  ```haskell
  pure $
    EpochState chainAccountState' ls' ss' nm
      & esLStateL . lsUTxOStateL .~ utxoSt'''
      & prevPParamsEpochStateL .~ pp
      & curPParamsEpochStateL .~ pp'
  ```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:120`
  ```haskell
      pr = es ^. prevPParamsEpochStateL
  ```
  with the version-gated predicates at
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:232` (`pvMajor > 2`) and
  `:257` (`pvMajor > 6`), both applied to `pr ^. ppProtocolVersionL`.
- **Consequence if wrong**: one epoch of wrong reward amounts and a wrong treasury/reserves split at
  every reward-affecting hard fork; chain divergence on replay.
- **Test vector**: schedule a major-version bump from 2 to 3 effective at the boundary into epoch
  `e`. The reward update built during epoch `e` must still apply the pv-2 single-reward rule (a
  credential with a leader and a member reward receives only the `Set` minimum); the update built
  during `e+1` must aggregate. Same shape for 6 -> 7 with RWD-05's treasury/reserves split.
- **Existing golden data**: NONE (`.../Examples/Updates.hs` exercises the parameter lag but not a
  major-version bump)

---

### RWD-52: Dijkstra runs `HARDFORK` BEFORE `SNAP`, so a Dijkstra snapshot sees post-hard-fork state
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — running `HARDFORK` before `SNAP` changes the Dijkstra mark snapshot, hence the leader distribution and the rewards
- **Applies to**: Dijkstra only (Shelley..Conway have no `HARDFORK` step inside `EPOCH` at this
  position)
- **Behaviour**: RWD-21 and RWD-47 describe Dijkstra as moving `SNAP` after `POOLREAP`, enactment,
  treasury withdrawals and gov-deposit refunds. There is a fifth thing that now precedes it:
  `Dijkstra.EPOCH` runs the `HARDFORK` rule — conditionally, when
  `curPParams`'s major version differs from `prevPParams`'s — at `:226-230`, and only then invokes
  `SNAP` at `:231-237` on the *post-`HARDFORK`* `epochState2`. Everything `HARDFORK` does to the
  ledger state (era-specific state translation) is therefore visible to the `mark` snapshot taken at
  that same boundary, one epoch earlier than in any previous era's ordering.
  Note this interacts with RWD-51 in the opposite direction: the *reward* update still lags by one
  epoch via `prevPParams`, while the *snapshot* now sees the fork immediately.
- **Naive-implementation trap**: reusing the Conway `EPOCH` ordering in Dijkstra, or hoisting the
  `HARDFORK` step after `SNAP` "because that is where the era changes". Either produces a different
  `mark` snapshot at exactly the Dijkstra hard-fork boundary — hence a different `nesPd` one epoch
  later and different rewards two epochs later.
- **Evidence**: `cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs:226-237`
  ```haskell
    epochState2 <- do
      let curPv = epochState1 ^. curPParamsEpochStateL . ppProtocolVersionL
      if curPv /= epochState1 ^. prevPParamsEpochStateL . ppProtocolVersionL
        then trans @(EraRule "HARDFORK" era) $ TRC ((), epochState1, curPv)
        else pure epochState1
    snapshots1 <-
      trans @(EraRule "SNAP" era) $
        TRC
          ( Shelley.SnapEnv (epochState2 ^. esLStateL) (epochState2 ^. curPParamsEpochStateL)
          , snapshots0
          , ()
          )
  ```
  (`POOLREAP` is earlier still, at `:167`.) Contrast
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Epoch.hs:158` (`SNAP` first,
  `POOLREAP` at `:161`).
- **Consequence if wrong**: a different `mark` snapshot at the Dijkstra hard-fork boundary ⇒ wrong
  leader distribution the following epoch and wrong rewards two epochs later.
- **Test vector**: drive a Dijkstra `EPOCH` across a boundary at which the major version changes, with
  a ledger-state change that `HARDFORK` performs. Assert the resulting `ssStakeMark` reflects the
  post-`HARDFORK` state. Repeat with equal `curPv`/`prevPv`: `HARDFORK` must be skipped entirely and
  `SNAP` must see `epochState1` unchanged.
- **Existing golden data**: NONE for the `HARDFORK`/`SNAP` order specifically; the neighbouring
  ordering is covered by
  `cardano-ledger/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SnapSpec.hs:73,78`

---

## Appendix: reusable numeric test vector (Conway-shaped, `d = 0`)

Inputs (all exact rationals / integers):

```
maxLovelaceSupply = 45_000_000_000_000_000
reserves          = 10_000_000_000_000_000     ->  totalStake (circulation) = 35_000_000_000_000_000
ssTotalActiveStake= 22_000_000_000_000_000
ssFee             = 1_000_000
rho = 3/1000   tau = 1/5   d = 0   a0 = 3/10   nOpt = 500
epochSize = 432_000   activeSlotCoeff f = 1/20
blocksMade (nesBprev) total = 21_000
```

Derived (all exact):

```
expectedBlocks = floor((1-0)*(1/20)*432000)            = 21_600
eta            = 21000/21600 = 35/36   (min 1 eta = 35/36)
deltaR1        = floor(35/36 * 3/1000 * 1e16)          = 29_166_666_666_666
rPot           = 1_000_000 + 29_166_666_666_666        = 29_166_667_666_666
deltaT1        = floor(1/5 * rPot)                     =  5_833_333_533_333
R (_R)         = rPot - deltaT1                        = 23_333_334_133_333
```

Per-pool (independent smaller-`R` vector, easier to check by hand):

```
R = 1_000_000_000, sigma = 1/1000, pR (pledge/totalStake) = 1/2000, a0 = 3/10, nOpt = 500
  -> maxP = 812_500                            (exact: 10_562_500 / 13)
sigmaA = 1/100, blocksN = 10, blocksTotal = 1000 -> appPerf = 1 -> poolR = 812_500
cost = 12_500, margin = 1/10, ownerShare s = 1/4000  -> leader reward = 272_500
member with t = 1/8000                                -> member reward =  90_000
Saturation boundary: sigma = 1/500 (= z0) -> maxP = 1_653_846
                     sigma = 1/200 (> z0) -> maxP = 1_653_846   (identical; min sigma z0)
```

Ground truth for all of the above: exact rational arithmetic then a single `floor`
(Python `fractions.Fraction` + `math.floor`, or Java `BigInteger` numerator/denominator with
floor-division). Cross-check end to end against
`cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/PoolLifetime.hs`
(`aliceRAcnt8 = Coin 11654787878`, `bobRAcnt8 = Coin 1038545454`,
`deltaT8' = Coin 317333333333`, `deltaR8 = DeltaCoin (-330026666665)`,
`rewardPot8 = Coin 1269333333333`, with `ppEx` at
`.../Examples/Init.hs:42` giving `d = 0.5`, `tau = 0.2`, `rho = 0.0021`,
`keyDeposit = 7`, `poolDeposit = 250`, `eMax = 10000`).

That cross-check reconstructs end to end, but mind the naming: `rewardPot8` is `_R`, **not** `rPot`
(it is stored as `rewardPotNM`, `PoolLifetime.hs:695-698`). With `testGlobals`
(`activeSlotCoeff 0.9`, `EpochSize 100`;
`cardano-ledger/libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Core/Utils.hs:41,49`),
`reserves7 = 33999999999999900` and one block:

```
expectedBlocks = floor(0.5 * 0.9 * 100)                 = 45
eta            = 1/45
rPot = deltaR1 = floor((1/45) * (21/10000) * reserves7) = 1_586_666_666_666   (ssFee = 0)
deltaT1        = floor(0.2 * rPot)                      =   317_333_333_333   = deltaT8'
_R             = rPot - deltaT1                         = 1_269_333_333_333   = rewardPot8
sum rs                                                  =    12_693_333_332
deltaR2        = _R - sum rs                            = 1_256_640_000_001
deltaR         = -deltaR1 + deltaR2                     =  -330_026_666_665   = deltaR8
```
