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
package com.zw3rk.bean.network.protocols.localtxmonitor;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * NET-12: the responder decodes client-agency messages only, rejecting server-agency tags before
 * any payload is decoded. Without the fix a client-sent {@code ReplyGetMeasures} frame was fully
 * decoded into an {@code ArrayList} (up to the N2C channel cap) before dispatch rejected it.
 */
final class Regression_net12_localtxmonitor_client_agency {

  private static CborReader reader(String hex) {
    int n = hex.length() / 2;
    byte[] bytes = new byte[n];
    for (int i = 0; i < n; i++) {
      bytes[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
    }
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  /** Truncated server-agency frames: tag present, payload absent. */
  @Test
  void serverAgencyTagsAreRejectedBeforePayloadDecode() {
    // [2] Acquired, [6] ReplyNextTx, [8] ReplyHasTx, [10] ReplyGetSizes, [12] ReplyGetMeasures.
    for (String frame : new String[] {"8202", "8206", "8208", "820a", "830c"}) {
      ProtocolException e =
          assertThrows(
              ProtocolException.class,
              () -> LocalTxMonitor.decodeClientAgency(reader(frame)),
              "server-agency tag in " + frame + " must be rejected");
      assertTrue(
          e.getMessage().contains("must not send"),
          "rejection names the agency violation, got: " + e.getMessage());
    }
  }

  @Test
  void clientAgencyMessagesStillDecode() {
    assertInstanceOf(
        LocalTxMonitorMessage.Acquire.class, LocalTxMonitor.decodeClientAgency(reader("8101")));
    assertInstanceOf(
        LocalTxMonitorMessage.NextTx.class, LocalTxMonitor.decodeClientAgency(reader("8105")));
    assertInstanceOf(
        LocalTxMonitorMessage.GetSizes.class, LocalTxMonitor.decodeClientAgency(reader("8109")));
    assertInstanceOf(
        LocalTxMonitorMessage.GetMeasures.class, LocalTxMonitor.decodeClientAgency(reader("810b")));
    assertInstanceOf(
        LocalTxMonitorMessage.Done.class, LocalTxMonitor.decodeClientAgency(reader("8100")));
  }
}
