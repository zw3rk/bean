/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A log-structured merge store for the UTxO set (ADR-0022): a small in-memory {@link MemTable}
 * fronting a stack of immutable on-disk {@link UtxoRun}s, newest-first, with tiered compaction and
 * a durable {@link Manifest}. This is the generalisation of {@code RawUtxoStore} (one immutable
 * base) into "one memtable + many runs", so the UTxO lives off-heap while the JVM heap stays
 * bounded to the volatile window.
 *
 * <p><b>Reads</b> ({@link #get}) are lock-free: consult the memtable, then each run
 * newest-to-oldest, stopping at the first {@link UtxoLookup.Present} or {@link
 * UtxoLookup.Tombstone}; each run lookup consults the run's authoritative sorted index directly
 * (see {@link UtxoRun#get}). Each run read holds a lease on the run ({@link UtxoRun#tryAcquire}),
 * so a concurrent compaction that reclaims the run defers closing its mapping until no reader is
 * inside it (closing a shared arena under a reader would set that reader's interrupt status — see
 * {@link UtxoRun}). A read that finds a run already retired retries with the fresh run list, which
 * no longer contains that run.
 *
 * <p><b>Writes</b> ({@link #put}/{@link #delete}) are single-writer (the block-application thread).
 * A delete of a key present in the memtable and written above the flushed frontier just removes it;
 * otherwise it writes a tombstone shadowing the value in an older run (see {@link #delete}). The
 * store assumes the UTxO insert-once/delete-once invariant (a {@code TxIn} is unique; flushed keys
 * are settled and cannot be rolled back and re-created), on which that fast path depends.
 *
 * <p><b>Flush and compaction</b> are mutually excluded ({@code synchronized}); reads never block on
 * them. {@link #flush} moves the settled prefix of the memtable into a new level-0 run. {@link
 * #compactOnce} merges a level's contiguous runs (once it reaches the fanout) into one level-(n+1)
 * run — a k-way merge keeping newest-wins per key and dropping tombstones only at the oldest level
 * (where no older run could be shadowed). Runs are immutable, so compaction can run off the
 * write/read path (a background thread) without stalling block processing — the bounded-tail-
 * latency property an LSM needs to keep up with the chain. Every flush and compaction rewrites the
 * manifest atomically before the superseded run files are deleted, so a crash always leaves a
 * consistent run set (orphan files are discarded on {@link #open}).
 */
public final class LsmUtxoStore implements SettledStore, AutoCloseable {

  private static final System.Logger LOG = System.getLogger(LsmUtxoStore.class.getName());

  /** Default compaction fanout: a level is merged once it holds this many runs. */
  public static final int DEFAULT_FANOUT = 4;

  /**
   * The single-writer exclusivity lock file in the store directory (RCA a09faa6f). Exactly one JVM
   * may own a given store dir at a time: every {@link #create}/{@link #bootstrap} wipes stray run
   * files and {@link #open} discards runs absent from the manifest, so a <i>second</i> writer's
   * open unlinks the first's live {@code run-*} files — a mutual {@code deleteRunFilesNotIn} race
   * that crash-loops the LSM with {@code NoSuchFileException}. We fence it with an OS advisory
   * {@link FileLock} on this file (see {@link #acquireDirLock}).
   */
  static final String LOCK_FILE = "LOCK";

  /** A live run plus its metadata (level and slot range) as persisted in the manifest. */
  record RunRef(UtxoRun run, int level, long minSlot, long maxSlot, long entryCount) {
    String name() {
      return run.name();
    }
  }

  private final int bitsPerKey;
  private final int fanout;
  private final MemTable memtable = new MemTable();

  /**
   * Runs newest-first; an immutable list swapped atomically so readers see a consistent snapshot.
   */
  private final AtomicReference<List<RunRef>> runs;

  /** Set by {@link #close}: a read then fails fast instead of retrying against retired runs. */
  private volatile boolean closed;

  private long nextRunSeq; // mutated only under the flush/compaction monitor

  /**
   * Optional guard for the overlay-over-base composition. When this store is the LSM <b>overlay</b>
   * above an immutable snapshot base ({@code SnapshotUtxoLsm}), its "oldest level" is <i>not</i>
   * the true bottom — the base sits beneath it. A tombstone for a key still present in that base
   * must therefore NOT be dropped during oldest-level compaction, or the spent base UTxO would be
   * resurrected. This predicate reports which keys still have a base value; their tombstones are
   * kept. Null for a standalone store (drop all oldest-level tombstones, the normal LSM behaviour).
   * Set once at wiring; read on the compaction thread.
   */
  private volatile BaseFloor baseFloor;

  /**
   * Reports whether {@code (txId, ix)} still has a value in the immutable base beneath the overlay.
   */
  @FunctionalInterface
  public interface BaseFloor {
    boolean shadowsBase(byte[] txId, long ix);
  }

  /** Wire the base-floor guard for the overlay-over-base composition; see {@link #baseFloor}. */
  public void setBaseFloor(BaseFloor floor) {
    this.baseFloor = floor;
  }

  private volatile long highestFlushedSlot;

  /**
   * Test seam for {@link #scanLive}'s two source captures: invoked in the gap between the memtable
   * snapshot and the run-list read, so a test can land a whole concurrent {@link #flush} in exactly
   * that window and prove no live entry falls between the two sources. Null in production (one
   * volatile read per scan attempt).
   */
  private volatile Runnable scanLiveCaptureGapHookForTest;

  /**
   * The held single-writer lock (channel + lock), kept for the store's lifetime; see {@link
   * #close}.
   */
  private final DirLock dirLock;

  private final RollbackUtxoStoreSupport.SecureDirectory providerDirectory;
  private final boolean closeProviderDirectory;

  private LsmUtxoStore(
      int bitsPerKey,
      int fanout,
      List<RunRef> initialRuns,
      long nextRunSeq,
      long highestFlushedSlot,
      DirLock dirLock,
      RollbackUtxoStoreSupport.SecureDirectory providerDirectory,
      boolean closeProviderDirectory) {
    this.bitsPerKey = bitsPerKey;
    this.fanout = fanout;
    this.runs = new AtomicReference<>(List.copyOf(initialRuns));
    this.nextRunSeq = nextRunSeq;
    this.highestFlushedSlot = highestFlushedSlot;
    this.dirLock = dirLock;
    this.providerDirectory = providerDirectory;
    this.closeProviderDirectory = closeProviderDirectory;
  }

  /** A fresh, empty store under {@code dir} — any pre-existing runs/manifest are wiped. */
  public static LsmUtxoStore create(Path dir, int bitsPerKey) throws IOException {
    return create(dir, bitsPerKey, DEFAULT_FANOUT);
  }

  /**
   * AD147: a fanout below 2 would make {@code compactOnce} merge a single run one level up forever
   * and {@code compactFully} never terminate.
   */
  private static void requireFanout(int fanout) {
    if (fanout < 2) {
      throw new IllegalArgumentException("fanout must be at least 2, was " + fanout);
    }
  }

  /** A fresh, empty store with an explicit compaction fanout. */
  public static LsmUtxoStore create(Path dir, int bitsPerKey, int fanout) throws IOException {
    requireFanout(fanout);
    RollbackUtxoStoreSupport.SecureDirectory directory = openStandaloneDirectory(dir);
    try {
      return create(directory, bitsPerKey, fanout, true);
    } catch (IOException | RuntimeException | Error e) {
      directory.close();
      throw e;
    }
  }

  static LsmUtxoStore create(RollbackUtxoStoreSupport.SecureDirectory directory, int bitsPerKey)
      throws IOException {
    return create(directory, bitsPerKey, DEFAULT_FANOUT, false);
  }

  private static LsmUtxoStore create(
      RollbackUtxoStoreSupport.SecureDirectory directory,
      int bitsPerKey,
      int fanout,
      boolean closeDirectory)
      throws IOException {
    DirLock lock = acquireDirLock(directory);
    try {
      directory.deleteIfExists(Manifest.FILE + ".tmp", true);
      directory.deleteIfExists(Manifest.FILE, true);
      deleteRunFilesNotIn(directory, Set.of());
      LsmUtxoStore store =
          new LsmUtxoStore(bitsPerKey, fanout, List.of(), 0, -1, lock, directory, closeDirectory);
      store.persistManifest();
      return store;
    } catch (IOException | RuntimeException | Error failure) {
      lock.release();
      throw failure;
    }
  }

  /**
   * Open an existing store under {@code dir}, discarding any run files the manifest does not list.
   */
  public static LsmUtxoStore open(Path dir, int bitsPerKey) throws IOException {
    return open(dir, bitsPerKey, DEFAULT_FANOUT);
  }

  /** Open an existing store with an explicit compaction fanout. */
  public static LsmUtxoStore open(Path dir, int bitsPerKey, int fanout) throws IOException {
    requireFanout(fanout);
    RollbackUtxoStoreSupport.SecureDirectory directory = openStandaloneDirectory(dir);
    try {
      return open(directory, bitsPerKey, fanout, null, true, true);
    } catch (IOException | RuntimeException | Error e) {
      directory.close();
      throw e;
    }
  }

  static LsmUtxoStore open(
      RollbackUtxoStoreSupport.SecureDirectory directory,
      int bitsPerKey,
      Manifest manifest,
      boolean discardInspectedManifestTemporary)
      throws IOException {
    return open(
        directory, bitsPerKey, DEFAULT_FANOUT, manifest, discardInspectedManifestTemporary, false);
  }

  private static LsmUtxoStore open(
      RollbackUtxoStoreSupport.SecureDirectory directory,
      int bitsPerKey,
      int fanout,
      Manifest suppliedManifest,
      boolean discardManifestTemporary,
      boolean closeDirectory)
      throws IOException {
    DirLock lock = acquireDirLock(directory);
    List<RunRef> opened = new ArrayList<>();
    try {
      if (discardManifestTemporary) {
        directory.deleteIfExists(Manifest.FILE + ".tmp", true);
      }
      Manifest manifest = suppliedManifest == null ? Manifest.read(directory) : suppliedManifest;
      opened = new ArrayList<>(manifest.runs().size());
      Set<String> live = new HashSet<>();
      for (Manifest.Entry entry : manifest.runs()) {
        // T101 (S3-R7-C2): the manifest's entryCount must agree with the run file's own header
        // count — a manifest that claims a different size than the run it names is corrupt or
        // tampered with, and opening it would serve a silently truncated or over-read index.
        UtxoRun run = UtxoRun.open(directory, entry.name());
        if (entry.entryCount() != run.size()) {
          StorageException countMismatch =
              new StorageException(
                  "manifest entryCount "
                      + entry.entryCount()
                      + " for run "
                      + entry.name()
                      + " disagrees with run header count "
                      + run.size());
          closeQuietly(run);
          throw countMismatch;
        }
        opened.add(
            new RunRef(run, entry.level(), entry.minSlot(), entry.maxSlot(), entry.entryCount()));
        live.add(entry.name());
      }
      deleteRunFilesNotIn(directory, live);
      return new LsmUtxoStore(
          bitsPerKey,
          fanout,
          opened,
          manifest.nextRunSeq(),
          manifest.highestFlushedSlot(),
          lock,
          directory,
          closeDirectory);
    } catch (IOException | RuntimeException | Error failure) {
      for (RunRef run : opened) {
        closeQuietly(run.run());
      }
      lock.release();
      throw failure;
    }
  }

  /**
   * Bootstrap a fresh store whose initial (oldest) run is built directly from {@code base} — a
   * streaming iterator of the snapshot's UTxO, so the snapshot is never materialised on the heap.
   * {@code baseSlot} is the snapshot's chain slot (the run's settled upper bound).
   */
  public static LsmUtxoStore bootstrap(
      Path dir, int bitsPerKey, Iterator<UtxoRun.Entry> base, long baseSlot) throws IOException {
    return bootstrap(dir, bitsPerKey, DEFAULT_FANOUT, base, baseSlot);
  }

  /** As {@link #bootstrap(Path, int, Iterator, long)} with an explicit compaction fanout. */
  public static LsmUtxoStore bootstrap(
      Path dir, int bitsPerKey, int fanout, Iterator<UtxoRun.Entry> base, long baseSlot)
      throws IOException {
    requireFanout(fanout);
    RollbackUtxoStoreSupport.SecureDirectory directory = openStandaloneDirectory(dir);
    try {
      return bootstrap(directory, bitsPerKey, fanout, base, -1, baseSlot, false, true);
    } catch (IOException | RuntimeException | Error e) {
      directory.close();
      throw e;
    }
  }

  /**
   * Internal provider bootstrap from a strictly sorted, exact-count stream.
   *
   * <p>The supported facade performs the bounded external sort and owns the staging root; this
   * adapter preserves that boundedness through the final run build.
   */
  static LsmUtxoStore bootstrapSorted(
      Path dir, int bitsPerKey, Iterator<UtxoRun.Entry> sortedBase, long entryCount, long baseSlot)
      throws IOException {
    RollbackUtxoStoreSupport.SecureDirectory directory = openStandaloneDirectory(dir);
    try {
      return bootstrap(
          directory, bitsPerKey, DEFAULT_FANOUT, sortedBase, entryCount, baseSlot, true, true);
    } catch (IOException | RuntimeException | Error failure) {
      directory.close();
      throw failure;
    }
  }

  static LsmUtxoStore bootstrapSorted(
      RollbackUtxoStoreSupport.SecureDirectory directory,
      int bitsPerKey,
      Iterator<UtxoRun.Entry> sortedBase,
      long entryCount,
      long baseSlot)
      throws IOException {
    return bootstrap(
        directory, bitsPerKey, DEFAULT_FANOUT, sortedBase, entryCount, baseSlot, true, false);
  }

  private static LsmUtxoStore bootstrap(
      RollbackUtxoStoreSupport.SecureDirectory directory,
      int bitsPerKey,
      int fanout,
      Iterator<UtxoRun.Entry> base,
      long entryCount,
      long baseSlot,
      boolean sorted,
      boolean closeDirectory)
      throws IOException {
    DirLock lock = acquireDirLock(directory);
    try {
      directory.deleteIfExists(Manifest.FILE + ".tmp", true);
      directory.deleteIfExists(Manifest.FILE, true);
      deleteRunFilesNotIn(directory, Set.of());
      UtxoRun run0 =
          sorted
              ? UtxoRun.buildSorted(directory, runName(0), base, entryCount, bitsPerKey)
              : UtxoRun.build(directory, runName(0), base, bitsPerKey);
      long runEntryCount = sorted ? entryCount : run0.size();
      RunRef ref = new RunRef(run0, 0, 0, baseSlot, runEntryCount);
      LsmUtxoStore store =
          new LsmUtxoStore(
              bitsPerKey, fanout, List.of(ref), 1, baseSlot, lock, directory, closeDirectory);
      store.persistManifest();
      return store;
    } catch (IOException | RuntimeException | Error failure) {
      lock.release();
      throw failure;
    }
  }

  // -------------------------------------------------------------------- write

  /** Record the present value at {@code (txId, ix)} produced at {@code slot}. Single writer. */
  @Override
  public void put(byte[] txId, long ix, byte[] value, long slot) {
    memtable.put(txId, ix, value, slot);
  }

  /**
   * The memtable-only lookup at {@code (txId, ix)} — present iff there is an unflushed value in the
   * volatile window. The block-application layer uses it to spend correctly (an unflushed create is
   * removed; anything else is tombstoned) and to drive rollback.
   */
  public UtxoLookup memtableGet(byte[] txId, long ix) {
    return memtable.get(txId, ix);
  }

  /**
   * Remove {@code (txId, ix)} from the memtable outright (no tombstone) — the raw undo a rollback
   * needs for a create or a spend it is reverting. Safe because rolled-back entries are within the
   * (un-flushed) volatile window.
   */
  public void removeUnflushed(byte[] txId, long ix) {
    memtable.remove(txId, ix);
  }

  /**
   * Spend {@code (txId, ix)} at {@code slot}. Single writer.
   *
   * <p><b>S-FLUSH.</b> A memtable {@code Present} is removed outright only when it was written
   * above the flushed frontier; at or below it the spend is a tombstone. "Present in the memtable"
   * used to be taken as proof of "never flushed", which it is not. A re-put at or below the
   * frontier (a below-frontier restore writes at the rollback target), or a flush that published
   * its run without dropping the memtable, leaves a second copy beneath in a run or in the base.
   * Removing the memtable entry then uncovers that copy and the spent output reads as live. Every
   * run holds only entries written at or below the frontier, so an entry above it is the only copy,
   * and the plain create-then-spend inside the volatile window still cancels out with no tombstone.
   * A tombstone where one was not needed costs one record; it is never wrong.
   */
  @Override
  public void delete(byte[] txId, long ix, long slot) {
    // An unflushed create cancels out with no tombstone; otherwise shadow the older copy.
    memtable.spend(txId, ix, slot, highestFlushedSlot);
  }

  // --------------------------------------------------------------------- read

  /**
   * The value at {@code (txId, ix)}, merging the memtable over the runs newest-first. Concurrent.
   */
  public Optional<byte[]> get(byte[] txId, long ix) {
    return lookup(txId, ix) instanceof UtxoLookup.Present p
        ? Optional.of(p.value())
        : Optional.empty();
  }

  /**
   * The 3-state lookup at {@code (txId, ix)} across the whole store (memtable over runs,
   * newest-first): {@link UtxoLookup.Present}, {@link UtxoLookup.Tombstone} (spent here), or {@link
   * UtxoLookup.Absent} (not in this store — a caller layering over a separate base must consult
   * that base). Concurrent; retries if a run is reclaimed by compaction.
   */
  @Override
  public UtxoLookup lookup(byte[] txId, long ix) {
    UtxoLookup m = memtable.get(txId, ix);
    if (!(m instanceof UtxoLookup.Absent)) {
      return m; // Present or Tombstone from the volatile window wins
    }
    List<RunRef> rs = runs.get();
    if (rs.isEmpty()) {
      return UtxoLookup.ABSENT;
    }
    for (int attempt = 0; ; attempt++) {
      try {
        for (int i = 0, n = rs.size(); i < n; i++) { // newest-first
          UtxoRun run = rs.get(i).run();
          if (!run.tryAcquire()) {
            throw RECLAIMED;
          }
          UtxoLookup l;
          try {
            l = run.get(txId, ix);
          } finally {
            run.release();
          }
          if (!(l instanceof UtxoLookup.Absent)) {
            return l;
          }
        }
        return UtxoLookup.ABSENT;
      } catch (IllegalStateException reclaimed) {
        // A run was retired by a concurrent compaction; retry against the fresh list (which no
        // longer holds it). Bounded so a real bug cannot spin forever.
        if (attempt >= 16 || closed) {
          throw readFailure(reclaimed, attempt + 1);
        }
        rs = runs.get();
      }
    }
  }

  /** Whether {@code (txId, ix)} resolves to a live (unspent) value. */
  public boolean contains(byte[] txId, long ix) {
    int m = memtable.probePresence(txId, ix);
    if (m != 0) {
      return m > 0; // Present or Tombstone from the volatile window wins
    }
    List<RunRef> crs = runs.get();
    if (crs.isEmpty()) {
      return false;
    }
    for (int attempt = 0; ; attempt++) {
      try {
        for (int i = 0, n = crs.size(); i < n; i++) { // newest-first
          UtxoRun run = crs.get(i).run();
          if (!run.tryAcquire()) {
            throw RECLAIMED;
          }
          int r;
          try {
            r = run.probePresence(txId, ix);
          } finally {
            run.release();
          }
          if (r != 0) {
            return r > 0;
          }
        }
        return false;
      } catch (IllegalStateException reclaimed) {
        // A run was retired by a concurrent compaction; retry against the fresh list (which no
        // longer holds it). Bounded so a real bug cannot spin forever.
        if (attempt >= 16 || closed) {
          throw readFailure(reclaimed, attempt + 1);
        }
        crs = runs.get();
      }
    }
  }

  /**
   * Visit every <b>live</b> entry — the merged view of the memtable over all runs (newest-wins),
   * skipping tombstoned (spent) keys — as {@code (40-byte key, value bytes)}. Used by the
   * by-address query, which has no secondary index and must scan; an O(total live UTxO) pass.
   * Concurrent; retries if a run is reclaimed by compaction mid-scan.
   *
   * <p><b>Capture order is load-bearing.</b> The memtable snapshot is taken <em>before</em> the run
   * list, the opposite of {@link #flush}, which publishes the new run <em>before</em> dropping the
   * settled keys from the memtable. Taking the run list first would leave a window in which a
   * concurrent flush publishes its run after the list was captured and drops the same keys before
   * the memtable is snapshotted — the just-flushed live entries would be in neither source and the
   * whole scan would silently omit them (an incomplete by-address UTxO answer, with no {@code
   * IllegalStateException} for the retry below to catch). With this order a flush in the same gap
   * makes an entry appear in <em>both</em> sources, which the same-key dedup in the merge already
   * collapses (memtable rank 0 wins). Mirrors {@link #lookup}'s memtable-first order.
   */
  public void scanLive(java.util.function.BiConsumer<byte[], byte[]> visitor) {
    // Across compaction retries each live key is emitted at most once: the retry restarts the
    // merge from the first key, so keys at or below the last emitted key are skipped. The
    // visitor runs outside the reclaimed-run catch, so a visitor IllegalStateException
    // propagates immediately instead of being mistaken for a reclaimed run and retried.
    // The frontier is a reused 40-byte buffer (scan keys are always 40 bytes), never retained
    // by the visitor: it is copied before the visitor runs, so a visitor that mutates the key
    // cannot corrupt the retry frontier.
    byte[] lastEmittedKey = new byte[40];
    boolean hasEmitted = false;
    for (int attempt = 0; ; attempt++) {
      final PriorityQueue<ScanCursor> pq;
      // Every captured run is leased for the whole merge, so a compaction that reclaims one defers
      // closing its mapping until this scan is done (see UtxoRun).
      List<UtxoRun> leased = new ArrayList<>();
      try {
        List<MemTable.KeyLookup> memSnapshot = memtable.snapshotSorted();
        captureGapHookForTest();
        List<RunRef> rs = runs.get();
        for (RunRef rr : rs) {
          if (!rr.run().tryAcquire()) {
            throw RECLAIMED;
          }
          leased.add(rr.run());
        }
        pq =
            new PriorityQueue<>(
                Comparator.<ScanCursor, byte[]>comparing(ScanCursor::key, UtxoRun::compareKey)
                    .thenComparingInt(ScanCursor::rank));
        ScanCursor mem = new MemCursor(memSnapshot); // rank 0 = newest
        if (mem.has()) {
          pq.add(mem);
        }
        for (int i = 0; i < rs.size(); i++) {
          ScanCursor c = new RunScanCursor(rs.get(i).run(), i + 1);
          if (c.has()) {
            pq.add(c);
          }
        }
      } catch (IllegalStateException runReclaimed) {
        // A run was reclaimed between the list capture and its lease; retry with the fresh list.
        releaseAll(leased);
        if (attempt >= 16 || closed) {
          throw readFailure(runReclaimed, attempt + 1);
        }
        continue;
      } catch (RuntimeException | Error setupFailed) {
        releaseAll(leased); // e.g. an OutOfMemoryError building the cursors: no lease may leak
        throw setupFailed;
      }
      boolean reclaimed = false;
      try {
        while (!pq.isEmpty()) {
          final byte[] key;
          final byte[] emit;
          final boolean fromRun;
          try {
            ScanCursor first = pq.poll();
            fromRun = first instanceof RunScanCursor;
            byte[] k = first.key();
            UtxoLookup winner = first.value();
            first.step();
            if (first.has()) {
              pq.add(first);
            }
            while (!pq.isEmpty() && UtxoRun.compareKey(pq.peek().key(), k) == 0) {
              ScanCursor s = pq.poll();
              s.step();
              if (s.has()) {
                pq.add(s);
              }
            }
            key = k;
            emit = (winner instanceof UtxoLookup.Present p) ? p.value() : null;
          } catch (IllegalStateException runReclaimed) {
            // A concurrent compaction closed a run under this scan; retry with the fresh list.
            if (attempt >= 16 || closed) {
              throw readFailure(runReclaimed, attempt + 1);
            }
            reclaimed = true;
            break;
          }
          if (emit == null) {
            continue; // tombstoned: nothing to emit, and not an emission frontier
          }
          if (hasEmitted && UtxoRun.compareKey(key, lastEmittedKey) <= 0) {
            continue; // already emitted before the reclaim; never re-emit
          }
          System.arraycopy(key, 0, lastEmittedKey, 0, 40);
          hasEmitted = true;
          visitor.accept(fromRun ? key.clone() : key, emit);
        }
      } finally {
        releaseAll(leased);
      }
      if (!reclaimed) {
        return;
      }
    }
  }

  /**
   * The internal signal that a run a read reached was retired: the read retries with the fresh run
   * list. Stackless and shared, so it never leaves this class — {@link #readFailure} replaces it.
   */
  private static final IllegalStateException RECLAIMED =
      new IllegalStateException("run reclaimed by a concurrent compaction") {
        @Override
        public synchronized Throwable fillInStackTrace() {
          return this;
        }
      };

  /**
   * The exception a read that gives up throws: a genuine failure as it was; the internal {@link
   * #RECLAIMED} signal replaced by a fresh exception (with a stack) naming the cause — the store is
   * closed, or compactions kept retiring runs under every attempt.
   */
  private IllegalStateException readFailure(IllegalStateException last, int attempts) {
    if (last != RECLAIMED) {
      return last;
    }
    return closed
        ? new IllegalStateException("LSM UTxO store is closed")
        : new IllegalStateException(
            "LSM UTxO store: runs were retired under " + attempts + " consecutive read attempts");
  }

  /** The store's current runs, newest first (tests: leases and mappings). */
  List<UtxoRun> runsForTest() {
    List<UtxoRun> out = new ArrayList<>();
    for (RunRef rr : runs.get()) {
      out.add(rr.run());
    }
    return out;
  }

  private static void releaseAll(List<UtxoRun> leased) {
    for (UtxoRun run : leased) {
      run.release();
    }
    leased.clear();
  }

  /** Install (or clear, with {@code null}) the {@link #scanLiveCaptureGapHookForTest} seam. */
  void setScanLiveCaptureGapHookForTest(Runnable hook) {
    this.scanLiveCaptureGapHookForTest = hook;
  }

  private void captureGapHookForTest() {
    Runnable hook = scanLiveCaptureGapHookForTest;
    if (hook != null) {
      hook.run();
    }
  }

  /**
   * A merge source for {@link #scanLive}: a key-ordered cursor with a newness rank (lower = newer).
   */
  private interface ScanCursor {
    boolean has();

    byte[] key();

    UtxoLookup value();

    void step();

    int rank();
  }

  /** Scan cursor over a sorted memtable snapshot (the newest source, rank 0). */
  private static final class MemCursor implements ScanCursor {
    private final List<MemTable.KeyLookup> list;
    private int pos;

    MemCursor(List<MemTable.KeyLookup> list) {
      this.list = list;
    }

    public boolean has() {
      return pos < list.size();
    }

    public byte[] key() {
      return list.get(pos).key();
    }

    public UtxoLookup value() {
      return list.get(pos).value();
    }

    public void step() {
      pos++;
    }

    public int rank() {
      return 0;
    }
  }

  /** Scan cursor over a run's records in key order. */
  private static final class RunScanCursor implements ScanCursor {
    private final UtxoRun run;
    private final int rank;
    private final long size;
    private long pos;
    private byte[] currentKey;

    private final byte[] bufA = new byte[UtxoRun.KEY_BYTES];
    private final byte[] bufB = new byte[UtxoRun.KEY_BYTES];
    private boolean useA = true;

    private byte[] nextKeyBuf() {
      byte[] dst = useA ? bufA : bufB;
      useA = !useA;
      return dst;
    }

    RunScanCursor(UtxoRun run, int rank) {
      this.run = run;
      this.rank = rank;
      this.size = run.size();
      this.currentKey = pos < size ? run.keyAt(pos, nextKeyBuf()) : null;
    }

    public boolean has() {
      return pos < size;
    }

    public byte[] key() {
      return currentKey;
    }

    public UtxoLookup value() {
      return run.valueAt(pos);
    }

    public void step() {
      pos++;
      currentKey = pos < size ? run.keyAt(pos, nextKeyBuf()) : null;
    }

    public int rank() {
      return rank;
    }
  }

  // -------------------------------------------------------------------- flush

  /**
   * Flush every memtable entry written at or before {@code settledSlot} into a new run and drop
   * them from the heap. Returns the new run, or {@code null} if nothing was settled. Single writer.
   *
   * <p>Publication order is PUBLISH-THEN-DROP: the run enters {@link #runs} before {@link
   * MemTable#removeSettled} drops the keys, so a concurrent reader always finds a settled key in at
   * least one source. {@link #scanLive} captures its two sources in the mirror-image order for the
   * same reason — see the note there.
   *
   * <p><b>S-FLUSH: stage, commit, then publish.</b> The manifest write is the step that can fail
   * (write, fsync, rename, directory fsync), so nothing in memory changes until it has returned:
   * the new run is not in {@link #runs} and {@link #highestFlushedSlot} has not moved. This used to
   * publish the run and advance the frontier first. A failed manifest then left the run visible
   * while its keys were still memtable {@code Present}, and the next spend of such a key removed
   * the memtable copy (see {@link #delete}) and uncovered the run's copy: a spent UTxO read as live
   * on the same store the overlay checkpoint loop keeps using after it catches the error. On
   * failure:
   *
   * <ul>
   *   <li>the run's name stays spent — {@code nextRunSeq} advanced as soon as its files existed —
   *       so the retry never collides with those files (the S-LSM-TRUNCATE rule);
   *   <li>its files are left on disk, not deleted. A failure after the rename can leave the new
   *       manifest on disk naming them; deleting would make that manifest unopenable. Whichever
   *       manifest survives, the next open sweeps whatever it does not name;
   *   <li>a torn manifest temporary is removed, or every later manifest write refuses to run.
   * </ul>
   */
  @Override
  public synchronized UtxoRun flush(long settledSlot) throws IOException {
    // Count first: the streaming iterator below needs the exact entry count, and an empty
    // memtable (or nothing settled) skips the run build without materialising any entry.
    long settledCount = memtable.countSettled(settledSlot);
    long flushedSlot = Math.max(highestFlushedSlot, settledSlot);
    if (settledCount == 0) {
      commitManifest(runs.get(), flushedSlot, null);
      highestFlushedSlot = flushedSlot;
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_MANIFEST_WRITE);
      return null;
    }
    long minSlot = highestFlushedSlot + 1;
    // settledRawIterator walks the skiplist in UtxoKey order — already strictly ascending with
    // unique keys (see UtxoKey) — so the sorted single-pass sink writes byte-identical runs
    // without buffering an index record per key on the heap.
    skipOccupiedRunNames();
    UtxoRun run;
    try {
      run =
          UtxoRun.buildSortedRaw(
              providerDirectory,
              runName(nextRunSeq),
              memtable.settledRawIterator(settledSlot),
              settledCount,
              bitsPerKey);
    } catch (IOException | RuntimeException | Error failure) {
      spendNameIfFilesLeft();
      throw failure;
    }
    nextRunSeq++; // the name is spent once its files exist, whether or not the commit succeeds
    List<RunRef> next = prepend(new RunRef(run, 0, minSlot, settledSlot, run.size()), runs.get());
    commitManifest(next, flushedSlot, run);
    // The frontier moves before the run is published: a writer that can see the run then also
    // sees the frontier covering its keys, so delete() tombstones them rather than removing.
    highestFlushedSlot = flushedSlot;
    runs.set(next); // newest-first, published before the keys are dropped
    RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_MANIFEST_WRITE);
    memtable.removeSettled(settledSlot);
    return run;
  }

  /**
   * Durably write the manifest for {@code nextRuns} at {@code flushedSlot} without touching the
   * in-memory state; on failure close {@code staged} (if any) and remove a torn manifest temporary,
   * then rethrow. See {@link #flush}.
   */
  private void commitManifest(List<RunRef> nextRuns, long flushedSlot, UtxoRun staged)
      throws IOException {
    try {
      if (staged != null) {
        RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_WRITE);
      }
      persistManifest(nextRuns, flushedSlot);
    } catch (IOException | RuntimeException | Error failure) {
      if (staged != null) {
        closeQuietly(staged);
      }
      try {
        providerDirectory.deleteIfExists(Manifest.FILE + ".tmp", false);
      } catch (IOException | RuntimeException cleanupFailed) {
        failure.addSuppressed(cleanupFailed);
      }
      throw failure;
    }
  }

  // --------------------------------------------------------------- compaction

  /**
   * Merge one level's runs if it has reached the fanout, returning whether it did. Picks the newest
   * (lowest-level) over-full contiguous segment, k-way merges it into one level-(n+1) run,
   * publishes the new run set + manifest, then deletes the superseded run files. Safe to call
   * repeatedly (e.g. from a background loop) and concurrently with reads.
   */
  public synchronized boolean compactOnce() throws IOException {
    List<RunRef> cur = runs.get();
    if (cur.size() < fanout) {
      return false;
    }
    int i = 0;
    while (i < cur.size()) {
      int level = cur.get(i).level();
      int j = i;
      while (j < cur.size() && cur.get(j).level() == level) {
        j++;
      }
      if (j - i >= fanout) {
        compactSegment(cur, i, j, level);
        return true;
      }
      i = j;
    }
    return false;
  }

  /** Run {@link #compactOnce} until no level is over-full. */
  public void compactFully() throws IOException {
    while (compactOnce()) {
      // keep merging
    }
  }

  /**
   * Discard <b>all</b> state — every run and the whole memtable — leaving an empty store with an
   * empty manifest. The live-UTxO layer uses this for a hard reset: rebuilding the live set from
   * the snapshot base when a resumed overlay's point cannot be aligned to the chain.
   * Flush/compaction-exclusive; the empty run set is committed to the manifest before the
   * superseded files are deleted, so a crash mid-truncate still opens to a consistent (empty)
   * store.
   *
   * <p><b>S-LSM-TRUNCATE.</b> This used to rewind {@code nextRunSeq} to 0 and then let a failing
   * {@code deleteRunFiles} escape. An IO error there left {@code run-00000000.*} on disk with the
   * sequence pointing back at that name, so the very next flush hit {@link UtxoRun}'s "refusing to
   * replace existing run files" and the live overlay was wedged until restart — and the throw
   * escaped {@code SnapshotUtxoLsm.reset} before {@code head}/{@code volatilePoints}/{@code
   * undoLog} were reset. Three things keep that shut, in order of how much they carry:
   *
   * <ul>
   *   <li>{@code nextRunSeq} is <b>never rewound</b>. Run names stay monotone for the life of the
   *       store, so a file that outlives its manifest entry can never collide with a future run.
   *       This alone removes the wedge, whatever the delete does.
   *   <li>The empty manifest commits before the live reset. A failed commit leaves the runs,
   *       frontier, and memtable intact, so the surviving process can keep reading its old state.
   *   <li>The delete is <b>post-commit cleanup and best-effort</b>. Once the empty manifest is
   *       published these files are orphans by definition — precisely what {@code
   *       deleteRunFilesNotIn} sweeps at the next open — so failing to unlink them costs disk
   *       space, not correctness, and must not be reported as a failed reset.
   * </ul>
   *
   * <p>Note the manifest is still committed <em>before</em> the delete, not after: the manifest is
   * the authority, and deleting first would mean a crash in the middle leaves it naming run files
   * that no longer exist — a store that does not open at all.
   */
  public synchronized void truncate() throws IOException {
    List<RunRef> old = runs.get();
    // Commit the proposed state without changing the live view or releasing its run handles.
    // Even an ambiguous post-rename failure must leave the old files available for recovery.
    commitManifest(List.of(), -1, null);
    runs.set(List.of());
    highestFlushedSlot = -1;
    memtable.clear();
    for (RunRef rr : old) {
      closeQuietly(rr.run());
    }
    List<String> orphaned = new ArrayList<>();
    for (RunRef rr : old) {
      try {
        deleteRunFiles(rr.name());
      } catch (IOException | RuntimeException cleanupFailed) {
        orphaned.add(rr.name());
      }
    }
    if (!orphaned.isEmpty()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠ could not unlink superseded LSM run files after a reset: "
              + orphaned
              + " — they are orphans (the manifest no longer names them) and the next open sweeps"
              + " them; the store is usable and run names stay monotone (S-LSM-TRUNCATE)");
    }
  }

  private void compactSegment(List<RunRef> cur, int start, int end, int level) throws IOException {
    List<RunRef> segment = new ArrayList<>(cur.subList(start, end));
    boolean dropTombstones = (end == cur.size()); // the oldest segment: no older run to shadow
    long minSlot = segment.stream().mapToLong(RunRef::minSlot).min().orElse(0);
    long maxSlot = segment.stream().mapToLong(RunRef::maxSlot).max().orElse(0);

    // S-LSM-COMPACT-HEAP: stream the merge. mergeIterator already emits strictly ascending,
    // deduplicated keys, so the unsorted UtxoRun.build that used to be here was buffering an index
    // record per key (~100 B) purely to sort a stream that was already sorted — synchronously, on
    // the fold thread, under this monitor. A from-genesis node has no snapshot base, so its entire
    // live set passes through one bottom-level merge: > 1 GB at mainnet scale, in one burst, and
    // identically again on every retry. The count is not known until the stream is drained
    // (shadowed entries and dropped tombstones are only discovered on the way through), hence the
    // count-TOLERANT builder; the bound is the sum of the inputs, since the merge can only ever
    // emit fewer records than it consumes.
    long mergedUpperBound = 0;
    for (RunRef rr : segment) {
      mergedUpperBound = Math.addExact(mergedUpperBound, rr.entryCount());
    }
    skipOccupiedRunNames();
    UtxoRun merged;
    try {
      merged =
          UtxoRun.buildSortedUpToRaw(
              providerDirectory,
              runName(nextRunSeq),
              mergeIterator(segment, dropTombstones, baseFloor),
              mergedUpperBound,
              bitsPerKey);
    } catch (IOException | RuntimeException | Error failure) {
      spendNameIfFilesLeft();
      throw failure;
    }
    try {
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_WRITE);
    } catch (RuntimeException failure) {
      closeQuietly(merged);
      spendNameIfFilesLeft();
      throw failure;
    }
    nextRunSeq++;
    RunRef mergedRef = new RunRef(merged, level + 1, minSlot, maxSlot, merged.size());

    List<RunRef> next = new ArrayList<>(cur.size() - segment.size() + 1);
    next.addAll(cur.subList(0, start));
    next.add(mergedRef);
    next.addAll(cur.subList(end, cur.size()));
    List<RunRef> published = List.copyOf(next);
    // Commit before publishing, as flush does (ZD110): the manifest is the authority. On a failed
    // commit nothing is published and the displaced runs stay open and registered, so their mmap
    // arenas and files are neither leaked nor orphaned; only the staged merged run is closed. Its
    // files are left on disk (a failure after the rename can leave a manifest naming them) and the
    // next open sweeps whatever the surviving manifest does not name.
    try {
      persistManifest(published, highestFlushedSlot);
    } catch (IOException | RuntimeException | Error failure) {
      closeQuietly(merged);
      try {
        // a torn manifest temporary would make every later manifest write refuse to run
        providerDirectory.deleteIfExists(Manifest.FILE + ".tmp", false);
      } catch (IOException | RuntimeException cleanupFailed) {
        failure.addSuppressed(cleanupFailed);
      }
      throw failure;
    }
    runs.set(published); // from here the merged run is authoritative

    // The published list no longer owns these runs. Retire every mapping before any unlink
    // can fail; existing reader leases still defer the actual arena release until their exit.
    Exception cleanupFailure = null;
    for (RunRef old : segment) {
      try {
        old.run().close();
      } catch (RuntimeException failure) {
        if (cleanupFailure == null) {
          cleanupFailure = failure;
        } else {
          cleanupFailure.addSuppressed(failure);
        }
      }
    }
    for (RunRef old : segment) {
      try {
        deleteRunFiles(old.name());
      } catch (IOException | RuntimeException failure) {
        if (cleanupFailure == null) {
          cleanupFailure = failure;
        } else {
          cleanupFailure.addSuppressed(failure);
        }
      }
    }
    if (cleanupFailure instanceof IOException ioFailure) {
      throw ioFailure;
    }
    if (cleanupFailure instanceof RuntimeException runtimeFailure) {
      throw runtimeFailure;
    }
  }

  /**
   * A streaming k-way merge of {@code segment} (newest-first): at each key the newest run's value
   * wins; shadowed entries are skipped; tombstones are emitted unless {@code dropTombstones}.
   */
  private static Iterator<UtxoRun.RawEntry> mergeIterator(
      List<RunRef> segment, boolean dropTombstones, BaseFloor baseFloor) {
    return LsmRunMerge.mergeIterator(segment, dropTombstones, baseFloor);
  }

  // ------------------------------------------------------------------ admin

  /**
   * The highest settled slot folded into the runs — the slot from which to replay the block log.
   */
  @Override
  public long highestFlushedSlot() {
    return highestFlushedSlot;
  }

  /** Live memtable entry count (volatile window). */
  public long memtableSize() {
    return memtable.size();
  }

  /** Approximate memtable heap footprint in bytes. */
  public long memtableApproxBytes() {
    return memtable.approxBytes();
  }

  /** Number of on-disk runs currently in the store. */
  public int runCount() {
    return runs.get().size();
  }

  /** Run levels newest-first — for diagnostics and tests. */
  public List<Integer> runLevels() {
    return runs.get().stream().map(RunRef::level).toList();
  }

  @Override
  public synchronized void close() {
    closed = true;
    try {
      for (RunRef rr : runs.get()) {
        closeQuietly(rr.run());
      }
    } finally {
      dirLock.release(); // release the single-writer lock so a fresh start can re-acquire it
      if (closeProviderDirectory) {
        providerDirectory.close();
      }
    }
  }

  // ----------------------------------------------------------------- internals

  private void persistManifest() throws IOException {
    persistManifest(runs.get(), highestFlushedSlot);
  }

  /** Write the manifest for an explicit run set and frontier (the current {@code nextRunSeq}). */
  private void persistManifest(List<RunRef> runSet, long flushedSlot) throws IOException {
    List<Manifest.Entry> entries =
        runSet.stream()
            .map(
                r ->
                    new Manifest.Entry(
                        r.name(), r.level(), r.minSlot(), r.maxSlot(), r.entryCount()))
            .toList();
    Manifest manifest = new Manifest(nextRunSeq, flushedSlot, entries);
    manifest.write(providerDirectory);
  }

  private static List<RunRef> prepend(RunRef ref, List<RunRef> old) {
    List<RunRef> next = new ArrayList<>(old.size() + 1);
    next.add(ref);
    next.addAll(old);
    return List.copyOf(next);
  }

  static String runName(long seq) {
    return String.format("run-%08x", seq);
  }

  /**
   * Whether any file of the run named for {@code seq} is on disk (an unpublished leftover: a failed
   * build whose best-effort cleanup also failed, or an orphan from an earlier failure).
   */
  private boolean runFilesExist(long seq) {
    String name = runName(seq);
    return providerDirectory.exists(name + ".dat")
        || providerDirectory.exists(name + ".idx")
        || providerDirectory.exists(name + ".bloom");
  }

  /**
   * Advance {@link #nextRunSeq} past any run name whose files are already on disk, so a leftover
   * from a failed build can never make every later flush or compaction refuse to run (ZD109). Names
   * stay monotone; skipped names are orphans the next open sweeps.
   */
  private void skipOccupiedRunNames() {
    while (runFilesExist(nextRunSeq)) {
      nextRunSeq++;
    }
  }

  /** After a failed build: spend the current name if it left files behind (see above). */
  private void spendNameIfFilesLeft() {
    if (runFilesExist(nextRunSeq)) {
      nextRunSeq++;
    }
  }

  /**
   * Retire a run: no new read lease is granted, and its mapping is released as soon as no reader
   * holds one — now if none does, else by the last reader ({@link UtxoRun#close}). The arena is
   * never closed under a reader, so no reader is handed the close as an asynchronous exception (and
   * the interrupt status HotSpot sets with it). Its files may be deleted meanwhile: an existing
   * mapping stays valid until it is released.
   */
  private static void closeQuietly(UtxoRun run) {
    try {
      run.close();
    } catch (IllegalStateException alreadyClosed) {
      // the mapping is already released; nothing is left to free
    }
  }

  private void deleteRunFiles(String name) throws IOException {
    providerDirectory.deleteIfExists(name + ".idx", false);
    RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_OLD_RUN_DELETE);
    providerDirectory.deleteIfExists(name + ".dat", false);
    RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_OLD_RUN_DELETE);
    providerDirectory.deleteIfExists(name + ".bloom", false);
    RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_OLD_RUN_DELETE);
    providerDirectory.forceDirectory();
    RollbackUtxoStoreSupport.fault(
        RollbackUtxoStoreSupport.FaultPoint.AFTER_OLD_RUNS_DIRECTORY_FSYNC);
  }

  // ----------------------------------------------------- single-writer lock (RCA a09faa6f)

  /** The held directory lock — the {@link FileLock} and the {@link FileChannel} it lives on. */
  private record DirLock(FileChannel channel, FileLock lock) {
    /** Release the lock and close the channel; best-effort (the OS also releases on JVM exit). */
    void release() {
      try {
        lock.release();
      } catch (IOException | RuntimeException ignored) {
        // Already released (e.g. the channel closed) — nothing to do.
      }
      try {
        channel.close();
      } catch (IOException | RuntimeException ignored) {
        // Best-effort.
      }
    }
  }

  /**
   * Open the standalone Path API through the same stable, handle-relative directory backend as the
   * provider API. All run, manifest, lock, and deletion operations then use one durability
   * protocol.
   */
  private static RollbackUtxoStoreSupport.SecureDirectory openStandaloneDirectory(Path dir)
      throws IOException {
    Files.createDirectories(dir);
    return RollbackUtxoStoreSupport.SecureDirectory.open(dir);
  }

  /** Acquire the lifetime single-writer lock before inspecting or deleting any live file. */
  private static DirLock acquireDirLock(RollbackUtxoStoreSupport.SecureDirectory directory)
      throws IOException {
    FileChannel channel;
    if (directory.exists(LOCK_FILE)) {
      directory.requireRegular(LOCK_FILE);
      channel =
          directory.openFileChannel(
              LOCK_FILE, StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS);
    } else {
      channel =
          directory.openFileChannel(
              LOCK_FILE,
              StandardOpenOption.CREATE_NEW,
              StandardOpenOption.WRITE,
              java.nio.file.LinkOption.NOFOLLOW_LINKS);
      directory.pinNewRegular(LOCK_FILE);
      directory.forceDirectory();
    }
    FileLock lock;
    try {
      lock = channel.tryLock();
    } catch (OverlappingFileLockException heldInThisJvm) {
      closeChannelQuietly(channel);
      throw lockedByAnother(directory.root);
    } catch (IOException | RuntimeException | Error failure) {
      closeChannelQuietly(channel);
      throw failure;
    }
    if (lock == null) {
      closeChannelQuietly(channel);
      throw lockedByAnother(directory.root);
    }
    return new DirLock(channel, lock);
  }

  private static IllegalStateException lockedByAnother(Path dir) {
    return new IllegalStateException(
        "utxo store dir "
            + dir
            + " is locked by another bean process; refusing to open — kill the orphan JVM first"
            + " (a second writer would corrupt the LSM). RCA a09faa6f.");
  }

  private static void closeChannelQuietly(FileChannel channel) {
    try {
      channel.close();
    } catch (IOException | RuntimeException ignored) {
      // Best-effort.
    }
  }

  /**
   * Delete every {@code run-*} file whose run name is not in {@code live} (crash orphans / wipe).
   */
  private static void deleteRunFilesNotIn(
      RollbackUtxoStoreSupport.SecureDirectory directory, Set<String> live) throws IOException {
    boolean deleted = false;
    for (String file : directory.names()) {
      if (!file.startsWith("run-")) {
        continue;
      }
      int dot = file.lastIndexOf('.');
      String runName = dot < 0 ? file : file.substring(0, dot);
      if (!live.contains(runName)) {
        directory.deleteIfExists(file, false);
        RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_OLD_RUN_DELETE);
        deleted = true;
      }
    }
    if (deleted) {
      directory.forceDirectory();
      RollbackUtxoStoreSupport.fault(
          RollbackUtxoStoreSupport.FaultPoint.AFTER_OLD_RUNS_DIRECTORY_FSYNC);
    }
  }
}
