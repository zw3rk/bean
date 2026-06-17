---
type: Runbook
title: "Runbook — cross-fork soak: bean through the van Rossem (PV10→11) hard fork on PreProd"
---

# Runbook — cross-fork soak: bean through the van Rossem (PV10→11) hard fork on PreProd

> **✅ RESULT 2026-06-12 — PASSED (pparams gate).** bean (increment-6 build, commit `436355c`)
> followed across the 293→294 fork on darwin-1 and its served `query protocol-parameters` came out
> **byte-identical to the stock-node oracle** (19563 bytes, `protocolVersion [11,0]` + full cost
> models). Full write-up — mechanism, the empty-multiasset blocker found+fixed mid-run, the
> committee finding, and the open follow-ups (incl. the still-Preview-hardcoded N2C era-history that
> makes `query tip` report the wrong *epoch* on preprod) — in
> [../research/ledger/vanrossem-soak-result.md](../research/ledger/vanrossem-soak-result.md).
>
> **Goal.** Prove bean follows the PreProd chain **across the van Rossem hard-fork
> boundary** (protocol major 10→11, epoch 293→294, ~2026-06-10) staying byte-for-byte
> in agreement with a stock cardano-node oracle for ≥1 epoch *before* and ≥1 epoch
> *after* the boundary. Secondary, and arguably the bigger prize: build + prove the
> **cross-fork soak methodology** that the future Conway→Dijkstra *era* fork (M7) will
> need.
>
> **Status:** plan. **TIME-SENSITIVE** — the pre-fork (epoch-293, PV10) Mithril
> snapshot is the starting line and Mithril preprod currently retains only epochs
> 293–294; it will be pruned as preprod advances (~epoch 295/296, mid–late June 2026).
> **Download + preserve the epoch-293 snapshot first, today.**

---

## 1. What van Rossem actually is, and what it tests for bean

van Rossem is an **intra-era Conway** hard fork (PV 10→11) — **no era change, no
transaction/block/header format change** ("without altering the transaction
structure"). Its payload is Plutus (unified V1/V2/V3 builtins, new crypto builtins,
cost-model bump — all **phase-2**, which bean defers), plus VRF-key-uniqueness
(consensus) and "updated reference-input rules" (phase-1). So crossing it exercises:

| Surface | Risk | Why |
|---|---|---|
| Header/block **decode** continuity | **low** | PV11 blocks are still Conway (era arm 7); bean reads the header `protocol_version` field and skips it — no gate (verified: no PV gating in code) |
| **UTxO** continuity (apply on-chain blocks) | **low–med** | bean applies accepted blocks deterministically; van Rossem doesn't change tx shape; phase-2 cost model is deferred → applied UTxO should match the oracle across the boundary |
| Epoch-boundary processing (rewards) at 293→294 | med | bean does epoch-boundary rewards (M2); the fork adds a governance *enactment* at the same boundary |
| **Served pparams / protocolVersion** | ~~HIGH — known gap~~ **CLOSED (2026-06-12)** | ~~bean serves the bootstrap snapshot's pparams statically, with no governance/pparam-update tracking~~ → **fixed**: governance enactment (`GovernanceTracker`/`ProtocolVersionEnactor`/`GovernanceEnactor`) is wired into `FullNodeMain` (increment 6). The van-Rossem 293→294 soak showed bean's served pparams **byte-identical** to the oracle across the boundary (`protocolVersion [10,0]→[11,0]` + cost models). See [increment-6-handoff](../plan/increment-6-handoff.md). |

**The test's value is therefore two-fold:** (a) confidence that bean's *core* (follow +
UTxO + tip) passes a real fork, and (b) it empirically **confirms + quantifies** the
static-pparams gap (which is general — bean goes stale across *any* pparam-changing
governance enactment, not just a fork).

## 2. Verified facts (2026-06-12)

- PreProd forked **293→294 ~2026-06-10**; PreProd is now epoch 294 = **PV11** (Koios
  `epoch_params`: e294 `protocol_major=11`, e293 `=10`).
- Mithril PreProd retains **epoch 293 (PV10, pre-fork) + 294 (PV11)** only; epoch-293
  snapshots = immutable ~5790–5799, created from 2026-06-07. **Grab one now.**
- bean: `SnapshotNodeQueryState` sets `rawPParams` **once**; no enactment path. Static.
- bean has **no PV gate** (only the new `Era.forProtocolMajor` resolver; header PV read+skipped).
- Stock node must be **≥ 11.0.1** to support PV11 (cardano-node 11.0.1; the
  ci.zw3rk.com prebuilt oracle qualifies).

## 3. Setup (on darwin-1)

**3.0 — PRESERVE the pre-fork snapshot (do first, today).** From the aggregator's
snapshot list (`/aggregator/artifact/snapshots`), pick a snapshot with **epoch 293**
and an immutable file number safely below the boundary (~5795). Download it with the
ancillary ledger state and **copy it out of the mithril cache to a kept directory**,
because Mithril will prune it:
```
NETWORK=preprod GENESIS=... mithril-client cardano-db download <epoch-293-digest> --include-ancillary
cp -a db/preprod  /var/root/keep/preprod-e293-pv10   # preserve before pruning
```
This yields `db/preprod/db/ledger/<slot>/{state,tables}` at a PV10 slot — the
pre-fork ledger state for **both** bean and the oracle.

**3.1 — Oracle.** Stock cardano-node ≥11.0.1, bootstrap from the **epoch-293**
snapshot, network-magic **1**, sync forward from PreProd relays across the fork to
tip; serve N2C (`/tmp/oracle-preprod.socket`). (`NODE_ZIP_URL=…11.0.1… make oracle
NETWORK=preprod`.) It fully validates and crosses the fork correctly — the truth oracle.

**3.2 — bean.** Current master (M7.0 included), `make node NETWORK=preprod
--snapshot …/db/preprod/db/ledger/<slot>`; off-heap UTxO; follow forward from PreProd
relays; serve N2C on a worktree-local socket. Both bean and the oracle start at the
**same PV10 epoch-293 point** and independently follow PreProd across the boundary.

**3.3 — Resources.** PreProd's UTxO is larger than Preview → watch RSS (M6a `<1 GB`
gate). darwin-1 is 16 GB and already runs the Preview soak (bean+oracle); **pause the
Preview soak** for the duration to avoid running two nodes×two beans. Keep all
runtime dirs **worktree-local** (db/preprod, sockets, mithril `.cache`) — never point
at a shared path (see [[n2c-socket-path-length-limit]], runtime-local memory).

**3.4 — Harness.** Reuse `scripts/soak-crosscheck.sh` with `NET=preprod MAGIC=1`. It
already aligns tips, diffs pparams + a UTxO sample, detects epoch boundaries, and
gates on clean epochs. Extend minimally:
- run with `STOP_ON_DIVERGENCE=0` (we *expect* pparams to diverge post-fork) and
  **split the verdict**: a hard gate on tip+utxo, a *characterising* (non-fatal)
  report on pparams;
- log the on-chain `protocolVersion` from both each cycle, so the **[10,0]→[11,0]
  transition is captured** at the boundary;
- on a pparams divergence, dump a **field-level diff** (which pparam keys differ),
  not just pass/fail.

## 4. Validation / verification gates

- **G0 — baseline (pre-fork, PV10).** bean + oracle both at a common epoch-293 tip:
  **tip == , pparams ==  (both `protocolVersion [10,0]`), utxo sample == .** Establishes
  the starting line. *Fail ⇒ stop; the pre-fork bootstrap itself is wrong.*
- **G1 — pre-fork steady state.** ≥1 cross-check window inside epoch 293 with **zero
  divergence** (tip+pparams+utxo). Confirms the harness on PreProd/PV10.
- **G2 — the boundary crossing (293→294).** Assert all of:
  1. bean does **not stall/crash**; its tip keeps matching the oracle past the boundary slot (decode/follow continuity).
  2. the oracle's `protocolVersion` flips **[10,0]→[11,0]** (proves we actually crossed van Rossem).
  3. bean's **UTxO sample still matches** the oracle across the boundary (the core result).
  4. **EXPECTED:** bean's served pparams now diverge (stale PV10). Capture exactly which fields (`protocolVersion`, `costModels`, any van-Rossem-changed values). *This is the diagnostic, not a core fail.*
- **G3 — post-fork steady state (PV11).** ≥1 **full epoch** after the boundary
  (epoch 294→295): **tip == , utxo == ** (core passes van Rossem); pparams diverge
  *only* in the characterised fields. Zero *unexpected* divergence.
- **G4 — resources.** bean **RSS < 1 GB** throughout; off-heap UTxO stable; no OOM.
- **G5 — verdict.**
  - **PASS (core):** tip+utxo zero-divergence ≥1 epoch each side ⇒ *bean's
    UTxO-following + chain-follow pass the van Rossem fork.*
  - **GAP (pparams):** served pparams go stale post-fork ⇒ the confirmed
    static-pparams limitation, now quantified. Feeds §6.

## 5. Predicted outcome (from the code, to be confirmed by the run)

**tip ✓, utxo ✓** across the boundary (bean applies the same blocks; van Rossem
doesn't change tx shape; phase-2 deferred). **pparams ✗ post-fork** — bean serves the
PV10 snapshot's `protocolVersion [10,0]` + old cost model; the oracle serves PV11.
i.e. *bean follows the fork correctly but does not reflect the new protocol
parameters.* The run's job is to confirm this exactly and prove nothing *else*
diverges (esp. that the "updated reference-input rules" don't perturb applied UTxO).

## 6. To make bean "properly" pass a fork (fix options, decide on the findings)

> **DONE (2026-06-12):** both options 2 and 3 below were implemented (increment 6) and
> the soak passed — bean's served pparams are byte-identical to the oracle across the
> van-Rossem boundary. The options are kept for the rationale/history.

1. **Operational (no code):** document that `query protocol-parameters` reflects the
   *bootstrap snapshot's* epoch; re-snapshot after a fork. Cheapest; honest stopgap.
2. **Header-driven protocolVersion (cheap, partial):** ✅ **done** — `ProtocolVersionEnactor`
   updates the served `protocolVersion` from the followed chain's header `protocol_version`.
3. **Live pparam tracking (proper, large):** ✅ **done** — bean processes Conway governance
   (`GovernanceTracker` + `GovernanceEnactor`: track `ParameterChange`/`HardForkInitiation`,
   ratify, enact at the epoch boundary). Residual: precise undo under deep reorgs.

## 7. Why this is worth doing now — the Dijkstra payoff

This is a **dress rehearsal for the Conway→Dijkstra era fork** (M7): it builds and
proves the cross-fork soak harness (start pre-fork, gate across the boundary), exposes
+ fixes the static-pparams gap, and exercises bean's epoch-boundary path against a
*real* fork with a stock-node oracle. Every piece transfers directly to M7 — where the
fork is an *era* change (new codecs) and far less forgiving. Doing the cheap intra-era
fork first de-risks the hard one.

## 8. Risks / caveats

- **Mithril prune window** — the epoch-293 (PV10) snapshot disappears soon; preserve it today (§3.0).
- **darwin-1 resources** — two full nodes + two beans won't fit; pause Preview; watch RSS.
- **Oracle node version** — must be ≥11.0.1 (PV11-capable) or it won't cross the fork.
- **PreProd relay availability** for bean's chain-sync from epoch 293 forward.
- **Snapshot slot** — pick an epoch-293 immutable (~5795), verified PV10, safely below the 293/294 boundary.
