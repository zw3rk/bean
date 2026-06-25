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

**Status:** **SOLVED + fixed + regression-tested** (2026-06-25). Root cause is **not** a UTxO/
`IncrementalStake` drift (the earlier framing below, kept as the investigation trail) — it is a
**governance-action deposit return that bean never credited to the reward balance**. Fix landed in
`LedgerState` (deposit returned at the epoch boundary) + `Regression_158_gov_deposit_refund_sigma`
(red→green). This supersedes both the "leader-value / NonIntegral precision" hypothesis
([leadership-settled-frontier.md](../consensus/leadership-settled-frontier.md) §3) and the
intermediate "systematic incremental-vs-off-heap UTxO under-count" hypothesis (a confound — see
§Resolution).

**One-line:** when a governance action is removed at an epoch boundary (it expires / is enacted), its
`govActionDeposit` is **returned to its return account's reward balance**, raising that credential's
σ. bean tracked proposals for RATIFY but **never returned the deposit**, so a delegator that tabled a
gov action and let it expire was under-counted by the deposit (`govActionDeposit` = 100,000 ADA on
early Preview) — sinking pool1397kpa7's σ ~100k below threshold at epoch 1337 and false-rejecting its
*canonical* block 4,411,744. It is the **reward half** of σ, which is why the UTxO-only
`StakeConsistencyCheck` never saw it and the prior UTxO hypotheses missed it.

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

## Investigation trail — localising the drift (the UTxO-half framing here is **superseded** by §Resolution)

> The sections from here to §Resolution are the investigation as it unfolded; they correctly localise
> the gap to pool1397kpa7 / credential `104b7df2…` but frame it as a *UTxO/self-frozen-mark* drift.
> The actual cause is a **reward-half governance-deposit return** (§Resolution) — read that for the
> conclusion. References below to "a base-address UTxO change" are the disproven hypothesis.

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

## Investigation trail (2026-06-25): the "systematic UTxO under-count" was a confound

A live re-fold on darwin-2 reproduced the 4411744 false-reject **exactly** (bean σ numerator
`11,186,900,733,243` vs canonical `11,286,901,004,536`, gap `100,000,271,293`) and the
`StakeConsistencyCheck` reported a "systematic" incremental-vs-off-heap UTxO Δ (≈ −10.5M ADA across
75 creds at epoch 1337). **That Δ was a misdirection.** The check diffs the *incremental UTxO* against
the *off-heap UTxO* — both the **UTxO half** of σ. Drilling its top diverger (`e74663eb… Δ=−4.08M`,
tx `78a309…#0`) showed the **off-heap** was wrongly reporting a **spent** output as live (Koios
confirms `78a309…#0` is spent); i.e. the Δ is largely an **off-heap over-report**, not an incremental
under-count — and *neither* explains the reject, because the σ gap is on the **reward half**, which a
UTxO-only check cannot see. (The off-heap query-utxo over-report is a separate, latent issue — it does
not touch σ/leadership, which read the incremental — and is filed as a follow-up.)

## Resolution — a governance-action deposit return bean never credited

Pinning the σ(1337) gap to its exact credential — **`104b7df2…`** (the *entire* pool1397kpa7 gap) —
and splitting its σ into halves showed the UTxO half (`186,740,137,516`) was **correct** and the
shortfall was **`~100,000,000,000` on the reward half**. That number is the *old* `govActionDeposit`
(`1e11` = 100,000 ADA). The tell: 104b7df2's UTxOs trace to **governance proposal** txs.

**On-chain corroboration (Koios `proposal_list`, Preview):** 104b7df2's return address owns a
`TreasuryWithdrawals` action with `deposit = 100,000,000,000`, `proposed_epoch = 1303`,
`expired_epoch = 1334`, `dropped_epoch = 1335`. cardano-ledger sets `gasExpiresAfter = proposed +
govActionLifetime = 1303 + 30 = 1333` (`Gov.hs:211`) and removes the action — returning its deposit —
when `gasExpiresAfter < currentEpoch` (`Ratify.hs:340`), i.e. **entering epoch 1334** (Koios's
`expired_epoch=1334` is this removal; `dropped_epoch=1335` is a db-sync reward-visibility lag, *not*
the ledger removal epoch). It is the *only* action of 104b7df2's removed after the dl1333 seed
(epoch 1332), so bean misses exactly **one** deposit = exactly the gap. Arithmetic: bean UTxO
`186,740,137,516` + (reward `405,059,412,350` **+ deposit `100,000,000,000`**) = `691,799,549,866` ≈
canonical `691,799,565,124` (residual 15,258 lovelace = 0.015 ADA, irrelevant to the threshold).

**Root cause (code):** `LedgerState` had **no proposal/deposit handling**, and `RatifyLoop` computes
`enactedIds`/`expiredIds` but **nothing returned the deposit** to the proposal's return account.
cardano-ledger's EPOCH rule runs **SNAP → RATIFY → `returnProposalDeposits`** (`Epoch.hs`: SNAP
precedes the return), so a return processed entering epoch `E` is reflected in the *next* frozen mark,
not the one frozen at that same boundary. The deposit-less mark drove leadership for 104b7df2's pool,
sinking σ ~100k below threshold for the marginal-win block 4,411,744.

**Fix (landed):**
- `LedgerState` tracks `proposalDeposits` (deposit + return credential + `expiresAfter`), **seeded**
  from the bootstrap gov state (`seedProposalDeposits`, from `SnapshotGovStateLoader`) and **folded**
  from live-tabled proposals (`applyTransaction`, `expiresAfter = currentEpoch + govActionLifetime`).
- `tickEpoch` calls `refundExpiredProposalDeposits(newEpoch)` **after** `freezeLiveSnapshot`/POOLREAP
  (mirroring the EPOCH-rule order): every action with `newEpoch > expiresAfter` has its deposit
  `mergeReward`'d to its return credential and is dropped. Reversible (undo-logged for reorgs).
- `FullNodeMain.buildLedgerStateTracker` wires the seed + `govActionLifetime`
  (`SnapshotLoader.loadGovActionLifetime`, pparams idx 26).
- **Scope:** only the **expiry** removal is implemented (the dominant case on a low-governance chain
  like Preview, and the one that caused #158). An *enacted/pruned* action is currently returned at its
  expiry epoch — a few epochs late — until recurring RATIFY enact is wired; tracked as a follow-up.

**Validation (synthetic ground truth, no oracle — per CLAUDE.md):**
`Regression_158_gov_deposit_refund_sigma` builds a delegator D1→pool A with a known UTxO + reward and
a known proposal deposit, then asserts (a) the expired seeded deposit is returned to D1's reward
(105 → 1105), (b) the SNAP-before-return timing (it lands in the *next* frozen mark's σ), (c) a
live-tabled proposal is returned when it expires, and (d) no double-return — plus negative/edge cover
(malformed return account skipped, missing expiry skipped, unseeded `govActionLifetime` ⇒ untracked,
multi-proposal tx, script-credential return account, and **rollback-reversibility**: a return undone
by a reorg across the boundary and re-applied identically). 10 cases, red→green; the full
`ledger-conway` suite (incl. `SyntheticSigmaExactnessTest`) stays green.

**Confirmation on real Preview data** (`Regression158GovDepositReturnRealSnapshotIT`, integrationTest):
seeds a `LedgerState` from the **real epoch-1330 snapshot** (`db/preview/db/ledger/114916101/state`)
via the production seed path, then ticks the boundaries (null reward update, so the *only* reward
movement is a deposit return). Result — 104b7df2 (confirmed delegating to pool1397kpa7) has its real
`100,000,000,000` deposit returned to its reward **entering epoch 1334**, raising pool1397kpa7's live
σ by **exactly `100,000,000,000`** — precisely the amount the pool's σ was short of canonical when
block 4,411,744 was rejected. The return epoch (1334) is verified against cardano-ledger
(`Gov.hs:211` `gasExpiresAfter = proposed + lifetime`; `Ratify.hs:340` removal at `gasExpiresAfter <
currentEpoch`; `Epoch.hs` SNAP-before-return), so bean is byte-faithful to the ledger rule and
introduces no new σ divergence at the neighbouring boundary. This offline real-data check is decisive
on the σ computation; an optional live re-fold to block 4,411,744 (network follow / darwin-2) is the
operational end-to-end seal (a confirmation, not a discovery).

## Cross-refs

- [leadership-settled-frontier.md](../consensus/leadership-settled-frontier.md) — the #149 wedge,
  #157 resume desync, the σ-settled frontier; its §3 hypothesis is corrected by this RCA.
- `SyntheticSigmaExactnessTest` (ledger-conway) — script-cred + mark/set/go pipeline coverage (#165),
  both green (ruling out those hypotheses).
- [rewards.md](rewards.md), [snapshot-format.md](snapshot-format.md) — σ / reward / snapshot context.
- `NonIntegral` / `FixedPoint` / `LeaderElection` (consensus) — the threshold stack proven bit-exact.
