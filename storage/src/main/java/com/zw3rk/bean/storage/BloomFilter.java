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

import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * A classic Bloom filter over a fixed bit array, used by {@link UtxoRun} to answer "is this key
 * <i>maybe</i> in this run?" in RAM before touching the on-disk sorted index. In an LSM a point
 * lookup must visit every run newest-first; without a per-run filter that is {@code runs · log n}
 * cold page faults. With one, a run whose filter says <b>absent</b> is skipped entirely, so a miss
 * costs ~one in-RAM filter probe per run and a hit costs ~one binary search — the property that
 * keeps LSM point reads near a single I/O (the UTxO-HD requirement; see {@code
 * lode/research/storage/utxo-offloading.md}).
 *
 * <p><b>No false negatives.</b> If a key was {@link #add added}, {@link #mightContain} returns true
 * for it forever — the LSM relies on this for correctness (a false negative would hide a live
 * UTxO). False <i>positives</i> are allowed and merely cost a fruitless binary search that returns
 * absent.
 *
 * <p><b>Hashing is two 64-bit words.</b> The caller supplies {@code (h1, h2)}; the {@code k} bit
 * positions are {@code h1 + i·h2} (Kirsch–Mitzenmacher double hashing). {@link UtxoRun} derives
 * {@code (h1, h2)} directly from the key bytes — the {@code txId} is already a Blake2b hash
 * (uniformly random), so no extra hashing is needed.
 *
 * <p>The bit array is a {@link MemorySegment}: heap-backed (a {@code byte[]}) while building, or a
 * read-only mmap slice of a {@code .bloom} file when {@link #open opened}. An opened filter is
 * query-only ({@link #add} would fault on the read-only mapping).
 */
public final class BloomFilter {

  private static final int MAGIC = 0x42424C4D; // "BBLM"
  private static final int VERSION = 1;

  /** {@code magic(4) ‖ version(4) ‖ mBits(8 BE) ‖ kHashes(4 BE) ‖ expectedCount(8 BE)}. */
  static final int HEADER_BYTES = 28;

  /** Default bits per key (~1% false-positive rate at the derived k); ≈ the UTxO-HD budget. */
  public static final int DEFAULT_BITS_PER_KEY = 10;

  // An upper bound on a sane hash count. The optimal k for realistic bits-per-key stays well under
  // this (k ≈ round(ln2 · bits/key)); a header claiming more is corrupt. Bounding it rejects a
  // negative/absurd k that would otherwise make every query a runaway loop.
  private static final int MAX_HASHES = 256;

  private static final ValueLayout.OfLong LONG_BE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfInt INT_BE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  private final long mBits; // bit-array length in bits (a multiple of 8)
  private final int kHashes;
  private final long expectedCount;
  private final MemorySegment bits; // ceil(mBits/8) bytes

  private BloomFilter(long mBits, int kHashes, long expectedCount, MemorySegment bits) {
    this.mBits = mBits;
    this.kHashes = kHashes;
    this.expectedCount = expectedCount;
    this.bits = bits;
  }

  /**
   * A new, empty, heap-backed filter sized for {@code expectedCount} keys at {@code bitsPerKey}
   * bits each, with the optimal {@code k = round(ln2 · bits/key)}.
   */
  public static BloomFilter create(long expectedCount, int bitsPerKey) {
    if (bitsPerKey < 1) {
      throw new IllegalArgumentException("bitsPerKey must be >= 1, was " + bitsPerKey);
    }
    long n = Math.max(1, expectedCount);
    long m = Math.max(64, n * bitsPerKey);
    m = (m + 7) & ~7L; // whole bytes
    int k = Math.max(1, (int) Math.round(Math.log(2) * (double) m / (double) n));
    byte[] backing = new byte[Math.toIntExact(m / 8)];
    return new BloomFilter(m, k, expectedCount, MemorySegment.ofArray(backing));
  }

  /** Record key {@code (h1, h2)} into the filter. */
  public void add(long h1, long h2) {
    long step = h2 == 0 ? 1 : h2;
    long pos = Long.remainderUnsigned(h1, mBits);
    for (int i = 0; i < kHashes; i++) {
      setBit(pos);
      pos = Long.remainderUnsigned(pos + step, mBits);
    }
  }

  /**
   * Whether {@code (h1, h2)} <i>might</i> be present — true for every added key, no false negative.
   */
  public boolean mightContain(long h1, long h2) {
    long step = h2 == 0 ? 1 : h2;
    long pos = Long.remainderUnsigned(h1, mBits);
    for (int i = 0; i < kHashes; i++) {
      if (!getBit(pos)) {
        return false;
      }
      pos = Long.remainderUnsigned(pos + step, mBits);
    }
    return true;
  }

  private void setBit(long bit) {
    long byteIdx = bit >>> 3;
    byte b = bits.get(ValueLayout.JAVA_BYTE, byteIdx);
    bits.set(ValueLayout.JAVA_BYTE, byteIdx, (byte) (b | (1 << (int) (bit & 7))));
  }

  private boolean getBit(long bit) {
    long byteIdx = bit >>> 3;
    byte b = bits.get(ValueLayout.JAVA_BYTE, byteIdx);
    return (b & (1 << (int) (bit & 7))) != 0;
  }

  /** Bit-array length in bits. */
  public long bitCount() {
    return mBits;
  }

  /** Number of hash functions (k). */
  public int hashCount() {
    return kHashes;
  }

  /** Serialised size in bytes (header + bit array) — the size of the {@code .bloom} file. */
  public long byteSize() {
    return HEADER_BYTES + mBits / 8;
  }

  /** Write the header and bit array to {@code out} (chunked, so no giant transient array). */
  public void writeTo(DataOutputStream out) throws IOException {
    out.writeInt(MAGIC);
    out.writeInt(VERSION);
    out.writeLong(mBits);
    out.writeInt(kHashes);
    out.writeLong(expectedCount);
    long total = mBits / 8;
    byte[] chunk = new byte[(int) Math.min(total, 1 << 16)];
    long pos = 0;
    while (pos < total) {
      int n = (int) Math.min(chunk.length, total - pos);
      MemorySegment.copy(bits, ValueLayout.JAVA_BYTE, pos, chunk, 0, n);
      out.write(chunk, 0, n);
      pos += n;
    }
  }

  /**
   * Open a filter over a mmap'd {@code .bloom} segment (the whole file). The returned filter shares
   * the segment's bit array read-only — querying only; {@link #add} would fault.
   */
  public static BloomFilter open(MemorySegment file) {
    if (file.byteSize() < HEADER_BYTES) {
      throw new StorageException("bloom filter is truncated: " + file.byteSize() + " bytes");
    }
    int magic = file.get(INT_BE, 0);
    int version = file.get(INT_BE, 4);
    if (magic != MAGIC || version != VERSION) {
      throw new StorageException("bloom filter bad header: magic/version " + magic + "/" + version);
    }
    long mBits = file.get(LONG_BE, 8);
    int kHashes = file.get(INT_BE, 16);
    long expectedCount = file.get(LONG_BE, 20);
    // mBits/kHashes/expectedCount are disk-derived and feed a modulo (remainderUnsigned(_, mBits)),
    // a slice length (mBits/8) and a per-query loop bound. Validate them before slicing/querying so
    // a corrupt header fails closed rather than dividing by zero, slicing a negative/oversized
    // length, or looping unboundedly (STORE-01). create() always emits mBits ≥ 64 (a multiple of 8)
    // and k ≥ 1, so these bounds never reject a well-formed filter.
    if (mBits <= 0 || (mBits & 7L) != 0) {
      throw new StorageException("bloom filter bad mBits: " + mBits);
    }
    if (kHashes < 1 || kHashes > MAX_HASHES) {
      throw new StorageException("bloom filter bad hash count: " + kHashes);
    }
    if (expectedCount < 0) {
      throw new StorageException("bloom filter bad expected count: " + expectedCount);
    }
    long byteLen = mBits / 8; // exact: mBits is a positive multiple of 8
    long expect;
    try {
      expect = Math.addExact((long) HEADER_BYTES, byteLen);
    } catch (ArithmeticException overflow) {
      throw new StorageException("bloom filter mBits too large: " + mBits);
    }
    if (file.byteSize() < expect) {
      throw new StorageException("bloom filter is short: " + file.byteSize() + " < " + expect);
    }
    MemorySegment bits = file.asSlice(HEADER_BYTES, byteLen);
    return new BloomFilter(mBits, kHashes, expectedCount, bits);
  }
}
