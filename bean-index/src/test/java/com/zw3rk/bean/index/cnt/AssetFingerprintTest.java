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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.AssetId;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * CIP-14 native-asset fingerprint — verbatim against all 8 spec test vectors
 * (https://cips.cardano.org/cip/CIP-14). Rules 4/8.
 */
final class AssetFingerprintTest {

  private static final HexFormat HEX = HexFormat.of();

  @ParameterizedTest
  @CsvSource({
    "7eae28af2208be856f7a119668ae52a49b73725e326dc16579dcc373,,asset1rjklcrnsdzqp65wjgrg55sy9723kw09mlgvlc3",
    "7eae28af2208be856f7a119668ae52a49b73725e326dc16579dcc37e,,asset1nl0puwxmhas8fawxp8nx4e2q3wekg969n2auw3",
    "1e349c9bdea19fd6c147626a5260bc44b71635f398b67c59881df209,,asset1uyuxku60yqe57nusqzjx38aan3f2wq6s93f6ea",
    "7eae28af2208be856f7a119668ae52a49b73725e326dc16579dcc373,504154415445,asset13n25uv0yaf5kus35fm2k86cqy60z58d9xmde92",
    "1e349c9bdea19fd6c147626a5260bc44b71635f398b67c59881df209,504154415445,asset1hv4p5tv2a837mzqrst04d0dcptdjmluqvdx9k3",
    "1e349c9bdea19fd6c147626a5260bc44b71635f398b67c59881df209,7eae28af2208be856f7a119668ae52a49b73725e326dc16579dcc373,asset1aqrdypg669jgazruv5ah07nuyqe0wxjhe2el6f",
    "7eae28af2208be856f7a119668ae52a49b73725e326dc16579dcc373,1e349c9bdea19fd6c147626a5260bc44b71635f398b67c59881df209,asset17jd78wukhtrnmjh3fngzasxm8rck0l2r4hhyyt",
    "7eae28af2208be856f7a119668ae52a49b73725e326dc16579dcc373,0000000000000000000000000000000000000000000000000000000000000000,asset1pkpwyknlvul7az0xx8czhl60pyel45rpje4z8w"
  })
  void cip14Vectors(String policyHex, String assetNameHex, String expected) {
    byte[] policyId = HEX.parseHex(policyHex);
    byte[] assetName = assetNameHex == null ? new byte[0] : HEX.parseHex(assetNameHex);
    assertEquals(expected, AssetFingerprint.of(policyId, assetName));
    // The AssetId overload must agree (it just concatenates the same way).
    assertEquals(expected, AssetFingerprint.of(new AssetId(policyId, assetName)));
  }

  @Test
  void rejectsNullArguments() {
    assertThrows(NullPointerException.class, () -> AssetFingerprint.of(null, new byte[0]));
    assertThrows(
        NullPointerException.class, () -> AssetFingerprint.of(new byte[28], (byte[]) null));
  }
}
