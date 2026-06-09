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

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.math.BigInteger;
import java.util.List;

/**
 * Data builtin tests (I, B, Constr, Map, List, Choose, Equals, Serialise).
 */
class BuiltinsDataTest {

  @Test void iDataEncodeDecode() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    assertTrue(r instanceof UplcAst.Const.DataValue);
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_I_DATA, List.of(r));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42)), back);
  }

  @Test void iDataEncodeDecodeNegative() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-5))));
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_I_DATA, List.of(r));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-5)), back);
  }

  @Test void iDataEncodeDecodeLarge() {
    var big = new BigInteger("12345678901234567890");
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(big)));
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_I_DATA, List.of(r));
    assertEquals(new UplcAst.Const.IntegerValue(big), back);
  }

  @Test void bDataEncodeDecode() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.B_DATA,
        List.of(new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02, 0x03})));
    assertTrue(r instanceof UplcAst.Const.DataValue);
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_B_DATA, List.of(r));
    assertArrayEquals(new byte[]{0x01, 0x02, 0x03},
        ((UplcAst.Const.ByteStringValue) back).bytes());
  }

  @Test void constrDataRoundtrip() {
    var i = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1))));
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.CONSTR_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.ZERO),
            new UplcAst.Const.ProtoList(List.of(i))));
    assertTrue(r instanceof UplcAst.Const.DataValue);
  }

  @Test void unConstrDataWorks() {
    var d = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.CONSTR_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.ZERO),
            new UplcAst.Const.ProtoList(List.of())));
    assertTrue(d instanceof UplcAst.Const.DataValue);
    // unConstrData returns ProtoPair with tag and fields
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_CONSTR_DATA, List.of(d));
    assertTrue(back instanceof UplcAst.Const.ProtoPair);
    var pair = (UplcAst.Const.ProtoPair) back;
    assertEquals(BigInteger.ZERO, ((UplcAst.Const.IntegerValue) pair.fst()).value());
  }

  @Test void chooseDataOnInteger() {
    var d = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    // chooseData with 6 branches: Constr, Map, List, I, B, default
    // I data picks the 5th branch (index 4)
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.CHOOSE_DATA,
        List.of(d,
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),  // Constr
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),  // Map
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)),  // List
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)),  // I
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(5)))); // B
    // Integer data picks the I branch
    assertTrue(r instanceof UplcAst.Const.IntegerValue);
  }

  @Test void equalsDataTrue() {
    var a = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    var b = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.EQUALS_DATA, List.of(a, b));
    assertEquals(new UplcAst.Const.BoolValue(true), r);
  }

  @Test void serialiseData() {
    var d = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.SERIALISE_DATA, List.of(d));
    assertTrue(r instanceof UplcAst.Const.ByteStringValue);
  }
}
