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
package com.zw3rk.bean.sentry.event;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * The "known bodies" Bloom pre-filter the coordinator serves and sentries consult
 * (lode/plan/bean-sentry-coordinator.md §1). Ids are uniform cryptographic hashes (a tx-id is the
 * Blake2b of the tx; a block-hash is the block's hash), so we derive the two base hashes
 * <b>directly from the id bytes</b> — no re-hashing — and use Kirsch–Mitzenmacher double hashing:
 * {@code pos_i = unsigned(h1 + i*h2) mod m}, where {@code h1 = BE64(id[0..8))}, {@code h2 =
 * BE64(id[8..16))}.
 *
 * <p><b>Wire format</b> (big-endian header, so the Cloudflare Worker in C2 reproduces it byte-for-
 * byte): {@code "BLM1"(4) ‖ version u8(=1) ‖ k u8 ‖ m u32 (bit count) ‖ generation u64 ‖ ceil(m/8)
 * bytes} where bit {@code j} lives in byte {@code j>>3}, LSB-first ({@code 1<<(j&7)}). Immutable;
 * {@link #toBytes()} returns a fresh array.
 */
public final class BloomFilter {

  private static final byte[] MAGIC = {'B', 'L', 'M', '1'};
  private static final int VERSION = 1;
  private static final int HEADER_BYTES = 4 + 1 + 1 + 4 + 8;

  private final int m; // number of bits
  private final int k; // number of hash functions
  private final long generation;
  private final byte[] bits; // ceil(m/8) bytes, LSB-first within each byte

  private BloomFilter(int m, int k, long generation, byte[] bits) {
    this.m = m;
    this.k = k;
    this.generation = generation;
    this.bits = bits;
  }

  public int bitCount() {
    return m;
  }

  public int hashCount() {
    return k;
  }

  public long generation() {
    return generation;
  }

  /** True if {@code id} may be present (no false negatives); false ⇒ definitely absent. */
  public boolean mightContain(byte[] id) {
    long h1 = be64(id, 0);
    long h2 = be64(id, 8);
    long combined = h1;
    for (int i = 0; i < k; i++) {
      int pos = (int) Long.remainderUnsigned(combined, m);
      if ((bits[pos >>> 3] & (1 << (pos & 7))) == 0) {
        return false;
      }
      combined += h2; // i-th probe = h1 + i*h2 (unsigned 64-bit wrapping add)
    }
    return true;
  }

  /** Serialize to the wire format (see class doc). */
  public byte[] toBytes() {
    ByteBuffer buf = ByteBuffer.allocate(HEADER_BYTES + bits.length);
    buf.put(MAGIC);
    buf.put((byte) VERSION);
    buf.put((byte) k);
    buf.putInt(m);
    buf.putLong(generation);
    buf.put(bits);
    return buf.array();
  }

  /** Parse the wire format; throws on a malformed/short/foreign buffer. */
  public static BloomFilter fromBytes(byte[] wire) {
    if (wire.length < HEADER_BYTES) {
      throw new IllegalArgumentException("bloom: short header (" + wire.length + ")");
    }
    ByteBuffer buf = ByteBuffer.wrap(wire);
    byte[] magic = new byte[4];
    buf.get(magic);
    if (!Arrays.equals(magic, MAGIC)) {
      throw new IllegalArgumentException("bloom: bad magic");
    }
    int version = buf.get() & 0xFF;
    if (version != VERSION) {
      throw new IllegalArgumentException("bloom: unsupported version " + version);
    }
    int k = buf.get() & 0xFF;
    int m = buf.getInt();
    long generation = buf.getLong();
    int wordBytes = (m + 7) >>> 3;
    if (m <= 0 || k <= 0 || wire.length != HEADER_BYTES + wordBytes) {
      throw new IllegalArgumentException("bloom: bad geometry m=" + m + " k=" + k);
    }
    byte[] bits = new byte[wordBytes];
    buf.get(bits);
    return new BloomFilter(m, k, generation, bits);
  }

  private static long be64(byte[] b, int off) {
    long v = 0;
    for (int i = 0; i < 8; i++) {
      // ids are >= 16 bytes (32-byte hashes); guard defensively for shorter inputs.
      int idx = off + i;
      v = (v << 8) | (idx < b.length ? (b[idx] & 0xFFL) : 0L);
    }
    return v;
  }

  /** A mutable accumulator for building a filter (used by the coordinator and tests). */
  public static Builder builder(int bitCount, int hashCount, long generation) {
    if (bitCount <= 0 || hashCount <= 0) {
      throw new IllegalArgumentException("bloom: m and k must be positive");
    }
    return new Builder(bitCount, hashCount, generation);
  }

  /** Mutable builder; {@link #build()} produces the immutable filter. */
  public static final class Builder {
    private final int m;
    private final int k;
    private final long generation;
    private final byte[] bits;

    private Builder(int m, int k, long generation) {
      this.m = m;
      this.k = k;
      this.generation = generation;
      this.bits = new byte[(m + 7) >>> 3];
    }

    public Builder add(byte[] id) {
      long combined = be64(id, 0);
      long h2 = be64(id, 8);
      for (int i = 0; i < k; i++) {
        int pos = (int) Long.remainderUnsigned(combined, m);
        bits[pos >>> 3] |= (byte) (1 << (pos & 7));
        combined += h2;
      }
      return this;
    }

    public BloomFilter build() {
      return new BloomFilter(m, k, generation, bits.clone());
    }

    /**
     * Snapshot with an explicit generation — for a live accumulator that is updated incrementally
     * and served repeatedly (the coordinator's per-network bloom), so each snapshot reflects the
     * current generation without recreating the builder.
     */
    public BloomFilter build(long gen) {
      return new BloomFilter(m, k, gen, bits.clone());
    }
  }
}
