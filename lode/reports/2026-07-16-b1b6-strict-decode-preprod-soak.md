---
type: Report
title: "B1–B6 strict-decode reject-differential soak — real preprod ImmutableDb (zero false-rejects)"
date: 2026-07-16
---

# B1–B6 strict-decode soak vs a real preprod ImmutableDb

The enforce-flip gate for the 7 source-verified Workstream-B strict decode checks
(enforcement-flips runbook, not retained in this repository): a **zero-false-reject soak** that
replays real *settled* Conway history through the production lenient decode and runs each strict
`StrictCborReader` check alongside (monitor-mode). Settled history is network-accepted, so **any**
strict firing on it is a false-reject to fix before enforce.

This is the soak the 2026-07-15 review + its handoff called for; it was infra-blocked locally (no
full-history ImmutableDb) until it was run on `aarch64-darwin-1.lan`, which holds a real from-genesis
preprod ImmutableDb.

## Setup

- Host: `aarch64-darwin-1.lan`. Corpus: `/Users/angerman/bean-soak-data/preprod/immutable` — a real
  preprod ImmutableDb, 5854 `.chunk` files (`00000`–`05861`, 16 GB, genesis→tip).
- Code: `master` @ `2e82f7a1d` (pushed to the box as `soak-b1b6`; worktree `bean-soak-b1b6`).
- Chunk selection: the harness reads the first *N* sorted chunks, but preprod's early chunks are
  Byron/Shelley (no Conway txs), so the **most recent 400 chunks** (`05454`–`05861`, all Conway)
  were symlinked into a soak dir and read with `-Dcardano.bean.strictdiff.chunks=400`.
- Command (per [CLAUDE.md](../../CLAUDE.md), through nix):
  `nix develop -c gradle :ledger-conway:integrationTest --tests '*Strict*IT' --tests
  '*RejectDifferentialHarnessIT' -Dcardano.bean.strictdiff.immutable=<dir>
  -Dcardano.bean.strictdiff.chunks=400`.

## Result — 0 false-rejects over 348,142 real settled txs

All 7 `zeroDivergencesOverARealImmutableDb` soak tests **ran** (skipped=0) and **passed**:

```
immutable soak: conwayBlocks=341651 bodies=348142 lenientRejected=0 divergences=0
```

| Check (finding) | soak corpus | divergences | negative fixture fires? |
|---|---|---|---|
| B2 mint nonZeroInt64 | 348,142 bodies | **0** | ✓ `integer out of signed 64-bit range` |
| B2 donation positive_coin | 348,142 bodies | **0** | ✓ `expected positive_coin (≥ 1) but found 0` |
| B3 multiasset dup-keys | 348,142 witness sets | **0** | ✓ `duplicate byte-string key 0x41` |
| B4 ref-script strict | 348,142 bodies | **0** | ✓ 5 malformed refs (bad discriminant/arity/underflow/trailing) |
| B5 tx-arity | 348,142 envelopes | **0** | ✓ |
| redeemer-tag enum | 348,142 bodies | **0** | ✓ |
| block parallel-vectors | 341,651 blocks | **0** | ✓ |

- **Zero divergences** = not one of the 7 strict checks false-rejected any of the 348,142 real
  settled preprod transactions across 341,651 Conway blocks.
- The `bodies=1 … divergences=1` unit lines are the negative fixtures: each check **fires** on a
  deliberately-malformed body, proving it is not vacuously green.

### Comprehensive batched soak — full Conway range (3.0M txs, 0 divergences)

A single 2400-chunk pass OOMs (the harness accumulates all blocks in memory), so the full Conway
range was soaked in **six 400-chunk windows** (`03454`–`05861`) and aggregated. Every window, every
check: **0 divergences**.

| window (chunks) | Conway blocks | tx bodies | divergences |
|---|---|---|---|
| 05454–05861 | 341,651 | 348,142 | 0 |
| 05054–05453 | 313,316 | 596,558 | 0 |
| 04654–05053 | 362,236 | 425,818 | 0 |
| 04254–04653 | 342,487 | 519,181 | 0 |
| 03854–04253 | 323,420 | 652,885 | 0 |
| 03454–03853 | 330,528 | 481,524 | 0 |
| **total** | **2,013,638** | **3,024,108** | **0** |

**Zero false-rejects across 3,024,108 real settled preprod transactions / 2,013,638 Conway blocks**,
spanning the full Conway era (not just the recent tip) — for all 7 checks simultaneously. This is the
strongest form of the settled-history predicate short of a from-genesis full replay.

## What this unblocks — and what it does NOT

This is the **evidence** for the enforce flip, not the flip. Per the work order and
the enforcement-flips runbook (not retained in this repository): **no consensus-enforcement flip on the
review/soak alone, and never autonomously.** The soak clears the "zero false-rejects over settled
history" predicate for all 7 checks; flipping any of them from monitor to reject stays an
owner-gated decision (and B2's validity-slot / ExUnits numerics + the input/redeemer-index remain
correctly *un-narrowed* — Word64, not bounded — per the source-verification, so they are not in this
set). See [b1-b6-reject-differential-harness-and-input-index-unsound] for the per-check source
verification against cardano-ledger.

## Reproduce

```
git push aarch64-darwin-1.lan:/Users/angerman/Projects/cardano-bean <sha>:refs/heads/soak
ssh aarch64-darwin-1.lan 'cd /Users/angerman/Projects/cardano-bean && git worktree add ../bean-soak soak'
# symlink the recent Conway chunks into a dir, then:
ssh aarch64-darwin-1.lan 'cd /Users/angerman/Projects/bean-soak && nix develop -c gradle \
  :ledger-conway:integrationTest --tests "*Strict*IT" --tests "*RejectDifferentialHarnessIT" \
  -Dcardano.bean.strictdiff.immutable=<conway-chunk-dir> -Dcardano.bean.strictdiff.chunks=<N>'
```
