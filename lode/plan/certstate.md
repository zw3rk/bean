---
type: Plan
title: "Authoritative live CertState — the delegation/pool/deposit/governance state (HE-B2)"
---

# Authoritative live CertState (HE-B2)

The sub-plan promoted from [honest-enforcing-node.md](honest-enforcing-node.md) HE-B2 — the **XL**
long pole of honest phase-1 enforcement. Several deferred phase-1 rules (HE-B3 governance vote
semantics, HE-B4 pool-registration conservation) and the `ProposalDepositIncorrect` carve-out
(HE-B1) all wait on the same thing: **bean does not yet maintain the Conway certificate/governance
state authoritatively across the followed chain**, so it cannot answer "does this stake credential
exist?", "what is this pool's deposit?", "is this DRep registered?", "does this gov action exist?".

> **Why XL.** This is a second on-chain state machine beside the UTxO — folded from every block,
> deposit-accounted to the lovelace, rolled back precisely on a reorg, and snapshotted (mark → set →
> go) for the epoch boundary. It must be **byte-exact vs cardano-node** (a wrong deposit or a missed
> dereg is a consensus divergence), so it is staged and oracle-cross-checked, not landed in one go.

---

## 1. What state (the Conway `CertState` + `GovState`)

Mirrors `cardano-ledger` `ConwayCertState` (`Cardano.Ledger.Conway.State`):

- **`PState`** (pools): registered pools (params + VRF + reward account), each pool's **deposit**,
  scheduled retirements (`poolId → retireEpoch`).
- **`DState`** (delegations): registered stake credentials, each with its **key deposit**, its pool
  delegation (`cred → poolId`), its DRep vote-delegation (`cred → DRep`), and the reward balance.
- **`VState`** (governance certs): registered DReps (+ deposit, + anchor, + expiry), the constitutional
  committee (members → hot key / resigned), DRep activity.
- **`GovState`** (gov actions): tabled proposals (already partially tracked by `GovernanceTracker`),
  the enacted/expired sets, the `prevGovActionId` chain per purpose, the committee/constitution.

Most cert *decoding* already exists (`Cert`, `Certificates`, `DelegationCerts`,
`StakeDelegationCerts`, `VoteDelegationState`; `GovernanceTracker`/`GovState` for proposals/votes).
What is missing is the **maintained, deposit-accounting, reorg-able fold** that ties them together.

---

## 2. What it unlocks (the consumers)

| Consumer | Needs | Plan step |
|---|---|---|
| **Pool-reg conservation** (HE-B4) | the pool **deposit** (refunded on re-registration; paid on first) | requires PState deposits |
| **Stake-cred conservation** | the key **deposit** on (de)registration | requires DState deposits |
| **DisallowedVoters / VotersDoNotExist** (HE-B3) | registered DRep / committee / pool sets | requires VState |
| **GovActionsDoNotExist / VotingOnExpiredGovAction / InvalidPrevGovActionId** (HE-B3) | the gov-action table + prev-action chain | extends GovState |
| **ProposalDepositIncorrect** without the carve-out (HE-B1) | the live `govActionDeposit` per epoch | gov pparam enactment (HE-B1) + GovState |
| **Reward correctness / σ** | already via `LedgerStateTracker` (`nesRu`/`nesPd`) | done; CertState makes deposits exact |

---

## 3. Hard problems

1. **Deposit accounting to the lovelace.** Conway refunds the *recorded* deposit (what was paid),
   not the current pparam — so each registered credential/pool/DRep must store the deposit it paid.
   Conservation (HE-B4 + stake-cred) reads these. A wrong stored deposit is a silent divergence.
2. **Reorg rollback.** Like `GovernanceTracker`/`LedgerStateTracker`, CertState is immutable values
   with a bounded per-block checkpoint history (≥ k); a `rollbackTo(point)` restores the exact
   checkpoint. The cert fold must be **idempotent per point** (the follow loop re-delivers blocks —
   the same guard as the nonce double-fold, [[g1-eta-wrong-live-boundary]]).
3. **Mark → set → go.** Stake/deleg snapshots are ~2-epoch-delayed for leader election; the existing
   `LedgerState` already does the pool-distribution rotation — CertState reuses that pipeline.
4. **Ordering within a block.** Certs apply in order; a reg-then-deleg in one tx must see the reg.
5. **Phase-2-failed txs.** An `is_valid=false` tx applies only collateral — its certs do **not** apply.

---

## 4. Staged implementation (each independently shippable + oracle-cross-checked)

- **B2.1 — immutable `CertState` skeleton + fold.** A record holding the core maps (registered
  stake creds + deposits, `cred → poolId` delegations, registered pools + deposits, registered
  DReps) with `applyCert`/`applyBlock` producing a new value, and a no-op for `is_valid=false`. A
  unit test folds a sequence of certs and asserts the resulting maps + deposits. *(This step is
  landed as the initial skeleton — see `CertState.java`/`CertStateTest`.)*
- **B2.2 — wire decoding.** Fold the existing `Certificates`/`Cert` decode output into B2.1 for all
  17 Conway cert tags (audited in [[phase1-reg-drep-cert-witness-gap]]): stake reg/unreg/deleg,
  pool reg/retire, DRep reg/unreg/update, committee hot-key/resign, the combined reg+deleg certs.
- **B2.3 — deposits exact.** Record the paid deposit per credential/pool/DRep; expose refund amounts.
- **B2.4 — reorg + checkpoints.** Per-block checkpoint history + `rollbackTo`; idempotency guard.
- **B2.5 — `BlockSink` + FullNodeMain wiring.** A `CertStateTracker implements BlockSink` maintained
  on the follow thread beside `LedgerStateTracker`/`GovernanceTracker`.
- **B2.6 — oracle cross-check (the gate).** `CertStateCrossCheckIT`: from a Mithril snapshot, follow
  to a target slot and compare bean's CertState to a stock cardano-node's `query stake-distribution`
  / `query pool-state` / `query gov-state` / `query drep-state` — byte-exact (the
  `LedgerStateCrossCheckIT` methodology, [[g1c-rewards-nesbcur-seed-fix]]).
- **B2.7 — VState/GovState extension.** DRep/committee registration + the gov-action table +
  prev-action chain, extending `GovState`/`GovernanceTracker`.

Then HE-B3 (gov-state checks) and HE-B4 (pool-reg conservation) consume it; HE-E4 closes the
trust-point register.

---

## 5. Definition of done

- [ ] CertState folds all 17 cert tags + DRep/committee/gov-action, deposit-exact.
- [ ] Reorg-rollback + idempotency; `is_valid=false` applies no certs.
- [ ] `CertStateCrossCheckIT` byte-exact vs cardano-node over a multi-epoch follow incl. a boundary.
- [ ] HE-B3 / HE-B4 enabled on top; their reject vectors (HE-D3) green.

*Refs:* [honest-enforcing-node.md](honest-enforcing-node.md) (HE-B2/B3/B4) · `Cert.java` ·
`Certificates.java` · `DelegationCerts.java` · `GovernanceTracker.java` · `LedgerStateTracker.java`
(the reward/pool-distribution pipeline to reuse) · upstream `Cardano.Ledger.Conway.State`.
