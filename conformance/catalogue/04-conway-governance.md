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
- **Test vector**: epoch `p`: submit `InfoAction`-free `ParameterChange` P. Epoch `p+1`: DRep and
  all CC vote Yes. Expected: P is **not** enacted at the boundary entering `p+2`; it is enacted at
  the boundary entering `p+3`. Boundary case: cast the votes in epoch `p` instead — then P is
  enacted entering `p+2`.
  Ground truth: `Test.Cardano.Ledger.Conway.Imp.GovSpec` → "Votes from subsequent epochs are
  considered for ratification" (`eras/conway/impl/testlib/.../Imp/GovSpec.hs:688`).
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs:688`

---

### GOV-02: SPO acceptance denominator is `pdTotalActiveStake − abstainStake`, not the sum of votes
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Conway, Dijkstra; all PVs
- **Behaviour**: `spoAcceptedRatio = yesStake %? (unCoin (unNonZero totalActiveStake) − abstainStake)`.
  `totalActiveStake` is `PoolDistr`'s `pdTotalActiveStake` field — the total stake delegated to
  *registered stake pools*, **plus proposal deposits** added by the pulser. It is *not* recomputed
  from the per-pool entries. `%?` yields `0` when the denominator is `0` (never a division error).
- **Naive-implementation trap**: summing `individualTotalPoolStake` over the pools that appear in
  the distribution, or over the pools that voted. Both give a different denominator: pools that
  retired/were reaped, or stake not delegated to any pool, are handled differently, and proposal
  deposits are folded into the total via `poolDistrTotalL` in `computeDRepDistr`.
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
  Ground truth: `Imp/RatifySpec.hs:667-703` "Counting of SPO votes / HardForkInitiation".
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs:667`;
  property `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/SPORatifySpec.hs:56-95`

---

### GOV-03: SPO *default* (non-)vote is action-type- **and** protocol-version-dependent
- **Severity**: CONSENSUS-CRITICAL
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

### GOV-04: pools that voted but are absent from the pool distribution contribute nothing
- **Severity**: VALIDITY
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `spoAcceptedRatio` folds over `individualPoolStake` (the `PoolDistr` map) and looks
  the vote up per pool. A `Yes` vote by a pool that is not a key of the snapshot distribution
  (e.g. a pool registered during the epoch, or one that was reaped) is silently ignored.
- **Naive-implementation trap**: folding over `gasStakePoolVotes` and looking stake up per voter —
  identical for the common case, but it also silently changes nothing; the real trap is folding
  over votes and treating a missing pool as `stake = 0` for the *denominator* too, which is
  already the case here, versus adding a fallback lookup elsewhere.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:210-226` (`Map.foldlWithKey' accumStake (0, 0) individualPoolStake`)
- **Consequence if wrong**: wrong ratification outcome.
- **Test vector**: register a new pool in epoch `p+1` and have it vote Yes in `p+1` on a proposal
  from epoch `p`. Expected: its stake is not in `ssStakeMarkPoolDistr` snapshotted at the boundary
  entering `p+1`, so it does not move the ratio at that boundary.
- **Existing golden data**: NONE (covered indirectly by `SPORatifySpec` generators)

---

### GOV-05: DRep denominator excludes unregistered *and* expired DReps entirely
- **Severity**: CONSENSUS-CRITICAL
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
- **Test vector**: distribution `{AlwaysAbstain: 400, AlwaysNoConfidence: 100, credA: 100(Yes)}`.
  `InfoAction`-shaped action → ratio `100/200 = 1/2`. Same distribution, `NoConfidence` action,
  no credential votes → ratio `100/200 = 1/2`.
  Ground truth: `Imp/RatifySpec.hs:948-1057` ("Predefined DReps": `acceptedRatio with default
  DReps`, `AlwaysNoConfidence`, `AlwaysAbstain`, `DRepAlwaysNoConfidence is sufficient to pass
  NoConfidence`).
- **Existing golden data**: `.../Imp/RatifySpec.hs:948`, `.../DRepRatifySpec.hs:103-110,169-177`

---

### GOV-07: committee acceptance counts *members*, not stake, and a non-voting member is a No
- **Severity**: CONSENSUS-CRITICAL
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
- **Test vector**: committee of 3 with threshold `1/2`; member 1 votes Yes, member 2 has a hot key
  but does not vote, member 3 has resigned. Expected ratio `1/2` → accepted (`>=`). Boundary: make
  member 3 *unresigned but silent* → ratio `1/3` → rejected.
- **Existing golden data**: `.../Imp/RatifySpec.hs:351-423` ("Expired and resigned committee
  members are discounted from quorum"), `.../CommitteeRatifySpec.hs:122` ("Expired or resigned
  members are not counted")

---

### GOV-08: many cold credentials sharing one hot credential produce many votes
- **Severity**: VALIDITY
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
- **Test vector**: set `pvtMotionNoConfidence = 0/1` and `dvtMotionNoConfidence = 0/1`, elect a
  committee, submit `NoConfidence` and cast **no votes at all**. Expected: DRep, SPO *and*
  committee all "accept", and the committee is dissolved two boundaries later.
- **Existing golden data**: `.../Imp/RatifySpec.hs:1337-1360` "A governance action is automatically
  ratified if threshold is set to 0 for all related governance bodies"

---

### GOV-11: `InfoAction` can never be ratified or enacted
- **Severity**: VALIDITY
- **Applies to**: Conway, Dijkstra
- **Behaviour**: all three `voting*ThresholdInternal` functions return `NoVotingThreshold` for
  `InfoAction`, i.e. `SNothing`, i.e. all three bodies reject. `InfoAction` therefore always sits
  in the proposal set until it expires; its deposit is refunded on expiry. `ENACT` has an
  `InfoAction -> st` case that is unreachable from `RATIFY`.
- **Naive-implementation trap**: treating `InfoAction` as "no threshold, so trivially accepted"
  and enacting it — that would also set `rsDelayed`-adjacent state and consume the proposal
  early, and would remove its deposit refund at the expiry boundary.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:406`,
  `:459`, `:532` — each reads `InfoAction {} -> NoVotingThreshold` / `InfoAction -> NoVotingThreshold`.
  Confirmed against `Rules/Ratify.hs:126-130` (`SNothing -> False`).
- **Consequence if wrong**: wrong refunds, wrong `rsEnacted`, divergent proposal set.
- **Test vector**: submit `InfoAction` with `govActionLifetime = 1` in epoch `p`; every DRep, SPO
  and CC votes Yes. Expected: never enacted; removed and the deposit refunded at the boundary
  entering `p+3`.
- **Existing golden data**: `.../Imp/GovSpec.hs:1310` "Info action" (proposing and voting)

---

### GOV-12: which bodies may vote on which action — the full table, incl. the "forbidden ⇒ accepts" cases
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Conway, Dijkstra
- **Behaviour** (from `votingStakePoolThresholdInternal` / `votingCommitteeThresholdInternal` /
  `votingDRepThresholdInternal`):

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
- **Naive-implementation trap**: implementing "SPOs don't vote on treasury withdrawals" as
  "ignore the SPO body" but then requiring an SPO threshold anyway, or vice-versa; and forgetting
  that the *committee* cannot vote on `NoConfidence`/`UpdateCommittee` yet still "accepts" them.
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
- **Consequence if wrong**: wrong ratification outcome.
- **Test vector**: `NoConfidence` with committee elected, DRep Yes, SPO **No**. Expected:
  `isDRepAccepted = True`, `isSpoAccepted = False`, `isCommitteeAccepted = True`, not enacted.
- **Existing golden data**: `.../Imp/RatifySpec.hs:1284-1336` "Interaction between governing bodies";
  `.../CommitteeRatifySpec.hs:81` "Only NoConfidence or UpdateCommittee should pass without a committee"

---

### GOV-13: `UpdateCommittee` uses the *no-confidence* thresholds only when there is literally no committee — an emptied committee is still `SJust`
- **Severity**: CONSENSUS-CRITICAL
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
- **Test vector**: `UpdateCommittee` removing all initial members, threshold `1/2`. Expected:
  `getCommitteeMembers == mempty` but `committeeGovStateL == SJust (Committee mempty (1/2))`.
  Then a `TreasuryWithdrawals` proposal is **never** ratifiable.
- **Existing golden data**: `.../Imp/EnactSpec.hs:606-625` "Removing CC with UpdateCommittee / Non
  registered" (asserts `finalCommittee` is null while the committee value remains present)

---

### GOV-14: SPOs vote on a `ParameterChange` **only** if it touches the SecurityGroup — and the exact membership matters
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Conway (PV9-11); Dijkstra changes the membership — see GOV-42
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
- **Applies to**: Conway PV9 only
- **Behaviour**: `hardforkConwayBootstrapPhase pv = pvMajor pv == natVersion @9`. It is an equality,
  not `<= 9`. Every bootstrap special case (proposal whitelist, DRep-vote ban, zeroed DRep
  thresholds, skipped `committeeMinSize` check, skipped return-account existence check, skipped
  `coinsPerUTxOByte` well-formedness clause, DRep-expiry-without-dormancy) keys off this one
  predicate. Two neighbouring gates use `> natVersion @10`, i.e. PV11+.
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
- **Severity**: INTEROP
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `newGaid = GovActionId txid idx` where `idx` comes from
  `indexedGovProps (SSeq.fromStrict (OSet.toStrictSeq gsProposalProcedures))`, enumerating from
  `GovActionIx 0`. `proposalProceduresTxBodyL` is an ordered *set* — duplicate
  `ProposalProcedure` values are collapsed at decode time, so indices are assigned over the
  deduplicated, insertion-ordered sequence, not over the raw CBOR list.
- **Naive-implementation trap**: indexing the raw decoded list (differs whenever a tx contains a
  duplicate proposal), or reusing the certificate index space.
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
- **Consequence if wrong**: every downstream reference (`prevGovActionId`, votes) breaks →
  chain divergence.
- **Test vector**: a tx with proposals `[A, B, A]` (A structurally identical). Expected: two
  proposals with ids `(txid,0)` and `(txid,1)`; `(txid,2)` does not exist.
- **Existing golden data**: `.../Imp/EnactSpec.hs:477-505` "only the first action of a transaction
  gets enacted" (submits three sibling proposals in one tx)

---

### GOV-20: proposal deposit must equal the **current** `govActionDeposit` exactly
- **Severity**: VALIDITY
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
- **Applies to**: Conway, Dijkstra
- **Behaviour**: with `L = govActionLifetime` at *proposal* time and submission in epoch `p`:
  * `gasExpiresAfter = p + L`;
  * RATIFY sees the proposal with `reCurrentEpoch ∈ {p+1, p+2, …}`;
  * it is marked expired when `gasExpiresAfter < reCurrentEpoch`, i.e. first at
    `reCurrentEpoch = p+L+1`, whose result is applied at the **boundary entering epoch `p+L+2`**.
  So the proposal is physically removed and refunded `L+2` epoch boundaries after submission.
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
- **Test vector**: `govActionLifetime = 1`, propose in epoch `p`. Expected: present after
  `passNEpochs 2`; absent and the deposit credited after `passNEpochs 3`. Boundary case:
  `govActionLifetime = 4` → present after `passNEpochs 5`, gone after the 6th.
- **Existing golden data**: `.../Imp/EpochSpec.hs:85` (lifetime 1, `passNEpochs 3`) and
  `.../Imp/EpochSpec.hs:63-84` (lifetime 4, `passNEpochs 5` then one more)

---

### GOV-22: votes are legal while `curEpoch <= gasExpiresAfter`, but a vote cast in the final legal epoch can never be counted
- **Severity**: VALIDITY
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `checkVotesAreNotForExpiredActions` accepts a vote iff
  `curEpoch <= gasExpiresAfter`. Votes cast in epoch `p+L` are therefore valid transactions, but
  they only enter the pulser snapshot taken at the boundary entering `p+L+1`, whose
  `reCurrentEpoch = p+L+1 > gasExpiresAfter` → the action is expired in that pass and never
  ratified. Useful voting epochs are `p+1 … p+L−1` (with the vote counted at the boundary of the
  *following* epoch).
- **Naive-implementation trap**: rejecting the late vote as a predicate failure (block validity
  divergence), or accepting it *and* letting it ratify the action.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:356-362`
  ```haskell
  checkVotesAreNotForExpiredActions curEpoch votes =
    checkDisallowedVotes votes VotingOnExpiredGovAction $ \GovActionState {gasExpiresAfter} _ ->
      curEpoch <= gasExpiresAfter
  ```
- **Consequence if wrong**: block validity divergence, or a wrongly-enacted action.
- **Test vector**: `govActionLifetime = 1`, propose in epoch `p`. A vote in epoch `p+1` is
  **accepted** by GOV; a vote in epoch `p+2` fails with `VotingOnExpiredGovAction`. Neither leads
  to enactment.
- **Existing golden data**: `.../Imp/GovSpec.hs:801` "non-existent gov-actions" (adjacent);
  the `VotingOnExpiredGovAction` failure constructor is exercised via `submitFailingVote`

---

### GOV-23: `delayingAction` set, and `rsDelayed` is reset at every pulser start — the delay is *within one pass*
- **Severity**: CONSENSUS-CRITICAL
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
- **Test vector**: four chained `NewConstitution` proposals `c0→c1→c2→c3`, all fully voted in
  epoch `p`. Expected: `c0` enacted entering `p+2`, `c1` entering `p+3`, `c2` entering `p+4`,
  `c3` entering `p+5` — one per boundary.
- **Existing golden data**: `.../Imp/RatifySpec.hs:1610-1636` "A delaying action delays its child
  even when both ere proposed and ratified in the same epoch"

---

### GOV-24: **STALE COMMENT** — a delayed proposal does *not* get its expiry extended
- **Severity**: CONSENSUS-CRITICAL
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
- **Test vector**: submit `UpdateCommittee` U (first), then `NoConfidence` N1, then `NoConfidence`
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
- **Test vector**: enact `NoConfidence` N (root of the committee tree becomes N). An
  `UpdateCommittee` proposal U submitted earlier with `prevGovActionId = SNothing` is now
  **not ratifiable** — it must point at N. Boundary: a `TreasuryWithdrawals` proposal is
  unaffected by any enactment in any tree.
- **Existing golden data**: `.../Imp/GovSpec.hs:922-981` ("rejected for: empty PrevGovId after the
  first constitution was enacted", "valid GovPurposeId but invalid purpose")

---

### GOV-27: proposal submission is rejected unless the parent is the current root or an existing node of the same tree
- **Severity**: VALIDITY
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
- **Test vector**: `committeeMaxTermLength = M`. In epoch `e` propose adding a member with expiry
  `e + M + 7` and fully vote it. Expected: not enacted for the next 7 boundaries; enacted once
  `reCurrentEpoch + M >= e + M + 7`. Unrelated actions ratify normally in the meantime.
- **Existing golden data**: `.../Imp/RatifySpec.hs:1758-1822` "proposals to update the committee
  get delayed if the expiration exceeds the max term"

---

### GOV-36: elected committee members may serve through their expiry epoch inclusive — the `maxTermLength = 0` case
- **Severity**: VALIDITY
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
- **Test vector**: the three ImpTests parameterise `committeeMaxTermLength ∈ {0,1,2}` and assert
  exactly which epoch the new members are elected in, when they are expired, and whether the
  hard-fork they voted for is enacted.
- **Existing golden data**: `.../Imp/RatifySpec.hs:1823-2023` "Committee members can serve full
  `CommitteeMaxTermLength`" (`maxTermLength = 0 / 1 / 2`)

---

### GOV-37: `CommitteeState` entries survive re-election — a resigned member must be *removed* before re-adding
- **Severity**: VALIDITY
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
  (three tests, one per PV regime)

---

### GOV-39: DRep registration deposit must match the current param; unregistration refund must match the **stored** deposit
- **Severity**: VALIDITY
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
- **Existing golden data**: `.../Imp/EpochSpec.hs:184-281` "expiry updates are correct for a
  mixture of cases" (asserts both `expectDRepExpiry` and `expectActualDRepExpiry` epoch by epoch)

---

### GOV-41: the dormant-epoch mechanism — increment condition, reset trigger, and the "already too far gone" exclusion
- **Severity**: CONSENSUS-CRITICAL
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
- **Existing golden data**: `.../Imp/EpochSpec.hs:147-181` "expiry is updated based on the number of
  dormant epochs" and "expiry is not updated for inactive DReps" (both `disableInConformanceIt`
  against formal-ledger-specifications#923 — the Haskell behaviour is authoritative for the chain)

---

### GOV-42: voting refreshes the DRep's expiry for every DRep that voted in the transaction
- **Severity**: VALIDITY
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
  switching delegations")

---

### GOV-46: SPO voting stake comes from the **mark** snapshot, not the leader-schedule snapshot
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `EPOCH` passes `ssStakeMarkPoolDistr snapshots1` — the distribution *just
  computed* by `SNAP` at this boundary — into the new pulser. Leader election uses the older
  `set`/`go` snapshots. So SPO voting weight tracks stake with roughly a one-epoch lag, while
  block production lags two.
- **Naive-implementation trap**: reusing the leader-schedule pool distribution for governance.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:297` and `:376`
  ```haskell
      stakePoolDistr = ssStakeMarkPoolDistr snapshots1
  ...
    liftSTS $ setFreshDRepPulsingState eNo stakePoolDistr epochState2
  ```
- **Consequence if wrong**: wrong SPO numerator/denominator.
- **Test vector**: move 1 000 000 ada of delegation to pool P during epoch `e`. Expected: P's
  governance weight reflects the move from the boundary entering `e+1` (used for the ratification
  applied entering `e+2`), while its leader schedule only reflects it later.
- **Existing golden data**: `.../Imp/SnapSpec.hs` (`getSpoVotingStake`, `getLeaderElectionStake`,
  `isPoolInLeaderDistr`, `isPoolInRewardSnapshot` helpers, per `eras/conway/impl/CHANGELOG.md`
  1.24.0.0 "Add reusable `SNAP` voting-stake test helpers")

---

### GOV-47: enacted PParams reach the ledger via `FuturePParams`, and only when a `ParameterChange` or `HardForkInitiation` was enacted
- **Severity**: CONSENSUS-CRITICAL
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
- **Test vector**: enact a `NewConstitution` only. Expected: `futurePParams` reports no update and
  `curPParams` is unchanged. Enact a `ParameterChange` → the new PParams are visible via
  `nextEpochUpdatedPParams` before the boundary.
- **Existing golden data**: `.../Imp/EnactSpec.hs:274` "futurePParams"

---

### GOV-48: `HardForkInitiation` — `pvCanFollow` and the "too high major" special case
- **Severity**: VALIDITY
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `pvCanFollow prev new` accepts exactly `new == (succ (pvMajor prev), 0)` or
  `new == (pvMajor prev, pvMinor prev + 1)`. `preceedingHardFork` chooses `prev` as follows:
  * if the proposal's `prevGovActionId` equals the current hard-fork root **or** the proposed
    major exceeds `succVersion (pvMajor currentPParams)`, compare against the **current** protocol
    version;
  * otherwise, look up the parent `HardForkInitiation` proposal in the in-flight proposal set and
    compare against **its** proposed version (so chains of hard forks can be pre-proposed);
  * anything else (parent absent, or a non-`HardForkInitiation` parent) yields `Nothing` here and
    is caught by `InvalidPrevGovActionId` instead.
- **Naive-implementation trap**: always comparing against the current protocol version, which
  rejects legitimate chained hard-fork proposals; or never applying the "major too high" override,
  which lets a proposal chain skip a version.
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
- **Test vector**: current PV `(10,0)`. Propose HFI₁ → `(11,0)` with parent `SNothing` → accepted.
  In the same or a later tx propose HFI₂ → `(12,0)` with parent HFI₁ → accepted (compares against
  HFI₁'s `(11,0)`). Propose HFI₃ → `(13,0)` with parent HFI₁ → rejected with
  `ProposalCantFollow` comparing against the **current** `(10,0)` because 13 > succ 10.
- **Existing golden data**: `.../Imp/GovSpec.hs:164-179` "HardFork" (`firstHardForkFollows`,
  `secondHardForkFollows`, `secondHardForkCantFollowMajor`)

---

### GOV-49: guardrails-script hash must match the constitution's, exactly, for `TreasuryWithdrawals` and `ParameterChange` only
- **Severity**: VALIDITY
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
- **Applies to**: Conway; PV-gated clauses at PV9 and PV11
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
- **Severity**: INTEROP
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
- **Applies to**: Dijkstra
- **Behaviour**: `EraRule "RATIFY" DijkstraEra = Conway.RATIFY DijkstraEra` and likewise for
  `ENACT`; `Dijkstra.GOV` and `Dijkstra.SUBGOV` both run `Conway.conwayGovTransition`, only
  re-wrapping the predicate failure type. In `SUBLEDGER`, the `GovEnv`'s `TxId` is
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
- **Existing golden data**: NONE located in the Conway testlib; check the Dijkstra testlib.

---

### GOV-54: Dijkstra promotes the ref-script parameters and adds Leios parameters — all `NetworkGroup` + `SecurityGroup`
- **Severity**: CONSENSUS-CRITICAL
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
- **Severity**: VALIDITY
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
5. **Conformance-test caveat.** Four ImpTests in scope are marked `disableInConformanceIt` against
   formal-ledger-specifications issues #923 and #926 (GOV-24, GOV-41). Where the Agda spec and the
   Haskell ledger disagree, the Haskell ledger is what the chain does; do not implement from the
   spec text alone for delayed-action expiry or dormant-epoch DRep expiry.
