---
type: Plan
title: "Plan — live protocol parameters via Conway governance enactment (the \"(3)\" fix)"
---

# Plan — live protocol parameters via Conway governance enactment (the "(3)" fix)

> **Goal.** Make bean's served protocol parameters (and `protocolVersion`) **follow the
> chain** instead of being frozen at the bootstrap snapshot — so that across a hard
> fork (and any pparam-changing governance enactment) bean stays byte-for-byte with a
> stock node. This is the "proper" fix for the static-pparams gap the van Rossem
> cross-fork soak targets ([preprod-vanrossem-fork-soak](../runbooks/preprod-vanrossem-fork-soak.md)).
>
> **Status:** IMPLEMENTED (2026-06-12). Governance enactment is built and wired into
> `FullNodeMain` (`GovernanceTracker`, `ProtocolVersionEnactor`, `GovernanceEnactor`,
> `GovernanceEnactment`/`Enact`). The end-to-end gate was met: the van-Rossem 293→294
> cross-fork soak on darwin-1 showed bean's served pparams byte-identical to the oracle
> across the boundary (see [increment-6-handoff](increment-6-handoff.md)). The §1–§2
> "bean has *no* governance machinery / no enactment path" framing below is the
> original design-time motivation, now historical. Residual: precise undo under deep
> reorgs (the soak's forward catch-up doesn't exercise it).

## 1. Why bean needs it

`SnapshotNodeQueryState.rawPParams` is set **once** at bootstrap from the snapshot and
never updated; bean has no enactment path. From a pre-fork (PV10) snapshot it therefore
serves `protocolVersion [10,0]` + the pre-fork cost model forever, diverging from a
PV11 node right after the boundary. The divergence is general — bean goes stale across
*any* enacted `ParameterChange`, not only a fork. There is **no correct shortcut**: the
enacted pparams are derived ledger state, knowable only by (a) re-deriving them via
governance enactment [this plan], or (b) re-reading a fresh ledger snapshot (operational
stopgap). `protocolVersion` alone is header-derivable (cheap, partial), but the cost
model and other values are not — so a clean cross-fork pparams match requires the full
pipeline.

## 2. What bean has vs needs

| Needed for enactment | bean today |
|---|---|
| Decode `proposal_procedures` (tx key 20) + `voting_procedures` (key 19) | **skipped** (`ConwayTx` `case 19/20 -> skipValue()`) |
| Track tabled governance actions + their votes + lifecycle (expiry, prev-action linkage) | **none** |
| **SPO** stake distribution | ✓ (rewards/`StakeSnapshot`) — reusable |
| **DRep** stake distribution (vote delegations) | **none** (`StakeAccount`: DRep-delegation not retained) |
| Constitutional Committee state | **none** |
| Vote tally vs thresholds (`dRepVotingThresholds`/`poolVotingThresholds`/CC) | **none** |
| RATIFY (which actions pass) + ENACT (apply pparam/PV change at the boundary) | **none** |
| Serve the *current* enacted pparams over N2C | serves the static snapshot blob |

## 3. Staged increments (each TDD'd, independently mergeable)

> **Progress (2026-06-12).** Increments **1–5 done** — the entire pure governance
> enactment engine (decode → accumulate → DRep stake distribution → tally → threshold
> selection → `acceptedByEveryone` → RATIFY fold → ENACT) is implemented, each rule ported
> *verbatim* from upstream and TDD'd. **Only increment 6 (live wiring) remains.** All on
> `master` in the `greedy-enchanting-shamir` worktree (local), each red→green→commit;
> `:ledger-conway:test` **212/0**. Commits: 1 `64afd8b`, 2 `e5d0e24`, 3a `21abc06`, 3b
> `5e4ccc1`, 3c `b338393`, 4a `afc3d42`, 4b `e1a9902`, 4c `21cfda6`, 4d-i `6fe81f8`
> (`PParamGroups`), 4d-ii `b3eb55d` (`RatifyThresholds`), 5/accept `277a591` (`Ratify`),
> 5/ENACT `e032a2e` (`Enact`), 5/guards `377ff81` (`RatifyRules`), 5/fold `7a6c542`
> (`RatifyLoop`). Nothing is wired into the live follow path yet (deliberate — the engine
> is pure + unit-verified; wiring is increment 6, gated end-to-end by the soak).

1. **Decode governance** ✓ — `Governance.java`: `proposal_procedures`
   (`ParameterChange`/`HardForkInitiation` rich, with `gov_action_id`/prev linkage,
   deposit, anchor) + `voting_procedures` (voter → govActionId → Yes/No/Abstain). +/-
   tests to the upstream Conway CDDL.
2. **Gov state** ✓ — `GovState` folds each tx's `TxGovernance` (`Governance.fromTxBody`):
   tables proposals under `(txId, index)`, records votes (latest-per-voter wins).
   Expiry/enactment drop + `prevGovActionId` chaining land with 4d/5.
3. **DRep stake distribution** ✓ — `DelegationCerts` decodes the vote-delegation +
   DRep-lifecycle certs (3a); `VoteDelegationState` accumulates staker→DRep + the
   registered set (3b); `DRepStakeDistribution.from` weights by injected stake, excluding
   unregistered DReps, aggregating the abstain/no-confidence pseudo-DReps (3c) — per
   upstream `computeDRepDistr`.
4. **Tally + thresholds** ✓ — `VoteTally` (verbatim from `Conway/Rules/Ratify.hs`):
   `dRepAcceptedRatio` (4a), `spoAcceptedRatio` + `defaultStakePoolVote` (4b),
   `committeeAcceptedRatio` (4c). **4d:** `PParamGroups` classifies which DRep groups +
   Security a `protocol_param_update` touches (4d-i, from the CDDL keys + `ConwayPParams`
   `THKD` group tags); `RatifyThresholds` does per-action threshold *selection* for all
   three bodies + the `VotingThreshold`/`accepts` semantics (4d-ii, from
   `votingDRepThresholdInternal`/`votingStakePoolThresholdInternal`/`votingCommitteeThresholdInternal`).
5. **RATIFY + ENACT** ✓ — `Ratify.acceptedByEveryone` (committee ∧ SPO ∧ DRep accept);
   `RatifyRules` (`delayingAction`, expiry, `prevActionAsExpected` + `GovRelation`);
   `Enact` applies a ratified `ParameterChange` (overlay the update map onto the served
   `PParams` positional array — idx 12 = non-updatable `protocolVersion`, so update keys
   16–33 map to idx key−3) and `HardForkInitiation` (set idx 12), byte-stable for
   unchanged fields; `RatifyLoop` is the epoch-boundary fold over ordered proposals
   (delay/expiry/prev-chain + evolving-pparams thresholds). All verbatim from
   `ratifyTransition`.
6. **Serve live pparams (live wiring).** Drive the engine from the chain at each epoch
   boundary and re-serve the enacted pparams. Worked the owner's five ordered steps:
   - **step 1 ✓** (`934231b`) — `BlockHeader` exposes `protocolMajor`/`protocolMinor`
     (header_body idx 9).
   - **step 2 ✓** (`374d68a`) — `SnapshotNodeQueryState.rawPParams` is `volatile` with an
     `enact(byte[])` updater.
   - **step 3 ✓** (`374d68a`) — `ProtocolVersionEnactor` (a `BlockSink` in `FullNodeMain`'s
     follow sink) enacts a followed header's protocol-version change into the served pparams
     via `Enact.applyHardFork`. **This alone makes the soak's `protocolVersion` cross-check
     pass across the fork, exactly, with no vote tally.**
   - **6a ✓** (`57e270e`) — `GovernanceTracker` folds each followed block's valid txs into
     the live `GovState` + `VoteDelegationState`.
   - **step 5 ✓** (`2bec344`) — `GovVotes` (project votes per body) + `GovernanceEnactment`
     (assemble `RatifyLoop.Proposal`s from `GovState` + inputs, run the fold, return enacted
     pparams). End-to-end tested: accumulated gov-state → ratified hard fork → bumped served
     PV. Thresholds via `RatifyThresholds.decode` (`c011e88`, served PParams idx 22/23).
   - **step 4 seed decoder ✓** (`cc5f7f0`) — `SnapshotGovStateLoader.decode` reads the
     snapshot's `ConwayGovState` into the seed: tabled proposals + their accumulated
     committee/DRep/pool votes (as a `GovState`), the committee (cold-cred members → term
     epoch + quorum), each proposal's expiry epoch, and the 4 `GovRelation` roots.
     **VERIFIED against the real PreProd e293 snapshot** (`/tmp/e293-state`) cross-checked vs
     `cardano-cli query gov-state`: 14 script-cred committee members, threshold 2/3, and the
     van Rossem `HardForkInitiation` to PV11 among the 2 tabled proposals (`GovStateProbeTest`,
     data-gated). Layouts confirmed empirically: `ConwayGovState` 7-array; `proposals =
     [roots(4×StrictMaybe GovActionId), omap(GovActionState array)]`; `GovActionState` 7-array
     `[gasId, ccVotes, drepVotes(cred=>vote), poolVotes(keyhash=>vote), procedure, proposedIn,
     expiresAfter]`; `committee = StrictMaybe[members{cred=>epoch}, threshold #6.30]`;
     `StrictMaybe = []`/`[x]`; `SnapshotLoader.rawConwayGovState` reaches it (UTxOState[3]).
   - **step 4/5 DONE** *(2026-06-12, `6faef01` + `e2bd3aa`)* — all real-data-verified vs the e293
     snapshot in `GovStateProbeTest`, and wired live:
     (i) **DRep stake + expiry, SPO stake, committee cold→hot** decoded via Path (A) — the pulser
     (`ConwayGovState` idx 6 → `PulsingSnapshot [psProposals, psDRepDistr, psDRepState, psPoolDistr]`)
     for the DRep distribution + expiry + per-pool stake (total = sum), and `CertState VState`
     `vsCommitteeState` for the committee cold→hot authorisations. SPO per-pool default vote = `NO`
     (exact for the HFI; reward-account derivation is a follow-up). `SnapshotGovStateLoader.buildInputs`
     assembles `GovernanceEnactment.Inputs`.
     (ii) **roots→GovRelation** — `SnapshotGovState.govRelation()`, **verified order `[pparams,
     hardFork, committee, constitution]`** (the earlier note had it reversed).
     (iii) **epoch trigger** — `node-app` `EpochSchedule` (per-network slot→epoch, snapshot
     self-checked) + `GovernanceEnactor` (a `BlockSink` firing once at the first boundary), wired in
     `FullNodeMain` with the `GovernanceTracker` now seeded from the snapshot's `ConwayGovState`. An
     end-to-end test ratifies the van Rossem HFI → PV 11 with the real distributions.
     (iv) **redeploy + soak** — the only step left, owner-gated on darwin-1 SSH; the definition of done.
   - **step 4/5 ORIGINAL PLAN (kept for context):**
     (i) **DRep stake distribution.** Easiest path (A): the pre-computed `psDRepDistr` lives in
     `cgsDRepPulsingState` (ConwayGovState idx 6). Probed shape: idx 6 = `[2: PulsingSnapshot,
     RatifyState]`; `PulsingSnapshot = [4: proposals(GovActionState array), {indefinite-map},
     {indefinite-map}, {indefinite-map}]` — `psDRepDistr` (drep `[0,b28]/[1,b28]/[2]/[3]` →
     coin) is one of the three indefinite maps; ground the `PulsingSnapshot` field order to pick
     it, decode into `DRepStakeDistribution`, cross-check vs `query drep-stake-distribution`
     (which shows `drep-alwaysAbstain`/`drep-alwaysNoConfidence` + per-keyHash amounts). Path
     (B): derive from the snapshot `CertState` (LedgerState[0]) `DState` stake→DRep
     vote-delegations + the existing stake snapshot via `DRepStakeDistribution.from`. The
     committee cold→hot authorizations + resignations (for the committee tally — votes are by
     hot cred) come from the `CertState` `VState`/`CommitteeState`; cross-check vs `query
     committee-state`. SPO stake bean already loads (`PoolDistribution`).
     (ii) **roots→purpose order** — map the 4 decoded roots to `RatifyRules.GovRelation`
     (committee/constitution/hardfork/pparams) per the upstream `GovRelation` field order.
     (iii) **epoch trigger** — at an epoch boundary (from the followed headers' epoch), seed
     `GovernanceTracker` from `SnapshotGovStateLoader` once at bootstrap, call
     `GovernanceEnactment.enactForEpoch(...)`, and feed `SnapshotNodeQueryState.enact`.
     (iv) **redeploy + soak** — rebuild bean with all of increment 6 on darwin-1, re-follow
     across the fork, cross-check the served pparams (incl. any cost-model `ParameterChange`)
     vs the oracle — the milestone's definition of done.

## 4. Verification

- **Per increment:** TDD + ported upstream conformance vectors (cardano-ledger
  governance test data is Apache-2.0).
- **End-to-end gate:** re-run the **van Rossem cross-fork soak** (the preprod runbook)
  — after this lands, the soak's pparams cross-check must *also* be zero-divergence
  across the 293→294 boundary (`protocolVersion [10,0]→[11,0]` + the enacted cost
  model), not just tip+utxo. That soak is the definition of done.
- **Oracle:** the stock cardano-node, as always.

## 5. Sizing + sequencing recommendation

This is a **substantial Conway-governance milestone** (DRep-stake tracking + the full
tally/ratify/enact engine). It should **not** block the van Rossem soak: run that soak
**now** (it answers the actual question — does the *core* follow the fork? — and pins
the exact pparam fields that diverge), then build this milestone incrementally, using
the soak as the end-to-end gate. i.e. effective order: **(a) snapshot ✓ → (b) soak now
→ (3) this milestone, soak-gated** — rather than blocking (b) on weeks of (3).

It is also reusable beyond van Rossem: the same engine is needed for the Conway→Dijkstra
era fork (M7) and for any future pparam governance — and it closes the standing
"`query protocol-parameters` reflects the bootstrap epoch" limitation.

## 6. HE-B1 recurring RATIFY — mechanism landed, monitor-only, soak-gated

The recurring-enactment **mechanism** is landed (honest-enforcing plan HE-B1) and runs
**monitor-only** on the live follow — it never applies pparams or removes the
`ProposalDepositIncorrect` carve-out, because enacting wrong pparams forks the node, so
the flip is gated on a cardano-node cross-check soak.

**What landed (tested, on master):**
- `CertState` now tracks **vote delegations** (stake credential → `DRep`), a staker→DRep
  source for the DRep-stake distribution (the live `VoteDelegationState` that
  `GovernanceTracker` maintains is the other).
- `LiveRatifyInputs.assemble(...)` builds the per-epoch `GovernanceEnactment.Inputs` from
  **live** state — the DRep-stake distribution (`DRepStakeDistribution.from` over the live
  vote-delegation map weighted by each staker's live active stake `utxoStakeOf +
  rewardBalanceOf`) and the live per-pool SPO stake — the recurring counterpart of the
  frozen `SnapshotGovStateLoader.buildInputs`.
- `RatifyMonitor` (a follow-loop `BlockSink`, wired in `FullNodeMain`/`composeFollowSink`)
  runs `GovernanceEnactment.enactForEpoch` **each epoch boundary** with those live inputs and
  **logs the candidate enacted pparams** (`🔬 RATIFY-monitor epoch E … candidate pparams <hex>`).

**Best-effort inputs the soak must verify (the remaining gaps):** the committee state's
cross-boundary evolution, the DRep-expiry predicate, the per-action expiry, the per-pool
SPO *default vote*, and which stake snapshot the per-pool distribution should use. These
are snapshot-seeded today (via `buildInputs`), so a candidate that hinges on them can
diverge from the node — which is exactly what the soak surfaces.

**Soak procedure (the flip gate):**
1. `make snapshot-mithril-client NETWORK=preview` — the full ImmutableDB (the oracle needs it).
2. `make oracle NETWORK=preview` — a stock cardano-node on that DB; `cardano-cli query
   protocol-parameters` at each epoch is the ground truth.
3. `make node NETWORK=preview` — bean follows; `RatifyMonitor` logs a candidate pparams blob
   each boundary.
4. At each boundary, diff bean's candidate pparams (the logged CBOR positional array) against
   the oracle's `query protocol-parameters` for that epoch. Preview's `govActionDeposit`
   change (1e11→1e9, ~epoch 1330) and the van Rossem `protocolVersion [10,0]→[11,0]` +
   cost-model enactment are the concrete checkpoints.

**The flip (only when the soak is zero-divergence for ≥ a few boundaries incl. a real pparam
change):** switch `RatifyMonitor` from log-only to apply (or feed `LiveRatifyInputs` into the
`GovernanceEnactor` enact path each boundary) **and** remove the `ProposalDepositIncorrect`
carve-out in `BlockValidator`. Until then the carve-out stays (monitor-only, never
false-rejecting) and the served pparams are "stale but correct" past `E+1`.
