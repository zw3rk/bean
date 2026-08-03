---
type: Plan
title: "Re-enabling the follow-path leader-stake check (#156) — monitor-then-enforce"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# Re-enabling the follow-path leader-stake check (#156)

`PeerHeaderValidator.ENFORCE_LEADERSHIP` is the Praos leader-stake threshold on **followed**
headers. It is currently disabled in production on two networks:

| network | flag | since | preceded by |
|---|---|---|---|
| mainnet (node-1) | `-Dcardano.bean.peer.leadership.off=true` | 2026-08-02T10:00:50Z | 9.5 d frozen at tip 193280643, rejecting slot 193280677 |
| preprod (darwin-2) | same | 2026-08-03T02:26:09Z | 8.9 d frozen at tip 129267184, rejecting slot 129267197 |

Turning it off cleared both instantly and permanently (mainnet closed 818 000 s of backlog in
8.6 h at ~26× realtime with exactly **one** rejection). A consensus safety control is therefore
off on two live networks, indefinitely. This plan is how it goes back on.

**Do not flip the default in code.** The flip is a deploy-time `-D` change, gated on evidence,
exactly as [phase-2-enforcement](phase-2-enforcement.md) gates the Plutus verdict and as the forge
partition-veto ships `off|monitor|enforce`. An unverified *enforced* leadership check bans every
peer on one canonical block — the failure this document exists to prevent.

## Precondition — the σ defect this was masking

σ-6: POOLREAP never cleared the delegations pointing at a reaped pool, inflating
`totalActiveStake` and lowering **every** pool's σ. Fixed in `LedgerState.clearDelegationsTo`;
mechanism, upstream citations and the regression are in
[sigma-drift-saga §σ-6](../research/consensus/sigma-drift-saga.md).

This plan does **not** assume σ-6 was the only cause of the August wedges. Establishing that is
Gate 1's whole purpose: the field evidence (both freezes, the kill-switch differential) proves the
failing sub-check was the leader threshold, but no `[hdr-diag]` line from mainnet or preprod was
ever captured — the kill-switch short-circuits the reject before the diagnostic can print.

## Gate 0 — offline, already met

- `Regression_156_poolreap_orphaned_delegation_sigma_total` red → green.
- `:ledger-conway:test :consensus:test :node-app:test` green with no existing test changed.

## Gate 1 — monitor, on the wedged evidence (the decisive observation)

The single observation that settles whether σ-6 was *the* cause:

1. Deploy the fix with the kill-switch **still on** (`peer.leadership.off=true`) plus
   `-Dcardano.bean.header.diag=true` and `-Dcardano.bean.freeze.perpool=true`.
2. Re-fold each network **through the wedge point** — mainnet slot 193280677, preprod
   slot 129267197 — from a snapshot before it. `[hdr-diag]` stays silent (leadership is not
   asserted), so the evidence is the σ side: `[freeze-perpool]` for the issuing pool at the mark
   that becomes epoch 645 / 303's `set`, and the frozen `totalActiveStake`.
3. Recompute the threshold offline for that pool at that σ against the header's `leaderValue`
   (the `Regression_114_…` arithmetic). **σ-6 is confirmed as the cause iff the pre-fix σ rejects
   and the post-fix σ admits.** If the post-fix σ still rejects, σ-6 was real but not sufficient —
   stop, and treat the remaining gap as a new σ-7 rather than flipping anything.
4. Independently: `-Dcardano.bean.stake.check=true` must report `σ UTxO-stake EXACT` across the
   window (this covers only σ's UTxO half — σ-6 is in the delegation set, so a green stake-check
   is necessary, not sufficient).

Gate 1 is **offline / replay work**; it needs no live-node change and no enforcement.

## Gate 2 — shadow enforce (monitor mode), live

`ENFORCE_LEADERSHIP` today is a boolean: it either rejects or does not compute the threshold at
all. There is no third state, so Gate 2 needs one small code change before it can run:

- Add `-Dcardano.bean.peer.leadership=off|monitor|enforce` (default `enforce`, with
  `peer.leadership.off=true` retained as the existing alias for `off`), mirroring
  `-Dcardano.bean.forge.partitionVeto`'s `off|monitor|enforce`.
- In `monitor`, `PeerHeaderValidator.verify` evaluates the threshold, **logs + counts a would-be
  reject** (slot, issuer, σ, η, the settled frontier, the snapshot phase — the fields the `DIAG`
  block already prints), and **admits the header anyway**.

Run `monitor` on preprod first, then mainnet. **Exit criterion: zero would-be rejects of a block
that the network subsequently adopts, across at least 3 consecutive epoch boundaries per network**
— boundaries are the load-bearing event for σ-6, so epochs, not hours, are the unit. Attribute
every would-be reject; a single unexplained one resets the count.

Cross-check the same window with the existing N2N adoption oracle: a would-be-rejected header that
the oracle reports as adopted is a false-reject by definition.

## Gate 3 — enforce, one network at a time

1. **preprod first** (a producer, but not the mainnet one). Flip to `enforce`; keep
   `header.diag=true` for the first two epochs. Watch the adopt-stuck watchdog and the follow tip
   age — the wedge signature is a frozen tip with peers connected and fetching nothing.
2. Hold **≥ 2 epochs** (10 days) clean on preprod before touching mainnet.
3. **mainnet last**, same procedure.
4. Leios / magic-164 stays on `off` until its own σ is verified from genesis (#114); nothing here
   changes that.

## Rollback

The kill-switch is the rollback: set `peer.leadership.off=true` (or `peer.leadership=off`) and
restart. It is read once at load, needs no rebuild, and has now twice been demonstrated to recover
a wedged follow immediately. Roll back on the *first* rejection of a header the network adopts —
do not wait to see whether it recurs.

## Non-goals

- Flipping the compiled default. The default already is enforce; the production change is removing
  a `-D`, and it must be evidence-gated per network, not code-gated.
- Touching the forge-side leadership check. This is the **follow** path only; the producer's own
  `isLeader` is a different consumer of the same σ and is unaffected by the kill-switch.
- The #149 σ-settled frontier. It bounds *when* leadership may be asserted and remains correct and
  orthogonal; σ-6 was inside the frontier (the settled `set`), which is why the frontier did not
  catch it.
