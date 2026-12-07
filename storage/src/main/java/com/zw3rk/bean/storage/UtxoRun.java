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

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * One immutable LSM run: a sorted, memory-mapped index over a raw value-byte segment, fronted by a
 * {@link BloomFilter}, with explicit <b>tombstones</b> for deletions. This is {@link RawUtxoStore}
 * generalised into a building block of the {@link LsmUtxoStore} engine (ADR-0022): the engine holds
 * several runs newest-to-oldest plus an in-memory memtable, and a key is resolved by consulting
 * them in order until a {@link UtxoLookup.Present} value or a {@link UtxoLookup.Tombstone}
 * (deletion) is found.
 *
 * <p>Three files in a directory, named after the run:
 *
 * <ul>
 *   <li>{@code <name>.idx} — header then a sorted array of fixed 52-byte records {@code key(40) ‖
 *       offset(8 BE) ‖ len(4 BE)}, sorted by the 40-byte key {@code txId ‖ ix-BE}. {@code len ==
 *       -1} ({@link #TOMBSTONE_LEN}) marks a <b>tombstone</b> (the key is deleted; {@code offset}
 *       unused). Lookup is an O(log n) binary search.
 *   <li>{@code <name>.dat} — present values concatenated; a record's {@code (offset,len)} slices
 *       its value (the raw TxOut CBOR, verbatim, so query results stay byte-exact with a stock
 *       node).
 *   <li>{@code <name>.bloom} — the {@link BloomFilter} over <i>all</i> keys (present and
 *       tombstoned). It remains part of the run format, but is not authoritative until the three
 *       files gain cross-bound integrity metadata; lookups confirm against the index so corrupt
 *       Bloom bits can never hide a value or tombstone.
 * </ul>
 *
 * <p>Byte-oriented like {@link RawUtxoStore} (keys {@code (txId,ix)}, opaque {@code byte[]} values)
 * — no ledger types, so {@code storage} stays a leaf. Mapping uses the FFM API ({@link
 * MemorySegment}, 64-bit offsets) so index/data files address well past 2&nbsp;GiB.
 */
public final class UtxoRun implements AutoCloseable {

  private static final int MAGIC = 0x4252554E; // "BRUN"

  /**
   * Index format version. <b>3</b> appends an 8-byte trailer, {@code CRC32C(records) ‖
   * CRC32C(<name>.dat)}, so a flipped byte in a persisted TxOut is detected at open (CN30, the
   * reference's whole-file CRC in {@code Storage/LedgerDB/V2/InMemory.hs}). <b>2</b>, still read,
   * has a 4-byte trailer over the records only (S-LSM-RUNCRC). <b>1</b>, still read, has no trailer.
   * Existing v1/v2 runs are never rewritten: they open with their data bytes unverified, which is
   * counted ({@link #unverifiedDataRunsOpened}) and logged.
   *
   * <p>The record checksum covers the records — key, offset and length — and not the 16-byte
   * header. The header's count is pinned instead by requiring the file to be exactly {@code
   * HEADER_BYTES + count · RECORD_BYTES + trailer} long, which is a stronger statement than a
   * checksum over a number that must anyway agree with the file size; and keeping the header out of
   * the digest is what lets {@link #buildSortedUpTo} patch the count in after the records are
   * written.
   *
   * <p>The data checksum is verified once, at open, in one sequential pass over the mapped file
   * (the same trade as the index CRC; opt out with the same {@code skipSortCheck} property or the
   * narrower {@code -Dcardano.bean.utxorun.skipDataCheck=true}). A run this process has just built
   * is not re-read.
   */
  private static final int VERSION = 3;

  private static final int INDEX_CRC_VERSION = 2;
  private static final int LEGACY_VERSION_NO_CHECKSUM = 1;
  private static final int HEADER_BYTES = 16; // magic(4) ‖ version(4) ‖ count(8)
  private static final int CHECKSUM_BYTES = 4; // one CRC32C word

  /** Trailer length for an index format version: none (1), records CRC (2), records + data (3). */
  private static int trailerBytes(int version) {
    return version >= VERSION
        ? 2 * CHECKSUM_BYTES
        : version >= INDEX_CRC_VERSION ? CHECKSUM_BYTES : 0;
  }
  private static final int TX_ID_BYTES = 32;
  static final int KEY_BYTES = 40; // txId(32) ‖ ix(8 BE)
  private static final int RECORD_BYTES = 52; // key(40) ‖ offset(8) ‖ len(4)

  /** Sentinel {@code len} marking a tombstone (deletion) rather than a present value. */
  static final int TOMBSTONE_LEN = -1;

  private static final byte[] EMPTY = new byte[0];

  private static final ValueLayout.OfLong LONG_BE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  /**
   * Big-endian 64-bit view over a {@code byte[]}, for comparing a 40-byte search key word-wise
   * against the index without materialising anything. Package-visible so {@link RawUtxoStore} runs
   * the same word-wise search.
   */
  static final VarHandle BA_LONG_BE =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

  private static final ValueLayout.OfInt INT_BE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  /**
   * Big-endian 32-bit view over a {@code byte[]}, for writing the trailing length word of an index
   * record directly into the scratch array.
   */
  private static final VarHandle BA_INT_BE =
      MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);

  private final String name;
  private final Arena arena; // owns the three mmap'd segments; released once retired and idle

  /**
   * Reader leases and the retirement of the mapping, in one word: the low bits count the readers
   * inside the run ({@link #tryAcquire} .. {@link #release}), {@link #RETIRED} refuses new leases,
   * {@link #CLOSED} marks the arena closed.
   *
   * <p>Why: closing a shared {@link Arena} while another thread is inside one of its segments makes
   * the JDK deliver the close to that thread as an asynchronous exception, and HotSpot, delivering
   * it, also sets that thread's interrupt status — with no {@code Thread.interrupt()} call. The
   * reader's next interruptible channel operation then fails with {@code
   * ClosedByInterruptException} and the JDK closes that channel. So a retired run's arena is closed
   * only when no reader is inside it: by {@link #close} when it is idle, else by the last reader's
   * {@link #release}.
   *
   * <p>The stray interrupt is JDK 22–25 behaviour: the close has been delivered as an asynchronous
   * exception since JDK-8310644 (JDK 22), and {@code JavaThread::install_async_exception} set the
   * interrupt status of a platform thread until JDK-8306324 (JDK 26). JDK 21 refuses the close
   * instead. Reproducer, version matrix and references: {@code
   * lode/postmortem/2026-11-21-lsm-shared-arena-close-interrupts-reader.md}.
   */
  private final java.util.concurrent.atomic.AtomicInteger leases =
      new java.util.concurrent.atomic.AtomicInteger();

  private static final int RETIRED = 1 << 30;
  private static final int CLOSED = 1 << 29;
  private static final int READERS = CLOSED - 1;
  private final MemorySegment index; // the whole <name>.idx file
  private final MemorySegment data; // the whole <name>.dat file (NULL when no present bytes)
  private final long count;

  /**
   * Index records the UNSORTED {@link #build} has held on heap, process-wide (S-LSM-COMPACT-HEAP).
   *
   * <p>{@code build} must collect a {@code Rec} per entry — key, offset and length, ~100 B once the
   * array headers are counted — because it has to sort them before it can write the index. That is
   * the whole reason a caller with an already-sorted stream must use {@link #buildSorted} or {@link
   * #buildSortedUpTo} instead. Counted once per build rather than per record, so it costs one
   * atomic add on a path that has just written a whole run.
   */
  private static final java.util.concurrent.atomic.AtomicLong HEAP_BUFFERED_INDEX_RECORDS =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * @see #HEAP_BUFFERED_INDEX_RECORDS
   */
  public static long heapBufferedIndexRecords() {
    return HEAP_BUFFERED_INDEX_RECORDS.get();
  }

  /**
   * AR4-06(c): disk bit-rot that flips a key byte silently misroutes the binary search to ABSENT
   * with no alarm. Validate the index is strictly ascending on open — a one-time O(n) sequential
   * mmap scan, sub-second at node-scale UTxO (~3M entries). Off by default only for the huge
   * from-genesis analytics index (hundreds of millions of entries), where the scan cost outweighs
   * the benefit and the per-lookup key confirmation already guards correctness: {@code
   * -Dcardano.bean.utxorun.skipSortCheck=true}.
   */
  private static final boolean SKIP_SORT_CHECK =
      Boolean.getBoolean("cardano.bean.utxorun.skipSortCheck");

  private static final System.Logger LOG = System.getLogger(UtxoRun.class.getName());

  /** CN30: opt out of the open-time {@code .dat} CRC32C pass only (the index checks still run). */
  private static final boolean SKIP_DATA_CHECK =
      Boolean.getBoolean("cardano.bean.utxorun.skipDataCheck");

  /** Pre-v3 runs opened without a value-byte checksum, process-wide (CN30 compatibility count). */
  private static final java.util.concurrent.atomic.LongAdder UNVERIFIED_DATA_RUNS =
      new java.util.concurrent.atomic.LongAdder();

  /** Runs opened whose {@code .dat} bytes could not be checksum-verified because they are v1/v2. */
  public static long unverifiedDataRunsOpened() {
    return UNVERIFIED_DATA_RUNS.sum();
  }

  private UtxoRun(
      String name,
      Arena arena,
      MemorySegment index,
      MemorySegment data,
      long count,
      int version,
      boolean verifyOnOpen) {
    this.name = name;
    this.arena = arena;
    this.index = index;
    this.data = data;
    this.count = count;
    // S-LSM-RUNCRC. Shares the SKIP_SORT_CHECK gate with the ascending scan below because it is the
    // same trade: one sequential O(n) pass over the index at open, which the huge from-genesis
    // analytics index opts out of. The two checks catch different things and neither replaces the
    // other — the CRC covers every byte including the offsets and lengths the ordering scan cannot
    // see, while the ordering scan catches a builder that produced a self-consistent but mis-sorted
    // index. The CRC is much the cheaper of the two (a chunked digest against two 40-byte array
    // allocations per record), so it runs first.
    if (verifyOnOpen && !SKIP_SORT_CHECK && version >= INDEX_CRC_VERSION) {
      verifyIndexChecksum(name, index, count);
    }
    if (verifyOnOpen && !SKIP_SORT_CHECK && !SKIP_DATA_CHECK) {
      if (version >= VERSION) {
        verifyDataChecksum(name, index, data, count);
      } else {
        UNVERIFIED_DATA_RUNS.increment();
        LOG.log(
            System.Logger.Level.INFO,
            "UtxoRun {0}: format v{1} has no value-byte CRC32C; its .dat bytes are unverified (CN30)."
                + " New runs are written as v3.",
            name,
            version);
      }
    }
    if (verifyOnOpen && !SKIP_SORT_CHECK && count > 1) {
      for (long i = 1; i < count; i++) {
        if (compareAdjacentRecordKeys(i - 1, i) >= 0) {
          throw new StorageException(
              "UtxoRun index "
                  + name
                  + " is not strictly ascending at record "
                  + i
                  + " — corrupt index (binary search would misroute); rebuild the run");
        }
      }
    }
  }

  /** One run entry: a present value, or a tombstone (deletion marker) for {@code (txId, ix)}. */
  public record Entry(byte[] txId, long ix, byte[] value, boolean tombstone) implements RunRecord {
    public Entry {
      if (txId.length != 32) {
        throw new IllegalArgumentException("txId must be 32 bytes, was " + txId.length);
      }
      if (ix < 0) {
        throw new IllegalArgumentException("ix must be non-negative, was " + ix);
      }
      if (value == null) {
        throw new IllegalArgumentException(
            "value must be non-null (use Entry.tombstone for a delete)");
      }
      txId = txId.clone();
      value = value.length == 0 ? EMPTY : value.clone();
    }

    public static Entry of(byte[] txId, long ix, byte[] value) {
      return new Entry(txId, ix, value, false);
    }

    public static Entry tombstone(byte[] txId, long ix) {
      return new Entry(txId, ix, EMPTY, true);
    }
  }

  /**
   * Structural view over a sorted-run entry for the single-pass build sink — implemented by {@link
   * Entry} and {@link RawEntry} alike so the flush/compaction builders share one streaming core.
   */
  interface RunRecord {
    byte[] txId();

    long ix();

    byte[] value();

    boolean tombstone();
  }

  /**
   * One run entry borrowing its arrays: a present value, or a tombstone (deletion marker) for
   * {@code (txId, ix)}. Unlike {@link Entry} there is no validation and no defensive cloning — the
   * producer ({@link MemTable#collectSettledRaw}, the merge iterator) hands over arrays the build
   * consumes synchronously, so every byte is copied into the run file before the source can be
   * dropped or mutated.
   */
  record RawEntry(byte[] txId, long ix, byte[] value, boolean tombstone) implements RunRecord {}

  // Lookups return the shared {@link UtxoLookup} (Present | Tombstone | Absent) so the engine can
  // merge a run with the memtable and other runs uniformly.

  // ---------------------------------------------------------------- building

  /**
   * Build a run named {@code name} in {@code dir} from {@code entries} (any order; keys must be
   * unique — the memtable/merge that feeds this guarantees it). Present values stream to {@code
   * <name>.dat}; the index records are sorted and written to {@code <name>.idx}; a bloom over all
   * keys is written to {@code <name>.bloom}. Returns the run open (mmap'd) for reading.
   */
  public static UtxoRun build(Path dir, String name, Iterator<Entry> entries, int bitsPerKey)
      throws IOException {
    Files.createDirectories(dir);
    Path datPath = dir.resolve(name + ".dat");
    Path idxPath = dir.resolve(name + ".idx");
    Path bloomPath = dir.resolve(name + ".bloom");
    if (Files.exists(datPath, LinkOption.NOFOLLOW_LINKS)
        || Files.exists(idxPath, LinkOption.NOFOLLOW_LINKS)
        || Files.exists(bloomPath, LinkOption.NOFOLLOW_LINKS)) {
      throw new StorageException("refusing to replace existing run files for " + name);
    }

    // Hold only fixed-size index records on the heap (40-byte key + offset/len); present values
    // stream straight to .dat so build heap does not scale with the value bytes.
    List<Rec> recs = new ArrayList<>();
    long offset = 0;
    java.util.zip.CRC32C dataChecksum = new java.util.zip.CRC32C();
    boolean datCreated = false;
    boolean idxCreated = false;
    boolean bloomCreated = false;
    try {
      try (OutputStream out =
          new BufferedOutputStream(
              Files.newOutputStream(
                  datPath,
                  StandardOpenOption.CREATE_NEW,
                  StandardOpenOption.WRITE,
                  LinkOption.NOFOLLOW_LINKS))) {
        datCreated = true;
        while (entries.hasNext()) {
          Entry e = entries.next();
          byte[] key = key(e.txId(), e.ix());
          if (e.tombstone()) {
            recs.add(new Rec(key, 0, TOMBSTONE_LEN));
          } else {
            byte[] value = e.value();
            out.write(value);
            dataChecksum.update(value, 0, value.length);
            recs.add(new Rec(key, offset, value.length));
            offset += value.length;
          }
        }
      }

      HEAP_BUFFERED_INDEX_RECORDS.addAndGet(recs.size());
      recs.sort((a, b) -> compareKey(a.key, b.key));

      BloomFilter bloom = BloomFilter.create(recs.size(), bitsPerKey);
      for (Rec r : recs) {
        bloom.add(h1(r.key), h2(r.key));
      }

      try (DataOutputStream out =
          new DataOutputStream(
              new BufferedOutputStream(
                  Files.newOutputStream(
                      idxPath,
                      StandardOpenOption.CREATE_NEW,
                      StandardOpenOption.WRITE,
                      LinkOption.NOFOLLOW_LINKS)))) {
        idxCreated = true;
        out.writeInt(MAGIC);
        out.writeInt(VERSION);
        out.writeLong(recs.size());
        java.util.zip.CRC32C checksum = new java.util.zip.CRC32C();
        byte[] scratch = new byte[RECORD_BYTES];
        for (Rec r : recs) {
          writeRecord(out, checksum, scratch, r.key, r.offset, r.len);
        }
        out.writeInt((int) checksum.getValue());
        out.writeInt((int) dataChecksum.getValue());
      }

      try (DataOutputStream out =
          new DataOutputStream(
              new BufferedOutputStream(
                  Files.newOutputStream(
                      bloomPath,
                      StandardOpenOption.CREATE_NEW,
                      StandardOpenOption.WRITE,
                      LinkOption.NOFOLLOW_LINKS)))) {
        bloomCreated = true;
        bloom.writeTo(out);
      }

      // Durability: the run files must be on disk before a manifest commits to them (Stage 3).
      fsync(datPath);
      fsync(idxPath);
      fsync(bloomPath);
      return open(dir, name);
    } catch (IOException | RuntimeException | Error failure) {
      if (datCreated) {
        deleteBuildFile(datPath);
      }
      if (idxCreated) {
        deleteBuildFile(idxPath);
      }
      if (bloomCreated) {
        deleteBuildFile(bloomPath);
      }
      throw failure;
    }
  }

  static UtxoRun build(
      RollbackUtxoStoreSupport.SecureDirectory directory,
      String name,
      Iterator<Entry> entries,
      int bitsPerKey)
      throws IOException {
    String datName = name + ".dat";
    String idxName = name + ".idx";
    String bloomName = name + ".bloom";
    if (directory.exists(datName) || directory.exists(idxName) || directory.exists(bloomName)) {
      throw new StorageException("refusing to replace existing run files for " + name);
    }
    List<Rec> recs = new ArrayList<>();
    long offset = 0;
    java.util.zip.CRC32C dataChecksum = new java.util.zip.CRC32C();
    boolean datCreated = false;
    boolean idxCreated = false;
    boolean bloomCreated = false;
    try {
      try (OutputStream out = new BufferedOutputStream(directory.createOutput(datName))) {
        datCreated = true;
        directory.pinNewRegular(datName);
        while (entries.hasNext()) {
          Entry entry = entries.next();
          byte[] key = key(entry.txId(), entry.ix());
          if (entry.tombstone()) {
            recs.add(new Rec(key, 0, TOMBSTONE_LEN));
          } else {
            byte[] value = entry.value();
            out.write(value);
            dataChecksum.update(value, 0, value.length);
            recs.add(new Rec(key, offset, value.length));
            offset = Math.addExact(offset, value.length);
          }
        }
      }
      HEAP_BUFFERED_INDEX_RECORDS.addAndGet(recs.size());
      recs.sort((left, right) -> compareKey(left.key, right.key));
      BloomFilter bloom = BloomFilter.create(recs.size(), bitsPerKey);
      for (Rec record : recs) {
        bloom.add(h1(record.key), h2(record.key));
      }
      try (DataOutputStream out =
          new DataOutputStream(new BufferedOutputStream(directory.createOutput(idxName)))) {
        idxCreated = true;
        directory.pinNewRegular(idxName);
        out.writeInt(MAGIC);
        out.writeInt(VERSION);
        out.writeLong(recs.size());
        java.util.zip.CRC32C checksum = new java.util.zip.CRC32C();
        byte[] scratch = new byte[RECORD_BYTES];
        for (Rec record : recs) {
          writeRecord(out, checksum, scratch, record.key, record.offset, record.len);
        }
        out.writeInt((int) checksum.getValue());
        out.writeInt((int) dataChecksum.getValue());
      }
      try (DataOutputStream out =
          new DataOutputStream(new BufferedOutputStream(directory.createOutput(bloomName)))) {
        bloomCreated = true;
        directory.pinNewRegular(bloomName);
        bloom.writeTo(out);
      }
      forceProviderFile(directory, datName);
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_DATA_FSYNC);
      forceProviderFile(directory, idxName);
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_INDEX_FSYNC);
      forceProviderFile(directory, bloomName);
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_BLOOM_FSYNC);
      directory.requireRegular(datName);
      directory.requireRegular(idxName);
      directory.requireRegular(bloomName);
      RollbackUtxoStoreSupport.fault(
          RollbackUtxoStoreSupport.FaultPoint.BEFORE_RUN_DIRECTORY_FSYNC);
      directory.forceDirectory();
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_DIRECTORY_FSYNC);
      return open(directory, name);
    } catch (IOException | RuntimeException | Error failure) {
      deleteProviderBuildFiles(
          directory,
          datCreated ? datName : null,
          idxCreated ? idxName : null,
          bloomCreated ? bloomName : null);
      throw failure;
    }
  }

  /**
   * Build from an already strictly sorted, duplicate-free stream with an exact declared count.
   *
   * <p>Unlike {@link #build}, this path never collects index records: data, fixed-width index and
   * bloom are written in one pass, so heap is bounded by the bloom plus the current entry. It is
   * the internal provider bootstrap sink after the facade's bounded external sort.
   */
  static UtxoRun buildSorted(
      Path dir, String name, Iterator<Entry> sortedEntries, long expectedCount, int bitsPerKey)
      throws IOException {
    if (expectedCount < 0) {
      throw new IllegalArgumentException("expectedCount must be non-negative");
    }
    Files.createDirectories(dir);
    Path datPath = dir.resolve(name + ".dat");
    Path idxPath = dir.resolve(name + ".idx");
    Path bloomPath = dir.resolve(name + ".bloom");
    if (Files.exists(datPath, LinkOption.NOFOLLOW_LINKS)
        || Files.exists(idxPath, LinkOption.NOFOLLOW_LINKS)
        || Files.exists(bloomPath, LinkOption.NOFOLLOW_LINKS)) {
      throw new StorageException("refusing to replace existing run files for " + name);
    }

    BloomFilter bloom = BloomFilter.create(expectedCount, bitsPerKey);
    long count = 0;
    long offset = 0;
    java.util.zip.CRC32C dataChecksum = new java.util.zip.CRC32C();
    byte[] key = new byte[KEY_BYTES];
    byte[] previousKey = new byte[KEY_BYTES];
    boolean hasPrevious = false;
    try (OutputStream data =
            new BufferedOutputStream(
                Files.newOutputStream(
                    datPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE));
        DataOutputStream index =
            new DataOutputStream(
                new BufferedOutputStream(
                    Files.newOutputStream(
                        idxPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)))) {
      index.writeInt(MAGIC);
      index.writeInt(VERSION);
      index.writeLong(expectedCount);
      java.util.zip.CRC32C checksum = new java.util.zip.CRC32C();
      byte[] scratch = new byte[RECORD_BYTES];
      while (sortedEntries.hasNext()) {
        if (count >= expectedCount) {
          throw new StorageException("sorted run input exceeds declared count " + expectedCount);
        }
        Entry entry = sortedEntries.next();
        packKeyInto(entry.txId(), entry.ix(), key);
        if (hasPrevious && compareKey(previousKey, key) >= 0) {
          throw new StorageException("sorted run input is out of order or contains a duplicate");
        }
        int length;
        long valueOffset;
        if (entry.tombstone()) {
          valueOffset = 0;
          length = TOMBSTONE_LEN;
        } else {
          byte[] value = entry.value();
          valueOffset = offset;
          length = value.length;
          data.write(value);
          dataChecksum.update(value, 0, value.length);
          offset = Math.addExact(offset, value.length);
        }
        writeRecord(index, checksum, scratch, key, valueOffset, length);
        bloom.add(h1(key), h2(key));
        count++;
        byte[] tmp = previousKey;
        previousKey = key;
        key = tmp;
        hasPrevious = true;
      }
      if (count != expectedCount) {
        throw new StorageException(
            "sorted run input count " + count + " != declared " + expectedCount);
      }
      index.writeInt((int) checksum.getValue());
      index.writeInt((int) dataChecksum.getValue());
    } catch (IOException | RuntimeException | Error failure) {
      deleteBuildFile(datPath);
      deleteBuildFile(idxPath);
      deleteBuildFile(bloomPath);
      throw failure;
    }

    try (DataOutputStream out =
        new DataOutputStream(
            new BufferedOutputStream(
                Files.newOutputStream(
                    bloomPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)))) {
      bloom.writeTo(out);
    } catch (IOException | RuntimeException | Error failure) {
      deleteBuildFile(datPath);
      deleteBuildFile(idxPath);
      deleteBuildFile(bloomPath);
      throw failure;
    }
    try {
      fsync(datPath);
      fsync(idxPath);
      fsync(bloomPath);
      return open(dir, name, false);
    } catch (IOException | RuntimeException | Error failure) {
      deleteBuildFile(datPath);
      deleteBuildFile(idxPath);
      deleteBuildFile(bloomPath);
      throw failure;
    }
  }

  static UtxoRun buildSorted(
      RollbackUtxoStoreSupport.SecureDirectory directory,
      String name,
      Iterator<Entry> sortedEntries,
      long expectedCount,
      int bitsPerKey)
      throws IOException {
    return buildSortedInternal(directory, name, sortedEntries, expectedCount, true, bitsPerKey);
  }

  /**
   * Zero-copy sibling of {@link #buildSorted} for an exact-count stream of borrowed {@link
   * RawEntry} records — what a flush has. The entry arrays are shared (never cloned) and every
   * value byte is copied into the run file synchronously, so the producer must keep its arrays
   * alive only for the call.
   */
  static UtxoRun buildSortedRaw(
      RollbackUtxoStoreSupport.SecureDirectory directory,
      String name,
      Iterator<RawEntry> sortedEntries,
      long expectedCount,
      int bitsPerKey)
      throws IOException {
    return buildSortedInternal(directory, name, sortedEntries, expectedCount, true, bitsPerKey);
  }

  /**
   * Count-tolerant sibling of {@link #buildSorted}: the caller knows only an UPPER BOUND on how
   * many records the sorted stream will yield (S-LSM-COMPACT-HEAP).
   *
   * <p>This is what an LSM compaction has. {@code mergeIterator} already emits strictly ascending,
   * deduplicated keys, but how many it will emit is not known until it has been drained: shadowed
   * entries and dropped tombstones are only discovered on the way through. Before this existed,
   * compaction therefore used the unsorted {@link #build}, which buffers an index record per key
   * (~100 B) purely so it can sort a stream that was already sorted — on the fold thread, under the
   * store monitor, with a from-genesis node's entire live set in one bottom-level merge. That is a
   * deterministic OOM cliff that repeats on every retry.
   *
   * <p>The trick is small: write a placeholder count into the index header, stream the records
   * exactly as {@link #buildSorted} does, then patch the header with the drained count before the
   * index is fsync'd. Heap is bounded by the bloom filter (sized for {@code maximumCount}, a few
   * bits per key) plus the current entry. The strict-ascending check is unchanged — an out-of-order
   * or duplicate key is still refused, which is what keeps a corrupt merge from becoming a silently
   * misrouted binary search.
   *
   * @param maximumCount an upper bound on the stream's length; exceeding it is refused
   */
  static UtxoRun buildSortedUpTo(
      RollbackUtxoStoreSupport.SecureDirectory directory,
      String name,
      Iterator<Entry> sortedEntries,
      long maximumCount,
      int bitsPerKey)
      throws IOException {
    return buildSortedInternal(directory, name, sortedEntries, maximumCount, false, bitsPerKey);
  }

  /**
   * Zero-copy sibling of {@link #buildSortedUpTo} for an upper-bounded stream of borrowed {@link
   * RawEntry} records — what a compaction has. See {@link #buildSortedRaw}.
   */
  static UtxoRun buildSortedUpToRaw(
      RollbackUtxoStoreSupport.SecureDirectory directory,
      String name,
      Iterator<RawEntry> sortedEntries,
      long maximumCount,
      int bitsPerKey)
      throws IOException {
    return buildSortedInternal(directory, name, sortedEntries, maximumCount, false, bitsPerKey);
  }

  private static UtxoRun buildSortedInternal(
      RollbackUtxoStoreSupport.SecureDirectory directory,
      String name,
      Iterator<? extends RunRecord> sortedEntries,
      long declaredCount,
      boolean exactCount,
      int bitsPerKey)
      throws IOException {
    if (declaredCount < 0) {
      throw new IllegalArgumentException("expectedCount must be non-negative");
    }
    long expectedCount = declaredCount;
    String datName = name + ".dat";
    String idxName = name + ".idx";
    String bloomName = name + ".bloom";
    if (directory.exists(datName) || directory.exists(idxName) || directory.exists(bloomName)) {
      throw new StorageException("refusing to replace existing run files for " + name);
    }
    BloomFilter bloom = BloomFilter.create(expectedCount, bitsPerKey);
    long count = 0;
    long offset = 0;
    java.util.zip.CRC32C dataChecksum = new java.util.zip.CRC32C();
    byte[] key = new byte[KEY_BYTES];
    byte[] previousKey = new byte[KEY_BYTES];
    boolean hasPrevious = false;
    boolean datCreated = false;
    boolean idxCreated = false;
    boolean bloomCreated = false;
    try {
      try (OutputStream data = new BufferedOutputStream(directory.createOutput(datName));
          DataOutputStream index =
              new DataOutputStream(new BufferedOutputStream(directory.createOutput(idxName)))) {
        datCreated = true;
        idxCreated = true;
        directory.pinNewRegular(datName);
        directory.pinNewRegular(idxName);
        index.writeInt(MAGIC);
        index.writeInt(VERSION);
        index.writeLong(expectedCount);
        java.util.zip.CRC32C checksum = new java.util.zip.CRC32C();
        byte[] scratch = new byte[RECORD_BYTES];
        while (sortedEntries.hasNext()) {
          if (count >= expectedCount) {
            throw new StorageException("sorted run input exceeds declared count " + expectedCount);
          }
          RunRecord entry = sortedEntries.next();
          packKeyInto(entry.txId(), entry.ix(), key);
          if (hasPrevious && compareKey(previousKey, key) >= 0) {
            throw new StorageException("sorted run input is out of order or contains a duplicate");
          }
          int length;
          long valueOffset;
          if (entry.tombstone()) {
            valueOffset = 0;
            length = TOMBSTONE_LEN;
          } else {
            byte[] value = entry.value();
            valueOffset = offset;
            length = value.length;
            data.write(value);
            dataChecksum.update(value, 0, value.length);
            offset = Math.addExact(offset, value.length);
          }
          writeRecord(index, checksum, scratch, key, valueOffset, length);
          bloom.add(h1(key), h2(key));
          count++;
          byte[] tmp = previousKey;
          previousKey = key;
          key = tmp;
          hasPrevious = true;
        }
        if (exactCount && count != expectedCount) {
          throw new StorageException(
              "sorted run input count " + count + " != declared " + expectedCount);
        }
        index.writeInt((int) checksum.getValue());
        index.writeInt((int) dataChecksum.getValue());
      }
      if (!exactCount) {
        // Patch the placeholder with the drained count, before the index is fsync'd below. The
        // header is 16 B (magic ‖ version ‖ count), so the count lives at offset 8 and nothing
        // after it moves — the record region was written at its final size.
        patchProviderIndexCount(directory, idxName, count);
      }
      try (DataOutputStream out =
          new DataOutputStream(new BufferedOutputStream(directory.createOutput(bloomName)))) {
        bloomCreated = true;
        directory.pinNewRegular(bloomName);
        bloom.writeTo(out);
      }
      forceProviderFile(directory, datName);
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_DATA_FSYNC);
      forceProviderFile(directory, idxName);
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_INDEX_FSYNC);
      forceProviderFile(directory, bloomName);
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_BLOOM_FSYNC);
      directory.requireRegular(datName);
      directory.requireRegular(idxName);
      directory.requireRegular(bloomName);
      RollbackUtxoStoreSupport.fault(
          RollbackUtxoStoreSupport.FaultPoint.BEFORE_RUN_DIRECTORY_FSYNC);
      directory.forceDirectory();
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_DIRECTORY_FSYNC);
      return open(directory, name, false);
    } catch (IOException | RuntimeException | Error failure) {
      deleteProviderBuildFiles(
          directory,
          datCreated ? datName : null,
          idxCreated ? idxName : null,
          bloomCreated ? bloomName : null);
      throw failure;
    }
  }

  /** Overwrite the record count in an already-written run index header (see buildSortedUpTo). */
  private static void patchProviderIndexCount(
      RollbackUtxoStoreSupport.SecureDirectory directory, String idxName, long count)
      throws IOException {
    try (FileChannel channel =
        directory.openFileChannel(idxName, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
      java.nio.ByteBuffer header = java.nio.ByteBuffer.allocate(Long.BYTES).putLong(count).flip();
      while (header.hasRemaining()) {
        int written = channel.write(header, 8L + header.position());
        if (written <= 0) {
          throw new IOException("no progress patching the run index count of " + idxName);
        }
      }
    }
  }

  private static void forceProviderFile(
      RollbackUtxoStoreSupport.SecureDirectory directory, String name) throws IOException {
    try (FileChannel channel =
        directory.openFileChannel(name, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
      channel.force(true);
    }
  }

  private static void deleteProviderBuildFiles(
      RollbackUtxoStoreSupport.SecureDirectory directory, String... names) {
    try {
      for (String name : names) {
        if (name != null) {
          directory.deleteIfExists(name, false);
        }
      }
      directory.forceDirectory();
    } catch (IOException | RuntimeException ignored) {
      // The provider recovery path treats any surviving unpublished names as orphans.
    }
  }

  private static void deleteBuildFile(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException ignored) {
      // The caller's owned bootstrap staging root remains quarantined and will be removed.
    }
  }

  private static void fsync(Path file) throws IOException {
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
      ch.force(true);
    }
  }

  /**
   * Write one index record and fold it into the run's CRC32C (S-LSM-RUNCRC). The 52 bytes are
   * assembled in a caller-owned scratch array so the digest sees exactly the bytes that reach the
   * file, and so the record costs one buffered write rather than three.
   */
  private static void writeRecord(
      DataOutputStream out,
      java.util.zip.CRC32C checksum,
      byte[] scratch,
      byte[] key,
      long offset,
      int length)
      throws IOException {
    System.arraycopy(key, 0, scratch, 0, KEY_BYTES);
    BA_LONG_BE.set(scratch, KEY_BYTES, offset);
    BA_INT_BE.set(scratch, KEY_BYTES + Long.BYTES, length);
    checksum.update(scratch, 0, RECORD_BYTES);
    out.write(scratch, 0, RECORD_BYTES);
  }

  private record Rec(byte[] key, long offset, int len) {}

  // ----------------------------------------------------------------- opening

  /**
   * Open an already-built run — mmaps {@code <name>.idx}, {@code <name>.dat} and {@code
   * <name>.bloom}.
   */
  public static UtxoRun open(Path dir, String name) throws IOException {
    return open(dir, name, true);
  }

  private static UtxoRun open(Path dir, String name, boolean verifyOnOpen) throws IOException {
    Path idxPath = dir.resolve(name + ".idx");
    Path datPath = dir.resolve(name + ".dat");
    Path bloomPath = dir.resolve(name + ".bloom");
    Arena arena = Arena.ofShared();
    try {
      MemorySegment idx = mapReadOnly(arena, idxPath);
      if (idx.byteSize() < HEADER_BYTES) {
        throw new StorageException("run index " + idxPath + " is truncated");
      }
      int magic = idx.get(INT_BE, 0);
      int version = idx.get(INT_BE, 4);
      long count = idx.get(LONG_BE, 8);
      if (magic != MAGIC || (version < LEGACY_VERSION_NO_CHECKSUM || version > VERSION)) {
        throw new StorageException(
            "run index " + idxPath + " bad header (magic/version): " + magic + "/" + version);
      }
      // count is disk-derived: a negative or overflowing count must not wrap the size check (which
      // would let a bogus count through and drive out-of-bounds mmap reads). Compute with checked
      // arithmetic so any implausible count fails closed here (STORE-01).
      if (count < 0) {
        throw new StorageException("run index " + idxPath + " has negative count: " + count);
      }
      long expect;
      try {
        expect = Math.addExact((long) HEADER_BYTES, Math.multiplyExact(count, (long) RECORD_BYTES));
      } catch (ArithmeticException overflow) {
        throw new StorageException("run index " + idxPath + " count too large: " + count);
      }
      if (idx.byteSize() < expect) {
        throw new StorageException(
            "run index " + idxPath + " is short: " + idx.byteSize() + " < " + expect);
      }
      // A checksummed index must be EXACTLY header + records + trailer. That is what pins the
      // declared count, which the digest itself deliberately does not cover (see VERSION).
      if (version >= INDEX_CRC_VERSION && idx.byteSize() != expect + trailerBytes(version)) {
        throw new StorageException(
            "run index "
                + idxPath
                + " length "
                + idx.byteSize()
                + " does not match its declared "
                + count
                + " records plus a checksum");
      }
      long dataSize = regularFileSize(datPath);
      MemorySegment dat = dataSize == 0 ? MemorySegment.NULL : mapReadOnly(arena, datPath);
      BloomFilter.open(mapReadOnly(arena, bloomPath));
      return new UtxoRun(name, arena, idx, dat, count, version, verifyOnOpen);
    } catch (IOException | RuntimeException e) {
      arena.close();
      throw e;
    }
  }

  static UtxoRun open(RollbackUtxoStoreSupport.SecureDirectory directory, String name)
      throws IOException {
    return open(directory, name, true);
  }

  private static UtxoRun open(
      RollbackUtxoStoreSupport.SecureDirectory directory, String name, boolean verifyOnOpen)
      throws IOException {
    String idxName = name + ".idx";
    String datName = name + ".dat";
    String bloomName = name + ".bloom";
    Arena arena = Arena.ofShared();
    try {
      MemorySegment idx = mapReadOnly(arena, directory, idxName);
      if (idx.byteSize() < HEADER_BYTES) {
        throw new StorageException("run index " + idxName + " is truncated");
      }
      int magic = idx.get(INT_BE, 0);
      int version = idx.get(INT_BE, 4);
      long count = idx.get(LONG_BE, 8);
      if (magic != MAGIC || (version < LEGACY_VERSION_NO_CHECKSUM || version > VERSION)) {
        throw new StorageException(
            "run index " + idxName + " bad header (magic/version): " + magic + "/" + version);
      }
      if (count < 0) {
        throw new StorageException("run index " + idxName + " has negative count: " + count);
      }
      long expect;
      try {
        expect = Math.addExact((long) HEADER_BYTES, Math.multiplyExact(count, (long) RECORD_BYTES));
      } catch (ArithmeticException overflow) {
        throw new StorageException("run index " + idxName + " count too large: " + count);
      }
      if (idx.byteSize() < expect) {
        throw new StorageException(
            "run index " + idxName + " is short: " + idx.byteSize() + " < " + expect);
      }
      if (version >= INDEX_CRC_VERSION && idx.byteSize() != expect + trailerBytes(version)) {
        throw new StorageException(
            "run index "
                + idxName
                + " length "
                + idx.byteSize()
                + " does not match its declared "
                + count
                + " records plus a checksum");
      }
      long dataSize = directory.regularFileSize(datName);
      MemorySegment dat =
          dataSize == 0 ? MemorySegment.NULL : mapReadOnly(arena, directory, datName);
      BloomFilter.open(mapReadOnly(arena, directory, bloomName));
      directory.requireRegular(idxName);
      directory.requireRegular(datName);
      directory.requireRegular(bloomName);
      return new UtxoRun(name, arena, idx, dat, count, version, verifyOnOpen);
    } catch (IOException | RuntimeException failure) {
      arena.close();
      throw failure;
    }
  }

  private static MemorySegment mapReadOnly(Arena arena, Path file) throws IOException {
    regularFileSize(file);
    try (FileChannel ch =
        FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      return ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size(), arena);
    }
  }

  private static MemorySegment mapReadOnly(
      Arena arena, RollbackUtxoStoreSupport.SecureDirectory directory, String name)
      throws IOException {
    directory.requireRegular(name);
    try (FileChannel channel =
        directory.openFileChannel(name, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      return channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena);
    }
  }

  private static long regularFileSize(Path file) throws IOException {
    BasicFileAttributes attributes =
        Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (!attributes.isRegularFile() || attributes.isSymbolicLink()) {
      throw new StorageException("run file is missing, symbolic, or not regular: " + file);
    }
    return attributes.size();
  }

  // ----------------------------------------------------------------- reading

  /** Verify a version-2 index against its CRC32C trailer, in one chunked sequential pass. */
  private static void verifyIndexChecksum(String name, MemorySegment index, long count) {
    long region = count * RECORD_BYTES;
    java.util.zip.CRC32C checksum = new java.util.zip.CRC32C();
    byte[] chunk = new byte[1 << 16];
    long at = HEADER_BYTES;
    long remaining = region;
    while (remaining > 0) {
      int n = (int) Math.min(chunk.length, remaining);
      MemorySegment.copy(index, ValueLayout.JAVA_BYTE, at, chunk, 0, n);
      checksum.update(chunk, 0, n);
      at += n;
      remaining -= n;
    }
    int stored = index.get(INT_BE, HEADER_BYTES + region);
    if ((int) checksum.getValue() != stored) {
      throw new StorageException(
          "UtxoRun index "
              + name
              + " failed its CRC32C checksum — the index is corrupt (a flipped key, offset or"
              + " length silently returns the wrong UTxO); rebuild the run");
    }
  }

  /**
   * Verify a version-3 run's value bytes against the CRC32C in its trailer, in one chunked
   * sequential pass over the mapped {@code .dat}. Logs the bytes and wall time (CN30 cost note).
   */
  private static void verifyDataChecksum(
      String name, MemorySegment index, MemorySegment data, long count) {
    long started = System.nanoTime();
    java.util.zip.CRC32C checksum = new java.util.zip.CRC32C();
    long size = data == MemorySegment.NULL ? 0 : data.byteSize();
    byte[] chunk = new byte[1 << 16];
    long at = 0;
    while (at < size) {
      int n = (int) Math.min(chunk.length, size - at);
      MemorySegment.copy(data, ValueLayout.JAVA_BYTE, at, chunk, 0, n);
      checksum.update(chunk, 0, n);
      at += n;
    }
    int stored = index.get(INT_BE, HEADER_BYTES + count * RECORD_BYTES + CHECKSUM_BYTES);
    if ((int) checksum.getValue() != stored) {
      throw new StorageException(
          "UtxoRun "
              + name
              + " failed its value-byte CRC32C — the .dat file is corrupt (a flipped byte in a"
              + " persisted TxOut); rebuild the run (CN30)");
    }
    LOG.log(
        System.Logger.Level.DEBUG,
        "UtxoRun {0}: verified {1} value bytes in {2} ms",
        name,
        size,
        (System.nanoTime() - started) / 1_000_000);
  }

  /** The 3-state lookup at {@code (txId, ix)}: present value, tombstone, or absent. */
  public UtxoLookup get(byte[] txId, long ix) {
    validateKeyArgs(txId, ix);
    // The 40-byte key is five big-endian words (txId ‖ ix-BE); extract them once and search
    // word-wise, without materialising a packed key.
    long w0 = (long) BA_LONG_BE.get(txId, 0);
    long w1 = (long) BA_LONG_BE.get(txId, 8);
    long w2 = (long) BA_LONG_BE.get(txId, 16);
    long w3 = (long) BA_LONG_BE.get(txId, 24);
    long rec = find(w0, w1, w2, w3, ix);
    if (rec < 0) {
      return UtxoLookup.ABSENT;
    }
    return valueAt(rec);
  }

  /**
   * The argument checks {@link #packKeyInto} enforces, for the allocation-free lookup path.
   * Package-visible so {@link RawUtxoStore} validates identically before its own word-wise search.
   */
  static void validateKeyArgs(byte[] txId, long ix) {
    if (txId == null || txId.length != TX_ID_BYTES) {
      throw new IllegalArgumentException(
          "txId must be 32 bytes, got " + (txId == null ? "null" : txId.length));
    }
    if (ix < 0) {
      throw new IllegalArgumentException("ix must be >= 0, got " + ix);
    }
  }

  /**
   * The 3-state lookup at an already-packed 40-byte key. Callers probing several runs share one
   * {@link #packKey} allocation across the runs.
   */
  UtxoLookup getPacked(byte[] packedKey) {
    byte[] k = packedKey;
    // The three run files have no cross-bound integrity metadata yet, so a parse-valid Bloom cannot
    // be trusted to rule a key out. Confirm every answer against the authoritative sorted index;
    // this avoids both false negatives and an O(total-records) eager validation scan at startup.
    //
    // BEAN-AR-20260818-21 reads the unconsulted Bloom as dead weight ("built, fsynced, mapped and
    // never consulted"). It is deliberate, and the two halves of that finding are the same problem:
    // consulting the Bloom means letting it rule a key ABSENT, and a bit-rotted Bloom then returns
    // a
    // false negative — silently wrong ledger data, which is the exact failure class the finding's
    // other half is about. Wiring mightContain() in before the runs carry integrity metadata would
    // CREATE the defect, not close it. The order is: bind the files with a checksum first, then the
    // Bloom becomes trustworthy enough to short-circuit on. That format change is not free — it
    // invalidates every existing run — so it is a deliberate decision, not a drive-by.
    long rec = find(k);
    if (rec < 0) {
      return UtxoLookup.ABSENT;
    }
    return valueAt(rec);
  }

  /**
   * Whether {@code (txId, ix)} resolves to a present value in this run (not a tombstone/absent).
   */
  public boolean containsValue(byte[] txId, long ix) {
    return probePresence(txId, ix) > 0;
  }

  /**
   * The 3-state presence at {@code (txId, ix)} without allocating or copying value bytes: {@code 0}
   * when absent, {@code -1} when tombstoned, {@code 1} when present. A corrupt present record fails
   * closed with the exact {@link StorageException} check of {@link #valueAt}.
   */
  int probePresence(byte[] txId, long ix) {
    validateKeyArgs(txId, ix);
    // The 40-byte key is five big-endian words (txId ‖ ix-BE); extract them once and search
    // word-wise, without materialising a packed key.
    long w0 = (long) BA_LONG_BE.get(txId, 0);
    long w1 = (long) BA_LONG_BE.get(txId, 8);
    long w2 = (long) BA_LONG_BE.get(txId, 16);
    long w3 = (long) BA_LONG_BE.get(txId, 24);
    long rec = find(w0, w1, w2, w3, ix);
    if (rec < 0) {
      return 0;
    }
    long base = HEADER_BYTES + rec * RECORD_BYTES;
    int len = index.get(INT_BE, base + KEY_BYTES + 8);
    if (len == TOMBSTONE_LEN) {
      return -1;
    }
    if (len != 0) {
      long offset = index.get(LONG_BE, base + KEY_BYTES);
      long dataSize = (data == MemorySegment.NULL) ? 0 : data.byteSize();
      if (len < 0 || offset < 0 || offset > dataSize - len) {
        throw new StorageException(
            "run "
                + name
                + " record "
                + rec
                + " value out of range: offset="
                + offset
                + " len="
                + len
                + " dataSize="
                + dataSize);
      }
    }
    return 1;
  }

  /** The number of records (present + tombstones). */
  public long size() {
    return count;
  }

  /** This run's name (its file-name prefix). */
  public String name() {
    return name;
  }

  /**
   * The 40-byte key of record {@code i} (0 ≤ i &lt; size), in sorted order. For merge/iteration.
   */
  byte[] keyAt(long i) {
    long base = HEADER_BYTES + i * RECORD_BYTES;
    byte[] k = new byte[KEY_BYTES];
    MemorySegment.copy(index, ValueLayout.JAVA_BYTE, base, k, 0, KEY_BYTES);
    return k;
  }

  /**
   * {@link #keyAt(long)} into a caller buffer: the merge cursor alternates two buffers so a
   * stepped-ahead key never clobbers the key the tie-break is still comparing against.
   */
  byte[] keyAt(long i, byte[] dst) {
    long base = HEADER_BYTES + i * RECORD_BYTES;
    MemorySegment.copy(index, ValueLayout.JAVA_BYTE, base, dst, 0, KEY_BYTES);
    return dst;
  }

  /** The value (or tombstone) of record {@code i}. For merge/iteration. */
  UtxoLookup valueAt(long i) {
    long base = HEADER_BYTES + i * RECORD_BYTES;
    int len = index.get(INT_BE, base + KEY_BYTES + 8);
    if (len == TOMBSTONE_LEN) {
      return UtxoLookup.TOMBSTONE;
    }
    if (len == 0) {
      return new UtxoLookup.Present(EMPTY);
    }
    long offset = index.get(LONG_BE, base + KEY_BYTES);
    // len and offset are disk-derived: validate the whole [offset, offset+len) slice lies inside
    // the
    // mapped data segment before allocating or copying, so a corrupt record fails closed rather
    // than
    // over-allocating (huge len) or reading out of bounds (STORE-01). len == -1 (tombstone) and
    // len == 0 are handled above; any other negative len is corruption.
    long dataSize = (data == MemorySegment.NULL) ? 0 : data.byteSize();
    if (len < 0 || offset < 0 || offset > dataSize - len) {
      throw new StorageException(
          "run "
              + name
              + " record "
              + i
              + " value out of range: offset="
              + offset
              + " len="
              + len
              + " dataSize="
              + dataSize);
    }
    byte[] out = new byte[len];
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, offset, out, 0, len);
    return new UtxoLookup.Present(out);
  }

  /** Binary search for {@code searchKey} (40 bytes); the record index, or -1 if absent. */
  private long find(byte[] searchKey) {
    long lo = 0;
    long hi = count - 1;
    while (lo <= hi) {
      long mid = (lo + hi) >>> 1;
      int cmp = compareRecordKey(mid, searchKey);
      if (cmp < 0) {
        lo = mid + 1;
      } else if (cmp > 0) {
        hi = mid - 1;
      } else {
        return mid;
      }
    }
    return -1;
  }

  /**
   * Binary search for the five big-endian key words {@code (txId ‖ ix-BE)}; the record index, or -1
   * if absent. Word-wise comparison is exactly byte-wise order (every word is big-endian), so this
   * resolves identically to the packed-key search, without materialising the 40-byte key.
   */
  private long find(long w0, long w1, long w2, long w3, long w4) {
    long lo = 0;
    long hi = count - 1;
    while (lo <= hi) {
      long mid = (lo + hi) >>> 1;
      int cmp = compareRecordKey(mid, w0, w1, w2, w3, w4);
      if (cmp < 0) {
        lo = mid + 1;
      } else if (cmp > 0) {
        hi = mid - 1;
      } else {
        return mid;
      }
    }
    return -1;
  }

  /**
   * Unsigned comparison of record {@code i}'s 40-byte key against five big-endian key words — the
   * word twin of {@link #compareRecordKey(long, byte[])}'s five-word fast path.
   */
  private int compareRecordKey(long i, long w0, long w1, long w2, long w3, long w4) {
    long base = HEADER_BYTES + i * RECORD_BYTES;
    int c = Long.compareUnsigned(index.get(LONG_BE, base), w0);
    if (c != 0) {
      return c;
    }
    c = Long.compareUnsigned(index.get(LONG_BE, base + 8), w1);
    if (c != 0) {
      return c;
    }
    c = Long.compareUnsigned(index.get(LONG_BE, base + 16), w2);
    if (c != 0) {
      return c;
    }
    c = Long.compareUnsigned(index.get(LONG_BE, base + 24), w3);
    if (c != 0) {
      return c;
    }
    return Long.compareUnsigned(index.get(LONG_BE, base + 32), w4);
  }

  /**
   * Unsigned comparison of the 40-byte keys of two adjacent index records, five big-endian 64-bit
   * words at a time ({@code txId(32) ‖ ix(8 BE)} sorts as five {@code LONG_BE} words exactly when
   * it sorts byte-wise, since every word is big-endian). No key is ever materialised, unlike the
   * old {@code keyAt} pair loop, which allocated two {@code byte[40]} per record.
   */
  private int compareAdjacentRecordKeys(long prevIdx, long curIdx) {
    long prevBase = HEADER_BYTES + prevIdx * RECORD_BYTES;
    long curBase = HEADER_BYTES + curIdx * RECORD_BYTES;
    for (long off = 0; off < KEY_BYTES; off += 8) {
      int c =
          Long.compareUnsigned(
              index.get(LONG_BE, prevBase + off), index.get(LONG_BE, curBase + off));
      if (c != 0) {
        return c;
      }
    }
    return 0;
  }

  private int compareRecordKey(long i, byte[] searchKey) {
    long base = HEADER_BYTES + i * RECORD_BYTES;
    if (searchKey.length == KEY_BYTES) {
      // The whole key is five big-endian words, compared word-wise like the ascending scan.
      for (int off = 0; off < KEY_BYTES; off += 8) {
        int c =
            Long.compareUnsigned(
                index.get(LONG_BE, base + off), (long) BA_LONG_BE.get(searchKey, off));
        if (c != 0) {
          return c;
        }
      }
      return 0;
    }
    for (int j = 0; j < KEY_BYTES; j++) {
      int a = index.get(ValueLayout.JAVA_BYTE, base + j) & 0xFF;
      int b = searchKey[j] & 0xFF;
      if (a != b) {
        return a - b;
      }
    }
    return 0;
  }

  // ------------------------------------------------------------------ shared

  /** The 40-byte lookup key: the 32-byte txId followed by the index as big-endian u64. */
  static byte[] key(byte[] txId, long ix) {
    return packKey(txId, ix);
  }

  /**
   * Packs {@code (txId, ix)} into a fresh 40-byte lookup key: the 32-byte txId followed by the
   * index as big-endian u64. Package-private so multi-run probers can pack once and share the array
   * across {@link #getPacked} calls.
   */
  static byte[] packKey(byte[] txId, long ix) {
    byte[] k = new byte[KEY_BYTES];
    packKeyInto(txId, ix, k);
    return k;
  }

  /**
   * Packs {@code (txId, ix)} into {@code dst} (which must hold at least {@code KEY_BYTES} bytes):
   * the 32-byte txId followed by the index as big-endian u64, so byte order == numeric order (ix
   * &gt;= 0). Package-private so sorted-run builders can reuse two buffers instead of allocating a
   * key per entry.
   */
  static void packKeyInto(byte[] txId, long ix, byte[] dst) {
    if (txId == null || txId.length != TX_ID_BYTES) {
      throw new IllegalArgumentException(
          "txId must be 32 bytes, got " + (txId == null ? "null" : txId.length));
    }
    if (ix < 0) {
      throw new IllegalArgumentException("ix must be >= 0, got " + ix);
    }
    System.arraycopy(txId, 0, dst, 0, TX_ID_BYTES);
    BA_LONG_BE.set(dst, TX_ID_BYTES, ix); // big-endian, same bytes as the loop this replaces
  }

  /** The 32-byte txId of a 40-byte key (inverse of {@link #key}). For merge/iteration. */
  static byte[] txIdOf(byte[] key) {
    return java.util.Arrays.copyOf(key, 32);
  }

  /** The output index packed in the trailing 8 big-endian bytes of a 40-byte key. */
  static long ixOf(byte[] key) {
    return (long) BA_LONG_BE.get(key, 32);
  }

  /** Unsigned lexicographic comparison of two 40-byte keys, five big-endian words at a time. */
  static int compareKey(byte[] a, byte[] b) {
    for (int off = 0; off < KEY_BYTES; off += Long.BYTES) {
      long wa = (long) BA_LONG_BE.get(a, off);
      long wb = (long) BA_LONG_BE.get(b, off);
      if (wa != wb) {
        return Long.compareUnsigned(wa, wb);
      }
    }
    return 0;
  }

  /** First bloom hash word: the first 8 (uniformly random, Blake2b) bytes of the txId. */
  static long h1(byte[] key) {
    return readLongBE(key, 0);
  }

  /**
   * Second bloom hash word: more txId bytes mixed with the index, so {@code (txId, ix)}
   * discriminate.
   */
  static long h2(byte[] key) {
    return readLongBE(key, 8) * 0x9E3779B97F4A7C15L + readLongBE(key, 32);
  }

  private static long readLongBE(byte[] b, int off) {
    return (long) BA_LONG_BE.get(b, off);
  }

  /**
   * Lease the run for a read: {@code false} once it is retired, when the caller re-reads the run
   * list (which no longer holds it). Every successful call must be paired with one {@link
   * #release}, in a {@code finally}.
   */
  boolean tryAcquire() {
    for (; ; ) {
      int v = leases.get();
      if ((v & RETIRED) != 0) {
        return false;
      }
      if ((v & READERS) == READERS) {
        throw new IllegalStateException("run " + name + ": reader lease count overflow");
      }
      if (leases.compareAndSet(v, v + 1)) {
        return true;
      }
    }
  }

  /** End a lease; the last reader of a retired run closes its mapping. */
  void release() {
    if (leases.decrementAndGet() == RETIRED) {
      closeIfIdle();
    }
  }

  /**
   * Retire the run: no new lease is granted, and the mapping is released as soon as no reader is
   * inside it — now, if none is. Idempotent. An unleased access after the mapping is released fails
   * with {@link IllegalStateException}, as before.
   */
  @Override
  public void close() {
    int before = leases.getAndUpdate(v -> v | RETIRED);
    if ((before & READERS) == 0) {
      closeIfIdle();
    }
  }

  /** Close the arena exactly once, when the run is retired and no reader holds a lease. */
  private void closeIfIdle() {
    if (leases.compareAndSet(RETIRED, RETIRED | CLOSED)) {
      arena.close();
    }
  }

  /** Readers inside the run now (diagnostics and tests). */
  int leasedReaders() {
    return leases.get() & READERS;
  }

  /** Whether the mapping has been released. */
  boolean mappingClosed() {
    return (leases.get() & CLOSED) != 0;
  }
}
