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
package com.zw3rk.bean.cbor;

import java.util.Arrays;

/**
 * A deterministic (canonical) CBOR encoder. Every data-item head is written in
 * the shortest form (RFC 8949 §4.2.1), which is what Cardano's hashes depend on.
 *
 * <p>The writer accumulates into a growable byte array; {@link #toByteArray()}
 * snapshots the result. Methods are fluent so encoders can be written linearly.
 */
public final class CborWriter {

  private byte[] buf;
  private int len;

  public CborWriter() {
    this(64);
  }

  public CborWriter(int initialCapacity) {
    buf = new byte[Math.max(16, initialCapacity)];
  }

  /** Write an unsigned integer (major type 0) in canonical shortest form. */
  public CborWriter writeUInt(long value) {
    writeTypeAndArgument(0, value);
    return this;
  }

  /**
   * Encode a CBOR data-item head: the 3-bit major type in the high bits of the
   * initial byte, followed by its argument in the canonical shortest form. The
   * argument is treated as an unsigned 64-bit value (so {@code -1L} encodes as
   * 2^64-1). Shared by every major type.
   */
  void writeTypeAndArgument(int major, long arg) {
    int hi = major << 5;
    if (Long.compareUnsigned(arg, 24L) < 0) {
      put((byte) (hi | (int) arg));
    } else if (Long.compareUnsigned(arg, 0xFFL) <= 0) {
      put((byte) (hi | 24));
      put((byte) arg);
    } else if (Long.compareUnsigned(arg, 0xFFFFL) <= 0) {
      put((byte) (hi | 25));
      putShort((short) arg);
    } else if (Long.compareUnsigned(arg, 0xFFFFFFFFL) <= 0) {
      put((byte) (hi | 26));
      putInt((int) arg);
    } else {
      put((byte) (hi | 27));
      putLong(arg);
    }
  }

  /** Snapshot the encoded bytes. */
  public byte[] toByteArray() {
    return Arrays.copyOf(buf, len);
  }

  /** Number of bytes written so far. */
  public int size() {
    return len;
  }

  // ── internal growable-buffer primitives (big-endian) ──────────────────────

  private void ensure(int n) {
    if (len + n > buf.length) {
      int cap = buf.length;
      while (cap < len + n) {
        cap <<= 1;
      }
      buf = Arrays.copyOf(buf, cap);
    }
  }

  private void put(byte b) {
    ensure(1);
    buf[len++] = b;
  }

  private void putShort(short v) {
    ensure(2);
    buf[len++] = (byte) (v >>> 8);
    buf[len++] = (byte) v;
  }

  private void putInt(int v) {
    ensure(4);
    buf[len++] = (byte) (v >>> 24);
    buf[len++] = (byte) (v >>> 16);
    buf[len++] = (byte) (v >>> 8);
    buf[len++] = (byte) v;
  }

  private void putLong(long v) {
    ensure(8);
    for (int shift = 56; shift >= 0; shift -= 8) {
      buf[len++] = (byte) (v >>> shift);
    }
  }
}
