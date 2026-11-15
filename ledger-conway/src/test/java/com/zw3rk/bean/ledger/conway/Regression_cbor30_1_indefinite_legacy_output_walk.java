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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * CBOR30-1: {@link StrictMapDuplicateKeyCheck} navigates an indefinite-length legacy array {@code
 * TxOut} ({@code [?_ address, value, ?datum_hash]}) cleanly — consuming the trailing elements and
 * the break — so the outputs and body fields after it are walked at the right cursor instead of
 * desynchronizing the outer walk into a false strict-wire divergence.
 *
 * <p>(-) cases fail before the fix and pass after; (+) cases hold on both.
 */
final class Regression_cbor30_1_indefinite_legacy_output_walk {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  private static final String INPUTS =
      "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00";
  private static final String FEE = "02 1a000186a0";

  /** {@code [?_ h'00, 1]}: an indefinite 2-element legacy output. */
  private static final String INDEF_TWO = "9f 4100 01 ff";

  /** {@code [?_ h'00, 1, h32]}: an indefinite 3-element legacy output with a datum hash. */
  private static final String INDEF_THREE =
      "9f 4100 01 5820 aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa ff";

  /** A map-form output after the legacy one: navigation must reach it. */
  private static final String MAP_OUTPUT = "a2 00 581d60" + "00".repeat(28) + " 01 01";

  /** (-) An indefinite 2-element output followed by another output navigates cleanly. */
  @Test
  void indefiniteTwoElementOutputFollowedByMapOutput() {
    byte[] body = hex("a2" + INPUTS + "01 82 " + INDEF_TWO + MAP_OUTPUT + FEE);
    assertDoesNotThrow(() -> StrictMapDuplicateKeyCheck.inspect(body));
  }

  /**
   * (-) An indefinite 3-element output inside an indefinite outputs array, followed by a further
   * body field, navigates cleanly. Before the fix the unconsumed datum hash is re-entered as a
   * second output and the walk throws.
   */
  @Test
  void indefiniteThreeElementOutputFollowedByFee() {
    byte[] body = hex("a2" + INPUTS + "01 9f " + INDEF_THREE + " ff " + FEE);
    assertDoesNotThrow(() -> StrictMapDuplicateKeyCheck.inspect(body));
  }

  /** (+) A duplicate asset key inside an indefinite legacy output's value still fires. */
  @Test
  void duplicateMultiassetInsideIndefiniteOutputStillFires() {
    String policy = "581c 11111111111111111111111111111111111111111111111111111111";
    String dupValue = "82 1a000f4240 a1 " + policy + " a2 4141 01 4141 02";
    byte[] body = hex("a2" + INPUTS + "01 81 9f 4100 " + dupValue + " ff" + FEE);
    CborException fired =
        assertThrows(CborException.class, () -> StrictMapDuplicateKeyCheck.inspect(body));
    assertTrue(fired.getMessage().contains("duplicate"), fired.getMessage());
  }

  /** (+) A definite legacy output followed by a map output still navigates. */
  @Test
  void definiteLegacyOutputUnchanged() {
    byte[] body = hex("a2" + INPUTS + "01 82 82581d60" + "00".repeat(28) + "01 " + MAP_OUTPUT + FEE);
    assertDoesNotThrow(() -> StrictMapDuplicateKeyCheck.inspect(body));
  }
}
