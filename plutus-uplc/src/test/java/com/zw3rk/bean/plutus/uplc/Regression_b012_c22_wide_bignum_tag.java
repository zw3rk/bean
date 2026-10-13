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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * C22: a bignum is only the exact one-byte header {@code 0xC2}/{@code 0xC3}.
 *
 * <p>Upstream {@code PlutusCore.Data.decodeData} ({@code plutus-core/plutus-core/src/PlutusCore/
 * Data.hs:218-221, 231-232, 244-256}, the plutus tree beside the ledger pins; the ledger trees at
 * a8202cd7f3 and conway-1.22.1.0 carry no plutus-core source) dispatches on {@code peekTokenType}.
 * cborg maps only the exact bytes {@code 0xC2}/{@code 0xC3} to {@code TypeInteger}; a wide tag
 * header such as {@code 0xD8 0x02} is {@code TypeTag} and goes to {@code decodeConstr}, which fails
 * {@code "Unrecognized tag 2"}.
 */
final class Regression_b012_c22_wide_bignum_tag {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  @Test
  void aWideFormBignumTagIsRejectedByTheValidator() {
    assertThrows(
        IllegalArgumentException.class, () -> PlutusDataValidator.validate(hex("d8 02 41 00")));
    assertThrows(
        IllegalArgumentException.class, () -> PlutusDataValidator.validate(hex("d8 03 41 00")));
    assertThrows(
        IllegalArgumentException.class, () -> PlutusDataValidator.validate(hex("d9 0002 41 00")));
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("db 0000000000000003 41 00")));
  }

  @Test
  void aWideFormBignumTagDoesNotClassifyAsInteger() {
    assertThrows(RuntimeException.class, () -> BuiltinCbor.classifyData(hex("d8 02 41 aa")));
    assertThrows(
        RuntimeException.class, () -> BuiltinCbor.classifyData(hex("db 0000000000000002 41 aa")));
  }

  @Test
  void theCanonicalBignumAndWideConstrTagsStillWork() {
    assertDoesNotThrow(() -> PlutusDataValidator.validate(hex("c2 41 00")));
    assertDoesNotThrow(() -> PlutusDataValidator.validate(hex("c3 41 00")));
    assertDoesNotThrow(() -> PlutusDataValidator.validate(hex("d8 79 80")));
    assertDoesNotThrow(() -> PlutusDataValidator.validate(hex("da 00000079 80")));
    assertEquals(4, BuiltinCbor.classifyData(hex("c2 41 aa")));
    assertEquals(4, BuiltinCbor.classifyData(hex("c3 41 aa")));
    assertEquals(1, BuiltinCbor.classifyData(hex("da 00000079 80")));
  }
}
