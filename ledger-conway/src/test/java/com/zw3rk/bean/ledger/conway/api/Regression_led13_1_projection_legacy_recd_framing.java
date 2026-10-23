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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>LED13-1</b> — {@link LedgerStateEventProjection#fromBody} and {@link
 * LedgerGovernanceProjection#fromBody} framed the body with a structural {@code readRawItem}, which
 * ends a pre-PV12 header-first {@code RecD} record ({@code 9f ff f1 … fk}, valid below decoder
 * version 12) at its break and misreads the record's fields as trailing bytes. {@link
 * LedgerTransactionProjection#fromBody} already frames bodies with the node's Conway decoder
 * grammar ({@code TxPartGrammar}, version 9) and accepts them. {@link
 * LedgerStateEventProjection#fromStandalone} additionally re-decoded the envelope era-neutrally
 * ({@code decodeTransaction}, version 12, which refuses the header-first framing) after admitting
 * it strictly as Conway (version 9).
 *
 * <p>The fixture is the header-first output value of {@code
 * Regression_ws80_exact_cbor_is_the_original_output}: {@code [addr, 9f ff coin ma]}.
 */
final class Regression_led13_1_projection_legacy_recd_framing {

  private static final HexFormat HEX = HexFormat.of();
  private static final String ADDR = "581d60" + "11".repeat(28);
  private static final String MA = "a1581c" + "22".repeat(28) + "a1416101";

  /** An output whose value record is header-first: {@code [addr, 9f ff coin ma]}. */
  private static final String HEADER_FIRST_OUTPUT = "82" + ADDR + "9fff1a000f4240" + MA;

  /** The same value as a collateral return. */
  private static final String HEADER_FIRST_RETURN = "82" + ADDR + "9fff1a001e8480" + MA;

  private static final String INPUT = "d90102818258200" + "1".repeat(63) + "00";

  /** A transaction body whose outputs carry header-first value records (no certificates). */
  private static byte[] headerFirstBody() {
    return HEX.parseHex(
        "a5"
            + "00"
            + INPUT
            + "01"
            + "81"
            + HEADER_FIRST_OUTPUT
            + "02"
            + "1a0002a2a1"
            + "0d"
            + INPUT
            + "10"
            + HEADER_FIRST_RETURN);
  }

  /** The body wrapped in a four-element Conway standalone envelope. */
  private static byte[] headerFirstStandalone() {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(headerFirstBody())
        .writeEncoded(HEX.parseHex("a0"))
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  @DisplayName("(-) projections accept a header-first body with the reference txId")
  void projectionsAcceptTheHeaderFirstBody() {
    byte[] body = headerFirstBody();
    byte[] standalone = headerFirstStandalone();

    byte[] bodyTxId =
        LedgerTransactionProjection.fromBody(
                body, true, LedgerStateEventProjection.BodyFormat.CONWAY)
            .txId();
    byte[] standaloneTxId = LedgerTransactionProjection.fromStandalone(standalone).txId();
    assertArrayEquals(bodyTxId, standaloneTxId, "the two reference entries agree on the txId");

    LedgerStateEventProjection.Events events = LedgerStateEventProjection.fromBody(body, true);
    assertTrue(
        events.stake().isEmpty()
            && events.committee().isEmpty()
            && events.vote().isEmpty()
            && events.pool().isEmpty()
            && events.drep().isEmpty(),
        "the body carries no certificates, so its event set is empty — but it must decode");

    LedgerStateEventProjection.Events standaloneEvents =
        LedgerStateEventProjection.fromStandalone(standalone);
    assertEquals(events, standaloneEvents, "body and standalone projections agree");

    assertArrayEquals(
        bodyTxId,
        LedgerGovernanceProjection.fromBody(body, true).txId(),
        "the governance projection reports the reference txId");
  }

  @Test
  @DisplayName("(+) genuine trailing bytes after the body/envelope are still rejected")
  void trailingBytesAreStillRejected() {
    byte[] body = headerFirstBody();
    byte[] trailingBody = Arrays.copyOf(body, body.length + 1);
    trailingBody[trailingBody.length - 1] = (byte) 0xf6;

    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerStateEventProjection.fromBody(trailingBody, true));
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerGovernanceProjection.fromBody(trailingBody, true));

    byte[] standalone = headerFirstStandalone();
    byte[] trailingStandalone = Arrays.copyOf(standalone, standalone.length + 1);
    trailingStandalone[trailingStandalone.length - 1] = (byte) 0xf6;
    // Rejected by the shared strict Conway entry before any projection runs (CborException).
    assertThrows(
        RuntimeException.class,
        () -> LedgerStateEventProjection.fromStandalone(trailingStandalone));
    assertThrows(
        RuntimeException.class,
        () -> LedgerTransactionProjection.fromStandalone(trailingStandalone));
  }
}
