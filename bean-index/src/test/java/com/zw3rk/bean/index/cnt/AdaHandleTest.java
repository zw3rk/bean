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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** ADA Handle name ↔ asset-name encoding, grounded in real mainnet asset names (rules 4/8). */
final class AdaHandleTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void classicNameIsRawUtf8() {
    // $cardano on mainnet is the classic asset name 63617264616e6f.
    assertArrayEquals(HEX.parseHex("63617264616e6f"), AdaHandle.classicAssetName("$cardano"));
  }

  @Test
  void cip68UserNameHas222Prefix() {
    // $terafab's mainnet CIP-68 user token: 000de140 (CIP-67 222) ‖ "terafab".
    assertArrayEquals(
        HEX.parseHex("000de14074657261666162"), AdaHandle.cip68UserAssetName("terafab"));
  }

  @Test
  void cip68ReferenceNameHas100Prefix() {
    // The sibling reference token observed live: 000643b0 (CIP-67 100) ‖ "terafab".
    assertArrayEquals(
        HEX.parseHex("000643b074657261666162"), AdaHandle.cip68ReferenceAssetName("terafab"));
  }

  @Test
  void handleNameStripsCip68LabelElseRaw() {
    assertEquals(
        "terafab", AdaHandle.handleName(HEX.parseHex("000de14074657261666162"))); // CIP-68 222
    assertEquals(
        "terafab", AdaHandle.handleName(HEX.parseHex("000643b074657261666162"))); // CIP-68 100
    assertEquals("cardano", AdaHandle.handleName(HEX.parseHex("63617264616e6f"))); // classic raw
  }

  @Test
  void normalizeDropsDollarAndLowercases() {
    assertEquals("cardano", AdaHandle.normalize("$Cardano"));
    assertEquals("cardano", AdaHandle.normalize("cardano"));
  }

  @Test
  void mainnetPolicyIs28Bytes() {
    assertEquals(28, AdaHandle.mainnetPolicy().length);
  }
}
