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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T86 (S2-R6-C1) — a wide {@code I} data atom must use the Plutus chunked bignum profile so the
 * program it parses into survives flat-encode → flat-decode validation. {@code 2^512} has a 65-byte
 * magnitude: the definite single-limb form the old wide arm emitted fails flat-decode validation
 * ({@code "data: ByteString exceeds 64 bytes"}), so bean's own producer output was not
 * re-admissible by bean's decoder.
 */
final class Regression_r6_wide_data_integer_flat_roundtrip {

  @Test
  void a512BitDataIntegerSurvivesParseFlatEncodeFlatDecode() {
    BigInteger wide = BigInteger.ONE.shiftLeft(512);
    UplcAst.Program parsed = UplcParser.parse("(program 1.0.0 (con data (I " + wide + ")))");

    byte[] flat = UplcFlatEncoder.encode(parsed);
    UplcAst.Program decoded = UplcFlatDecoder.decode(flat);

    UplcAst.Const.DataValue data = dataOf(decoded);
    UplcAst.Const back = BuiltinData.unIData(List.of(data));
    assertEquals(
        wide,
        ((UplcAst.Const.IntegerValue) back).value(),
        "the round-tripped Data still carries 2^512");
    assertArrayEquals(
        Builtins.encodeCborInteger(wide),
        data.cbor(),
        "the Data uses the chunked bignum profile, not a definite 65-byte limb");
  }

  private static UplcAst.Const.DataValue dataOf(UplcAst.Program program) {
    UplcAst.Term.Constant constant =
        assertInstanceOf(UplcAst.Term.Constant.class, program.term(), "a con data term");
    return assertInstanceOf(UplcAst.Const.DataValue.class, constant.value(), "a Data constant");
  }
}
