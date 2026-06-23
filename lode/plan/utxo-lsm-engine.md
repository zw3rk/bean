---
type: Plan
title: "UTxO LSM storage engine — implementation plan"
---

# UTxO LSM storage engine — implementation plan

> **Purpose.** Turn bean's UTxO storage from "one immutable base + an unbounded
> on-heap overlay" into the **layered LSM engine** of
> [ADR-0022](../decisions/0022-layered-utxo-storage-engine.md): a dependency-free,
> byte-leaf, `MemorySegment`-backed log-structured merge store whose heap is
> bounded by a memtable budget, not by the UTxO size. This unblocks ADR-0010
> Stage 5 (RSS-bounded full sync) and from-genesis-to-tip at scale, and lays the
> handle-shaped foundation for applying Leios.
>
> **Decisions:** [ADR-0022](../decisions/0022-layered-utxo-storage-engine.md)
> (engine) · [ADR-0010](../decisions/0010-off-heap-ledger-storage.md) (the base it
> generalises) · [ADR-0008](../decisions/0008-confine-native-access.md) (native
> confinement). **Research:**
> [`lode/research/storage/utxo-offloading.md`](../research/storage/utxo-offloading.md).
>
> **Status:** Planned. L1 (Stages 0–5) is buildable now and is the milestone work.
> L2/L4/L3 are designed with clean seams and gated to their own milestones.

---

## 1. Why now — the current state (re-verify before starting)

| # | Fact | Re-check |
|---|------|----------|
| 1 | `RawUtxoStore` **is already an immutable sorted run** (`utxo.idx` over `utxo.dat`, mmap, O(log n) `get`). | `sed -n '37,62p' storage/.../RawUtxoStore.java` |
| 2 | `SnapshotUtxo` **is already a memtable** — `created` (`ConcurrentHashMap`) + `spent` (`newKeySet`) + bounded `history` (k). | `grep -n 'created\|spent\|history\|PERSIST_EVERY\|SECURITY_PARAM_K' node-app/.../localclient/SnapshotUtxo.java` |
| 3 | `created`/`spent` are **unbounded** — never folded into the base; only `history` is bounded to k. | `SnapshotUtxo.java:77,79,254-257` (history trimmed; created/spent not) |
| 4 | Base rebuild is **O(n)/wholesale** — only on re-snapshot (`tables` newer than `utxo.idx`). | `grep -n 'RawUtxoBootstrap.fromTables\|RawUtxoStore.open' node-app/.../FullNodeMain.java` |
| 5 | `storage` still has a `ledger-conway` back-edge **only** via the deprecated `MmappedUtxo`. | `grep -n 'ledger-conway' storage/build.gradle.kts`; `grep -lr 'ledger.conway' storage/src/main` ⇒ `MmappedUtxo` only |
| 6 | No `-Xmx` / `MaxDirectMemorySize` set anywhere — footprint relies on OS-paged mmap. | `grep -rn 'Xmx\|MaxDirectMemory' build.gradle* */build.gradle.kts scripts Makefile flake.nix` |

The blocker in one line: **a long sync grows `created`/`spent` to millions of
entries on the heap.** The fix is the LSM *flush* — fold the settled (≥k-deep) part
of the memtable into immutable on-disk runs and evict it from the heap.

## 2. Target architecture

| Layer | Module | Responsibility | Built from |
|---|---|---|---|
| **L0** durable block log | `storage` | Source of truth **and** the WAL. Chunked block CBOR (ADR-0020) + a `txid→(chunk,offset,len)` index. Prunable. | `ImmutableDb` (+ new txid index) |
| **L1** live-UTxO LSM | `storage` (byte-leaf) | memtable → bloom-filtered sorted **runs** → incremental tiered **compaction**; values copied (raw era-agnostic TxOut bytes); newest-wins, pluggable resolve; recovery-by-replay. | `RawUtxoStore` → `UtxoRun`; overlay → `MemTable`; new `LsmUtxoStore` |
| **L2** versioned handles | `storage`/`consensus` | CoW ledger states over shared runs (the k-fork window; Leios speculative states). | generalise the single handle |
| **L3** indexer projections | `bean-index` (ADR-0011) | optional, deployment-gated `addr→TxIn`/history; offset-refs into full-archive L0. | new sorted-run indexes |
| **L4** bounded cache | `storage` | hard RAM budget independent of the OS page cache (Coutts R8); strategy: mmap-all vs bounded-cache+positional-read. | new |

## 3. Locked design choices (rationale in ADR-0022)

- **Copy values in L1** (prune-safe, tight cold reads); offset-refs only in L3.
- **Stability flush now** (≥k → immutable run); **budget flush** (slot-range-tagged
  discardable runs) for Leios.
- **Recovery by replay** from L0 (no separate UTxO WAL).
- **Immutable runs + single-writer memtable + `AtomicReference<View>` swap +
  background compaction** — lock-free reads, virtual-thread-native.
- **Bloom `k` hashes from txId bit-slices** (keys are Blake2b hashes — free).
- **`resolve` pluggable** (newest-wins now; monoidal seam for stake-on-disk later).
- **Handle-shaped read/write API from day one** (one handle now → many at L2).

## 4. Staged implementation

Each stage is **test-first** (rule 0; +/- and a regression test per rule 4/8/9):
the failing test is written and committed before the code that makes it pass. Files
stay < 1000 lines. `storage` stays byte-oriented (no ledger imports).

### Stage 0 — Guardrails: prove the blocker, build the harness *(no behaviour change)*
- **Goal.** A failing, measurable baseline + an RSS/heap harness.
- **Tests-first.**
  - `node-app/.../regression/Regression_utxo_overlay_unbounded_*`: follow `N ≫ k`
    synthetic blocks; assert today `created.size()+spent.size()` grows `O(N)`
    (fails the future bound) — the regression that proves the gap.
  - extend `scripts/soak-crosscheck.sh` to sample RSS + JVM heap into a timeseries.
- **Gate.** Baseline test demonstrates unbounded growth; harness emits RSS/heap CSV;
  ADR-0022 accepted. `make verify-rules` green.

### Stage 1 — `UtxoRun`: bloom-filtered, tombstone-aware immutable run *(storage)*
- **Goal.** Generalise `RawUtxoStore` into one LSM run.
- **Tests-first** (`storage/src/test`, `storage/src/propertyTest`).
  - bloom **never false-negatives** (jqwik over random key sets);
  - measured FPR ≈ target at the ~10 bits/key budget;
  - 3-state `get` → `Present|Tombstone|Absent` (sealed); tombstone shadows a value;
  - `open` rejects truncated / bad-magic / short index (negative).
- **Impl.** Add `run-NNNN.bloom` sidecar (m,k,bits) built during write; tombstone
  flag (sentinel `len`); `sealed interface Lookup { Present|Tombstone|Absent }`;
  double-hash bloom off the 40-byte key. Keep `build`/`open`/`get` back-compatible
  (the existing base opens as a run).
- **Gate.** `make test MODULE=storage` + property tests green; `UtxoRun` < 1000 LOC.

### Stage 2 — `MemTable` + `LsmUtxoStore`: read/write/flush core *(storage)*
- **Goal.** The engine: a memtable over an ordered run list, with a stability flush.
- **Tests-first.**
  - **differential vs a `HashMap` oracle** over randomised `put/delete/flush`
    schedules (jqwik) — `get` merges memtable + runs newest-wins;
  - flush produces a run **equal to** the flushed memtable slice;
  - **heap bound**: a synthetic stream of `N ≫ k` blocks keeps the memtable ≤ budget
    (the Stage-0 baseline, now satisfied at this layer).
- **Impl.** `MemTable` = slot-tagged sorted map `key → Optional<byte[]>`
  (`ConcurrentSkipListMap`); `LsmUtxoStore` = `AtomicReference<View(memtable,
  List<UtxoRun>)>` + `put/delete/get(Lookup)/flush()`; flush moves the ≥k-settled
  prefix into a new `UtxoRun`, swaps the View, drops it from the memtable. Expose
  `highestFlushedSlot()` for recovery.
- **Gate.** storage property/unit green; heap-bound assertion green; reads lock-free
  (no `synchronized` on the read path).

### Stage 3 — Incremental tiered compaction + durable manifest *(storage)*
- **Goal.** Bound run count and per-block work; crash-consistent run set.
- **Tests-first.**
  - k-way merge **vs oracle** (newest-wins, tombstones dropped at the oldest tier,
    space reclaimed);
  - **bounded work**: per compaction step processes ≤ a key budget (assert);
  - **crash recovery**: kill before the manifest swap ⇒ orphan run discarded on
    open, state intact (`Regression_compaction_crash_*`).
- **Impl.** Tiered levels (size-ratio `T`); a background virtual-thread scheduler
  merges a tier when it exceeds `T` runs; atomic manifest (temp + rename) listing
  live runs (level, slot-range); discard runs absent from the manifest on open.
- **Gate.** A long synthetic stream keeps run-count and per-block compaction work
  **bounded** (asserted); kill-test recovers; storage green.

### Stage 4 — Wire behind `SnapshotUtxo` + validation; retire `MmappedUtxo` *(node-app/storage)*
- **Goal.** The live node uses the engine; byte-leaf restored; the heap blocker fixed.
- **Status — code DELIVERED, live cutover GATED.**
  - ✅ **Retired** `MmappedUtxo` + `LedgerDbBlockSink`; dropped `storage`'s
    `implementation(project(":ledger-conway"))` → `storage` is a byte-leaf again.
  - ✅ **Engine integration API**: `LsmUtxoStore.bootstrap` / `scanLive` / `lookup` /
    `memtableGet` / `removeUnflushed` (+ tests).
  - ✅ **`SnapshotUtxoLsm`** (node-app): the engine-backed live UTxO — immutable
    `RawUtxoStore` base unchanged, post-snapshot activity in an `LsmUtxoStore` overlay
    whose memtable flushes every N blocks so heap stays bounded to the window.
    Delivered as a **new class alongside the proven `SnapshotUtxo`** (untouched).
    Verified by a synthetic apply/spend/create/rollback/idempotence test + a
    bounded-heap test (memtable ~window across 200 blocks; runs accumulate).
  - ✅ **`FullNodeMain` cutover behind `--lsm-utxo`** (default = proven path): both
    live-UTxO paths coexist behind a shared `SnapshotUtxoView` interface
    (`SnapshotNodeQueryState`/`FullNodeMain` are agnostic). The LSM path builds the
    overlay (`fresh ? open : create` under `db/<net>/utxo-overlay-lsm`), resumes from
    `resumePoint()`, checkpoints `db/<net>/utxo-overlay-point`, closes the overlay on
    shutdown.
  - ✅ **Bitrot guard:** `UtxoViewConformanceTest` runs the same snapshot base +
    applied block + rollback through **both** impls and asserts identical
    `(txin→txout)` result sets for `byTxIn`/`byAddress` — fails the build if they
    drift. (Map entry order is left to the live soak; the guard compares logical maps.)
  - ⏳ **GATED (operational):** run the node with `--lsm-utxo` against a snapshot →
    **`make verify-n2c-cli` + soak byte-exact + RSS < 1 GB** full Preview/Preprod /
    from-genesis sync (`scripts/rss-sample.sh`). On pass: **flip the default to
    `--lsm-utxo`, delete the proven `SnapshotUtxo` + its tests** (one path again, no
    lasting bitrot surface) — the `SnapshotUtxoTest` persistence-resume assertions are
    retired then (the engine model's resume = highest-flushed point + replay), with
    owner sign-off.

### Stage 5 — recovery-by-replay + from-genesis-to-tip gate *(storage/node-app)*
- **Goal.** Close the from-genesis "to-tip at scale (off-heap)" blocker; durable resume.
- **Status.**
  - ✅ **Recovery-by-replay** — the engine exposes `highestFlushedSlot()`; the durable
    block log (L0 `ImmutableDb`) is the WAL. `SnapshotUtxoLsm.persist()` flushes the
    overlay + checkpoints the resume point; a restart reopens the runs and resumes from
    it, with the idempotent apply guard skipping already-applied blocks. Verified by
    `SnapshotUtxoLsmTest.persistAndReopenRecoversTheLiveState` (persist → reopen →
    resume keeps spends/creates durable).
  - ✅ **From-genesis bounded heap** — achieved by the engine itself (the memtable
    flushes; heap is bounded to the window, not chain length). The live gate (below)
    is the operational confirmation.
  - ⏳ **GATED (operational):** from-genesis multi-era sync to a deep height with **RSS
    bounded by config (not chain length)** + **0 ledger violations** — runs on a perf
    box via `scripts/rss-sample.sh` + the existing validating engine; depends on the
    Stage-4 `FullNodeMain` cutover.
- **Reclassified → L3 (indexer, [ADR-0011](../decisions/0011-bean-index-component.md)):**
  the `txid → (chunk, offset, len)` index. It is **ledger-aware** (computing a txid means
  parsing each block's txs — `ConwayTx.txId`), so it cannot live in the byte-leaf
  `storage`; it is an indexer projection (built by `node-app`/`bean-index` over a
  sorted-run index, reusing `UtxoRun`'s format with `key = txid`), and is not needed by
  the core heap-offloading path. Tracked under L3.

### Future L2 — Leios handles *(consensus / `leios-m8`; M9.x)*
- **Goal.** Apply (not just relay) Leios at TPS.
- **Design.** Many CoW handles `(shared run list, small private overlay)` over the
  engine; fork = clone the small overlay (O(overlay)); **budget flush** with
  slot-range-tagged discardable runs; conflict resolution at EB certification drops
  losing overlays.
- **Gate.** Apply magic-164 IB/EB ledger at the target TPS with bounded heap; result
  byte-exact vs the Leios oracle. Mirror cardano-node V2 `duplicate` semantics.

### Future L4 — bounded cache *(constrained deployments)*
- **Goal.** Hard RAM budget independent of the OS page cache (Coutts R8).
- **Design.** Data-access strategy: `mmap-all` (default, perf boxes) vs
  `bounded-cache + positional-read` (byte-budget LRU; constrained/ARM boxes). mmap
  the index/bloom always.
- **Gate.** Hard RSS budget honoured on a memory-capped box; throughput within a set
  % of the mmap path.

### Future L3 — indexer projections *(`bean-index`, ADR-0011)*
- **Goal.** Sub-linear `query utxo --address` + history; opt-in.
- **Design.** Sorted-run secondary indexes (`paymentCred→TxIn`, `stakeCred→TxIn`,
  history) with **offset-refs into full-archive L0**; deployment-gated (a relay/SPO
  builds none).
- **Gate.** by-address query sub-linear and byte-exact; off by default.

## 5. Quality-gate summary

| Stage | Primary gate | Command / metric |
|---|---|---|
| 0 | blocker proven + harness | baseline test fails as designed; RSS/heap CSV emitted |
| 1 | run + bloom correct | `make test MODULE=storage`; bloom no-false-negative (jqwik) |
| 2 | engine merges + heap bound | differential-vs-oracle green; memtable ≤ budget under `N≫k` |
| 3 | compaction bounded + crash-safe | per-step work ≤ budget; kill-before-manifest recovers |
| 4 | live, byte-exact, RSS-bounded | `make verify-rules` + `verify-n2c-cli` + soak byte-exact + **RSS < 1 GB** |
| 5 | from-genesis at scale | to-tip with RSS bounded by config; 0 ledger violations |
| L2 | apply Leios at TPS | magic-164 IB/EB applied, bounded heap, byte-exact |
| L4 | hard RAM budget | RSS budget honoured on a capped box |
| L3 | sub-linear indexer | by-address sub-linear + byte-exact, opt-in |

Every stage also satisfies the **Definition of Done**: red→green→refactor; +/-
tests; regression test for any bug; Apache-2.0 header; no banned trailers; `lode/`
updated; `nix develop -c make verify-rules` green.

## 6. Risks & rollback

- **Behaviour-preserving wiring (Stage 4).** `SnapshotUtxo` is oracle-proven; the
  delegation must keep N2C byte-exact. Mitigation: build + property-test the engine
  in isolation (Stages 1–3) before rewiring; keep the byte-exact gate as the
  acceptance test; the swap is one `AtomicReference` cutover, revertable.
- **Compaction correctness.** Tombstone/newest-wins bugs corrupt the UTxO silently.
  Mitigation: differential-vs-oracle property tests are the primary defence; the
  live byte-exact-vs-stock-node soak is the backstop.
- **mmap RSS on constrained boxes.** Until L4, RSS includes reclaimable mapped
  pages. Mitigation: measure on the perf box first; L4 adds the hard-budget path.
- **Scope creep into L2/L3/L4.** Mitigation: ship L1 (Stages 0–5) behind its gates
  first; L2/L3/L4 are separately milestone-gated.

## 7. Module-boundary & rule compliance

- `storage` stays a **byte-leaf**; Stage 4 removes its only `ledger-conway`
  back-edge (`MmappedUtxo`) — converges with
  [`module-boundaries-refactor.md`](module-boundaries-refactor.md).
- Native access (`--enable-native-access`) confined to `storage` +
  `crypto-ffi-sodium` (ADR-0008).
- No new runtime dependency (build-own storage; crypto-only deps).
- Functional/immutable style: immutable runs + records; `byte[]` defensively
  cloned; `Optional`/sealed results; the memtable is the one documented mutable
  surface (single writer).
