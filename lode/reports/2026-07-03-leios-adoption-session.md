---
type: Report
title: Session summary — magic-164 leios forge, diffusion, reorg, and the adoption frontier
date: 2026-07-03
---

# Session summary — magic-164 leios producer: forge → diffuse → reorg → adoption frontier

One long session that took the magic-164 (Leios/Dijkstra) node from "can't compute σ" to a live
forging + diffusing + reorging Leios SPO, characterized the adoption gap (originally — and **wrongly** —
as a "topology frontier"; see the CORRECTION banner below), and handed the running node to the
node-runner agent. Everything is ff-merged; `leios-m8` was later fully merged into master.

Node-runner pickup: [lode/handoff/2026-07-03-leios-node-runner.md](../handoff/2026-07-03-leios-node-runner.md).

> **CORRECTION 2026-07-04.** This session's headline conclusion — "the adoption gap is a **topology
> frontier**, bean-side levers exhausted, remaining fixes are ops (2nd upstream / direct peer /
> co-location)" — was **wrong** and is superseded. Root cause was the **wrong forge era**: bean forged
> pv-11 arm-7 blocks onto a **Dijkstra/pv-12** network, so the #172-A "zero peers fetched the body"
> evidence was peers declining an undecodable header, not a topology limit. That is fixed: the producer
> was flipped to `--protocol-major 12` (era-correct arm-8 RBs; commit `eb2fbe0bd`, live bundle
> `00e17ec4b`). And **Musashi is a real multi-SPO Leios testnet** — other SPOs register pools and forge
> blocks, so no "2nd upstream must exist" gap. The real residual is **currency**, fixed in code by the
> #124 follow watchdog (landed) + **multi-peer follow of the real SPOs** (`--ledger-peers`/`--peers`,
> #110). Read the "#172 (adoption)" and "Accepted final state" items below through this lens.

## Arc (in order)

1. **Graft + integration.** `leios-m8` kept a clean linear extension of master; ff-merged throughout
   ([[leios-m8-grafted-onto-master]]).
2. **#165** — `--leios-wire demo` wedged the live follow (demo EB wire on the chain-sync bearer);
   fixed with a `followBearerOpensDemoLeios` seam.
3. **#167** — CertState fold ignored EB-carried certs (the σ leios-eb-utxo-gap); 3-arg `applyBlock`
   folds EB certs via `EbFoldingBlockSink`.
4. **#168** — leios pools LED but forge skipped: KES opcerts reused at preview-scale period, not
   magic-164 period 23. Rotated all 20 opcerts → **first live forge on magic-164**.
5. **#169** — forge tracking like preview/preprod: the node emits forge-metrics/diffusion/restarts
   CSVs; adoption oracle is **kleioscan** (magic-164 is not on Koios) via `watch-forge-adoption-leios.sh`.
6. **#170** — single-peer fork-choice/reorg: bean stopped stranding on its own fork; reuses the
   existing `ChainDb.switchToFork`/`ReorgCoordinator` primitive.
7. **#171** — adopt-best-before-forge: forge on the network's true tip, not a private fork. First
   attempt **wedged the live node** (forge thread entering the sink apply path corrupted `UtxoBlockDiff`);
   rolled back, reverted, **redone live-safe** (forge thread read-only; abandon on the follow thread)
   with a regression test that reproduces the wedge (20× stress). LESSON: synthetic-green ≠ live-safe
   for a producer concurrency change — always live-verify.
8. **#172 (adoption) — originally RCA'd to a "topology frontier"; CORRECTED to a wrong-era defect +
   fragile follow (see the banner).** Two parallel RCAs:
   - **#172-A**: read at the time as "no serving/protocol bug — a single NAT'd edge producer loses the
     1-vs-1 propagation/tiebreak," on the evidence that 13 consumers parked at bean's tip, header
     delivered in 153 ms, **zero fetched the body**. **Now known to be confounded:** bean was forging
     wrong-era **pv-11 arm-7** blocks, so peers were declining an undecodable header — not a topology
     loss. Fixed by the pv-12 flip (`eb2fbe0bd`).
   - **#172-B**: the "upstream flapping" was a **UTxO-fold poison-pill** — EB txs are standalone
     Conway txs (`[body,witness,valid,aux]` array) but were decoded as a bare body map → crash →
     reconnect into the same block → re-crash (758/786 resets ended "/0 block"). Fixed (major-type
     sniff + best-effort fold). Deployed + verified: **fork depth 5-13 → 1** (the winnable race),
     `CborException`/reconnect growth = 0.
   - Adoption was ~0% at session end, but the "fundamental topology limit / bean-side levers exhausted"
     read was wrong (see the banner). The real residual is **era-correctness + currency**, both fixed in
     bean code: the pv-12 flip (landed), the #124 follow watchdog (landed), and **multi-peer follow of the
     real Musashi SPOs** (`--ledger-peers`/`--peers`, #110). Musashi is a real multi-SPO net — no "2nd
     upstream must exist" gap.
9. **#173** — σ-twin: `LedgerStateTracker.applyTxBody` had the same decode mismatch (guarded, so it
   silently skipped EB certs from σ). Fixed to mirror #172-B (only bites when real EB certs flow;
   magic-164 EB is synthetic today).
10. **Forge-graph leios enablement** — `make forge-graph` renders `bean-leios-forges.pdf`; fixed a
    real R bug (leios's duplicate `block_no` from orphan-forges crashed `factor()` — `make.unique()`,
    a no-op for preview/preprod). Wired leios into `regen-forge-pdfs.sh` as a 3rd network. PDFs render
    LOCALLY only.

## Accepted final state

- bean is a live forging + diffusing + reorging Leios SPO on magic-164 (bundle `47979af07` at session
  end; since flipped to **pv-12** and unified onto master bundle `00e17ec4b`).
- The adoption residual is **code, not topology** (see the CORRECTION banner): era-correct pv-12 forge
  (landed) + #124 follow watchdog (landed) + multi-peer follow of the real SPOs (#110).
- Everything ff-merged; `leios-m8` is now fully merged into master.

## Known follow-ups (tracked)

- **#172** → handed to the node-runner (topology/ops).
- **#176** → `regen-forge-pdfs.sh` all-3 driver fails though direct `make forge-graph` works
  (manual render + preview regression-check are clean; the driver invocation needs a fix).
