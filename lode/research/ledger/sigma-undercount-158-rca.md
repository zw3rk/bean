---
type: Research
title: "σ under-count → marginal leadership false-reject — RCA (#158)"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# The σ under-count that false-rejects marginal canonical blocks (#158)

**Status:** RCA **done + pinned to one credential, fully offline** (2026-06-25). Root cause located;
fix in progress (#166), validation queued (#168). This supersedes the "leader-value / NonIntegral
precision" hypothesis recorded earlier in
[leadership-settled-frontier.md](../consensus/leadership-settled-frontier.md) §3 — that guess is
**disproven** here.

**One-line:** bean's **self-frozen** stake snapshot under-counts one base-address delegator by
~100k ADA, dropping that pool's σ below the Praos leader threshold and false-rejecting its
*canonical* block. #158 and the so-called "−189.7k reward residual" are the **same** bug — an
`IncrementalStake` drift, not the reward calculator and not the threshold math.

## Symptom

A producer re-folding Preview false-rejects two consecutive **canonical** epoch-1337 headers on
"leader value not below the σ threshold":

- `4411743 pool1mzgwayk @ slot 115598696`
- `4411744 pool1397kpa7 @ slot 115598723`

Both are on-chain (Koios-confirmed canonical), `opcertOk=true`, VRF/KES valid — only the σ-stake
threshold rejects them. Banning the network on these → the #149 multi-peer follow wedge. The
captured `[hdr-diag]` for 4411744 (in `/tmp/bean-local-A6.log`) carried every input:

```
σ = 11186900733243 / 1669149916092820   f = 1/20
leaderValue = 0x16a47ab2c3e98a327d955218e2775ad1c9c1c735887965b89015eafefc30f8
vrfOutput   = 4ac9d62f…6a211912   (crypto-verified)
```

## What it is NOT (the threshold stack is bit-exact — exonerated)

The leadership verdict is `leaderValue / 2²⁵⁶ < 1 − (1−f)^σ`, decided by
`NonIntegral.taylorExpCmp` over `FixedPoint` (Digits34). All of it was verified against the
reference, two independent ways:

- **Code-read vs cardano-ledger.** `NonIntegral.taylorExpCmp` is a *line-exact* port of
  `libs/non-integral/src/Cardano/Ledger/NonIntegral.hs` (same `go 1000 0 x 1 1`, same
  `err' = (err·x)/divisor'`, `acc' = acc+err`, `errorTerm = |err'·boundX|`, same `≥`/`<`). `FixedPoint`
  is exact `Data.Fixed E34` — `SCALE = 10³⁴`, `multiply = floor((a·b)/10³⁴)`, `divide =
  floor((a·10³⁴)/b)`, correct floor-toward-−∞ `floorDiv`.
- **leaderValue is provably correct.** `HeaderValidator` verifies `vrfOutput` against the VRF proof
  (`SodiumVrf.verify`) and rejects unless they match *before* the leadership step, so the
  `leaderValue = bytesToNatural(Blake2b256("L"‖vrfOutput))` fed to `isLeader` is the real one.
- **80-digit arithmetic agrees with bean's reject *given its σ*.** With the diag's σ:
  `p = leaderValue/2²⁵⁶ = 0.000345497089…`, `threshold(σ_bean) = 0.000343716503…`, so
  `p − threshold = +1.78×10⁻⁶ > 0` → REJECT. bean computes the threshold perfectly; it is simply
  being handed a σ that is too small.

So #158 is **not** a leader-value bug and **not** a `taylorExpCmp`/`FixedPoint` precision flip.

## Decisive evidence — it's a σ-value under-count

With a bit-exact threshold and a correct leaderValue, a canonical block (which cardano-ledger *led*)
being rejected ⟹ **bean's σ ≠ the canonical σ**. Quantified against Koios `active_stake(1337)` for
pool1397kpa7:

| quantity | bean (diag) | Koios 1337 (canonical) | break-even σ\* |
|---|---|---|---|
| pool stake (lovelace) | 11,186,900,733,243 | **11,286,901,004,536** | 11,244,863,266,585 |
| relative stake σ | 0.0067021546 | **0.0067612970** | 0.0067368803 |
| verdict | REJECT ✗ | **LEAD ✓** | — |

`σ_bean < σ\* < σ_koios`: with the **correct** σ the block leads (canonical); with bean's it falls
below break-even and is false-rejected. The shortfall is **100,000,271,293 lovelace (~100k ADA)** on
this one pool; the whole snapshot total is short **189,712,292,332 lovelace (~189.7k ADA)** — so this
single pool is **53 %** of the total gap. **#158 and the "−189.7k reward residual" are one bug.**

## Root cause — bean's *self-frozen* mark drifts; the persisted snapshot is correct

bean keeps two σ sources. Loading bean-enforce's **persisted** ledger snapshot
(`db/preview/db/ledger/115441530/state`) via `SnapshotLoader.loadStakeSnapshot(bytes, 0/1/2)` gives:

| snapshot | pool1397kpa7 σ | total | note |
|---|---|---|---|
| **mark** (σ for 1337) | **11,286,901,004,536** | 1,669,339,628,385,152 | **= Koios exactly (correct)** |
| set (σ for 1336) | 11,182,669,263,914 | 3,100,809,133,928,333 | pre-drop total |
| go (σ for 1335) | 11,176,755,079,317 | 3,100,886,552,496,085 | pre-drop total |

The persisted mark is **byte-correct**. But the σ bean *used* at the reject (11,186,900,733,243) is
its **self-frozen** mark — `LedgerState.freezeLiveSnapshot` summing the live incremental
`stake`/`delegations` at the epoch boundary. That value ≈ the **`set`** (epoch-1336) figure + 4.2k —
i.e. bean's self-frozen 1337-mark essentially reproduced the *1336* distribution, missing the ~104k
that activates between them (the ~46 % active-stake drop also lands set→mark: 3.1 B → 1.669 B).

A per-credential **mark-vs-set diff** pins the miss to exactly one delegator:

```
diff = +100,201,783,979   set 591,597,781,145 → mark 691,799,565,124
       key:104b7df27adb3d1cb021b9d86d11a5d32e826d7e96a4f59138fc9203
```

= `stake_test1uqgykl0j0tdn689syxuasmg35hfjaqnd06t2fav38r7fyqcc0w7lk` (the ~659k-ADA delegator). Its
sole address is `addr_test1qphtuq30j8tvmq0v38l9zye7sun36n6nzyygcc2mqds2sdssfd7ly7km85wt` — a plain
**base address** (key payment + key stake; Koios account `utxo=658,952 ADA, rewards=85,847 ADA`).

So the ~100k bean missed is a base-address UTxO change during epoch 1335 that bean's **incremental
per-credential stake did not attribute** — an `IncrementalStake` produce/consume/undo drift (the
**#159 family**). It is **not** a pointer/enterprise address (those legitimately have no stake
credential), **not** a script credential (synthetic test below confirms script-cred σ is exact),
**not** the reward calculator (the snapshot reward half is small and a single-epoch +100k cannot be
reward), and **not** snapshot loading (the persisted snapshot is correct).

## How it was pinned — offline, no oracle, no fold (the synthetic-first lesson)

The task began as "stand up a cardano-node oracle to find the discrepancy." **The oracle was never
needed.** The discrepancy was pinned to a single credential entirely from artefacts already on disk:

1. the captured `[hdr-diag]` reject line (σ, f, leaderValue, vrfOutput);
2. 80-digit arithmetic (`p`, `threshold`, break-even σ\*) to prove the reject is correct *given σ*
   and quantify the shortfall;
3. Koios `pool_history.active_stake` for the canonical per-pool σ;
4. `SnapshotLoader.loadStakeSnapshot` on bean's own persisted snapshot — mark/set/go per-credential —
   and a **mark-vs-set diff** to localise the one drifted credential.

A first instinct (copy a stock node's db) wasted ~25 min and fetched **bean's own** db by mistake
(single-file `immutable` blob ≠ cardano-node's `immutable/` dir). The lesson, already in CLAUDE.md
("synthetic ground truth — don't default to an external oracle"), held: the captured diag + exact
arithmetic + bean's persisted snapshot were strictly more decisive than a fresh node would have been.

## Why a 0.5 %-ish σ error matters here (the coupling)

It only bites **marginal wins**. For pool1397kpa7 at this slot `p = 0.000345497` sits a mere
`1.78×10⁻⁶` above bean's threshold; the correct σ raises the threshold just enough to clear it. So
the under-count is invisible on the overwhelming majority of blocks and surfaces only as a rare
false-reject — which, under the per-header leadership check, escalates to a network-wide ban + follow
wedge (#149). The [σ-settled frontier](../consensus/leadership-settled-frontier.md) bounds *when*
leadership is asserted but is **orthogonal**: it does not fix the under-count itself.

## Update — live re-fold (2026-06-25): the drift is **systematic**, not one credential

A live re-fold on darwin-2 (a separate `--snapshot dl1333` follower, capped heap, `stake-watch`
+ `-Dcardano.bean.stake.check=true` + `-Dcardano.bean.header.diag=true`) reproduced the
4411744 false-reject **exactly** (bean σ numerator `11,186,900,733,243` vs canonical
`11,286,901,004,536`) — and revealed the bug is **broader than this RCA first scoped**:

- **The original credential `104b7df2…` now folds correctly.** Its `stake-watch` produce/consume
  trace is arithmetically self-consistent and reaches the right value — the σ commits since this
  RCA (#159 `StakeConsistencyCheck`, #160 withdrawals) fixed *it*. Yet 4411744 still rejects.
- **`StakeConsistencyCheck` exposes a systematic under-count:** the incremental per-credential UTxO
  stake is **below** the off-heap UTxO by `netDelta = -10,549,810,059,344` (~-10.5M ADA) across
  **75 credentials** at epoch 1337, and it **grows each epoch** (1334: -4.4M / 38 creds → 1337:
  -10.5M / 75). All deltas are negative (under-count). Top diverger `key:e74663eb… Δ=-4.08M`.
- So pool1397kpa7's ~100k shortfall is **one pool caught by a far broader incremental-vs-off-heap
  fold asymmetry** — the single-credential framing above is the symptom, not the whole bug.

**Ruled out** (against the code + the re-fold): mass tx-decode-skips (only 2 in the whole re-fold);
reference inputs (both fold paths consume `inputs()` only — `reference_inputs` decode separately);
a coin-codec difference (`tx.outputs()` and the off-heap's `decodeTxOutEntry` both route through the
same `ConwayOutputCodec.decodeOutput`/`decodeValue`). The incremental (`LedgerState.applyTransaction`
→ `IncrementalStake`) and the off-heap (`SnapshotUtxoLsm`, the `StakeConsistencyCheck` reference) are
*code-identical* in the relevant logic yet diverge — so it is a subtle fold/seed asymmetry. The
next step is an **outRef-level diff** (the incremental's tracked outRefs per credential vs the
off-heap's) to name the exact missing-produce / extra-consume, then the minimal fix.

## Fix (in progress — #166) + validation (#168)

- **Pin the mechanism:** the exact epoch-1335 ~100k tx and the produce/consume/undo path in
  `IncrementalStake` that failed to attribute it. `StakeConsistencyCheck` (#159: *live incremental ==
  fresh UTxO re-scan*) is the lever — it flags exactly this class of drift.
- **TDD:** extract a pure helper; a regression in `…/regression/` that is **red** against current
  behaviour (rule 9) + positive/negative cases.
- **Fix:** the minimal `applyTransaction` produce/consume/undo correction.
- **Validate:** the regression + `SyntheticSigmaExactnessTest` + `StakeConsistencyCheck` green; the
  corrected σ ≥ break-even σ\* so block 4411744 is **admitted**; the live self-frozen mark matches the
  persisted snapshot (= Koios 11,286,901,004,536). Then leadership enforcement can flip monitor→enforce.

## Cross-refs

- [leadership-settled-frontier.md](../consensus/leadership-settled-frontier.md) — the #149 wedge,
  #157 resume desync, the σ-settled frontier; its §3 hypothesis is corrected by this RCA.
- `SyntheticSigmaExactnessTest` (ledger-conway) — script-cred + mark/set/go pipeline coverage (#165),
  both green (ruling out those hypotheses).
- [rewards.md](rewards.md), [snapshot-format.md](snapshot-format.md) — σ / reward / snapshot context.
- `NonIntegral` / `FixedPoint` / `LeaderElection` (consensus) — the threshold stack proven bit-exact.
