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

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A streaming, zero-copy CBOR decoder over a {@link MemorySegment}. The segment
 * may be heap- or off-heap-backed (network/mmap), so the same reader serves wire
 * decoding and on-disk reads. Byte strings are returned as slices (no copy).
 *
 * <p>Decoding is <em>strict</em>: integer arguments must use the canonical
 * shortest form (RFC 8949 §4.2.1); a longer-than-necessary encoding is rejected.
 * This matters because Cardano hashes are over canonical bytes.
 */
public final class CborReader {

  private final MemorySegment src;
  private final long limit;
  private long pos;

  public CborReader(MemorySegment src) {
    this(src, 0, src.byteSize());
  }

  public CborReader(MemorySegment src, long offset, long limit) {
    this.src = src;
    this.pos = offset;
    this.limit = limit;
  }

  /** Current read offset within the segment. */
  public long position() {
    return pos;
  }

  /** Read an unsigned integer (major type 0). */
  public long readUInt() {
    int initial = readByte() & 0xFF;
    int major = initial >>> 5;
    if (major != 0) {
      throw new CborException("expected unsigned integer (major type 0) but found major type " + major);
    }
    return readArgument(initial & 0x1F);
  }

  /**
   * Decode the argument indicated by an initial byte's 5-bit additional info,
   * enforcing canonical shortest-form. Returned as a raw 64-bit value (callers
   * that need unsigned semantics use {@link Long#compareUnsigned}).
   */
  private long readArgument(int additionalInfo) {
    if (additionalInfo < 24) {
      return additionalInfo;
    }
    switch (additionalInfo) {
      case 24 -> {
        long v = readByte() & 0xFFL;
        if (v < 24) {
          throw new CborException("non-canonical integer: " + v + " fits in the initial byte");
        }
        return v;
      }
      case 25 -> {
        long v = readBytesBigEndian(2);
        if (Long.compareUnsigned(v, 0xFFL) <= 0) {
          throw new CborException("non-canonical integer: 16-bit argument fits in 8 bits");
        }
        return v;
      }
      case 26 -> {
        long v = readBytesBigEndian(4);
        if (Long.compareUnsigned(v, 0xFFFFL) <= 0) {
          throw new CborException("non-canonical integer: 32-bit argument fits in 16 bits");
        }
        return v;
      }
      case 27 -> {
        long v = readBytesBigEndian(8);
        if (Long.compareUnsigned(v, 0xFFFFFFFFL) <= 0) {
          throw new CborException("non-canonical integer: 64-bit argument fits in 32 bits");
        }
        return v;
      }
      default ->
          throw new CborException("reserved additional information " + additionalInfo);
    }
  }

  private byte readByte() {
    if (pos >= limit) {
      throw new CborException("unexpected end of CBOR input");
    }
    return src.get(ValueLayout.JAVA_BYTE, pos++);
  }

  private long readBytesBigEndian(int n) {
    if (pos + n > limit) {
      throw new CborException("unexpected end of CBOR input: need " + n + " more byte(s)");
    }
    long v = 0;
    for (int i = 0; i < n; i++) {
      v = (v << 8) | (src.get(ValueLayout.JAVA_BYTE, pos++) & 0xFFL);
    }
    return v;
  }
}
