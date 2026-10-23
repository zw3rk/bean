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

import java.math.BigInteger;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Regression PLT5-3: {@code valueData} must reject a {@code Value} whose total entry count exceeds
 * upstream {@code valueDataMaxSize = 40_000} ({@code PlutusCore/Value.hs:585-598}).
 *
 * <p>Bean previously built the nested {@code MapData} unconditionally, succeeding where the Haskell
 * CEK machine fails with {@code EvaluationFailure} (a Phase-2 consensus split).
 */
class Regression_plt5_3_value_data_max_size {

  private static UplcAst.Const.ValueValue valueWithTokens(int tokenCount) {
    SortedMap<String, BigInteger> inner = new TreeMap<>();
    for (int i = 0; i < tokenCount; i++) {
      inner.put(String.format("%08x", i), BigInteger.ONE);
    }
    SortedMap<String, SortedMap<String, BigInteger>> assets = new TreeMap<>();
    assets.put("00", inner);
    return new UplcAst.Const.ValueValue(assets);
  }

  private static UplcAst.Const evalValueData(UplcAst.Const.ValueValue v) {
    return Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.VALUE_DATA, List.of(v));
  }

  /** 40,001 token entries must abort (adversarial: bean previously succeeded). */
  @Test
  void overLimitValueDataThrows() {
    CekMachine.CekException thrown =
        assertThrows(
            CekMachine.CekException.class,
            () -> evalValueData(valueWithTokens(40_001)),
            "valueData over 40,000 entries must fail");
    assertTrue(
        thrown.getMessage().contains("total size exceeds 40000"),
        () -> "unexpected message: " + thrown.getMessage());
  }

  /** Entries spread across policies count toward the same total (adversarial). */
  @Test
  void overLimitAcrossPoliciesThrows() {
    SortedMap<String, SortedMap<String, BigInteger>> assets = new TreeMap<>();
    for (int p = 0; p < 2; p++) {
      SortedMap<String, BigInteger> inner = new TreeMap<>();
      for (int i = 0; i < 20_001; i++) {
        inner.put(String.format("%08x", i), BigInteger.ONE);
      }
      assets.put(String.format("%04x", p), inner);
    }
    assertThrows(
        CekMachine.CekException.class,
        () -> evalValueData(new UplcAst.Const.ValueValue(assets)),
        "40,002 entries across two policies must fail");
  }

  /** Exactly 40,000 entries is accepted (control: boundary stays green). */
  @Test
  void atLimitValueDataSucceeds() {
    UplcAst.Const result = evalValueData(valueWithTokens(40_000));
    assertTrue(result instanceof UplcAst.Const.DataValue);
  }

  /** A small value encodes and round-trips (control: unchanged behaviour). */
  @Test
  void smallValueDataSucceeds() {
    UplcAst.Const.ValueValue v = valueWithTokens(2);
    UplcAst.Const result = evalValueData(v);
    assertTrue(result instanceof UplcAst.Const.DataValue);
    UplcAst.Const back =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_VALUE_DATA, List.of(result));
    assertEquals(v, back);
  }
}
