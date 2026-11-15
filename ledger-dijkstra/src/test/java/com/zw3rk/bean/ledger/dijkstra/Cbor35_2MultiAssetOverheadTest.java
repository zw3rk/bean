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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * CBOR35-2 (Dijkstra side): a transaction output whose {@code MultiAsset} exceeds the {@code
 * isMultiAssetSmallEnough} representation bound ({@code 44 * assets + 28 * policies > 65535}) fails
 * at decode ({@code Cardano/Ledger/Mary/Value.hs:341, 743-745}, FEE-09 / RUL-26).
 */
final class Cbor35_2MultiAssetOverheadTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** [coin, { P => { name(i) => i+1 } }] with assetCount assets under one policy. */
  private static byte[] valueWithAssets(long coin, int assetCount) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(coin)
            .writeMapHeader(1)
            .writeBytes(filled(28, 0xAB));
    w.writeMapHeader(assetCount);
    for (int i = 0; i < assetCount; i++) {
      w.writeBytes(new byte[] {(byte) (i >>> 8), (byte) i}).writeUInt(i + 1);
    }
    return w.toByteArray();
  }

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

  @Test
  void accepts1488AssetsUnderOnePolicy() {
    // 44 * 1488 + 28 = 65500 <= 65535.
    DijkstraTransaction tx = DijkstraTx.decodeBody(bodyWithValue(valueWithAssets(2_000_000, 1488)));
    assertEquals(2_000_000, tx.conway().outputs().get(0).value().coin());
    assertEquals(1488, tx.conway().outputs().get(0).value().multiAsset().quantities().size());
  }

  @Test
  void rejects1489AssetsUnderOnePolicy() {
    // 44 * 1489 + 28 = 65544 > 65535.
    assertThrows(
        CborException.class,
        () -> DijkstraTx.decodeBody(bodyWithValue(valueWithAssets(2_000_000, 1489))));
  }
}
