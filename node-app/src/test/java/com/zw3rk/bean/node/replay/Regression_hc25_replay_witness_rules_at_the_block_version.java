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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * HC25: the from-genesis replay reads a Dijkstra block's witness sets at the block's decoder
 * version (12), not at the era-stable Conway major (9).
 *
 * <p>From decoder version 12 upstream refuses a {@code plutus_data} set that repeats a datum
 * ({@code noDuplicatesDatsDecoder}, {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:
 * 337-356} at {@code a8202cd7f3} and {@code d93c6546}) and the list form of the redeemers. {@code
 * MultiEraReplay} pinned the witness-set major at 9, so a Dijkstra block carrying either was folded
 * and stored where every stock node fails the decode.
 *
 * <p>(-) cases fail before the fix and pass after; (+) cases hold on both.
 */
final class Regression_hc25_replay_witness_rules_at_the_block_version {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code {0: [], 1: [], 2: 0}}. */
  private static final String BODY = "a3008001800200";

  /** {@code {4: [0, 0]}}: the datum {@code I 0} twice. */
  private static final String DUPLICATE_DATUMS = "a104820000";

  /** {@code {4: [0, 1]}}: two distinct datums. */
  private static final String DISTINCT_DATUMS = "a104820001";

  /** {@code {5: [[0, 0, 0, [0, 0]]]}}: one redeemer in the list form. */
  private static final String LIST_REDEEMERS = "a10581840000008200 00".replace(" ", "");

  /** {@code [arm, [header, [body], [witness_set], {}, []]]}: a one-transaction segregated block. */
  private static byte[] block(int arm, String witnessSet) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(arm)
        .writeArrayHeader(5)
        .writeNull() // the header is skipped by the decode
        .writeEncoded(HEX.parseHex("81" + BODY))
        .writeEncoded(HEX.parseHex("81" + witnessSet))
        .writeEncoded(HEX.parseHex("a0"))
        .writeEncoded(HEX.parseHex("80"))
        .toByteArray();
  }

  private static final int CONWAY_ARM = 7;

  private static final int DIJKSTRA_ARM = 8;

  /** (-) A Dijkstra block whose witness set repeats a datum is refused. */
  @Test
  void aDijkstraBlockRepeatingADatumIsRefused() {
    assertThrows(
        RuntimeException.class,
        () -> MultiEraReplay.decodeOne(block(DIJKSTRA_ARM, DUPLICATE_DATUMS)));
  }

  /** (-) A Dijkstra block with list-form redeemers is refused. */
  @Test
  void aDijkstraBlockWithListRedeemersIsRefused() {
    assertThrows(
        RuntimeException.class,
        () -> MultiEraReplay.decodeOne(block(DIJKSTRA_ARM, LIST_REDEEMERS)));
  }

  /** (+) Both stay legal in a Conway block, and distinct datums decode in either era. */
  @Test
  void conwayKeepsTheFormsAndDistinctDatumsDecode() {
    assertDoesNotThrow(() -> MultiEraReplay.decodeOne(block(CONWAY_ARM, DUPLICATE_DATUMS)));
    assertDoesNotThrow(() -> MultiEraReplay.decodeOne(block(CONWAY_ARM, LIST_REDEEMERS)));
    assertDoesNotThrow(() -> MultiEraReplay.decodeOne(block(DIJKSTRA_ARM, DISTINCT_DATUMS)));
  }
}
