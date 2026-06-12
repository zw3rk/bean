# Plan — live protocol parameters via Conway governance enactment (the "(3)" fix)

> **Goal.** Make bean's served protocol parameters (and `protocolVersion`) **follow the
> chain** instead of being frozen at the bootstrap snapshot — so that across a hard
> fork (and any pparam-changing governance enactment) bean stays byte-for-byte with a
> stock node. This is the "proper" fix for the static-pparams gap the van Rossem
> cross-fork soak targets ([preprod-vanrossem-fork-soak](../runbooks/preprod-vanrossem-fork-soak.md)).
>
> **Status:** design. **This is a milestone, not a quick fix** — bean has *no*
> governance machinery today (see §2). It is consensus-critical, so it is built
> incrementally with TDD + conformance vectors, and the end-to-end gate is re-running
> the van Rossem soak and seeing pparams *also* match across the boundary.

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
   boundary and re-serve the enacted pparams. **6a done** (`57e270e`): `GovernanceTracker`
   — a `BlockSink` wired into `FullNodeMain`'s follow sink (via `CompositeBlockSink`) that
   folds each followed block's valid txs into the running `GovState` + `VoteDelegationState`
   (idempotent per point, synchronized, defensive — never stalls the follow loop; no precise
   rollback undo yet). **Remaining (6b–6e)** — bean must track, from the followed blocks +
   snapshot, the rest of the inputs the engine consumes:
   - **gov state** — fold `Governance.fromTxBody` over each followed block's txs into
     `GovState` (seed from the snapshot's `ConwayGovState` proposals); needs each
     proposal's `expiresAfter` epoch + the ratification order.
   - **vote-delegations + DRep set** — fold `DelegationCerts.fromTxBody` into
     `VoteDelegationState` (seed from the snapshot).
   - **DRep stake** — `DRepStakeDistribution.from(state, stakeOf)` where `stakeOf` is each
     stake credential's UTxO+rewards total at the epoch snapshot (bean has the UTxO; needs
     the by-stake-credential aggregation, mirroring the SPO `StakeSnapshot`).
   - **DRep expiry** — track `drepActivity` + each DRep's last-active epoch (the `isExpired`
     predicate). *New state subsystem.*
   - **committee state** — members, hot-cred status, terms, quorum, min-size (the
     `CommitteeStatus` + committee ratio + `committeeElected`/`healthy`). Seed from the
     snapshot's committee; fold `auth_committee_hot`/`resign_committee_cold`/`UpdateCommittee`.
     *New state subsystem — bean tracks none today.*
   - **voting thresholds** — decode `pool_voting_thresholds`/`drep_voting_thresholds` from
     the served `PParams` array (idx 22/23) for `RatifyLoop`'s `dvtOf`/`pvtOf`.
   - **`GovRelation` seed** — the per-purpose enacted-action-ids from the snapshot gov state.
   - **epoch trigger** — at each epoch transition run `RatifyLoop.ratify(...)`, replace the
     served pparams with `Outcome.pparams`, advance `GovState`/`GovRelation` (drop
     enacted+expired), and have `SnapshotNodeQueryState` serve the new bytes.
   The committee-state + DRep-expiry trackers are the substantial new pieces; the rest
   composes existing bean state with the (now complete) engine. This is consensus-critical
   integration — must be cross-checked against the oracle (the soak) before it is trusted.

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
