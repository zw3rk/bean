---
type: Report
title: "HE-C5 windowed phase-2 is_valid differential — the A4 cost-model bug + the bench raw-slot validRange bug it caught; phase-2 byte-exact on A6 via the production path (2026-06-24)"
---

# HE-C5 — windowed phase-2 is_valid differential (A6)

The contiguous-traffic gate for phase-2: replay a window of real Preview blocks through the
production `BlockValidator.phase2Divergences` path (full TxOuts off the RawUtxoStore, A4's per-PV
cost model) and compare bean's recomputed `is_valid` to the chain's. The aligned window came from a
**deep-bootstrap catch-up**: a local bean bootstrapped from snapshot `115440709` (~4000 blocks
behind the tip, > k) and caught up fast, settling ~1800 blocks into its own immutable; then
`corpus-export --from-snapshot 115440709` (the new aligned-bootstrap resolver) exported a **4246-block**
window and `bench-replay --validate monitor` ran phase-2 over it.

## The bug it caught first (the run earned its keep before the tally)

The deep-bootstrap catch-up in **enforce mode** HALTED + reconnect-looped at slot 115548977. Root
cause: **A4's per-PV cost model false-rejected valid V2 SPEND txs.** `CostModel.fromFlatList` uses
variant-E (the PV11/V3 cost-function shape) as its template; V1/V2 carry 10 extra legacy
integer-division leaves with no V3 slot, which `fromFlatList` padded with `maxBound`. A V2 script
using `divideInteger`/etc. then spent `cpu=Long.MAX_VALUE` → instant false "budget exhausted" →
false phase-2 reject → (via the collateral path) a false phase-1 reject that halts an enforce
follower on a block the network accepted. Invisible to the offline oracles (which feed pre-applied
scripts, not bean's own per-PV model selection) — only the contiguous-traffic run surfaced it.

**Fix (`1558d0da`):** `Phase2Validator.costModelFor` uses the deployed model ONLY for V3 (the
byte-exact 350↔350 bijection); V1/V2 fall back to variant-E (the safe pre-A4 behaviour — finite, no
maxBound). Regression `Regression_v2_costmodel_maxbound_false_exhaust`: raw `fromFlatList(V2)`
exhausts on `divideInteger`, `costModelFor(V2)` does not. Vendoring the V1/V2 legacy-division shape
for byte-exact V1/V2 is the documented follow-up.

## The tally (post-fix, 4246 blocks, monitor mode, `correct:true`)

- **0 dangerous divergences** (`VALID but is_valid=false`) — bean NEVER accepts a tx the chain
  rejected. The critical enforce-safety property holds.
- **0 `cpu=MAX`** — the A4 maxBound regression is gone.
- **1394 divergence blocks, all safe-direction** (`INVALID but is_valid=true`, bean too strict):
  - **budget-exhausted (2235 redeemers)** — `spent mem=257357 > limit 257258` (+99, CPU *under*).
  - **error-term (848 redeemers)**.

## The SECOND bug it caught: the bench's raw-slot validRange (the +99 + error-term were a HARNESS artifact)

`ctxdump showdata` of a captured V2 ScriptContext (the production cardano-ledger tool
re-deserialising bean's context) showed `txInfoValidRange` carried **raw slot numbers** (`Finite
115440865`), not POSIX milliseconds. Root cause: **`ReplayBenchmarkMain.oneRun` never called
`setSlotTime`**. The production follow path (`FullNodeMain`) does
(`blockValidator.setSlotTime(SlotTime.forNetwork(network))`), but the bench's `BlockValidator` was
left at `slotTime=null` — the legacy raw-slot path. Every DEX validator that checks a deadline then
compared a raw slot (~1.15·10⁸) against a POSIX datum (~1.78·10¹²): the comparison flips, so the
script takes a costlier branch (**+99 mem** → budget exhausted) or hits an **error term**. The
"constant +99 mem" was **never** a ScriptContext structural diff, and the error-terms were **never**
a V3 field bug — both were the script *computing on the wrong time domain*.

(Two leads the forensic ruled out along the way: bean's mint is already correct — `justZeroAda` for
V1/V2, bare multiasset for V3, matching cardano-ledger `transMintValue`/`transMultiAsset`; and slot
vs POSIX integers are the same Plutus `ExMemory` word, confirming the +99 was the *branch*, not the
encoding.)

**Fix:** `ReplayBenchmarkMain.oneRun` now wires `validator.setSlotTime(SlotTime.forNetwork(net))`
(via `slotTimeForNetwork`, guarded for synthetic corpora) — the bench replays the production
phase-2 path. Regression `Regression_bench_replay_slottime` (node-app) locks the resolution; the
slot→POSIX contract is locked by `Regression_phase2_validrange_slottime_wiring` (ledger-conway).

## The re-run (POSIX validRange, the production path)

Identical window, identical snapshot `115440709`, the `setSlotTime` fix:

| | first run (null slotTime → raw slots) | re-run (POSIX slotTime) |
|---|---|---|
| ⚠ phase-2 divergence blocks | 1394 | **0** |
| budget-exhausted redeemers | 2235 | **0** |
| error-term redeemers | 848 | **0** |

`correct:true`, 4246 blocks. **bean's phase-2 is byte-exact on the entire A6 window via the
production path** (`/tmp/bench-A6-slottime.log`).

## Verdict: HE-C5 is byte-exact on the A6 window via the production path

phase-2 is **safe** (0 dangerous, every run) AND **byte-exact** on the A6 window once the bench
replays the production path (POSIX validRange): **0/4246 divergences**. The earlier "1394
false-rejects" was a **measurement artifact** of the bench's raw-slot gap — the production follow
path (`FullNodeMain`) always wired POSIX, so it was always correct. The B-stage ScriptContext
forensic the prior verdict scoped (ctxdump field-diff for the +99 / error-term) is therefore
**moot**: there is no residual ScriptContext field bug on this window.

**A7 / the enforce flip:** the evidentiary basis for keeping `-Dcardano.bean.phase2.enforce`
default-off (the 1394 divergences) is gone for this window. The flip is now well-supported, but on
**one** Preview, V2-DEX-heavy, 4246-block window — broaden before flipping: a V3-heavy window + a
Preprod window + longer spans, then owner sign-off (the flip is owner-gated per
`lode/runbooks/enforcement-flips.md`). Until then it stays opt-in; the mempool enforces phase-2 (the
safe layer — a mempool reject can't fork).

## Harness (reusable, this session)

`corpus-export --from-snapshot <bean-snapshot>` (aligned-bootstrap-aware, `c9ea8aec`) → `bench-replay
--validate monitor`. To reproduce a window: bootstrap a bean from a snapshot > k behind the tip,
let the catch-up settle, then export + replay. Commits: `1558d0da` (fix + regression), `c9ea8aec`
(resolver), bench log `/tmp/bench-A6.log`.
