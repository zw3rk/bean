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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * PV12: a Dijkstra transaction whose redeemers use the legacy list encoding is not decodable.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code Alonzo/TxWits.hs:552-583}: from decoder version 12
 * anything that is not a redeemer map fails with {@code List encoding of redeemers not supported
 * starting with PV 12}. Dijkstra's protocol major is 12, so {@link DijkstraTx#decodeTransaction}
 * is that decoder. A list-encoded redeemer is admitted today.
 */
final class Regression_pv12_list_redeemers {

  @Test
  void listEncodedRedeemersAreNotADijkstraTransaction() {
    byte[] tx = standalone(body(), listRedeemers());
    IllegalStateException rejected =
        assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeTransaction(tx));
    assertTrue(
        rejected.getMessage().contains("List encoding of redeemers not supported starting with PV 12"),
        rejected.getMessage());
  }

  @Test
  void emptyRedeemerMapIsNotADijkstraTransaction() {
    byte[] tx = standalone(body(), emptyRedeemerMap());
    IllegalStateException rejected =
        assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeTransaction(tx));
    assertTrue(
        rejected.getMessage().contains("Expected redeemers map to be non-empty"),
        rejected.getMessage());
  }

  private static byte[] standalone(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  /** Conway-shaped body the Dijkstra decoder accepts: inputs, one output, fee. */
  private static byte[] body() {
    byte[] input = filled(32, 0x11);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .toByteArray();
  }

  /** Witness-set key 5 as a one-element list, not a map. */
  private static byte[] listRedeemers() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(1)
        .toByteArray();
  }

  /** Witness-set key 5 as an empty map. Upstream refuses that from protocol version 9. */
  private static byte[] emptyRedeemerMap() {
    return new CborWriter().writeMapHeader(1).writeUInt(5).writeMapHeader(0).toByteArray();
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
