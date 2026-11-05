# Workbench substitution: multi-peer comparability warning (A1)

Bean's multi-peer follow path can adopt a candidate branch with **no ledger
stage at all**. Any bean-vs-cardano-node timing or correctness comparison that
touches that path is invalid unless the log proves a ledger gate stood on it.
This note states exactly what is skipped, how to read the boot line, and the
rule for comparability claims. It also states the limits of bean's locli
emission. Those are limits of the lines that are emitted, not further events
to add.

## What "no ledger stage" skips

With the gate **not installed** (no `BlockValidator` wired on the follow
path), every candidate branch is adopted on identity / body-commitment / size /
wire-strictness only. Skipped:

- **Phase-1** (`BlockValidator`, "Phase-1 validation of an adopted block's
  transactions against the live UTxO"): witnesses, value conservation, and
  inputs-vs-live-UTxO for every tx in an adopted block. The follow loop
  otherwise applies a followed block's UTxO diffs unchecked, so a malicious
  peer could get bean to adopt a block the network rejects.
- **Phase-2** (`BlockValidator.branchDivergences` + F-P2MULTI recompute):
  the script verdict recomputed against the threaded view before each block
  (the UTxO its scripts spend from), compared with the block's `is_valid`
  flag, with per-block state threaded through the branch.

## Reading the boot line

`MultiPeerBranchLedgerGate.installReport` is logged from `MultiPeerFollowBoot`
and `BootServices` on every boot — every outcome gets one, never silent:

| Boot log line | Meaning |
|---|---|
| `multi-peer branch ledger gate NOT INSTALLED (A1): no BlockValidator is wired …` | No ledger stage. Nothing judges branches. |
| `multi-peer branch ledger gate OFF …` | Same: adopted with no ledger stage. |
| `MONITOR (A1) — judges … and LOGS divergences, then ADOPTS it anyway` | Persist-only, not validated. A catch-up chunk can exceed the monitor budget and be judged on nothing (`MONITOR_DROPPED`). |
| `ENFORCE (A1) — refuses a divergent branch, and also refuses every branch it cannot judge` | The only admission-grade mode. |

`Mode` (`MultiPeerBranchLedgerGate.Mode`): `OFF` (not consulted),
`MONITOR` (judge and log; adopt regardless), `ENFORCE` (judge and refuse:
divergent **or** unjudgeable candidates are not adopted). Default is MONITOR.

## Comparability rule

A bean-vs-cardano-node comparability claim on the multi-peer path is valid
only if the run's log shows the gate installed — MONITOR minimum, ENFORCE for
admission. A NOT INSTALLED or OFF line next to a timing comparison invalidates
the comparison: bean did strictly less validation work per adopted block.

Cardano-node side note (inferred, not source-inspected): per bean's A1 design
record, cardano-node performs full ledger validation on adoption; the Haskell
`ChainSel` references (`ChainSel.hs:1160-1183`, `:1313-1344`) are cited via a
`MultiPeerFollower` comment only and were not inspected in this work. Do not
quote them as verified.

## Limits of the locli emission

These are limits of the emission. They are not further events to emit, and
this note does not install the multi-peer ledger gate. A timing comparison
still needs that gate at MONITOR (minimum) or ENFORCE, as above.

- **Forge-stage deltas, including a cache hit.** Bean does not emit the
  Haskell stages `LedgerState`, `LedgerView`, `ForgeTickedLedgerState`,
  `BlockContext`, or `ForgingMempoolSnapshot`. Leading is lottery-yes minus
  check-start. A cache hit is the cache lookup, not a VRF. Forged includes
  KES, the tip read, the body, and signing. Haskell Forged is mempool-snapshot
  to forged.
- **Announce and send edges are send-started.** The remaining skew versus
  upstream is encode, plus the time from the trace call to the bytes leaving.
- **`blockSize` and fetch size** are the header estimate (Shelley
  7+1+header+body, plus 2 for Conway/Dijkstra), not `bodySize()` and not the
  received length.
- **Only `blockingRead: true` announces** enter the locli CDF.
- **Multi-block fetches** are recorded and excluded from peer CDFs (chain
  delta != 1).
- **Fork switches** are `ChainDB.AddBlockEvent.SwitchedToAFork` and invisible
  to locli adoption.
- **`LedgerMetrics` is not emitted.** Bean can count UTxO entries. It does not
  have `fragmentChainDensity`. Until both numbers exist, the line is absent.
