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
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

/**
 * The off-heap UTxO store: a <b>sorted memory-mapped index</b> over a raw value-byte segment.
 *
 * <p>Two files in a directory:
 *
 * <ul>
 *   <li>{@code utxo.idx} — a header then a sorted array of fixed 52-byte records {@code txId(32) ‖
 *       ix(u64 BE) ‖ dataOffset(u64 BE) ‖ dataLen(u32 BE)}. Sorted by {@code (txId, ix)} so a
 *       lookup is an O(log n) binary search.
 *   <li>{@code utxo.dat} — the value bytes concatenated in input order; a record's {@code
 *       (offset,len)} slices its value out. Values are stored <b>verbatim</b> (the raw Conway TxOut
 *       CBOR), so query results stay byte-exact with a stock node — no lossy re-encoding.
 * </ul>
 *
 * <p>The store is deliberately byte-oriented (keys are {@code (txId, ix)}; values are opaque {@code
 * byte[]}) so the {@code storage} module needs no ledger types — the {@code UtxoEntry}/raw-bytes
 * adaptation lives upstream. Lookups read only mmap'd OS pages (~log₂n page faults at most), so the
 * Java heap does not scale with the UTxO size. Mapping uses the Foreign Function &amp; Memory API
 * ({@link MemorySegment}), whose 64-bit offsets address index/data files well past 2&nbsp;GiB —
 * unlike a {@code MappedByteBuffer}, whose {@code int} offsets cap a single mapping at 2&nbsp;GiB.
 *
 * <p><b>Build memory:</b> {@link #build} streams every value straight to {@code utxo.dat} and holds
 * only the small fixed-size index records on the heap to sort them. That bounds build heap to
 * {@code 52·n} bytes, not the value bytes; an external (on-disk) sort for mainnet-scale {@code n}
 * is a later refinement (this in-memory sort suffices through Preview/Preprod scale).
 */
public final class RawUtxoStore implements AutoCloseable {

  /** Index magic ("BUTX") and format version — guard against opening an unrelated file. */
  private static final int MAGIC = 0x42555458;

  private static final int VERSION = 1;
  private static final int HEADER_BYTES = 16; // magic(4) ‖ version(4) ‖ count(8)
  private static final int KEY_BYTES = 40; // txId(32) ‖ ix(8)
  private static final int RECORD_BYTES = 52; // key(40) ‖ offset(8) ‖ len(4)

  private static final ValueLayout.OfLong LONG_BE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfInt INT_BE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  private static final String IDX = "utxo.idx";
  private static final String DAT = "utxo.dat";

  private final Arena arena; // owns both mmap'd segments; released on close()
  private final MemorySegment index; // the whole utxo.idx file
  private final MemorySegment data; // the whole utxo.dat file (empty when count == 0)
  private final long count;

  private RawUtxoStore(Arena arena, MemorySegment index, MemorySegment data, long count) {
    this.arena = arena;
    this.index = index;
    this.data = data;
    this.count = count;
  }

  /** One UTxO: the {@code (txId, ix)} key and the verbatim value bytes (raw Conway TxOut CBOR). */
  public record Entry(byte[] txId, long ix, byte[] value) {
    public Entry {
      if (txId.length != 32) {
        throw new IllegalArgumentException("txId must be 32 bytes, was " + txId.length);
      }
      if (ix < 0) {
        throw new IllegalArgumentException("ix must be non-negative, was " + ix);
      }
      txId = txId.clone();
      value = value.clone();
    }
  }

  // ---------------------------------------------------------------- building

  /**
   * Build a store at {@code dir} from {@code entries} (any order; duplicate keys are written as
   * given). Values stream to {@code utxo.dat}; the index records are sorted and written to {@code
   * utxo.idx}. Returns the store open (mmap'd) for reading.
   */
  public static RawUtxoStore build(Path dir, Iterator<Entry> entries) throws IOException {
    Files.createDirectories(dir);
    Path datPath = dir.resolve(DAT);
    Path idxPath = dir.resolve(IDX);

    // Hold only the small fixed-size index records on the heap (the 40-byte key + offset/len);
    // values stream straight to utxo.dat so build heap does not scale with the value bytes.
    List<Rec> index = new ArrayList<>();
    long offset = 0;
    try (OutputStream out =
        new BufferedOutputStream(
            Files.newOutputStream(
                datPath,
                StandardOpenOption.WRITE,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                LinkOption.NOFOLLOW_LINKS))) {
      while (entries.hasNext()) {
        Entry e = entries.next();
        byte[] value = e.value();
        out.write(value);
        index.add(new Rec(key(e.txId(), e.ix()), offset, value.length));
        offset += value.length;
      }
    }

    index.sort(Comparator.comparing(r -> r.key, RawUtxoStore::compareKey));

    try (DataOutputStream out =
        new DataOutputStream(
            new BufferedOutputStream(
                Files.newOutputStream(
                    idxPath,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS)))) {
      out.writeInt(MAGIC);
      out.writeInt(VERSION);
      out.writeLong(index.size());
      for (Rec r : index) {
        out.write(r.key); // 40 bytes: txId ‖ ix(BE)
        out.writeLong(r.offset);
        out.writeInt(r.len);
      }
    }

    // Durability: both files must be on disk before build returns, so a crash right after build
    // cannot leave a torn/unflushed store (closing the streams above only reaches the OS page
    // cache). Mirrors UtxoRun.build, whose runs the manifest commits to (LOWLVL-14).
    fsync(datPath);
    fsync(idxPath);
    return open(dir);
  }

  private static void fsync(Path file) throws IOException {
    try (FileChannel ch =
        FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
      ch.force(true);
    }
  }

  /** A heap-side index record during build: the 40-byte key and the value's slice in utxo.dat. */
  private record Rec(byte[] key, long offset, int len) {}

  // ----------------------------------------------------------------- opening

  /** Open an already-built store at {@code dir} — mmaps {@code utxo.idx} and {@code utxo.dat}. */
  public static RawUtxoStore open(Path dir) throws IOException {
    Path idxPath = dir.resolve(IDX);
    Path datPath = dir.resolve(DAT);
    Arena arena = Arena.ofShared();
    try {
      MemorySegment idx = mapReadOnly(arena, idxPath);
      if (idx.byteSize() < HEADER_BYTES) {
        throw new StorageException("UTxO index " + idxPath + " is truncated");
      }
      int magic = idx.get(INT_BE, 0);
      int version = idx.get(INT_BE, 4);
      long count = idx.get(LONG_BE, 8);
      if (magic != MAGIC || version != VERSION) {
        throw new StorageException(
            "UTxO index " + idxPath + " bad header (magic/version): " + magic + "/" + version);
      }
      if (count < 0) {
        throw new StorageException("UTxO index " + idxPath + " has negative count: " + count);
      }
      long expect;
      try {
        expect = Math.addExact((long) HEADER_BYTES, Math.multiplyExact(count, (long) RECORD_BYTES));
      } catch (ArithmeticException overflow) {
        throw new StorageException("UTxO index " + idxPath + " count too large: " + count);
      }
      if (idx.byteSize() < expect) {
        throw new StorageException(
            "UTxO index " + idxPath + " is short: " + idx.byteSize() + " < " + expect);
      }
      MemorySegment dat = count == 0 ? MemorySegment.NULL : mapReadOnly(arena, datPath);
      return new RawUtxoStore(arena, idx, dat, count);
    } catch (IOException | RuntimeException failure) {
      arena.close();
      throw failure;
    }
  }

  private static MemorySegment mapReadOnly(Arena arena, Path file) throws IOException {
    try (FileChannel ch =
        FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      return ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size(), arena);
    }
  }

  // ----------------------------------------------------------------- reading

  /** The value at {@code (txId, ix)}, or empty if absent. O(log n) binary search over the index. */
  public Optional<byte[]> get(byte[] txId, long ix) {
    long rec = find(key(txId, ix));
    if (rec < 0) {
      return Optional.empty();
    }
    long base = HEADER_BYTES + rec * RECORD_BYTES;
    long offset = index.get(LONG_BE, base + KEY_BYTES);
    int len = index.get(INT_BE, base + KEY_BYTES + 8);
    // STOR-10: validate the (offset, len) against the data file before allocating/copying. A
    // corrupt-but-size-valid index (garbage offset/len) would otherwise drive a huge/negative
    // allocation or an out-of-bounds copy on a single lookup. Bounds are checked overflow-safely.
    long dataSize = data.byteSize();
    if (len < 0 || offset < 0 || offset > dataSize || len > dataSize - offset) {
      throw new StorageException(
          "corrupt UTxO index record "
              + rec
              + " (offset "
              + offset
              + ", len "
              + len
              + ", data "
              + dataSize
              + ")");
    }
    byte[] out = new byte[len];
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, offset, out, 0, len);
    return Optional.of(out);
  }

  /** Whether {@code (txId, ix)} is present — like {@link #get} but without copying the value. */
  public boolean contains(byte[] txId, long ix) {
    return find(key(txId, ix)) >= 0;
  }

  /**
   * Visits every entry once, in sorted {@code (txId, ix)} order. Backs the whole-store scans
   * (by-address / whole-utxo) that the by-txin {@link #get} path does not need — notably on a
   * snapshot-less "genesis" net where the genesis funds live in this base rather than a snapshot
   * table. The {@code txId} and {@code value} handed to the visitor are fresh copies (the visitor
   * may keep them), so this allocates per entry; it is a startup/query scan, not a hot path.
   */
  public void forEach(EntryVisitor visitor) {
    long dataSize = data.byteSize();
    for (long rec = 0; rec < count; rec++) {
      long recBase = HEADER_BYTES + rec * RECORD_BYTES;
      byte[] txId = new byte[32];
      MemorySegment.copy(index, ValueLayout.JAVA_BYTE, recBase, txId, 0, 32);
      long ix = index.get(LONG_BE, recBase + 32); // big-endian ix == numeric ix (ix >= 0)
      long offset = index.get(LONG_BE, recBase + KEY_BYTES);
      int len = index.get(INT_BE, recBase + KEY_BYTES + 8);
      // Same overflow-safe bounds check as get(): a corrupt-but-size-valid index must not drive a
      // huge/negative allocation or an out-of-bounds copy mid-scan.
      if (len < 0 || offset < 0 || offset > dataSize || len > dataSize - offset) {
        throw new StorageException(
            "corrupt UTxO index record "
                + rec
                + " (offset "
                + offset
                + ", len "
                + len
                + ", data "
                + dataSize
                + ")");
      }
      byte[] value = new byte[len];
      MemorySegment.copy(data, ValueLayout.JAVA_BYTE, offset, value, 0, len);
      visitor.visit(txId, ix, value);
    }
  }

  /** A visitor over {@link RawUtxoStore} entries: the key {@code (txId, ix)} and verbatim value. */
  @FunctionalInterface
  public interface EntryVisitor {
    /**
     * Called once per live entry. {@code txId} (32 bytes) and {@code value} (the raw Conway TxOut
     * CBOR) are fresh per-call copies the visitor may retain.
     */
    void visit(byte[] txId, long ix, byte[] value);
  }

  /** The number of entries. */
  public long size() {
    return count;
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

  /** Compare record {@code i}'s 40-byte key against {@code searchKey}, unsigned byte order. */
  private int compareRecordKey(long i, byte[] searchKey) {
    long base = HEADER_BYTES + i * RECORD_BYTES;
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
  private static byte[] key(byte[] txId, long ix) {
    if (txId == null || txId.length != 32) {
      throw new IllegalArgumentException(
          "txId must be 32 bytes, got " + (txId == null ? "null" : txId.length));
    }
    if (ix < 0) {
      throw new IllegalArgumentException("ix must be >= 0, got " + ix);
    }
    byte[] k = new byte[KEY_BYTES];
    System.arraycopy(txId, 0, k, 0, 32);
    for (int b = 0; b < 8; b++) {
      k[39 - b] = (byte) (ix >>> (8 * b)); // big-endian so byte order == numeric order (ix >= 0)
    }
    return k;
  }

  /** Unsigned lexicographic comparison of two equal-length keys (txId ‖ ix-BE). */
  private static int compareKey(byte[] a, byte[] b) {
    for (int i = 0; i < a.length; i++) {
      int d = (a[i] & 0xFF) - (b[i] & 0xFF);
      if (d != 0) {
        return d;
      }
    }
    return 0;
  }

  @Override
  public void close() {
    arena.close();
  }
}
