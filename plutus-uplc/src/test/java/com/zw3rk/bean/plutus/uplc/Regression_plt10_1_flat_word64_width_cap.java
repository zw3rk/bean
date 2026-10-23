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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * PLT10-1: a flat {@code Word64} (the Constr tag) is exactly ten chunks wide — upstream's {@code
 * dWord64} ({@code PlutusCore/Flat/Decoder/Strict.hs:165-184,227-239}: nine {@code wordStep}s and a
 * {@code lastStep 63}).
 *
 * <p>bean read the tag with the unbounded {@code readNatural} and kept it when its value fit 64
 * bits: an 11-chunk tag (ten {@code more} bits and a final zero chunk — value 0, so the magnitude
 * check passed) decoded, while the reference stops after the tenth chunk and refuses the script.
 */
final class Regression_plt10_1_flat_word64_width_cap {

  /** Minimal MSB-first flat bit writer matching {@code FlatReader.readBit}. */
  private static final class W {
    final List<Byte> out = new ArrayList<>();
    int cur, n;

    void bit(int b) {
      cur = (cur << 1) | (b & 1);
      if (++n == 8) {
        out.add((byte) cur);
        cur = 0;
        n = 0;
      }
    }

    void bits(int v, int k) {
      for (int i = k - 1; i >= 0; i--) bit((v >> i) & 1);
    }

    void natural(long v) {
      do {
        long chunk = v & 0x7f;
        v >>>= 7;
        bit(v != 0 ? 1 : 0);
        bits((int) chunk, 7);
      } while (v != 0);
    }

    void filler() {
      while (n != 7) bit(0);
      bit(1);
    }

    byte[] done() {
      if (n > 0) {
        cur <<= (8 - n);
        out.add((byte) cur);
      }
      byte[] a = new byte[out.size()];
      for (int i = 0; i < a.length; i++) a[i] = out.get(i);
      return a;
    }
  }

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) An 11-chunk zero tag is refused: the reference never reads past the tenth chunk. */
  @Test
  void anElevenChunkZeroTagIsRefused() {
    byte[] program = constrWithTagChunks(new int[11]);
    assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(program));
  }

  /** (−) A tenth chunk past 1 is refused: it does not fit the top bit. */
  @Test
  void aTenthChunkPastOneIsRefused() {
    int[] chunks = new int[10];
    chunks[9] = 2;
    assertThrows(
        IllegalArgumentException.class, () -> UplcFlatDecoder.decode(constrWithTagChunks(chunks)));
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A ten-chunk zero tag decodes to tag 0: non-minimal width, same value. */
  @Test
  void aTenChunkZeroTagDecodesToZero() {
    assertEquals(BigInteger.ZERO, constrTag(constrWithTagChunks(new int[10])));
  }

  /** (+) Ten chunks of {@code 0x7f} with a final 1 decode to {@code 2^64 - 1}. */
  @Test
  void theLargestWord64Decodes() {
    int[] chunks = new int[10];
    for (int i = 0; i < 9; i++) chunks[i] = 0x7f;
    chunks[9] = 1;
    assertEquals(
        BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE),
        constrTag(constrWithTagChunks(chunks)));
  }

  /** (+) A one-chunk tag still decodes: the short form is untouched. */
  @Test
  void aOneChunkTagDecodes() {
    W w = header();
    w.bit(0);
    w.bits(7, 7);
    w.bit(0); // no fields
    w.filler();
    assertEquals(BigInteger.valueOf(7), constrTag(w.done()));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /**
   * A version-1.1.0 program whose whole term is {@code constr tag []}, with the tag written as
   * {@code chunks} raw 7-bit groups ({@code more} set on every group but the last).
   */
  private static byte[] constrWithTagChunks(int[] chunks) {
    W w = header();
    for (int i = 0; i < chunks.length; i++) {
      w.bit(i < chunks.length - 1 ? 1 : 0);
      w.bits(chunks[i], 7);
    }
    w.bit(0); // no fields
    w.filler();
    return w.done();
  }

  private static W header() {
    W w = new W();
    w.natural(1);
    w.natural(1);
    w.natural(0);
    w.bits(8, 4); // CONSTR
    return w;
  }

  private static BigInteger constrTag(byte[] program) {
    UplcAst.Program decoded = UplcFlatDecoder.decode(program);
    UplcAst.Term.Constr constr =
        assertInstanceOf(UplcAst.Term.Constr.class, decoded.term(), "a constr term");
    assertEquals(0, constr.fields().size(), "no fields");
    return constr.tag();
  }
}
