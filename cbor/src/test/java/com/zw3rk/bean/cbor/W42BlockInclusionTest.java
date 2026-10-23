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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * W42 block inclusion splices the original component bytes into {@code [body, witness_set,
 * auxiliary_data / nil, is_valid]}. The expected bytes are a hand concatenation, not a second call
 * to the same writer.
 */
final class W42BlockInclusionTest {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code {0: 0}}. The reader does not type it; the splice keeps it verbatim. */
  private static final String B = "a10000";

  private static final String W = "a0";

  /** Indefinite empty map. A re-encode would be {@code a0}; the splice must keep {@code bfff}. */
  private static final String AUX = "bfff";

  private static byte[] cat(String... hex) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (String h : hex) {
      byte[] b = HEX.parseHex(h);
      o.write(b, 0, b.length);
    }
    return o.toByteArray();
  }

  private static byte[] parse(String hex) {
    return HEX.parseHex(hex);
  }

  @Test
  void splicesComponentsIntoADefiniteFourElementArray() {
    assertArrayEquals(
        cat("84", B, W, AUX, "f5"),
        TxEnvelope.blockInclusion(parse(B), parse(W), parse(AUX), true));
    assertArrayEquals(
        cat("84", B, W, AUX, "f4"),
        TxEnvelope.blockInclusion(parse(B), parse(W), parse(AUX), false));
    assertArrayEquals(
        cat("84", B, W, "f6", "f5"), TxEnvelope.blockInclusion(parse(B), parse(W), null, true));
    assertArrayEquals(
        cat("84", B, W, "f6", "f4"), TxEnvelope.blockInclusion(parse(B), parse(W), null, false));
  }

  @Test
  void liftsEachMempoolShapeWithoutReencodingTheParts() {
    byte[] withAux = cat("84", B, W, AUX, "f5");
    byte[] nilTrue = cat("84", B, W, "f6", "f5");
    byte[] nilFalse = cat("84", B, W, "f6", "f4");
    assertArrayEquals(withAux, TxEnvelope.blockInclusionOf(cat("9f", B, W, "f5", AUX, "ff")));
    assertArrayEquals(withAux, TxEnvelope.blockInclusionOf(cat("84", B, W, "f5", AUX)));
    assertArrayEquals(nilTrue, TxEnvelope.blockInclusionOf(cat("83", B, W, "f6")));
    assertArrayEquals(nilTrue, TxEnvelope.blockInclusionOf(cat("84", B, W, "f5", "f6")));
    assertArrayEquals(nilFalse, TxEnvelope.blockInclusionOf(cat("9f", B, W, "f4", "f6", "ff")));
    assertFalse(java.util.Arrays.equals(nilTrue, nilFalse));
  }
}
