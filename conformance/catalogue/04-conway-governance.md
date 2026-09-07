# Conway / Dijkstra Governance — conformance edge cases for a from-scratch reimplementation

Scope: `cardano-ledger/eras/conway/impl/src/**` (Rules/{Gov,GovCert,Ratify,Enact,Epoch,Certs,Deleg,Ledger,HardFork}, Governance/*, PParams, TxCert) and `cardano-ledger/eras/dijkstra/impl/src/**`.

Ledger revision inspected: `a8202cd7f36e7be1029a581c21c75ed85ecabc55` (`Merge pull request #6002 … leios-pparams`).

Paths in evidence are relative to `/Users/angerman/Projects/iohk/cardano-ledger`.

## Vocabulary / timing model used throughout

Established by `Rules/Epoch.hs:298-319` + `Governance.hs:458-513`:

* At the epoch boundary **entering epoch `e`**, the `EPOCH` rule *completes* the pulser that was
  created at the previous boundary (its `dpCurrentEpoch = e-1`) and applies its `RatifyState`.
  It then creates a **fresh** pulser with `dpCurrentEpoch = e`, snapshotting
  `Proposals`, `Accounts`, `InstantStake`, `vsDReps`, `vsCommitteeState`,
  `ssStakeMarkPoolDistr` and the treasury *as of that boundary*.
* Consequence: `RatifyEnv.reCurrentEpoch = e` means "ratification computed during epoch `e`,
  **applied at the boundary entering `e+1`**".
* A proposal submitted in epoch `p` is therefore first *considered* with `reCurrentEpoch = p+1`
  and can be enacted no earlier than the boundary entering `p+2`. Every ImpTest in scope
  uses `passNEpochs 2` for this reason.

---

### GOV-01: RATIFY runs against an epoch-boundary snapshot, not live state
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the snapshot decides which votes count in which pass, hence the epoch an action is enacted
- **Applies to**: Conway, Dijkstra; all protocol versions
- **Behaviour**: `RatifyEnv` is built entirely from the pulser fields snapshotted at the previous
  epoch boundary: proposals + their votes (`dpProposals`), DRep set/expiries (`dpDRepState`),
  committee hot-key state (`dpCommitteeState`), accounts, instant stake, pool distr and treasury.
  Votes, hot-key authorisations, DRep registrations, resignations and stake movements that happen
  *during* epoch `e` are invisible to the ratification computed for epoch `e`; they first take
  effect in the pulser created at the boundary entering `e+1`.
- **Naive-implementation trap**: computing acceptance from the live `NewEpochState` at the epoch
  boundary. That makes a vote cast at any point in epoch `e` count one epoch earlier than the
  Haskell ledger, changing enactment epochs (and hence protocol-version/PParams timing).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance.hs:497-513`
  ```haskell
                    { dpPulseSize = floor pulseSize
                    , dpAccounts = dState ^. accountsL
                    , dpIndex = 0 -- used as the index of the remaining UMap
                    , dpInstantStake = instantStake -- used as part of the snapshot
                    , dpStakePoolDistr = stakePoolDistr
                    , dpDRepDistr = Map.empty -- The partial result starts as the empty map
                    , dpDRepState = vsDReps vState
                    , dpCurrentEpoch = epochNo
                    , dpCommitteeState = vsCommitteeState vState
  ```
- **Consequence if wrong**: chain divergence — actions enact one epoch too early / too late.
- **Test vector**: PV≥10, `ParameterChange` P touching only `drepDeposit` (no SecurityGroup field,
  so the SPO body auto-accepts — `Internal.hs:391-394`). Epoch `p`: submit P. Epoch `p+1`: the DRep
  and all CC vote Yes. Expected: P is **not** enacted at the boundary entering `p+2`; it is enacted
  at the boundary entering `p+3`. Boundary case: cast the same votes in epoch `p` instead — then P
  is enacted entering `p+2`.
  Ground truth: `Test.Cardano.Ledger.Conway.Imp.GovSpec` → "Votes from subsequent epochs are
  considered for ratification" (`eras/conway/impl/testlib/.../Imp/GovSpec.hs:688`).
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs:688`

---

### GOV-02: SPO acceptance denominator is `pdTotalActiveStake − abstainStake`, not the sum of votes
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the denominator decides whether an SPO-gated action is ratified
- **Applies to**: Conway, Dijkstra; all PVs
- **Behaviour**: `spoAcceptedRatio = yesStake %? (unCoin (unNonZero totalActiveStake) − abstainStake)`.
  `totalActiveStake` is `PoolDistr`'s `pdTotalActiveStake` field — the total stake delegated to
  *registered stake pools*, **plus proposal deposits** added by the pulser. It is *not* recomputed
  from the per-pool entries. `%?` yields `0` when the denominator is `0` (never a division error).
  The numerator is accumulated by folding over `individualPoolStake` — the `PoolDistr` map — and
  looking each pool's vote up, **not** by folding over the votes. A `Yes` from a pool that is not a
  key of the snapshot distribution therefore contributes nothing, and `addToPoolDistr` likewise
  ignores proposal deposits paid from credentials delegated to such a pool
  (`DRepPulser.hs:220-227`).
- **Naive-implementation trap**: summing `individualTotalPoolStake` over the pools that appear in
  the distribution, or over the pools that voted. Both give a different denominator: pools that
  retired/were reaped, or stake not delegated to any pool, are handled differently, and proposal
  deposits are folded into the total via `poolDistrTotalL` in `computeDRepDistr`. Symmetrically,
  folding over `gasStakePoolVotes` and looking stake up per voter drops the implicit `No` of every
  pool that did not vote and mis-handles a voter absent from the distribution.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:207-226`
  ```haskell
    toInteger yesStake %? (unCoin (unNonZero totalActiveStake) - toInteger abstainStake)
      where
        accumStake (!yes, !abstain) poolId distr =
          let CompactCoin stake = individualTotalPoolStake distr
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:220-227`
  ```haskell
      addToPoolDistr accountState mProposalDeposit distr = fromMaybe distr $ do
        stakePool <- accountState ^. stakePoolDelegationAccountStateL
        proposalDeposit <- mProposalDeposit
        ips <- Map.lookup stakePool $ distr ^. poolDistrDistrL
        pure $
          distr
            & poolDistrDistrL %~ Map.insert stakePool (ips & individualTotalPoolStakeL <>~ proposalDeposit)
            & poolDistrTotalL %~ \t -> unsafeNonZero (unNonZero t <> fromCompact proposalDeposit)
  ```
- **Consequence if wrong**: wrong ratification outcome for every SPO-gated action.
- **Test vector**: 4 pools of 100 ada each, `pvtHardForkInitiation = 1/2`. One pool votes Yes →
  ratio 100/400 < 1/2, rejected. Two pools vote Yes → 200/400 = 1/2, accepted (`>=`, so exactly
  at the threshold **accepts**). Boundary case: a proposer with a stake credential delegated to
  pool 1 pays a `govActionDeposit` of 100 ada — the deposit is added both to pool 1's stake and to
  the total, so one Yes vote from pool 1 gives 200/500, still below 1/2.
  Second vector (absent voter, unit-level on `spoAcceptedRatio`): `reStakePoolDistr = {P1 ↦ 100}`,
  `pdTotalActiveStake = 100`, `gasStakePoolVotes = {P1 ↦ VoteNo, P2 ↦ VoteYes}` with P2 **absent**
  from the distribution, action `HardForkInitiation`. Expected ratio `0 %? 100 = 0` — P2's Yes is
  invisible in both numerator and denominator.
  Ground truth: `Imp/RatifySpec.hs:667-703` "Counting of SPO votes / HardForkInitiation".
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs:667`;
  property `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/SPORatifySpec.hs:56-95`

---

### GOV-03: SPO *default* (non-)vote is action-type- **and** protocol-version-dependent
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the default non-vote decides hard-fork ratification on mainnet
- **Applies to**: Conway, Dijkstra; behaviour differs at PV9 vs PV≥10
- **Behaviour**: for a pool with no explicit vote on the action:
  * `HardForkInitiation` → counted as **No** (neither numerator nor abstain), at *every* PV. This
    branch is checked **before** the bootstrap branch.
  * otherwise, during bootstrap (`pvMajor == 9`) → counted as **Abstain** (removed from the
    denominator), unconditionally.
  * otherwise (PV≥10) → `defaultStakePoolVote poolId reStakePools reAccounts`:
    - `DefaultNoConfidence` (pool's reward account delegates to `DRepAlwaysNoConfidence`) → **Yes**
      *only* if the action is `NoConfidence`, else **No**.
    - `DefaultAbstain` (reward account delegates to `DRepAlwaysAbstain`) → **Abstain**.
    - `DefaultNo` (any credential DRep, or no DRep delegation at all) → **No**.
- **Naive-implementation trap**: (a) applying the `AlwaysAbstain`/`AlwaysNoConfidence` default to
  `HardForkInitiation` too; (b) treating a pool delegated to a *credential* DRep as inheriting that
  DRep's vote — it does not, it is a plain **No**; (c) looking at the pool *owner's* stake
  credential instead of the pool's **reward account** (`spsAccountId`).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:212-224`
  ```haskell
           in case vote of
                Nothing
                  | HardForkInitiation {} <- pProcGovAction -> (yes, abstain)
                  | hardforkConwayBootstrapPhase pv -> (yes, abstain + stake)
                  | otherwise -> case defaultStakePoolVote poolId reStakePools reAccounts of
                      DefaultNoConfidence
                        | NoConfidence {} <- pProcGovAction -> (yes + stake, abstain)
                      DefaultAbstain -> (yes, abstain + stake)
                      _ -> (yes, abstain) -- Default is No, unless overridden by one of the above cases
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Governance.hs:569-577`
  ```haskell
  defaultStakePoolVote poolId stakePools accounts =
    toDefaultVote $ do
      spp <- Map.lookup poolId stakePools
      accountState <- Map.lookup (unAccountId (spsAccountId spp)) (accounts ^. accountsMapL)
      accountState ^. dRepDelegationAccountStateL
  ```
- **Consequence if wrong**: wrong ratification outcome; on mainnet this decides hard forks.
- **Test vector**: two pools, 50/50 stake, pool B's reward account delegated to
  `DRepAlwaysAbstain`, `pvtHardForkInitiation = 1/2`. Pool A votes Yes on a `HardForkInitiation`.
  Expected ratio = `50/(100 − 0) = 1/2` → accepted. Now change the action to a security-group
  `ParameterChange` with `pvtPPSecurityGroup = 1/2`: ratio = `50/(100 − 50) = 1` → accepted.
  Boundary case: at PV9 the same `ParameterChange` with *no* pool votes gives `0 %? 0 = 0`.
  Ground truth: `Imp/RatifySpec.hs:1362-1608` "SPO default votes" (bootstrap and post-bootstrap
  sub-describes, incl. "HardForkInitiation - default vote is No" in both).
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs:1362`,
  `.../SPORatifySpec.hs:56-95` (exact formula per case)

---

### GOV-04: Folded into GOV-02
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into GOV-02; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: — see GOV-02
- **Behaviour**: this finding duplicated GOV-02 — both reduce to "fold over `individualPoolStake`,
  look the vote up per pool" (`Rules/Ratify.hs:210-226`). Its content is now in GOV-02.
- **Naive-implementation trap**: — see GOV-02
- **Evidence**: — see GOV-02
- **Consequence if wrong**: — see GOV-02
- **Test vector**: — see GOV-02
- **Existing golden data**: — see GOV-02

---

### GOV-05: DRep denominator excludes unregistered *and* expired DReps entirely
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — which DReps enter the denominator decides the ratification outcome
- **Applies to**: Conway, Dijkstra
- **Behaviour**: iterating the DRep distribution, a `DRepCredential` that is not in `reDRepState`
  or whose `reCurrentEpoch > drepExpiry` contributes to **neither** numerator nor denominator —
  even if it cast a `VoteYes`. A registered, unexpired DRep that did **not** vote contributes to
  the denominator only (an implicit **No**). `Abstain` removes it from the denominator.
  The expiry comparison is strict `>`: a DRep whose `drepExpiry == reCurrentEpoch` is still active.
- **Naive-implementation trap**: (a) keeping expired DReps' stake in the denominator (so the
  threshold becomes harder to reach); (b) counting their votes; (c) using `>=` for expiry, which
  drops DReps one epoch early.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:261-281`
  ```haskell
      accumStake (!yes, !tot) drep (CompactCoin stake) =
        case drep of
          DRepCredential cred ->
            case Map.lookup cred reDRepState of
              Nothing -> (yes, tot) -- drep is not registered, so we don't consider it
              Just drepState
                | reCurrentEpoch > drepExpiry drepState -> (yes, tot) -- drep is expired, so we don't consider it
                | otherwise ->
                    case Map.lookup cred gasDRepVotes of
                      Nothing -> (yes, tot + stake)
  ```
- **Consequence if wrong**: wrong ratification outcome.
- **Test vector**: DReps A (100, Yes), B (100, no vote), C (100, Yes but expired at
  `reCurrentEpoch − 1`). Expected ratio `100/200 = 1/2`. Boundary case: set C's `drepExpiry`
  exactly `== reCurrentEpoch` → ratio becomes `200/300`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/DRepRatifySpec.hs:112-157`
  ("Expire half of the DReps and check that the ratio is the same as if only the active DReps exist")

---

### GOV-06: `DRepAlwaysNoConfidence` is always in the DRep denominator; `DRepAlwaysAbstain` never is
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the asymmetric treatment of the two predefined DReps decides the outcome for every action while large stake sits on them
- **Applies to**: Conway, Dijkstra
- **Behaviour**: the predefined DReps are keys of the DRep distribution and are **not** subject to
  registration/expiry checks. `DRepAlwaysNoConfidence` stake always enters the denominator and
  enters the numerator **iff** the action is `NoConfidence`. `DRepAlwaysAbstain` stake enters
  neither. So delegating to `AlwaysNoConfidence` is a permanent *No* on everything except
  `NoConfidence`, whereas `AlwaysAbstain` shrinks the electorate.
- **Naive-implementation trap**: treating `AlwaysNoConfidence` symmetrically with `AlwaysAbstain`
  (i.e. excluding it from the denominator), or making it vote Yes on `NoConfidence` *and*
  `UpdateCommittee`. `UpdateCommittee` is **not** covered — only `NoConfidence _`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:276-281`
  ```haskell
          DRepAlwaysNoConfidence ->
            case govAction of
              NoConfidence _ -> (yes + stake, tot + stake)
              _ -> (yes, tot + stake)
          DRepAlwaysAbstain -> (yes, tot)
      (yesStake, totalExcludingAbstainStake) = Map.foldlWithKey' accumStake (0, 0) reDRepDistr
  ```
- **Consequence if wrong**: wrong ratification outcome, particularly for `NoConfidence` and for
  every action while a large fraction of stake sits on the predefined DReps (the mainnet case).
- **Test vector**: distribution `{AlwaysAbstain: 400, AlwaysNoConfidence: 100, credA: 100(Yes)}`,
  evaluated directly with `dRepAcceptedRatio` (the unit level — `InfoAction` is fine as the action
  argument because the ratio function never consults a threshold). Expected ratio `100/200 = 1/2`.
  Same distribution, `NoConfidence` action, no credential votes → ratio `100/200 = 1/2`.
  For an **end-to-end** ImpTest use `TreasuryWithdrawals` with `dvtTreasuryWithdrawal = 1/2`;
  `InfoAction` has no threshold (GOV-12) and can never be ratified.
  Ground truth: `Imp/RatifySpec.hs:948-1057` ("Predefined DReps": `acceptedRatio with default
  DReps`, `AlwaysNoConfidence`, `AlwaysAbstain`, `DRepAlwaysNoConfidence is sufficient to pass
  NoConfidence`).
- **Existing golden data**: `.../Imp/RatifySpec.hs:948`, `.../DRepRatifySpec.hs:103-110,169-177`

---

### GOV-07: committee acceptance counts *members*, not stake, and a non-voting member is a No
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the committee tally decides ratification for four action types
- **Applies to**: Conway, Dijkstra
- **Behaviour**: iterate the **elected committee** (`ensCommittee` from the evolving `EnactState`,
  not the `CommitteeState`), and for each cold credential:
  * `currentEpoch > expiry` → skipped entirely (abstain);
  * no entry in `csCommitteeCreds` (no hot key ever authorised) → skipped (abstain);
  * `CommitteeMemberResigned` → skipped (abstain);
  * hot key present but no vote on this action → denominator only (**No**);
  * `Abstain` → skipped; `VoteNo` → denominator; `VoteYes` → both.
- **Naive-implementation trap**: (a) treating "no hot key" as a No instead of an abstain — that
  inflates the denominator and can block every action; (b) iterating `CommitteeState` instead of
  the committee membership map (the two differ after `updateCommitteeState` pruning and for
  members that never authorised a hot key); (c) `>=` instead of `>` on the expiry comparison.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:151-163`
  ```haskell
      accumVotes (!yes, !tot) member expiry
        | currentEpoch > expiry = (yes, tot) -- member is expired, vote "abstain" (don't count it)
        | otherwise =
            case Map.lookup member (csCommitteeCreds committeeState) of
              Nothing -> (yes, tot) -- member is not registered, vote "abstain"
              Just (CommitteeMemberResigned _) -> (yes, tot) -- member has resigned, vote "abstain"
              Just (CommitteeHotCredential hotKey) ->
                case Map.lookup hotKey votes of
                  Nothing -> (yes, tot + 1) -- member hasn't voted, vote "no"
  ```
- **Consequence if wrong**: wrong ratification outcome for `ParameterChange`,
  `TreasuryWithdrawals`, `NewConstitution`, `HardForkInitiation`.
- **Test vector**: committee of 3 with threshold `1/2` and `committeeMinSize ≤ 2` (otherwise
  `Internal.hs:466-470` returns `NoVotingThreshold` and the action is rejected for a different
  reason — see GOV-09); member 1 votes Yes, member 2 has a hot key but does not vote, member 3 has
  resigned. Expected ratio `1/2` → accepted (`>=`). Boundary: make member 3 *unresigned but silent*
  → ratio `1/3` → rejected.
- **Existing golden data**: `.../Imp/RatifySpec.hs:351-423` ("Expired and resigned committee
  members are discounted from quorum"), `.../CommitteeRatifySpec.hs:122` ("Expired or resigned
  members are not counted")

---

### GOV-08: many cold credentials sharing one hot credential produce many votes
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — counting a shared hot credential once instead of N times changes the committee ratio
- **Applies to**: Conway, Dijkstra
- **Behaviour**: the committee fold is keyed by *cold* credential and looks up
  `Map.lookup hotKey votes`. If N cold credentials authorise the **same** hot credential, one
  `VotingProcedure` from that hot credential is counted N times in the numerator and denominator.
- **Naive-implementation trap**: deduplicating votes by hot credential (a natural "one voter, one
  vote" implementation), which under-counts.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:157-162` (lookup by
  `hotKey` inside a fold over cold-credential `members`)
- **Consequence if wrong**: wrong ratification outcome.
- **Test vector**: committee `{c1,c2,c3}`, threshold `2/3`, all three authorise hot key `h`; `h`
  votes Yes once. Expected: ratio `3/3 = 1` → accepted.
- **Existing golden data**: `.../Imp/RatifySpec.hs:52` "Many CC Cold Credentials map to the same
  Hot Credential act as many votes"

---

### GOV-09: `committeeMinSize` is compared against the count of **active** members, and is skipped during bootstrap
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — below `committeeMinSize` the committee rejects everything, so the count decides whether anything ratifies at all
- **Applies to**: Conway, Dijkstra; the bootstrap escape only at PV9
- **Behaviour**: `votingCommitteeThresholdInternal` computes `activeCommitteeSize` = number of
  committee members that (a) have a `CommitteeHotCredential` entry (not `CommitteeMemberResigned`,
  not absent) **and** (b) satisfy `currentEpoch <= validUntil`. If
  `not bootstrapPhase && activeCommitteeSize < ppCommitteeMinSize`, the result is
  `NoVotingThreshold` → `SNothing` → `committeeAccepted = False`, i.e. the committee **rejects**
  everything it is allowed to vote on. During the bootstrap phase this size check is bypassed.
- **Naive-implementation trap**: comparing `Map.size committeeMembers` (total elected size) with
  `committeeMinSize`, or forgetting the bootstrap bypass. Note `isActive` uses `<=` on
  `validUntil` while `committeeAcceptedRatio` uses `currentEpoch > expiry` — the same boundary,
  written two different ways; implementing one of them with the other's comparison is a
  one-epoch error.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:461-479`
  ```haskell
      threshold =
        case committeeThreshold <$> committee of
          -- when we are not in a bootstrap phase,
          -- if the committee size is smaller than the minimum given in PParams,
          -- we treat it as if we had no committee
          SJust t
            | hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL)
                || activeCommitteeSize >= minSize ->
                VotingThreshold t
          _ -> NoVotingThreshold
  ```
- **Consequence if wrong**: wrong ratification outcome / a stuck chain (nothing ratifiable).
- **Test vector**: committee of 3, `committeeMinSize = 2`; one member resigns → active size 2 →
  still ratifiable. A second resigns → active size 1 < 2 → **every** committee-gated action is
  rejected regardless of the votes of the remaining member. Boundary: at PV9 the same state
  ratifies normally.
  Ground truth: `Imp/RatifySpec.hs:75-102` "Hard Fork can still be initiated with less than
  minimal committee size" (asserts `isCommitteeAccepted == True` at PV9 and `False` after).
- **Existing golden data**: `.../Imp/RatifySpec.hs:75`, `.../Imp/RatifySpec.hs:601-666`
  ("CommitteeMinSize affects in-flight proposals")

---

### GOV-10: `SNothing` threshold rejects; a `0` threshold auto-accepts (even for bodies forbidden to vote)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `SNothing` rejects and a zero threshold auto-accepts; confusing them makes either nothing or everything ratifiable
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `VotingThreshold` maps to `SJust t`; `NoVotingThreshold` maps to `SNothing`
  (→ that body *rejects*, ratification impossible); `NoVotingAllowed` maps to `SJust minBound`
  (→ threshold 0 → that body *accepts unconditionally*, short-circuiting the ratio computation).
  The short-circuit is `r == minBound || ratio >= unboundRational r`, so a genuinely-configured
  threshold of `0/1` also auto-accepts without computing the ratio.
- **Naive-implementation trap**: modelling "not allowed to vote" as "no opinion" and then requiring
  a ratio ≥ some default; or modelling `NoVotingThreshold` as 0. These are opposite outcomes.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:338-348`
  ```haskell
  toRatifyVotingThreshold :: VotingThreshold -> StrictMaybe UnitInterval
  toRatifyVotingThreshold = \case
    VotingThreshold t -> SJust t -- concrete threshold
    NoVotingThreshold -> SNothing -- no voting threshold prevents ratification
    NoVotingAllowed -> SJust minBound -- votes should not count, set threshold to zero
  ```
- **Consequence if wrong**: chain divergence — either nothing ever ratifies, or everything does.
- **Test vector**: PV≥10 (`NoConfidence` is not a proposable action during bootstrap — GOV-17).
  Set `pvtMotionNoConfidence = 0/1` and `dvtMotionNoConfidence = 0/1`, elect a committee, submit
  `NoConfidence` and cast **no votes at all**. Expected: DRep, SPO *and* committee all "accept",
  and the committee is dissolved two boundaries later.
- **Existing golden data**: `.../Imp/RatifySpec.hs:1337-1360` "A governance action is automatically
  ratified if threshold is set to 0 for all related governance bodies"

---

### GOV-11: Folded into GOV-12
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into GOV-12; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: — see GOV-12
- **Behaviour**: this finding was the `InfoAction` row of GOV-12's table plus the `ENACT` no-op
  (`Rules/Enact.hs:116`). Its content is now in GOV-12.
- **Naive-implementation trap**: — see GOV-12
- **Evidence**: — see GOV-12
- **Consequence if wrong**: — see GOV-12
- **Test vector**: — see GOV-12
- **Existing golden data**: — see GOV-12

---

### GOV-12: which bodies may vote on which action — the full table, incl. the "forbidden ⇒ accepts" cases
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the table decides which body gates which action, and whether `InfoAction` can ever be enacted
- **Applies to**: Conway, Dijkstra
- **Behaviour**: from `votingStakePoolThresholdInternal` / `votingCommitteeThresholdInternal` /
  `votingDRepThresholdInternal`:

  | GovAction | SPO | Committee | DRep |
  |---|---|---|---|
  | `NoConfidence` | `pvtMotionNoConfidence` | **NoVotingAllowed → auto-accept** | `dvtMotionNoConfidence` |
  | `UpdateCommittee` | `pvtCommitteeNormal` / `pvtCommitteeNoConfidence` | **NoVotingAllowed → auto-accept** | `dvtCommitteeNormal` / `dvtCommitteeNoConfidence` |
  | `NewConstitution` | **NoVotingAllowed → auto-accept** | committee threshold | `dvtUpdateToConstitution` |
  | `HardForkInitiation` | `pvtHardForkInitiation` | committee threshold | `dvtHardForkInitiation` |
  | `ParameterChange` | `pvtPPSecurityGroup` **iff** a SecurityGroup param is touched, else auto-accept | committee threshold | `max` over the touched DRep groups |
  | `TreasuryWithdrawals` | **NoVotingAllowed → auto-accept** | committee threshold | `dvtTreasuryWithdrawal` |
  | `InfoAction` | NoVotingThreshold → **reject** | NoVotingThreshold → **reject** | NoVotingThreshold → **reject** |

  The `Normal` vs `NoConfidence` variant for `UpdateCommittee` is selected by
  `isElectedCommittee = isSJust (ensCommittee)` — see GOV-13.

  The `InfoAction` row is the one case where **all three** bodies return `NoVotingThreshold`, i.e.
  `SNothing`, i.e. all three reject: `InfoAction` can never be ratified or enacted. It therefore
  always sits in the proposal set until it expires, and its deposit is refunded on expiry like any
  other removal (GOV-28/GOV-29). `ENACT` does carry an `InfoAction -> st` no-op case
  (`Rules/Enact.hs:116`), but it is unreachable from `RATIFY`.
- **Naive-implementation trap**: implementing "SPOs don't vote on treasury withdrawals" as
  "ignore the SPO body" but then requiring an SPO threshold anyway, or vice-versa; and forgetting
  that the *committee* cannot vote on `NoConfidence`/`UpdateCommittee` yet still "accepts" them.
  Symmetrically, treating `InfoAction` as "no threshold, so trivially accepted" and enacting it —
  that would consume the proposal early, set `rsDelayed`-adjacent state and remove its deposit
  refund at the expiry boundary.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:395-406`
  ```haskell
     in case action of
          NoConfidence {} -> VotingThreshold pvtMotionNoConfidence
          UpdateCommittee {} ->
            VotingThreshold $
              if isElectedCommittee
                then pvtCommitteeNormal
                else pvtCommitteeNoConfidence
          NewConstitution {} -> NoVotingAllowed
          HardForkInitiation {} -> VotingThreshold pvtHardForkInitiation
          ParameterChange _ ppu _ -> paramChangeThreshold ppu
  ```
  the `InfoAction` rows at `Governance/Internal.hs:406`, `:459`, `:532`
  (`InfoAction {} -> NoVotingThreshold` in all three `voting*ThresholdInternal` functions),
  confirmed against `Rules/Ratify.hs:126-130` (`SNothing -> False`).
- **Consequence if wrong**: wrong ratification outcome; for the `InfoAction` row specifically,
  wrong refunds, a wrong `rsEnacted` and a divergent proposal set.
- **Test vector**: PV≥10, `NoConfidence` with committee elected, DRep Yes, SPO **No**. Expected:
  `isDRepAccepted = True`, `isSpoAccepted = False`, `isCommitteeAccepted = True`, not enacted.
  Second vector (`InfoAction` row): submit `InfoAction` with `govActionLifetime = 1` in epoch `p`
  and have every DRep, SPO and CC vote Yes. Expected: never enacted; removed and the deposit
  refunded at the boundary entering `p+3`.
- **Existing golden data**: `.../Imp/RatifySpec.hs:1284-1336` "Interaction between governing bodies";
  `.../CommitteeRatifySpec.hs:81` "Only NoConfidence or UpdateCommittee should pass without a committee";
  `.../Imp/GovSpec.hs:1310` "Info action" (proposing and voting) for the `InfoAction` row

---

### GOV-13: `UpdateCommittee` uses the *no-confidence* thresholds only when there is literally no committee — an emptied committee is still `SJust`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — golden data no longer claims an `SJust` assertion that no ImpTest makes
- **Deviation**: MUST-INHERIT — `isElectedCommittee` selects between the normal and no-confidence thresholds, hence the ratification outcome
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `isElectedCommittee = isSJust $ ratifyState ^. rsEnactStateL . ensCommitteeL`.
  `ENACT`'s `updatedCommittee` always produces `SJust (Committee members threshold)`, even when
  `members` ends up empty (remove-all `UpdateCommittee`). Only `NoConfidence` sets
  `ensCommittee = SNothing`. So after removing every member via `UpdateCommittee`, subsequent
  `UpdateCommittee` proposals still use `pvtCommitteeNormal` / `dvtCommitteeNormal`, and every
  committee-gated action is blocked (ratio `0 %? 0 = 0`, or `NoVotingThreshold` if
  `committeeMinSize > 0`).
- **Naive-implementation trap**: modelling "no committee" as "committee with no members" and
  therefore selecting `*CommitteeNoConfidence` thresholds; or the reverse, keeping a `SJust`
  after `NoConfidence`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:104-111` and `:124-133`
  ```haskell
        NoConfidence _ ->
          st
            & ensCommitteeL .~ SNothing
            & ensPrevCommitteeL .~ SJust (GovPurposeId govActionId)
        UpdateCommittee _ membersToRemove membersToAdd newThreshold -> do
          st
            & ensCommitteeL %~ SJust . updatedCommittee membersToRemove membersToAdd newThreshold
  ```
- **Consequence if wrong**: wrong thresholds selected → wrong ratification outcome; potentially a
  permanently stuck governance system.
- **Test vector**: PV≥10, `UpdateCommittee` removing all initial members, threshold `1/2`.
  Expected: `getCommitteeMembers == mempty` **and**, asserted directly on the `NewEpochState`,
  `cgsCommittee == SJust (Committee mempty (1 %! 2))` — not `SNothing`. Then a
  `TreasuryWithdrawals` proposal is **never** ratifiable: with `committeeMinSize = 0` it is
  rejected via the ratio `0 %? 0 = 0 < 1/2` (GOV-56), and with `committeeMinSize ≥ 1` via
  `NoVotingThreshold` (GOV-09).
- **Existing golden data**: `.../Imp/EnactSpec.hs:606-625` "Removing CC with UpdateCommittee / Non
  registered" asserts only that the *member set* is empty (`getCommitteeMembers` is
  `Map.keysSet $ foldMap' committeeMembers committee` — `Imp/../ImpTest.hs:920-925` — which returns
  `mempty` for both `SJust (Committee mempty t)` and `SNothing`, so the assertion does not
  discriminate). **No ImpTest asserts that `committeeGovStateL` stays `SJust`** — the test vector's
  second assertion must be written from scratch.

---

### GOV-14: SPOs vote on a `ParameterChange` **only** if it touches the SecurityGroup — and the exact membership matters
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — cross-reference retargeted from GOV-42 to GOV-54
- **Deviation**: MUST-INHERIT — SecurityGroup membership decides whether an SPO vote is required for a parameter change
- **Applies to**: Conway (PV9-11); Dijkstra adds members — see GOV-54
- **Behaviour**: `paramChangeThreshold ppu` yields `VotingThreshold pvtPPSecurityGroup` iff
  **any** modified field carries `StakePoolGroup = SecurityGroup`, otherwise `NoVotingAllowed`
  (SPOs auto-accept). In Conway the SecurityGroup fields are exactly:
  `txFeePerByte`, `txFeeFixed`, `maxBBSize`, `maxTxSize`, `maxBHSize`, `coinsPerUTxOByte`,
  `maxBlockExUnits`, `maxValSize`, `govActionDeposit`, `minFeeRefScriptCostPerByte`.
  Notably **not** security-relevant: `maxTxExUnits`, `maxCollateralInputs`, `keyDeposit`,
  `poolDeposit`, `drepDeposit`, all voting thresholds, `committeeMinSize`, `govActionLifetime`.
- **Naive-implementation trap**: guessing the membership (e.g. including `maxTxExUnits` because
  `maxBlockExUnits` is in, or including `poolDeposit` because `govActionDeposit` is in).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:387-394`
  ```haskell
        isSecurityRelevant (PPGroups _ s) =
          case s of
            SecurityGroup -> True
            NoStakePoolGroup -> False
        paramChangeThreshold ppu
          | any isSecurityRelevant (modifiedPPGroups ppu) =
              VotingThreshold pvtPPSecurityGroup
          | otherwise = NoVotingAllowed
  ```
  membership: `eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:645-709`
- **Consequence if wrong**: wrong ratification outcome (SPOs either wrongly gate or wrongly do not
  gate a parameter change).
- **Test vector**: `ParameterChange` setting only `drepDeposit` — SPO body auto-accepts even with
  `pvtPPSecurityGroup = 1/1` and zero SPO votes. Same proposal additionally setting
  `txFeePerByte` — now requires `pvtPPSecurityGroup`.
- **Existing golden data**: `.../Imp/RatifySpec.hs:708` "SPO needs to vote on security-relevant
  parameter changes"

---

### GOV-15: DRep threshold for `ParameterChange` is the **maximum** over the touched groups, and `minBound` for an empty update
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `max` over the touched groups is the DRep threshold that decides ratification
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `pparamsUpdateThreshold = Set.foldr' max minBound (Set.map lookupGroupThreshold (modifiedPPGroups ppu))`
  over the four DRep groups (`NetworkGroup`, `EconomicGroup`, `TechnicalGroup`, `GovGroup`).
  With no modified fields the fold seed `minBound = 0` is returned (auto-accept) — that case is
  prevented at proposal time by `ppuWellFormed`'s `ppu /= emptyPParamsUpdate` clause, not by
  RATIFY.
- **Naive-implementation trap**: summing, averaging, or taking the *minimum*; or using the group
  of the "first" changed field.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:317-327`
  ```haskell
  pparamsUpdateThreshold thresholds ppu =
    let thresholdLens = \case
          NetworkGroup -> dvtPPNetworkGroupL
          GovGroup -> dvtPPGovGroupL
          TechnicalGroup -> dvtPPTechnicalGroupL
          EconomicGroup -> dvtPPEconomicGroupL
        lookupGroupThreshold (PPGroups grp _) =
          thresholds ^. thresholdLens grp
     in Set.foldr' max minBound $
          Set.map lookupGroupThreshold $
            modifiedPPGroups @era ppu
  ```
- **Consequence if wrong**: wrong ratification outcome.
- **Test vector**: `ppu` touching `txFeePerByte` (Economic) and `committeeMinSize` (Gov) with
  `dvtPPEconomicGroup = 1/2`, `dvtPPGovGroup = 3/4`. Expected threshold `3/4`.
- **Existing golden data**: `.../DRepRatifySpec.hs:66-77` "PParamsUpdateThreshold always selects a
  threshold" (also asserts `emptyPParamsUpdate ↦ 0/1`)

---

### GOV-16: bootstrap phase is `pvMajor == 9` **exactly**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — bootstrap-gate inventory completed and the PV11 gate count fixed
- **Deviation**: MUST-INHERIT — the bootstrap predicate gates a dozen accept/reject rules across the PV9/PV10 boundary
- **Applies to**: Conway PV9 only
- **Behaviour**: `hardforkConwayBootstrapPhase pv = pvMajor pv == natVersion @9`. It is an equality,
  not `<= 9`. Every bootstrap special case listed in GOV-03/09/17/18/30/40/50 keys off this
  predicate, as do three more: the `DelegateeDRepNotRegisteredDELEG` check
  (`Rules/Deleg.hs:228`, GOV-61), the `ConwayWdrlNotDelegatedToDRep` check
  (`Rules/Ledger.hs:395`, GOV-62) and the Plutus V3 certificate deposit fields
  (`TxInfo.hs:603,608`, GOV-70). Two DELEG sites (`Rules/Deleg.hs:291,301`) use
  `pvMajor pv < natVersion @10` instead — observationally identical inside Conway, but a different
  predicate. Three neighbouring gates (`Era.hs:263,267,284`) and one in Shelley
  (`Shelley/Era.hs:262`) use `> natVersion @10`, i.e. PV11+.
- **Naive-implementation trap**: writing `pv < 10` (which would also match hypothetical PV≤8) or
  `pv <= 9`; or lumping the PV11 gates in with the bootstrap gate.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:256-267`
  ```haskell
  -- | Bootstrap phase
  hardforkConwayBootstrapPhase :: ProtVer -> Bool
  hardforkConwayBootstrapPhase pv = pvMajor pv == natVersion @9

  -- | Starting with protocol version 11, we do not allow unelected committee
  -- members to submit votes.
  hardforkConwayDisallowUnelectedCommitteeFromVoting :: ProtVer -> Bool
  hardforkConwayDisallowUnelectedCommitteeFromVoting pv = pvMajor pv > natVersion @10
  ```
- **Consequence if wrong**: chain divergence at every era boundary.
- **Test vector**: same `NoConfidence` proposal at PV9 (must fail with
  `DisallowedProposalDuringBootstrap`) and PV10 (must be accepted).
- **Existing golden data**: `whenBootstrap` / `whenPostBootstrap` / `whenMajorVersion @10` /
  `whenMajorVersionAtLeast @11` guards throughout `eras/conway/impl/testlib/.../Imp/*.hs`

---

### GOV-17: bootstrap proposal whitelist and DRep vote ban
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a disallowed bootstrap proposal or vote invalidates the whole transaction, not just the vote
- **Applies to**: Conway PV9
- **Behaviour**: during bootstrap only `ParameterChange`, `HardForkInitiation` and `InfoAction`
  may be **proposed** (`DisallowedProposalDuringBootstrap`). For **votes**: a `DRepVoter` may vote
  only on `InfoAction`; `CommitteeVoter` and `StakePoolVoter` may vote only on the three bootstrap
  actions. Everything else is `DisallowedVotesDuringBootstrap`.
- **Naive-implementation trap**: allowing DReps to vote on `ParameterChange` during bootstrap
  "because their threshold is zero anyway" — the vote is a *transaction-level* failure, so the
  whole tx is invalid, which changes block validity, not just ratification.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:384-391`
  ```haskell
  checkBootstrapVotes pp votes
    | hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL) =
        checkDisallowedVotes votes DisallowedVotesDuringBootstrap $ \gas ->
          \case
            DRepVoter {} | gasAction gas == InfoAction -> True
            DRepVoter {} -> False
            _ -> isBootstrapAction $ gasAction gas
    | otherwise = pure ()
  ```
  and `:633-639` (`isBootstrapAction` = `ParameterChange`/`HardForkInitiation`/`InfoAction`).
- **Consequence if wrong**: block validity divergence (accepting an invalid tx).
- **Test vector**: at PV9, a tx with a DRep `VoteYes` on a `ParameterChange` must fail with
  `DisallowedVotesDuringBootstrap [(DRepVoter cred, gaid)]`. The same tx at PV10 must succeed.
- **Existing golden data**: `submitBootstrapAwareFailingProposal` usages, e.g.
  `.../Imp/EnactSpec.hs:409-421`

---

### GOV-18: during bootstrap all DRep thresholds are forced to `0`, so the DRep body auto-accepts
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — zeroed DRep thresholds decide every bootstrap-era ratification
- **Applies to**: Conway PV9
- **Behaviour**: `votingDRepThresholdInternal` replaces the `DRepVotingThresholds` record with
  `def` (all fields `minBound = 0`, `instance Default UnitInterval where def = minBound`) when
  `hardforkConwayBootstrapPhase`. Combined with GOV-10's short-circuit, `dRepAccepted` returns
  `True` for every action except `InfoAction` without ever computing a DRep ratio. The
  `PoolVotingThresholds` are **not** reset — SPO thresholds keep their configured values.
- **Naive-implementation trap**: zeroing the pool thresholds too, or "skipping the DRep body"
  including for `InfoAction` (which must still return `SNothing`).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:511-520`
  ```haskell
    let thresholds@DRepVotingThresholds
          { dvtCommitteeNoConfidence
          , ...
          } -- We reset all (except InfoAction) DRep thresholds to 0 during bootstrap phase
            | hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL) = def
            | otherwise = pp ^. ppDRepVotingThresholdsL
  ```
- **Consequence if wrong**: wrong ratification outcome for the entire bootstrap era.
- **Test vector**: PV9, a security-group `ParameterChange`, no DRep votes at all, SPO threshold met,
  committee threshold met → enacted.
- **Existing golden data**: `.../Imp/RatifySpec.hs:177-219` ("SPOs alone can enact hard-fork during
  bootstrap", "SPOs alone can enact security group parameter change during bootstrap")

---

### GOV-19: `GovActionId` index is the position in the **`OSet` ordering** of `proposalProcedures`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — duplicate proposal procedures are a decode failure, not de-duplicated
- **Deviation**: MUST-INHERIT — the index is the proposal's identity, and a duplicate procedure makes the transaction undecodable
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `newGaid = GovActionId txid idx` where `idx` comes from
  `indexedGovProps (SSeq.fromStrict (OSet.toStrictSeq gsProposalProcedures))`, enumerating from
  `GovActionIx 0`. `proposalProceduresTxBodyL` is an `OSet` whose decoder enforces no duplicates:
  a `proposal_procedures` list containing two equal `ProposalProcedure`s makes the transaction
  **undecodable** (`Decoder.hs:1043-1052`), and an empty list is likewise a decode error
  (`TxBody.hs:248-253`, see GOV-65). Indices are therefore always positions in the wire list.
- **Naive-implementation trap**: silently de-duplicating a repeated `ProposalProcedure` (and then
  assigning indices over the shortened sequence) instead of rejecting the transaction outright at
  decode time; or reusing the certificate index space.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:483-486` (`let newGaid =
  GovActionId txid idx`) and `:568-570` (`foldlM' processProposal st $ indexedGovProps (SSeq.fromStrict
  (OSet.toStrictSeq gsProposalProcedures))`), with the enumerator at
  `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:527-533`
  ```haskell
  indexedGovProps = enumerateProps 0
    where
      enumerateProps _ Seq.Empty = Seq.Empty
      enumerateProps !n (x Seq.:<| xs) = (GovActionIx n, x) Seq.:<| enumerateProps (succ n) xs
  ```
  and the no-duplicates decoder: `instance DecCBOR (OSet a)` is `decodeOSet decCBOR` =
  `decodeSetLikeEnforceNoDuplicates` (`libs/cardano-data/src/Data/OSet/Strict.hs:109-116`), which
  runs `decodeListLikeEnforceNoDuplicates` and **fails** when the final size differs from the
  decoded count (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1043-1052`)
  ```haskell
  when (len /= count) $
    fail $
      "Final number of elements: " <> show len
        <> " does not match the total count that was decoded: " <> show count
  ```
- **Consequence if wrong**: every downstream reference (`prevGovActionId`, votes) breaks →
  chain divergence; and a transaction the Haskell node cannot decode would be accepted.
- **Test vector**: `proposal_procedures = [A, B]` → ids `(txid,0)`, `(txid,1)`.
  `proposal_procedures = [A, A]` (A structurally identical) → the tx body fails to decode.
  `proposal_procedures = []` → the tx body fails to decode.
- **Existing golden data**: `.../Imp/EnactSpec.hs:477-505` "only the first action of a transaction
  gets enacted" (submits three sibling proposals in one tx)

---

### GOV-20: proposal deposit must equal the **current** `govActionDeposit` exactly
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides transaction validity and the amount refunded when the proposal is removed
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `pProcDeposit == pp ^. ppGovActionDepositL` or `ProposalDepositIncorrect`.
  Equality, not `>=`. The deposit is stored in the `GovActionState` and refunded at the removal
  boundary from that stored value — so a later `ParameterChange` to `govActionDeposit` does not
  change the refund of in-flight proposals.
- **Naive-implementation trap**: accepting an over-payment, or refunding the *current* parameter
  value rather than `gasDeposit`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:522-530`
  ```haskell
          let expectedDeposit = pp ^. ppGovActionDepositL
           in pProcDeposit
                == expectedDeposit
                  ?! (injectFailure . ProposalDepositIncorrect)
                    Mismatch
                      { mismatchSupplied = pProcDeposit
                      , mismatchExpected = expectedDeposit
                      }
  ```
  refund: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:191-197`
- **Consequence if wrong**: wrong refunds / accepting invalid txs.
- **Test vector**: `govActionDeposit = 1000`. Submit with `999` → `ProposalDepositIncorrect
  (Mismatch 999 1000)`. Submit with `1000`, then enact a `ParameterChange` raising the deposit to
  `2000`, then let the first proposal expire → refund is `1000`.
- **Existing golden data**: `.../Imp/GovSpec.hs:120` "ProposalDepositIncorrect";
  `.../Imp/EpochSpec.hs:85` "Expired proposal deposit refunded"

---

### GOV-21: proposal expiry — `gasExpiresAfter = proposedIn + govActionLifetime`, removed only when `gasExpiresAfter < reCurrentEpoch`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — expiry applies only to actions not ratified in that pass; golden citation corrected
- **Deviation**: MUST-INHERIT — the expiry boundary decides when a deposit is refunded and whether a last-epoch vote can still enact
- **Applies to**: Conway, Dijkstra
- **Behaviour**: with `L = govActionLifetime` at *proposal* time and submission in epoch `p`:
  * `gasExpiresAfter = p + L`;
  * RATIFY sees the proposal with `reCurrentEpoch ∈ {p+1, p+2, …}`;
  * if it is **not** ratified in that pass, it is marked expired when
    `gasExpiresAfter < reCurrentEpoch`, i.e. first at `reCurrentEpoch = p+L+1`, applied at the
    **boundary entering epoch `p+L+2`**. An action that *is* accepted in the pass
    `reCurrentEpoch = p+L+1` is enacted, not expired (`Ratify.hs:342-352` precedes `:357`).
  So an unratified proposal is physically removed and refunded `L+2` epoch boundaries after
  submission.
  * Votes are legal iff `curEpoch <= gasExpiresAfter` (`Rules/Gov.hs:360-362`). A vote cast in the
    last legal epoch `p+L` is counted in the pass `reCurrentEpoch = p+L+1` and **can** enact the
    action entering `p+L+2`, precisely because acceptance is tested before expiry
    (`Ratify.hs:337-359`). There is no "wasted final epoch".
- **Naive-implementation trap**: removing at `p+L` or `p+L+1`; or using `<=`. Both are off by a
  full epoch and change refund timing and the "dormant epoch" counter.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:353-359`
  ```haskell
          else do
            -- This action hasn't been ratified yet. Process the remaining actions.
            st' <- trans @(RATIFY era) $ TRC (env, st, RatifySignal sigs)
            -- Finally, filter out actions that have expired.
            if gasExpiresAfter < reCurrentEpoch
              then pure $ st' & rsExpiredL %~ Set.insert gasId
              else pure st'
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:409-418` (`gasExpiresAfter =
  addEpochInterval curEpoch expiryInterval`).
- **Consequence if wrong**: wrong refunds, divergent proposal set, divergent dormancy counter.
- **Test vector**: `govActionLifetime = 1`, propose in epoch `p`, cast no votes. Expected: present
  after `passNEpochs 2`; absent and the deposit credited after `passNEpochs 3`. Boundary case:
  `govActionLifetime = 4` → present after `passNEpochs 5`, gone after the 6th.
  Last-legal-epoch vector: `L = 1`, propose in `p`, have all bodies vote Yes in `p+1` (the last
  legal voting epoch) → **enacted** entering `p+3`, not expired. A vote in `p+2` fails with
  `VotingOnExpiredGovAction [(voter, gaid)]`.
- **Existing golden data**: `.../Imp/EpochSpec.hs:85` (lifetime 1, `passNEpochs 3`) and
  `.../Imp/EpochSpec.hs:63-84` (lifetime 4, `passNEpochs 5` then one more);
  `.../Imp/GovSpec.hs:790` "expired gov-actions" for `VotingOnExpiredGovAction`
  (`disableInConformanceIt` against formal-ledger-specifications#923, `GovSpec.hs:788`);
  `.../Imp/RatifySpec.hs:1685-1707` "Same lineage" shows an action enacted in the pass
  `reCurrentEpoch > gasExpiresAfter`

---

### GOV-22: DISPROVED — "a vote cast in the final legal epoch can never be counted"
- **Severity**: REFUTED
- **Verified**: REFUTED by review 2026-09-03
- **Deviation**: n/a — refuted
- **Applies to**: Conway, Dijkstra
- **Behaviour**: the claim that a vote cast in epoch `p+L` is legal but useless — because the pass
  it lands in has `reCurrentEpoch = p+L+1 > gasExpiresAfter`, so the action "is expired in that
  pass and never ratified" — is **false**. `ratifyTransition` tests acceptance **first** and enacts
  on success; the `gasExpiresAfter < reCurrentEpoch` expiry test sits only on the `else` branch
  (`Rules/Ratify.hs:337-359`). A vote cast in epoch `p+L` is legal
  (`Rules/Gov.hs:360-362`, `curEpoch <= gasExpiresAfter`) and **is** counted in the pass
  `reCurrentEpoch = p+L+1`; if that pass accepts, the action is enacted entering `p+L+2`. Nothing
  filters expired actions out of the ratify signal beforehand — `Governance/DRepPulser.hs:370-374`
  only reorders. Useful voting epochs are `p … p+L`, and the last of them is as useful as any
  other. The surviving true content now lives in GOV-21.
- **Naive-implementation trap**: — see GOV-21
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:337-359`
  ```haskell
      if prevActionAsExpected gas ensPrevGovActionIds
        && validCommitteeTerm govAction ensCurPParams reCurrentEpoch
        && not rsDelayed
        && withdrawalCanWithdraw govAction ensTreasury
        && acceptedByEveryone env st gas
        then do
          ...                                    -- enacted, expiry never consulted
        else do
          st' <- trans @(RATIFY era) $ TRC (env, st, RatifySignal sigs)
          if gasExpiresAfter < reCurrentEpoch
            then pure $ st' & rsExpiredL %~ Set.insert gasId
            else pure st'
  ```
- **Consequence if wrong**: implementing the disproved claim (dropping expired actions before the
  acceptance test) would discard actions the Haskell ledger enacts → chain divergence.
- **Test vector**: — see GOV-21 ("last-legal-epoch vector")
- **Existing golden data**: `.../Imp/RatifySpec.hs:1685-1707` "Same lineage" — with
  `govActionLifetime = 2`, `c2` proposed in epoch `p` is enacted at the boundary entering `p+4`,
  i.e. in the pass where `reCurrentEpoch = p+3 > gasExpiresAfter = p+2`
  (`disableInConformanceIt`, formal-ledger-specifications#923). The `VotingOnExpiredGovAction`
  failure itself is `.../Imp/GovSpec.hs:790` "expired gov-actions", **not** `:801`, which is
  "non-existent gov-actions" (`GovActionsDoNotExist`).

---

### GOV-23: `delayingAction` set, and `rsDelayed` is reset at every pulser start — the delay is *within one pass*
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `rsDelayed` decides which actions are skipped in a pass, hence the enactment epoch of everything behind a delaying action
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `delayingAction` is `True` for `NoConfidence`, `HardForkInitiation`,
  `UpdateCommittee`, `NewConstitution`; `False` for `TreasuryWithdrawals`, `ParameterChange`,
  `InfoAction`. Once one delaying action is enacted in a RATIFY pass, `rsDelayed` becomes `True`
  and **every remaining action in that pass** is skipped (`&& not rsDelayed`). But
  `finishDRepPulser` seeds each new pass with `rsDelayed = False` — the flag is **not** persisted
  across epoch boundaries. Because the four delaying actions occupy the four lowest
  `actionPriority` values (0–3), one delaying enactment effectively costs exactly one epoch for
  everything else.
- **Naive-implementation trap**: persisting `rsDelayed` in the governance state across epochs
  (the doc comment on the field invites exactly this), which would delay two epochs.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:283-290` and
  `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:410-416`
  ```haskell
      !ratifyState =
        RatifyState
          { rsEnactState = dpEnactState
          , rsEnacted = mempty
          , rsExpired = mempty
          , rsDelayed = False
          }
  ```
- **Consequence if wrong**: actions enacted one epoch late for the rest of time.
- **Test vector**: `govActionLifetime ≥ 3` (with a shorter lifetime `c3` expires in the pass
  `reCurrentEpoch = p+3` instead of enacting — that is GOV-24's case). Four chained
  `NewConstitution` proposals `c0→c1→c2→c3`, all fully voted in epoch `p`. Expected: `c0` enacted
  entering `p+2`, `c1` entering `p+3`, `c2` entering `p+4`, `c3` entering `p+5` — one per boundary.
- **Existing golden data**: `.../Imp/RatifySpec.hs:1610-1636` "A delaying action delays its child
  even when both ere proposed and ratified in the same epoch"

---

### GOV-24: **STALE COMMENT** — a delayed proposal does *not* get its expiry extended
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the Haddock promises an expiry extension the code does not implement; implementing the comment keeps proposals the chain discards and refunds
- **Applies to**: Conway, Dijkstra
- **Behaviour**: the Haddock on `rsDelayed` claims "each active proposal that has not become
  invalid will have its expiry date extended by one epoch". There is **no such code**: a
  `grep` for expiry extension over `eras/` finds only that comment. In `ratifyTransition`, the
  `not rsDelayed` guard sends the action down the `else` branch, which still applies the
  `gasExpiresAfter < reCurrentEpoch` expiry test. A proposal starved by repeated delaying
  enactments simply expires.
- **Naive-implementation trap**: implementing the comment. That keeps proposals alive that the
  Haskell ledger discards (and refunds).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:263-271`
  ```haskell
    , rsDelayed :: !Bool
    -- ^ This flag is set to true if one of the proposals that was ratified at the
    -- last epoch boundary was a delaying action. This means that no other
    -- proposals will be ratified this epoch and each active proposal that has not
    -- become invalid will have its expiry date extended by one epoch.
  ```
  contradicted by `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:337-359`.
- **Consequence if wrong**: divergent proposal set and refunds.
- **Test vector**: `govActionLifetime = 2`; chained constitutions `c0..c3` plus three chained
  `ParameterChange`s, all voted Yes in epoch `p`. Expected (from the ImpTest): `c0`, `c1`, `c2`
  enact on successive boundaries and `c3` **expires**; the `ParameterChange` chain also expires
  with `getLastEnactedParameterChange == SNothing`.
- **Existing golden data**: `.../Imp/RatifySpec.hs:1682-1757` "An action expires when delayed
  enough even after being ratified" — both "Same lineage" and "Other lineage".
  Note both are marked `disableInConformanceIt` against
  <https://github.com/IntersectMBO/formal-ledger-specifications/issues/923>: the Agda spec and the
  Haskell ledger currently disagree here; **the Haskell behaviour is the chain's behaviour**.

---

### GOV-25: competing proposals are considered in a global priority order, then submission order, in one sequential fold
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — priority plus a stable submission order decides which of two competing proposals is enacted
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `runConwayRatify` applies `reorderActions` to the signal before running RATIFY.
  `reorderActions = SS.fromList . sortOn (actionPriority . gasAction) . toList` — a **stable**
  sort, so within one priority the original `Proposals` `OMap` order (= submission order, across
  epochs) is preserved. Priorities: `NoConfidence 0`, `UpdateCommittee 1`, `NewConstitution 2`,
  `HardForkInitiation 3`, `ParameterChange 4`, `TreasuryWithdrawals 5`, `InfoAction 6`. The
  RATIFY fold is sequential and state-carrying: each enactment updates `EnactState` (including
  `ensPrevGovActionIds`, `ensCurPParams`, `ensTreasury`, `ensCommittee`) for the *next* action in
  the same pass.
- **Naive-implementation trap**: (a) sorting per purpose-tree instead of globally; (b) using an
  unstable sort; (c) evaluating all actions against the same starting `EnactState` (which breaks
  chained `ParameterChange` enactment and the cumulative treasury check).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:534-544`
  ```haskell
  actionPriority :: GovAction era -> Int
  actionPriority NoConfidence {} = 0
  actionPriority UpdateCommittee {} = 1
  actionPriority NewConstitution {} = 2
  actionPriority HardForkInitiation {} = 3
  actionPriority ParameterChange {} = 4
  actionPriority TreasuryWithdrawals {} = 5
  actionPriority InfoAction {} = 6

  reorderActions = SS.fromList . sortOn (actionPriority . gasAction) . toList
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:370-379`.
- **Consequence if wrong**: a different action wins → chain divergence.
- **Test vector**: PV≥10 (`NoConfidence` and `UpdateCommittee` are not proposable during bootstrap
  — GOV-17). Submit `UpdateCommittee` U (first), then `NoConfidence` N1, then `NoConfidence`
  N2, all fully voted. Expected: **N1** is enacted (priority 0 beats 1; N1 before N2), U and N2 are
  pruned as siblings, `committeeGovStateL == SNothing`, no proposals remain.
  Second vector: three chained `ParameterChange`s `p0→p1→p2` fully voted → all three enact at the
  same boundary and the final `txFeePerByte` is `p2`'s value.
- **Existing golden data**: `.../Imp/EnactSpec.hs:409-444` "higher action priority wins";
  `.../Imp/EnactSpec.hs:445-476` "proposals of same priority are enacted in order of submission";
  `.../GovActionReorderSpec.hs:30-34` ("same priority actions are not rearranged")

---

### GOV-26: `prevActionAsExpected` — only *parented* actions are chained; `TreasuryWithdrawals` and `InfoAction` are always "as expected"
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — test vector rebuilt (the old one was pruned as a sibling) and golden data reattributed
- **Deviation**: MUST-INHERIT — the parent check decides whether an action is ratifiable in a given pass
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `withGovActionParent` maps the action to one of four purpose lenses:
  `ParameterChange → grPParamUpdate`, `HardForkInitiation → grHardFork`,
  `NoConfidence` **and** `UpdateCommittee → grCommittee` (they share one tree),
  `NewConstitution → grConstitution`. `TreasuryWithdrawals` and `InfoAction` have **no** parent and
  short-circuit to the `noParent` value (`True` in `prevActionAsExpected`, `Just psWithGas` in
  `proposalsAddAction`, i.e. they are appended to the `OMap` but not to any tree).
  `prevActionAsExpected` requires `parent == prevGovActionIds ^. govRelationL` — an exact match
  against the *current* root of that purpose's tree, recomputed after every enactment in the pass.
- **Naive-implementation trap**: giving `NoConfidence` and `UpdateCommittee` separate lineages, or
  giving `TreasuryWithdrawals` a lineage (it has a `StrictMaybe ScriptHash`, not a parent).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:852-860`
  ```haskell
  withGovActionParent gas noParent f =
    case gas ^. gasActionL of
      ParameterChange parent _ _ -> f grPParamUpdateL parent (GovPurposeId (gas ^. gasIdL))
      HardForkInitiation parent _ -> f grHardForkL parent (GovPurposeId (gas ^. gasIdL))
      TreasuryWithdrawals _ _ -> noParent
      NoConfidence parent -> f grCommitteeL parent (GovPurposeId (gas ^. gasIdL))
      UpdateCommittee parent _ _ _ -> f grCommitteeL parent (GovPurposeId (gas ^. gasIdL))
      NewConstitution parent _ -> f grConstitutionL parent (GovPurposeId (gas ^. gasIdL))
      InfoAction -> noParent
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:364-367`.
- **Consequence if wrong**: proposals become ratifiable/unratifiable at the wrong time.
- **Test vector**: PV≥10. Epoch `p`: submit `NoConfidence` N (parent `SNothing`) and
  `TreasuryWithdrawals` T; vote Yes on both. Expected: N enacted entering `p+2`; T is delayed by
  `rsDelayed` (GOV-23), **not** pruned — it has no lineage — and is enacted entering `p+3`.
  In epoch `p+2` submit `UpdateCommittee` U₁ with parent `SJust N` → accepted and ratifiable; and
  U₂ with parent `SNothing` → `InvalidPrevGovActionId`, because `NoConfidence` and
  `UpdateCommittee` share `grCommittee`, whose root is now N.
  Note a `UpdateCommittee` submitted *before* N with parent `SNothing` does not demonstrate this:
  it is a sibling of N under the same root and is deleted with its descendants by
  `proposalsApplyEnactment` when N enacts (`Governance/Proposals.hs:533-541`, GOV-28), so it never
  reaches the ratify-time parent check.
- **Existing golden data**: `.../Imp/GovSpec.hs:958` "valid GovPurposeId but invalid purpose"
  (a `NoConfidence` pointing at a constitution id) for the tree-sharing. **No ImpTest isolates
  `prevActionAsExpected` at ratification time**; the ratify-time check is exercised only
  indirectly by `.../Imp/EnactSpec.hs:445-476`. (`GovSpec.hs:923-969` are *submission-time*
  `InvalidPrevGovActionId` failures from `proposalsAddAction` — that is GOV-27, not this finding.)

---

### GOV-27: proposal submission is rejected unless the parent is the current root or an existing node of the same tree
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether a proposal-carrying transaction is accepted
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `proposalsAddAction` returns `Nothing` (→ `InvalidPrevGovActionId`) unless either
  `parent == pRoots ^. govRelationL . prRootL` (attach as a root child) or
  `SJust parentId` with `parentId` already a node in that purpose's `PGraph`. So you may point at
  any *in-flight* proposal of the same purpose, or at the last-enacted one, but not at an
  arbitrary id, not at an id of a different purpose, and not at `SNothing` once that purpose has a
  root.
- **Naive-implementation trap**: only comparing against the last-enacted id (rejects legitimate
  chains built inside a single epoch), or accepting any id present anywhere in `pProps`
  (accepts cross-purpose parents).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Proposals.hs:320-334`
  ```haskell
      update govRelationL parent newId
        | parent == ps ^. pRootsL . govRelationL . prRootL =
            Just $
              psWithGas
                & pRootsL . govRelationL . prChildrenL %~ Set.insert newId
                & pGraphL . govRelationL . pGraphNodesL %~ Map.insert newId (PEdges parent Set.empty)
        | SJust parentId <- parent
        , Map.member parentId $ ps ^. pGraphL . govRelationL . pGraphNodesL =
            Just $ ...
        | otherwise = Nothing
  ```
- **Consequence if wrong**: accepting or rejecting the wrong transactions.
- **Test vector**: submit `ParameterChange` P1 (parent `SNothing`). In the *same* tx or a later one
  submit P2 with parent `SJust P1` → accepted. Submit P3 with parent `SJust (P1 with ix+999)` →
  `InvalidPrevGovActionId`. Submit P4 with parent = a `NewConstitution` id → `InvalidPrevGovActionId`.
- **Existing golden data**: `.../Imp/GovSpec.hs:245-261` "Proposals submitted without proper parent
  fail"; `.../Imp/GovSpec.hs:958` "valid GovPurposeId but invalid purpose"

---

### GOV-28: enactment prunes siblings + their descendants; expiry prunes descendants
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — pruning decides the surviving proposal set and which deposits are refunded
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `proposalsApplyEnactment` first removes all expired ids **with their whole
  descendant subtrees**, then folds the enacted sequence: for each enacted action it deletes every
  *sibling* (other child of the current root) with its descendants, promotes the enacted id to
  root, and re-parents the enacted node's own children as the new root children. All three
  categories (enacted, removed-due-to-enactment, expired) are refunded identically.
- **Naive-implementation trap**: removing only the enacted node, or only direct siblings without
  descendants, or forgetting that expiry cascades to descendants.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Proposals.hs:533-549`
  ```haskell
          enactFromRoot govRelationL parent gpi =
            let siblings =
                  Set.delete gai $
                    Set.map unGovPurposeId (ps ^. pRootsL . govRelationL . prChildrenL)
                newRootChildren = ... peChildren pe
                (withoutSiblings, removedActions) = proposalsRemoveWithDescendants siblings ps
  ```
  and `:504` (`proposalsRemoveWithDescendants expiredGais props`).
- **Consequence if wrong**: divergent proposal set and refunds.
- **Test vector**: root `SNothing` for `PParamUpdate`; children A and B; A has children A1, A2; B
  has child B1. Enact A. Expected: B, B1 removed (refunded); A removed and promoted to root;
  A1, A2 become the new root children.
- **Existing golden data**: `.../Imp/GovSpec.hs:474-510` "Subtrees are pruned when competing
  proposals are enacted"; `.../Imp/GovSpec.hs:262-297` "Subtrees are pruned when proposals expire"

---

### GOV-29: refund destination is the proposal's return-account **credential**; if the account is gone the deposit goes to the treasury
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether a deposit reaches an account or the treasury, and the preservation-of-value check depends on it
- **Applies to**: Conway, Dijkstra
- **Behaviour**: at the epoch boundary, `returnProposalDeposits` adds `gasDeposit` to the *balance*
  of the account identified by `gasReturnAddr ^. accountAddressCredentialL`. If that account no
  longer exists, the deposit is recorded as **unclaimed** and moved into the treasury together
  with the era's donations. The network id in the return address is dropped for the lookup.
- **Naive-implementation trap**: burning the unclaimed deposit, or leaving it in the deposits pot
  (`utxosDeposited` is recomputed from `totalObligation`, so a leftover would break the ledger
  value invariant), or creating a fresh account.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:188-197`
  ```haskell
  returnProposalDeposits removedProposals oldAccounts =
    foldr' processProposal (oldAccounts, mempty) removedProposals
    where
      processProposal gas (!accounts, !unclaimed)
        | (Just _accountState, newAccounts) <- updateLookupAccountState addRefund cred accounts =
            (newAccounts, unclaimed)
        | otherwise = (accounts, Map.insert (gasId gas) (gasDeposit gas) unclaimed)
        where
          addRefund = balanceAccountStateL <>~ compactCoinOrError (gasDeposit gas)
          cred = gasReturnAddr gas ^. accountAddressCredentialL
  ```
  and `:351-354` (`casTreasuryL <>~ (utxoState0 ^. utxosDonationL <> fold unclaimed)`).
- **Consequence if wrong**: wrong refunds and a broken preservation-of-value check.
- **Test vector**: register account R, propose with return address R and deposit 1000, then
  deregister R, then let the proposal expire. Expected: treasury increases by 1000; no account
  receives it; `GovInfoEvent`'s fourth component contains `{gaid ↦ Coin 1000}`.
- **Existing golden data**: `.../Imp/EpochSpec.hs:496-...` "emits event GovInfoEvent"

---

### GOV-30: post-bootstrap, the return account and all withdrawal accounts must exist **at proposal time**
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether a proposal-carrying transaction is accepted from PV10
- **Applies to**: Conway/Dijkstra PV≥10 only
- **Behaviour**: `unless bootstrapPhase`, GOV requires `isAccountRegistered` for
  `pProcReturnAddr` (`ProposalReturnAccountDoesNotExist`) and, for `TreasuryWithdrawals`, for every
  withdrawal target (`TreasuryWithdrawalReturnAccountsDoNotExist`). These checks use the
  `CertState` **after** the tx's certificates have been applied.
- **Naive-implementation trap**: applying the checks during bootstrap too, or against the
  pre-certificate `CertState` (which would reject a tx that registers the account and proposes in
  one go).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:504-520`
  ```haskell
          unless (hardforkConwayBootstrapPhase $ pp ^. ppProtocolVersionL) $ do
            let refundAddress = proposal ^. pProcReturnAddrL
                govAction = proposal ^. pProcGovActionL
            isAccountRegistered (refundAddress ^. accountAddressCredentialL) (certDState ^. accountsL)
              ?! (injectFailure . ProposalReturnAccountDoesNotExist) refundAddress
  ```
  (`certDState` comes from `GovEnv`'s `certState`, which `Rules/Ledger.hs:433` binds to
  `certStateAfterCERTS`).
- **Consequence if wrong**: block validity divergence.
- **Test vector**: a single tx registering account R and proposing with return address R →
  accepted at PV10+. The same proposal without the registration cert → `ProposalReturnAccountDoesNotExist`.
- **Existing golden data**: `.../Imp/GovSpec.hs:91` "ProposalReturnAccountDoesNotExist";
  `.../Imp/GovSpec.hs:1063` "Fails predicate when treasury withdrawal has nonexistent return address"

---

### GOV-31: treasury-withdrawal sum check is **cumulative within a RATIFY pass**, against a snapshot treasury
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the cumulative check against the evolving `ensTreasury` decides which withdrawals are enacted
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `withdrawalCanWithdraw (TreasuryWithdrawals m _) treasury = Map.foldr' (<+>) zero m <= treasury`
  is evaluated against `ensTreasury` of the *evolving* `EnactState`. `ENACT` subtracts each
  enacted withdrawal's total from `ensTreasury`. `ensTreasury` was seeded from the treasury at the
  boundary the pulser was created (`dpEnactState = mkEnactState govState & ensTreasuryL .~ epochState ^. treasuryL`).
  Withdrawals are considered in submission order (all share priority 5), and a withdrawal that no
  longer fits is skipped while later, smaller ones can still succeed. When the signal is exhausted,
  `ensTreasury` is reset to `Coin 0`.
- **Naive-implementation trap**: (a) checking each withdrawal against the *original* treasury, so
  several proposals can jointly overdraw; (b) checking against the live treasury at the boundary;
  (c) stopping at the first over-large withdrawal instead of skipping it.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:292-295` and `:360`
  ```haskell
  withdrawalCanWithdraw :: GovAction era -> Coin -> Bool
  withdrawalCanWithdraw (TreasuryWithdrawals m _) treasury =
    Map.foldr' (<+>) zero m <= treasury
  withdrawalCanWithdraw _ _ = True
  ...
      SSeq.Empty -> pure $ st & rsEnactStateL . ensTreasuryL .~ Coin 0
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:97-103`.
- **Consequence if wrong**: a negative treasury / value not preserved → chain divergence.
- **Test vector**: treasury 1000. Three withdrawal proposals of 600, 600, 300 submitted in that
  order in one epoch, all fully voted. Expected: #1 enacts (treasury→400), #2 is skipped
  (600 > 400), #3 enacts (treasury→100). Final treasury 100, accounts credited 900.
- **Existing golden data**: `.../Imp/EnactSpec.hs:140-189` "Withdrawals exceeding treasury
  submitted in several proposals within the same epoch" (expected treasury computed by exactly
  this skip-fold); `.../Imp/EnactSpec.hs:108,130` for the single-proposal and `> maxBound Word64` cases

---

### GOV-32: at the boundary, withdrawals to accounts that vanished are silently dropped and the funds stay in the treasury
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether the treasury moves and which accounts are credited
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `applyEnactedWithdrawals` keeps only entries whose credential
  `isAccountRegistered`, subtracts **only those** from the treasury, credits them to accounts, and
  then clears `ensWithdrawals`/`ensTreasury`. The `ENACT`-time subtraction from `ensTreasury` is
  bookkeeping inside the pulser only; the real treasury movement happens here.
  `ensWithdrawals` is keyed by credential with `Map.unionWith (<>)`, so two withdrawals to the
  same credential in one pass are summed.
- **Naive-implementation trap**: paying out to a deregistered account, or subtracting the full
  proposed amount from the treasury and burning the undeliverable part.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:227-240`
  ```haskell
        successfulWithdrawls =
          Map.mapMaybeWithKey
            (\cred w -> compactCoinOrError w <$ guard (isAccountRegistered cred accounts))
            enactedWithdrawals
        chainAccountState' =
          chainAccountState
            & casTreasuryL %~ (<-> fromCompact (fold successfulWithdrawls))
        dState' = dState & accountsL %~ addToBalanceAccounts successfulWithdrawls
  ```
- **Consequence if wrong**: wrong treasury, wrong balances → divergence.
- **Test vector**: propose a withdrawal of 500 to account A (registered), get it ratified, and
  deregister A in the epoch before the enactment boundary. Expected: treasury unchanged, A absent,
  no payout, and the proposal is still consumed (deposit refunded to the return address).
- **Existing golden data**: NONE for the deregistration race specifically; the sum/clearing
  behaviour is covered by `.../Imp/EnactSpec.hs:67-107` "Modify EnactState as expected"

---

### GOV-33: `ZeroTreasuryWithdrawals` checks the **total**, not each entry
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: REPORT-UPSTREAM — the `hardforkConwayBootstrapPhase` exemption on this check was deleted in 2026 (`c2c95f79b`) with no replacement gate, so current source rejects a PV9 proposal a PV9 node accepted; the removal was justified by chain replay, not by a version gate
- **Applies to**: Conway, Dijkstra (all PVs — the changelog notes it was made permanent)
- **Behaviour**: `F.fold wdrls /= mempty` — a withdrawal map whose entries sum to a non-zero Coin
  is fine even if individual entries are `Coin 0`; an empty map, or a map of all zeroes, fails.
- **Naive-implementation trap**: requiring every entry to be `> 0`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:549-550`
  ```haskell
              -- The sum of all withdrawals must be positive
              F.fold wdrls /= mempty ?! (injectFailure . ZeroTreasuryWithdrawals) pProcGovAction
  ```
- **Consequence if wrong**: block validity divergence.
- **Test vector**: `TreasuryWithdrawals {A ↦ 0, B ↦ 1}` → accepted. `{A ↦ 0}` → `ZeroTreasuryWithdrawals`.
  `{}` → `ZeroTreasuryWithdrawals`.
- **Existing golden data**: `.../Imp/GovSpec.hs:1108` "Fails for empty withdrawals"

---

### GOV-34: `UpdateCommittee` semantics — remove first, then union with additions, threshold always replaced
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the remove-then-union order and the unconditional threshold replacement set the committee that gates everything afterwards
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `updatedCommittee membersToRemove membersToAdd newThreshold` computes
  `Map.union membersToAdd (currentMembers `Map.withoutKeys` membersToRemove)` — additions win over
  survivors with the same cold credential (so re-adding an existing member updates their expiry),
  and `committeeThreshold` is unconditionally set to `newThreshold`. With no prior committee it is
  `Committee membersToAdd newThreshold`. GOV rejects a proposal whose add- and remove-sets
  intersect (`ConflictingCommitteeUpdate`) and one whose additions have
  `expiry <= currentEpoch` (`ExpirationEpochTooSmall`).
- **Naive-implementation trap**: applying additions before removals (a member in both sets would
  then be removed — but GOV forbids that case, so the real trap is the union bias: it is
  left-biased on `membersToAdd`), or leaving the threshold untouched when the proposal "only"
  changes membership.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:124-133`
  ```haskell
  updatedCommittee membersToRemove membersToAdd newThreshold committee =
    case committee of
      SNothing -> Committee membersToAdd newThreshold
      SJust (Committee currentMembers _) ->
        let newCommitteeMembers =
              Map.union
                membersToAdd
                (currentMembers `Map.withoutKeys` membersToRemove)
         in Committee newCommitteeMembers newThreshold
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:551-556`.
- **Consequence if wrong**: wrong committee membership/quorum → divergent ratification thereafter.
- **Test vector**: committee `{c1↦10, c2↦10}` threshold `1/2`. `UpdateCommittee` removing `{c2}`,
  adding `{c1↦20, c3↦20}`, threshold `2/3`. Expected: `{c1↦20, c3↦20}` with threshold `2/3`.
  Boundary: adding `{c4 ↦ currentEpoch}` at proposal time → `ExpirationEpochTooSmall`.
- **Existing golden data**: `.../Imp/EnactSpec.hs:626-653` "Removing CC with UpdateCommittee /
  Registered"; `.../Imp/GovSpec.hs:100` "ExpirationEpochTooSmall"; `:139` "ConflictingCommitteeUpdate"

---

### GOV-35: `validCommitteeTerm` is re-evaluated at **ratification** time against the current epoch
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — re-evaluating the term at ratification time decides the epoch a committee update is enacted
- **Applies to**: Conway, Dijkstra
- **Behaviour**: RATIFY requires every *added* member's expiry to satisfy
  `<= addEpochInterval reCurrentEpoch ppCommitteeMaxTermLength`, using `ensCurPParams` of the
  evolving `EnactState`. A proposal that was legal when submitted may be unratifiable now, and —
  crucially — becomes ratifiable again later as `reCurrentEpoch` advances toward the proposed
  expiry (it is not permanently rejected). Removals are unconstrained.
- **Naive-implementation trap**: validating the term only at proposal time, or treating a failure
  as permanent invalidity.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:375-381`
  ```haskell
  validCommitteeTerm govAction pp currentEpoch =
    case govAction of
      UpdateCommittee _ _ newMembers _ -> withinMaxTermLength newMembers
      _ -> True
    where
      committeeMaxTermLength = pp ^. ppCommitteeMaxTermLengthL
      withinMaxTermLength = all (<= addEpochInterval currentEpoch committeeMaxTermLength)
  ```
- **Consequence if wrong**: wrong ratification epoch for committee updates.
- **Test vector**: `committeeMaxTermLength = M`, `govActionLifetime ≥ 6` (the proposal sits on the
  `else` branch for passes `e+1 … e+6` and expires there if `L ≤ 5` — GOV-21). In epoch `e` propose
  adding a member with expiry `e + M + 7` and fully vote it. Expected: not enacted for the next 7
  boundaries; the first qualifying pass is `reCurrentEpoch = e+7` (since
  `e+M+7 <= addEpochInterval (e+7) M`), so it is **enacted entering `e+8`**. Unrelated actions
  ratify normally in the meantime.
- **Existing golden data**: `.../Imp/RatifySpec.hs:1758-1822` "proposals to update the committee
  get delayed if the expiration exceeds the max term"

---

### GOV-36: elected committee members may serve through their expiry epoch inclusive — the `maxTermLength = 0` case
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the inclusive expiry decides whether a member's vote counts
- **Applies to**: Conway, Dijkstra PV≥10
- **Behaviour**: a member with `expiry == currentEpoch` is still active (`currentEpoch > expiry` is
  false; `currentEpoch <= validUntil` is true). With `committeeMaxTermLength = 0` a newly elected
  member is already expired by the time their election is enacted (two boundaries after the
  proposal), so their votes never count.
- **Naive-implementation trap**: `>=`/`<` comparisons, which shift the whole committee term by an
  epoch.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:152` (`currentEpoch > expiry`)
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:472-476`
  ```haskell
      isActive coldKey validUntil =
        case Map.lookup coldKey hotKeys of
          Just (CommitteeMemberResigned _) -> False
          Just _ -> currentEpoch <= validUntil
          Nothing -> False
  ```
- **Consequence if wrong**: committee quorum off by one epoch.
- **Test vector**: `committeeMaxTermLength = 0`, PV≥10. Epoch `e`: `UpdateCommittee` adding member
  `c` with expiry `e+1` — the only value that passes both `ExpirationEpochTooSmall`
  (`Gov.hs:555`, needs `expiry > e`) and `validCommitteeTerm` at the pass `reCurrentEpoch = e+1`
  (`Ratify.hs:381`, needs `expiry <= e+1+0`); DRep and SPO vote Yes. Expected: `c` is a committee
  member from the boundary entering `e+2` and is **already expired** there (`e+2 > e+1`), so a
  `HardForkInitiation` that only `c` votes Yes on has `isCommitteeAccepted == False`.
  (`RatifySpec.hs:1852-1919`.)
- **Existing golden data**: `.../Imp/RatifySpec.hs:1823-2023` "Committee members can serve full
  `CommitteeMaxTermLength`" (`maxTermLength = 0 / 1 / 2`)

---

### GOV-37: `CommitteeState` entries survive re-election — a resigned member must be *removed* before re-adding
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a surviving `CommitteeMemberResigned` marker changes the committee quorum denominator
- **Applies to**: Conway, Dijkstra
- **Behaviour**: at each epoch boundary `updateCommitteeState` keeps only those `csCommitteeCreds`
  entries whose cold credential is in the (new) committee: `Map.intersection creds members`. A
  member who resigned and is then re-added by a subsequent `UpdateCommittee` never loses their
  `CommitteeMemberResigned` marker, so they stay inert. Removing them (which drops the entry) and
  re-adding them restores a clean slate.
- **Naive-implementation trap**: clearing the `CommitteeState` entry on (re-)election, which would
  silently un-resign a member.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:423-427`
  ```haskell
  updateCommitteeState :: StrictMaybe (Committee era) -> CommitteeState era -> CommitteeState era
  updateCommitteeState committee (CommitteeState creds) =
    CommitteeState $ Map.intersection creds members
    where
      members = foldMap' committeeMembers committee
  ```
- **Consequence if wrong**: wrong committee quorum denominator.
- **Test vector**: add `cc`, authorise a hot key, resign, re-add `cc` via `UpdateCommittee` →
  `cc` is **still resigned**. Then remove `cc`, then add `cc` again, authorise a hot key →
  `cc` is now active.
- **Existing golden data**: `.../Imp/EnactSpec.hs:558-605` "CC re-election"

---

### GOV-38: hot-key authorisation is allowed for members of *pending* `UpdateCommittee` proposals; at PV≥11 such members still cannot vote
- **Severity**: VALIDITY (PV boundary is CONSENSUS-CRITICAL)
- **Verified**: CORRECTED by review 2026-09-03 — four tests under "Potential future committee members", not three
- **Deviation**: MUST-INHERIT — decides whether the certificate and the subsequent vote are accepted across the PV10/PV11 boundary
- **Applies to**: Conway, Dijkstra; behaviour changes at PV11
- **Behaviour**: `GOVCERT` accepts `AuthCommitteeHotKey`/`ResignCommitteeColdKey` for a cold
  credential that is either in the current committee **or** appears in the `membersToAdd` of any
  in-flight `UpdateCommittee` proposal (`cgceCommitteeProposals`), otherwise
  `ConwayCommitteeIsUnknown`. A previously-resigned cold credential is always rejected
  (`ConwayCommitteeHasPreviouslyResigned`) regardless.
  At PV≤10 such a "future" member could already cast committee votes, which then counted once the
  election was enacted (and were discarded if it was rejected). From PV11
  (`hardforkConwayDisallowUnelectedCommitteeFromVoting`), GOV rejects any vote from a hot
  credential not authorised by an **elected** member: `UnelectedCommitteeVoters`.
- **Naive-implementation trap**: gating the hot-key certificate on current membership only, or
  applying the PV11 vote restriction at PV10.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:196-205`
  ```haskell
        failOnJust coldCredResigned $ injectFailure . ConwayCommitteeHasPreviouslyResigned
        let isCurrentMember =
              strictMaybe False (Map.member coldCred . committeeMembers) cgceCurrentCommittee
            committeeUpdateContainsColdCred GovActionState {gasProposalProcedure} =
              case pProcGovAction gasProposalProcedure of
                UpdateCommittee _ _ newMembers _ -> Map.member coldCred newMembers
                _ -> False
            isPotentialFutureMember =
              any committeeUpdateContainsColdCred cgceCommitteeProposals
        isCurrentMember || isPotentialFutureMember ?! (injectFailure . ConwayCommitteeIsUnknown) coldCred
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:478-481`.
- **Consequence if wrong**: block validity divergence at the PV10→11 boundary and wrong quorum.
- **Test vector**: propose `UpdateCommittee` adding `cc` (do not ratify). `AuthCommitteeHotKey cc h`
  → accepted at every PV. Then `h` votes on an unrelated `TreasuryWithdrawals`: PV10 → accepted
  (and counted only after the election enacts); PV11 → `UnelectedCommitteeVoters [h]`.
- **Existing golden data**: `.../Imp/GovCertSpec.hs:174-263` "Potential future committee members"
  — **four** tests: `:196` (`whenPostBootstrap`), `:210` and `:229` (both `whenMajorVersion @10`),
  `:246` (`whenMajorVersionAtLeast @11`)

---

### GOV-39: DRep registration deposit must match the current param; unregistration refund must match the **stored** deposit
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides transaction validity and the deposits pot balance
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `ConwayRegDRep cred deposit _` requires `deposit == ppDRepDeposit` (current
  parameter) and stores `drepDeposit = ppDRepDepositCompact`. `ConwayUnRegDRep cred refund`
  requires `refund == drepState ^. drepDepositL` — the amount actually paid at registration, which
  can differ from the current parameter after a `ParameterChange`. The refund mismatch is only
  reported when the DRep exists (an unregistered DRep gives `ConwayDRepNotRegistered`).
  Unregistering also clears `dRepDelegationAccountStateL` for every account in `drepDelegs`.
- **Naive-implementation trap**: validating the unregistration refund against the current
  `ppDRepDeposit`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:234-242`
  ```haskell
      ConwayUnRegDRep cred refund -> do
        let mDRepState = Map.lookup cred (certState ^. certVStateL . vsDRepsL)
            drepRefundMismatch = do
              drepState <- mDRepState
              let paidDeposit = drepState ^. drepDepositL
              guard (refund /= paidDeposit)
              pure paidDeposit
        isJust mDRepState ?! (injectFailure . ConwayDRepNotRegistered) cred
        failOnJust drepRefundMismatch $ injectFailure . ConwayDRepIncorrectRefund . Mismatch refund
  ```
- **Consequence if wrong**: block validity divergence and a broken deposits pot.
- **Test vector**: register a DRep with `drepDeposit = 500`; enact a `ParameterChange` raising it
  to `1000`; unregister with `refund = 1000` → `ConwayDRepIncorrectRefund (Mismatch 1000 500)`;
  with `refund = 500` → accepted.
- **Existing golden data**: `.../Imp/GovCertSpec.hs:80` "invalid deposit provided with DRep
  registration cert"; `:98` "invalid refund provided with DRep deregistration cert"

---

### GOV-40: DRep expiry is `currentEpoch + drepActivity − numDormantEpochs`, except at PV9
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — golden line range corrected and the #926 conformance flag noted
- **Deviation**: MUST-INHERIT — the stored expiry is what RATIFY compares against, so it decides the DRep denominator
- **Applies to**: Conway, Dijkstra; PV9 differs
- **Behaviour**: `computeDRepExpiry ppDRepActivity currentEpoch = binOpEpochNo (-) (addEpochInterval currentEpoch ppDRepActivity)`
  applied to `numDormantEpochs`. Registration uses `computeDRepExpiryVersioned`, which at PV9
  **omits** the dormancy subtraction (`addEpochInterval currentEpoch drepActivity`). `UpdateDRep`
  certificates and voting always use the subtracting form at every PV.
  The "actual" expiry used for *display*/`vsActualDRepExpiry` adds `numDormantEpochs` back —
  but `RATIFY` compares against the **raw** `drepExpiry` from the pulser snapshot (see GOV-05).
- **Naive-implementation trap**: (a) applying the dormancy correction to PV9 registrations;
  (b) storing the "actual" expiry and comparing that in RATIFY; (c) forgetting the correction on
  `UpdateDRep` and on vote-refresh.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:286-306`
  ```haskell
  computeDRepExpiryVersioned pp currentEpoch numDormantEpochs
    -- Starting with version 10, we correctly take into account the number of dormant epochs
    -- when registering a drep
    | hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL) =
        addEpochInterval currentEpoch (pp ^. ppDRepActivityL)
    | otherwise =
        computeDRepExpiry (pp ^. ppDRepActivityL) currentEpoch numDormantEpochs
  ...
  computeDRepExpiry ppDRepActivity currentEpoch =
    binOpEpochNo (-) (addEpochInterval currentEpoch ppDRepActivity)
  ```
- **Consequence if wrong**: DReps expire at the wrong epoch → wrong DRep denominator.
- **Test vector**: `drepActivity = 4`, `numDormantEpochs = 2`, current epoch 4. `UpdateDRep` →
  stored `drepExpiry = 6` (`4+4−2`), *actual* expiry `8`. Register a fresh DRep in the same
  state: PV9 → `drepExpiry = 8`; PV10+ → `drepExpiry = 6`.
- **Existing golden data**: `.../Imp/EpochSpec.hs:241-338` "expiry updates are correct for a
  mixture of cases" (`disableInConformanceIt`, formal-ledger-specifications#926, `EpochSpec.hs:239-241`;
  asserts both `expectDRepExpiry` and `expectActualDRepExpiry` epoch by epoch — see `:282-294` for
  the exact `4+4−2 = 6` / actual `9` case). Lines `184-240` belong to a *different* test,
  "expiry is not updated for inactive DReps" (`:190`, #923) — see GOV-41.

---

### GOV-41: the dormant-epoch mechanism — increment condition, reset trigger, and the "already too far gone" exclusion
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — golden line ranges corrected
- **Deviation**: MUST-INHERIT — the dormancy counter shifts every DRep's expiry, hence the DRep denominator
- **Applies to**: Conway, Dijkstra
- **Behaviour**:
  * At every epoch boundary, if no remaining proposal satisfies `currentEpoch <= gasExpiresAfter`,
    `vsNumDormantEpochs` is incremented by one. Note this uses the post-enactment/post-expiry
    proposal set and the **new** epoch number, so a proposal whose `gasExpiresAfter == eNo − 1` is
    still physically present yet does not stop the counter.
  * When a transaction carrying **any** proposal is processed and `numDormantEpochs /= 0`,
    every registered DRep's `drepExpiry` is bumped by `numDormantEpochs` and the counter is reset
    to 0 — **except** for DReps whose bumped expiry would still be `< currentEpoch`, which keep
    their old value.
  * The bump is applied even though `GOV` has not yet validated the proposal; if `GOV` fails the
    whole transaction is rejected, so the bump is rolled back with it.
- **Naive-implementation trap**: (a) using `<` instead of `<=` in the increment condition;
  (b) resetting the counter at the epoch boundary rather than on proposal submission;
  (c) applying the bump to already-expired DReps.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:201-205`
  ```haskell
  updateNumDormantEpochs currentEpoch ps vState =
    if null $ OMap.filter ((currentEpoch <=) . gasExpiresAfter) $ ps ^. pPropsL
      then vState & vsNumDormantEpochsL %~ succ
      else vState
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:322-337`
  ```haskell
  updateDormantDRepExpiry currentEpoch vState =
    if numDormantEpochs == EpochNo 0
      then vState
      else
        vState
          & vsNumDormantEpochsL .~ EpochNo 0
          & vsDRepsL %~ Map.map updateExpiry
    where
      updateExpiry = drepExpiryL %~ \currentExpiry ->
          let actualExpiry = binOpEpochNo (+) numDormantEpochs currentExpiry
           in if actualExpiry < currentEpoch then currentExpiry else actualExpiry
  ```
- **Consequence if wrong**: DReps expire at the wrong epoch → wrong DRep denominator.
- **Test vector**: `govActionLifetime = 2`, `drepActivity = 100`. Propose in epoch 0. Counter stays
  0 through epoch 2, becomes 1 in epoch 3, 2 in epoch 4, 3 in epoch 5. Submit a proposal in epoch 5
  → counter 0 and every DRep's expiry `+3`.
- **Existing golden data**: `.../Imp/EpochSpec.hs:151-187` "expiry is updated based on the number of
  dormant epochs" and `:190-240` "expiry is not updated for inactive DReps" (both
  `disableInConformanceIt` against formal-ledger-specifications#923 — declared at `EpochSpec.hs:149`
  and `:188`; the Haskell behaviour is authoritative for the chain). The vector's numbers match
  `:161-183` exactly.

---

### GOV-42: voting refreshes the DRep's expiry for every DRep that voted in the transaction
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the vote refresh sets a DRep's expiry, hence whether its stake counts in later passes
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `updateVotingDRepExpiries` walks the transaction's `VotingProcedures` and, for
  every `DRepVoter cred`, sets `drepExpiry = computeDRepExpiry drepActivity currentEpoch numDormantEpochs`.
  It is composed **after** `updateDormantDRepExpiries` in the `&` pipeline, so it reads the
  already-reset counter when the same transaction also carries proposals. The two are in any case
  mutually exclusive: for the dormancy counter to be non-zero every proposal must satisfy
  `gasExpiresAfter < currentEpoch`, and `checkVotesAreNotForExpiredActions` rejects votes on
  exactly those — so whenever a vote is legal, `numDormantEpochs` is 0.
  `StakePoolVoter` and `CommitteeVoter` entries are ignored.
- **Naive-implementation trap**: refreshing expiry only via `UpdateDRep` certificates, or
  refreshing on any DRep *appearance* in the tx (e.g. as a delegatee).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:287-301`
  ```haskell
  updateVotingDRepExpiries tx currentEpoch drepActivity certState =
    let numDormantEpochs = certState ^. certVStateL . vsNumDormantEpochsL
        updateVSDReps vsDReps =
          Map.foldlWithKey'
            ( \dreps voter _ -> case voter of
                DRepVoter cred ->
                  Map.adjust
                    (drepExpiryL .~ computeDRepExpiry drepActivity currentEpoch numDormantEpochs)
                    cred
                    dreps
  ```
- **Consequence if wrong**: DReps expire at the wrong epoch.
- **Test vector**: `drepActivity = 4`. In epoch 8 (`numDormantEpochs = 0`) DRep `d` votes on any
  action. Expected `drepExpiry d == 12`, unchanged by any other DRep's activity.
- **Existing golden data**: `.../Imp/EpochSpec.hs:257-273` (within "expiry updates are correct for
  a mixture of cases", where `submitYesVote_ (DRepVoter drep2) gai` bumps drep2 only)

---

### GOV-43: dormancy/voting-expiry updates and withdrawal draining always run **before** certificates; at PV≥11 they move rule and split the failure
- **Severity**: CONSENSUS-CRITICAL (failure identity is INTEROP)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the pre-certificate drain decides whether "withdraw everything and deregister" is valid, and the PV11 failure split is what node-to-client consumers decode
- **Applies to**: Conway PV9-10 vs PV11+, Dijkstra
- **Behaviour**: at PV≤10 the `CERTS` rule's recursion is `gamma :|> txCert -> recurse gamma; then CERT txCert`,
  so the `Empty` base case executes **first**, i.e. the withdrawal validation,
  `updateDormantDRepExpiries`, `updateVotingDRepExpiries` and `drainAccounts` all happen on the
  `CertState` *before* any certificate is applied. From PV11
  (`hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule`, `pvMajor > 10`) the identical work is
  hoisted into `LEDGER`, still before `CERTS`. **The order relative to certificates is unchanged.**
  What changes is (a) the rule that reports the failure and (b) its shape: the single
  `WithdrawalsNotInRewardsCERTS` (which merged "wrong network or missing account" with
  "incomplete") becomes two distinct `LEDGER` failures, `ConwayWithdrawalsMissingAccounts` (tag 8)
  and `ConwayIncompleteWithdrawals` (tag 9). The underlying predicate is the same function,
  `withdrawalsThatDoNotDrainAccounts` — a withdrawal must equal the account balance **exactly**
  and the account address must be in the right network.
- **Naive-implementation trap**: (a) reading the `Seq` recursion left-to-right and concluding the
  drain happens *after* the certificates — it does not, at any PV, which is what makes
  "withdraw everything and deregister in one tx" legal; (b) emitting the PV11 failure shape at
  PV10 or vice versa; (c) allowing a partial withdrawal (the check is equality, not `<=`).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:231-255`
  ```haskell
    case certificates of
      Empty ->
        if hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule $ pp ^. ppProtocolVersionL
          then pure certState
          else do
            ... failOnJust (withdrawalsThatDoNotDrainAccounts withdrawals network accounts) ...
      gamma :|> txCert -> do
        certState' <- trans @(CERTS era) $ TRC (env, certState, gamma)
        trans @(EraRule "CERT" era) $ TRC (CertEnv ...) certState' txCert
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:399-408`, plus
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:130-131` for the two new failures
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:283-284` for the gate.
- **Consequence if wrong**: block validity divergence (a tx that drains and deregisters in one go
  would be wrongly rejected), and interop divergence on the reported failure.
- **Test vector**: a tx that withdraws the **full** balance of account A and also contains
  `UnRegDepositTxCert A`. Expected: valid at every Conway PV. Withdrawing `balance − 1` must fail:
  as `WithdrawalsNotInRewardsCERTS` at PV≤10 and as `ConwayIncompleteWithdrawals` at PV≥11.
- **Existing golden data**: `.../Imp/CertsSpec.hs`, `.../Imp/LedgerSpec.hs` (PV-gated withdrawal
  failure cases)

---

### GOV-44: vote replacement, same-transaction voting, and vote removal for DReps unregistered in the same tx
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — vote replacement and post-unregistration stripping decide the tally
- **Applies to**: Conway, Dijkstra
- **Behaviour**:
  * `curGovActionIds` is computed **after** the transaction's own proposals were added, so a vote
    in the same transaction on a proposal in the same transaction is legal.
  * `proposalsAddVote` is `Map.insert` into the per-body vote map keyed by voter — voting again
    replaces the earlier vote (the earlier one is only reported in the `GovRemovedVotes` event).
  * After all votes are applied, every DRep credential appearing in an `UnRegDRepTxCert` of the
    same transaction has **all** of its votes stripped from **all** proposals, not just the ones it
    voted on in this transaction.
  * Voters must exist in the post-`CERTS` state (`VotersDoNotExist`), so a DRep registered in the
    same tx may vote, and one unregistered in the same tx may not.
- **Naive-implementation trap**: rejecting a vote on a same-transaction proposal; or removing only
  the current transaction's votes when a DRep unregisters.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:610-625`
  ```haskell
      !updatedProposalStates =
        let addVoterVote ps (voter, vote, gas) = proposalsAddVote voter vote (gasId gas) ps
         in cleanupProposalVotes $ F.foldl' addVoterVote proposals knownVotesWithCast
      unregisteredDReps =
        let collectRemovals drepCreds = \case
              UnRegDRepTxCert drepCred _ -> Set.insert drepCred drepCreds
              _ -> drepCreds
         in F.foldl' collectRemovals mempty gsCertificates
      cleanupProposalVotes
        | Set.null unregisteredDReps = id
        | otherwise = ... mapProposals cleanupVoters
  ```
  and `:592` (`curGovActionIds = proposalsActionsMap proposals` — after `processProposal`).
- **Consequence if wrong**: divergent vote tallies → wrong ratification outcome.
- **Test vector**: DRep `d` votes Yes on proposal P in epoch `p`. In epoch `p+1` a tx contains
  `UnRegDRepTxCert d` (and nothing else). Expected: P's `gasDRepVotes` no longer contains `d`.
  Second vector: one tx that proposes P and votes Yes on P → accepted.
- **Existing golden data**: `.../Imp/GovSpec.hs:776` "DRep votes are removed"

---

### GOV-45: the DRep voting stake includes account balance + instant stake + proposal deposits, and drops delegations to unregistered credential DReps
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — flags the `disableInConformanceIt` test inside the cited range
- **Deviation**: MUST-INHERIT — the DRep distribution is the numerator and the denominator of every DRep ratio
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `computeDRepDistr` adds, per staking credential that has a DRep delegation,
  `instantStake + proposalDeposits + accountBalance` to that DRep's entry. For
  `DRepCredential cred` the contribution is **dropped entirely** if `cred` is not in the
  registered-DRep map; `DRepAlwaysAbstain` and `DRepAlwaysNoConfidence` are always kept.
- **Naive-implementation trap**: omitting the reward/account balance (a common miss — it is a
  separate `balanceAccountStateL` term, not part of the instant stake), or omitting proposal
  deposits, or keeping the stake of a delegation to a deregistered DRep.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:212-241`
  ```haskell
      addToDRepDistr accountState stakeAndDeposits distr = fromMaybe distr $ do
        dRep <- accountState ^. dRepDelegationAccountStateL
        let
          balance = accountState ^. balanceAccountStateL
          updatedDistr = Map.insertWith (<>) dRep (stakeAndDeposits <> balance) distr
        Just $ case dRep of
          DRepAlwaysAbstain -> updatedDistr
          DRepAlwaysNoConfidence -> updatedDistr
          DRepCredential cred
            | Map.member cred regDReps -> updatedDistr
            | otherwise -> distr
  ```
- **Consequence if wrong**: wrong DRep numerator/denominator → wrong ratification outcome.
- **Test vector**: credential C with 0 UTxO, 1 000 000 reward balance, delegated to DRep `d`, plus
  a 1000 proposal deposit paid from C. Expected `reDRepDistr ! DRepCredential d == 1_001_000`.
- **Existing golden data**: `.../Imp/RatifySpec.hs:764-947` "Active voting stake / DRep"
  ("UTxOs contribute", "Rewards contribute", "Proposal deposits contribute … Directly / After
  switching delegations") (`:815` "Rewards contribute to active voting stake even in the absence of
  StakeDistr" is `disableInConformanceIt` against formal-ledger-specifications#926, declared at
  `:813` — the Haskell behaviour is authoritative)

---

### GOV-46: SPO voting stake comes from the **mark** snapshot, not the leader-schedule snapshot
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — adds the Dijkstra `EPOCH` SNAP reorder
- **Deviation**: MUST-INHERIT — which snapshot supplies the SPO voting stake decides the SPO ratio
- **Applies to**: Conway, Dijkstra; the *point* in `EPOCH` at which the mark is taken differs — see
  the Dijkstra divergence below and GOV-59
- **Behaviour**: `EPOCH` passes `ssStakeMarkPoolDistr snapshots1` — the distribution *just
  computed* by `SNAP` at this boundary — into the new pulser. Leader election uses the older
  `set`/`go` snapshots: `nesPd = ssStakeMarkPoolDistr (esSnapshots es)` is read from the
  **pre-`EPOCH`** state, i.e. the *previous* boundary's mark
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/NewEpoch.hs:169-181`). So SPO voting weight
  tracks stake with roughly a one-epoch lag, while block production lags two.

  **Dijkstra divergence**: Dijkstra's `EPOCH` takes the mark snapshot *after* `POOLREAP`,
  enactment, deposit refunds, treasury withdrawals and `HARDFORK`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs:166-241`), whereas Conway runs
  `SNAP` first (`Conway/Rules/Epoch.hs:289-297`). Consequences: (i) refunded proposal deposits,
  refunded pool deposits and enacted withdrawals are in the SPO voting stake one epoch earlier than
  in Conway; (ii) a pool reaped at this boundary is absent from this boundary's mark, where Conway
  keeps it one more epoch. Full detail in GOV-59.
- **Naive-implementation trap**: reusing the leader-schedule pool distribution for governance; or
  porting Conway's `EPOCH` ordering to Dijkstra unchanged.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:297` and `:376`
  ```haskell
      stakePoolDistr = ssStakeMarkPoolDistr snapshots1
  ...
    liftSTS $ setFreshDRepPulsingState eNo stakePoolDistr epochState2
  ```
- **Consequence if wrong**: wrong SPO numerator/denominator.
- **Test vector**: pool P has 100 ada delegated at the end of epoch `e−1`; a further 1 000 000 ada
  is delegated to P during epoch `e`. Expected: `getSpoVotingStake P` during `e+1` = 1 000 100 ada;
  `getLeaderElectionStake P` during `e+1` = 100 ada, and during `e+2` = 1 000 100 ada.
- **Existing golden data**: Conway `.../Imp/SnapSpec.hs:187-234` ("Reproduces #5014: SPO voting
  stake lags DRep voting stake by …", "A reaped pool remains in the leader-election distribution
  for an extra epoch"); Dijkstra
  `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SnapSpec.hs:31-84` (the same
  scenarios with "no longer lags" / "one epoch earlier"). Helpers `getSpoVotingStake`,
  `getLeaderElectionStake`, `isPoolInLeaderDistr`, `isPoolInRewardSnapshot` per
  `eras/conway/impl/CHANGELOG.md` 1.24.0.0 "Add reusable `SNAP` voting-stake test helpers".

---

### GOV-47: enacted PParams reach the ledger via `FuturePParams`, and only when a `ParameterChange` or `HardForkInitiation` was enacted
- **Severity**: INTEROP (ledger-state conformance)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `cgsFuturePParams` is part of the serialised governance state and is what the HFC reads to forecast the protocol version
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `ENACT` mutates `ensCurPParams` inside the pulser's `EnactState`, but the `EPOCH`
  rule sets `cgsCurPParams` from `nextEpochPParams govState0`, i.e. from the `FuturePParams` thunk
  that `predictFuturePParams` installed at the *previous* boundary. That thunk is `Just newPParams`
  only when `any hasChangesToPParams (rsEnacted ratifyState)` with `hasChangesToPParams` matching
  exactly `ParameterChange` and `HardForkInitiation`. `cgsCommittee` and `cgsConstitution`, by
  contrast, are taken directly from the ratify result.
- **Naive-implementation trap**: assigning `ensCurPParams` straight into the gov state — normally
  equivalent, but it bypasses the `FuturePParams` machinery that the consensus layer (HFC) reads
  two stability windows before the boundary, and it changes what `solidifyNextEpochPParams`
  publishes.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:322-329`
  ```haskell
      govState1 =
        govState0
          & cgsProposalsL .~ newProposals
          & cgsCommitteeL .~ ensCommittee
          & cgsConstitutionL .~ ensConstitution
          & cgsCurPParamsL .~ nextEpochPParams govState0
          & cgsPrevPParamsL .~ curPParams
          & cgsFuturePParamsL .~ PotentialPParamsUpdate Nothing
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Governance.hs:315-323`
  ```haskell
      newFuturePParams = do
        guard (any hasChangesToPParams (rsEnacted ratifyState))
        pure (ensCurPParams (rsEnactState ratifyState))
      ...
      hasChangesToPParams gas =
        case pProcGovAction (gasProposalProcedure gas) of
          ParameterChange {} -> True
          HardForkInitiation {} -> True
          _ -> False
  ```
- **Consequence if wrong**: PParams (including protocol version) adopted at the wrong boundary →
  hard-fork divergence.
- **Test vector**: enact only a `NewConstitution`. Expected: `cgsFuturePParams` forces to
  `PotentialPParamsUpdate Nothing`, and to `NoPParamsUpdate` once `solidifyNextEpochPParams` has
  run; `nextEpochPParams == curPParams`. Then enact a `ParameterChange` → the new PParams are
  visible via `nextEpochUpdatedPParams` before the boundary.
  Note the resulting `cgsCurPParams` is the same either way: `nextEpochPParams govState0` equals
  `ensCurPParams` whenever a `ParameterChange`/`HardForkInitiation` was enacted and `curPParams`
  otherwise (`Governance.hs:315-323`, `Epoch.hs:327`). What the `FuturePParams` thunk buys is HFC
  forecasting, not a different ledger state — hence INTEROP rather than a tally-rule severity.
- **Existing golden data**: `.../Imp/EnactSpec.hs:274` "futurePParams"

---

### GOV-48: `HardForkInitiation` — `pvCanFollow` and the "too high major" special case
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — a proposed major above `succ current` is rejected however it is chained
- **Deviation**: MUST-INHERIT — `pvCanFollow` and the "major too high" override decide whether a hard-fork proposal is accepted, and which expected version the failure reports
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `pvCanFollow prev new` accepts exactly `new == (succ (pvMajor prev), 0)` or
  `new == (pvMajor prev, pvMinor prev + 1)`. `preceedingHardFork` chooses `prev` as follows:
  * if the proposal's parent is the current hard-fork root **or** the proposed major exceeds
    `succ (pvMajor current)`, compare against the **current** protocol version. The second clause
    means a chain can never reach `current+2` while `current` is in force, whatever its parent
    says;
  * otherwise, look up the parent `HardForkInitiation` proposal in the in-flight proposal set and
    compare against **its** proposed version, so chains of hard forks can be pre-proposed — but a
    chain may raise the major **at most once** above the current PV; only minor bumps can be
    stacked;
  * anything else (parent absent, or a non-`HardForkInitiation` parent) yields `Nothing` here and
    is caught by `InvalidPrevGovActionId` instead.
- **Naive-implementation trap**: always comparing against the current protocol version, which
  rejects legitimate chained hard-fork proposals; or never applying the "major too high" override,
  which lets a proposal chain skip a version. Note the override also decides the *reported*
  `mismatchExpected`: it is the **current** PV, not the parent's proposed version.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:680-694`
  ```haskell
  preceedingHardFork pp pgaids ps = \case
    HardForkInitiation mPrev newProtVer
      | mPrev == pgaids ^. grHardForkL
          || Just (pvMajor newProtVer) > succVersion (pvMajor (pp ^. ppProtocolVersionL)) ->
          Just (mPrev, newProtVer, pp ^. ppProtocolVersionL)
      | otherwise -> do
          SJust (GovPurposeId prevGovActionId) <- Just mPrev
          HardForkInitiation _ prevProtVer <- gasAction <$> proposalsLookupId prevGovActionId ps
          Just (mPrev, newProtVer, prevProtVer)
    _ -> Nothing
  ```
  and `eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:307-309`.
- **Consequence if wrong**: block validity divergence around hard forks.
- **Test vector**: current PV `(10,0)`. HFI₁ → `(10,1)`, parent `SNothing` → accepted.
  HFI₂ → `(11,0)`, parent HFI₁ → accepted (compares against HFI₁'s `(10,1)`).
  HFI₃ → `(12,0)`, parent HFI₂ → `ProposalCantFollow (SJust HFI₂) (Mismatch (12,0) (10,0))` —
  compared against the **current** PV, because `12 > succ 10`.
  Also HFI₄ → `(11,0)`, parent `SNothing` → accepted; HFI₅ → `(12,0)`, parent HFI₄ → rejected the
  same way. A `(11,0) → (12,0)` chain is therefore **not** proposable while `(10,0)` is in force.
- **Existing golden data**: `.../Imp/GovSpec.hs:164-173` "HardFork" — `secondHardForkFollows
  majorFollow` (`:1178-1183`) chains `cur → minorFollow cur → majorFollow (minorFollow cur)`, i.e.
  `(10,0)→(10,1)→(11,0)`; `secondHardForkCantFollowMajor` (`:1225-1243`) asserts
  `ProposalCantFollow (SJust gaid1) (Mismatch tooHigh curProtVer)`; also `firstHardForkFollows`,
  `firstHardForkCantFollow`, `secondHardForkCantFollow`

---

### GOV-49: guardrails-script hash must match the constitution's, exactly, for `TreasuryWithdrawals` and `ParameterChange` only
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the two-directional equality decides whether a proposal is accepted
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `checkGuardrailsScriptHash expected actual` requires `actual == expected` where
  `expected` is `constitution ^. constitutionGuardrailsScriptHashL` (a `StrictMaybe ScriptHash`)
  and `actual` is the policy field of the action. This is an equality on `StrictMaybe`, so
  `SNothing` vs `SJust h` fails in **both** directions: if the constitution has a guardrails
  script, a proposal omitting the policy is rejected; if it has none, a proposal supplying one is
  rejected. No other action type carries a policy field.
- **Naive-implementation trap**: treating the policy field as optional, or checking it for
  `UpdateCommittee`/`NewConstitution`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:424-426`
  ```haskell
  checkGuardrailsScriptHash expectedHash actualHash =
    failureUnless (actualHash == expectedHash) $
      InvalidGuardrailsScriptHash actualHash expectedHash
  ```
  call sites `:547` (withdrawals) and `:558` (parameter change).
- **Consequence if wrong**: block validity divergence.
- **Test vector**: constitution with guardrails hash `h`. `ParameterChange … SNothing` →
  `InvalidGuardrailsScriptHash SNothing (SJust h)`. `ParameterChange … (SJust h)` → accepted.
- **Existing golden data**: `.../Imp/GovSpec.hs:983` "policy is respected by proposals"

---

### GOV-50: `ppuWellFormed` — the "no zero" list, and its two protocol-version-gated clauses
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — adds the Dijkstra `ppuWellFormed` divergence
- **Deviation**: MUST-INHERIT — decides whether a `ParameterChange` transaction is valid, per protocol version and per era
- **Applies to**: Conway (PV-gated clauses at PV9 and PV11); Dijkstra applies all clauses
  unconditionally and additionally rejects `eMax ↦ EpochInterval 0`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:895-912` — the instance ignores the
  PV argument `_pv`, so both the `coinsPerUTxOByte` and `nOpt` clauses always apply)
- **Behaviour**: a `ParameterChange` is malformed (`MalformedProposal`) unless **all** of:
  none of `maxBBSize`, `maxTxSize`, `maxBHSize`, `maxValSize`, `collateralPercentage` is set to 0;
  neither `committeeMaxTermLength` nor `govActionLifetime` is set to `EpochInterval 0`;
  none of `poolDeposit`, `govActionDeposit`, `drepDeposit` is set to `CompactCoin 0`;
  `coinsPerUTxOByte` is not 0 **unless** bootstrap (PV9 exempts this one);
  the update is not empty; and, from **PV11**, `nOpt` is not 0.
- **Naive-implementation trap**: applying the `coinsPerUTxOByte` or `nOpt` clause at the wrong PV,
  or forgetting that "empty update" is itself malformed (which also protects GOV-15's `minBound`
  fallback).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:938-955`
  ```haskell
      , isValid (/= EpochInterval 0) ppuCommitteeMaxTermLengthL
      , isValid (/= EpochInterval 0) ppuGovActionLifetimeL
      , isValid (/= CompactCoin 0) ppuPoolDepositCompactL
      , isValid (/= CompactCoin 0) ppuGovActionDepositCompactL
      , isValid (/= CompactCoin 0) ppuDRepDepositCompactL
      , hardforkConwayBootstrapPhase pv
          || isValid ((/= CompactCoin 0) . unCoinPerByte) ppuCoinsPerUTxOByteL
      , ppu /= emptyPParamsUpdate
      , pvMajor pv < natVersion @11
          || isValid (/= 0) ppuNOptL
  ```
- **Consequence if wrong**: block validity divergence.
- **Test vector**: `ppu = {nOpt ↦ 0}` — accepted at PV10, `MalformedProposal` at PV11.
  `ppu = {coinsPerUTxOByte ↦ 0}` — accepted at PV9, `MalformedProposal` at PV10.
- **Existing golden data**: `.../Imp/GovSpec.hs:180-242` "PParamUpdate / PPU needs to be
  wellformed", "PPU cannot be empty"

---

### GOV-51: Conway certificate set — Genesis-delegation and MIR certificates are hard decode failures
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the tag choice is inside the transaction-body preimage, so a wrong tag changes the transaction id
- **Applies to**: Conway, Dijkstra
- **Behaviour**: the `ConwayTxCert` decoder accepts tags `0..2` (Shelley reg/unreg/deleg),
  `3..4` (pool reg/retire) and `7..18` (Conway certs). Tag `5` fails with "Genesis delegation
  certificates are no longer supported" and tag `6` with "MIR certificates are no longer
  supported" — decode errors, not predicate failures. The Conway tags are:
  `7 RegDeposit`, `8 UnRegDeposit`, `9 DelegVote`, `10 DelegStakeVote`, `11 RegDelegStake`,
  `12 RegDelegVote`, `13 RegDelegStakeVote`, `14 AuthCommitteeHotKey`, `15 ResignCommitteeColdKey`,
  `16 RegDRep`, `17 UnRegDRep`, `18 UpdateDRep`.
  `ConwayRegCert cred SNothing` re-encodes as the **Shelley** tag `0` (and likewise `ConwayUnRegCert
  cred SNothing` as tag `1`, `ConwayDelegCert cred (DelegStake p)` as tag `2`), so round-tripping
  must preserve the `StrictMaybe`.
- **Naive-implementation trap**: emitting tag 7 for a deposit-less registration (breaks tx hashes),
  or accepting tags 5/6 as no-ops.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:721-725`
  ```haskell
        | 3 <= t && t < 5 -> poolTxCertDecoder t
        | t == 5 -> fail "Genesis delegation certificates are no longer supported"
        | t == 6 -> fail "MIR certificates are no longer supported"
        | 7 <= t -> conwayTxCertDelegDecoder t
  ```
  and `:492-497` for the Shelley-compatible re-encoding.
- **Consequence if wrong**: transaction-id mismatch → chain divergence.
- **Test vector**: `ConwayRegCert c SNothing` must serialise to `[0, c]`, not `[7, c, deposit]`.
  A certificate with tag 6 must make the whole transaction undecodable.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/BinarySpec.hs`,
  the CDDL suite

---

### GOV-52: the deposit field on reg/unreg stake certs is optional; the *unregistration* refund must match the recorded deposit, not the parameter
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides transaction validity and the deposits pot, and the PV11 failure split reaches clients
- **Applies to**: Conway, Dijkstra; the failure *shape* changes at PV11
- **Behaviour**: `ConwayRegCert cred (SJust d)` requires `d == ppKeyDeposit`; with `SNothing` there
  is **no** check — but the account is still registered with `ppKeyDepositCompact` as its recorded
  deposit, so the tx still pays it. `ConwayUnRegCert cred (SJust r)` requires
  `r == accountState ^. depositAccountStateL` (the amount actually recorded), and the account's
  balance must be zero. `ConwayRegDelegCert` requires the deposit unconditionally.
  At PV≤10 both mismatches are reported as `IncorrectDepositDELEG`; from PV11 they become the
  distinct `DepositIncorrectDELEG` / `RefundIncorrectDELEG` with a `Mismatch`.
- **Naive-implementation trap**: validating the unregistration refund against the current
  `ppKeyDeposit` (wrong after a `ParameterChange`), or skipping the deposit charge for the
  Shelley-shaped registration.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:236-262`
  ```haskell
      ConwayRegCert stakeCred sMayDeposit -> do
        forM_ sMayDeposit checkDepositAgainstPParams
        Shelley.checkAccountAlreadyRegistered accounts stakeCred
        pure $ certState & certDStateL . accountsL
              %~ registerConwayAccount stakeCred ppKeyDepositCompact Nothing
      ConwayUnRegCert stakeCred sMayRefund -> do
        ... let expectedRefund = fromCompact $ accountState ^. depositAccountStateL
            guard (suppliedRefund /= expectedRefund)
  ```
- **Consequence if wrong**: block validity divergence and a broken deposits pot.
- **Test vector**: `ppKeyDeposit = 2` at registration; raise it to `4`; unregister with `refund = 4`
  → failure; with `refund = 2` → success. Register with tag 0 (`SNothing`) while `ppKeyDeposit = 4`
  → the account records a deposit of `4`.
- **Existing golden data**: `.../Imp/DelegSpec.hs` (PV-gated deposit/refund failure cases)

---

### GOV-53: Dijkstra reuses Conway `RATIFY`/`ENACT` verbatim, but sub-transactions get their own `GovActionId` namespace
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — `EPOCH` is Dijkstra's own rule, not reused verbatim; golden data is NONE
- **Deviation**: MUST-INHERIT — the sub-transaction id *is* the proposal's identity, which every later reference resolves against
- **Applies to**: Dijkstra
- **Behaviour**: `RATIFY`, `ENACT`, `HARDFORK`, `CERTS` and `DELEG` are the Conway rules verbatim
  (`Dijkstra/Era.hs:234,216,288,236,246`); `GOV`, `SUBGOV` and `GOVCERT` are Dijkstra wrappers that
  run the Conway transitions (`Conway.conwayGovTransition` at `Dijkstra/Rules/Gov.hs:220` and
  `SubGov.hs:86`, `Conway.conwayGovCertTransition` at `GovCert.hs:116`), only re-wrapping the
  predicate-failure type; and `GovState DijkstraEra = ConwayGovState DijkstraEra`
  (`Dijkstra/Governance.hs:28-29`). **`EPOCH` is Dijkstra's own** rule
  (`Dijkstra/Era.hs:214`) and differs in ordering — see GOV-46 and GOV-59.
  In `SUBLEDGER`, the `GovEnv`'s `TxId` is
  `txIdTxBody txBody` of the **sub-transaction's own** body, so proposals inside a nested
  transaction get `GovActionId (subTxId, ix)`, not the top-level transaction's id. Both `GOV` and
  `SUBGOV` thread the same `Proposals` state.
- **Naive-implementation trap**: deriving `GovActionId` from the enclosing (top-level) transaction
  id for nested proposals.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubLedger.hs:277-297`
  ```haskell
          let govEnv =
                Conway.GovEnv
                  (txIdTxBody txBody)
                  curEpochNo
                  pp
                  (govState ^. constitutionGovStateL . constitutionGuardrailsScriptHashL)
                  certStateAfterSubEntities
                  committee
  ```
  and `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Era.hs:216,234`.
- **Consequence if wrong**: proposal identity mismatch → chain divergence.
- **Test vector**: a top-level tx `T` containing sub-transaction `S` whose body carries one
  proposal. Expected id `GovActionId (txIdTxBody S) 0`.
- **Existing golden data**: NONE — the Dijkstra testlib has no Gov/SubGov ImpSpec
  (`eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/` holds only CertSpec, EntitiesSpec,
  LedgerSpec, PoolSpec, SnapSpec, UtxoSpec, UtxowSpec), and there is no nested-proposal test
  anywhere.

---

### GOV-54: Dijkstra promotes the ref-script parameters and adds Leios parameters — all `NetworkGroup` + `SecurityGroup`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the Dijkstra group tags decide whether an SPO vote gates a parameter change
- **Applies to**: Dijkstra
- **Behaviour**: what were fixed getters in Conway (`ppMaxRefScriptSizePerTxG`,
  `ppMaxRefScriptSizePerBlockG`, `ppRefScriptCostMultiplierG`, `ppRefScriptCostStrideG`) become
  real, updatable protocol parameters in Dijkstra, tagged
  `PPGroups NetworkGroup SecurityGroup`. Several new Leios parameters carry the same tags, and
  `maxPledgeLeverage` is `TechnicalGroup`, `minPoolMargin` is `EconomicGroup`. Consequence: a
  `ParameterChange` touching **any** of these needs an SPO vote at `pvtPPSecurityGroup` and uses
  `dvtPPNetworkGroup` (or the max including it) for DReps.
- **Naive-implementation trap**: porting Conway's SecurityGroup membership table to Dijkstra
  unchanged, so SPO gating silently disappears for the new parameters.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:192-232`
  ```haskell
    , dppMaxRefScriptSizePerTx :: !(THKD ('PPGroups 'NetworkGroup 'SecurityGroup) f Word32)
    , dppRefScriptCostStride :: !(THKD ('PPGroups 'NetworkGroup 'SecurityGroup) f (NonZero Word32))
    , dppRefScriptCostMultiplier :: !(THKD ('PPGroups 'NetworkGroup 'SecurityGroup) f PositiveInterval)
    , dppMaxPledgeLeverage :: !(THKD ('PPGroups 'TechnicalGroup 'NoStakePoolGroup) f MaxPledgeLeverage)
    , dppMinPoolMargin :: !(THKD ('PPGroups 'EconomicGroup 'NoStakePoolGroup) f UnitInterval)
  ```
- **Consequence if wrong**: wrong ratification outcome for Dijkstra parameter changes.
- **Test vector**: a Dijkstra `ParameterChange` setting only `maxRefScriptSizePerTx`. Expected:
  SPO threshold `pvtPPSecurityGroup` applies (an SPO majority is required); DRep threshold is
  `dvtPPNetworkGroup`.
- **Existing golden data**: NONE located; the Conway analogue is `.../Imp/RatifySpec.hs:708`.

---

### GOV-55: Dijkstra re-encodes `GOVCERT` deposit/refund mismatches with a different CBOR shape
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — the tag numbers 0–5 and the predicates behind them are identical in both eras, so the same certificate is rejected either way and no block byte changes; only whether the `Mismatch` is spliced as a group (`ToGroup mm`) or nested as a record (`To mm`) differs, and that shape is read solely out of `ApplyTxError` over node-to-client.
- **Applies to**: Dijkstra
- **Behaviour**: `ConwayGovCertPredFailure` encodes the `Mismatch` fields with `ToGroup`/`FromGroup`
  (flattened into the sum), while `DijkstraGovCertPredFailure` uses `To`/`From` (a nested record).
  The tag numbers 0–5 are otherwise identical.
- **Naive-implementation trap**: sharing one encoder across eras. This only affects predicate
  failure serialisation (node-to-client / logs), not block validity — but conformance test
  harnesses compare these bytes.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:133` (`ToGroup mm`)
  vs `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/GovCert.hs:81`
  ```haskell
        DijkstraDRepIncorrectDeposit mm -> Sum DijkstraDRepIncorrectDeposit 2 !> To mm
  ```
- **Consequence if wrong**: interop mismatch with node-to-client consumers and with conformance
  vectors.
- **Test vector**: encode `ConwayDRepIncorrectDeposit (Mismatch 1 2)` in Conway and its Dijkstra
  counterpart and diff the CBOR.
- **Existing golden data**: `eras/dijkstra/impl/testlib/.../BinarySpec` (era CBOR round-trips)

---

### GOV-56: `%?` returns 0 on a zero denominator — "nobody can vote" is a rejection, not an acceptance
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `0 %? 0 = 0` makes a fully abstaining electorate a rejection rather than an acceptance
- **Applies to**: Conway, Dijkstra
- **Behaviour**: all three accepted-ratio functions use `x %? y`, defined as `0` when `y == 0`.
  So an electorate that is entirely abstaining (or empty) yields ratio 0, which fails any
  threshold above 0 but passes a threshold of exactly 0 (which is anyway short-circuited).
- **Naive-implementation trap**: raising a division error, or defining `0/0 = 1` ("everyone who
  could vote, voted yes").
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes/NonZero.hs:150-153`
  ```haskell
  (%?) :: Integral a => a -> a -> Ratio a
  x %? y
    | y == 0 = 0
    | otherwise = x % y
  ```
  used at `Rules/Ratify.hs:144`, `:208`, `:259`.
- **Consequence if wrong**: wrong ratification outcome when everyone abstains.
- **Test vector**: every DRep delegates to `DRepAlwaysAbstain`; `dvtTreasuryWithdrawal = 1/2`.
  Expected: ratio 0 → rejected.
- **Existing golden data**: `.../DRepRatifySpec.hs:159-167` "If all votes are abstain, accepted
  ratio is zero"; `.../SPORatifySpec.hs:107-125`; `.../CommitteeRatifySpec.hs:113`

---

### GOV-57: `ensPrevGovActionIds` is derived from the proposal-forest roots, not stored independently
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — the prev-ids must equal the forest roots and the `EnactState` copy must not persist, but whether Bean derives them or caches them is its own choice as long as the two cannot drift
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `govStatePrevGovActionIds = proposalsGovStateL . pRootsL . to toPrevGovActionIds`,
  and `mkEnactState` seeds `ensPrevGovActionIds` from it at every pulser start. The `EnactState`
  copy is mutated during a RATIFY pass (`ensPrevPParamUpdateL .~ SJust …` etc.) but is *discarded*;
  the durable state is the forest roots updated by `proposalsApplyEnactment`. The two are asserted
  to agree (`assert (ps ^. pRootsL . govRelationL . prRootL == parent)`).
- **Naive-implementation trap**: keeping two independent copies (a `PrevGovActionIds` record and a
  proposal forest) and updating them in different places — they will drift, and `prevActionAsExpected`
  will then accept or reject the wrong proposals.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance.hs:285-286`
  ```haskell
  govStatePrevGovActionIds :: ConwayEraGov era => GovState era -> GovRelation StrictMaybe
  govStatePrevGovActionIds = view $ proposalsGovStateL . pRootsL . to toPrevGovActionIds
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Proposals.hs:545-552`.
- **Consequence if wrong**: proposals become spuriously ratifiable/unratifiable → divergence.
- **Test vector**: after enacting `NewConstitution` C, assert
  `pRoots ^. grConstitutionL . prRootL == SJust (GovPurposeId C)` **and**
  `getLastEnactedConstitution == SJust (GovPurposeId C)`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Proposals.hs`
  (forest property tests), `.../Imp/GovSpec.hs:243-746` "Proposals / Consistency"

---

### GOV-58: all epoch arithmetic is unchecked `Word64` — `addEpochInterval` overflows and `binOpEpochNo (-)` underflows by wrapping
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — wrapping `Word64` deadlines decide whether a proposal or DRep counts as expired; clamping or throwing changes the denominators
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `EpochNo` wraps a `Word64` and both helpers are plain, unchecked arithmetic:
  `addEpochInterval (EpochNo n) (EpochInterval m) = EpochNo (n + fromIntegral m)` (no saturation,
  no overflow check) and `binOpEpochNo op en1 en2 = EpochNo (op (unEpochNo en1) (unEpochNo en2))`.
  Every governance deadline goes through them:
  `gasExpiresAfter = addEpochInterval curEpoch govActionLifetime` (GOV-21),
  `validCommitteeTerm`'s `addEpochInterval currentEpoch committeeMaxTermLength` (GOV-35),
  `computeDRepExpiry = binOpEpochNo (-) (addEpochInterval currentEpoch drepActivity) numDormantEpochs`
  (GOV-40), and `vsActualDRepExpiry`'s `binOpEpochNo (+)`.
  So a `govActionLifetime` or `committeeMaxTermLength` near `2^32` wraps the resulting `EpochNo`
  around, and `computeDRepExpiry` wraps to ~`2^64` when `numDormantEpochs > currentEpoch + drepActivity`.
- **Naive-implementation trap**: using signed 64-bit or `BigInteger` epoch arithmetic and clamping
  at 0 / `Long.MAX_VALUE`, or throwing on overflow. Java's `long` addition wraps identically only
  if the value is treated as **unsigned** for all comparisons (`Long.compareUnsigned`) — a signed
  comparison of a wrapped epoch flips every `<=` in GOV-05/07/09/21/22/35/36.
- **Evidence**: `/nix/store/yzqj6sgyalax2cph19cz05nzmw5jv7s1-source-repository-package/cardano-slotting/src/Cardano/Slotting/Slot.hs:136-141`
  ```haskell
  binOpEpochNo :: (Word64 -> Word64 -> Word64) -> EpochNo -> EpochNo -> EpochNo
  binOpEpochNo op en1 en2 = EpochNo $ op (unEpochNo en1) (unEpochNo en2)

  -- | Add a EpochInterval (a positive change) to an EpochNo to get a new EpochNo
  addEpochInterval :: EpochNo -> EpochInterval -> EpochNo
  addEpochInterval (EpochNo n) (EpochInterval m) = EpochNo (n + fromIntegral @Word32 @Word64 m)
  ```
  call sites: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:303-306`,
  `.../Rules/Gov.hs:417`, `.../Rules/Ratify.hs:381`,
  `eras/conway/impl/src/Cardano/Ledger/Conway/State/VState.hs:154-156`.
- **Consequence if wrong**: a proposal or DRep with an absurd deadline is treated as expired /
  never-expiring → wrong denominators and a divergent proposal set.
- **Test vector**: `computeDRepExpiry (EpochInterval 1) (EpochNo 0) (EpochNo 5)` must give
  `EpochNo 18446744073709551612` (i.e. `0 + 1 - 5` mod 2^64), **not** `EpochNo 0`.
  Boundary: `addEpochInterval (EpochNo (2^64 - 1)) (EpochInterval 1) == EpochNo 0`.
  Ground truth: evaluate the two expressions against the ledger library in GHCi.
- **Existing golden data**: NONE

---

### GOV-59: Dijkstra's `EPOCH` takes the mark snapshot **last** — after POOLREAP, enactment, refunds and HARDFORK
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the Dijkstra ordering sets the SPO voting stake for every ratification pass
- **Applies to**: Dijkstra (Conway orders the same steps differently — see GOV-46)
- **Behaviour**: Conway's `EPOCH` runs `SNAP` **first**
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:290`), then `POOLREAP` (`:293`), and
  binds `stakePoolDistr = ssStakeMarkPoolDistr snapshots1` (`:297`) *before* completing the pulser,
  applying enactment, returning proposal deposits, paying treasury withdrawals and running
  `HARDFORK` (`:371-375`); that pre-computed mark is what seeds the new pulser (`:376`).

  Dijkstra's `EPOCH` is its own rule (`Dijkstra/Era.hs:214`) and reverses the order
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs:166-241`):
  `POOLREAP` (`:166-168`) → pulser completion and `applyEnactedWithdrawals` (`:177`) →
  `proposalsApplyEnactment` (`:179-180`) → `returnProposalDeposits` (`:193`) →
  `updateNumDormantEpochs` / `updateCommitteeState` (`:203-208`) → `HARDFORK` when the protocol
  version changed (`:226-230`) → **`SNAP` over the fully updated `epochState2`** (`:231-237`) →
  `stakePoolDistr = ssStakeMarkPoolDistr snapshots1` into the new pulser (`:239-241`).

  Consequences: (i) refunded proposal deposits, refunded pool deposits and enacted treasury
  withdrawals land in the SPO voting stake one epoch earlier than in Conway, so SPO and DRep voting
  stake agree at the boundary instead of differing by exactly those amounts; (ii) a pool reaped at
  this boundary is **absent** from this boundary's mark, where Conway keeps it for one more epoch;
  (iii) the `HARDFORK` state fix-ups (GOV-60) are visible to this boundary's snapshot in Dijkstra
  but not in Conway.
- **Naive-implementation trap**: sharing one `EPOCH` implementation across the two eras, or porting
  Conway's ordering to Dijkstra. Note `GOV`/`RATIFY`/`ENACT`/`HARDFORK` **are** shared (GOV-53) —
  only the epoch-boundary ordering differs, which makes this easy to miss.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs:226-241`
  ```haskell
    epochState2 <- do
      let curPv = epochState1 ^. curPParamsEpochStateL . ppProtocolVersionL
      if curPv /= epochState1 ^. prevPParamsEpochStateL . ppProtocolVersionL
        then trans @(EraRule "HARDFORK" era) $ TRC ((), epochState1, curPv)
        else pure epochState1
    snapshots1 <-
      trans @(EraRule "SNAP" era) $
        TRC (Shelley.SnapEnv (epochState2 ^. esLStateL) (...), snapshots0, ())
    let stakePoolDistr = ssStakeMarkPoolDistr snapshots1
        epochState3 = epochState2 & esSnapshotsL .~ snapshots1
    liftSTS $ setFreshDRepPulsingState eNo stakePoolDistr epochState3
  ```
  and `eras/dijkstra/impl/CHANGELOG.md:22-23`: "Add a Dijkstra `EPOCH` rule — Take the stake
  snapshot at the end of the transition after stake pool and governance-action refunds and treasury
  withdrawals are applied, so that stake pool voting stake is consistent with DRep voting stake
  (#5014)".
- **Consequence if wrong**: wrong SPO numerator and denominator for every Dijkstra ratification
  pass → chain divergence.
- **Test vector**: one stake credential delegated to both pool P and DRep D; a proposal whose
  deposit was paid from that credential expires at this boundary. Expected in Dijkstra:
  `getDRepVotingStake D <-> getSpoVotingStake P == mempty`; in Conway the difference is exactly the
  refunded deposit. Second vector: retire a pool so that it is reaped at this boundary. Expected in
  Dijkstra: `isPoolInLeaderDistr` is `False` after one `passEpoch`; in Conway it is still `True`
  after one and only `False` after two.
- **Existing golden data**: Dijkstra
  `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SnapSpec.hs:31-84` ("SPO voting
  stake no longer lags …" ×4, "A reaped pool leaves the leader-election distribution one epoch
  earlier", "… the reward stake snapshot one epoch earlier"); Conway
  `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/SnapSpec.hs:187-234` (the same six
  scenarios with the Conway expectations)

---

### GOV-60: `HARDFORK` runs only when the protocol version changes, and rebuilds every DRep delegation at major 10
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the 9-to-10 delegation rebuild sets the DRep distribution from that boundary onward
- **Applies to**: Conway, Dijkstra (`EraRule "HARDFORK" DijkstraEra = Conway.HARDFORK DijkstraEra`,
  `Dijkstra/Era.hs:288`)
- **Behaviour**: `EPOCH` invokes `HARDFORK` **only** when the current `PParams` protocol version
  differs from the previous one at that boundary (`Conway/Rules/Epoch.hs:371-375`, Dijkstra
  `:226-230`), passing the new `ProtVer` as the signal. `hardforkTransition`
  (`Rules/HardFork.hs:70-80`) dispatches on the **new major**:
  * `== 10` → `updateDRepDelegations` (`:82-105`). Every registered DRep's `drepDelegs` is first
    reset to `Set.empty`, then rebuilt by folding over the accounts map: an account whose
    `dRepDelegationAccountStateL` is `Just (DRepCredential dRep)` is re-inserted into that DRep's
    `drepDelegs` if the DRep exists, and otherwise has the field **cleared to `Nothing`** — the
    dangling delegation is deleted from both sides. Accounts delegated to `DRepAlwaysAbstain` /
    `DRepAlwaysNoConfidence` are untouched and never appear in any `drepDelegs`.
  * `== 11` → `populateVRFKeyHashes` (`:107-125`): accumulates VRF-key-hash occurrence counts over
    `psStakePools` and `psFutureStakePoolParams`, saturating at `maxBound` rather than wrapping.
  * anything else → identity.
- **Naive-implementation trap**: (a) running the clean-up at every epoch boundary instead of only
  at a protocol-version change; (b) *adding to* the existing `drepDelegs` sets rather than
  resetting them first — the reset is precisely what discards the PV9 leftovers of GOV-61;
  (c) removing the dangling entry from `drepDelegs` but leaving the stale `DRepCredential` on the
  account.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/HardFork.hs:74-79` and `:83-105`
  ```haskell
    let update
          | pvMajor newPv == natVersion @10 =
              esLStateL . lsCertStateL %~ updateDRepDelegations
          | pvMajor newPv == natVersion @11 =
              esLStateL . lsCertStateL . certPStateL %~ populateVRFKeyHashes
          | otherwise = id
  ...
        dReps =
          -- Reset all delegations in order to remove any inconsistencies
          Map.map (\dRepState -> dRepState {drepDelegs = Set.empty}) $
            certState ^. certVStateL . vsDRepsL
  ...
            case Map.updateLookupWithKey addDelegation dRep ds of
              (Nothing, _) -> (ds, accountState & dRepDelegationAccountStateL .~ Nothing)
              (Just _, ds') -> (ds', accountState)
  ```
- **Consequence if wrong**: the DRep distribution (GOV-45) and the set of accounts that
  `UnRegDRep` clears (GOV-39) diverge from the 9→10 boundary onward; in Dijkstra the repaired state
  is additionally visible to the very same boundary's stake snapshot (GOV-59).
- **Test vector**: at PV9, delegate account A to `DRepCredential d` and never register `d`; and
  re-delegate account B from registered DRep `d1` to registered DRep `d2` (which at PV9 leaves B in
  `drepDelegs d1` — GOV-61). Cross into PV10. Expected immediately after the boundary:
  A's `dRepDelegationAccountStateL == Nothing`; `drepDelegs d1` does not contain B;
  `drepDelegs d2 == {B}`. Boundary case: cross 10→11 instead — `drepDelegs` is untouched and only
  `psVRFKeyHashes` changes.
- **Existing golden data**: NONE for the delegation clean-up. `.../Imp/EnactSpec.hs:219-267`
  asserts only that a `ConwayHardForkEvent` is (or is not) emitted at the boundary.

---

### GOV-61: at PV9 a delegation to an unregistered DRep is legal, and re-delegation leaves the old reverse edge behind
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — decides PV9 transaction validity, and leaves the `drepDelegs` state the chain actually contains
- **Applies to**: Conway PV9 vs PV≥10; Dijkstra reuses Conway `DELEG` (`Dijkstra/Era.hs:246`)
- **Behaviour**: two independent PV gates in `DELEG`, with **different predicates**:
  * `checkStakeDelegateeRegistered` → `checkDRepRegistered` requires the target
    `DRepCredential` to be a key of `vsDReps` **only when not in the bootstrap phase**
    (`Rules/Deleg.hs:223-229`). At PV9 `DelegVote`/`DelegStakeVote` to a never-registered DRep is
    therefore accepted and recorded on the account. `DRepAlwaysAbstain` and
    `DRepAlwaysNoConfidence` are always accepted. The stake-pool half of the check
    (`DelegateeStakePoolNotRegisteredDELEG`) is **not** PV-gated.
  * `ConwayDelegCert` and `ConwayRegDelegCert` pass `preserveIncorrectDelegation =
    pvMajor pv < natVersion @10` into `processDelegationInternal` (`Rules/Deleg.hs:291`, `:301`) —
    note `<` against 10, **not** the `== 9` bootstrap predicate of GOV-16. When that flag is set
    (or the account is new), `delegVote` only *inserts* the new reverse edge into
    `drepDelegs` and never removes the previous DRep's, which is the #4772 bug
    (`Rules/Deleg.hs:350-376`). From PV10 the `otherwise` branch runs
    `unDelegReDelegDRep stakeCred accountState (Just dRep)`, which removes the old edge first.
    Re-delegation to a *predefined* DRep was handled correctly even at PV9.
- **Naive-implementation trap**: (a) enforcing DRep registration at PV9, which rejects transactions
  the chain accepted; (b) implementing the reverse-delegation clean-up uniformly, so `drepDelegs`
  is smaller than the chain's at PV9 — which changes which accounts a later `UnRegDRep` clears
  (GOV-39) and what `HARDFORK` has to repair at the 9→10 boundary (GOV-60); (c) writing this second
  gate as `== 9`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:223-229`
  ```haskell
          checkDRepRegistered = \case
            DRepAlwaysAbstain -> pure ()
            DRepAlwaysNoConfidence -> pure ()
            DRepCredential targetDRep -> do
              let dReps = certState ^. certVStateL . vsDRepsL
              unless (hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL)) $
                targetDRep `Map.member` dReps ?! injectFailure (DelegateeDRepNotRegisteredDELEG targetDRep)
  ```
  and `:366-373`
  ```haskell
                | isNothing mAccountState || preserveIncorrectDelegation ->
                    certVStateL . vsDRepsL
                      %~ Map.adjust (drepDelegsL %~ Set.insert stakeCred) dRepCred
              _ | Just accountState <- mAccountState ->
                    certVStateL %~ unDelegReDelegDRep stakeCred accountState (Just dRep)
  ```
- **Consequence if wrong**: block validity divergence at PV9, and a `drepDelegs` state that
  diverges from the chain's from PV9 onward.
- **Test vector**: `DelegVote` to a never-registered `DRepCredential d`: accepted at PV9, and
  `DelegateeDRepNotRegisteredDELEG d` at PV10+. Second vector: at PV9 delegate account B to
  registered DRep `d1`, then to registered DRep `d2`. Expected at PV9:
  `drepDelegs d1 == {B}` **and** `drepDelegs d2 == {B}`. At PV10 the same sequence gives
  `drepDelegs d1 == {}` and `drepDelegs d2 == {B}`.
- **Existing golden data**: `.../Imp/DelegSpec.hs:94-130` (PV-gated delegatee-registration cases)

---

### GOV-62: post-bootstrap, a withdrawal to a key-hash account not delegated to any DRep is rejected — and only in Conway
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — decides whether a withdrawal transaction is accepted at PV10-11
- **Applies to**: Conway PV10-11 only. It is skipped during bootstrap, and Dijkstra **removes** it
  (CIP-181): `Dijkstra/Rules/Ledger.hs:534` maps the constructor to
  `error "Impossible: WdrlNotDelegatedToDRep has been removed in Dijkstra"`, and no Dijkstra rule
  calls `validateWithdrawalsDelegated`.
- **Behaviour**: `unless (hardforkConwayBootstrapPhase pv)`, `LEDGER` runs
  `validateWithdrawalsDelegated` (`Rules/Ledger.hs:395-396`, defined at `:489-504`). For every
  withdrawal address whose account credential is a `KeyHashObj`, the account must exist **and**
  have a `dRepDelegationAccountStateL`; the offending key hashes are collected into a `NonEmpty`
  and reported as `ConwayWdrlNotDelegatedToDRep`. `ScriptHashObj` credentials are exempt — they are
  filtered out by `credKeyHash` before the check. Delegation to `DRepAlwaysAbstain` /
  `DRepAlwaysNoConfidence` satisfies it.
- **Naive-implementation trap**: (a) evaluating it against the **post-**`CERTS` `CertState` — the
  check deliberately uses `certState` *before* certificates are applied, so that a transaction may
  withdraw everything and then unregister the account in one go (the comment at
  `Rules/Ledger.hs:392-394` says exactly this); (b) applying it to script-credential withdrawals;
  (c) carrying it into Dijkstra.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:494-504`
  ```haskell
  validateWithdrawalsDelegated accounts tx =
    let wdrls = unWithdrawals $ tx ^. bodyTxL . withdrawalsTxBodyL
        wdrlsKeyHashes =
          [ kh | (ra, _) <- Map.toList wdrls, Just kh <- [credKeyHash $ ra ^. accountAddressCredentialL] ]
        isNotDRepDelegated keyHash = isNothing $ do
          accountState <- lookupAccountState (KeyHashObj keyHash) accounts
          accountState ^. dRepDelegationAccountStateL
        nonExistentDelegations = filter isNotDRepDelegated wdrlsKeyHashes
     in failureOnNonEmpty nonExistentDelegations ConwayWdrlNotDelegatedToDRep
  ```
- **Consequence if wrong**: block validity divergence from PV10.
- **Test vector**: register key-hash account A, give it a non-zero balance, and withdraw the full
  balance without ever delegating A to a DRep. Expected: accepted at PV9; at PV10-11
  `ConwayWdrlNotDelegatedToDRep [kh]`; accepted again in Dijkstra. Delegating A to
  `DRepAlwaysAbstain` first makes it succeed at every PV. Boundary case: delegate A to a
  credential DRep, then **unregister** that DRep (which clears A's delegation — GOV-39) and
  withdraw → the failure fires again.
- **Existing golden data**: `.../Imp/LedgerSpec.hs:97` and `:129` ("Withdraw from a key delegated
  to an unregistered DRep"); `.../Imp/CertsSpec.hs:62` and `:89` (as one of the
  `postBootstrapFailures` alongside the missing-withdrawal failure)

---

### GOV-63: a vote by a body that is not allowed to vote on that action is a **transaction** failure, not an ignored vote
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — a disallowed voter invalidates the whole transaction, so it is block validity, not a tally difference
- **Applies to**: Conway, Dijkstra; all protocol versions
- **Behaviour**: `checkVotersAreValid` (`Rules/Gov.hs:364-376`, run at `:608`) rejects the whole
  transaction with `DisallowedVoters [(voter, gaid)]` whenever a voter's body maps to
  `NoVotingAllowed` for that action. From `isVotingAllowed`
  (`Governance/Internal.hs:344-348`), only `NoVotingAllowed` is disallowed —
  `NoVotingThreshold` (i.e. `InfoAction`, GOV-12) is *allowed* to be voted on. Reading the table in
  GOV-12, the forbidden combinations are exactly: `CommitteeVoter` on `NoConfidence` and
  `UpdateCommittee` (`Internal.hs:453-454`); `StakePoolVoter` on `NewConstitution`,
  `TreasuryWithdrawals` and a `ParameterChange` touching no SecurityGroup field
  (`Internal.hs:405,408,410`); `DRepVoter` on nothing at all (`votingDRepThresholdInternal` never
  returns `NoVotingAllowed`, `Internal.hs:521-532`).
  `isCommitteeVotingAllowed` deliberately passes `committee = SNothing` and `def` PParams
  (`Internal.hs:414-424`), so the answer does **not** depend on committee size, membership or
  `committeeMinSize`.
- **Naive-implementation trap**: treating the GOV-12 "forbidden ⇒ auto-accept" rule as the whole
  story and silently dropping such a vote at ratification time. It never reaches ratification: the
  transaction carrying it is invalid, which is block validity, not just a tally difference.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:371-376`
  ```haskell
  checkVotersAreValid currentEpoch committeeState votes =
    checkDisallowedVotes votes DisallowedVoters $ \gas ->
      \case
        CommitteeVoter {} -> isCommitteeVotingAllowed currentEpoch committeeState (gasAction gas)
        DRepVoter {} -> isDRepVotingAllowed (gasAction gas)
        StakePoolVoter {} -> isStakePoolVotingAllowed (gasAction gas)
  ```
- **Consequence if wrong**: block validity divergence (accepting a transaction the chain rejects).
- **Test vector**: PV≥10. A committee hot credential votes on an `UpdateCommittee` proposal →
  `DisallowedVoters [(CommitteeVoter hot, gaid)]`, and likewise on `NoConfidence`. An SPO votes on
  a `TreasuryWithdrawals` → `DisallowedVoters`. Boundary: an SPO voting on a `ParameterChange` that
  touches only `drepDeposit` also fails (no SecurityGroup field ⇒ `NoVotingAllowed` — GOV-14),
  while the same vote on a `ParameterChange` touching `txFeePerByte` is accepted. A `CommitteeVoter`
  on `InfoAction` is accepted (`NoVotingThreshold`, not `NoVotingAllowed`).
- **Existing golden data**: `.../Imp/GovSpec.hs:809` "committee member can not vote on
  UpdateCommittee action"; `:823` "committee member can not vote on NoConfidence action";
  `:831` "committee member mixed with other voters can not vote on UpdateCommittee action"

---

### GOV-64: proposal return addresses and every treasury-withdrawal address must carry the ledger's network id
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — decides whether a proposal-carrying transaction is accepted
- **Applies to**: Conway, Dijkstra; all protocol versions (no bootstrap exemption)
- **Behaviour**: `GOV` reads `expectedNetworkId <- liftSTS $ asks networkId` (`Rules/Gov.hs:476`)
  and, per proposal, requires `aaNetworkId pProcReturnAddr == expectedNetworkId`, failing with
  `ProposalProcedureNetworkIdMismatch pProcReturnAddr expectedNetworkId` (`:532-535`). For a
  `TreasuryWithdrawals` action it additionally filters **all** withdrawal target addresses by
  network id and reports the whole offending set at once as
  `TreasuryWithdrawalsNetworkIdMismatch mismatched expectedNetworkId` (`:539-544`). Both checks run
  *before* the guardrails-script and zero-sum checks of the same action (GOV-33, GOV-49).
- **Naive-implementation trap**: dropping the network id when hashing or comparing account
  addresses — note the *refund* path at the epoch boundary deliberately does drop it and looks the
  account up by credential alone (GOV-29), so an implementation that normalises addresses early
  loses this check; or reporting only the first mismatched withdrawal address instead of the set.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:532-544`
  ```haskell
        -- Return address network id check
        aaNetworkId pProcReturnAddr
          == expectedNetworkId
            ?! injectFailure (ProposalProcedureNetworkIdMismatch pProcReturnAddr expectedNetworkId)
        case pProcGovAction of
          TreasuryWithdrawals wdrls proposalPolicy -> do
            let mismatchedAccounts =
                  Set.filter ((/= expectedNetworkId) . aaNetworkId) $ Map.keysSet wdrls
            failOnNonEmptySet
              mismatchedAccounts
              (\mismatched -> injectFailure (TreasuryWithdrawalsNetworkIdMismatch mismatched expectedNetworkId))
  ```
- **Consequence if wrong**: block validity divergence.
- **Test vector**: on a Testnet ledger, a proposal whose return address has `aaNetworkId = Mainnet`
  → `ProposalProcedureNetworkIdMismatch`. A `TreasuryWithdrawals` with two Mainnet targets and one
  Testnet target → `TreasuryWithdrawalsNetworkIdMismatch` naming **both** Mainnet addresses.
- **Existing golden data**: `.../Imp/GovSpec.hs:1029` "Fails with invalid network ID in proposal
  return address"; `:1085` "Fails with invalid network ID in withdrawal addresses"

---

### GOV-65: empty `voting_procedures` and `proposal_procedures` fields are decode errors
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — an empty field makes the transaction undecodable, so accepting it accepts a block the chain rejects
- **Applies to**: Conway, Dijkstra
- **Behaviour**: the Conway transaction-body decoder declares keys 19 and 20 with `fieldGuarded`:
  key 19 (`voting_procedures`) fails with `emptyFailure "VotingProcedures" "non-empty"` when
  `null . unVotingProcedures`, and key 20 (`proposal_procedures`) fails with
  `emptyFailure "ProposalProcedures" "non-empty"` when `OSet.null`
  (`Conway/TxBody.hs:242-253`). A body may omit the field entirely; it may not present it empty.
  This is a **decoder** failure, so the transaction never reaches any rule and no predicate failure
  is produced. It composes with the no-duplicates enforcement of GOV-19.
- **Naive-implementation trap**: modelling both fields as plain optional collections and treating
  an empty one as "no votes / no proposals" — that accepts bytes the Haskell node cannot decode,
  and a block containing them would be accepted where the chain rejects it.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:242-253`
  ```haskell
      bodyFields 19 =
        fieldGuarded
          (emptyFailure "VotingProcedures" "non-empty")
          (null . unVotingProcedures)
          (\x tx -> tx {ctbrVotingProcedures = x})
          From
      bodyFields 20 =
        fieldGuarded
          (emptyFailure "ProposalProcedures" "non-empty")
          OSet.null
          (\x tx -> tx {ctbrProposalProcedures = x})
          From
  ```
- **Consequence if wrong**: block decodability divergence.
- **Test vector**: a tx body with key 20 present and set to the empty list → undecodable. Same with
  key 19 set to an empty map → undecodable. The same body with the key **absent** → decodes fine.
- **Existing golden data**: NONE located as an ImpTest; the CDDL suite and
  `.../Conway/BinarySpec.hs` round-trips exercise the decoder generally, not this guard.

---

### GOV-66: a `ParameterChange` enacted earlier in a pass changes the thresholds for later actions in the **same** pass
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — a threshold changed earlier in a pass decides whether later actions of the same pass are accepted
- **Applies to**: Conway, Dijkstra
- **Behaviour**: every threshold and every PParams-derived quantity consulted during RATIFY is read
  from the **evolving** `EnactState`, not from the epoch's starting `PParams`:
  `votingStakePoolThreshold` / `votingCommitteeThreshold` / `votingDRepThreshold` all bind
  `pp = ratifyState ^. rsEnactStateL . ensCurPParamsL` (`Governance/Internal.hs:370`, `:442`,
  `:501`), `spoAcceptedRatio` is passed `rs ^. rsEnactStateL . ensProtVerL`
  (`Rules/Ratify.hs:175`), and `validCommitteeTerm` is applied to `ensCurPParams`
  (`Rules/Ratify.hs:338`). Since `ParameterChange` has priority 4 and `TreasuryWithdrawals`
  priority 5 (GOV-25), a `ParameterChange` enacted in a pass changes `pvt*`, `dvt*`,
  `committeeMinSize`, `committeeMaxTermLength` and even the protocol version used by the SPO
  bootstrap branch for **every later action of the same pass** — later `ParameterChange`s in the
  same chain, and all `TreasuryWithdrawals` and `InfoAction`s.
- **Naive-implementation trap**: evaluating every action of a pass against the `PParams` captured
  when the pulser was created. GOV-25 already says the `EnactState` evolves; the consequence for
  *thresholds* is the part that is easy to miss, because the obvious mental model is "the
  parameters change at the next boundary".
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:171-176`
  ```haskell
  spoAccepted re rs gas =
    case votingStakePoolThreshold rs (gasAction gas) of
      SJust r ->
        r == minBound || spoAcceptedRatio re gas (rs ^. rsEnactStateL . ensProtVerL) >= unboundRational r
      SNothing -> False
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:441-442`
  ```haskell
      committee = ratifyState ^. rsEnactStateL . ensCommitteeL
      pp = ratifyState ^. rsEnactStateL . ensCurPParamsL
  ```
- **Consequence if wrong**: an action is accepted or rejected in the wrong pass → chain divergence.
- **Test vector**: PV≥10, two DReps with equal stake, `dvtPPGovGroup = 1/2`. Submit
  `ParameterChange` P₁ (parent `SNothing`) raising `dvtPPGovGroup` to `90/100`, and P₂ (parent
  `SJust P₁`) lowering it to `75/100`. One DRep and the whole committee vote Yes on both. Expected:
  both are `isDRepAccepted` before the boundary; P₁ enacts; P₂ is **not** enacted in the same pass
  (its DRep ratio `1/2 < 90/100` under P₁'s new threshold) and remains in the proposal set with
  `isDRepAccepted == False` afterwards.
- **Existing golden data**: `.../Imp/RatifySpec.hs:559-593` "A parent ParameterChange proposal can
  prevent its child from being enacted" — the same-pass case, exactly. The cross-epoch cases are
  `.../Imp/RatifySpec.hs:424-600` "ParameterChange affects existing proposals" and `:601-666`
  "CommitteeMinSize affects in-flight proposals".

---

### GOV-67: `currentTreasuryValue` in the tx body, when present, must equal the live treasury exactly
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — decides whether a transaction carrying the field is accepted
- **Applies to**: Conway, Dijkstra; all protocol versions
- **Behaviour**: `LEDGER` runs `validateTreasuryValue` on every phase-2-valid transaction, before
  the withdrawal and certificate work (`Rules/Ledger.hs:380`). The field
  (`currentTreasuryValueTxBodyL`, tx-body key 21) is a `StrictMaybe Coin`: `SNothing` is an
  unconditional pass, and `SJust v` requires `v == casTreasury` of the chain account state at that
  point, failing with `ConwayTreasuryValueMismatch (Mismatch v actual)` otherwise
  (`:458-470`). Note the `Mismatch` is serialised in reverse order (see the comment at
  `Rules/Ledger.hs:127`).
- **Naive-implementation trap**: (a) treating the field as informational; (b) comparing against the
  treasury *after* this transaction's own treasury donation, or after any withdrawal enacted at the
  boundary — it is the live value at the start of `LEDGER`; (c) allowing `<=`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:460-470`
  ```haskell
  validateTreasuryValue txBody actualTreasuryValue =
    case txBody ^. currentTreasuryValueTxBodyL of
      SNothing -> pure ()
      SJust submittedTreasuryValue ->
        failureUnless (submittedTreasuryValue == actualTreasuryValue) $
          ConwayTreasuryValueMismatch
            ( Mismatch
                { mismatchSupplied = submittedTreasuryValue
                , mismatchExpected = actualTreasuryValue
                }
            )
  ```
- **Consequence if wrong**: block validity divergence.
- **Test vector**: with a treasury of `T`, submit a tx with `currentTreasuryValue = SJust T` →
  accepted; `SJust (T − 1)` → `ConwayTreasuryValueMismatch (Mismatch (T−1) T)`; field omitted →
  accepted regardless of `T`.
- **Existing golden data**: NONE located in the governance specs.

---

### GOV-68: `pdTotalActiveStake` can never be zero — the SPO denominator only collapses through abstention
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the 1-lovelace floor is the SPO denominator, so it decides the ratio on a chain with little delegated stake
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `ssTotalActiveStake = sumAllActiveStake ssActiveStake`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:424`), and `sumAllActiveStake`
  ends in `` `nonZeroOr` knownNonZeroCoin @1 `` — an empty active stake yields **1 lovelace**, not
  zero (`.../State/Stake.hs:157-159`; the invariant is documented on the field at
  `SnapShots.hs:298-301`). `calculatePoolDistr'` copies that value straight into
  `pdTotalActiveStake` (`SnapShots.hs:483-487`) while dropping every pool with
  `spssNumDelegators == 0` from the map (`:475`), so the total is *not* the sum of the surviving
  per-pool entries. The pulser then only ever adds to it (proposal deposits, GOV-02).
  Consequence for GOV-02's formula `yesStake %? (total − abstainStake)`: the denominator is zero
  **only** when `abstainStake == total`, i.e. when the entire active stake abstains — never because
  the distribution is empty.
- **Naive-implementation trap**: recomputing `pdTotalActiveStake` by summing `IndividualPoolStake`
  entries (which omits the dropped zero-delegator pools and the `nonZeroOr 1` floor), or
  representing it as a plain integer that can reach 0 and then special-casing division by zero
  differently from `%?` (GOV-56).
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/State/Stake.hs:156-160`
  ```haskell
  -- | Sum all active stake. Returns @NonZero Coin@, defaulting to 1 lovelace if empty.
  sumAllActiveStake :: ActiveStake -> NonZero Coin
  sumAllActiveStake (ActiveStake m) =
    VMap.foldMap (fromCompact . unNonZero . swdStake) m `nonZeroOr` knownNonZeroCoin @1
  ```
  and `libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:473-487`
  ```haskell
      let toIndividualPoolStake poolId spss = do
            guard (includeHash poolId)
            guard (spssNumDelegators spss > 0)
  ...
        poolDistr = PoolDistr { unPoolDistr = ..., pdTotalActiveStake = activeStake }
  ```
- **Consequence if wrong**: wrong SPO ratio for every action on a chain with little or no
  delegated stake, and a spurious division-by-zero path.
- **Test vector**: no stake delegated to any pool at all. Expected `pdTotalActiveStake ==
  Coin 1` (not `Coin 0`), `unPoolDistr == mempty`, and `spoAcceptedRatio == 0 %? 1 = 0` for a
  `HardForkInitiation`. Boundary: every pool's reward account delegates to `DRepAlwaysAbstain` at
  PV≥10 → `abstainStake == pdTotalActiveStake` and the ratio is `0 %? 0 = 0` (GOV-56) — the only
  way the denominator reaches zero.
- **Existing golden data**: NONE for the `nonZeroOr 1` floor; `.../SPORatifySpec.hs:107-125`
  covers the all-abstain denominator collapse.

---

### GOV-69: the order of `GOV`'s predicate checks fixes which failure a conformance harness sees
- **Severity**: INTEROP
- **Verified**: CORRECTED 2026-09-03 — the check list omitted MalformedProposal and put the deposit check before the account-existence checks; both fixed against Rules/Gov.hs:483-566; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — every one of these checks is a `Predicate` in the same `GOV` rule and the STS accumulates rather than short-circuits (UTX-01), so the *set* of transactions `GOV` rejects does not depend on the order at all and the resulting ledger state is identical; the order fixes only the sequence of failures inside the `ApplyTxError` a submitter reads and a harness compares.
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `conwayGovTransition` runs its checks in a fixed order, and the STS framework
  reports every failure that fires — but a harness comparing the *first* failure, or a
  short-circuiting implementation, must reproduce this order:
  1. `UnelectedCommitteeVoters`, only from PV11 (`Rules/Gov.hs:478-481`);
  2. all per-proposal checks, in `processProposal` order per proposal and in wire order across
     proposals (`:483-566`): bootstrap whitelist, `ProposalCantFollow`, **`MalformedProposal`**
     (via `actionWellFormed`), return-account existence, withdrawal-account existence, **deposit
     equality**, return-address network id, withdrawal-address network ids, guardrails hash,
     zero-withdrawal sum, `ConflictingCommitteeUpdate`, `ExpirationEpochTooSmall`,
     `InvalidPrevGovActionId`. Two corrections to an earlier reading of this list, both confirmed
     against `:483-566`: `MalformedProposal` was missing entirely, and the deposit check runs
     *after* the two account-existence checks, not before them;
  3. then, over the votes (`:604-608`): `VotersDoNotExist` → `GovActionsDoNotExist` →
     `DisallowedVotesDuringBootstrap` → `VotingOnExpiredGovAction` → `DisallowedVoters`.
  Proposals are therefore fully validated **before** any vote is looked at, even though a
  transaction may vote on a proposal it itself introduces (GOV-44).
- **Naive-implementation trap**: validating votes before proposals (which would report
  `GovActionsDoNotExist` for a same-transaction proposal that in fact fails a proposal check), or
  reordering the vote checks — e.g. reporting `DisallowedVoters` for a voter that does not exist,
  where the chain reports `VotersDoNotExist`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:604-608`
  ```haskell
    failOnNonEmpty unknownVoters (injectFailure . VotersDoNotExist)
    failOnNonEmpty unknownGovActionIds (injectFailure . GovActionsDoNotExist)
    runTest $ checkBootstrapVotes pp knownVotes
    runTest $ checkVotesAreNotForExpiredActions currentEpoch knownVotes
    runTest $ checkVotersAreValid currentEpoch committeeState knownVotes
  ```
- **Consequence if wrong**: interop divergence — a conformance harness comparing predicate-failure
  identity sees a different failure for the same transaction.
- **Test vector**: one transaction that (a) votes as an unregistered DRep on (b) a non-existent
  `GovActionId`. Expected: `VotersDoNotExist`, and **not** `GovActionsDoNotExist` — the voter is
  never interned, so its vote does not reach the id check. Second vector: a `StakePoolVoter`
  voting on an **expired** `TreasuryWithdrawals` action → both `VotingOnExpiredGovAction` and
  `DisallowedVoters` fire, in that order, which pins their relative position. (An earlier draft
  used a `CommitteeVoter` on a `NewConstitution` at PV9 as the two-failure case; that does not
  work, because the committee **is** allowed to vote on `NewConstitution` — see GOV-12 — so only
  one check fires.)
- **Existing golden data**: `.../Imp/GovSpec.hs:801` "non-existent gov-actions"
  (`GovActionsDoNotExist`); `:809`, `:823` (`DisallowedVoters`, GOV-63); `:790` "expired
  gov-actions" (`VotingOnExpiredGovAction`, GOV-21). NONE combines two failing conditions in one
  transaction.

---

### GOV-70: at PV9 the Plutus V3 script context omits the deposit and refund on stake reg/unreg certificates
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the omitted deposit is in the Plutus V3 script context, so at PV9 it decides phase-2 validation on mainnet history; the source calls it a bug that can never be removed
- **Applies to**: Conway PV9 vs PV≥10; permanent for the Conway era
- **Behaviour**: `transTxCert pv` translates `RegDepositTxCert stakeCred deposit` to
  `PV3.TxCertRegStaking (transCred stakeCred) transDeposit` where `transDeposit` is `Nothing`
  during bootstrap and `Just (transCoinToLovelace deposit)` otherwise; `UnRegDepositTxCert` is
  handled identically (`Conway/TxInfo.hs:601-610`). The deposit-less `RegTxCert` / `UnRegTxCert`
  patterns always translate to `Nothing` (`:597-600`). This reproduces a PV9 bug in the
  `RegTxCert`/`UnRegTxCert` pattern definitions that has been exercised on mainnet, so the
  conditional "can never be removed for Conway era (#4863)" (`TxInfo.hs:581-586`).
  `RegDepositDelegTxCert` is **not** affected — it always carries its deposit (`:613-614`).
- **Naive-implementation trap**: translating the deposit unconditionally, which changes the script
  context bytes, hence the Plutus V3 datum a script sees, hence phase-2 validation and execution
  units — at PV9 that is a block-validity difference on historical mainnet blocks. This is also the
  bootstrap gate most easily missed when inventorying `hardforkConwayBootstrapPhase` (GOV-16),
  because it lives outside the governance rules.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:601-610`
  ```haskell
    RegDepositTxCert stakeCred deposit ->
      let transDeposit
            | hardforkConwayBootstrapPhase pv = Nothing
            | otherwise = Just (transCoinToLovelace deposit)
       in PV3.TxCertRegStaking (transCred stakeCred) transDeposit
    UnRegDepositTxCert stakeCred refund ->
      let transRefund
            | hardforkConwayBootstrapPhase pv = Nothing
            | otherwise = Just (transCoinToLovelace refund)
       in PV3.TxCertUnRegStaking (transCred stakeCred) transRefund
  ```
- **Consequence if wrong**: divergent Plutus V3 script context → divergent phase-2 validation →
  block validity divergence.
- **Test vector**: a tx with `RegDepositTxCert c (Coin 2_000_000)` witnessed by a PV3 script that
  inspects `txInfoTxCerts`. Expected: the certificate appears as
  `TxCertRegStaking c Nothing` at PV9 and `TxCertRegStaking c (Just 2000000)` at PV10+. The same tx
  using `RegDepositDelegTxCert` yields `TxCertRegDeleg c delegatee 2000000` at **every** PV.
- **Existing golden data**: NONE located in the governance specs.

---

## Cross-cutting notes for the Java implementation

1. **Two clocks.** Keep the "epoch of the pulser" (`reCurrentEpoch`) strictly separate from the
   "epoch being entered". Almost every off-by-one in this list comes from conflating them.
2. **Three thresholds, three tri-states.** Model the per-body threshold as
   `Concrete t | NoThreshold | NotAllowed` and map `NotAllowed ↦ 0` and `NoThreshold ↦ reject`
   (GOV-10). Do not collapse it to `Optional<Rational>` with a default.
3. **Denominators differ per body.** Committee counts *members*; DReps count *stake in the DRep
   distribution*; SPOs count `pdTotalActiveStake` from the `PoolDistr` record. All three treat
   "abstain" as removal from the denominator, but "did not vote" differs per body and per action.
4. **The proposal forest is the source of truth** for `prevGovActionId`; the `EnactState` copy is
   scratch space (GOV-57).
5. **Conformance-test caveat.** **Nine** ImpTests in scope are marked `disableInConformanceIt`
   against formal-ledger-specifications issues #923 and #926:
   `EpochSpec.hs:151` and `:190` (#923, GOV-41), `EpochSpec.hs:241` (#926, GOV-40/42),
   `RatifySpec.hs:815` (#926, GOV-45), `RatifySpec.hs:1685` and `:1712` (#923, GOV-24),
   `GovSpec.hs:603` (#923, GOV-28), `GovSpec.hs:790` (#923, GOV-21/22) and
   `GovSpec.hs:835` (#923, GOV-09). Where the Agda spec and the Haskell ledger disagree, the
   Haskell ledger is what the chain does; do not implement from the spec text alone for
   delayed-action expiry, dormant-epoch DRep expiry, vote-on-expired-action, or the DRep
   voting-stake cases.
