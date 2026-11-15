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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * CBOR35-1 (Dijkstra side): at decoder version 12 ({@code word64RatioTerms}) the {@code [coin, {}]}
 * empty-outer-multiasset output form is rejected with {@code "Empty Assets are not allowed"}
 * ({@code Cardano/Ledger/Mary/Value.hs:334-353}), while Conway accepts it.
 */
final class Cbor35_1EmptyMultiAssetTopTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway-shaped tx_body {0: set[input], 1: [output], 2: fee} with the given value bytes. */
  private static byte[] bodyWithValue(byte[] valueCbor) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0xAB))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeEncoded(valueCbor)
        .writeUInt(2)
        .writeUInt(170_000)
        .toByteArray();
  }

  private static byte[] emptyMultiAssetValue(long coin) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(coin)
        .writeMapHeader(0) // {} — empty outer multiasset
        .toByteArray();
  }

  @Test
  void rejectsEmptyMultiAssetOutput() {
    assertThrows(
        CborException.class,
        () -> DijkstraTx.decodeBody(bodyWithValue(emptyMultiAssetValue(1_000_000))));
  }

  @Test
  void acceptsAdaOnlyOutput() {
    byte[] adaOnly = new CborWriter().writeUInt(1_000_000).toByteArray();
    DijkstraTransaction tx = DijkstraTx.decodeBody(bodyWithValue(adaOnly));
    assertEquals(1, tx.conway().outputs().size());
    assertEquals(1_000_000, tx.conway().outputs().get(0).value().coin());
    assertTrue(tx.conway().outputs().get(0).value().multiAsset().isEmpty());
  }

  @Test
  void acceptsNonEmptyMultiAssetOutput() {
    byte[] policy = filled(28, 0xAB);
    byte[] value =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(2_000_000)
            .writeMapHeader(1)
            .writeBytes(policy)
            .writeMapHeader(1)
            .writeBytes(new byte[] {0x41})
            .writeUInt(100)
            .toByteArray();
    DijkstraTransaction tx = DijkstraTx.decodeBody(bodyWithValue(value));
    assertEquals(2_000_000, tx.conway().outputs().get(0).value().coin());
  }
}
