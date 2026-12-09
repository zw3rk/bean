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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * {@link CborSegments#bytes} must be byte-identical to {@link MemorySegment#toArray} for every
 * segment kind the decoders hand it — whole heap arrays, offset slices, empty segments, read-only
 * views, and native (arena/mmap) segments — while taking the zero-reflection {@code arraycopy}
 * fast path for heap inputs.
 */
final class CborSegmentsTest {

  private static byte[] bytes(MemorySegment s) {
    return s.toArray(ValueLayout.JAVA_BYTE);
  }

  @Test
  void heapWholeArrayMatchesToArray() {
    byte[] arr = new byte[256];
    new Random(1).nextBytes(arr);
    MemorySegment seg = MemorySegment.ofArray(arr);
    assertArrayEquals(bytes(seg), CborSegments.bytes(seg));
  }

  @Test
  void heapSlicesAtEveryOffsetMatchToArray() {
    Random rnd = new Random(2);
    byte[] arr = new byte[1024];
    rnd.nextBytes(arr);
    MemorySegment base = MemorySegment.ofArray(arr);
    // Offsets/lengths straddling the profile-noted 31/32/64 boundaries and the tail.
    int[] offsets = {0, 1, 7, 31, 32, 33, 63, 64, 100, 511, 512, 1000};
    int[] lengths = {0, 1, 31, 32, 33, 64, 128, 256, 512};
    for (int off : offsets) {
      for (int len : lengths) {
        if (off + len > arr.length) {
          continue;
        }
        MemorySegment slice = base.asSlice(off, len);
        assertArrayEquals(bytes(slice), CborSegments.bytes(slice), "slice [" + off + ", " + len + ")");
      }
    }
  }

  @Test
  void emptySegmentsProduceEmptyArrays() {
    assertArrayEquals(new byte[0], CborSegments.bytes(MemorySegment.ofArray(new byte[0])));
    assertArrayEquals(
        new byte[0], CborSegments.bytes(MemorySegment.ofArray(new byte[8]).asSlice(3, 0)));
    try (Arena arena = Arena.ofConfined()) {
      assertArrayEquals(new byte[0], CborSegments.bytes(arena.allocate(0)));
    }
  }

  @Test
  void closedZeroLengthNativeSegmentThrows() {
    MemorySegment closed;
    try (Arena arena = Arena.ofConfined()) {
      closed = arena.allocate(0);
    }
    assertThrows(
        IllegalStateException.class,
        () -> CborSegments.bytes(closed),
        "a closed zero-length native segment must not silently decode as empty");
  }

  @Test
  void readOnlyHeapViewMatchesToArray() {
    byte[] arr = new byte[128];
    new Random(3).nextBytes(arr);
    MemorySegment ro = MemorySegment.ofArray(arr).asReadOnly();
    MemorySegment roSlice = ro.asSlice(17, 100);
    assertArrayEquals(bytes(roSlice), CborSegments.bytes(roSlice));
  }

  @Test
  void nativeSegmentsMatchToArray() {
    byte[] arr = new byte[1000];
    new Random(4).nextBytes(arr);
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment nativeSeg = arena.allocate(1000);
      MemorySegment.copy(arr, 0, nativeSeg, ValueLayout.JAVA_BYTE, 0, arr.length);
      assertArrayEquals(bytes(nativeSeg), CborSegments.bytes(nativeSeg));
      assertArrayEquals(
          bytes(nativeSeg.asSlice(31, 900)), CborSegments.bytes(nativeSeg.asSlice(31, 900)));
    }
  }

  @Test
  void resultIsAFreshCopy() {
    byte[] arr = {1, 2, 3, 4};
    MemorySegment seg = MemorySegment.ofArray(arr);
    byte[] out = CborSegments.bytes(seg);
    assertNotSame(arr, out);
    assertArrayEquals(arr, out);
    out[0] = 9;
    assertEquals(1, arr[0], "mutating the copy must not alias the source");
  }

  /**
   * Microbenchmark (informational only — no time assertions): the heap fast path against the
   * {@code toArray} baseline it replaces, at the from-genesis txid-slice size (~850 B).
   */
  @Test
  void benchmarkHeapSliceAgainstToArray() {
    byte[] arr = new byte[2048];
    new Random(5).nextBytes(arr);
    MemorySegment slice = MemorySegment.ofArray(arr).asSlice(37, 850);
    for (int i = 0; i < 20_000; i++) {
      CborSegments.bytes(slice);
      bytes(slice);
    }
    int iters = 100_000;
    long t0 = System.nanoTime();
    for (int i = 0; i < iters; i++) {
      CborSegments.bytes(slice);
    }
    long fast = System.nanoTime() - t0;
    t0 = System.nanoTime();
    for (int i = 0; i < iters; i++) {
      bytes(slice);
    }
    long baseline = System.nanoTime() - t0;
    System.out.printf(
        "[CborSegments.bytes] 850B heap slice: fast-path=%.1f ns/op  toArray=%.1f ns/op  speedup=%.2fx%n",
        fast / (double) iters, baseline / (double) iters, baseline / (double) fast);
  }
}
