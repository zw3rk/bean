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
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * DRY-13: {@link BuiltinCbor}'s BigInteger encoder is byte-equivalent to the ledger codec's {@link
 * CborWriter#writeInteger} inside ±2^64 (uint/nint with minimal heads); beyond that the profiles
 * diverge by design — the Plutus chunked profile (tag 2/3 + definite magnitude up to 64 bytes, else
 * an indefinite string of 64-byte chunks, Note [Evading the 64-byte limit]) vs the ledger's single
 * definite bignum string. The plutus conformance corpus does NOT pin this slice (0 serialiseData
 * cases, 1 iData case), so this differential is the equivalence proof — exercised across every
 * width threshold where the implementations could diverge, plus a large seeded-random sweep.
 */
final class BuiltinCborCrossCodecTest {

  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
  private static final BigInteger WORD64_MIN = WORD64_MAX.negate().subtract(BigInteger.ONE);

  /** Whether {@code n} takes an ordinary uint/nint head (the range the two profiles share). */
  private static boolean inHeadRange(BigInteger n) {
    return n.compareTo(WORD64_MIN) >= 0 && n.compareTo(WORD64_MAX) <= 0;
  }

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
      if (inHeadRange(n)) {
        assertArrayEquals(
            Builtins.encodeCborInteger(n),
            new CborWriter().writeInteger(n).toByteArray(),
            "codec divergence at " + n);
      } else {
        assertArrayEquals(
            chunkedBignum(n), Builtins.encodeCborInteger(n), "chunked-profile divergence at " + n);
      }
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
      if (inHeadRange(n)) {
        assertArrayEquals(
            Builtins.encodeCborInteger(n),
            new CborWriter().writeInteger(n).toByteArray(),
            "codec divergence at bits=" + bits + " n=" + n);
      } else {
        assertArrayEquals(
            chunkedBignum(n),
            Builtins.encodeCborInteger(n),
            "chunked-profile divergence at bits=" + bits + " n=" + n);
      }
    }
  }

  /**
   * The Plutus chunked bignum expectation: tag 2/3 over the unsigned magnitude as one definite
   * string up to 64 bytes, else an indefinite string of 64-byte chunks.
   */
  private static byte[] chunkedBignum(BigInteger n) {
    boolean negative = n.signum() < 0;
    byte[] twos = (negative ? n.not() : n).toByteArray();
    byte[] mag = twos[0] == 0 ? Arrays.copyOfRange(twos, 1, twos.length) : twos;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(negative ? 0xC3 : 0xC2);
    if (mag.length <= 64) {
      writeBytesChunk(out, mag, 0, mag.length);
    } else {
      out.write(0x5F);
      for (int o = 0; o < mag.length; o += 64) {
        int cl = Math.min(64, mag.length - o);
        writeBytesChunk(out, mag, o, cl);
      }
      out.write(0xFF);
    }
    return out.toByteArray();
  }

  private static void writeBytesChunk(ByteArrayOutputStream out, byte[] mag, int off, int len) {
    if (len < 24) {
      out.write(0x40 | len);
    } else {
      out.write(0x58);
      out.write(len);
    }
    out.write(mag, off, len);
  }

  /**
   * AD173: a tag-102 Constr index outside Word64 is upstream's {@code CBOR.encodeInteger}: tag 2/3
   * over ONE definite magnitude string, however long (Data.hs:151-160), on the eager encoder as on
   * the canonical one. A 65-byte magnitude (2^512) is the first width the chunked profile differs.
   */
  @Test
  void ad173_wideConstrIndexIsADefiniteBignum() {
    byte[] mag = new byte[65];
    mag[0] = 1; // 2^512
    byte[] expected = new byte[3 + 1 + 2 + 65 + 1];
    int p = 0;
    expected[p++] = (byte) 0xD8;
    expected[p++] = 102;
    expected[p++] = (byte) 0x82;
    expected[p++] = (byte) 0xC2;
    expected[p++] = 0x58; // definite byte string, one-byte length
    expected[p++] = 65;
    System.arraycopy(mag, 0, expected, p, 65);
    p += 65;
    expected[p] = (byte) 0x80; // no fields
    BigInteger index = BigInteger.ONE.shiftLeft(512);
    var noFields = new UplcAst.Const.ProtoList(List.of());
    assertArrayEquals(expected, BuiltinCbor.encodeCborConstr(index, noFields));
    // (+) the narrow arm is unchanged: 2^64 - 1 is an ordinary head, a 64-byte magnitude one string.
    assertArrayEquals(
        new byte[] {(byte) 0xD8, 102, (byte) 0x82, 0x1B, -1, -1, -1, -1, -1, -1, -1, -1, (byte) 0x80},
        BuiltinCbor.encodeCborConstr(WORD64_MAX, noFields));
    // (-) the Integer profile (iData) keeps chunking the same value: the two profiles differ.
    byte[] asInteger = BuiltinCbor.encodeCborInteger(index);
    assertArrayEquals(
        Arrays.copyOfRange(expected, 3, expected.length - 1),
        BuiltinCbor.encodeConstrIndex(index));
    org.junit.jupiter.api.Assertions.assertFalse(
        Arrays.equals(asInteger, BuiltinCbor.encodeConstrIndex(index)));
  }
}
