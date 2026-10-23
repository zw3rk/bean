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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * PLT3-1 — {@code UplcFlatDecoder.decodeBuiltinIndex} accepted a non-canonical {@code tag == 127}
 * natural escape ({@code 127 + r.readNaturalLong()}) that upstream {@code plutus-core} ({@code
 * decodeBuiltin = dBEBits8 builtinTagWidth}, {@code builtinTagWidth = 7}) never reads. Worse, the
 * sum ran in signed 64-bit {@code long}: a 63-bit natural {@code N = 2^63 - 127 + k} overflowed to
 * {@code Long.MIN_VALUE + k}, bypassed the {@code wide > Integer.MAX_VALUE} guard, and narrowed to
 * a valid builtin index {@code k}. A script cardano-node rejects at Phase-1 deserialisation decoded
 * — and evaluated — here.
 *
 * <p>Oracle: upstream reads exactly 7 bits with no escape, so any 7-bit tag resolves only via
 * {@code BuiltinFunction.byIndex(tag)}.
 */
final class Regression_plt3_1_builtin_tag_no_escape {

  @Test
  void overflowEscapeResolvingToAddIntegerIsRejected() {
    // Live-probe witness: pre-fix this decoded to Program[version=1.0.0, body=Builtin[index=0]]
    // (addInteger); cardano-node rejects it at deserialisation.
    byte[] wire = HexFormat.of().parseHex("0100007ff03fffffffffffffefe1");
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(wire),
        "a tag-127 escape overflowing to builtin 0 must be rejected");
  }

  @Test
  void anyEscapeIsRejectedEvenWithoutOverflow() {
    // tag 127 + natural 0 names index 127, which no canonical 7-bit tag can denote.
    byte[] wire = escapedBuiltinScript(0L);
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(wire),
        "a non-canonical tag-127 escape must be rejected");
  }

  @Test
  void canonicalSevenBitTagsStillDecode() {
    for (int tag : new int[] {0, 51}) {
      byte[] plain =
          UplcFlatEncoder.encode(
              new UplcAst.Program(new UplcAst.Version(1, 0, 0), new UplcAst.Term.Builtin(tag)));
      UplcAst.Program prog = UplcFlatDecoder.decode(plain);
      assertTrue(prog.term() instanceof UplcAst.Term.Builtin, "body must be a builtin");
      assertEquals(tag, ((UplcAst.Term.Builtin) prog.term()).index());
    }
  }

  /** {@code (program 1.0.0 (builtin <escape ‖ natural>))} written by hand, MSB-first. */
  private static byte[] escapedBuiltinScript(long natural) {
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0); // version 1.0.0
    w.bits(7, 4); // BUILTIN term
    w.bits(127, 7); // non-canonical builtin-tag escape
    w.natural(natural);
    w.filler();
    return w.done();
  }

  /** Minimal MSB-first flat bit writer (matches FlatReader.readBit). */
  private static final class W {
    final java.util.List<Byte> out = new java.util.ArrayList<>();
    int cur;
    int n;

    void bit(int b) {
      cur = (cur << 1) | (b & 1);
      if (++n == 8) {
        out.add((byte) cur);
        cur = 0;
        n = 0;
      }
    }

    void bits(int v, int k) {
      for (int i = k - 1; i >= 0; i--) {
        bit((v >> i) & 1);
      }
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
      while (n != 7) {
        bit(0);
      }
      bit(1);
    }

    byte[] done() {
      if (n > 0) {
        cur <<= (8 - n);
        out.add((byte) cur);
      }
      byte[] a = new byte[out.size()];
      for (int i = 0; i < a.length; i++) {
        a[i] = out.get(i);
      }
      return a;
    }
  }
}
