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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * C23: the tag-102 {@code [index, fields]} wrapper is read with {@code CBOR.decodeListLenOrIndef}:
 * any definite width holding length 2, or the indefinite form closed by a break right after the
 * fields. Upstream {@code decodeConstrExtended}: plutus {@code
 * plutus-core/plutus-core/src/PlutusCore/Data.hs:288-306} (the ledger trees at a8202cd7f3 and
 * conway-1.22.1.0 carry no plutus-core source). {@code PlutusDataValidator} already accepts these
 * forms; the evaluation-time decoders must too.
 */
final class Regression_b012_c23_tag102_wrapper_header {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  private static final String CANON = "d866 82 01 80"; // Constr 1 []

  private static BigInteger index(String h) {
    var pair = BuiltinCbor.decodeCborConstr(hex(h));
    return ((UplcAst.Const.IntegerValue) pair.fst()).value();
  }

  @Test
  void aWideDefiniteWrapperDecodes() {
    assertEquals(BigInteger.ONE, index("d866 9802 01 80"));
    assertEquals(BigInteger.ONE, index("d866 990002 01 80"));
    assertEquals(BigInteger.ONE, index("d866 9a00000002 01 80"));
    assertEquals(BigInteger.ONE, index("d866 9b0000000000000002 01 80"));
  }

  @Test
  void anIndefiniteWrapperDecodes() {
    assertEquals(BigInteger.ONE, index("d866 9f 01 80 ff"));
    var fields =
        (UplcAst.Const.ProtoList) BuiltinCbor.decodeCborConstr(hex("d866 9f 01 82 0102 ff")).snd();
    assertEquals(2, fields.elements().size());
  }

  @Test
  void aWrapperOfTheWrongLengthOrWithoutItsBreakIsStillRejected() {
    assertThrows(IllegalArgumentException.class, () -> index("d866 83 01 80 00"));
    assertThrows(IllegalArgumentException.class, () -> index("d866 9803 01 80 00"));
    assertThrows(IllegalArgumentException.class, () -> index("d866 9f 01 80")); // no break
    assertThrows(IllegalArgumentException.class, () -> index("d866 9f 01 80 00 ff")); // 3 items
    assertEquals(BigInteger.ONE, index("d866 82 01 80"));
  }

  @Test
  void equalsDataDataSizeAndSerialiseSeeTheSameDataWhateverTheWrapperForm() {
    byte[] canon = hex(CANON);
    for (String form : new String[] {"d866 9802 01 80", "d866 9f 01 80 ff"}) {
      byte[] wide = hex(form);
      assertTrue(BuiltinCbor.dataEqualsOnePass(canon, wide), form);
      assertTrue(BuiltinCbor.dataEqualsOnePass(wide, canon), form);
      assertEquals(BuiltinCbor.dataSizeOnePass(canon), BuiltinCbor.dataSizeOnePass(wide), form);
      assertArrayEquals(BuiltinCbor.canonicalizeData(canon), BuiltinCbor.canonicalizeData(wide));
    }
  }

  @Test
  void aWrapperNestedInAListLeavesTheCursorAfterItsBreak() {
    // [Constr 1 [] (indefinite wrapper), 7] vs the canonical spelling: the break must be consumed
    // so the second element is read from the right place.
    byte[] a = hex("82 d866 9f 01 80 ff 07");
    byte[] b = hex("82 d866 82 01 80 07");
    assertTrue(BuiltinCbor.dataEqualsOnePass(a, b));
    assertEquals(BuiltinCbor.dataSizeOnePass(b), BuiltinCbor.dataSizeOnePass(a));
    assertFalse(BuiltinCbor.dataEqualsOnePass(a, hex("82 d866 82 01 80 08")));
    assertThrows(
        RuntimeException.class, () -> BuiltinCbor.dataSizeOnePass(hex("82 d866 9f 01 80 07")));
  }
}
