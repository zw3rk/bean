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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * WS80 (owner decision 2026-10-01): {@link LedgerIndexingProjection.Output#exactCbor} is the
 * output's original bytes, as its contract says ("Exact original TxOut CBOR"). WS75 reads a body
 * normalized ({@code 9f ff} → {@code 98 02} for a value record framed header-first, valid below
 * decoder version 12) and the projection cut its outputs from that view, so for such an output it
 * returned bytes no transaction carried. Hashes and sizes were never affected (the rewrite keeps
 * every length).
 */
class Regression_ws80_exact_cbor_is_the_original_output {

  private static final HexFormat HEX = HexFormat.of();
  private static final String ADDR = "581d60" + "11".repeat(28);
  private static final String MA = "a1581c" + "22".repeat(28) + "a1416101";

  /** An output whose value record is header-first: {@code [addr, 9f ff coin ma]}. */
  private static final String HEADER_FIRST_OUTPUT = "82" + ADDR + "9fff1a000f4240" + MA;

  /** The same value as a collateral return. */
  private static final String HEADER_FIRST_RETURN = "82" + ADDR + "9fff1a001e8480" + MA;

  private static List<LedgerIndexingProjection.IndexingView> project() {
    String input = "818258200" + "1".repeat(63) + "00"; // pre-Conway: no set tag (HC50)
    String body =
        "a5"
            + "00"
            + input
            + "01"
            + "81"
            + HEADER_FIRST_OUTPUT
            + "02"
            + "1a0002a2a1"
            + "0d"
            + input
            + "10"
            + HEADER_FIRST_RETURN;
    // The block-transaction path (decoder version 9). The strict Conway entry reads a body at
    // version 12 and refuses this valid Conway transaction (reported in WS80, not changed here).
    return LedgerIndexingProjection.fromBlockSegments(
        List.of(
            HEX.parseHex("81" + body),
            HEX.parseHex("81a0"),
            HEX.parseHex("a0"),
            HEX.parseHex("80")),
        LedgerStateEventProjection.BodyFormat.PRE_CONWAY);
  }

  @Test
  void anOutputsExactCborIsItsOriginalBytes() {
    LedgerIndexingProjection.Output output = project().get(0).declared().outputs().get(0);
    assertEquals(HEADER_FIRST_OUTPUT, HEX.formatHex(output.exactCbor()));
  }

  @Test
  void aCollateralReturnsExactCborIsItsOriginalBytes() {
    LedgerIndexingProjection.Output output =
        project().get(0).declared().collateralReturn().orElseThrow();
    assertEquals(HEADER_FIRST_RETURN, HEX.formatHex(output.exactCbor()));
  }
}
