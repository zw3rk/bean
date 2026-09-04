# 17 — Historical replay: where the current source no longer describes the chain

A node syncing from genesis re-executes every block ever made, under the rules that were
in force when that block was made. The current source describes the *current* rules.
Wherever a rule changed without a protocol-version gate — a refactor, a bug fix, a
"cleanup" — the code no longer describes what the chain contains, and an implementation
built from today's source computes a different answer for historical blocks.

This file catalogues those divergences. It is the result of a dedicated git-archaeology
pass over:

- `/Users/angerman/Projects/iohk/cardano-ledger` at `a8202cd7f3`
- `/Users/angerman/Projects/iohk/ouroboros-consensus` at `0ce94ef21`

Method: `git log -S` on removed predicates, deleted `HardForks.*`/`SoftForks.*` switches
and vanished `pvMajor`/`natVersion @N`/`ifDecoderVersionAtLeast` comparisons;
`git log --diff-filter=D` for deleted modules; and a read of every commit whose subject
says *fix, bug, correct, refactor, cleanup, simplify, unify, remove, dead code, rewrite*
while touching a rule, a predicate, an encoder/decoder or an arithmetic function. Every
hash below was checked with `git merge-base --is-ancestor <c> HEAD`; only commits that
are ancestors of `master` are reported.

## Mainnet era ⇄ protocol-major map used throughout

| Protocol major | Era | Mainnet start |
|---|---|---|
| 0–1 | Byron | 2017-09-23 (genesis) |
| 2 | Shelley | epoch 208, 2020-07-29 |
| 3 | Allegra | epoch 236, 2020-12-16 |
| 4 | Mary | epoch 251, 2021-03-01 |
| 5 | Alonzo | epoch 290, 2021-09-12 |
| 6 | Alonzo (intra-era) | ~epoch 298, 2021-10 — **exact boundary unverified offline** |
| 7 | Babbage | epoch 365, 2022-09-22 |
| 8 | Babbage ("Valentine") | epoch 394, 2023-02-14 |
| 9 | Conway | epoch 507, 2024-09-01 |
| 10 | Conway | 2025-01-29 |
| 11 | Conway | later |
| 12 | Dijkstra | not on mainnet |

Two structural facts that make this hunt necessary:

1. `Cardano/Ledger/Shelley/HardForks.hs` **no longer exists** (deleted by `91ecd56d83`,
   2025-06-02, "Move HardFork triggers to respective Era modules"). Grepping the current
   tree for `HardForks.` finds nothing, so the *only* record of the switches that were
   deleted rather than moved is `git log`.
2. Several genuine protocol-version gates have been re-expressed as **era dispatch**
   (a `BabbageEra` instance vs a `ConwayEra` instance). Those are behaviour-preserving on
   mainnet — era ⇔ protocol-major is a bijection except inside Alonzo (5,6), Babbage (7,8)
   and Conway (9,10,11) — but they make the gate invisible to a `pvMajor` grep, and a
   reimplementer with one code path per *rule* rather than one per *era* will get them
   wrong. HIS-14 is the worked example.

Cross-references: the three previously known findings of exactly this shape are
FEE-46 / UTX-13 (Mary min-UTxO `pointwise (<)`, `3c1740839c`), UTX-17
(`TooManyCollateralInputs`, `546b83dd5f`) and RWD-24 / the `allowScriptStakeCredsToEarnRewards`
and `forgoPointerAddressResolution` switch removals in `03-rewards-epoch-boundary.md`.
They are not repeated here.

---
