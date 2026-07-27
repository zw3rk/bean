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
package com.zw3rk.bean.kalxas.model;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

/** Compatibility vectors for the Kalxas-owned native-asset identifier. */
final class AssetIdTest {

  @Test
  void snapshotsInputsAndReturnsCopies() {
    byte[] policy = {(byte) 0xAB, 0x00};
    byte[] name = {0x01, (byte) 0xFE};
    AssetId asset = new AssetId(policy, name);

    policy[0] = 0;
    name[0] = 0;
    assertArrayEquals(new byte[] {(byte) 0xAB, 0x00}, asset.policyId());
    assertArrayEquals(new byte[] {0x01, (byte) 0xFE}, asset.assetName());

    byte[] returnedPolicy = asset.policyId();
    byte[] returnedName = asset.assetName();
    returnedPolicy[0] = 0;
    returnedName[0] = 0;
    assertArrayEquals(new byte[] {(byte) 0xAB, 0x00}, asset.policyId());
    assertArrayEquals(new byte[] {0x01, (byte) 0xFE}, asset.assetName());
  }

  @Test
  void equalityAndHashCodeUseByteContents() {
    AssetId left = new AssetId(new byte[] {1, 2}, new byte[] {3, 4});
    AssetId equal = new AssetId(new byte[] {1, 2}, new byte[] {3, 4});
    AssetId otherPolicy = new AssetId(new byte[] {1, 3}, new byte[] {3, 4});
    AssetId otherName = new AssetId(new byte[] {1, 2}, new byte[] {3, 5});

    assertEquals(left, equal);
    assertEquals(left.hashCode(), equal.hashCode());
    assertNotEquals(left, otherPolicy);
    assertNotEquals(left, otherName);
  }

  @Test
  void rendersLowercasePolicyDotNameHex() {
    AssetId asset =
        new AssetId(new byte[] {0x00, (byte) 0xAF}, new byte[] {(byte) 0xBE, (byte) 0xEF});

    assertEquals("00af.beef", asset.toString());
  }

  @Test
  void preservesHistoricalPermissiveLengths() {
    AssetId unusual = new AssetId(new byte[0], new byte[33]);

    assertEquals(0, unusual.policyId().length);
    assertEquals(33, unusual.assetName().length);
    assertEquals("." + "00".repeat(33), unusual.toString());
  }
}
