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
package com.zw3rk.bean.index.storage;

import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.StorageException;
import com.zw3rk.bean.storage.UtxoRun;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.function.BiConsumer;

/**
 * One immutable LSM run with <b>variable-length {@code byte[]} keys</b>, the building block of the
 * analytics-index LSM (ADR-0025). Where {@link UtxoRun} is fixed 40-byte {@code txId‖ix} keys with
 * tombstones, this run is general: keys are arbitrary bytes (addresses, assets, hashes — all
 * different lengths), a key <b>may repeat</b> (a multimap stores {@code address → ref*} as
 * duplicate-key entries), and there are no tombstones (the analytics index is append-only). Sorting
 * is unsigned-lexicographic by key, then by value — so equal keys group together and {@link
 * #getAll} / {@link #scan} are contiguous range reads.
 *
 * <p>Three files in a directory, named after the run:
 *
 * <ul>
 *   <li>{@code <name>.sdat} — sorted records {@code keyLen(u32 BE) ‖ key ‖ valLen(u32 BE) ‖ value}.
 *   <li>{@code <name>.sidx} — {@code magic(4) ‖ version(4) ‖ offset[0..count)(u64 BE each) ‖
 *       count(u64 BE, footer)}; {@code offset[i]} is record {@code i}'s byte offset in {@code
 *       .sdat}. The count lives in the footer so {@code build} can stream the offsets without
 *       knowing the (post-merge) count up front. Lookup is an O(log n) binary search over the
 *       offset array.
 *   <li>{@code <name>.sbloom} — a {@link BloomFilter} over all keys, so a run the filter rules out
 *       is skipped without a binary search.
 * </ul>
 *
 * <p>All three files are memory-mapped (FFM, 64-bit offsets) so they address well past 2&nbsp;GiB.
 * Byte-oriented — no ledger types — so {@code storage} stays a leaf.
 */
public final class SortedRun implements AutoCloseable {

  private static final int MAGIC = 0x5352554E; // "SRUN"
  private static final int VERSION = 1;
  private static final int HEADER_BYTES = 8; // magic(4) ‖ version(4); offsets follow

  private static final String DAT = ".sdat";
  private static final String IDX = ".sidx";
  private static final String BLOOM = ".sbloom";

  private static final ValueLayout.OfLong LONG_BE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfInt INT_BE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfByte BYTE = ValueLayout.JAVA_BYTE;

  private final String name;
  private final Arena arena; // owns the three mmap'd segments; released on close()
  private final MemorySegment idx; // the whole <name>.sidx file
  private final MemorySegment dat; // the whole <name>.sdat file (NULL when empty)
  private final BloomFilter bloom;
  private final long count;

  private SortedRun(
      String name,
      Arena arena,
      MemorySegment idx,
      MemorySegment dat,
      BloomFilter bloom,
      long count) {
    this.name = name;
    this.arena = arena;
    this.idx = idx;
    this.dat = dat;
    this.bloom = bloom;
    this.count = count;
  }

  /** One run entry: a key with its value. {@code byte[]} fields are defensively copied. */
  public record Entry(byte[] key, byte[] value) {
    public Entry {
      if (key == null || value == null) {
        throw new IllegalArgumentException("key/value must be non-null");
      }
      key = key.clone();
      value = value.clone();
    }
  }

  // ---------------------------------------------------------------- building

  /**
   * Build a run from {@code sorted} entries — which <b>must</b> be in ascending (key, value) order
   * (the memtable / k-way merge that feeds this guarantees it; out-of-order input throws). Streams
   * records to {@code .sdat} and offsets to {@code .sidx} in one pass (no per-record heap), sizing
   * the bloom from {@code expectedCount} (an upper bound — the real count is written to the
   * footer). Returns the run open (mmap'd) for reading.
   */
  public static SortedRun build(
      Path dir, String name, Iterator<Entry> sorted, long expectedCount, int bitsPerKey)
      throws IOException {
    Files.createDirectories(dir);
    Path datPath = dir.resolve(name + DAT);
    Path idxPath = dir.resolve(name + IDX);
    Path bloomPath = dir.resolve(name + BLOOM);

    BloomFilter bloom = BloomFilter.create(Math.max(1, expectedCount), bitsPerKey);
    long count = 0;
    long offset = 0;
    byte[] prevKey = null;
    try (DataOutputStream datOut =
            new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(datPath)));
        DataOutputStream idxOut =
            new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(idxPath)))) {
      idxOut.writeInt(MAGIC);
      idxOut.writeInt(VERSION);
      while (sorted.hasNext()) {
        Entry e = sorted.next();
        byte[] key = e.key();
        byte[] value = e.value();
        if (prevKey != null && Arrays.compareUnsigned(prevKey, key) > 0) {
          throw new StorageException("SortedRun.build: input not sorted by key (" + name + ")");
        }
        prevKey = key;
        datOut.writeInt(key.length);
        datOut.write(key);
        datOut.writeInt(value.length);
        datOut.write(value);
        idxOut.writeLong(offset);
        bloom.add(h1(key), h2(key));
        offset += 4L + key.length + 4L + value.length;
        count++;
      }
      idxOut.writeLong(count); // footer
    }
    try (DataOutputStream out =
        new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(bloomPath)))) {
      bloom.writeTo(out);
    }
    fsync(datPath);
    fsync(idxPath);
    fsync(bloomPath);
    return open(dir, name);
  }

  private static void fsync(Path file) throws IOException {
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
      ch.force(true);
    }
  }

  // ----------------------------------------------------------------- opening

  /** Open an already-built run — mmaps {@code .sidx}, {@code .sdat} and {@code .sbloom}. */
  public static SortedRun open(Path dir, String name) throws IOException {
    Path idxPath = dir.resolve(name + IDX);
    Path datPath = dir.resolve(name + DAT);
    Path bloomPath = dir.resolve(name + BLOOM);
    Arena arena = Arena.ofShared();
    try {
      MemorySegment idx = mapReadOnly(arena, idxPath);
      if (idx.byteSize() < HEADER_BYTES + 8) {
        throw new StorageException("SortedRun index " + idxPath + " is truncated");
      }
      int magic = idx.get(INT_BE, 0);
      int version = idx.get(INT_BE, 4);
      if (magic != MAGIC || version != VERSION) {
        throw new StorageException(
            "SortedRun index " + idxPath + " bad header (magic/version): " + magic + "/" + version);
      }
      long count = idx.get(LONG_BE, idx.byteSize() - 8); // footer
      // count is disk-derived: reject a negative count and compute the expected size with checked
      // arithmetic so an overflowing count cannot wrap the equality check (STORE-01).
      if (count < 0) {
        throw new StorageException("SortedRun index " + idxPath + " has negative count: " + count);
      }
      long expect; // magic+version ‖ offsets ‖ count-footer
      try {
        expect =
            Math.addExact(Math.addExact((long) HEADER_BYTES, Math.multiplyExact(count, 8L)), 8L);
      } catch (ArithmeticException overflow) {
        throw new StorageException("SortedRun index " + idxPath + " count too large: " + count);
      }
      if (idx.byteSize() != expect) {
        throw new StorageException(
            "SortedRun index " + idxPath + " size " + idx.byteSize() + " != " + expect);
      }
      MemorySegment dat =
          Files.size(datPath) == 0 ? MemorySegment.NULL : mapReadOnly(arena, datPath);
      BloomFilter bloom = BloomFilter.open(mapReadOnly(arena, bloomPath));
      return new SortedRun(name, arena, idx, dat, bloom, count);
    } catch (IOException | RuntimeException e) {
      arena.close();
      throw e;
    }
  }

  private static MemorySegment mapReadOnly(Arena arena, Path file) throws IOException {
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
      return ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size(), arena);
    }
  }

  // ----------------------------------------------------------------- reading

  /** The value for {@code key}, or empty. (For a multimap key with several values, the first.) */
  public Optional<byte[]> get(byte[] key) {
    if (!bloom.mightContain(h1(key), h2(key))) {
      return Optional.empty(); // the filter never yields a false negative
    }
    long i = lowerBound(key);
    return (i < count && compareKeyToTarget(i, key) == 0)
        ? Optional.of(valueAt(i))
        : Optional.empty();
  }

  /** Every value stored under {@code key} (a multimap key); empty list if absent. */
  public List<byte[]> getAll(byte[] key) {
    if (!bloom.mightContain(h1(key), h2(key))) {
      return List.of();
    }
    long i = lowerBound(key);
    List<byte[]> out = new ArrayList<>();
    while (i < count && compareKeyToTarget(i, key) == 0) {
      out.add(valueAt(i));
      i++;
    }
    return out;
  }

  /**
   * Values stored exactly under {@code key}, streamed without materializing the full value list.
   */
  public Iterator<byte[]> values(byte[] key) {
    if (!bloom.mightContain(h1(key), h2(key))) {
      return Collections.emptyIterator();
    }
    long start = lowerBound(key);
    return new Iterator<>() {
      long i = start;

      @Override
      public boolean hasNext() {
        return i < count && compareKeyToTarget(i, key) == 0;
      }

      @Override
      public byte[] next() {
        if (!hasNext()) {
          throw new NoSuchElementException();
        }
        return valueAt(i++);
      }
    };
  }

  /** Entries whose key starts with {@code prefix}, in sorted order (a multimap range query). */
  public Iterator<Entry> scan(byte[] prefix) {
    long start = lowerBound(prefix);
    return new Iterator<>() {
      long i = start;

      @Override
      public boolean hasNext() {
        return i < count && startsWithAt(i, prefix);
      }

      @Override
      public Entry next() {
        if (!hasNext()) {
          throw new NoSuchElementException();
        }
        return entryAt(i++);
      }
    };
  }

  /** Values for sorted exact keys, read by moving monotonically through the run. */
  public void forEachValueBySortedKeys(
      List<byte[]> sortedKeys, BiConsumer<byte[], byte[]> consumer) {
    long i = 0;
    boolean positioned = false;
    for (byte[] key : sortedKeys) {
      if (!positioned) {
        i = lowerBound(key);
        positioned = true;
      } else {
        i = lowerBoundFrom(key, i);
      }
      if (i < count && compareKeyToTarget(i, key) == 0) {
        consumer.accept(key, valueAt(i));
      }
    }
  }

  /** Every entry in sorted (key, value) order — for the k-way merge / compaction. */
  public Iterator<Entry> all() {
    return new Iterator<>() {
      long i = 0;

      @Override
      public boolean hasNext() {
        return i < count;
      }

      @Override
      public Entry next() {
        if (!hasNext()) {
          throw new NoSuchElementException();
        }
        return entryAt(i++);
      }
    };
  }

  /** The number of records (counting duplicate keys separately). */
  public long size() {
    return count;
  }

  /** On-disk bytes (the data + index segments) — for footprint reporting. */
  public long byteSize() {
    return (dat == MemorySegment.NULL ? 0 : dat.byteSize()) + idx.byteSize();
  }

  /** This run's name (its file-name prefix). */
  public String name() {
    return name;
  }

  // --------------------------------------------------------------- internals

  private long offsetAt(long i) {
    return idx.get(LONG_BE, HEADER_BYTES + i * 8);
  }

  /**
   * Read the 4-byte length prefix at {@code pos} in the data segment, validating that both the
   * prefix and the {@code len} bytes that follow lie within the mapped data. Record offsets and
   * key/value lengths are disk-derived, so a corrupt run must fail closed here rather than
   * over-allocate a huge {@code byte[]} or read out of bounds via the FFM API (STORE-01).
   */
  private int lenAt(long pos) {
    long datSize = (dat == MemorySegment.NULL) ? 0 : dat.byteSize();
    if (pos < 0 || pos > datSize - 4) {
      throw new StorageException(
          "SortedRun "
              + name
              + " record offset out of range: "
              + pos
              + " (dataSize "
              + datSize
              + ")");
    }
    int len = dat.get(INT_BE, pos);
    if (len < 0 || len > datSize - pos - 4) {
      throw new StorageException(
          "SortedRun " + name + " record length out of range: " + len + " at " + pos);
    }
    return len;
  }

  private byte[] keyAt(long i) {
    long o = offsetAt(i);
    int keyLen = lenAt(o);
    byte[] k = new byte[keyLen];
    MemorySegment.copy(dat, BYTE, o + 4, k, 0, keyLen);
    return k;
  }

  private byte[] valueAt(long i) {
    long o = offsetAt(i);
    int keyLen = lenAt(o);
    long vo = o + 4L + keyLen;
    int valLen = lenAt(vo);
    byte[] v = new byte[valLen];
    MemorySegment.copy(dat, BYTE, vo + 4, v, 0, valLen);
    return v;
  }

  private Entry entryAt(long i) {
    return new Entry(keyAt(i), valueAt(i));
  }

  /**
   * Compare record {@code i}'s key to {@code target} (unsigned-lexicographic) without allocating.
   */
  private int compareKeyToTarget(long i, byte[] target) {
    long o = offsetAt(i);
    int keyLen = lenAt(o);
    long kbase = o + 4;
    int min = Math.min(keyLen, target.length);
    for (int j = 0; j < min; j++) {
      int a = dat.get(BYTE, kbase + j) & 0xFF;
      int b = target[j] & 0xFF;
      if (a != b) {
        return a - b;
      }
    }
    return Integer.compare(keyLen, target.length);
  }

  private boolean startsWithAt(long i, byte[] prefix) {
    long o = offsetAt(i);
    int keyLen = lenAt(o);
    if (keyLen < prefix.length) {
      return false;
    }
    long kbase = o + 4;
    for (int j = 0; j < prefix.length; j++) {
      if ((dat.get(BYTE, kbase + j) & 0xFF) != (prefix[j] & 0xFF)) {
        return false;
      }
    }
    return true;
  }

  /** First index whose key is ≥ {@code target} (or {@code count} if none) — the lower bound. */
  private long lowerBound(byte[] target) {
    long lo = 0;
    long hi = count;
    return lowerBound(target, lo, hi);
  }

  private long lowerBoundFrom(byte[] target, long lo) {
    return lowerBound(target, lo, count);
  }

  private long lowerBound(byte[] target, long lo, long hi) {
    while (lo < hi) {
      long mid = (lo + hi) >>> 1;
      if (compareKeyToTarget(mid, target) < 0) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  /** First bloom hash: FNV-1a over the whole key. */
  static long h1(byte[] key) {
    long h = 0xcbf29ce484222325L;
    for (byte x : key) {
      h ^= (x & 0xFF);
      h *= 0x100000001b3L;
    }
    return h;
  }

  /** Second bloom hash: an independent polynomial hash, so the pair discriminates. */
  static long h2(byte[] key) {
    long h = 1125899906842597L;
    for (byte x : key) {
      h = 31 * h + (x & 0xFF);
    }
    return h;
  }

  @Override
  public void close() {
    arena.close();
  }
}
