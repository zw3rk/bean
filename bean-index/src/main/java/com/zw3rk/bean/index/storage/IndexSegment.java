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

import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.storage.StorageException;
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
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

/**
 * A generic off-heap sorted key→value store (ADR-0011, Tier&nbsp;0) — {@link RawUtxoStore}
 * generalised from the fixed {@code (txId, ix)} key to <b>variable-length</b> byte keys, so it backs
 * the index's many secondary segments (address, asset, output-ref, datum-hash, …). Two mmap'd files
 * in a directory:
 *
 * <ul>
 *   <li>{@code seg.idx} — a header then a sorted array of fixed 24-byte records {@code
 *       keyOffset(u64) ‖ keyLen(u32) ‖ valOffset(u64) ‖ valLen(u32)}, sorted by the key bytes
 *       (unsigned lexicographic) so lookup is an O(log n) binary search and a prefix range is two
 *       bounds.
 *   <li>{@code seg.dat} — each entry's key bytes immediately followed by its value bytes; a
 *       record's offsets slice them out. Values are opaque {@code byte[]} (the {@code storage}
 *       module stays ledger-type-free).
 * </ul>
 *
 * <p>Lookups touch only mmap'd OS pages, so heap does not scale with the entry count; {@link
 * MemorySegment}'s 64-bit offsets address files past 2&nbsp;GiB (unlike a {@code MappedByteBuffer}).
 * Build streams values to disk and holds only the (small) keys + records on the heap to sort.
 */
public final class IndexSegment implements AutoCloseable {

  private static final int MAGIC = 0x42495358; // "BISX"
  private static final int VERSION = 1;
  private static final int HEADER_BYTES = 16; // magic(4) ‖ version(4) ‖ count(8)
  private static final int RECORD_BYTES = 24; // keyOff(8) ‖ keyLen(4) ‖ valOff(8) ‖ valLen(4)

  private static final ValueLayout.OfLong LONG_BE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfInt INT_BE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  private static final String IDX = "seg.idx";
  private static final String DAT = "seg.dat";

  private final Arena arena;
  private final MemorySegment index;
  private final MemorySegment data;
  private final long count;

  private IndexSegment(Arena arena, MemorySegment index, MemorySegment data, long count) {
    this.arena = arena;
    this.index = index;
    this.data = data;
    this.count = count;
  }

  /** A key→value entry (both opaque byte strings). */
  public record Entry(byte[] key, byte[] value) {
    public Entry {
      key = key.clone();
      value = value.clone();
    }

    @Override
    public byte[] key() {
      return key.clone();
    }

    @Override
    public byte[] value() {
      return value.clone();
    }
  }

  // ---------------------------------------------------------------- building

  /**
   * Build a segment at {@code dir} from {@code entries} (any order; duplicate keys are written as
   * given and the first by sort order wins on lookup). Returns the segment open for reading.
   */
  public static IndexSegment build(Path dir, Iterator<Entry> entries) throws IOException {
    Files.createDirectories(dir);
    Path datPath = dir.resolve(DAT);
    Path idxPath = dir.resolve(IDX);

    List<Rec> recs = new ArrayList<>();
    long offset = 0;
    try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(datPath))) {
      while (entries.hasNext()) {
        Entry e = entries.next();
        byte[] key = e.key();
        byte[] value = e.value();
        out.write(key);
        out.write(value);
        recs.add(new Rec(key, offset, key.length, offset + key.length, value.length));
        offset += key.length + value.length;
      }
    }

    recs.sort((a, b) -> Arrays.compareUnsigned(a.key, b.key));

    try (DataOutputStream out =
        new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(idxPath)))) {
      out.writeInt(MAGIC);
      out.writeInt(VERSION);
      out.writeLong(recs.size());
      for (Rec r : recs) {
        out.writeLong(r.keyOff);
        out.writeInt(r.keyLen);
        out.writeLong(r.valOff);
        out.writeInt(r.valLen);
      }
    }
    return open(dir);
  }

  private record Rec(byte[] key, long keyOff, int keyLen, long valOff, int valLen) {}

  // ----------------------------------------------------------------- opening

  /** Open an already-built segment at {@code dir} (mmaps {@code seg.idx} and {@code seg.dat}). */
  public static IndexSegment open(Path dir) throws IOException {
    Path idxPath = dir.resolve(IDX);
    Path datPath = dir.resolve(DAT);
    Arena arena = Arena.ofShared();
    MemorySegment idx = mapReadOnly(arena, idxPath);
    if (idx.byteSize() < HEADER_BYTES) {
      arena.close();
      throw new StorageException("index segment " + idxPath + " is truncated");
    }
    int magic = idx.get(INT_BE, 0);
    int version = idx.get(INT_BE, 4);
    long count = idx.get(LONG_BE, 8);
    if (magic != MAGIC || version != VERSION) {
      arena.close();
      throw new StorageException("index segment " + idxPath + " bad header: " + magic + "/" + version);
    }
    long expect = (long) HEADER_BYTES + count * RECORD_BYTES;
    if (idx.byteSize() < expect) {
      arena.close();
      throw new StorageException("index segment " + idxPath + " short: " + idx.byteSize() + " < " + expect);
    }
    MemorySegment dat = count == 0 ? MemorySegment.NULL : mapReadOnly(arena, datPath);
    return new IndexSegment(arena, idx, dat, count);
  }

  // ----------------------------------------------------------------- reading

  /** The value for {@code key}, or empty if absent. O(log n). */
  public Optional<byte[]> get(byte[] key) {
    long rec = find(key);
    return rec < 0 ? Optional.empty() : Optional.of(readValue(rec));
  }

  public boolean containsKey(byte[] key) {
    return find(key) >= 0;
  }

  public long size() {
    return count;
  }

  /** Every entry whose key starts with {@code prefix}, in sorted key order. */
  public List<Entry> scanPrefix(byte[] prefix) {
    List<Entry> out = new ArrayList<>();
    for (long i = lowerBound(prefix); i < count; i++) {
      byte[] key = readKey(i);
      if (!startsWith(key, prefix)) {
        break;
      }
      out.add(new Entry(key, readValue(i)));
    }
    return out;
  }

  /** The exact-match record index for {@code key}, or -1. */
  private long find(byte[] key) {
    long lo = 0;
    long hi = count - 1;
    while (lo <= hi) {
      long mid = (lo + hi) >>> 1;
      int cmp = compareRecordKey(mid, key);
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

  /** The first record index whose key is &ge; {@code key} (binary lower-bound). */
  private long lowerBound(byte[] key) {
    long lo = 0;
    long hi = count;
    while (lo < hi) {
      long mid = (lo + hi) >>> 1;
      if (compareRecordKey(mid, key) < 0) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  /** Compare record {@code i}'s key against {@code key}, unsigned, reading key bytes from the mmap. */
  private int compareRecordKey(long i, byte[] key) {
    long base = HEADER_BYTES + i * RECORD_BYTES;
    long keyOff = index.get(LONG_BE, base);
    int keyLen = index.get(INT_BE, base + 8);
    boundsCheck(keyOff, keyLen);
    int n = Math.min(keyLen, key.length);
    for (int j = 0; j < n; j++) {
      int a = data.get(ValueLayout.JAVA_BYTE, keyOff + j) & 0xFF;
      int b = key[j] & 0xFF;
      if (a != b) {
        return a - b;
      }
    }
    return Integer.compare(keyLen, key.length);
  }

  private byte[] readKey(long i) {
    long base = HEADER_BYTES + i * RECORD_BYTES;
    long keyOff = index.get(LONG_BE, base);
    int keyLen = index.get(INT_BE, base + 8);
    boundsCheck(keyOff, keyLen);
    byte[] key = new byte[keyLen];
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, keyOff, key, 0, keyLen);
    return key;
  }

  private byte[] readValue(long i) {
    long base = HEADER_BYTES + i * RECORD_BYTES;
    long valOff = index.get(LONG_BE, base + 12);
    int valLen = index.get(INT_BE, base + 20);
    boundsCheck(valOff, valLen);
    byte[] value = new byte[valLen];
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, valOff, value, 0, valLen);
    return value;
  }

  /** Reject a corrupt-but-size-valid record before allocating/copying (mirrors STOR-10). */
  private void boundsCheck(long offset, int len) {
    long dataSize = data.byteSize();
    if (len < 0 || offset < 0 || offset > dataSize || len > dataSize - offset) {
      throw new StorageException("corrupt index segment record (offset " + offset + ", len " + len + ")");
    }
  }

  private static boolean startsWith(byte[] key, byte[] prefix) {
    if (key.length < prefix.length) {
      return false;
    }
    return Arrays.equals(key, 0, prefix.length, prefix, 0, prefix.length);
  }

  private static MemorySegment mapReadOnly(Arena arena, Path file) throws IOException {
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
      return ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size(), arena);
    }
  }

  @Override
  public void close() {
    arena.close();
  }
}
