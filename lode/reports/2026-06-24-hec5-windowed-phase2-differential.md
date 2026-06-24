---
type: Report
title: "HE-C5 windowed phase-2 is_valid differential — run, the A4 cost-model bug it caught, and the residual (2026-06-24)"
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
  - **budget-exhausted (2235 redeemers)** — the **memory-over-by-exactly-99** pattern (`spent
    mem=257357 > limit 257258`, CPU *under*): the "Pattern A" ScriptContext structural diff (bean's
    reconstructed context is a constant 99 mem-units larger than the node's) and/or the V1/V2
    cost-model memory precision under the variant-E fallback.
  - **error-term (848 redeemers)** — a ScriptContext field still off for some scripts.

## Verdict: the HE-C5 gate is NOT passed → phase-2 enforce stays OPT-IN (A7)

phase-2 is **safe** (never dangerous) but **not byte-exact** on contiguous traffic: 1394/4246
blocks false-reject. Flipping block-path phase-2 enforce default-on would halt the node on every
such block (exactly the catch-up halt observed). So **A7 keeps `-Dcardano.bean.phase2.enforce`
default-OFF**; the mempool enforces phase-2 (the safe layer — a mempool reject can't fork).

**Gate to default-on (the residual frontier):** drive the safe-direction divergences to ~0 — the
B-stage ScriptContext byte-exactness (pin the mem-99 + error-term fields against the node's context,
the `TranslationGoldenTest`/ctxdump path) + vendoring the byte-exact V1/V2 cost model. This is the
phase-2 long pole; it needs the node's ScriptContext as an oracle and is a multi-session grind.

## Harness (reusable, this session)

`corpus-export --from-snapshot <bean-snapshot>` (aligned-bootstrap-aware, `c9ea8aec`) → `bench-replay
--validate monitor`. To reproduce a window: bootstrap a bean from a snapshot > k behind the tip,
let the catch-up settle, then export + replay. Commits: `1558d0da` (fix + regression), `c9ea8aec`
(resolver), bench log `/tmp/bench-A6.log`.
