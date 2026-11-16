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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * HC4b (OWNER 2026-11-16): with no {@code -Dcardano.bean.n2c.strictEraMatch} set, a Conway {@code
 * QueryIfCurrent} on a Dijkstra ledger, and a Dijkstra one on a Conway ledger, get upstream's
 * era-mismatch reply ({@code interpretQueryIfCurrent}, ouroboros-consensus {@code 0ce94ef21} {@code
 * HardFork/Combinator/Ledger/Query.hs:365-387}). Before the flip bean served both eras on either
 * ledger by default.
 *
 * <p>The test JVM sets no such property, so these tests see the class-load default. They never
 * switch the flag; the HC4 test class restores it to the default after each of its tests.
 */
final class Regression_hc4b_strict_era_match_is_the_default {

  private static final HexFormat HEX = HexFormat.ofDelimiter(" ");

  /** {@code [0, [0, [6, [3]]]]}: GetCurrentPParams asked in Conway. */
  private static final byte[] CONWAY_PPARAMS = HEX.parseHex("82 00 82 00 82 06 81 03");

  /** {@code [0, [0, [7, [3]]]]}: GetCurrentPParams asked in Dijkstra. */
  private static final byte[] DIJKSTRA_PPARAMS = HEX.parseHex("82 00 82 00 82 07 81 03");

  /** {@code [0, [2, [1]]]}: GetCurrentEra, the query bean-wallet now asks first. */
  private static final byte[] GET_CURRENT_ERA = HEX.parseHex("82 00 82 02 81 01");

  private static byte[] mismatch(Era query, Era ledger) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeUInt(query.telescopeIndex())
        .writeText(query.displayName())
        .writeArrayHeader(2)
        .writeUInt(ledger.telescopeIndex())
        .writeText(ledger.displayName())
        .toByteArray();
  }

  private static LocalStateQueryDispatcher node(Era ledger) {
    NodeQueryState withPparams =
        new NodeQueryState() {
          @Override
          public byte[] protocolParametersCbor() {
            return new byte[] {(byte) 0xa0};
          }
        };
    return new LocalStateQueryDispatcher(2, withPparams, () -> ledger);
  }

  /** (−) The negative regression: a Conway query on a Dijkstra ledger is not cross-served. */
  @Test
  void minus_byDefaultAConwayQueryOnADijkstraLedgerIsAMismatchReply() {
    long before = LocalStateQueryDispatcher.crossEraAnswers();
    assertArrayEquals(
        mismatch(Era.CONWAY, Era.DIJKSTRA), node(Era.DIJKSTRA).answer(CONWAY_PPARAMS));
    assertEquals(before, LocalStateQueryDispatcher.crossEraAnswers(), "nothing cross-served");
  }

  /** (−) The other direction: a Dijkstra query on a Conway ledger is a mismatch too. */
  @Test
  void minus_byDefaultADijkstraQueryOnAConwayLedgerIsAMismatchReply() {
    long before = LocalStateQueryDispatcher.crossEraAnswers();
    assertArrayEquals(
        mismatch(Era.DIJKSTRA, Era.CONWAY), node(Era.CONWAY).answer(DIJKSTRA_PPARAMS));
    assertEquals(before, LocalStateQueryDispatcher.crossEraAnswers(), "nothing cross-served");
  }

  /** (+) Positive control: the ledger's own era is served by default. */
  @Test
  void plus_byDefaultTheLedgersOwnEraIsServed() {
    assertArrayEquals(HEX.parseHex("81 a0"), node(Era.CONWAY).answer(CONWAY_PPARAMS));
    assertArrayEquals(HEX.parseHex("81 a0"), node(Era.DIJKSTRA).answer(DIJKSTRA_PPARAMS));
  }

  /**
   * (+) bean-wallet's flow from bean-ops fix/wallet-current-era: GetCurrentEra names the era (a
   * bare index), and a query asked in that era is served on either ledger.
   */
  @Test
  void plus_aQueryInTheEraGetCurrentEraNamesIsServed() {
    for (Era ledger : new Era[] {Era.CONWAY, Era.DIJKSTRA}) {
      LocalStateQueryDispatcher node = node(ledger);
      byte[] era = node.answer(GET_CURRENT_ERA);
      assertArrayEquals(new CborWriter().writeUInt(ledger.telescopeIndex()).toByteArray(), era);
      byte[] query = ledger == Era.CONWAY ? CONWAY_PPARAMS : DIJKSTRA_PPARAMS;
      assertArrayEquals(HEX.parseHex("81 a0"), node.answer(query));
    }
  }
}
