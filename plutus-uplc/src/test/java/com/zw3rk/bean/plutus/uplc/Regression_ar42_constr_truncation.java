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

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-42 — a truncated {@code Constr} must fail, not decode to fewer fields.
 *
 * <p>{@code decodeCborArrayElements}' loop was bounded by {@code && posRef[0] < cbor.length}, so a
 * Constr whose header promised N fields but whose bytes ran out returned however many it managed,
 * with no error. A script destructuring it then saw a short field list and evaluated to
 * <em>something</em> instead of failing — a silently wrong answer derived from truncated input,
 * which is worse than either possible resolution of the canonicity question in the same finding.
 */
final class Regression_ar42_constr_truncation {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h);
  }

  @Test
  void aConstrPromisingMoreFieldsThanItCarriesIsRejected() {
    // d879 = tag(121) "Constr 0"; 83 = array(3); then only two 1-byte integers follow.
    byte[] truncated = hex("d8798301" + "02");
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborConstr(truncated),
        "a Constr claiming three fields but carrying two must fail, not silently yield two");
  }

  @Test
  void anEightByteLengthHeaderIsAcceptedAsUpstreamAcceptsIt() {
    // d879 = tag(121); 9b + 8 length bytes = array(3) written non-canonically; then three integers.
    // Upstream's decodeData reads array headers with cborg's plain decodeListLenOrIndef (plutus
    // 252301cbb7, PlutusCore.Data) — no decodeCanonical* anywhere — so it accepts any valid width.
    // bean rejected it, which is a false-reject: refusing a script the network evaluates.
    byte[] eightByteLen = hex("d879" + "9b0000000000000003" + "010203");
    UplcAst.Const.ProtoPair decoded = BuiltinCbor.decodeCborConstr(eightByteLen);
    UplcAst.Const.ProtoList fields = (UplcAst.Const.ProtoList) decoded.snd();
    assertEquals(3, fields.elements().size(), "a non-canonical 8-byte length must still decode");
  }

  @Test
  void anUnsatisfiableEightByteLengthIsRejected() {
    // >= 2^63 wraps negative as a long, which would make the element loop run zero times and return
    // an EMPTY Constr — the silent truncation this class exists to prevent, through the back door.
    byte[] absurd = hex("d879" + "9b8000000000000000" + "01");
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborConstr(absurd),
        "an unsatisfiable length must be refused, not silently truncated to nothing");
  }

  @Test
  void aWellFormedConstrStillDecodesEveryField() {
    // The over-rejection direction: the new bound must not start refusing complete input.
    byte[] complete = hex("d879830102" + "03");
    UplcAst.Const.ProtoPair decoded = BuiltinCbor.decodeCborConstr(complete);
    UplcAst.Const.ProtoList fields = (UplcAst.Const.ProtoList) decoded.snd();
    assertEquals(3, fields.elements().size(), "a complete three-field Constr must decode all three");
  }
}
