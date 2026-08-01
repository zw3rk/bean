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

import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/** Kalxas-owned Bloom filter for immutable analytics-index sorted runs. */
final class BloomFilter {

  private static final int MAGIC = 0x42424C4D;
  private static final int VERSION = 1;
  private static final int HEADER_BYTES = 28;
  private static final int MAX_HASHES = 256;

  static final int DEFAULT_BITS_PER_KEY = 10;

  private static final ValueLayout.OfLong LONG_BE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfInt INT_BE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  private final long bitCount;
  private final int hashCount;
  private final long expectedCount;
  private final MemorySegment bits;

  private BloomFilter(long bitCount, int hashCount, long expectedCount, MemorySegment bits) {
    this.bitCount = bitCount;
    this.hashCount = hashCount;
    this.expectedCount = expectedCount;
    this.bits = bits;
  }

  static BloomFilter create(long expectedCount, int bitsPerKey) {
    if (bitsPerKey < 1) {
      throw new IllegalArgumentException("bitsPerKey must be >= 1, was " + bitsPerKey);
    }
    long entries = Math.max(1, expectedCount);
    long requestedBits;
    try {
      requestedBits = Math.multiplyExact(entries, (long) bitsPerKey);
    } catch (ArithmeticException overflow) {
      throw new IllegalArgumentException("Bloom filter size overflows", overflow);
    }
    long roundedBits;
    try {
      roundedBits = Math.multiplyExact(Math.addExact(Math.max(64, requestedBits), 7L) / 8L, 8L);
    } catch (ArithmeticException overflow) {
      throw new IllegalArgumentException("Bloom filter size overflows", overflow);
    }
    int hashes =
        Math.max(
            1,
            Math.min(
                MAX_HASHES,
                (int) Math.round(Math.log(2) * (double) roundedBits / (double) entries)));
    byte[] backing = new byte[Math.toIntExact(roundedBits / 8)];
    return new BloomFilter(roundedBits, hashes, expectedCount, MemorySegment.ofArray(backing));
  }

  void add(long firstHash, long secondHash) {
    long step = secondHash == 0 ? 1 : secondHash;
    long position = Long.remainderUnsigned(firstHash, bitCount);
    for (int i = 0; i < hashCount; i++) {
      long byteIndex = position >>> 3;
      byte value = bits.get(ValueLayout.JAVA_BYTE, byteIndex);
      bits.set(ValueLayout.JAVA_BYTE, byteIndex, (byte) (value | (1 << (int) (position & 7))));
      position = Long.remainderUnsigned(position + step, bitCount);
    }
  }

  boolean mightContain(long firstHash, long secondHash) {
    long step = secondHash == 0 ? 1 : secondHash;
    long position = Long.remainderUnsigned(firstHash, bitCount);
    for (int i = 0; i < hashCount; i++) {
      byte value = bits.get(ValueLayout.JAVA_BYTE, position >>> 3);
      if ((value & (1 << (int) (position & 7))) == 0) {
        return false;
      }
      position = Long.remainderUnsigned(position + step, bitCount);
    }
    return true;
  }

  long bitCount() {
    return bitCount;
  }

  int hashCount() {
    return hashCount;
  }

  long byteSize() {
    return HEADER_BYTES + bitCount / 8;
  }

  void writeTo(DataOutputStream out) throws IOException {
    out.writeInt(MAGIC);
    out.writeInt(VERSION);
    out.writeLong(bitCount);
    out.writeInt(hashCount);
    out.writeLong(expectedCount);
    long total = bitCount / 8;
    byte[] chunk = new byte[(int) Math.min(total, 1 << 16)];
    long position = 0;
    while (position < total) {
      int length = (int) Math.min(chunk.length, total - position);
      MemorySegment.copy(bits, ValueLayout.JAVA_BYTE, position, chunk, 0, length);
      out.write(chunk, 0, length);
      position += length;
    }
  }

  static BloomFilter open(MemorySegment file) {
    if (file.byteSize() < HEADER_BYTES) {
      throw new StorageException("bloom filter is truncated: " + file.byteSize() + " bytes");
    }
    int magic = file.get(INT_BE, 0);
    int version = file.get(INT_BE, 4);
    if (magic != MAGIC || version != VERSION) {
      throw new StorageException("bloom filter bad header: magic/version " + magic + "/" + version);
    }
    long bitCount = file.get(LONG_BE, 8);
    int hashCount = file.get(INT_BE, 16);
    long expectedCount = file.get(LONG_BE, 20);
    if (bitCount <= 0 || (bitCount & 7L) != 0) {
      throw new StorageException("bloom filter bad mBits: " + bitCount);
    }
    if (hashCount < 1 || hashCount > MAX_HASHES) {
      throw new StorageException("bloom filter bad hash count: " + hashCount);
    }
    if (expectedCount < 0) {
      throw new StorageException("bloom filter bad expected count: " + expectedCount);
    }
    long byteLength = bitCount / 8;
    long expectedSize;
    try {
      expectedSize = Math.addExact((long) HEADER_BYTES, byteLength);
    } catch (ArithmeticException overflow) {
      throw new StorageException("bloom filter mBits too large: " + bitCount);
    }
    if (file.byteSize() < expectedSize) {
      throw new StorageException(
          "bloom filter is short: " + file.byteSize() + " < " + expectedSize);
    }
    return new BloomFilter(
        bitCount, hashCount, expectedCount, file.asSlice(HEADER_BYTES, byteLength));
  }
}
