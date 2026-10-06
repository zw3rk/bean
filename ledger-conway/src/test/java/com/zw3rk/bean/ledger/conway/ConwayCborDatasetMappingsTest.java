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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.testkit.cbordataset.EraContext;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The Conway {@code value} mapping of the CBOR dataset, on hand-built bytes (no dataset byte is
 * used). The mapping must reach {@code ConwayOutputCodec} the way production does: through the
 * framing gate {@code TxPartGrammar} at the report's decoder version. At protocol 11 that gate
 * refuses the ordinary indefinite {@code [coin, multiasset]} record ({@code Excess terms in array})
 * and accepts the header-first form; a mapping that skips the gate accepts both and would record a
 * harness artefact as a bean divergence.
 */
class ConwayCborDatasetMappingsTest {

  private static final String ASSETS = "a1581c" + "11".repeat(28) + "a141610 1".replace(" ", "");

  private static RuleMapping value(int pv) {
    return ConwayCborDatasetMappings.rules(new EraContext("conway", pv + ".0", "hand-built"))
        .stream()
        .filter(m -> m.rule().equals("value"))
        .findFirst()
        .orElseThrow();
  }

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s);
  }

  @Test
  void aDefinitePairIsAcceptedAtProtocol11AndReEncodedIdentically() throws Throwable {
    byte[] pair = hex("821a000f4240" + ASSETS);
    assertArrayEquals(pair, value(11).codec().run(pair));
  }

  @Test
  void anOrdinaryIndefinitePairIsRejectedAtProtocol11() {
    byte[] pair = hex("9f1a000f4240" + ASSETS + "ff");
    Throwable t =
        org.junit.jupiter.api.Assertions.assertThrows(
            Throwable.class, () -> value(11).codec().run(pair));
    assertTrue(value(11).isDeclaredRejection(t), "a declared rejection, not a crash: " + t);
  }

  @Test
  void aHeaderFirstIndefinitePairIsAcceptedAtProtocol11() {
    byte[] pair = hex("9fff1a000f4240" + ASSETS);
    assertDoesNotThrow(() -> value(11).codec().run(pair));
  }
}
