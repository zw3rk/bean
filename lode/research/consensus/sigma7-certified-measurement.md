---
type: Research
title: "σ-7 measured against a certified oracle — the seed is exact, the fold is not"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# σ-7, measured against a certified oracle

**Status.** σ-7 is measured, per pool, against an independent multi-signature-certified ground
truth — no header corpus, no canonicality assumption, no leader election in the path. **§12 runs the
offline replay §8 called for, and it refutes "the defect enters during the fold": over a
proven-exact seed and node-1's own chain bytes the block fold reproduces the certified mark to
1.3 × 10⁻⁹.** The trigger is at the **seed**, one level below where §5 looked:
`SnapshotUtxoLsm.forEachLiveOutput` emits an output **twice** when it is live in both the snapshot
tables and the overlay, and §11.1's non-idempotent `produce` makes that permanent (§13). One
adjacent defect found and **fixed** (§6).

This supersedes the operational claims of the prior header-corpus σ-7 measurement. Its resolution
of the category error (which epoch's σ) stands and is independently re-confirmed here. Everything it
derived from a header corpus is replaced.

Companion tests:
`node-app/src/test/java/com/zw3rk/bean/node/regression/Regression_156_sigma7_selffrozen_vs_certified_distribution.java`,
`…/Regression_156_sigma7_seed_vs_snapshot_incremental_stake.java`,
`node-app/src/test/java/com/zw3rk/bean/node/Regression_156_sigma7_fold_replay_to_first_mark.java` (§12),
`consensus/src/test/java/com/zw3rk/bean/consensus/utxo/regression/Regression_156_sigma7_seed_double_visits_overlay_over_base.java` (§13),
`ledger-conway/src/test/java/com/zw3rk/bean/ledger/conway/regression/Regression_156_sigma7_produce_not_idempotent.java`,
`…/Regression_156_snapshot_frozen_pool_set_keeps_sigma.java`.

Run: `nix develop -c gradle :node-app:sigma7Measurement -Dbean.evidence.dir=$HOME/bean-156-evidence`.

---

## 1. Why the previous measurement had to be replaced

The prior σ-7 measurement counted "canonical epoch-646 headers bean's σ would reject" over a copy
of node-1's own ImmutableDb. An adversarial review established that the corpus's canonicality was
never established (it is bean's own chain, part of it admitted while
`-Dcardano.bean.peer.leadership.off=true` was set), and that a miss in that harness is not
attributable to σ: `LeaderElection`, the header/record parser, the checkpoint parser, and a
checkpoint/segment fork mismatch are all in the path, and an empty `immutable/` made it pass
vacuously.

Rather than repair the corpus, this measurement removes it. **It reads no headers, runs no leader
election, and compares two per-pool lovelace maps.** A difference is σ, or it is nothing.

## 2. The oracle: Mithril's certified Cardano stake distribution

Mithril's aggregator publishes a per-epoch `CardanoStakeDistribution` artifact — the Cardano stake
distribution as its own cardano-node computed it, sealed by an STM multi-signature of the mainnet
SPO set (`signed_entity_type = {"CardanoStakeDistribution": E}`, `sealed_at` the boundary into
`E+1`). Empirically,

```
CardanoStakeDistribution(E)  ==  nesPd(E + 2)  ==  the mark frozen at the boundary into E+1
```

which is the rotation law the prior header-corpus σ-7 measurement derives from `NewEpoch.hs:172` +
`Snap.hs:111-116`. The artifact is sealed *at* that freeze instant, so it is not a proxy — it is
the object.

**PROVEN, on real bytes, three times over** (`certifiedDistributionsReproduceTheSnapshotsOwnFrozenTriple`):
node-1's bootstrap Mithril *ledger state* (a wholly separate artifact and pipeline) carries
cardano-node's own `mark/set/go`. All three, aggregated by bean's `StakeSnapshot.stakeByPool()`,
are reproduced **exactly — per pool and in total** — by the three corresponding certified
artifacts:

| governs | stored snapshot | pools | total | certified | pools | total |
|---|---|---:|---:|---|---:|---:|
| σ(644) | index 0 (mark) | 2698 | 21 396 043 261 846 696 | CSD(642) | 2698 | 21 396 043 261 846 696 |
| σ(643) | index 1 (set)  | 2700 | 21 414 554 420 836 569 | CSD(641) | 2700 | 21 414 554 420 836 569 |
| σ(642) | index 2 (go)   | 2721 | 21 392 411 062 586 100 | CSD(640) | 2721 | 21 392 411 062 586 100 |

Three 17-digit totals and ~2700 per-pool values each. That simultaneously establishes the oracle is
cardano-node's `nesPd`, the rotation law on data rather than documentation, and that bean's loader
+ aggregation are exact on the loaded path (the claim `071a9abfe` pinned for one epoch and one
pool, here for three epochs and every pool).

It also independently re-confirms the settled §2 finding: `CSD(641)` gives the #156 wedge issuer
σ = 0.002551034359 (Gate 1's `nesPd` value) and `CSD(642)` gives 0.002553241431 (Gate 1's `mark`
value), while **`CSD(643)` — the σ that actually governed epoch 645 — gives σ = 0.002556433574,
which clears σ\* = 0.002554142138.** The wedge was a false-reject, and its whole verdict was the
denominator: the issuer's numerator is a static 54 629 264 107 418 across all six epochs.

## 3. The measurement

node-1's own settled `ledger-checkpoint` (slot 194 200 406, `currentEpoch` 647) carries three marks
bean froze itself. Read through the production `LedgerCheckpointStore.load` (magic + container
version + SHA-256 over the whole body) and `LedgerStateCheckpointCodec.decode` (own magic, format
version, no trailing data) — **no hand-rolled parser is in this path**.

```
[σ-7] σ(646): bean pools=2845 creds=1347413 total=21465714575159389 | certified pools=2695 total=21399489281177386 | Δtotal=+66225293982003 (+0.3095%)
[σ-7] σ(647): bean pools=2847 creds=1347747 total=21496357656623933 | certified pools=2696 total=21428560878223742 | Δtotal=+67796778400191 (+0.3164%)
[σ-7] σ(648): bean pools=2846 creds=1347899 total=21524597041595231 | certified pools=2693 total=21457054346007020 | Δtotal=+67542695588211 (+0.3148%)
```

Per pool, σ(646): 1060 of 2695 differ, Σ|Δ| = 67 963 013 621 805, Σ+ = 67 094 153 801 904 over 873
pools, Σ− = −868 859 819 901 over 187. **2639 pools sit below their certified σ** — because a
handful of inflated numerators inflate the shared denominator, which pushes everyone else down by
the same ~0.3085 %.

**The false-reject rate, derived rather than extrapolated.** A pool of true relative stake σ_t wins
a slot iff `leaderValue < 1−(1−f)^σt`; bean admits iff `leaderValue < 1−(1−f)^σb`; so
`P(bean rejects | the network accepted) = 1 − (1−(1−f)^σb)/(1−(1−f)^σt)`, and the per-block rate is
the σ_t-weighted sum over all pools:

| epoch | expected false-rejects per canonical block |
|---|---|
| 646 | **0.299992 % — 1 in 333** |
| 647 | 0.306303 % — 1 in 326 |
| 648 | 0.304911 % — 1 in 328 |

At 20 s/block that is one wedge every ~1.8 h. The prior RCA's "one every 1.7 h" was numerically
close but rested on an unsupported extrapolation from an unvalidated corpus; this figure is a
closed form over certified data.

## 4. Where it lives: seven pools carry 92 %

The per-pool differences are **not** spread. Sorted by |Δ| in σ(646), with the same pools' Δ in the
next two marks:

| pool | Δ σ(646) | Δ σ(647) | Δ σ(648) | share of Δtotal |
|---|---:|---:|---:|---:|
| `ec3308ce…` | +26 419 806 631 036 | +26 419 785 375 562 | +26 420 140 991 227 | 39.9 % |
| `d058aaae…` | +11 415 678 024 784 | +11 415 653 646 622 | +11 415 678 415 252 | 17.2 % |
| `467063b0…` | +7 958 228 969 921 | +7 958 223 433 359 | +7 958 288 501 172 | 12.0 % |
| `accd28c0…` | +4 597 996 142 606 | +4 597 985 635 653 | +4 598 001 510 243 | 6.9 % |
| `2ee95f38…` | +4 126 120 189 357 | +4 126 118 214 698 | +4 126 121 336 008 | 6.2 % |
| `7f95f046…` | +3 930 097 146 789 | +3 930 093 691 128 | +3 930 096 947 925 | 5.9 % |
| `cf635c0a…` | +2 827 346 960 385 | +2 827 344 570 198 | +2 827 348 892 424 | 4.3 % |

**Each Δ is constant to ~1 part in 10⁶ across three marks 432 000 slots apart**, while the pools'
own totals move by trillions. That is a fixed error carried forward, not accumulating drift.

**It is not delegation attribution.** For `467063b0…` bean and the bootstrap snapshot agree on all
five delegators, and for `accd28c0…` on all three — yet Δ is +7.96e12 and +4.60e12. The excess is
in the **per-credential stake**, and it clusters near a factor of two:

| credential | bean frozen (σ 646) | cardano-node, mark@643 | ratio |
|---|---:|---:|---:|
| `79a61d93…` | 9 093 456 184 392 | 4 618 524 812 947 | 1.969 |
| `149029308a…` | 3 782 809 705 286 | 1 940 607 833 877 | 1.949 |
| `9759bfd8…` (script) | 22 189 177 643 391 | 11 453 329 159 776 | 1.937 |
| `fb8e4eff…` | 3 897 911 928 763 | 2 014 048 526 515 | 1.936 |
| `f7bb411a…` | 282 312 247 315 | 145 413 197 756 | 1.942 |
| `5f155147…` | 272 574 114 746 | 140 899 375 535 | 1.935 |

> **INFERRED:** a produce/consume asymmetry in the fold double-counts specific outputs, so the
> affected credentials carry roughly twice their UTxO stake forever after. **PROVEN at pool level**
> (cardano-node says `accd28c0…` holds 14 570 508 614 492 in epoch 646; bean says
> 19 168 504 757 098, and the excess equals one delegator's whole balance). The per-credential
> attribution is inferred — there is no certified per-credential truth for epoch 646.

## 5. Seed vs fold — **settled: the seed is exact**

> **CORRECTED by §12.** This section's parenthetical — "the snapshot node-1 actually bootstrapped
> from is 192838212, **not** 192842902" — is **refuted on chain bytes**. The oldest block node-1's
> own `ImmutableDb` retains is slot **192 842 928**, and its `prev_hash` is the chain-point hash of
> the **192842902** snapshot, not of 192838212. A snapshot boot starts the follow at the snapshot's
> own point, so the run that built that chain store bootstrapped at 192842902. The bit-exactness
> below is unaffected — §12 re-measures it on 192842902 and gets the same result (2 521 799
> credentials, 0 divergences) — but "which snapshot" was wrong, and the ~330-block window §9 and §8
> derive from it is really ~93 blocks.

`Regression_156_sigma7_seed_vs_snapshot_incremental_stake`, over a read-only copy of a Mithril
snapshot directory from node-1's own `db/ledger/`:

```
[seed] boot-192838212: 11097755 live outputs seeded | bean credentials=2521787 Σ=34412978166877841
                                                    | snapshot credentials=2521787 Σ=34412978166877841
[seed] divergences=0 netDelta=+0 absDelta=0
```

Both sides are production paths: `SnapshotUtxoLsm.forEachLiveOutput` over the snapshot's `tables`
file (the node's own bootstrap iteration, `MemPackTxOut` address/coin decode included) feeding
`LedgerState.seedUtxo`, diffed against `SnapshotLoader.loadIncrementalStakeCredMap` by
`StakeConsistencyCheck.diff`.

> **PROVEN: the bootstrap seed reproduces cardano-node's own `IncrementalStake` bit-exactly, over
> 11 097 755 live outputs and 2 521 787 credentials. The σ-7 seed hypothesis is dead. σ-7 is fold
> drift.**

Preprod corroborates from the other side: the first mark bean froze after seeding (`mark for epoch
301`, §7) is within **22 034 609 lovelace of 1.62e15 — 1.4 × 10⁻⁸** of the certified value.

The structural gap the prior RCA flagged is real and unchanged: the node seed is **fail-open** on
this input (`SnapshotLedgerStateFactory.java:231` never compares), while the accounting seed fails
closed on the identical comparison (`LedgerAccountingSnapshotSeed.seedExactUtxo`). It is now
*measured* to hold today, which is a reason to assert it, not to keep trusting it.

## 6. The 155-pool delta — a real defect, and it is fixed

`071a9abfe` recorded that bean's `distributionOf` lists 2696 pools where the stored `nesPd` lists
2851, and concluded "the totals matching exactly proves those pools carry zero stake".

**That inference is invalid and the conclusion was false.** `distributionOf` sums the denominator
over *all* pools **before** it filters (`StakeSnapshots.java`), so an omitted pool's stake stays in
the total whatever it is — the totals match either way. Checked directly against `nesPd`'s own
per-pool `individualTotalPoolStake`:

```
[pool-delta] nesPd pools=2851, bean's distributionOf pools=2696, omitted=155
             (of which non-zero stake: 4), differing=0, invented=0
    7b62f8bb…: nesPd stake=4 247 245 944
    7d49f748…: nesPd stake=149 346 841 556
    b2ed7656…: nesPd stake=115 789 101 343
    dc31fffa…: nesPd stake=215 000 573 476
```

**Four real pools had σ = 0 in bean while their stake still inflated everyone else's denominator.**
Every header they issue is false-rejected — the exact #156 wedge signature — for the two epochs a
bootstrap-loaded snapshot governs.

**Root cause.** cardano-ledger computes `nesPd` from the snapshot's *own* frozen pool set
(`ssStakePoolsSnapShot`, `calculatePoolDistr'`), never from the current registration state, so a
pool that retires after the freeze keeps its entry. `StakeSnapshots.distributionOf` implements that
(WP12) — but only when the `StakeSnapshot` carries a pool set, and `SnapshotLoader.loadStakeSnapshot`
discarded the snapshot's second field, so a bootstrap-loaded snapshot arrived with
`poolVrfs == null` and fell back to the **live** registration map.

**Fix.** `loadStakeSnapshot` now reads `ssStakePoolsSnapShot` in the same pass (best-effort: an
unreadable pool set degrades to the legacy fallback rather than failing the bootstrap). After it:
`omitted=151 (non-zero stake: 0), differing=0, invented=0`, `totalActiveStake` still bit-exact, and
the oracle test still passes per pool. Gate 1's assertions are untouched and still green; only its
now-falsified comment was corrected.

## 7. preprod — the second, independent dataset

preprod carries `-Dcardano.bean.header.diag=true`, so its producer prints its own freeze totals.
All five marks below come from **one continuous run** (a single "ledger tracker active — fresh-folding
… from snapshot slot 128368853" precedes them, with no restart, re-seed or parallel replay in
between), compared against preprod's own certified artifacts:

| bean freeze | governs | bean ΣutxoStake | bean Σrewards | bean total | certified | Δ |
|---|---|---:|---:|---:|---:|---:|
| mark for 301 | σ(302) | 1 590 180 971 150 795 | 30 135 326 054 163 | 1 620 316 297 204 958 | 1 620 316 275 170 349 | **+22 034 609 (+1.4e-8)** |
| mark for 302 | σ(303) | 1 590 306 484 335 942 | 30 655 991 103 337 | 1 620 962 475 439 279 | 1 623 266 825 127 463 | −2 304 349 688 184 (−0.142 %) |
| mark for 303 | σ(304) | 1 590 999 924 759 463 | 31 123 495 486 218 | 1 622 123 420 245 681 | 1 627 117 252 973 386 | −4 993 832 727 705 (−0.307 %) |
| mark for 304 | σ(305) | **1 661 039 430 946 287** | 31 125 603 276 769 | 1 692 165 034 223 056 | 1 628 085 207 615 496 | **+64 079 826 607 560 (+3.94 %)** |
| mark for 305 | σ(306) | 1 659 584 111 679 708 | 31 063 285 340 941 | 1 690 647 397 020 649 | 1 626 474 372 102 448 | +64 173 024 918 201 (+3.95 %) |

Three things fall out, all **PROVEN**:

1. **σ-7 is not mainnet-specific**, and on preprod it is an order of magnitude larger.
2. **It is the UTxO half.** `ΣutxoStake` steps by **+70 039 506 186 824** across one boundary while
   the certified total moves +0.97e12 and `Σrewards` is flat (31.12e12 → 31.13e12). This replaces
   the prior RCA's §6 *inference from a bound on the reward half* — which the review refuted — with
   a direct measurement of bean's own two components.
3. **It is a discrete step inside a continuous fold**, not gradual drift and not a restart artifact.
   Errors occur in both signs (−0.14 %, −0.31 %, then +3.94 %), i.e. produce *and* consume drift.

## 8. Open — and the measurement that settles each

| Open question | Status | The measurement |
|---|---|---|
| Which fold path double-counts | **ANSWERED — none. §12 refutes the fold; §13 names the trigger at the seed** | The replay ran (§12): a proven-exact seed plus 93 of node-1's own blocks across the boundary freezes a mark **+27 447 284 lovelace (+1.3 × 10⁻⁹)** from `CSD(643)`, against σ-7's +30.5e12 (+0.143 %) at the same mark. Zero duplicate produces on that path. The trigger is `SnapshotUtxoLsm.forEachLiveOutput`'s missing dedup between its snapshot pass and its overlay pass (§13) — a **seed** defect that §5's measurement and this replay both miss, because both seed over a freshly created, empty overlay. |
| Per-credential attribution of the ~2× | **mechanism attributed (§13), per-credential list still UNMEASURED** | The doubled set is exactly the overlay's live entries at bootstrap. Naming them needs node-1's own `db/utxo` overlay, which the evidence set does not carry — an rsync of it, plus the snapshot it was opened against, closes this. |
| The +27 447 284 residual at the first mark | **NEW, open** | Six orders of magnitude below σ-7 and not consensus-relevant on its own (a false-reject needs ~10⁻³), but non-zero and one-signed: 935 of 2845 pools, all bean-high. At that freeze `ΣutxoStake=20 600 847 291 853 636`, `Σrewards=768 479 391 797 929`; the boundary reward update moved the reward half by +6.195e12 while the 93 blocks moved the UTxO half by +5.7e10, so the residual is 4.4 × 10⁻⁶ of the reward update. **INFERRED** to be the boundary reward computation, not the UTxO fold; proving it needs a per-half oracle (cardano-node `query stake-snapshot` at that boundary, or a reward-update differential). |
| Whether `StakeConsistencyCheck` would have caught it | **UNMEASURABLE today** | It re-derives from the live UTxO through the *same* produce path (`StakeConsistencyCheck.java:97`, its own javadoc), so it catches maintenance drift — which is exactly this class — but only if enabled. `-Dcardano.bean.stake.check=true` is NOT set on node-1. Enabling it requires a restart (owner-gated). |
| The σ-fold census on node-1 | **UNMEASURABLE — the zero is vacuous** | node-1 runs the 2026-07-19 bundle (`io.iohk.…` package, deploy tag `deploy/zw3rk-mainnet/20260719T164020Z`); `SigmaFoldCensus` landed 2026-08-03 (`9bde0da38`) and **no deployed jar contains the class**. The census line therefore cannot appear, and its absence proves nothing. What *is* measurable: the deployed build's own unconditional `System.err.println("ledger-state: skipping tx whose body failed to decode: …")` has **0 occurrences since the 2026-08-02 restart**, and stderr is journald-captured (`StandardError=syslog`; the JVM's own stderr `Picked up JAVA_TOOL_OPTIONS` banner is present). So no *decode-failure* skip is in the follow path — but that is a different, weaker statement than a clean census. |
| The census reporting itself (on master) | **PROVEN unconditional** | `ProducerWiring.startSigmaDriftMonitor` is called unconditionally and prints `census.statusLine()` — non-null even when clean — on every 30th 10 s tick and immediately on any change. `FullNodeMain`'s `mem-report` additionally prints `alarmLine()` (null while clean). So on a current build the zero would be meaningful. |
| preprod per-pool σ | not run | preprod's producer has no `-Dcardano.bean.ledger.checkpoint`, so no `ledger-checkpoint` exists to read offline; only the totals above are available. Enabling it needs a restart (owner-gated). |
| The registered-∧-delegated filter | **PROVEN present on the checkpoint (18 % of Δ), but PROVEN ABSENT at the bootstrap and at the first mark** | `freezeLiveSnapshot` iterates the delegation map alone; cardano-ledger drops non-registered credentials first (`State/Stake.hs`, `Map.dropMissing`). Measured on the checkpoint: **860 delegated-but-unregistered credentials carrying 11 986 228 865 576 lovelace**, 18 % of Δtotal. §12 measures the same quantity at the bootstrap and at the first self-frozen mark: **0 of 1 347 133, carrying 0 lovelace.** So those 860 are *accumulated by the fold's own cert handling over later epochs*, not inherited from the seed — a distinct, smaller defect from σ-7, and not the σ-7 trigger. Still not fixed, and **the one-line `registeredStake.contains` fix is still NOT safe on its own — see §11.2**. |

## 9. The error's time profile (from node-1's own `[freeze-diag]`)

Also a direct measurement, not an inference — the same freeze diagnostic preprod carries:

| bean freeze | governs | bean total | certified | Δ |
|---|---|---:|---:|---:|
| mark for 644 | σ(645) | 21 399 854 762 444 680 | 21 369 326 656 204 281 | +30 528 106 240 399 (+0.143 %) |
| mark for 645 | σ(646) | 21 465 714 575 159 389 | 21 399 489 281 177 386 | +66 225 293 982 003 (+0.310 %) |
| mark for 646 | σ(647) | 21 496 357 656 623 933 | 21 428 560 878 223 742 | +67 796 778 400 191 (+0.316 %) |
| mark for 647 | σ(648) | 21 524 597 041 595 231 | 21 457 054 346 007 020 | +67 542 695 588 211 (+0.315 %) |

The first self-frozen mark — **6588 slots (~330 blocks) after a bit-exact seed** — is already
+0.143 % wrong. That is what makes the bisect in §8 small.

## 10. Consequences for the enforcement flip

Unchanged in direction, now quantified from certified data rather than from bean's own chain: the
exit criterion (zero would-be leadership rejects across ≥ 3 consecutive epochs in MONITOR) is
unmeetable while σ-7 stands — the same evidence predicts one false reject per ~330 canonical
blocks. The kill-switch must stay on. Gate 2 can be evaluated **offline in minutes** against any
node's `ledger-checkpoint` plus the certified artifact for the epoch, with no header corpus and no
three-epoch MONITOR soak.

## 11. Attribution at the source level (task #33)

Both findings below are read off bean's own source and pinned by executable tests in
`ledger-conway/src/test/java/com/zw3rk/bean/ledger/conway/regression/`. Neither needs the
evidence dir. They refine §4 and §8; they do not disturb the certified measurements above.

### 11.1 The ~2× mechanism, named — `produce` is not idempotent by output ref

§4 inferred "a produce/consume asymmetry in the fold double-counts specific outputs". It is these
two lines of `IncrementalStake.produce`:

```java
byCredential.merge(stakeCred, coin, Long::sum);   // ALWAYS adds
index.put(outRef, new StakeRef(stakeCred, coin)); // OVERWRITES — one entry per ref
```

`consume` is driven by `index.remove(outRef)`, so it can only ever subtract **once**. Producing the
same `outRef` twice therefore adds `coin` twice and gives back `coin` once: the credential keeps
`+coin` for the rest of the fold, and every later `freezeLiveSnapshot` carries it into
`ssTotalActiveStake`. The residue is **permanent, not transient** — that is what makes a single
duplicated output survive into σ epochs later.

This also explains the ratio band. A wholesale double-seed would give exactly 2.000; §4 observed
1.935–1.969, which is the signature of *partial* duplication (only some of a credential's outputs
doubled). `Regression_156_sigma7_produce_not_idempotent` pins all three: the clean control, the
permanent residue, and a 19-of-20 duplication reproducing 1.95×.

~~**Still open:** *what* double-produces on the live path.~~ **ANSWERED by §13**: not the fold —
`SnapshotUtxoLsm.forEachLiveOutput` emits the same output twice at **seed** time when it is live in
both the snapshot tables and the overlay. §12 separately shows the block fold performs no duplicate
produce at all over node-1's own blocks. The mechanism-level fix (make `produce` idempotent by ref)
is sound regardless of trigger, but is consensus-critical and owner-gated.

### 11.2 Correction — the registration filter must not land alone

§8's row proposed "one `registeredStake.contains` in the freeze loop". **That is unsafe as stated.**

`LedgerState.seedDelegations` derives the registration set from the delegation map's key set — its
own javadoc says "Each seeded credential is also a registered staker". So a credential that was
**registered before the bootstrap snapshot but not yet delegated** never enters `registeredStake`,
even though the snapshot's DState accounts map — which `SnapshotLoader.loadAccounts` already
decodes — lists it. When that credential later submits a plain tag-2 delegation cert, bean records
the delegation and still believes it unregistered.

Consequence: **"delegated ∧ ¬registered" in bean is not evidence of "unregistered on chain."** It is
also produced by bean's own incomplete seed. Gating the freeze on `isRegistered` without first
fixing the seed would drop genuinely registered, genuinely delegated stake out of
`ssTotalActiveStake` — an error in the opposite direction on the same consensus-critical
denominator, and one that would *lower* other pools' σ further.

Required order:

1. seed `registeredStake` from `SnapshotLoader.loadAccounts().keySet()` (the full account set,
   not the delegating subset);
2. *then* add the registration filter to `freezeLiveSnapshot`;
3. re-measure the 860 against the certified artifact — only then is the 18 % attributable.

`Regression_156_sigma7_bootstrap_registration_set_incomplete` pins the seed asymmetry and the
resulting indistinguishability.

**Checked and refuted along the way:** that Conway's combined register+delegate certs might fail to
register. Tags 11 and 13 both emit a `StakeRegistration` *and* a `PoolDelegation`, in that order
(`StakeDelegationCerts` §`decodeCertificates`). Not a contributor.

## 12. The offline fold replay — **the fold is exact; σ-7 is not fold drift** (task #33)

`Regression_156_sigma7_fold_replay_to_first_mark`, the measurement §8 row 1 named. Seed through the
**production** factory (`FullNodeMain.buildLedgerStateTracker` → `SnapshotLedgerStateFactory.build`),
fold node-1's own settled blocks out of a read-only copy of its `ImmutableDb` through the production
`LedgerStateTracker.applyBlock` (valid txs *and* phase-2-invalid collateral), cross the boundary so
`freezeLiveSnapshot` fires, diff the frozen mark against `CSD(643)`.

**Contiguity is proven, not assumed.** The replay picks its seed by chain linkage: the snapshot whose
own chain-point hash equals the `prev_hash` of the store's oldest retained block. Only 192842902
satisfies that, so only 192842902 can be folded without silently skipping real chain blocks — and a
skipped block loses its consumes as well as its produces, which would fabricate drift. The
192838212 seed the prior revision assumed is **not** the parent of node-1's chain store (§5's
correction note).

```
[replay-probe] immutable: blocks=82834 firstSlot=192842928 tipSlot=194544836
[replay-probe] seed 192838212: oldest stored block 192842928 is its direct successor: no
[replay-probe] seed 192842902: oldest stored block 192842928 is its direct successor: YES — GAP-FREE

[replay control-1] seeded credentials=2521799 (snapshot 2521799), divergences=0 netΔ=+0
[replay control-2] ZERO blocks folded: Σutxo=20600789961147498 Σreward=762284343740208
                   total=21363074304887706 | certified 21369326656204281 | Δ=-6252351316575 (-0.0293%)
[replay control-2] ZERO blocks H2: delegated-but-not-registered=0 carrying 0
[freeze-diag] mark for epoch 644: delegations=1347133 ΣutxoStake=20600847291853636
                   Σrewards=768479391797929 total=21369326683651565
[replay] folded 93 block(s) over (192842902, 192845645]; epoch 644; duplicate produces=0
[replay] mark: pools=2845 creds=1347133 total=21369326683651565
                   | certified CSD(643) total=21369326656204281 | Δ=+27447284 (+0.0000%)
[replay] H2: 0 of 1347133 frozen credentials delegated but NOT in registeredStake
[replay] per pool: 935 of 2845 differ, Σ|Δ|=27447284
```

**PROVEN:**

1. **The fold is exact to 1.3 × 10⁻⁹.** node-1's live `[freeze-diag]` for this very mark is
   +30 528 106 240 399 (+0.143 %, §9). The same seed and the same blocks, replayed offline, give
   **+27 447 284** — six orders of magnitude smaller. σ-7 is **not** produced by
   `applyTransaction` / `applyInvalidTransactionCollateral` / `freezeLiveSnapshot` over a correct
   seed. §5's conclusion "the seed is exact, so σ-7 is fold drift" does not follow: both halves of
   that disjunction were tested with a *fresh* overlay, and the live seed is not that (§13).
2. **The control is not vacuous.** The zero-block Δ is **−6 252 351 316 575** and the 93 blocks
   move it to +2.7e7 — the fold *closes* a 0.03 % gap rather than opening one. A harness that did
   nothing, or double-folded, could not produce that.
3. **H1's trigger does not fire.** Every output ref the 93 blocks produce is checked against the
   live incremental-stake index *before* the block is applied: **0 duplicates**.
4. **H2 contributes nothing here.** 0 delegated-but-unregistered credentials at the bootstrap and
   0 at the freeze, of 1 347 133 — so §8's 860 are accumulated later by the fold, not seeded.

**Open, and new:** the +27 447 284 residual (§8's new row). One-signed over 935 pools, 4.4 × 10⁻⁶ of
the boundary reward update; **INFERRED** reward-side, not attributed.

## 13. The trigger, named — `forEachLiveOutput` visits an output twice (task #33)

`Regression_156_sigma7_seed_double_visits_overlay_over_base`, at the source level, no evidence dir
needed. `SnapshotUtxoLsm.forEachLiveOutput` — the iteration `SnapshotLedgerStateFactory.build`'s
`snapshotUtxo.forEachLiveOutput(ls::seedUtxo)` drives — makes **two independent passes with no dedup
between them**:

1. the snapshot pass (`scanTable` over `tables`, or `base.forEach` on the snapshot-less net) emits
   every base entry, skipping it **only** when the overlay or the volatile net holds a `Tombstone`.
   An overlay `Present` does **not** suppress it;
2. `overlay.scanLive` then emits every live overlay entry **unconditionally**.

An outRef `Present` in both is emitted **twice**, and §11.1 makes that permanent: `byCredential.merge`
adds twice, `index.put` overwrites, so `consume` — driven by `index.remove` — subtracts once. The
credential keeps `+coin` in `ssTotalActiveStake` for the whole run and in every mark frozen from it.

**Reachable, and reached by an ordinary restart.** The state "live in both" is *a restart onto a
newer snapshot*: the overlay carries `Present` entries for outputs created after snapshot A, and
snapshot B — taken later — already contains those same outputs in its own tables.
`OverlayResumePolicy.decide` returns `FRESH_FOLD_FROM_SNAPSHOT` whenever the overlay is **not ahead**
of the base, and `FullNodeMain`'s handler for that case resets the overlay only when
`resume.slot() > basePoint.slot()` — so an overlay *behind* a newer snapshot is neither reset nor
deduped. The third test replays exactly that sequence end-to-end (run 1 folds a block into the
overlay and persists; run 2 reopens it against a later snapshot that also holds the created output)
and shows the ledger seed handing that credential **2×** its stake.

**Why this and not something else.** It reproduces σ-7's whole signature at once:

| σ-7 observation | this trigger |
|---|---|
| present already at the first self-frozen mark (§9) | it is a **seed**-time residue |
| permanent, constant across three marks 432 000 slots apart (§4) | §11.1: `consume` can subtract only once |
| **partial** per credential — 1.935–1.969, not 2.000 (§4) | only the outputs the overlay happened to hold are doubled |
| in the **UTxO** half, not the reward half (§7) | it is a UTxO-iteration defect |
| invisible to §5's seed test and to §12's replay | both seed over a **freshly created, empty** overlay |

**Not yet established:** the lovelace magnitude on node-1. That needs node-1's own `db/utxo` overlay
plus the snapshot it was opened against — neither is in the evidence set. Until then the mechanism
is proven and the arithmetic is not.

**Teeth.** The two `(−)` tests were re-run with a one-line dedup applied to `forEachLiveOutput`'s
overlay pass (`if (base != null && base.get(...).isPresent()) return;`): both **fail** (visit count
2 → 1) while the `(+)` control still passes. So they are sensitive to exactly the line blamed, and
the fix location is confirmed. The experiment was reverted; **no production code is changed here.**

**The fix is consensus-critical and owner-gated.** Three candidate layers, cheapest first:
reset an overlay that is *behind* the base (a `FullNodeMain` predicate change); dedup pass 2 against
pass 1 in `forEachLiveOutput`; make `IncrementalStake.produce` idempotent by ref (§11.1). The first
two are narrow; the third is defence in depth and is the one that also closes any future duplicate
source. All three change what a producer seeds, so none should land without owner sign-off and a
re-run of §12 plus the certified per-pool measurement.

## Cross-refs

- the superseded operational claims: the prior header-corpus σ-7 measurement (not retained in this
  repository; its category-error resolution stands)
- the saga map, σ-1…σ-6: [sigma-drift-saga](sigma-drift-saga.md)
- Gate 1 + the flip plan: [leadership-enforcement-flip](../../plan/leadership-enforcement-flip.md)
