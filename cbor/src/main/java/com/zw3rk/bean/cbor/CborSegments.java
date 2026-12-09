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
 * The single source for copying a {@link MemorySegment} into a heap {@code byte[]}.
 *
 * <p>Decoders across the ledger and node modules repeatedly materialise a raw CBOR item — read as
 * a zero-copy {@link MemorySegment} slice — into a plain {@code byte[]} for storage, hashing, or
 * further decoding. This one-liner used to be copy-pasted as a private helper in each decoder
 * (DRY-12); it now lives here so every call site shares one definition.
 */
public final class CborSegments {

  private CborSegments() {}

  /**
   * Copies {@code segment} into a new {@code byte[]}.
   *
   * <p>Fast path for the overwhelmingly common heap case (a slice of a decode buffer): {@link
   * MemorySegment#toArray} walks {@code Class.reflectionData()} on every call (~2.8% of
   * from-genesis CPU in {@code Class.reflectionData} alone), while a heap segment is just a {@code
   * byte[]} plus an offset ({@link MemorySegment#heapBase} / {@link MemorySegment#address} are
   * plain accessors) — so copy it with {@link System#arraycopy}. Native/off-heap segments (mmap,
   * arena) keep the {@code toArray} fallback. Byte-identical either way: the same range, the same
   * fresh array.
   */
  /** Shared empty result: the zero-length copy below proves the input is live. */
  private static final byte[] EMPTY = new byte[0];

  public static byte[] bytes(MemorySegment segment) {
    long n = segment.byteSize();
    if (n == 0) {
      // Still copy zero bytes: a closed native (or wrong-thread confined) zero-length segment
      // must throw IllegalStateException here, not silently return.
      MemorySegment.copy(segment, ValueLayout.JAVA_BYTE, 0, EMPTY, 0, 0);
      return EMPTY;
    }
    if (n <= Integer.MAX_VALUE) {
      Object base = segment.heapBase().orElse(null);
      if (base instanceof byte[] arr) {
        // A heap segment's address is its offset into the heap base array: exact for whole
        // arrays (0) and asSlice views alike. Both fit an int: offset + length <= arr.length.
        long offset = segment.address();
        byte[] out = new byte[(int) n];
        System.arraycopy(arr, (int) offset, out, 0, (int) n);
        return out;
      }
    }
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }
}
