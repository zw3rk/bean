---
type: Report
title: Session summary — magic-164 leios forge, diffusion, reorg, and the adoption frontier
date: 2026-07-03
---

# Session summary — magic-164 leios producer: forge → diffuse → reorg → adoption frontier

One long session that took the magic-164 (Leios/Dijkstra) node from "can't compute σ" to a live
forging + diffusing + reorging Leios SPO, characterized the adoption gap down to a topology frontier,
and handed the running node to the node-runner agent. Everything is ff-merged; `master == leios-m8`.

Node-runner pickup: [lode/handoff/2026-07-03-leios-node-runner.md](../handoff/2026-07-03-leios-node-runner.md).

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
8. **#172 (adoption) — RCA'd to a topology frontier.** Two parallel RCAs:
   - **#172-A**: no serving/protocol bug — the network's fork-choice never picks bean's chain (a
     single NAT'd edge producer loses the 1-vs-1 propagation/tiebreak). Killer evidence: 13 consumers
     parked at bean's tip, header delivered in 153 ms, **zero fetched the body**.
   - **#172-B**: the "upstream flapping" was a **UTxO-fold poison-pill** — EB txs are standalone
     Conway txs (`[body,witness,valid,aux]` array) but were decoded as a bare body map → crash →
     reconnect into the same block → re-crash (758/786 resets ended "/0 block"). Fixed (major-type
     sniff + best-effort fold). Deployed + verified: **fork depth 5-13 → 1** (the winnable race),
     `CborException`/reconnect growth = 0.
   - Adoption remains ~0% — a fundamental **topology** limit. Bean-side levers exhausted; handed to
     the node-runner (2nd upstream / direct peer / co-location). Owner decision 2026-07-03.
9. **#173** — σ-twin: `LedgerStateTracker.applyTxBody` had the same decode mismatch (guarded, so it
   silently skipped EB certs from σ). Fixed to mirror #172-B (only bites when real EB certs flow;
   magic-164 EB is synthetic today).
10. **Forge-graph leios enablement** — `make forge-graph` renders `bean-leios-forges.pdf`; fixed a
    real R bug (leios's duplicate `block_no` from orphan-forges crashed `factor()` — `make.unique()`,
    a no-op for preview/preprod). Wired leios into `regen-forge-pdfs.sh` as a 3rd network. PDFs render
    LOCALLY only.

## Accepted final state

- bean is a live forging + diffusing + reorging Leios SPO on magic-164 (bundle `47979af07`).
- The adoption residual is topology, not code (see the handover).
- Everything ff-merged; `master == leios-m8`.

## Known follow-ups (tracked)

- **#172** → handed to the node-runner (topology/ops).
- **#176** → `regen-forge-pdfs.sh` all-3 driver fails though direct `make forge-graph` works
  (manual render + preview regression-check are clean; the driver invocation needs a fix).
