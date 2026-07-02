---
type: Report
title: "Review - RocksDB backend promotion and correctness fixes"
---

# Review — RocksDB backend promotion & correctness fixes

**Branch reviewed:** `work/rocksdb-profile` @ `ab4a7af80`
**Fix commits:** `5c6a8d808` (close RocksDB promotion correctness gaps) · `ab4a7af80` (promote RocksDB backend selection)
**Baseline:** prior review was against `aee37cbf7`; this report covers the diff `aee37cbf7..ab4a7af80`.
**Method:** code-walk verification of each previously-reported finding (fixed-correctly / fixed-but-flawed / not-fixed), plus a scan of the fix commits for new issues. All file:line references are in this branch.

---

## TL;DR

Five of the six code findings are **fixed correctly**, with regression tests that genuinely fail against the old code — plus a bonus latent bug caught along the way. Nice work. Two items remain, and one of them is a readiness call rather than a code defect:

| # | Finding | Severity | Status |
|---|---------|----------|--------|
| 2 | Holder-count read-your-own-writes miscount | major | ✅ fixed correctly |
| 3 | `ASSET_SUPPLY` same read-your-own-writes idiom | minor–major | ✅ fixed correctly |
| 4 | Shutdown use-after-close SIGSEGV race | medium | ✅ fixed fully |
| 5 | `NEWEST` burned-asset cross-backend divergence | major | ✅ fixed correctly |
| — | Tie-break non-determinism at the limit boundary | minor | ✅ fixed correctly |
| 6 | LSM/InMemory leaderboard on the slow generic path | perf | ❌ not fixed (perf only) |
| 1 | DEX/handle/ledger projection bundle gap on reopen | structural | superseded 2026-07-02; see addendum |

New issue introduced by the fix: a **redundant full projection rebuild on every single-block rollback** (perf regression, hot path).

---

## Confirmed fixed

### #2 — Holder-count read-your-own-writes → correct
The block-apply path no longer mutates the holder/supply CFs per-mutation with batch-blind reads. Instead a new `BlockAssetDeltas` accumulates whole-block net deltas, flushed once:
- `createOutput`/`spendOutput` call `deltas.addHolder(asset, address, ±qty)`; `addHolder` (`RocksDbIndex.java:1742`) net-merges into a `Map` keyed by `assetAddressKey` (content-based `ByteKey`, `ByteKey.java:44`), dropping entries that net to zero.
- `flush` (`apply` → `RocksDbIndex.java:385`, `flushHolders` `:1770`) iterates the netted map, so each `ASSET_ADDRESS_QTY` key is **read once and written once** — no read-your-own-writes inside the flush.
- Holder **count** flips only on the *net* 0↔positive transition per `(asset,address)` (`:1784`), accumulated per-asset and applied via `applyHolderCount` (`:1795`, one read per asset).

Net behaviour, verified by walking the code: two distinct new holders → +2; two outputs to one address → +1 with summed qty; create+spend of one `(asset,address)` in a block → net 0, no count change. Rollback is sound — each CF+key is written at most once per block, so the undo journal captures exactly one pre-block value per key and reverse replay restores precisely (`rollbackTipOnce` `:564`).

**Bonus:** the same `BatchContext` pending-cache (`get` reads pending first, `:1671`) also fixed a *separate* latent bug — a same-block create-then-spend of one output was previously skipped because `db.get(MATCHES)` was batch-blind. Covered by `sameBlockCreateThenSpend`.

### #3 — `ASSET_SUPPLY` idiom → correct
`applyMint` now nets via `deltas.addSupply` (`:509`, `:1736`); `flushSupply` (`:1761`) reads each asset's supply once and writes `before + net`, so ≥2 mints of one asset in a block sum correctly. `ASSET_FIRST_MINT` is now `ctx.putIfAbsent` (`:518`) → min-slot-correct within and across blocks.

**Self-healing migration:** `SUPPLY_PROJECTION_VERSION` (`:353`) and `HOLDER_PROJECTION_VERSION` bumped 1→2 (`:112`) force a one-time rebuild from `MINT_HISTORY`/`MATCHES` on open, so any DB written by the buggy version is corrected automatically.

### #4 — Shutdown use-after-close SIGSEGV → fixed fully
A shared-monitor + guarded-close model:
- `close()` is now `synchronized` (`:1577`), idempotent, and sets `volatile boolean closed = true` (`:168`, `:1581`) **before** freeing handles/db. Because it takes the same monitor every native op holds, it blocks until in-flight readers finish — no interleave.
- `ensureOpen()` (`:1587`) sits at the two chokepoints every native op passes — `get()` (`:1351`) and `handle()` (`:1356`) — so no `db.get`/`newIterator` can reach a freed handle after close. Checked under the monitor (all readers hold `synchronized(index)`), so there's no check-then-use gap.
- Real drain: new `HttpServerRuntime.close()` (`HttpServerRuntime.java:38`) replaces `stop(0)` with `stop(1)` + executor `awaitTermination(10s)`, wired into all servers; `OgmiosWebSocketServer` got an equivalent inline drain. Shutdown ordering drains servers **before** `backend.close()` (`BeanIndexMain.java:156`).
- The previously-untraced Ogmios path is fine: its direct `rpc.tip()` reads an in-memory field; all native Ogmios reads go through `synchronized(index)`.

### #5 — `NEWEST` burned-asset divergence → correct
Generic `NEWEST` now filters `assetSupply > 0` (`AssetAnalytics.java:146`) to match the fast path (`RocksDbIndex.java:1104`) and the docstring (`:114`). TOP_SUPPLY and MOST_HOLDERS were already consistent. No remaining endpoint returns different leaderboard results across backends.

### Tie-break → correct
`compareAssetId` is now the secondary key in all three generic rankings (`AssetAnalytics.java:138/149/173`) and matches the fast-path comparators (`RocksDbIndex.java:1611/1614/1617`). `(primary, assetId)` is a total order, so the fast-path bounded top-K and the generic full-sort select the same `limit` rows in the same order.

---

## Remaining / action items

### A. Historical `#1` projection bundle gap on reopen  *(superseded 2026-07-02)*
`RocksDbBackendFactory.open` still passes `ProjectionSeed.EMPTY` (`RocksDbBackendFactory.java:35`) with no bundle load or rebuild path (unlike `LsmBackendFactory.validateProjectionBundle`). So `assembleRuntimeProjections` skips every restore (`BeanIndexMain.java:281,292-298,303`) and the node prints `projections=empty/degraded` (`:183`).

`ab4a7af80` removed the `--experimental-rocksdb` gate and relabels the backend "production-supported" (default backend is still `snapshot`; rocksdb stays opt-in via `--backend=rocksdb`). The effect: an operator selecting `--backend=rocksdb` gets **correct Tier-1** surfaces (UTxO / by-address / by-asset / supply / holders — exactly what #2/#3 fixed and serve fully) but **degraded Tier-2** (DEX / handle / ledger / governance) after any fresh start or reopen, with no way to reconstruct history-dependent state from live follow alone.

- If RocksDB is intended for Tier-1 / Koios-style serving, promotion is reasonable — but please make the Tier-2 limitation explicit in the operator docs (the `empty/degraded` startup line is the only current signal).
- If Tier-2 is in scope, the promotion is ahead of the readiness gate. The design for closing this (CBOR-bundle checkpoint + re-fold on open, reusing the LSM `ProjectionBundleStore`) is written up in `lode/plan/configurable-backend-rocksdb-projection-persistence.md` — happy to pair on it.

### B. New perf regression — redundant rebuilds on every rollback  *(recommend removing)*
`rollbackTipOnce` now calls `rebuildSupplyProjection()` + `rebuildHolderProjection()` on **every single-block rollback** (`RocksDbIndex.java:585-586`) — full scans of `MINT_HISTORY` and `MATCHES`. This is on a hot path (1-block rollbacks during normal fork-following) and is **logically redundant**: the new write path records exact previous values for `ASSET_SUPPLY`/`ASSET_ADDRESS_QTY`/`ASSET_HOLDER_COUNT` (`flushSupply`/`flushHolders`/`applyHolderCount` + `UndoOp` capture at `:1686/1692/1698`), so the undo-journal replay already restores them exactly — which we verified.

Suggestion: drop the two rebuilds from the per-rollback path and rely on the journal; keep the rebuild only for the version-bump migration path (which already exists). If they were added out of a journaling doubt, the review cleared that — but please confirm before removing.

### C. `#6` LSM/InMemory leaderboard still on the slow path  *(perf, optional)*
Only `RocksDbIndex` implements `AssetAnalytics.LeaderboardSource`; `LayeredLsmIndex` (`LayeredLsmIndex.java:44`) and `InMemoryIndex` (`InMemoryIndex.java:60`) still use generic `computeLeaderboard`, where `Comparator.comparing(index::assetSupply)` (`AssetAnalytics.java:137`) re-reads the backend per comparison. Harmless for InMemory (HashMap); a real per-comparison cost for LSM. Either give LSM a fast path, or — cheap and backend-agnostic — materialize each asset's sort key once before sorting. At minimum, document the asymmetry.

### D. Test gaps  *(small)*
The new suite is strong — `sameBlockTwoMintsTwoHolders` (`RocksDbIndexTest.java:372`, asserts `MOST_HOLDERS==2` and supply `==12`), `sameBlockCreateThenSpend` (`:389`), the projection-marker rebuild tests (`:124-176`), and the cross-backend `assertSameIndex` oracle (`:409`) all fail against the old code. Remaining gaps:
1. **Same-address qty-sum:** two outputs of one asset to the *same* address in one block → summed qty has no dedicated assertion.
2. **Tie-at-the-boundary:** no test builds more assets than `limit` with tied primary keys, so the new `compareAssetId` tie-break is effectively untested.
3. **Burned-`NEWEST` cross-backend:** `newestLeaderboardExcludesFullyBurnedAssets` runs on InMemory only; no fixture drives a fully-burned asset through `assertSameIndex` (RocksDB == InMemory).
4. **Concurrent close:** no regression test that reads concurrently during `close()` and asserts `IllegalStateException` rather than a crash — superseded 2026-07-02 by the synchronized native-surface regression suite.

---

## Note for the wider tree
Two of these issues are not specific to this branch — the `ASSET_SUPPLY` read-your-own-writes idiom and the shutdown use-after-close race also exist in the RocksDB backend on `master`. Your fixes resolve both; worth making sure they land on `master` (and that the `#2`/`#5` correctness fixes precede any merge that turns RocksDB on more widely).

## References
- Prior review baseline: `aee37cbf7`; this review: `ab4a7af80`.
- Projection-gap design: `lode/plan/configurable-backend-rocksdb-projection-persistence.md`.
- Readiness gate: `lode/plan/configurable-backend-rocksdb-follow-on.md` (§Production-Readiness Gate).

## Addendum — 2026-07-02

The structural projection-bundle gap called out above has since been closed on
`work/rocksdb-profile`: `RocksDbBackendFactory` restores valid projection bundles,
stale bundles replay from `ImmutableDB` via `RocksDbProjectionRepair`, explicit
`--rocksdb-repair-projections` is available, and live checkpoints are written
periodically plus on shutdown. The `idx.kalxas.com` preview bundle was repaired
and restarted on RocksDB with the temporary `BEAN_BACKEND=lsm` override removed.

The concurrent-close test gap has also been closed: `RocksDbIndex` now enforces
the monitor boundary on its public native-facing methods, with regression tests
for public method synchronization and mixed readers racing close.
