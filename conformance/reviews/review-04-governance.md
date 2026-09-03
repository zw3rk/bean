# Adversarial review — `04-conway-governance.md` (GOV-01 .. GOV-58)

Reviewed against `cardano-ledger` at `a8202cd7f36e7be1029a581c21c75ed85ecabc55` (matches the
revision the catalogue names). Every `file:line` below is relative to
`/Users/angerman/Projects/iohk/cardano-ledger` and was read, not recalled. Test names were
checked with `rg`; paths with `ls`.

## Verdict summary

| Verdict | Count | IDs |
|---|---|---|
| Total reviewed | 58 | GOV-01 .. GOV-58 |
| CONFIRMED | 41 | 01 02 03 05 06 07 08 09 10 12 15 17 18 20 23 24 25 27 28 29 30 31 32 33 34 35 36 37 39 42 43 44 47 49 51 52 54 55 56 57 58 |
| CORRECTED | 14 | 13 14 16 19 21 26 38 40 41 45 46 48 50 53 |
| REFUTED | 1 | 22 |
| UNVERIFIABLE | 0 | — |
| DUPLICATE | 2 | 04 (fold into 02), 11 (fold into 12) |

The three corrections that matter most, in order: **GOV-22** (refuted — a vote in the last legal
epoch *does* count and can enact), **GOV-48** (the chained-hard-fork vector is wrong — a major
version more than one above the *current* PV is rejected even when chained), **GOV-19** (duplicate
proposal procedures are a CBOR decode *failure*, not collapsed). Close behind: the Dijkstra `EPOCH`
reorder that GOV-46/GOV-53 miss.

---

## Corrections

### GOV-13 — golden data over-claims
- **Catalogue says**: `EnactSpec.hs:606-625` "asserts `finalCommittee` is null while the committee value remains present".
- **Actually**: the test asserts only `finalCommittee `shouldSatisfy` Set.null` (`eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/EnactSpec.hs:623-625`). `getCommitteeMembers` is `Map.keysSet $ foldMap' committeeMembers committee` (`eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/ImpTest.hs:920-925`), so it returns `mempty` for both `SJust (Committee mempty t)` and `SNothing`. No ImpTest asserts the `SJust`. The behaviour itself is confirmed from `Rules/Enact.hs:108-111` (always `SJust . updatedCommittee`), `Governance.hs:325-335` (`mkEnactState` copies `committeeGovStateL` unchanged) and `Rules/Epoch.hs:325` (`cgsCommitteeL .~ ensCommittee`).
- **Replacement (Existing golden data)**: "`.../Imp/EnactSpec.hs:606-625` "Removing CC with UpdateCommittee / Non registered" asserts only that the member set is empty; **no ImpTest asserts that `committeeGovStateL` stays `SJust`** — the test vector's second assertion must be written from scratch."

### GOV-14 — wrong cross-reference
- **Catalogue says**: "Applies to: Conway (PV9-11); Dijkstra changes the membership — see GOV-42".
- **Actually**: GOV-42 is the DRep-expiry-on-vote finding. The Dijkstra membership change is GOV-54 (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:192-232`).
- **Replacement**: "Applies to: Conway (PV9-11); Dijkstra adds members — see GOV-54". Membership list itself confirmed exact: `PParams.hs:645,647,649,651,653,674,682,684,702,709` are the only `'SecurityGroup` fields.

### GOV-16 — gate inventory incomplete and one count wrong
- **Catalogue says**: (a) "Two neighbouring gates use `> natVersion @10`"; (b) lists seven bootstrap special cases; (c) "Every bootstrap special case … keys off this one predicate".
- **Actually**: (a) three Conway gates use `> natVersion @10` (`Era.hs:263`, `:267`, `:284`) plus `hardforkConwayDisallowDuplicatedVRFKeys` in `eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:262`. (b) The complete non-test call-site list of `hardforkConwayBootstrapPhase` is: `Rules/Ratify.hs:216` (SPO default Abstain), `Rules/Gov.hs:385` (vote ban), `:441` (proposal whitelist), `:504` (return/withdrawal account existence), `Governance/Internal.hs:467` (committeeMinSize bypass), `:519` (DRep thresholds zeroed), `PParams.hs:950` (coinsPerUTxOByte clause), `Rules/GovCert.hs:289` (DRep expiry without dormancy), `Rules/Deleg.hs:228` (**`DelegateeDRepNotRegisteredDELEG` skipped** — delegation to an unregistered DRep is legal at PV9), `Rules/Ledger.hs:395` (**`ConwayWdrlNotDelegatedToDRep` skipped**), `TxInfo.hs:603,608` (Plutus V3 `TxCertRegStaking`/`TxCertUnRegStaking` deposit field is `Nothing` at PV9). (c) is false: `Rules/Deleg.hs:291` and `:301` gate the #4772 reverse-delegation bug with `pvMajor pv < natVersion @10`, not the equality predicate — observationally identical inside Conway but a different predicate.
- **Replacement (Behaviour bullet, last two sentences)**: "Every bootstrap special case listed in GOV-03/09/17/18/30/40/50 keys off this predicate, as do three more not otherwise catalogued: the `DelegateeDRepNotRegisteredDELEG` check (`Rules/Deleg.hs:228`), the `ConwayWdrlNotDelegatedToDRep` check (`Rules/Ledger.hs:395`) and the Plutus V3 certificate deposit fields (`TxInfo.hs:603,608`). Two DELEG sites (`Rules/Deleg.hs:291,301`) use `pvMajor pv < natVersion @10` instead. Three neighbouring gates (`Era.hs:263,267,284`) and one in Shelley (`Shelley/Era.hs:262`) use `> natVersion @10`, i.e. PV11+."

### GOV-19 — duplicate handling is a decode failure, not de-duplication
- **Catalogue says**: "duplicate `ProposalProcedure` values are collapsed at decode time, so indices are assigned over the deduplicated, insertion-ordered sequence, not over the raw CBOR list"; vector `[A, B, A]` → two proposals.
- **Actually**: `instance DecCBOR (OSet a)` is `decodeOSet decCBOR` = `decodeSetLikeEnforceNoDuplicates` (`libs/cardano-data/src/Data/OSet/Strict.hs:109-116`), which runs `decodeListLikeEnforceNoDuplicates` and **fails** when the final size differs from the decoded count: `fail $ "Final number of elements: … does not match the total count that was decoded: …"` (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1043-1052`). Additionally an *empty* `proposal_procedures` field (key 20) is a decode failure (`eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:248-253`, `emptyFailure "ProposalProcedures" "non-empty"`), likewise key 19 for votes (`:242-247`). Index assignment over the wire order is confirmed (`Rules/Gov.hs:486,568-570`; `Governance/Procedures.hs:527-533`).
- **Replacement (Behaviour, last sentence)**: "`proposalProceduresTxBodyL` is an `OSet` whose decoder enforces no duplicates: a `proposal_procedures` list containing two equal `ProposalProcedure`s makes the transaction **undecodable** (`Decoder.hs:1043-1052`), and an empty list is likewise a decode error (`TxBody.hs:248-253`). Indices are therefore always positions in the wire list."
- **Replacement (Test vector)**: "`proposal_procedures = [A, B]` → ids `(txid,0)`, `(txid,1)`. `proposal_procedures = [A, A]` → the tx body fails to decode. `proposal_procedures = []` → the tx body fails to decode."

### GOV-21 — expiry test only applies to actions not ratified in that pass
- **Catalogue says**: "it is marked expired when `gasExpiresAfter < reCurrentEpoch`".
- **Actually**: the expiry test is on the `else` branch of `ratifyTransition` only (`Rules/Ratify.hs:337-359`); an action accepted in the same pass is enacted regardless of `gasExpiresAfter`. Proof by ImpTest: `RatifySpec.hs:1685-1707` ("Same lineage", lifetime 2, all proposed and voted in epoch `p`) enacts `c2` at the boundary entering `p+4`, i.e. in the pass with `reCurrentEpoch = p+3 > gasExpiresAfter = p+2`, while `c3` (delayed) expires in the same pass.
- **Replacement (Behaviour, third bullet)**: "if it is **not** ratified in that pass, it is marked expired when `gasExpiresAfter < reCurrentEpoch`, i.e. first at `reCurrentEpoch = p+L+1`, applied at the boundary entering `p+L+2`. An action that *is* accepted in the pass `reCurrentEpoch = p+L+1` is enacted, not expired (`Ratify.hs:342-352` precedes `:357`)."

### GOV-26 — golden data misattributed; test vector not discriminating
- **Catalogue says**: golden `GovSpec.hs:922-981`; vector "enact `NoConfidence` N … An `UpdateCommittee` proposal U submitted earlier with `prevGovActionId = SNothing` is now not ratifiable — it must point at N".
- **Actually**: `GovSpec.hs:923-969` are *submission-time* `InvalidPrevGovActionId` failures (`proposalsAddAction`, GOV-27), not `prevActionAsExpected`. The vector is wrong: U and N are both children of the committee root `SNothing`, so when N is enacted U is deleted as a sibling by `proposalsApplyEnactment` (`Governance/Proposals.hs:533-541`); it never gets to be "not ratifiable". `withGovActionParent` and `prevActionAsExpected` themselves are confirmed (`Procedures.hs:852-860`; `Ratify.hs:364-367`).
- **Replacement (Test vector)**: "Epoch `p`: submit `NoConfidence` N (parent `SNothing`) and `TreasuryWithdrawals` T; vote Yes on both. Expected: N enacted entering `p+2` (T delayed by `rsDelayed`, not pruned, enacted entering `p+3` — T has no lineage). In epoch `p+2` submit `UpdateCommittee` U₁ with parent `SJust N` → accepted and ratifiable; U₂ with parent `SNothing` → `InvalidPrevGovActionId` (NoConfidence and UpdateCommittee share `grCommittee`, whose root is now N)."
- **Replacement (Existing golden data)**: "`.../Imp/GovSpec.hs:958` "valid GovPurposeId but invalid purpose" (NoConfidence pointing at a constitution id) for the tree-sharing; no ImpTest isolates `prevActionAsExpected` at ratification time — the ratify-time check is exercised indirectly by `.../Imp/EnactSpec.hs:445-476`."

### GOV-38 — test count
- **Catalogue says**: "(three tests, one per PV regime)".
- **Actually**: four `it`s under "Potential future committee members": `GovCertSpec.hs:196` (`whenPostBootstrap`), `:210` and `:229` (`whenMajorVersion @10`), `:246` (`whenMajorVersionAtLeast @11`). Rule text confirmed at `Rules/GovCert.hs:192-205` and `Rules/Gov.hs:478-481`.
- **Replacement**: "`.../Imp/GovCertSpec.hs:174-263` "Potential future committee members" (four tests: one PV-agnostic, two `whenMajorVersion @10`, one `whenMajorVersionAtLeast @11`)".

### GOV-40 — golden line range and conformance flag
- **Catalogue says**: "`.../Imp/EpochSpec.hs:184-281` "expiry updates are correct for a mixture of cases"".
- **Actually**: that test starts at `EpochSpec.hs:241` and runs to ~338; it is `disableInConformanceIt` against formal-ledger-specifications **#926** (`EpochSpec.hs:239-241`). Lines 184-240 belong to "expiry is not updated for inactive DReps" (`:190`, #923). Rule text confirmed (`Rules/GovCert.hs:286-306`, `:256-272`; `State/VState.hs:154-156`).
- **Replacement**: "`.../Imp/EpochSpec.hs:241-338` "expiry updates are correct for a mixture of cases" (`disableInConformanceIt`, formal-ledger-specifications#926; asserts both `expectDRepExpiry` and `expectActualDRepExpiry` epoch by epoch — see `:282-294` for the exact `4+4−2 = 6` / actual `9` case)".

### GOV-41 — golden line range
- **Catalogue says**: "`.../Imp/EpochSpec.hs:147-181` "expiry is updated based on the number of dormant epochs" and "expiry is not updated for inactive DReps"".
- **Actually**: `:151-187` and `:190-240` respectively (both #923, `EpochSpec.hs:149,188`). The vector's numbers match `:161-183` exactly. Rule text confirmed (`Rules/Epoch.hs:201-205`; `Rules/Certs.hs:266-276,317-337`; the PV11 hoist at `Rules/Ledger.hs:398-408`).
- **Replacement**: "`.../Imp/EpochSpec.hs:151-187` and `:190-240` (both `disableInConformanceIt`, formal-ledger-specifications#923)".

### GOV-45 — conformance flag inside the cited range
- **Catalogue says**: golden `RatifySpec.hs:764-947` with no caveat.
- **Actually**: `RatifySpec.hs:815` "Rewards contribute to active voting stake even in the absence of StakeDistr" inside that range is `disableInConformanceIt` (#926, `:813`). Rule text confirmed (`Governance/DRepPulser.hs:212-241`).
- **Replacement**: append "(`:815` is `disableInConformanceIt` against formal-ledger-specifications#926 — the Haskell behaviour is authoritative)".

### GOV-46 — true for Conway, but Dijkstra moves SNAP after enactment
- **Catalogue says**: "Applies to: Conway, Dijkstra … `EPOCH` passes `ssStakeMarkPoolDistr snapshots1` — the distribution just computed by `SNAP` at this boundary".
- **Actually**: Conway: `SNAP` runs first (`Rules/Epoch.hs:289-290`), then `POOLREAP` (`:292-294`), then enactment/refunds. Dijkstra's own `EPOCH` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Era.hs:214`) runs `POOLREAP` (`Rules/Epoch.hs:166-168`), enactment, refunds, `HARDFORK` (`:226-230`) and **then** `SNAP` (`:231-237`) on `epochState2`, and feeds that mark into the pulser (`:239-241`). CHANGELOG: "Take the stake snapshot at the end of the transition after stake pool and governance-action refunds and treasury withdrawals are applied, so that stake pool voting stake is consistent with DRep voting stake (#5014)" (`eras/dijkstra/impl/CHANGELOG.md:22-23`). Golden: Conway `SnapSpec.hs:187-219` ("Reproduces #5014: SPO voting stake lags DRep voting stake by …") versus Dijkstra `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SnapSpec.hs:31-84` ("… no longer lags …", "A reaped pool leaves the leader-election distribution one epoch earlier"). The leader-schedule lag claim is confirmed: `nesPd = ssStakeMarkPoolDistr (esSnapshots es)` uses the **pre-EPOCH** state, i.e. the previous boundary's mark (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/NewEpoch.hs:169-181`).
- **Replacement (add a Behaviour bullet)**: "**Dijkstra divergence**: Dijkstra's `EPOCH` takes the mark snapshot *after* `POOLREAP`, enactment, deposit refunds, treasury withdrawals and `HARDFORK` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs:166-241`). Consequences: (i) refunded proposal deposits, refunded pool deposits and enacted withdrawals are in the SPO voting stake one epoch earlier than in Conway; (ii) a pool reaped at this boundary is absent from this boundary's mark (Conway keeps it one more epoch). Golden: Conway `Imp/SnapSpec.hs:187-234`, Dijkstra `Imp/SnapSpec.hs:31-84`."

### GOV-48 — chained hard forks cannot skip past `current+1`
- **Catalogue says**: "(so chains of hard forks can be pre-proposed)"; vector "HFI₂ → `(12,0)` with parent HFI₁ → accepted (compares against HFI₁'s `(11,0)`)".
- **Actually**: the guard `Just (pvMajor newProtVer) > succVersion (pvMajor current)` (`Rules/Gov.hs:689`) fires for `12 > 11` and forces the comparison against the **current** `(10,0)`, so `(12,0)` fails `pvCanFollow` (`Shelley/PParams.hs:307-309`) and is rejected with `mismatchExpected = current`. The ImpTest agrees: `secondHardForkCantFollowMajor` (`GovSpec.hs:1225-1243`) submits HFI₁ = `majorFollow cur` then a child with major `≥ cur+2` and expects `ProposalCantFollow (SJust gaid1) (Mismatch tooHigh curProtVer)`; `secondHardForkFollows majorFollow` (`:1178-1183`) chains `cur → minorFollow cur → majorFollow(minorFollow cur)`, i.e. `(10,0)→(10,1)→(11,0)`. A chain may therefore raise the major at most once above the current PV; only minor bumps can be stacked.
- **Replacement (Behaviour, first bullet)**: "if the proposal's parent is the current hard-fork root **or** the proposed major exceeds `succ (pvMajor current)`, compare against the **current** protocol version. The second clause means a chain can never reach `current+2` while `current` is in force, whatever its parent says."
- **Replacement (Test vector)**: "current PV `(10,0)`. HFI₁ → `(10,1)`, parent `SNothing` → accepted. HFI₂ → `(11,0)`, parent HFI₁ → accepted (compares against HFI₁'s `(10,1)`). HFI₃ → `(12,0)`, parent HFI₂ → `ProposalCantFollow (SJust HFI₂) (Mismatch (12,0) (10,0))` — compared against the *current* PV because `12 > succ 10`. Also HFI₄ → `(11,0)`, parent `SNothing` → accepted; HFI₅ → `(12,0)`, parent HFI₄ → rejected the same way."

### GOV-50 — Dijkstra `ppuWellFormed` differs
- **Catalogue says**: "Applies to: Conway; PV-gated clauses at PV9 and PV11" (silent on Dijkstra).
- **Actually**: Dijkstra's instance (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:895-912`) ignores the PV (`_pv`), always applies the `coinsPerUTxOByte` and `nOpt` clauses, and adds `isValid (/= EpochInterval 0) ppuEMaxL` (`:912`), which Conway does not check. The Conway clause list is confirmed exact (`PParams.hs:936-955`).
- **Replacement (Applies to)**: "Conway (PV-gated clauses at PV9 and PV11); Dijkstra applies all clauses unconditionally and additionally rejects `eMax ↦ EpochInterval 0` (`Dijkstra/PParams.hs:895-912`)."

### GOV-53 — "verbatim" is true for RATIFY/ENACT but not for EPOCH
- **Catalogue says**: "Dijkstra reuses Conway `RATIFY`/`ENACT` verbatim".
- **Actually**: true for `RATIFY`/`ENACT`/`HARDFORK`/`CERTS`/`DELEG` (`Dijkstra/Era.hs:234,216,288,236,246`), and `GOV`, `SUBGOV`, `GOVCERT` reuse the Conway transitions (`Dijkstra/Rules/Gov.hs:220`, `SubGov.hs:86`, `GovCert.hs:116`). But `EPOCH` is Dijkstra's own with the SNAP reorder (see GOV-46). `GovState DijkstraEra = ConwayGovState` (`Dijkstra/Governance.hs:28-29`). The sub-transaction `GovEnv` claim is confirmed (`Dijkstra/Rules/SubLedger.hs:277-297`). Golden: the Dijkstra testlib has no Gov/SubGov spec (`eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/` = CertSpec, EntitiesSpec, LedgerSpec, PoolSpec, SnapSpec, UtxoSpec, UtxowSpec) and no nested-proposal test.
- **Replacement (Behaviour, first sentence)**: "`RATIFY`, `ENACT`, `HARDFORK`, `CERTS`, `DELEG` are the Conway rules; `GOV`/`SUBGOV`/`GOVCERT` are Dijkstra wrappers around the Conway transitions; **`EPOCH` is Dijkstra's own** (`Dijkstra/Era.hs:214`) and differs in ordering — see GOV-46."
- **Replacement (Existing golden data)**: "NONE — the Dijkstra testlib has no Gov/SubGov ImpSpec."

---

## Refutations

### GOV-22 — "a vote cast in the final legal epoch can never be counted" is false; delete or rewrite
- **Claim**: votes in epoch `p+L` enter the pulser with `reCurrentEpoch = p+L+1 > gasExpiresAfter`, "the action is expired in that pass and never ratified. Useful voting epochs are `p+1 … p+L−1`".
- **Proof it is wrong**: `ratifyTransition` evaluates `acceptedByEveryone` first and enacts on success (`Rules/Ratify.hs:337-352`); the expiry test `gasExpiresAfter < reCurrentEpoch` is reached only on the `else` branch (`:353-359`). Nothing filters expired actions out of the signal (`Governance/DRepPulser.hs:370-374` only reorders). ImpTest evidence: `RatifySpec.hs:1685-1707` — with `govActionLifetime = 2`, `c2` proposed in epoch `p` is enacted at the boundary entering `p+4`, i.e. in the pass where `reCurrentEpoch = p+3 > gasExpiresAfter = p+2`. A vote cast in epoch `p+L` is legal (`Rules/Gov.hs:360-362`, `curEpoch <= gasExpiresAfter`) and is counted in the pass `reCurrentEpoch = p+L+1`; if that pass accepts, the action is enacted entering `p+L+2`. Useful voting epochs are `p … p+L`, and the last epoch is as useful as any other.
- **Also**: the cited golden `GovSpec.hs:801` is "non-existent gov-actions"; the actual `VotingOnExpiredGovAction` test is `GovSpec.hs:790` "expired gov-actions", which is `disableInConformanceIt` (#923, `:788`).
- **What to keep** (fold into GOV-21 as an extra bullet): "Votes are legal iff `curEpoch <= gasExpiresAfter` (`Rules/Gov.hs:360-362`); a vote cast in epoch `p+L` is counted in the pass `reCurrentEpoch = p+L+1` and can enact the action entering `p+L+2`, because acceptance is tested before expiry (`Ratify.hs:337-359`). Vector: `L = 1`, propose in `p`, all bodies vote Yes in `p+1` → enacted entering `p+3`; a vote in `p+2` fails with `VotingOnExpiredGovAction [(voter, gaid)]`."

---

## Severity re-grades

Convention inferred from the catalogue: CONSENSUS-CRITICAL = state-transition/ratification outcome; VALIDITY = tx/block acceptance; INTEROP = serialisation/failure identity. Applying it consistently:

| ID | Current | Correct | Why |
|---|---|---|---|
| GOV-08 | VALIDITY | CONSENSUS-CRITICAL | Under-counting hot-key-shared votes changes the committee ratio (`Ratify.hs:157-162`) → wrong ratification outcome, which the finding itself states. |
| GOV-11 | VALIDITY | CONSENSUS-CRITICAL | Enacting `InfoAction` would alter the proposal set, refunds and `rsDelayed`; the "consequence" bullet already says "divergent proposal set". |
| GOV-04 | VALIDITY | CONSENSUS-CRITICAL (if kept) | It is a tally rule (`Ratify.hs:210-226`), same class as GOV-02. |
| GOV-36 | VALIDITY | CONSENSUS-CRITICAL | An off-by-one on committee expiry changes `activeCommitteeSize` and the ratio (`Internal.hs:472-479`, `Ratify.hs:152`). |
| GOV-37 | VALIDITY | CONSENSUS-CRITICAL | `CommitteeState` pruning drives the quorum denominator (`Epoch.hs:423-427`). |
| GOV-42 | VALIDITY | CONSENSUS-CRITICAL | DRep expiry feeds the DRep denominator (GOV-05); same class as GOV-40/41, which are CONSENSUS-CRITICAL. |
| GOV-56 | VALIDITY | CONSENSUS-CRITICAL | `%?` decides a ratio (`Ratify.hs:144,208,259`). |
| GOV-19 | INTEROP | CONSENSUS-CRITICAL | Its own consequence line says "chain divergence"; `GovActionId` identity is state, and the decode failure is block validity. |
| GOV-51 | INTEROP | VALIDITY | Tag 5/6 rejection and the tag-0/7 re-encoding decide block decodability and tx hashes — not merely node-to-client. |
| GOV-47 | CONSENSUS-CRITICAL | INTEROP (ledger-state conformance) | `nextEpochPParams govState0` equals `ensCurPParams` whenever a `ParameterChange`/`HardForkInitiation` was enacted and equals `curPParams` otherwise (`Governance.hs:315-323`, `Epoch.hs:327`); the resulting state is identical to assigning `ensCurPParams`. The `FuturePParams` thunk only matters for HFC forecasting. Keep, but do not rank above tally rules. |
| GOV-22 | CONSENSUS-CRITICAL | — | Refuted. |

---

## Duplicates

- **GOV-04 ⊂ GOV-02**: both reduce to "fold over `individualPoolStake`, look votes up per pool" (`Ratify.hs:210-226`). Keep GOV-02; add one sentence: "a `Yes` from a pool absent from the snapshot map contributes nothing, and `addToPoolDistr` likewise ignores deposits from credentials delegated to such pools (`DRepPulser.hs:220-227`)". GOV-04's example "(or one that was reaped)" is also imprecise: in Conway a pool reaped at the boundary entering `e` is still in that boundary's mark (SNAP before POOLREAP, `Epoch.hs:289-294`); in Dijkstra it is not (`Dijkstra/Rules/Epoch.hs:166-168,231-237`).
- **GOV-11 ⊂ GOV-12**: GOV-11 is the `InfoAction` row of GOV-12's table plus the `ENACT` no-op (`Enact.hs:116`). Keep GOV-12; move GOV-11's vector (never enacted; refunded entering `p+3` with `L = 1`) into GOV-12.
- **Near-duplicates to keep**: GOV-36 restates the `>`/`<=` boundary already in GOV-07(c) and GOV-09, but its `maxTermLength = 0` vector is unique — keep, with the re-grade above. GOV-56 restates `%?` already quoted in GOV-02; keep as the single place the definition is cited.

---

## Vector quality

| ID | Problem | Improved vector |
|---|---|---|
| GOV-01 | "`InfoAction`-free `ParameterChange`" is meaningless; an SPO-gated change would need SPO votes. | "PV≥10, `ParameterChange` touching only `drepDeposit` (no SecurityGroup field, so SPOs auto-accept — `Internal.hs:391-394`). Epoch `p`: submit. Epoch `p+1`: DRep + all CC vote Yes. Expected: not enacted entering `p+2`; enacted entering `p+3`. Same votes in epoch `p` → enacted entering `p+2`." |
| GOV-04 | Vector is not discriminating: a vote cast in `p+1` is in a later pulser regardless (GOV-01), and a newly registered pool with delegators *is* in the next mark. | Unit vector on `spoAcceptedRatio`: `reStakePoolDistr = {P1 ↦ 100}`, `pdTotalActiveStake = 100`, `gasStakePoolVotes = {P1 ↦ VoteNo, P2 ↦ VoteYes}` (P2 absent from the map), `HardForkInitiation`. Expected ratio `0 %? 100 = 0`. |
| GOV-06 | "`InfoAction`-shaped action" — fine for the pure ratio (DRepRatifySpec passes `InfoAction`), confusing for an ImpTest because `InfoAction` has no threshold. | State explicitly: "computed with `dRepAcceptedRatio`; for an end-to-end check use `TreasuryWithdrawals` with `dvtTreasuryWithdrawal = 1/2`". |
| GOV-07 | Silent on `committeeMinSize`; with 3 members and one resigned, `minSize ≥ 3` yields `NoVotingThreshold` and rejects for a different reason. | Add "`committeeMinSize ≤ 2` (else `Internal.hs:466-470` returns `NoVotingThreshold`)". |
| GOV-10 | `NoConfidence` cannot be proposed at PV9. | Add "PV≥10". |
| GOV-12 | Same. | Add "PV≥10". |
| GOV-13 | Fine, but the `SJust` assertion has no golden test (see correction). | Assert `cgsCommittee == SJust (Committee mempty (1 %! 2))` directly on `NewEpochState`; then `TreasuryWithdrawals` with `committeeMinSize = 0` is rejected via ratio `0 %? 0 = 0 < 1/2`, and with `committeeMinSize ≥ 1` via `NoVotingThreshold`. |
| GOV-19 | Wrong (see correction). | Replaced above. |
| GOV-22 | Refuted. | Replaced above (in GOV-21). |
| GOV-23 | `c3` needs `govActionLifetime ≥ 3` or it expires in pass `p+3` (as GOV-24's `L = 2` vector shows). | Add "`govActionLifetime ≥ 3`". |
| GOV-25 (vector 1) | `NoConfidence`/`UpdateCommittee` cannot be proposed at PV9. | Add "PV≥10". |
| GOV-26 | Wrong (U is pruned as a sibling). | Replaced above. |
| GOV-35 | Silent on lifetime; the proposal sits on the else-branch for passes `e+1..e+6` and expires there if `L ≤ 5`. | Add "`govActionLifetime ≥ 6`; enacted entering `e+8` (pass `e+7`)". The ImpTest (`RatifySpec.hs:1773-1810`) uses exactly `M + 7`. |
| GOV-36 | "the three ImpTests parameterise …" is not a vector. | "`committeeMaxTermLength = 0`, PV≥10. Epoch `e`: `UpdateCommittee` adding `c` with expiry `e+1` (the only value that passes both `ExpirationEpochTooSmall`, `Gov.hs:555`, and `validCommitteeTerm` at pass `e+1`, `Ratify.hs:381`); DRep+SPO vote Yes. Expected: `c` is a member from the boundary entering `e+2`, already expired (`e+2 > e+1`); a `HardForkInitiation` that only `c` votes Yes on has `isCommitteeAccepted == False`." (`RatifySpec.hs:1852-1919`). |
| GOV-46 | "reflects the move from the boundary entering `e+1`" — no numbers. | "Pool P has 100 ada delegated at the end of epoch `e−1`; 1,000,000 ada is delegated to P during epoch `e`. Expected: `getSpoVotingStake P` during `e+1` = 1,000,100 ada; `getLeaderElectionStake P` during `e+1` = 100 ada; during `e+2` = 1,000,100 ada." |
| GOV-47 | "`futurePParams` reports no update" — unspecified constructor. | "After enacting only `NewConstitution`: `cgsFuturePParams` forces to `PotentialPParamsUpdate Nothing` / `NoPParamsUpdate` after `solidifyNextEpochPParams`, and `nextEpochPParams == curPParams`." |
| GOV-48 | Wrong (see correction). | Replaced above. |
| GOV-53 | Fine. | — |

---

## Missing golden data

- **GOV-13**: `EnactSpec.hs:606-625` does not assert the `SJust` committee (see correction). NONE for that half.
- **GOV-22**: `GovSpec.hs:801` is "non-existent gov-actions"; the `VotingOnExpiredGovAction` test is `GovSpec.hs:790` "expired gov-actions" (`disableInConformanceIt`, #923).
- **GOV-26**: `GovSpec.hs:922-981` are submission-time tests, not ratify-time `prevActionAsExpected`. No ImpTest isolates the ratify-time parent check.
- **GOV-38**: four tests, not three (`GovCertSpec.hs:196,210,229,246`).
- **GOV-40**: `EpochSpec.hs:184-281` → `:241-338`, `disableInConformanceIt` (#926).
- **GOV-41**: second test at `EpochSpec.hs:190`, outside the cited `147-181`.
- **GOV-45**: `RatifySpec.hs:815` inside the cited range is `disableInConformanceIt` (#926).
- **GOV-48**: `GovSpec.hs:164-179` → `:164-173` (cosmetic).
- **GOV-53**: "check the Dijkstra testlib" → NONE; no Gov/SubGov spec exists there.
- **Cross-cutting note 5**: "Four ImpTests in scope are marked `disableInConformanceIt` against … #923 and #926 (GOV-24, GOV-41)" → nine in scope: `EpochSpec.hs:151,190` (#923), `:241` (#926), `RatifySpec.hs:815` (#926), `:1685,1712` (#923), `GovSpec.hs:603,790,835` (#923). #926 attaches to GOV-40/42/45's golden tests, not GOV-41.
- Everything else cited exists at (or within a few lines of) the stated location: `RatifySpec.hs:52,75,177,197,351,384,601,667,708,764,948,1284,1338,1362,1611,1685,1712,1758,1829-1973`; `EnactSpec.hs:67,108,130,140,274,409,445,477,558,607,626`; `EpochSpec.hs:63,85,498`; `GovSpec.hs:91,100,120,139,164-173,181,231,245,262,474,688,776,801,809,823,958,983,1063,1108,1310`; `GovCertSpec.hs:80,98`; `DRepRatifySpec.hs:66,112-157,161,171`; `SPORatifySpec.hs:58,109`; `CommitteeRatifySpec.hs:81,113,122`; `GovActionReorderSpec.hs:30`; `DelegSpec.hs:94-130`; `CertsSpec.hs:49-129`; `LedgerSpec.hs:97,129`; `SnapSpec.hs:38` helpers; `Proposals.hs`, `BinarySpec.hs`, Dijkstra `Binary/`; `/nix/store/yzqj6sgyalax2cph19cz05nzmw5jv7s1-source-repository-package/cardano-slotting/src/Cardano/Slotting/Slot.hs:136-141`; `eras/conway/impl/CHANGELOG.md:15` (1.24.0.0) and `:93` (`ZeroTreasuryWithdrawals` permanent).

---

## Gaps

1. **Dijkstra `EPOCH` ordering** — `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs:166-241`: POOLREAP → ratify/enact → refunds/withdrawals → HARDFORK → SNAP → pulser (Conway: SNAP → POOLREAP → …, `Conway/Rules/Epoch.hs:289-297`). Risk: SPO voting weights differ by refunded proposal/pool deposits and enacted withdrawals; reaped pools leave the mark one epoch earlier; the `HARDFORK` state fix-ups (below) are visible to the snapshot in Dijkstra but not in Conway. Golden: Conway `Imp/SnapSpec.hs:187-234`, Dijkstra `Imp/SnapSpec.hs:31-84`.
2. **`HARDFORK` rule** — `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/HardFork.hs:70-105`: fires only when the protocol version changes at the boundary (`Epoch.hs:371-375`). At major 10 it drops every account's DRep delegation to a non-existent DRep and rebuilds all `drepDelegs` from the accounts map (`:82-105`); at major 11 it populates `psVRFKeyHashes` (`:107-125`). Risk: DRep distribution and `UnRegDRep` cleanup (GOV-39) diverge from the 9→10 boundary onward.
3. **PV9 delegation to unregistered DReps and the #4772 reverse-delegation bug** — `Rules/Deleg.hs:223-229` (`DelegateeDRepNotRegisteredDELEG` skipped in bootstrap) and `:291,301,335-380` (`processDelegationInternal` keeps the old DRep's `drepDelegs` entry when re-delegating at `pvMajor < 10`). Risk: `drepDelegs` sets, hence which accounts `UnRegDRep` clears, differ at PV9; the dangling delegations are what gap 2 repairs.
4. **`ConwayWdrlNotDelegatedToDRep`** — `Rules/Ledger.hs:389-396`: post-bootstrap, a withdrawal from a key-hash account with no DRep delegation is rejected, evaluated on the pre-CERTS `CertState`. Golden `Imp/LedgerSpec.hs:97,129`, `Imp/CertsSpec.hs:62,89`. Risk: block validity from PV10.
5. **`DisallowedVoters`** — `Rules/Gov.hs:364-376,608` with `Internal.hs:344-360,408-424,481-491`: a vote by a body that is `NoVotingAllowed` for the action (CC on `NoConfidence`/`UpdateCommittee`; SPO on `NewConstitution`, `TreasuryWithdrawals`, non-security `ParameterChange`) is a *transaction* failure, not an ignored vote. Note `isCommitteeVotingAllowed` passes `committee = SNothing` and `def` PParams, so it is independent of committee size. Golden `Imp/GovSpec.hs:809,823,831`. GOV-12 only describes the ratify side.
6. **Network-id checks on proposals** — `Rules/Gov.hs:532-544`: `ProposalProcedureNetworkIdMismatch` (return address) and `TreasuryWithdrawalsNetworkIdMismatch` (every withdrawal address). Golden `Imp/GovSpec.hs:1029,1085`. Risk: block validity.
7. **Empty governance fields are decode errors** — `Conway/TxBody.hs:242-253`: keys 19 (`voting_procedures`) and 20 (`proposal_procedures`) must be non-empty. Risk: block decodability.
8. **Thresholds and PParams used mid-pass are the evolving `ensCurPParams`** — `Internal.hs:370,442,501` and `Ratify.hs:175` (`ensProtVerL`), `:338` (`validCommitteeTerm` uses `ensCurPParams`). A `ParameterChange` enacted at priority 4 changes `pvt*`/`dvt*`/`committeeMinSize`/`committeeMaxTermLength` for later actions in the *same* pass (later `ParameterChange`s, `TreasuryWithdrawals`). GOV-25 notes the evolving `EnactState` but not this consequence; `RatifySpec.hs:424-666` only tests the cross-epoch case. Risk: wrong same-pass outcome.
9. **`ConwayTreasuryValueMismatch`** — `Rules/Ledger.hs:380,458-470`: `currentTreasuryValue` in the tx body must equal the live treasury. Risk: block validity (in scope: `Rules/Ledger`).
10. **`pdTotalActiveStake` is never zero** — `libs/cardano-ledger-core/src/Cardano/Ledger/State/Stake.hs:157-159` (`nonZeroOr 1`) and `SnapShots.hs:296-301`; pools with `spssNumDelegators == 0` are dropped from the map (`SnapShots.hs:475`). Add to GOV-02: the SPO `%?` zero case arises only when `abstainStake == total`.
11. **Predicate ordering for failure identity** — `Rules/Gov.hs:604-608`: `VotersDoNotExist` → `GovActionsDoNotExist` → `DisallowedVotesDuringBootstrap` → `VotingOnExpiredGovAction` → `DisallowedVoters`, all after per-proposal checks (`:483-566`) and after `UnelectedCommitteeVoters` (`:478-481`). Risk: INTEROP (which failure a conformance harness sees first).
12. **Plutus V3 bootstrap context** — `Conway/TxInfo.hs:596-610`: deposit/refund fields of `RegDepositTxCert`/`UnRegDepositTxCert` are `Nothing` at PV9. Outside governance proper but part of the bootstrap-gate inventory GOV-16 claims to be complete.
