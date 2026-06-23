---
type: Research
title: "UTxO offloading across Cardano nodes — why LSM, and what it means for bean"
---

# UTxO offloading across Cardano nodes — why LSM, and what it means for bean

> Cross-validated research backing [ADR-0022](../../decisions/0022-layered-utxo-storage-engine.md)
> and [`lode/plan/utxo-lsm-engine.md`](../../plan/utxo-lsm-engine.md). cardano-node
> claims were re-grounded against **upstream GitHub** (not the local checkout);
> Amaru/Dingo against their upstream repos. Each load-bearing claim has a source.

## 1. cardano-node / ouroboros-consensus — UTxO-HD and why LSM

**Data model.** UTxO-HD factors the large `TxIn → TxOut` map out of `LedgerState`
into **ledger tables** held on disk. V1 (`DbChangelog`) keeps an immutable on-disk
**anchor** + an in-memory **sequence of per-block diffs** for the last ~k blocks;
reads = *rewind keys to anchor → read backing store → forward through diffs*;
rollback = drop diffs; **flush** = once the volatile window exceeds k, write the
oldest diffs to the backing store. V2 abandons the diff sequence: each state is a
small `EmptyMK` value + a `LedgerTablesHandle` into the on-disk store, and forks are
made by **O(1) copy-on-write `duplicate`** of the handle.

**Backing stores.** InMemory (`TVar Map`), **LMDB** (B+-tree, single-writer), and
the newer **LSM-tree** (V2). The UTxO TxOut is stored as raw `MemPack`-encoded
bytes (copied — *not* an offset into a block).

**Why LSM ≻ LMDB — the eight reasons** (Duncan Coutts, *"Storing the Cardano ledger
state on disk: requirements for high performance backend"*, v1.0 April 2025;
upstream `IntersectMBO/ouroboros-consensus/docs/tech-reports/utxo-db-lsm/utxo-db-lsm.tex`).
The report states the LMDB backend "has *none* of these characteristics":

1. **Write-optimised** — UTxO is write-heavy (1:1:1 ins/del/lookup). B-tree
   insert/delete = 2 I/O; LSM ≈ **0.1 I/O** (batched, merge-amortised). Model:
   write-optimised ≈ `2.8·tps + 0.24·|stake|/epochsec` IOPS vs read-optimised
   `18·tps + 2.13·…`.
2. **Parallel I/O** — NVMe gives 10–35× IOPS at QD32; "the LMDB backend is serial."
3. **Monoidal updates (blind upsert)** — needed to put the *stake distribution* on
   disk without a read-before-write; "LMDB … does not support monoidal updates."
4. **O(log n) snapshots** — LMDB snapshot = full **O(n)** file copy → epoch-boundary
   stalls; LSM runs are immutable files → cheap.
5. **O(log n) merges** — credit per-epoch rewards into n accounts without an O(n)
   epoch-boundary pause.
6. **Multiple *writable* on-disk versions** — "LMDB and RocksDB support multiple
   read-only snapshots, but not writable ones." Eliminates V1's diff sequence and
   its memory blow-up (see §3).
7. **I/O fault testing** — the LMDB C lib can't run in Haskell's `io-sim`/`fs-sim`.
8. **Memory budget independent of the OS page cache** — LMDB "works" only while the
   UTxO fits the page cache; past that it degrades.

**The `lsm-tree` library** (`IntersectMBO/lsm-tree`, by Well-Typed for the Cardano
Development Foundation / Intersect) — verified verbatim from its README: point
lookup/insert/delete, **range lookups**, **monoidal upserts**, **cheap table
duplication** (CoW), `union`/**`incrementalUnion`**, **named snapshots**, and a
configurable memory budget (`confWriteBufferAlloc`, `confBloomFilterAlloc`,
`confDiskCachePolicy`). The load-bearing latency property:

> *"Using the `Incremental` merge schedule, runs can be partially merged … This
> aligns the worst-case and average-case disk I/O complexity of updates — both are
> logarithmic in the size of the table."* (vs `OneShot`, where worst-case is
> *linear*.)

**Status (upstream-verified).** The 2026-05-19 consensus update: *"Retired the V1
LedgerDB implementation and the LMDB backing store. V2 has been the default for some
time …"* — V2 + the LSM-tree backend is the path forward.

## 2. Key numbers (from the report)

| Quantity | Value |
|---|---|
| UTxO size targets | 10M / 50M / **100M** entries (Bitcoin ≈ 84M) |
| Memory budget targets | 8 / 4 / 2 GB (Leios: 32 GB) |
| TPS targets | 20 / 50 / 200 (Leios ≈ 1000) |
| MVP saving (UTxO→disk) | **~40%, 13 GB → 8 GB** |
| I/O per op: B-tree | lookup 1, insert/delete/update 2 |
| I/O per op: LSM | lookup 1+ε (ε≈0.02), ins/del/update **0.1** |
| In-memory diff cost | ~50 MB @ 7 TPS → **~7 GB @ 1000 TPS (Leios)** |
| Bloom budget | ~150 MB for 100M entries → ~1–2% FPR |
| LSM space amplification | 1.3–1.4× (tiering, size-ratio 4) |
| k (fork window) | 2160 blocks |

## 3. The ecosystem converged on the LSM family

| Node | Engine | Family | UTxO value | In-RAM vs on-disk |
|---|---|---|---|---|
| **cardano-node** | LMDB → **LSM (LedgerDB V2)** | B-tree → **LSM** | copied `TxOutBytes` | ~8 GB vs 24 GB |
| **Amaru** (Rust) | **RocksDB** (`rocksdb="0.24"`, default-on in `amaru-stores`) | **LSM** | copied CBOR TxOut, `"utxo"`-prefixed key | whole ledger on disk; epoch checkpoints |
| **Dingo** (Go) | **Badger** (blobs) + SQLite/PG (metadata) | **LSM** + relational | **offset-ref** into block CBOR (52-byte DOFF) | mmap Badger + tiered hot/LRU/cold cache; addr indexes in `api` mode |
| db-sync / Kupo (*indexers*) | PostgreSQL / SQLite | relational | row, `consumed_by_tx_id IS NULL` | DB-resident |

No production **validating** node keeps the live UTxO in a pure B-tree or in RAM.
Only Dingo uses offset-refs — and it is indexer-leaning and keeps full history.

## 4. Critical synthesis for bean

- **Bean is one structural step from an LSM**: `RawUtxoStore` is already an
  immutable sorted run; `SnapshotUtxo`'s overlay is already a memtable. Missing:
  multiple runs, flush, per-run bloom, incremental compaction.
- **Why LSM matters for bean *now*** is narrower than for cardano-node: most of the
  eight reasons target stake-on-disk (R3/R5) and Leios (R1/R2/R6) — deferred. The
  reasons that bite today are **bounded heap** (flush; bean's overlay is unbounded)
  and **no O(n) rebuild stalls** (incremental compaction; from-genesis-to-tip).
- **Copy values, don't offset-ref** in the consensus UTxO: bean prunes history
  (ADR-0020) so refs dangle, and cold-ref reads pull whole blocks (read
  amplification). cardano-node + Amaru both copy. Offset-refs belong in the
  full-archive indexer (L3) only.
- **Dingo's tiered cache** earns a place as **L4** — not for speed but for the
  Coutts **R8** property (a hard RAM budget independent of the OS page cache),
  which mmap-everything cannot give on a constrained box.
- **Java specifics**: off-heap runs (`MemorySegment`) keep the heap bounded by the
  memtable budget, so **GC cost is flat** across 0→100M entries and 7→1000 TPS —
  bean's analogue of the report's "7 GB churning heap → GC CPU" concern, set by one
  knob (flush-by-budget). Bloom `k` hashes come free from txId bit-slices (keys are
  Blake2b hashes). Immutable runs + single-writer memtable + `AtomicReference` view
  swap = lock-free reads, virtual-thread-native.

## Sources

- ouroboros-consensus UTxO-HD tech report (Coutts, 2025): `IntersectMBO/ouroboros-consensus`
  `docs/tech-reports/utxo-db-lsm/utxo-db-lsm.tex` (raw.githubusercontent.com, `main`).
- lsm-tree library + README: https://github.com/IntersectMBO/lsm-tree (and `lsm-tree/README.md`).
- V1+LMDB retirement: consensus update 2026-05-19, https://updates.cardano.intersectmbo.org/2026-05-19-consensus/
- UTxO-HD overview: https://ouroboros-consensus.cardano.intersectmbo.org/docs/for-developers/utxo-hd/Overview/
- Amaru: https://github.com/pragma-org/amaru (`Cargo.toml`, `crates/amaru-stores/**`).
- Dingo: https://github.com/blinklabs-io/dingo (`go.mod`, `AGENTS.md`, `database/**`).
- db-sync schema: https://github.com/IntersectMBO/cardano-db-sync/blob/master/doc/schema.md
