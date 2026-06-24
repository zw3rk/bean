---
type: Report
title: "Phase-2 finish — offline-oracle discharge + the is_valid aggregate residue (2026-06-24)"
---

# Phase-2 finish (HE-C4/C5/C6) — what was provable offline, what is the live residue

This closes the phase-2 slice of the honest-enforcing goal (task #70). The §9.2 gate was
*"re-soak confirms ≈10010× → ~0 + tails → 0, then enforce."* The result: the gate's **mechanisms
are discharged offline** (synthesize-first); the only thing left is the **contiguous-traffic
is_valid aggregate**, which is genuinely a live residue on current local data.

## HE-C4 — eval/context tails discharged by three offline oracles (all green on master)

The live preprod gov soak (pre-`af0a6c22`) showed three divergence classes. Each was root-caused +
fixed in prior sessions; this session **confirmed them locked on current master** with the offline
oracles — no re-soak needed:

| Live class (pre-fix) | Root cause | Locked by (green 2026-06-24) |
|---|---|---|
| `Encountered error term` ≈10010× | V3-SPEND `Maybe Datum = Nothing` for hash-datum spends (`af0a6c22`) | `TranslationGoldenTest` (ScriptContext byte-exact, 100 real Conway txs) + `Regression_phase2_v3_spending_inline_datum` |
| `HEAD_LIST`-on-MINT ≈98× | multi-mint `findScript` ignored `redeemer.index()` | `Regression_phase2_multi_mint_script_pairing` |
| memory-budget false-exhaust ≈7× | serialiseData non-canonical CBOR / context shape | `Regression_serialiseData_canonical_cbor`; `onchain-diff` budgetMismatch=0 |

- **onchain-diff** — bean's CEK eval is byte-exact (result + CPU + memory) vs canonical `uplc`
  1.65 on ~150 real on-chain scripts; `budgetMismatch=0`. The only residue is 3 scripts where
  **PluC** hits its own C-recursion depth limit and bean matches canonical `uplc` (proven, #71).
- **TranslationGoldenTest** — bean's ScriptContext TxInfo is byte-exact **per field** against
  cardano-ledger's translation golden on 100 real Conway txs. This is the regression gate that
  pins the datum mechanism (and V1/V2 TxId wrapping, B-stage fields, validRange slot→POSIX).
- **Phase2RejectCorpusTest** — the is_valid=false (reject) direction, needed for *enforcing*.

Why offline ≡ the gate: the ≈10010× count was simply the datum bug firing on every hash-datum
V3 spend; the byte-exact ScriptContext golden + the regression are a *stronger, deterministic*
statement than a soak's aggregate count. Same for HEAD_LIST (multi-mint regression) and the
budget tail (onchain-diff budget-exactness + serialiseData regression).

## HE-C5 — the is_valid aggregate is the live residue

A contiguous-traffic aggregate (recompute `is_valid` over real blocks, match the chain's flag both
directions) has two synthesizable forms, **both disqualified on current local data**:

1. **From-genesis = a false oracle.** bean hardcodes the variant-E/PV11 cost model
   (`SnapshotLoader` skips the deployed `cost_models`). A from-genesis replay traverses PV1–PV11;
   budget-sensitive scripts on the older PVs would falsely diverge. (The forensics step-6 trap —
   deep catch-up floods false positives — is the same hazard.) Usable only restricted to
   error-term classes, or after adding per-PV cost-model loading.
2. **Windowed = the clean form, but no aligned local data.** A fresh snapshot + a settled forward
   window has a single current-PV cost model. I built the reproducible harness:
   `corpus-export --from-snapshot <dir>` (new) derives `--from-block` from a snapshot's chain
   point so the corpus aligns to it, then `bench-replay BENCH_VALIDATE=monitor` drives the
   production `BlockValidator.phase2Divergences` is_valid path and logs `⚠ block phase-2
   divergence`. **Empirically, none of the 4 local bean ledger snapshots align with the local
   immutables** (their chain points are not in the from-genesis stores; bean's snapshots also sit
   at the follow tip, ahead of any *settled* forward window). `--from-snapshot` fails loudly on
   this, which is itself the diagnostic.

So a windowed aggregate needs an **aligned fresh-snapshot + settled-forward-window**, which only a
live bean follow that settles past its own snapshot produces — the non-synthesizable residue, the
same shape as the header live residue (HE-A4) under the synthesize-first principle. The harness is
ready: the day such a pair exists (e.g. a darwin-3 phase-2 monitor follow), the aggregate is a
two-line `make` invocation.

## HE-C6 — block-path phase-2 enforce stays OPT-IN (gated)

`-Dcardano.bean.phase2.enforce` (default-off; `FullNodeMain` → `BlockValidator.setPhase2Enforce`)
makes a recompute-vs-`is_valid` disagreement reject the adopted block. It stays **default-off** —
deliberately unlike header+phase-1, which were flipped **default-on** this goal because their
accept-side is *fully* synthesizable from settled data. Phase-2's accept-side has the residual
live aggregate, and a wrong block-path phase-2 enforce **forks** the node. The **mempool enforces
phase-2 today** (admission — a mempool reject cannot fork the chain), so opt-in block enforce is
the safe, consistent posture, not a coverage gap. Gate to default-on: a green windowed is_valid
aggregate (an aligned Plutus-heavy snapshot) or per-PV cost-model loading + a from-genesis
error-term differential.

## Artifacts

- Harness: `bench: corpus-export --from-snapshot` (commit `e98f5bcd`) +
  `CorpusExportMainTest.{resolvesFromBlockFromASnapshotPointHash,throwsWhenTheSnapshotPointIsNotInTheStore}`.
- Docs: roadmap §9.2, `lode/runbooks/enforcement-flips.md` §2.3.
- Oracles re-run green on master: `:ledger-conway:test` TranslationGoldenTest + phase-2 regressions;
  `:plutus-uplc:test` Phase2RejectCorpusTest; `make onchain-diff` (#69).
