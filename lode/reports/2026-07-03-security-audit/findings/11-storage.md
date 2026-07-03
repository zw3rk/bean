---
type: Report
title: "STORE findings"
---

# STORE findings

Scope: deep review of the storage engine under `storage/src/main/java/com/zw3rk/bean/storage/`.
Read (all 28 files): the off-heap LSM UTxO path (`LsmUtxoStore`, `UtxoRun`, `MemTable`, `BloomFilter`,
`Manifest`, `UtxoKey`, `UtxoLookup`, `CompositeSettled`, `RawUtxoStore`, `SettledStore`), the L2
versioned-ledger overlay (`LedgerHandle`, `OverlayLayer`, `MultiForkUtxo`), the settled block store
(`ImmutableDb`, `Segment`, `SealPolicy`, `RetentionPolicy`, `Pruner`, `ChainDb`, `VolatileDb`), and the
analytics-index primitives (`IndexSegment`, `OffHeapHashMap`, `SortedRun`, `SortedMemtable`,
`SortedMerge`, `LsmSortedStore`, `MergePolicy`, `StorageException`). Focus per the brief: FFM/mmap memory
safety, on-disk-format trust, LSM flush/compaction concurrency, and crash-consistency/correctness.

---

### [MEDIUM] `UtxoRun.valueAt` reads mmap offset/len from the index with no bounds check (asymmetry with STOR-10)
- **ID:** STORE-1
- **Location:** UtxoRun.java:290-303 (`valueAt`), UtxoRun.java:282-287 (`keyAt`); contrast RawUtxoStore.java:199-217 and IndexSegment.java:274-279 which DO check.
- **Category:** memory-safety / wire-parsing-DoS
- **Confidence:** high
- **Description:** `UtxoRun.valueAt` reads `len` (INT_BE) and `offset` (LONG_BE) straight out of the mmap'd
  `.idx` record, then does `byte[] out = new byte[len]; MemorySegment.copy(data, JAVA_BYTE, offset, out, 0, len)`
  with no validation that `offset >= 0`, `len >= 0`, or `offset + len <= data.byteSize()`. `UtxoRun.open`
  validates only the `.idx` header/count and never cross-checks the `.dat` size against the index's maximum
  `(offset+len)`. This is the exact check `RawUtxoStore.get` (its STOR-10 comment) and `IndexSegment.boundsCheck`
  perform — but the live-UTxO LSM run, which is the actual production UTxO path (ADR-0022), omits it. A corrupt
  or truncated `.dat`/`.idx` pair (disk bit-rot, a partial/torn run file a crash left that somehow passed the
  `.idx` size check, or a mismatched `.dat`) yields a `len` up to ~2 GiB or an out-of-range `offset`.
- **Impact:** `new byte[len]` with a garbage `len` drives a large heap allocation (OOM/DoS) before the copy;
  the subsequent `MemorySegment.copy` on an OOB `offset/len` throws `IndexOutOfBoundsException`. FFM keeps this
  memory-*safe* (bounds-checked segment access, no SIGSEGV/UAF), so the outcome is a crash/DoS on a UTxO lookup,
  not memory corruption — but any UTxO read (consensus-critical follow path, `query utxo`) can be taken down by a
  single corrupt run record, and the huge-allocation path is reachable before the copy fails.
- **Recommendation:** Add the same overflow-safe check as `RawUtxoStore.get`/`IndexSegment.boundsCheck` in
  `valueAt` (and validate `keyLen`/`offset` in `keyAt`): `if (len < 0 || offset < 0 || offset > dataSize ||
  len > dataSize - offset) throw new StorageException(...)`. Better: validate the whole index against `.dat`
  size once in `UtxoRun.open` so every read is cheap thereafter.

### [MEDIUM] `SortedRun.valueAt`/`keyAt`/`compareKeyToTarget` read keyLen/valLen from mmap with no bounds check
- **ID:** STORE-2
- **Location:** SortedRun.java:346-362 (`keyAt`/`valueAt`), 371-399 (`compareKeyToTarget`/`startsWithAt`), 342-344 (`offsetAt`)
- **Category:** memory-safety / wire-parsing-DoS
- **Confidence:** high
- **Description:** `SortedRun` records are `keyLen(u32) ‖ key ‖ valLen(u32) ‖ value` in `.sdat`, sliced by an
  offset read from `.sidx`. `keyAt` does `int keyLen = dat.get(INT_BE, o); byte[] k = new byte[keyLen]` and
  `valueAt` does the same for `valLen`, with no check that `keyLen/valLen >= 0` or that the slice fits in
  `dat.byteSize()`. `SortedRun.open` validates the `.sidx` (magic/version/footer count/size) but never validates
  the `offset[i]` values against `.sdat` size, nor the embedded lengths. `offsetAt(i)` itself reads an unvalidated
  `offset` and feeds it directly to `dat.get(INT_BE, o)`.
- **Impact:** A corrupt/truncated analytics-index run (these files live on the big HDD and are long-lived, ADR-0025)
  causes `NegativeArraySizeException` (negative len), an OOM-sized `new byte[]` (huge len), or an
  `IndexOutOfBoundsException` from the mmap copy — crashing an index query/compaction. Memory-safe (FFM), so
  DoS/crash rather than corruption. Lower blast radius than STORE-1 (analytics index, not consensus UTxO) but the
  same class and same missing guard.
- **Recommendation:** Bounds-check `offset`, `keyLen`, `valLen` against `dat.byteSize()` in `offsetAt`/`keyAt`/
  `valueAt`/`compareKeyToTarget` before allocating or copying, mirroring `IndexSegment.boundsCheck`.

### [LOW] `BloomFilter.open` does not validate `mBits > 0`; corrupt bloom → ArithmeticException / dirty exception
- **ID:** STORE-3
- **Location:** BloomFilter.java:166-184 (`open`), used from UtxoRun.java:233, SortedRun.java:202
- **Category:** wire-parsing-DoS / error-handling
- **Confidence:** high
- **Description:** `open` reads `mBits` (LONG_BE) and `kHashes` (INT_BE) from the mapped `.bloom`/`.sbloom`
  header with no validation that `mBits > 0` (or that it is a multiple of 8, or `kHashes >= 1`). The
  size check `file.byteSize() < HEADER_BYTES + mBits/8` does not catch `mBits <= 0` (for negative/zero `mBits`
  the RHS is `<= HEADER_BYTES`, always satisfied). `asSlice(HEADER_BYTES, mBits/8)` then throws a raw
  `IndexOutOfBoundsException`/`IllegalArgumentException` for a negative or oversized `mBits` (not a `StorageException`),
  and if `mBits == 0` slips through, the first `mightContain` does `Long.remainderUnsigned(h1, 0)` →
  `ArithmeticException` (divide by zero) on the read path.
- **Impact:** A corrupt bloom sidecar (disk corruption; these are locally built, not network-supplied, so not
  directly attacker-controlled) surfaces as an uncaught non-`StorageException` at open, or an `ArithmeticException`
  deep in a later read rather than a clean fail-at-open. Robustness gap, not a security hole.
- **Recommendation:** In `open`, after reading the header: `if (mBits <= 0 || (mBits & 7) != 0 || kHashes < 1)
  throw new StorageException("bloom filter bad params ...")`. Then the size check and slice are safe.

### [LOW] `ImmutableDb.loadIndex` trusts headerLen/bodyLen/segCount/entryCount from the index sidecar without bounds checks
- **ID:** STORE-4
- **Location:** ImmutableDb.java:448 (`segCount`), 487-505 (`entryCount`, `headerLen`, `bodyLen`), then Segment.java:248-258 (`read` allocates `ByteBuffer.allocate(headerLen)` / `allocate(bodyLen)`)
- **Category:** wire-parsing-DoS / error-handling
- **Confidence:** medium
- **Description:** `loadIndex` reads `headerOffset`/`headerLen`/`bodyOffset`/`bodyLen` as raw longs/ints and stores
  them in an `Entry` with no range check (only `hashLen` is guarded, at 493-495, against `MAX_HASH_LEN`). Later
  `Segment.read` does `ByteBuffer.allocate(headerLen)` and `ByteBuffer.allocate(bodyLen)` directly on those values.
  `Segment.scan` (the from-scratch path) *does* guard lengths against `MAX_BLOCK_LEN` and file size (Segment.java:167,174-181),
  so the scan path is safe — but the fast-open sidecar path bypasses that guard. `segCount`/`entryCount` are also read
  as raw ints and used as loop bounds / `new ArrayList<>(count)` sizes. A corrupt sidecar with a negative `bodyLen`
  → `NegativeArraySizeException` on the first read of that block; a huge `bodyLen` → OOM allocation; the offsets are
  never validated against the segment file size (a bad `bodyOffset` yields an EOF `IOException`, handled as absent
  only when the segment is `retired`, else surfaced).
- **Impact:** A corrupt local `index` sidecar (crash tail the verify missed, or disk corruption) can crash a block
  read or drive a large allocation. The sidecar is verified against segment *file sizes* (471-476) which catches many
  cases, but not a same-size file whose recorded per-block offsets/lengths are internally garbage. Local file, not
  network-supplied; robustness rather than a direct attack. `Segment.read` is memory-safe (heap `ByteBuffer`, no mmap
  here).
- **Recommendation:** In `loadIndex`, validate `segCount`/`entryCount >= 0` (and against a sane cap) before allocating
  the lists, and validate each `headerLen`/`bodyLen` against `MAX_BLOCK_LEN` and `headerOffset+headerLen`/`bodyOffset+bodyLen`
  against the owning segment's `byteLen` (already known from `SegMeta`), returning `false` (fall back to scan) on any
  mismatch — matching the leniency of the scan path.

### [LOW] `Manifest.read` trusts `count` (run count) as an unvalidated int before allocating and looping
- **ID:** STORE-5
- **Location:** Manifest.java:101-110
- **Category:** wire-parsing-DoS / error-handling
- **Confidence:** medium
- **Description:** `read` does `int count = in.readInt(); List<Entry> runs = new ArrayList<>(count);` then loops
  `count` times reading fixed fields + a name (name length is a bounded `readUnsignedShort`, fine). A corrupt
  MANIFEST with a negative `count` throws `IllegalArgumentException` from `new ArrayList<>(negative)`; a huge
  positive `count` pre-sizes a large ArrayList and loops until `readFully` hits EOF (`EOFException`). The MANIFEST
  is written atomically (temp+fsync+ATOMIC_MOVE, Manifest.java:52-85) so a torn manifest is unlikely, but a corrupt
  one is not rejected cleanly.
- **Impact:** A corrupt local manifest crashes `LsmUtxoStore.open` with a non-`StorageException` or a large
  transient allocation. Local file; robustness, not attacker-facing. Note the manifest carries no checksum, so
  silent bit-rot in the run list is undetected beyond the per-field decode failure.
- **Recommendation:** Validate `count >= 0` and `<=` a sane cap before allocating/looping; consider a trailing
  CRC over the manifest body so corruption fails closed rather than mis-parsing.

### [INFO] LSM read-vs-compaction reclaim relies on shared-Arena close semantics + a bounded retry; correct but fragile
- **ID:** STORE-6
- **Location:** LsmUtxoStore.java:245-269 (`lookup`), 282-326 (`scanLive`), 677-690 (`closeQuietly`), 512-515 (compaction close+delete), UtxoRun.java:394-396 (`close` → `arena.close()`)
- **Category:** concurrency / memory-safety
- **Confidence:** medium
- **Description:** Reads are lock-free: `lookup`/`scanLive` grab the current `runs.get()` list, then read each
  run's mmap. Compaction publishes the new run list (`runs.set`) + rewrites the manifest, then `closeQuietly`s the
  superseded runs (which `arena.close()`s their shared mappings). A reader holding a stale `RunRef` and reading its
  mmap after that close would get an `IllegalStateException` from the FFM shared segment (NOT a SIGSEGV/UAF — this is
  the whole point of `Arena.ofShared()`), which `lookup`/`scanLive` catch and retry up to 16 times against the fresh
  list. `closeQuietly` spins up to 4096 times if a reader is mid-access, then *gives up and leaks the mapping* rather
  than force-closing under an active read. This is memory-safe by construction (shared arena = coordinated close), so
  there is no use-after-free. The fragility: (a) the 16-attempt retry cap in `lookup` can throw `IllegalStateException`
  to the caller under pathological compaction churn — a UTxO read would then fail spuriously; (b) `scanLive`'s
  multi-step cursors (`RunScanCursor.key()`/`value()` re-enter the run repeatedly, LsmUtxoStore.java:390-394) restart
  the *whole* scan on any reclaim, so a long by-address scan concurrent with steady compaction could livelock or throw
  at attempt 16; (c) the fd/mapping leak in `closeQuietly` accumulates on repeated near-misses (bounded per event, but
  unbounded over a long run of unlucky timings — a slow fd/VM-mapping leak).
- **Impact:** No memory unsafety. Under heavy concurrent compaction, a UTxO lookup or by-address scan can throw
  `IllegalStateException` (caught nowhere above per the code read) or a scan can repeatedly restart; a rare mapping
  leak. Not observed to bite in normal operation (compaction is off the hot path and reads are microsecond-scale).
- **Recommendation:** Consider a read-side reference count / epoch guard so a reader pins the run set it is scanning
  and compaction defers the `arena.close()` until pins drain (rather than spin-then-leak). At minimum, document that
  `lookup`/`scanLive` can throw `IllegalStateException` at the retry cap so callers handle it, and count/alert on the
  `closeQuietly` give-up-and-leak branch.

### [INFO] `OffHeapHashMap.grow` closes the old table arena before promoting the new file — a mid-grow failure leaves the map unusable
- **ID:** STORE-7
- **Location:** OffHeapHashMap.java:539-583 (`grow`), esp. 573 (`tblArena.close()`) → 574-578 (`Files.move`) → 579 (`tbl = newTbl`)
- **Category:** error-handling / concurrency
- **Confidence:** medium
- **Description:** `grow` builds the doubled table into a `TBL.grow` temp, then `tblArena.close()`s the OLD mapping
  (line 573) BEFORE `Files.move(tmp, TBL)` (575) and before reassigning the live `tbl` field (579). If `Files.move`
  throws, the method throws with the old arena already closed and `tbl` still pointing at the (now-closed) old
  segment — any subsequent access faults with `IllegalStateException`. Also the header (count/dataEnd) is only
  persisted on `close`/`flush` (per the #130 note at put()), so a crash mid-fold leaves a stale header; the class
  has no `open()` and is documented "re-fold rather than resume", so this is by design — but a reader that opened a
  crashed map would read a stale `dataEnd`/`count` with no integrity check. `forEach`/`forEachLive`/`readValue` read
  `keyLen`/`valLen` from the mmap with `new byte[keyLen]` and no bounds check (same class as STORE-1/2), safe only
  because the map is built in-process; there is no validating reopen path.
- **Impact:** A `Files.move` failure during a table grow (rare) bricks the in-flight fold. Single-threaded, index-build
  only (not the consensus path), so blast radius is a re-runnable analytics fold. Memory-safe (FFM).
- **Recommendation:** Reorder: `Files.move` the temp into place, reassign `tbl`/`tblArena`/`capacity`, THEN close the
  old arena — so a move failure leaves the old (still-open) table live. Consider a validating `open()` with bounds
  checks if resume is ever wanted.

### [INFO] `ChainDb.sync` non-atomic test-and-clear of `pendingSync` can drop a durability flag under concurrency
- **ID:** STORE-8
- **Location:** ChainDb.java:321 (settler sets `pendingSync = true`), 363-368 (`sync`), 377-393 (`syncLoop`)
- **Category:** concurrency / error-handling
- **Confidence:** low
- **Description:** `pendingSync` is a plain `volatile boolean` written by the settler (321) and test-and-cleared by
  both `sync()` (public, exposed for tests/checkpoints) and `syncLoop` (background daemon). The clear is not atomic
  with the `immutable.sync()` that follows it: if the settler sets `pendingSync=true` in the window between the reader
  clearing it (364/386) and the `immutable.sync()` completing, that newly-owed fsync is cleared but its append was not
  necessarily included in the in-flight force — the next appends' durability then waits a full `SYNC_INTERVAL_MS`
  (1 s) for the next cycle. Because settled blocks are appended `fsync=false`, this widens the un-fsync'd window
  slightly under a burst; the `immutable.close()` force is the backstop, so no data is *lost* on a clean shutdown, but
  a power-loss in that window drops the un-forced tail (which `Segment.scan` correctly discards on next open — so it
  is re-fetched, not corrupt).
- **Impact:** No correctness bug (torn tail is re-derived on restart per the append-then-scan design); at most a
  marginally longer durability window than intended under concurrent `sync()`/`syncLoop`. Consensus-invisible.
- **Recommendation:** If deterministic checkpoints matter, make the flag an `AtomicBoolean` and
  `compareAndSet(true,false)` around the force, or capture a "sync epoch" so a concurrent set is not silently cleared.

---

## Notes / things that looked OK

- **FFM memory safety is fundamentally sound.** Every mmap is owned by an `Arena.ofShared()` released in `close()`;
  reads use bounds-checked `MemorySegment.get`/`copy`, so an out-of-range offset throws `IndexOutOfBoundsException`,
  never a SIGSEGV or use-after-free. The read-vs-compaction race (STORE-6) is coordinated by the shared-arena close
  contract, not left to chance — the findings above about missing bounds checks (STORE-1/2) are DoS/crash-on-corruption,
  not memory-corruption.
- **`RawUtxoStore.get`/`forEach` and `IndexSegment`** correctly bounds-check offset/len before allocating/copying
  (the STOR-10 pattern) — the gap is that `UtxoRun`/`SortedRun`/`OffHeapHashMap` did not adopt it.
- **Header validation on open** (magic/version/count/size) is present and overflow-aware in `RawUtxoStore`,
  `UtxoRun`, `IndexSegment`, `SortedRun` (`count < 0` and exact-size checks). Integer-overflow in `HEADER_BYTES +
  count*RECORD_BYTES` is possible for an absurd `count` but the subsequent `byteSize() < expect` / `!=` catches the
  realistic truncation cases.
- **LSM crash-consistency (flush/compaction/truncate)** follows a correct commit protocol: build+fsync the run files
  → publish the run list → rewrite the manifest atomically (temp+fsync+ATOMIC_MOVE) → only then delete superseded
  files; `open` deletes orphan run files the manifest doesn't list. The memtable is dropped only after the run is
  durable and published (`collectSettled` then `removeSettled`), so a concurrent reader never sees a gap.
- **`ImmutableDb` settle path (APPEND-THEN-REMOVE)** and the `[count, tipNumber]` consistent snapshot
  (`countAndTip` under the monitor) correctly avoid double-count/skip across the async-settle overlap; the
  `Segment` `inflight`/`retired` handshake for prune-vs-read is carefully ordered and documented, and reads on a
  retired segment return `null` (treated as absent) rather than faulting.
- **`ChainDb.switchToFork`** validates the whole branch links BEFORE mutating, snapshots the displaced suffix, and
  restores it on any exception — a failed reorg is a no-op, never a truncated chain. Rollback depth is bounded by
  `k` (Ouroboros common prefix) independent of the async settler's physical progress.
- **`MemTable`** uses a `ConcurrentSkipListMap` for lock-free reads with a documented single-writer contract; the
  `approxBytes` accounting is best-effort and only feeds a budget figure. Value-by-reference ownership is documented.
- **`SealPolicy`/`RetentionPolicy` parsing** uses `Math.multiplyExact`/`addExact`-style overflow guards and rejects
  malformed/negative/bare-number specs — good input hygiene for the operator-facing flags.
- **`Pruner`** never prunes at/above the safe durable checkpoint and never touches the active/tail segment or the
  volatile fragment, so the resume point and rollback window are always retained; failures are logged and the loop
  continues (best-effort, cannot take the node down).
- The "resume from the earlier of chain-store tip and UTxO-overlay point" invariant is enforced upstream
  (`highestFlushedSlot`/`NodeFollower.resumeStart`, outside this module); within storage the `highestFlushedSlot`
  bookkeeping in `flush` (advanced even on an empty flush) and `CompositeSettled`/`LedgerHandle.foldThrough` looked
  consistent.
