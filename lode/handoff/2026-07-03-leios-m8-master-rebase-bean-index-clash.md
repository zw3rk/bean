---
type: Report
title: leios-m8 → master rebase — paused at bean-index leios-index architecture clash
date: 2026-07-03
---

## Landing state

- **Branch:** `leios-m8` @ `44f90a769` (backup: `backup/leios-m8-pre-rebase-20260703`, same sha).
- **Rebase onto master (`0ff9f2b80`):** **PAUSED at 99/257** in the `wobbly-tumbling-treasure`
  worktree. 98 commits applied cleanly; `BeanIndexMain.java` resolved and staged; 5 bean-index files
  still conflicted (see Blocker).
- **Divergence:** leios-m8 was 257 ahead of master; master 82 ahead of the merge-base (`9906178a0`),
  touching 250 files. leios-m8 forked from an **old** master and added Leios; master evolved heavily
  since (bean-index RocksDB/projections/sentry/anchor, node-app) **and** grew its **own** staged
  Leios work.
- **Not pushed, not merged.** Do NOT ff leios-m8 into master.

## Blocker (the decision needed)

`bean-index/src/main/java/com/zw3rk/bean/index/leios/` contains **two independent leios-index
designs** — an architecture decision, not a mechanical merge:

| | master | leios-m8 |
|---|---|---|
| storage | `LeiosIndex` interface + `InMemoryLeiosIndex` | `LeiosEbIndex` (concrete) |
| ingest | `LeiosChainProjector` (projects) | `LeiosEbSink` (event sink) |
| wire boundary | adapter → `LeiosEb` | `LeiosWireAdapter` → `EbRecord`/`VoteRecord` |
| on-chain certs | `RbLeios` / projector | `OnChainLeiosIndex` (Phase C) |
| maturity | "staged readiness" (teammate's parallel build) | deployed, full Phase A/B/C (live `queryLeios/*` on idx.kalxas.com) |

- **Conceptually ~90% the same thing built twice** (both index EBs + votes + EB tx-refs + on-chain
  cert presence + per-EB decode-rate, fed by an EB follower through a wire adapter).
- **Hard name collision:** both define `index.leios.LeiosEbFollower` (same FQN → cannot coexist as-is;
  one must be renamed to keep both).
- **Shared ingest wiring** (`CardanoBlockDecode`, `N2nBlockSource`, `ImmutableDbBackfill`,
  `IngestBlock`, `DijkstraIngestTest`) is written against **one** design each; keeping both behind a
  flag needs those dual-wired, not just a boolean.
- **Whose call:** the teammate owns master's design; picking one (or a flag) needs their sign-off.
  Likely keeper = leios-m8's (deployed + complete); master's interface-abstraction ideas fold in.

## Resolution pattern already used (safe, for the wire layer 3→98)

- **network-protocols / network-mux leios-touched files → take leios-m8 (`--theirs`)**, verified
  self-consistent + test coverage preserved: `MiniProtocolId` (id sets identical, comment-only),
  `Mux` (comment-only), `BlockHeader`/`BlockView` (+tests; leios-m8's `decode`/`decodeConway`/
  `decodeDijkstra` API is self-consistent — no `decodePraos`; `BlockView` calls its own API),
  `BlockFetchCodecTest` (Dijkstra coverage relocated to `BlockViewDijkstraTest`, verified present),
  the `leios/` package.
- **bean-index → 3-way merge** (master's non-Leios evolution + leios-m8's Leios delta): the per-commit
  Leios delta is small (e.g. commit-99 `BeanIndexMain` = one line `ImmutableDbBackfill.conway()` →
  `cardano()` + comment; **done, staged**). It is the **leios/ package architecture clash** above that
  blocks the rest, not the wiring size.

## Recovery / resume commands

- **Abort (restore clean leios-m8):** `git rebase --abort` → leios-m8 back at `44f90a769`. The
  wire-layer redo is cheap (mechanical; the loop below).
- **Backup:** `backup/leios-m8-pre-rebase-20260703` (delete once resolved).
- **Re-run the wire-layer auto-resolve loop** (from a fresh `git rebase master`): for each stop, if
  all conflicts match `/leios/|MiniProtocolId|/mux/Mux|chainsync/BlockHeader|blockfetch/BlockView|
  blockfetch/BlockFetchCodec` → `git checkout --theirs` + `git add` each, else stop for review.
  (worktree rebase state lives at `$(git rev-parse --git-path rebase-merge)`, NOT `.git/rebase-merge`.)

## Next safe move

1. **Decide the leios-index architecture** with the teammate (keep leios-m8's / keep master's / flag
   both after renaming `LeiosEbFollower`). Then resume the rebase from 99/257 with that decision.
2. **Independent of the rebase:** deploy the **EB feature** (EB1/EB2/EB3 already on leios-m8 @
   `44f90a769`) — it is pure node-app and needs none of the bean-index reconciliation. Rebuild the
   bundle + run the darwin-2 magic-164 producer with `--leios-wire demo`, verify EBs are fetched
   (ledger drain is a no-op on the synthetic prototype). See [[leios-fetch-announce-implemented]].

## Do NOT claim

- The rebase is **not** complete or verified. 98/257 applied is a wire-layer partial; no build/test
  has been run on the rebased result. leios-m8 remains at `44f90a769` until the rebase finishes.
