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
 * Regression HC9 (valueData arm): upstream {@code valueData} fails only when the {@code Value}'s
 * total entry count exceeds {@code valueDataMaxSize = 40_000} ({@code PlutusCore/Value.hs}, plutus
 * 252301cbb7:452-465); the encoded {@code Data} has no byte bound. A {@code Value} of 40,000
 * distinct 32-byte (currency, token) pairs with 16-byte quantities encodes to about 3.4 MiB, so the
 * 2 MiB container backstop bean also applied here refused a {@code valueData} upstream always runs.
 * The {@code Value} is already resident at a larger size than its encoding, so that check bounded
 * nothing.
 *
 * <p>(-) fails before the fix (CekException "mapData: encoded Data exceeds 2097152 bytes"); (+)
 * holds on both.
 */
final class Regression_hc9_value_data_no_encoded_size_cap {

  private static final BigInteger QUANTITY = BigInteger.ONE.shiftLeft(126);

  /** 40,000 single-token policies, every key a distinct 32-byte hex string. */
  private static UplcAst.Const.ValueValue widestValue(int policies) {
    SortedMap<String, SortedMap<String, BigInteger>> assets = new TreeMap<>();
    for (int p = 0; p < policies; p++) {
      SortedMap<String, BigInteger> inner = new TreeMap<>();
      inner.put(String.format("%064x", p + 1), QUANTITY);
      assets.put(String.format("%064x", p), inner);
    }
    return new UplcAst.Const.ValueValue(assets);
  }

  private static UplcAst.Const valueData(UplcAst.Const.ValueValue v) {
    return Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.VALUE_DATA, List.of(v));
  }

  /** (-) An at-limit Value whose encoding exceeds 2 MiB is encoded and round-trips. */
  @Test
  void atLimitValueEncodingAboveTwoMibSucceeds() {
    UplcAst.Const.ValueValue v = widestValue(40_000);
    UplcAst.Const result = valueData(v);
    assertTrue(result instanceof UplcAst.Const.DataValue);
    int encoded = ((UplcAst.Const.DataValue) result).cbor().length;
    assertTrue(
        encoded > 2 * 1024 * 1024, () -> "the vector must exceed the old 2 MiB cap: " + encoded);
    UplcAst.Const back =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_VALUE_DATA, List.of(result));
    assertEquals(v, back);
  }

  /** (+) The upstream entry-count limit still rejects 40,001 entries of the same shape. */
  @Test
  void overEntryLimitStillFails() {
    CekMachine.CekException thrown =
        assertThrows(CekMachine.CekException.class, () -> valueData(widestValue(40_001)));
    assertTrue(
        thrown.getMessage().contains("total size exceeds 40000"),
        () -> "unexpected message: " + thrown.getMessage());
  }
}
