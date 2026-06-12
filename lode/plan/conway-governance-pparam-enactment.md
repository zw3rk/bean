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

1. **Decode governance** — replace the `skipValue()`s: parse `proposal_procedures`
   (incl. `ParameterChange`, `HardForkInitiation`, with `gov_action_id`/prev linkage,
   deposit, anchor) and `voting_procedures` (voter → govActionId → Yes/No/Abstain) into
   typed records. Positive + negative golden tests from upstream Conway CDDL vectors.
   *(Pure, low-risk foundation.)*
2. **Gov state** — a tabled-actions store updated as blocks apply: add proposals, record
   votes, drop on expiry/enactment. Track the enactment chain (`prevGovActionId`).
3. **DRep stake distribution** — extend stake tracking to retain vote-delegation
   (stake → DRep), producing a DRep stake map at the epoch snapshot (mirrors the
   existing SPO stake snapshot).
4. **Tally + thresholds** — at the epoch boundary, tally DRep + SPO + CC votes for each
   action against the thresholds from the *current* pparams; apply Conway ratification
   rules (quorum, expiry, one-HFI-per-epoch, ordering/delay).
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
