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

import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Microbenchmark: the libsodium {@link SodiumBlake2b} backend against the BouncyCastle default at
 * typical Cardano input sizes (32 B key hashes through 64 KB blocks). Informational only — it
 * prints the table and asserts nothing about time, so it can never flake on a loaded CI host. The
 * numbers it reports are the evidence that the native path (critical FFM downcall, thread-local
 * reusable scratch, zero per-call {@code Arena}/malloc) is strictly faster than BouncyCastle at
 * every size.
 *
 * <p>Method: fixed-seed inputs, a warmup per (implementation, size), then short slices that rotate
 * through the arms several times per round, so a scheduling hiccup lands on all arms alike. The
 * reported speedup is the median of the per-round ratios, with the full per-round range alongside.
 * A checksum over the digests defeats dead-code elimination.
 */
final class SodiumBlake2bBenchmarkTest {

  private static final Blake2b.Backend SODIUM = new SodiumBlake2b();
  private static final Blake2b.Backend BOUNCY_CASTLE = Blake2b.BOUNCY_CASTLE;

  private static final int[] SIZES = {32, 64, 256, 1024, 4096, 65_536};

  /** A test-local standard (non-critical) downcall over identical scratch, for the A/B. */
  private static final class StandardCall {
    final MethodHandle handle;
    final MemorySegment in;
    final MemorySegment out;

    StandardCall() {
      try {
        Linker linker = Linker.nativeLinker();
        SymbolLookup sodium = SodiumLibrary.load();
        handle =
            linker.downcallHandle(
                sodium.find("crypto_generichash").orElseThrow(),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG));
      } catch (Throwable t) {
        throw new IllegalStateException(t);
      }
      Arena arena = Arena.ofAuto();
      in = arena.allocate(65_536);
      out = arena.allocate(64);
    }

    byte[] hash(byte[] data) {
      try {
        MemorySegment.copy(data, 0, in, ValueLayout.JAVA_BYTE, 0, data.length);
        int rc =
            (int)
                handle.invoke(
                    out, 32L, in.asSlice(0, data.length), (long) data.length,
                    MemorySegment.NULL, 0L);
        if (rc != 0) {
          throw new IllegalStateException("rc=" + rc);
        }
        byte[] result = new byte[32];
        MemorySegment.copy(out, ValueLayout.JAVA_BYTE, 0, result, 0, 32);
        return result;
      } catch (Throwable t) {
        throw new IllegalStateException(t);
      }
    }
  }

  @Test
  void nativeVersusBouncyCastle() {
    StandardCall standard = new StandardCall();
    Random rnd = new Random(0xBE4C4);
    System.out.println("[Blake2b] native (libsodium) vs BouncyCastle, Blake2b-256:");
    for (int size : SIZES) {
      byte[] data = new byte[size];
      rnd.nextBytes(data);
      int sliceIters = Math.max(500, 400_000 / Math.max(1, size));
      // Warmup: compile all three paths before timing.
      for (int i = 0; i < 20_000; i++) {
        BOUNCY_CASTLE.hash(data, 256);
        SODIUM.hash(data, 256);
        standard.hash(data);
      }
      int rounds = 9;
      double[] bcNs = new double[rounds];
      double[] sodiumNs = new double[rounds];
      double[] stdNs = new double[rounds];
      double[] ratios = new double[rounds];
      long checksum = 0;
      for (int round = 0; round < rounds; round++) {
        // Rotate the arm order every round so no arm is always first/last.
        int shift = round % 3;
        long[] t = new long[3];
        for (int k = 0; k < 3; k++) {
          int arm = (shift + k) % 3;
          long t0 = System.nanoTime();
          for (int i = 0; i < sliceIters; i++) {
            byte[] out =
                switch (arm) {
                  case 0 -> BOUNCY_CASTLE.hash(data, 256);
                  case 1 -> SODIUM.hash(data, 256);
                  default -> standard.hash(data);
                };
            checksum ^= out[0] ^ out[out.length - 1];
          }
          t[arm] = System.nanoTime() - t0;
        }
        bcNs[round] = t[0] / (double) sliceIters;
        sodiumNs[round] = t[1] / (double) sliceIters;
        stdNs[round] = t[2] / (double) sliceIters;
        ratios[round] = bcNs[round] / sodiumNs[round];
      }
      Arrays.sort(ratios);
      System.out.printf(
          "[Blake2b] size=%6d  BC=%.1f  sodium(critical)=%.1f  sodium(standard)=%.1f ns/op"
              + "  speedup median=%.2fx range=[%.2f..%.2f]%n",
          size, median(bcNs), median(sodiumNs), median(stdNs),
          ratios[rounds / 2], ratios[0], ratios[rounds - 1]);
      if (checksum == 0x12345678L) {
        System.out.println("[Blake2b] unreachable checksum guard");
      }
    }
  }

  private static double median(double[] v) {
    double[] c = v.clone();
    Arrays.sort(c);
    return c[c.length / 2];
  }
}
