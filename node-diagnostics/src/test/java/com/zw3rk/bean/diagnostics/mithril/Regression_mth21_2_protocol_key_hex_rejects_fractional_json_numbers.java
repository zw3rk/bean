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
package com.zw3rk.bean.diagnostics.mithril;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * MTH21-2 (node-diagnostics half): {@code MithrilCertificateChain.decodeProtocolKeyHex} must reject
 * fractional JSON numbers ({@code 5.9}, parsed as {@link java.math.BigDecimal}) and non-numeric
 * elements ({@code "5"}) with {@link IllegalArgumentException} instead of silently truncating via
 * {@code intValue()} or throwing {@link ClassCastException}.
 */
final class Regression_mth21_2_protocol_key_hex_rejects_fractional_json_numbers {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] expectedBytes() {
    byte[] expected = new byte[32];
    for (int i = 0; i < expected.length; i++) {
      expected[i] = (byte) i;
    }
    return expected;
  }

  /** Hex-encode the ASCII of a JSON array: the "json-hex" protocol-key codec. */
  private static String jsonHex(String jsonArray) {
    return HEX.formatHex(jsonArray.getBytes(StandardCharsets.US_ASCII));
  }

  /** A 32-element JSON array {@code [first,1,2,...,31]}. */
  private static String arrayWithFirst(String first) {
    StringBuilder sb = new StringBuilder("[");
    sb.append(first);
    for (int i = 1; i < 32; i++) {
      sb.append(',').append(i);
    }
    return sb.append(']').toString();
  }

  /** (-) A fractional element must not silently truncate to its integer part. */
  @Test
  void fractionalJsonNumberIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilCertificateChain.decodeProtocolKeyHex(jsonHex(arrayWithFirst("5.9")), 32));
  }

  /** (-) A string element must raise IllegalArgumentException, not ClassCastException. */
  @Test
  void stringJsonElementIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilCertificateChain.decodeProtocolKeyHex(jsonHex(arrayWithFirst("\"5\"")), 32));
  }

  /** (-) Out-of-range integral elements stay rejected. */
  @Test
  void outOfRangeJsonIntegersAreRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilCertificateChain.decodeProtocolKeyHex(jsonHex(arrayWithFirst("256")), 32));
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilCertificateChain.decodeProtocolKeyHex(jsonHex(arrayWithFirst("-1")), 32));
  }

  /** (+) Plain bytes-hex (64 hex chars) still decodes to the expected 32 bytes. */
  @Test
  void plainBytesHexStillDecodes() {
    assertArrayEquals(
        expectedBytes(),
        MithrilCertificateChain.decodeProtocolKeyHex(HEX.formatHex(expectedBytes()), 32));
  }

  /** (+) Valid integral JSON-hex {@code [0,1,...,31]} still decodes to the expected bytes. */
  @Test
  void validIntegralJsonHexStillDecodes() {
    assertArrayEquals(
        expectedBytes(),
        MithrilCertificateChain.decodeProtocolKeyHex(jsonHex(arrayWithFirst("0")), 32));
  }
}
