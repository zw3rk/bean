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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression HC9 review L1: {@code unValueData}'s node path decoded a shared byte leaf at every
 * occurrence (15,000 currencies sharing one inner map whose token name is a 16 KB leaf of empty
 * chunks took ~270x the time of a canonical token name). It now reads leaves through the leaf
 * cache, so a shared leaf is decoded once. (The heavy leaf is adopted without the seam rewrite, P1,
 * to pin this path alone.)
 *
 * <p>(-) fails before the fix; the result is the same Value.
 */
final class Regression_hc9_l1_unvaluedata_shared_leaf_decoded_once {

  private static UplcAst.Const eval(UplcAst.BuiltinFunction fn, UplcAst.Const... args) {
    return Builtins.evaluateBuiltin(fn, List.of(args));
  }

  private static UplcAst.Const value(UplcAst.Const tokenName, int currencies) {
    UplcAst.Const q =
        eval(UplcAst.BuiltinFunction.I_DATA, UplcAst.Const.IntegerValue.of(BigInteger.ONE));
    UplcAst.Const inner =
        eval(
            UplcAst.BuiltinFunction.MAP_DATA,
            new UplcAst.Const.ProtoList(
                BuiltinData.PAIR_OF_DATA, List.of(new UplcAst.Const.ProtoPair(tokenName, q))));
    List<UplcAst.Const> pairs = new ArrayList<>();
    for (int i = 0; i < currencies; i++) {
      byte[] cs = new byte[28];
      cs[24] = (byte) (i >> 24);
      cs[25] = (byte) (i >> 16);
      cs[26] = (byte) (i >> 8);
      cs[27] = (byte) i;
      pairs.add(
          new UplcAst.Const.ProtoPair(
              eval(UplcAst.BuiltinFunction.B_DATA, new UplcAst.Const.ByteStringValue(cs)), inner));
    }
    return eval(
        UplcAst.BuiltinFunction.MAP_DATA,
        new UplcAst.Const.ProtoList(BuiltinData.PAIR_OF_DATA, pairs));
  }

  private static long nanos(UplcAst.Const v) {
    for (int i = 0; i < 3; i++) {
      eval(UplcAst.BuiltinFunction.UN_VALUE_DATA, v);
    }
    long t0 = System.nanoTime();
    eval(UplcAst.BuiltinFunction.UN_VALUE_DATA, v);
    return System.nanoTime() - t0;
  }

  @Test
  void aSharedHeavyTokenNameIsDecodedOnce() {
    var heavy = Regression_hc9_n1_equals_encode_bounded_by_bytes.heavyEmpty(16_000);
    var canonical =
        eval(UplcAst.BuiltinFunction.B_DATA, new UplcAst.Const.ByteStringValue(new byte[0]));
    UplcAst.Const vh = value(heavy, 15_000);
    UplcAst.Const vc = value(canonical, 15_000);
    assertTrue(
        eval(UplcAst.BuiltinFunction.UN_VALUE_DATA, vh)
            .equals(eval(UplcAst.BuiltinFunction.UN_VALUE_DATA, vc)));
    long th = nanos(vh);
    long tc = nanos(vc);
    System.out.printf(
        "L1 unValueData shared heavy token: %.1f ms (canonical %.1f ms)%n", th / 1e6, tc / 1e6);
    assertTrue(th < 10 * tc + 20_000_000L, () -> th + " ns vs " + tc + " ns");
  }
}
