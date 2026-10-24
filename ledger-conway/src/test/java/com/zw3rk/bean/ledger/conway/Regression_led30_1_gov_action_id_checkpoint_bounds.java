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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * LED30-1: both checkpoint codecs restore a {@code GovActionId} only with a 32-byte transaction id
 * and a {@code Word16} ({@code 0..65535}) action index ({@code
 * Cardano/Ledger/Conway/Governance/Procedures.hs:160}) — a malformed checkpoint blob cannot plant
 * any other shape into live {@code GovState} or {@code LedgerState}.
 *
 * <p>(-) cases fail before the fix (restored, or a later unrelated throw) and pass after; (+) cases
 * hold on both.
 */
final class Regression_led30_1_gov_action_id_checkpoint_bounds {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] bytes(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** {@code [txId, index]} with a raw unsigned index encoding. */
  private static byte[] actionId(byte[] txId, String indexHex) {
    return HEX.parseHex("82" + HEX.formatHex(wrapBytes(txId)) + indexHex);
  }

  private static byte[] wrapBytes(byte[] raw) {
    return new CborWriter().writeBytes(raw).toByteArray();
  }

  private static final byte[] TX32 = bytes(32, 0xAB);

  /** A v1 governance checkpoint whose votes map holds {@code {id: {}}}. */
  private static byte[] govBlob(byte[] actionId) {
    return new CborWriter()
        .writeArrayHeader(7)
        .writeText("bean-gov-checkpoint")
        .writeUInt(1)
        .writeMapHeader(0)
        .writeMapHeader(1)
        .writeEncoded(actionId)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  /**
   * A v2 ledger checkpoint whose proposal-deposits map holds {@code {id: [0, [false, h28], 0]}}.
   */
  private static byte[] ledgerBlob(byte[] actionId) {
    byte[] deposit = HEX.parseHex("830082f4581c" + "ab".repeat(28) + "00");
    return new CborWriter()
        .writeArrayHeader(19)
        .writeText("bean-ledger-checkpoint")
        .writeUInt(2)
        .writeNull()
        .writeMapHeader(0)
        .writeNull()
        .writeNull()
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeInt(0)
        .writeInt(0)
        .writeMapHeader(1)
        .writeEncoded(actionId)
        .writeEncoded(deposit)
        .toByteArray();
  }

  /** (-) A non-32-byte transaction id is refused by both codecs. */
  @Test
  void shortAndLongTxIdRefused() {
    for (byte[] txId : new byte[][] {bytes(31, 0xAB), bytes(33, 0xAB), new byte[0]}) {
      byte[] id = actionId(txId, "00");
      IllegalArgumentException gov =
          assertThrows(
              IllegalArgumentException.class,
              () -> GovStateCheckpointCodec.decode(govBlob(id)),
              "txId length " + txId.length);
      assertTrue(gov.getMessage().contains("32 bytes"), gov.getMessage());
      IllegalArgumentException ledger =
          assertThrows(
              IllegalArgumentException.class,
              () -> LedgerStateCheckpointCodec.decode(ledgerBlob(id)),
              "txId length " + txId.length);
      assertTrue(ledger.getMessage().contains("32 bytes"), ledger.getMessage());
    }
  }

  /** (-) An index above the Word16 range is refused by both codecs. */
  @Test
  void outOfRangeIndexRefused() {
    for (String index : new String[] {"1a00010000", "1b0000000100000000", "1bffffffffffffffff"}) {
      byte[] id = actionId(TX32, index);
      IllegalArgumentException gov =
          assertThrows(
              IllegalArgumentException.class,
              () -> GovStateCheckpointCodec.decode(govBlob(id)),
              "index " + index);
      assertTrue(gov.getMessage().contains("Word16"), gov.getMessage());
      IllegalArgumentException ledger =
          assertThrows(
              IllegalArgumentException.class,
              () -> LedgerStateCheckpointCodec.decode(ledgerBlob(id)),
              "index " + index);
      assertTrue(ledger.getMessage().contains("Word16"), ledger.getMessage());
    }
  }

  /** (+) The boundary indices 0 and 65535 still decode on the ledger path. */
  @Test
  void boundaryIndicesAccepted() {
    for (String index : new String[] {"00", "19ffff"}) {
      byte[] id = actionId(TX32, index);
      assertDoesNotThrow(() -> LedgerStateCheckpointCodec.decode(ledgerBlob(id)), "index " + index);
    }
  }
}
