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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Re-pairing block body segments and reconstructing the standalone tx size. */
final class ConwayBlockBodyTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void pairsTransactionsAndComputesSize() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(filled(29, 0x00))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
            .toByteArray();
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x11))
            .writeBytes(filled(64, 0x22))
            .toByteArray();

    List<byte[]> segments =
        List.of(
            new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray(), // tx_bodies
            new CborWriter().writeArrayHeader(1).writeEncoded(wits).toByteArray(), // tx_wits
            new CborWriter().writeMapHeader(0).toByteArray(), // auxiliary_data_set
            new CborWriter().writeArrayHeader(0).toByteArray()); // invalid_transactions

    ConwayBlockBody bb = ConwayBlockBody.decode(segments);
    assertEquals(1, bb.transactions().size());

    ConwayBlockBody.BlockTransaction bt = bb.transactions().get(0);
    assertTrue(bt.valid());
    assertNull(bt.auxBytes());
    assertEquals(170_000, bt.tx().fee());
    assertEquals(1, bt.witnessSet().vkeyWitnesses().size());
    // No aux => toCBORForSizeComputation = [body, wits, null] = array(3) head (1)
    // + body + wits + null 0xf6 (1). (is_valid is NOT part of the size encoding.)
    assertEquals(1L + body.length + wits.length + 1, bt.size());
  }
}
