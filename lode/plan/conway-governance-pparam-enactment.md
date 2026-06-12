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

> **Progress (2026-06-12).** Increments 1–3 **done**; increment 4 (tally) has all three
> accepted-ratios done — remaining: per-action threshold selection (4d), then 5 + 6.
> All on `master` in the `greedy-enchanting-shamir` worktree (local), each red→green→
> commit; `:ledger-conway:test` 180/0. Commits: 1 `64afd8b`, 2 `e5d0e24`, 3a `21abc06`,
> 3b `5e4ccc1`, 3c `b338393`, 4a `afc3d42`, 4b `e1a9902`, 4c `21cfda6`. Nothing is wired
> into the live follow path yet (deliberate — wiring lands with increment 6; the soak is
> the end-to-end gate).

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
4. **Tally + thresholds** — `VoteTally` (ported verbatim from `Conway/Rules/Ratify.hs`):
   `dRepAcceptedRatio` ✓ (4a), `spoAcceptedRatio` ✓ (4b), `committeeAcceptedRatio` ✓ (4c),
   `accepts(ratio, threshold)` ✓. **Remaining (4d):** per-action threshold *selection*
   (`votingDRepThreshold`/`votingStakePoolThreshold`/`votingCommitteeThreshold` from the
   current pparams — which of the ~10 thresholds each gov-action type uses, incl. the
   no-vote / always-accept arms), then the Conway ratification rules (quorum, expiry,
   one-HFI-per-epoch, ordering/delay).
5. **ENACT** — apply ratified `ParameterChange` to the pparams and `HardForkInitiation`
   to the protocol version, at the boundary, in spec order.
6. **Serve live pparams** — `NodeQueryState` returns the *enacted* pparams (re-encoded)
   rather than the static snapshot blob; `protocolVersion` reflects the chain.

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
