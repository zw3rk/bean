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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ConwayOutputCodec#decodeMultiAsset(CborReader, boolean, boolean)} duplicate
 * key handling in Conway ({@code preConway = false}) vs pre-Conway ({@code preConway = true})
 * ({@code Z-DUPASSET}).
 */
class ConwayOutputCodecTest {

  private static final String P1_HEX = "11111111111111111111111111111111111111111111111111111111";
  private static final byte[] P1 = HexFormat.of().parseHex(P1_HEX);

  private static CborReader reader(String h) {
    byte[] bytes = HexFormat.of().parseHex(h.replace(" ", ""));
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  @Test
  void rejectsDuplicateAssetNameInConwayMultiAsset() {
    // { P1 => { "a" => 100, "a" => 250 } }
    String cbor = "a1 581c " + P1_HEX + " a2 4161 1864 4161 18fa";

    assertThrows(
        CborException.class,
        () -> ConwayOutputCodec.decodeMultiAsset(reader(cbor), false, false, true));
    assertThrows(
        CborException.class,
        () -> ConwayOutputCodec.decodeMultiAsset(reader(cbor), true, false, true));
  }

  @Test
  void rejectsDuplicatePolicyIdInConwayMultiAsset() {
    // { P1 => { "a" => 100 }, P1 => { "b" => 250 } }
    String cbor = "a2 581c " + P1_HEX + " a1 4161 1864 581c " + P1_HEX + " a1 4162 18fa";

    assertThrows(
        CborException.class,
        () -> ConwayOutputCodec.decodeMultiAsset(reader(cbor), false, false, true));
    assertThrows(
        CborException.class,
        () -> ConwayOutputCodec.decodeMultiAsset(reader(cbor), true, false, true));
  }

  @Test
  void overwritesDuplicateAssetNameInPreConwayMultiAsset() {
    // { P1 => { "a" => 100, "a" => 250 } } -> Map.fromList keeps 250 (not 100 + 250 = 350).
    String dupAsset = "a1 581c " + P1_HEX + " a2 4161 1864 4161 18fa";
    MultiAsset ma = ConwayOutputCodec.decodeMultiAsset(reader(dupAsset), false, true, true);
    assertEquals(
        BigInteger.valueOf(250),
        ma.quantities().get(new AssetId(P1, new byte[] {0x61})),
        "pre-Conway Map.fromList keeps the last value (250), not the sum (350)");

    // { P1 => { "a" => 100, "a" => 0 } } -> 0 overwrites 100, then pruneZeroMultiAsset prunes it.
    String overwrittenByZero = "a1 581c " + P1_HEX + " a2 4161 1864 4161 00";
    MultiAsset pruned =
        ConwayOutputCodec.decodeMultiAsset(reader(overwrittenByZero), false, true, true);
    assertTrue(
        pruned.isEmpty(),
        "a later 0-quantity duplicate overwrites an earlier non-zero entry and is then pruned");

    // { P1 => { "a" => 100 }, P1 => { "b" => 250 } } -> outer Map.fromList replaces the inner map.
    String dupPolicy = "a2 581c " + P1_HEX + " a1 4161 1864 581c " + P1_HEX + " a1 4162 18fa";
    MultiAsset outerOverwritten =
        ConwayOutputCodec.decodeMultiAsset(reader(dupPolicy), false, true, true);
    assertNull(
        outerOverwritten.quantities().get(new AssetId(P1, new byte[] {0x61})),
        "earlier inner map for duplicate policyId is replaced by the later inner map");
    assertEquals(
        BigInteger.valueOf(250),
        outerOverwritten.quantities().get(new AssetId(P1, new byte[] {0x62})));
  }

  // AD80: a stored (at-rest) legacy output framed indefinite with an excess term reads like the
  // definite excess-term case: the output is returned, nothing throws on held bytes.
  @Test
  void ad80_atRestIndefiniteLegacyOutputWithExcessTermIsRead() {
    String addr = "581d61" + "22".repeat(28);
    String hash = "5820" + "33".repeat(32);
    String indef = "9f " + addr + " 1a000f4240 " + hash + " 01 ff";
    String indefNoExcess = "9f " + addr + " 1a000f4240 " + hash + " ff";
    String definiteExcess = "84 " + addr + " 1a000f4240 " + hash + " 01";
    for (String h : new String[] {indef, indefNoExcess, definiteExcess}) {
      byte[] b = HexFormat.of().parseHex(h.replace(" ", ""));
      assertEquals(1_000_000L, ConwayOutputCodec.decodeTxOutEntry(b).coin(), h);
    }
  }
}
