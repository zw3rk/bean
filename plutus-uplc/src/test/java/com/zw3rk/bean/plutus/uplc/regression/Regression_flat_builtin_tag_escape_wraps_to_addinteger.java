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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (found while closing A-MED-26): {@code UplcFlatDecoder.decodeBuiltinIndex} narrowed
 * the escape-encoded builtin index with a truncating cast, {@code (int) (127 +
 * readNaturalLong())}, so a natural of {@code 2^32 - 127} made the sum {@code 2^32}, which
 * <b>wrapped to 0</b> and resolved {@code addInteger}. The canonical decoder cannot reach that
 * value at all: upstream reads a fixed 7-bit field ({@code decodeBuiltin = dBEBits8
 * builtinTagWidth}, {@code builtinTagWidth = 7}) with no escape, so tag 127 is simply a decode
 * failure. Bean therefore decoded — and would have evaluated — a script cardano-node rejects at
 * deserialisation.
 *
 * <p>The index must be bounded before it is narrowed. Tags that legitimately fit an {@code int}
 * keep their existing behaviour, so the non-canonical sentinel tags are still rejected by {@code
 * UplcAst.BuiltinFunction.byIndex} exactly as {@code Regression_uplc_noncanonical_builtin} pins.
 */
final class Regression_flat_builtin_tag_escape_wraps_to_addinteger {

  /** {@code (program 1.0.0 (builtin <escape ‖ natural>))} written by hand, MSB-first. */
  private static byte[] escapedBuiltinScript(long natural) {
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0); // version 1.0.0
    w.bits(7, 4); // BUILTIN term
    w.bits(127, 7); // builtin-tag escape
    w.natural(natural); // index = 127 + natural
    w.filler();
    return w.done();
  }

  @Test
  void anEscapedIndexThatWrapsToACanonicalTagIsRejected() {
    // 127 + (2^32 - 127) = 2^32; (int) 2^32 == 0 == addInteger's tag.
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(escapedBuiltinScript(4_294_967_169L)),
        "an escaped builtin index of 2^32 must not narrow to addInteger");

    // 127 + (2^32 + 51 - 127) = 2^32 + 51; (int) == 51 == serialiseData's tag.
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(escapedBuiltinScript(4_294_967_220L)),
        "an escaped builtin index of 2^32+51 must not narrow to serialiseData");
  }

  @Test
  void aGenuineCanonicalTagIsUnaffected() {
    // The bound must not disturb the ordinary 7-bit path: tag 51 encoded normally still decodes.
    byte[] plain =
        UplcFlatEncoder.encode(
            new UplcAst.Program(new UplcAst.Version(1, 0, 0), new UplcAst.Term.Builtin(51)));
    assertDoesNotThrow(() -> UplcFlatDecoder.decode(plain));
  }

  /** Minimal MSB-first flat bit writer (matches FlatReader.readBit). */
  private static final class W {
    final List<Byte> out = new ArrayList<>();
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
