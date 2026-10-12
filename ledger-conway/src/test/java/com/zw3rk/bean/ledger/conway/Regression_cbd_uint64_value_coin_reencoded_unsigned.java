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

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * A {@code value} coin of 2^63 or more is a {@code Word64} the decoder accepts (cardano-ledger
 * {@code a8202cd7f3}, eras/mary/impl/.../Mary/Value.hs:299-303, {@code decodeWord64}). bean keeps
 * the raw 64 bits in a {@code long}; the canonical re-encoding must write them back as the unsigned
 * integer they are, not as a negative one. Mirrors the dataset rule {@code value}
 * (conway:value/valid/00004-8f53011f531e44f7 shape: an ada-only coin of 2^63).
 */
final class Regression_cbd_uint64_value_coin_reencoded_unsigned {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void aCoinOfTwoPow63IsWrittenUnsigned() {
    assertEquals(
        "1b8000000000000000",
        HEX.formatHex(MaryValueEncoder.encode(Transaction.Value.ada(Long.MIN_VALUE))));
  }

  @Test
  void aCoinOfUint64MaxIsWrittenUnsigned() {
    assertEquals(
        "1bffffffffffffffff", HEX.formatHex(MaryValueEncoder.encode(Transaction.Value.ada(-1L))));
  }

  @Test
  void aLargeCoinWithAssetsIsWrittenUnsignedInThePairForm() {
    MultiAsset assets =
        new MultiAsset(
            java.util.Map.of(
                new AssetId(new byte[28], new byte[] {0x41}), java.math.BigInteger.valueOf(7)));
    byte[] encoded = MaryValueEncoder.encode(new Transaction.Value(Long.MIN_VALUE, assets));
    String hex = HEX.formatHex(encoded);
    assertEquals("821b8000000000000000", hex.substring(0, 20), hex);
  }

  @Test
  void anOrdinaryCoinIsUnchanged() {
    assertEquals("00", HEX.formatHex(MaryValueEncoder.encode(Transaction.Value.ada(0))));
    assertEquals(
        "1a002dc6c0", HEX.formatHex(MaryValueEncoder.encode(Transaction.Value.ada(3_000_000))));
    assertEquals(
        "1b7fffffffffffffff",
        HEX.formatHex(MaryValueEncoder.encode(Transaction.Value.ada(Long.MAX_VALUE))));
  }
}
