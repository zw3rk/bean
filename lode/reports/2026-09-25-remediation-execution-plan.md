# Remediation execution plan — parallel waves

Companion to `2026-09-24-master-remediation-checklist.md` (the inventory). This is the
*schedule*: which items go to which agent, and why those groupings are safe to run at once.

## Scheduling rule

Agents are batched **by module**, not by severity. Two reasons:

1. **Collision avoidance.** Every agent works in its own git worktree, but two agents editing the
   same file still collide at merge. Module-coherent batches keep the merge graph disjoint.
2. **Build economics.** A gradle run costs 2-5 minutes and validates the *whole module*, so four
   related fixes in one module cost one build, not four. Batching is cheaper than parallelising
   within a module.

The cost is real and worth stating: N concurrent agents means N concurrent gradle JVMs on one
machine, and they contend. Eight agents do not finish eight times faster than one. The batching
above is what keeps that from being ruinous.

## Wave 3 — 8 agents

| # | Batch | Items | Module |
|---|---|---|---|
| 1 | **K-ENACTSEED** (alone — highest value) | K-ENACTSEED | node-app boot wiring |
| 2 | Storage durability | S-IMM-DIRSYNC, S-IMM-ENOSPC, S-IMM-FSYNCERR, S-LSM-TRUNCATE, S-LSM-COMPACT-HEAP, S-LSM-RUNCRC, S-IMM-FORCEORDER | storage |
| 3 | Plutus semantics | P-DATACOST, P-CASECONST, P-LISTMEM, P-ARRLENIENT, P-VALUEAVAIL | plutus-uplc |
| 4 | Conway decoders | D-BVEC, D-AUX, D-IDXRANGE, D-TXOUT, D-BODYREQ | ledger-conway (codecs) |
| 5 | Conway ledger rules | L-EXU, L-PRET, L-PLEDGE, M-HASTX | ledger-conway (validator) |
| 6 | Network bounds | N-SINK, N-BFPRE, L-EBMEM, N-PXSPOOF, L-BODY10S | network-protocols / mux |
| 7 | Consensus hygiene | F-SINKROLL, K-GOVGUARD, K-COMPOSITE3, M-PACKQ, S-UTXO-STAGE | consensus |
| 8 | Leios ops + node-app misc | L-KEYREG1ST, L-ENVREGEX, O-PEERS, O-GAUGE, F-TARGETSIZE, F-DEFERRED | node-app |

**K-ENACTSEED runs alone and first** because it is the root cause of the σ drift, it unblocks
L-VOTEID (currently the only `[!]` item), and it is a live correctness gap on the producer — two
enacted governance deposits, 200 000 000 000 lovelace, never returned.

## Held back deliberately

- **L-VOTEID** — blocked on K-ENACTSEED by owner decision; failing closed today costs 5 of 30
  signers and takes the tally below τ.
- **D-BSIZE equality half** — the finding's prescribed fix is falsified by real fixtures; needs a
  comparand correct for the non-segregated Dijkstra arm.
- **K-KPARAM residuals** (K-KPARAM-TOOLS, K-KPARAM-LSM), **L-CERTFOLLOW**, **L-REFUND-DREPSEED**,
  **RUL-81** — all follow-ons whose parents just landed; they need the parent settled first.
- **The ten legacy High items** (L-A1, L-SDH, L-A3, L-SNAP, N-W3, S-FLUSH, P-PEEL, A-ERA, L-CKPT,
  L-TERM) — absent from the 09-23 register, so no remediation prose exists for them. They need a
  read of the source review's own sections before they can be briefed, which is wave 4.
- **F-P2MULTI, M-FORGEDEP, L-GOVPARAM, L-VFLOOD, N-PROMO, C-KESOC, the L-RWPP/L-RATFRZ/D-POP
  cross-module set** — High/Med-High but each spans two modules, so they are scheduled after the
  single-module waves clear rather than fighting them for the same files.

## Standing rules for every agent

Learned the hard way this session; each has cost real time at least once.

1. **Delete `<module>/build/test-results` before a verification run.** Gradle reports
   `UP-TO-DATE`, leaves stale XML, and a "BUILD SUCCESSFUL in 6s" reads as a pass. This has nearly
   fooled me three times.
2. **JUnit XML counts are the evidence**, never the build line.
3. **Never edit an existing test.** Escalate. Four agents have hit this and all four were right to
   stop; every one turned out to be a fixture that was quietly invalid.
4. **Prove red before green**, and say which assertions fail and why.
5. **Size by seam, not by diff.** K-VRFBIND looked like three lines and touched 40 call sites;
   grep found 16 and the compiler found the other 24.
6. **Uniquely-named log files.** The scratchpad is shared; agents have overwritten each other's.
7. **Do not pipe a build through `tail` as the only sink** — it hides all progress until exit.
8. **Check the finding against the source before implementing it.** Three prescribed fixes this
   session were wrong as written (L-RSS would have been dead code, D-BSIZE would have wedged
   magic-164, M-ISVALID was not implementable where it said), and one premise of mine was wrong
   (L-REFUND's snapshot loader already read the deposit).
