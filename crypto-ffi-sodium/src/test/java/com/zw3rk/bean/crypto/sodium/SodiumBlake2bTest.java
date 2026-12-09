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
package com.zw3rk.bean.crypto.sodium;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * The libsodium Blake2b backend must be <b>byte-identical</b> to BouncyCastle for every output
 * length Cardano uses — a consensus invariant (it backs block/header/tx ids and key/script hashes),
 * not just a perf swap. Cross-checked over many input sizes incl. empty and multi-block.
 */
final class SodiumBlake2bTest {

  private static final Blake2b.Backend SODIUM = new SodiumBlake2b();

  @Test
  void byteIdenticalToBouncyCastleAcrossSizesAndLengths() {
    Random rnd = new Random(7);
    int[] bitsSet = {128, 224, 256, 512};
    int[] lengths = {0, 1, 31, 32, 63, 64, 127, 128, 129, 255, 1000, 4096, 100_000};
    for (int len : lengths) {
      byte[] data = new byte[len];
      rnd.nextBytes(data);
      for (int bits : bitsSet) {
        assertArrayEquals(
            Blake2b.BOUNCY_CASTLE.hash(data, bits),
            SODIUM.hash(data, bits),
            "Blake2b-" + bits + " of " + len + " bytes must match BouncyCastle");
      }
    }
  }

  @Test
  void reusesPerThreadBuffersAcrossManyCalls() {
    // exercise the growable input buffer + repeated calls (catches scratch-reuse bugs)
    Random rnd = new Random(11);
    for (int i = 0; i < 2000; i++) {
      byte[] data = new byte[rnd.nextInt(3000)];
      rnd.nextBytes(data);
      assertArrayEquals(Blake2b.BOUNCY_CASTLE.hash(data, 256), SODIUM.hash(data, 256));
    }
  }

  @Test
  void offsetRangesMatchBouncyCastle() {
    Random rnd = new Random(13);
    int[] bitsSet = {128, 160, 224, 256, 512};
    byte[] buf = new byte[4096];
    rnd.nextBytes(buf);
    int[][] ranges = {
      {0, 0}, {0, 1}, {0, 31}, {1, 31}, {0, 32}, {1, 32}, {17, 64}, {37, 850}, {100, 1024},
      {4000, 96},
    };
    for (int[] r : ranges) {
      byte[] expected = Arrays.copyOfRange(buf, r[0], r[0] + r[1]);
      for (int bits : bitsSet) {
        assertArrayEquals(
            Blake2b.BOUNCY_CASTLE.hash(expected, bits),
            SODIUM.hash(buf, r[0], r[1], bits),
            "Blake2b-" + bits + " range [" + r[0] + ", +" + r[1] + ") must match BouncyCastle");
      }
    }
  }

  @Test
  void offsetRangesRejectOutOfBounds() {
    byte[] buf = new byte[16];
    assertThrows(IndexOutOfBoundsException.class, () -> SODIUM.hash(buf, -1, 4, 256));
    assertThrows(IndexOutOfBoundsException.class, () -> SODIUM.hash(buf, 0, 17, 256));
    assertThrows(IndexOutOfBoundsException.class, () -> SODIUM.hash(buf, 15, 2, 224));
  }

  @Test
  void segmentsMatchBouncyCastleAcrossKinds() {
    Random rnd = new Random(17);
    int[] bitsSet = {128, 160, 224, 256, 512};
    int[] lengths = {0, 1, 31, 32, 33, 64, 128, 1000, 65_536};
    try (Arena arena = Arena.ofConfined()) {
      for (int len : lengths) {
        byte[] data = new byte[len];
        rnd.nextBytes(data);
        MemorySegment heap = MemorySegment.ofArray(data);
        MemorySegment nativeSeg = arena.allocate(Math.max(1, len));
        MemorySegment.copy(data, 0, nativeSeg, ValueLayout.JAVA_BYTE, 0, len);
        for (int bits : bitsSet) {
          byte[] expected = Blake2b.BOUNCY_CASTLE.hash(data, bits);
          assertArrayEquals(expected, SODIUM.hash(heap, bits), "heap, " + bits + "-bit, len=" + len);
          assertArrayEquals(
              expected, SODIUM.hash(nativeSeg.asSlice(0, len), bits),
              "native, " + bits + "-bit, len=" + len);
        }
        if (len >= 900) {
          // An offset slice — the txid shape: a verbatim item inside a larger buffer.
          byte[] sliceExpected =
              Blake2b.BOUNCY_CASTLE.hash(Arrays.copyOfRange(data, 37, 887), 256);
          assertArrayEquals(
              sliceExpected, SODIUM.hash(heap.asSlice(37, 850), 256), "heap slice");
          assertArrayEquals(
              sliceExpected, SODIUM.hash(nativeSeg.asSlice(37, 850), 256), "native slice");
          assertArrayEquals(
              sliceExpected, SODIUM.hash(data, 37, 850, 256), "byte[] range");
        }
      }
    }
  }

  @Test
  void largeInputsMatchBouncyCastleOnTheNonCriticalPath() {
    // Above CRITICAL_MAX_INPUT (64 KiB) finish() uses the standard downcall handle so the thread
    // stays preemptible at GC safepoints; the digest must be identical either way. Covers a heap
    // byte[], a heap range, and a native segment (the mmap-slice shape).
    Random rnd = new Random(29);
    int[] bitsSet = {128, 256, 512};
    int[] lengths = {(int) SodiumBlake2b.CRITICAL_MAX_INPUT, 65_537, 131_072};
    try (Arena arena = Arena.ofConfined()) {
      for (int len : lengths) {
        byte[] data = new byte[len];
        rnd.nextBytes(data);
        MemorySegment nativeSeg = arena.allocate(len);
        MemorySegment.copy(data, 0, nativeSeg, ValueLayout.JAVA_BYTE, 0, len);
        for (int bits : bitsSet) {
          byte[] expected = Blake2b.BOUNCY_CASTLE.hash(data, bits);
          assertArrayEquals(
              expected, SODIUM.hash(data, bits), "heap, " + bits + "-bit, len=" + len);
          assertArrayEquals(
              expected,
              SODIUM.hash(nativeSeg.asSlice(0, len), bits),
              "native, " + bits + "-bit, len=" + len);
          assertArrayEquals(
              expected,
              SODIUM.hash(data, 0, len, bits),
              "range, " + bits + "-bit, len=" + len);
        }
      }
    }
  }

  @Test
  void concurrentHashingMatchesBouncyCastle() throws Exception {
    Random rnd = new Random(19);
    List<byte[]> inputs = new ArrayList<>();
    for (int i = 0; i < 64; i++) {
      byte[] data = new byte[rnd.nextInt(2000)];
      rnd.nextBytes(data);
      inputs.add(data);
    }
    List<byte[]> expected = new ArrayList<>();
    for (byte[] in : inputs) {
      expected.add(Blake2b.BOUNCY_CASTLE.hash(in, 256));
    }
    // Platform threads share nothing but the immutable downcall handle: per-thread scratch must
    // not leak across threads.
    try (var pool = Executors.newFixedThreadPool(8)) {
      List<Future<byte[]>> futures = new ArrayList<>();
      for (int round = 0; round < 4; round++) {
        for (byte[] in : inputs) {
          futures.add(pool.submit(() -> SODIUM.hash(in, 256)));
        }
      }
      for (int i = 0; i < futures.size(); i++) {
        assertArrayEquals(expected.get(i % inputs.size()), futures.get(i).get());
      }
    }
    // Virtual threads take the fresh-arena path: same digest, no shared scratch.
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<byte[]>> futures = new ArrayList<>();
      for (byte[] in : inputs) {
        futures.add(pool.submit(() -> SODIUM.hash(in, 224)));
      }
      for (int i = 0; i < futures.size(); i++) {
        assertArrayEquals(Blake2b.BOUNCY_CASTLE.hash(inputs.get(i), 224), futures.get(i).get());
      }
    }
  }

  @Test
  void virtualThreadSliceAndSegmentPathsMatch() throws Exception {
    byte[] buf = new byte[1000];
    new Random(23).nextBytes(buf);
    Callable<byte[]> sliceHash =
        () -> {
          assertArrayEquals(
              Blake2b.BOUNCY_CASTLE.hash(Arrays.copyOfRange(buf, 37, 887), 256),
              SODIUM.hash(buf, 37, 850, 256));
          try (Arena arena = Arena.ofConfined()) {
            MemorySegment nativeSeg = arena.allocate(1000);
            MemorySegment.copy(buf, 0, nativeSeg, ValueLayout.JAVA_BYTE, 0, buf.length);
            assertArrayEquals(
                Blake2b.BOUNCY_CASTLE.hash(Arrays.copyOfRange(buf, 37, 887), 224),
                SODIUM.hash(nativeSeg.asSlice(37, 850), 224));
          }
          return SODIUM.hash(MemorySegment.ofArray(buf).asSlice(0, 64), 256);
        };
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<byte[]> f = pool.submit(sliceHash);
      assertArrayEquals(
          Blake2b.BOUNCY_CASTLE.hash(Arrays.copyOfRange(buf, 0, 64), 256), f.get());
    }
  }
}
