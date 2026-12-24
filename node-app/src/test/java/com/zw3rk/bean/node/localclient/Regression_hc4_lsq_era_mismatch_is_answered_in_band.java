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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.DijkstraIntake;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.HexFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * HC4: a {@code QueryIfCurrent} for an era other than the ledger's is answered in band with the
 * era-mismatch result, never by closing the connection.
 *
 * <p>Upstream ({@code ouroboros-consensus 0ce94ef21}): {@code interpretQueryIfCurrent} returns
 * {@code Left MismatchEraInfo} when the query's era is not the ledger's ({@code
 * HardFork/Combinator/Ledger/Query.hs:365-387}); {@code encodeEitherMismatch} writes it as a
 * length-2 array of two {@code encodeNS} pairs, the query's era first and the ledger's second, each
 * {@code [index, eraName]} ({@code HardFork/Combinator/Serialisation/Common.hs:530-559}, {@code
 * AcrossEras.hs:128-136}); a success is the length-1 {@code [result]}. Only an era index outside
 * the era list, or an inner query the era's decoder rejects, fails the decode ({@code
 * SerialiseNodeToClient.hs:458-479}, {@code Shelley/Ledger/Query.hs:916-990}).
 */
final class Regression_hc4_lsq_era_mismatch_is_answered_in_band {

  private static final HexFormat HEX = HexFormat.ofDelimiter(" ");

  @AfterEach
  void restore() {
    LocalStateQueryDispatcher.strictEraMatch(true); // the default since HC4b
  }

  private static byte[] hex(String s) {
    return HEX.parseHex(s);
  }

  /** The upstream mismatch reply: {@code [[queryEra, name], [ledgerEra, name]]}. */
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

  /** (−) A Babbage-era query on a Conway ledger is a mismatch reply, not a closed connection. */
  @Test
  void minus_aBabbageQueryOnAConwayLedgerIsAMismatchReply() {
    assertArrayEquals(
        mismatch(Era.BABBAGE, Era.CONWAY), node(Era.CONWAY).answer(hex("82 00 82 00 82 05 81 10")));
  }

  /** (−) A Byron query ({@code GetUpdateInterfaceState}, the bare word 0) is a mismatch too. */
  @Test
  void minus_aByronQueryOnAConwayLedgerIsAMismatchReply() {
    assertArrayEquals(
        mismatch(Era.BYRON, Era.CONWAY), node(Era.CONWAY).answer(hex("82 00 82 00 82 00 00")));
  }

  /** (−) A query of a tag bean does not serve is still answered as a mismatch in another era. */
  @Test
  void minus_anUnservedButDecodableTagInAnotherEraIsAMismatchReply() {
    // [1, 24] GetGovState in era 5: decodable (no Conway-only guard on tag 24), so it is a
    // mismatch.
    assertArrayEquals(
        mismatch(Era.BABBAGE, Era.CONWAY), node(Era.CONWAY).answer(hex("82 00 82 00 82 05 81 18 18")));
  }

  /**
   * (−) An era-7 query on a Conway ledger is the mismatch reply, flag or none. Since 12.0.0
   * (#6822) the mismatch is era-based only: the retired LF2 gate also counted it as an intake
   * refusal; the counter no longer moves.
   */
  @Test
  void minus_aDijkstraQueryOnAConwayLedgerIsAMismatchReply() {
    long before = DijkstraIntake.refused(DijkstraIntake.Intake.LOCAL_STATE_QUERY);
    assertArrayEquals(
        mismatch(Era.DIJKSTRA, Era.CONWAY), node(Era.CONWAY).answer(hex("82 00 82 00 82 07 81 03")));
    assertEquals(before, DijkstraIntake.refused(DijkstraIntake.Intake.LOCAL_STATE_QUERY));
  }

  /** (−) Strict matching: Conway and Dijkstra are not served in each other's ledger. */
  @Test
  void minus_strictConwayAndDijkstraQueriesMismatchTheOtherLedger() {
    LocalStateQueryDispatcher.strictEraMatch(true);
    assertArrayEquals(
        mismatch(Era.CONWAY, Era.DIJKSTRA),
        node(Era.DIJKSTRA).answer(hex("82 00 82 00 82 06 81 03")));
    assertArrayEquals(
        mismatch(Era.DIJKSTRA, Era.CONWAY), node(Era.CONWAY).answer(hex("82 00 82 00 82 07 81 03")));
  }

  /** (+) Strict matching still serves the ledger's own era. */
  @Test
  void plus_strictServesTheLedgersOwnEra() {
    LocalStateQueryDispatcher.strictEraMatch(true);
    assertArrayEquals(hex("81 a0"), node(Era.CONWAY).answer(hex("82 00 82 00 82 06 81 03")));
    assertArrayEquals(hex("81 a0"), node(Era.DIJKSTRA).answer(hex("82 00 82 00 82 07 81 03")));
  }

  /**
   * (+) The escape hatch ({@code -Dcardano.bean.n2c.strictEraMatch=false}) serves Conway and
   * Dijkstra queries on either ledger, as the default did before HC4b (#99).
   */
  @Test
  void plus_theEscapeHatchServesConwayAndDijkstraOnEitherLedger() {
    LocalStateQueryDispatcher.strictEraMatch(false);
    long before = LocalStateQueryDispatcher.crossEraAnswers();
    assertArrayEquals(hex("81 a0"), node(Era.DIJKSTRA).answer(hex("82 00 82 00 82 06 81 03")));
    assertArrayEquals(hex("81 a0"), node(Era.CONWAY).answer(hex("82 00 82 00 82 07 81 03")));
    assertEquals(before + 2, LocalStateQueryDispatcher.crossEraAnswers());
  }

  /** HC4b: only {@code false} (any case) selects the escape hatch; unset or a typo stays strict. */
  @Test
  void theStrictEraMatchPropertyIsOnUnlessFalse() {
    assertEquals(true, LocalStateQueryDispatcher.strictEraMatchFrom(null));
    assertEquals(true, LocalStateQueryDispatcher.strictEraMatchFrom("true"));
    assertEquals(true, LocalStateQueryDispatcher.strictEraMatchFrom(""));
    assertEquals(true, LocalStateQueryDispatcher.strictEraMatchFrom("flase"));
    assertEquals(false, LocalStateQueryDispatcher.strictEraMatchFrom("false"));
    assertEquals(false, LocalStateQueryDispatcher.strictEraMatchFrom(" FALSE "));
  }

  /** (−) An era index past the era list does not decode upstream either: the exchange ends. */
  @Test
  void minus_anEraIndexPastTheEraListIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> node(Era.CONWAY).answer(hex("82 00 82 00 82 08 81 03")));
  }

  /** (−) A Conway-only tag in a pre-Conway era does not decode upstream ({@code requireCG}). */
  @Test
  void minus_aConwayOnlyTagInAPreConwayEraIsRejected() {
    // [1, 23] GetConstitution in era 5.
    assertThrows(
        IllegalArgumentException.class,
        () -> node(Era.CONWAY).answer(hex("82 00 82 00 82 05 81 17")));
  }

  /** (−) An inner query no era decoder knows is rejected in the mismatch path too. */
  @Test
  void minus_anUnknownInnerTagInAnotherEraIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> node(Era.CONWAY).answer(hex("82 00 82 00 82 05 81 18 63")));
  }
}
