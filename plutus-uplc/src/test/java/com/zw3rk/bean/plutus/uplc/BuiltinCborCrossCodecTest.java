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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * DRY-13 step A: prove {@link BuiltinCbor}'s BigInteger encoder byte-equivalent to the ledger
 * codec's {@link CborWriter#writeInteger} BEFORE collapsing the former onto the latter. The two
 * were written independently (the Plutus-Data cborg-plain profile vs the ledger wire profile), but
 * for plain integers the profiles coincide: uint/nint up to ±2^64 with minimal heads, tag 2/3 +
 * minimal definite bignum magnitude beyond. The plutus conformance corpus does NOT pin this slice
 * (0 serialiseData cases, 1 iData case), so this differential is the equivalence proof — exercised
 * across every width threshold where the implementations could diverge, plus a large seeded-random
 * sweep. After the collapse this test degenerates into a golden guard of the shared encoder.
 */
final class BuiltinCborCrossCodecTest {

  private static List<BigInteger> boundaryValues() {
    List<BigInteger> vs = new ArrayList<>();
    long[] longs = {0, 1, 23, 24, 25, 255, 256, 65535, 65536, Integer.MAX_VALUE, Long.MAX_VALUE};
    for (long l : longs) {
      vs.add(BigInteger.valueOf(l));
      vs.add(BigInteger.valueOf(l).negate());
    }
    BigInteger[] bigs = {
      BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE), // 2^32-1
      BigInteger.ONE.shiftLeft(32), // 2^32
      BigInteger.ONE.shiftLeft(63).subtract(BigInteger.ONE), // 2^63-1
      BigInteger.ONE.shiftLeft(63), // 2^63 (past signed-long)
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE), // 2^64-1 (largest uint)
      BigInteger.ONE.shiftLeft(64), // 2^64 (first bignum)
      BigInteger.ONE.shiftLeft(64).add(BigInteger.ONE),
      BigInteger.ONE.shiftLeft(512).subtract(BigInteger.ONE), // 64-byte magnitude
      BigInteger.ONE.shiftLeft(512), // 65-byte magnitude
      BigInteger.ONE.shiftLeft(512).add(BigInteger.ONE),
    };
    for (BigInteger b : bigs) {
      vs.add(b);
      vs.add(b.negate());
      // nint's -1-n mapping makes -(2^64) the largest head-encoded negative: pin its neighbours.
      vs.add(b.negate().add(BigInteger.ONE));
      vs.add(b.negate().subtract(BigInteger.ONE));
    }
    return vs;
  }

  @Test
  void boundaryIntegersEncodeIdentically() {
    for (BigInteger n : boundaryValues()) {
      assertArrayEquals(
          Builtins.encodeCborInteger(n),
          new CborWriter().writeInteger(n).toByteArray(),
          "codec divergence at " + n);
    }
  }

  @Test
  void randomIntegersEncodeIdentically() {
    Random rnd = new Random(0x5EED_D0D1_3L); // fixed seed: reproducible sweep
    for (int i = 0; i < 10_000; i++) {
      int bits = 1 + rnd.nextInt(4096);
      BigInteger n = new BigInteger(bits, rnd);
      if (rnd.nextBoolean()) {
        n = n.negate();
      }
      assertArrayEquals(
          Builtins.encodeCborInteger(n),
          new CborWriter().writeInteger(n).toByteArray(),
          "codec divergence at bits=" + bits + " n=" + n);
    }
  }
}
