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

import static org.junit.jupiter.api.Assertions.*;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class V3BuiltinsTest {

  static List<UplcAst.Const> consts(UplcAst.Const... c) { return List.of(c); }

  @Test void andByteString() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.AND_BYTE_STRING,
        consts(new UplcAst.Const.BoolValue(true), bs(0x0f, 0x30), bs(0x33)));
    assertArrayEquals(new byte[]{0x30}, ((UplcAst.Const.ByteStringValue) r).bytes());
  }

  @Test void xorByteString() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.XOR_BYTE_STRING,
        consts(new UplcAst.Const.BoolValue(true), bs(0x0f), bs(0x0a)));
    assertArrayEquals(new byte[]{0x05}, ((UplcAst.Const.ByteStringValue) r).bytes());
  }

  @Test void complementByteString() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.COMPLEMENT_BYTE_STRING,
        consts(bs(0xf0)));
    assertEquals((byte) 0x0f, ((UplcAst.Const.ByteStringValue) r).bytes()[0]);
  }

  @Test void readBit() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.READ_BIT,
        consts(bs(0x80), integer(0)));
    assertTrue(((UplcAst.Const.BoolValue) r).value());
  }

  @Test void countSetBits() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.COUNT_SET_BITS,
        consts(bs(0x03, 0x01)));
    assertEquals(BigInteger.valueOf(3), ((UplcAst.Const.IntegerValue) r).value());
  }

  @Test void findFirstSetBit() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.FIND_FIRST_SET_BIT,
        consts(bs(0x00, 0x08)));
    assertEquals(BigInteger.valueOf(12), ((UplcAst.Const.IntegerValue) r).value());
  }

  @Test void replicateByte() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.REPLICATE_BYTE,
        consts(integer(3), bs(0x42)));
    assertArrayEquals(new byte[]{0x42, 0x42, 0x42},
        ((UplcAst.Const.ByteStringValue) r).bytes());
  }

  @Test void expModInteger() {
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.EXP_MOD_INTEGER,
        consts(integer(5), integer(3), integer(13)));
    assertEquals(BigInteger.valueOf(8),
        ((UplcAst.Const.IntegerValue) r).value());
  }

  private static UplcAst.Const bs(int... bytes) {
    byte[] b = new byte[bytes.length];
    for (int i = 0; i < bytes.length; i++) b[i] = (byte) bytes[i];
    return new UplcAst.Const.ByteStringValue(b);
  }

  private static UplcAst.Const integer(long n) {
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(n));
  }
}
