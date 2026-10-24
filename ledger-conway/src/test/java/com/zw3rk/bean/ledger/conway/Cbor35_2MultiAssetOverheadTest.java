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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * CBOR35-2: {@code decodeMultiAsset} enforces upstream's {@code isMultiAssetSmallEnough} decoder
 * check ({@code Cardano/Ledger/Mary/Value.hs:341, 743-745}, FEE-09 / RUL-26): {@code 44 * assets +
 * 28 * policies <= 65535}, else {@code CborException}.
 */
final class Cbor35_2MultiAssetOverheadTest {

  private static byte[] policy(int b) {
    byte[] p = new byte[28];
    Arrays.fill(p, (byte) b);
    return p;
  }

  private static byte[] name(int i) {
    return new byte[] {(byte) (i >>> 8), (byte) i};
  }

  /** { P => { name(i) => i+1 for i in [0, assetCount) } } for each policy byte. */
  private static byte[] multiAsset(int[] policyBytes, int assetCount) {
    CborWriter w = new CborWriter().writeMapHeader(policyBytes.length);
    for (int p : policyBytes) {
      w.writeBytes(policy(p)).writeMapHeader(assetCount);
      for (int i = 0; i < assetCount; i++) {
        w.writeBytes(name(i)).writeUInt(i + 1);
      }
    }
    return w.toByteArray();
  }

  private static MultiAsset decode(byte[] cbor) {
    return ConwayOutputCodec.decodeMultiAsset(
        new CborReader(MemorySegment.ofArray(cbor)), false, false, true);
  }

  @Test
  void accepts1488AssetsUnderOnePolicy() {
    // 44 * 1488 + 28 * 1 = 65500 <= 65535.
    assertEquals(1488, decode(multiAsset(new int[] {0xAB}, 1488)).quantities().size());
  }

  @Test
  void rejects1489AssetsUnderOnePolicy() {
    // 44 * 1489 + 28 * 1 = 65544 > 65535.
    assertThrows(CborException.class, () -> decode(multiAsset(new int[] {0xAB}, 1489)));
  }

  @Test
  void accepts744AssetsUnderTwoPolicies() {
    // 44 * 1488 + 28 * 2 = 65528 <= 65535 (pins the per-policy term).
    assertEquals(1488, decode(multiAsset(new int[] {0xAB, 0xCD}, 744)).quantities().size());
  }

  @Test
  void rejects745AssetsUnderTwoPolicies() {
    // 44 * 1490 + 28 * 2 = 65616 > 65535.
    assertThrows(CborException.class, () -> decode(multiAsset(new int[] {0xAB, 0xCD}, 745)));
  }

  @Test
  void acceptsSmallMultiAsset() {
    assertEquals(1, decode(multiAsset(new int[] {0xAB}, 1)).quantities().size());
  }
}
