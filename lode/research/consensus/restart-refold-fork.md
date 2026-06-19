---
type: Research
title: "Restart \"stuck on a fork\": TWO distinct hazards (stale ChainDb vs #37 nonce-resumption)"
---

# Restart "stuck on a fork": TWO distinct hazards (stale ChainDb vs #37 nonce-resumption)

> Incident report, 2026-06-19, **corrected**. A cold restart of the live Preview producer wedged it
> on a minority fork. Initial analysis mis-attributed it to #37; the authoritative #37 A/B
> ([[nonce-resumption-bug]]) **inverts** that. There are **two separate restart hazards** — this
> session hit (1); (2) is the real #37 and is *latent* in the recovery snapshot.

## Symptom

The node folds from its snapshot, reaches a slot, then **bans every peer** offering the next canonical
block, and the tip **freezes**:

```
[multipeer] peer <p> connected; following from Point(slot=S, hash=…)
[multipeer] peer <p> BANNED — invalid/non-linking header at slot S+δ
… (repeats for every peer; `behind` grows without bound)
```

## Hazard 1 (what actually wedged us this session): a STALE ChainDb resume checkpoint

**Confirmed cause.** `db/preview` carried a stale resume checkpoint (from earlier stuck/restart
cycles) at slot 115081526. On restart the node loads the ledger from the snapshot but resumes the
*chain follow* from the stale checkpoint — so the **ledger is ahead of / diverged from the chain
tip**, and the next canonical header does not link → it bans every honest peer.

- **Proof:** restarting on `dl1333/ledger/115149360` **without** clearing `db/preview` wedged at
  **115081558** — exactly the stale checkpoint point (ledger 115149360 ≫ chain-resume 115081526),
  logging `REJECTED: input not found in UTxO` on submits (ledger-ahead-of-chain). Restarting the
  **same** snapshot **after** `mv db/preview aside` followed from 115149360 to the tip with **0 bans**.
- So the session's snapshot-1329 wedge (115135364) was **also** the stale db, **not** #37 — and indeed
  #37's A/B says snapshot-1329 produces the *correct* η (see Hazard 2). The earlier draft of this
  report wrongly blamed a "cross-epoch-boundary η re-fold"; that is superseded.

**Fix / recovery:** clear the stale ChainDb. `mv ~/bean/db/preview aside` and restart — the node
rebuilds a fresh ChainDb and follows from the snapshot point. (A proper fix: on load, if the resume
checkpoint is not consistent with / reachable from the snapshot's ledger point, discard it and resume
from the snapshot point — `FullNodeMain` already has alignment logic that should cover this; it did
not trigger here. Worth a regression: stale-checkpoint-ahead-of-ledger ⇒ resume from snapshot, not
the checkpoint.)

## Hazard 2 = the real #37: wrong η resuming from a snapshot taken PAST the candidate-freeze point

Per the authoritative A/B ([[nonce-resumption-bug]], `praos-nonce.md`):

- **snapshot-1329** (epoch 1329, *before* the freeze) → bean **self-accumulates** the candidate over
  1329→1330→1331 → **correct η** → crosses boundaries cleanly. ✅
- **dl1332** (ledger 115073967, *past* the 1332 candidate-freeze ~115050240) → bean **loads the frozen
  candidate** from the snapshot's `PraosState` → **wrong η_1332** → rejects the first canonical 1332
  block → bans. ❌

Boundary rule (source-verified, `praos-nonce.md`): `η_{e+1} = candidate ⭒ lastEpochBlockNonce`;
`lastEpochBlock' = lab`; `lab' = prevHeaderHash`. bean's `PraosNonces.applyBlock`/`tickEpoch` machinery
matches consensus, and `loadNonces` reads `epoch`(field 5) correctly (epoch-current blocks validate) —
so the divergence is specifically in the **loaded frozen `candidate`(4)/`lastEpochBlock`(8)** vs what a
self-accumulating fold produces. **Not yet root-caused to a line.**

### Source re-verification (2026-06-19) — #37 is likely a MISATTRIBUTION, not a nonce bug

A line-by-line cross-check against `ouroboros-consensus` `Praos.hs` (the deployed encoder + tick) says
the **opposite** of #37's claim — a *loaded frozen candidate yields the CORRECT η*:

1. **`loadNonces` field mapping is correct.** `Praos.hs:314-338` encodes `PraosState` with
   `enforceSize "PraosState" 8`: `[lastSlot, ocertCounters, evolving, candidate, epoch,
   previousEpochNonce, lab, lastEpochBlock]`. bean skips fields 1,2,6 and reads 3,4,5,7,8 — exact match.
   (Field 6 is `previousEpochNonce`, genuinely present in the deployed encoding — not "Peras-only".)
2. **`tickEpoch` matches `tickChainDepState`** (`Praos.hs:456-462`): `epoch' = candidate ⭒
   lastEpochBlock`, `lastEpochBlock' = lab`, `candidate`/`evolving` unchanged. (bean drops
   `previousEpochNonce'` — correct; it feeds Peras cert validation only, not leadership.)
3. **`applyBlock` matches `reupdateChainDepState`** (`Praos.hs:510-531`): `evolving' = evolving ⭒ eta`,
   candidate freeze at `slot + window < firstSlotNextEpoch`.

Derivation: for a *past-freeze* snapshot, `loaded_candidate` **is** the consensus frozen candidate, and
`loaded_lastEpochBlock` is the consensus value — so `η = loaded_candidate ⭒ loaded_lastEpochBlock`
equals the value a before-freeze self-accumulation reaches. **So past-freeze η should be correct.**

This is independently corroborated by `praos-nonce.md` (the §9.1 RCA): *"Epoch 1330 stayed clean only
because its η comes straight from the snapshot's **frozen** candidate, not bean's accumulation."* The
real historical nonce bug was in *self-accumulation* (a duplicate double-fold, fixed by the
`lastFoldedSlot` guard) — **not** in loading a frozen candidate.

And #37's "wrong η" was only ever **inferred from the dl1332 wedge** (reject + bans), never *measured*
(the memory says so: *"Needs a controlled repro: compare bean's η_1332 to the network's"*). The
recorded reject was *"rejects the first canonical epoch-1332 block"* with **no reason captured** —
i.e. it could equally be Hazard 1 / ledger-chain alignment, exactly the confound that fooled the
session-wedge analysis. dl1332's reject slot (115084824) is *ahead* of its ledger point (115073967),
so not the *classic* stale-checkpoint-behind-ledger form, but an alignment/validation issue at the
boundary remains the most likely non-η explanation.

**Prediction (settled by the live test below): dl1333 crosses the 1333 boundary cleanly.**

### LIVE test — RESULT: CLEAN CROSS ✅ (2026-06-19, 00:01:57Z)

The production node was on **dl1333/ledger/115149360** — epoch 1332, *past* the **1333**
candidate-freeze (115171200 − 80k = **115136640**), so it **loaded the frozen 1333 candidate**. The
unconfounded outcome:

```
[23:58:41Z] tip=115170999 bans=1
[00:00:20Z] tip=115170999 bans=1
[00:01:57Z] tip=115171304 bans=1   ← crossed the 1333 boundary (115171200), bans UNCHANGED at 1
=== CLEAN CROSS: tip=115171304 past 1333 boundary, bans=1 ===
```

It then **kept adopting the canonical chain** in epoch 1333 (blocks 4396001→4396003, runs #215-217)
and **computed the epoch-1333 leadership schedule** (e.g. BEAN7 → leader slots [115194719, 115196665]).
Adopting canonical 1333 headers — whose VRF/leader checks consume **η_1333** — means **bean's η_1333
matches the network's**. So a *past-freeze* loaded candidate yields the **correct** next-epoch η, exactly
as the source verification predicted.

**Conclusion: #37 ("past-freeze ⇒ wrong η") is a MISATTRIBUTION — not a nonce-resumption bug.** The
dl1332 wedge (2026-06-18) was a **Hazard-1-class** alignment/db issue at the boundary (no reject reason
was ever captured), the same confound that fooled the session-wedge analysis. The nonce machinery
(`loadNonces` + `tickEpoch` + `applyBlock`) is correct for both before- and past-freeze resumption.

## Test + fix plan (user-requested +/- + regression)

- **Hazard 1 regression:** a stale resume checkpoint *ahead of* the snapshot ledger point ⇒ resume from
  the snapshot, never the checkpoint (no `non-linking` bans).
- **#43 (reframed, since #37 is a misattribution):** a **unit** regression that pins the verified
  invariant — load a *past-freeze* snapshot's `PraosState`, and assert `tickEpoch().epoch ==
  loaded_candidate ⭒ loaded_lastEpochBlock` equals the canonical next-epoch η (oracle: a fresh
  post-boundary snapshot's `epoch` field 5, or `cardano-cli query protocol-state`). Plus a `loadNonces`
  field-mapping assertion against `enforceSize "PraosState" 8`. This locks the source verification so a
  future field-order/`tickEpoch` regression can't silently reintroduce a *real* past-freeze η bug.
- **Live proof (already have it):** the CLEAN CROSS above *is* the end-to-end positive test — a
  past-freeze snapshot crossed a real boundary with the network's η.

## Recovery recipe (verified 2026-06-19, addresses Hazard 1)

1. (If using a fresh Mithril snapshot) `SnapshotMain --db ~/bean/dl<N>`; check `ls ~/bean/dl<N>/ledger`.
2. **`mv ~/bean/db/preview aside`** — essential; the stale checkpoint causes the bans.
3. Restart with `--snapshot ~/bean/dl<N>/ledger/<slot>`. Node rebuilds the ChainDb + follows from the
   snapshot point. A *past-freeze* snapshot is **fine** — it crosses the next boundary cleanly (proven
   live, dl1333 → 1333 boundary). The old "prefer a before-freeze snapshot" caveat is **withdrawn**:
   #37 was a misattribution, only Hazard 1 (clear the stale `db/preview`) matters for a clean restart.

Recorded in memory: [[restart-stuck-on-fork]] (Hazard 1), [[nonce-resumption-bug]] (#37 / Hazard 2).
