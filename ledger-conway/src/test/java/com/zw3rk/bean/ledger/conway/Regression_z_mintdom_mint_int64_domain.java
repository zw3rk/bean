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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression test for Z-MINTDOM: {@link ConwayOutputCodec#decodeMultiAsset} must enforce the signed
 * {@code Int64} domain ({@code [-2^63, 2^63 - 1]}) on {@code mint} quantities (and non-zero in
 * Conway), matching {@code decodeMultiAsset decodeIntegerBounded64} in {@code cardano-ledger}
 * ({@code eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:295-391} at {@code a8202cd7f3}), while
 * continuing to accept the full unsigned {@code Word64} positive domain ({@code [1, 2^64 - 1]} in
 * Conway) on transaction output multi-assets.
 */
final class Regression_z_mintdom_mint_int64_domain {

  private static final byte[] POLICY =
      HexFormat.of().parseHex("11111111111111111111111111111111111111111111111111111111");
  private static final byte[] ASSET_A = new byte[] {0x41};
  private static final AssetId ASSET_ID = new AssetId(POLICY, ASSET_A);

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  private static byte[] mintMap(String amountHex) {
    return hex(
        "a1 581c 11111111111111111111111111111111111111111111111111111111 a1 4141 " + amountHex);
  }

  private static byte[] mintBody(String amountHex) {
    return hex(
        "a4"
            + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
            + "01 81 82 581d60" + "00".repeat(28) + " 1a000dbba0"
            + "02 1a000186a0"
            + "09 a1 581c 11111111111111111111111111111111111111111111111111111111"
            + "      a1 4141 "
            + amountHex);
  }

  private static byte[] outputAssetBody(String amountHex) {
    return hex(
        "a3"
            + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
            + "01 81 82 581d60" + "00".repeat(28) + " 82 1a000dbba0"
            + "   a1 581c 11111111111111111111111111111111111111111111111111111111"
            + "      a1 4141 "
            + amountHex
            + "02 1a000186a0");
  }

  @Test
  void rejectsMintQuantityAboveInt64Max() {
    for (String amountHex : new String[] {"1b 8000000000000000", "1b ffffffffffffffff"}) {
      byte[] body = mintBody(amountHex);
      assertThrows(CborException.class, () -> ConwayTx.decodeBody(body, false));
      assertThrows(CborException.class, () -> ConwayTx.decodeBody(body, true));
      byte[] map = mintMap(amountHex);
      assertThrows(
          CborException.class,
          () ->
              ConwayOutputCodec.decodeMultiAsset(
                  new CborReader(MemorySegment.ofArray(map)), true, false, true));
      assertThrows(
          CborException.class,
          () ->
              ConwayOutputCodec.decodeMultiAsset(
                  new CborReader(MemorySegment.ofArray(map)), true, true, true));
    }
  }

  @Test
  void rejectsMintQuantityBelowInt64Min() {
    for (String amountHex : new String[] {"3b 8000000000000000", "3b ffffffffffffffff"}) {
      byte[] body = mintBody(amountHex);
      assertThrows(CborException.class, () -> ConwayTx.decodeBody(body, false));
      assertThrows(CborException.class, () -> ConwayTx.decodeBody(body, true));
      byte[] map = mintMap(amountHex);
      assertThrows(
          CborException.class,
          () ->
              ConwayOutputCodec.decodeMultiAsset(
                  new CborReader(MemorySegment.ofArray(map)), true, false, true));
      assertThrows(
          CborException.class,
          () ->
              ConwayOutputCodec.decodeMultiAsset(
                  new CborReader(MemorySegment.ofArray(map)), true, true, true));
    }
  }

  @Test
  void rejectsZeroMintInConwayAndPrunesInPreConway() {
    byte[] body = mintBody("00");
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body, false));
    MultiAsset preConwayMint =
        ConwayOutputCodec.decodeMultiAsset(
            new CborReader(MemorySegment.ofArray(mintMap("00"))), true, true, true);
    assertTrue(preConwayMint.isEmpty());
  }

  @Test
  void acceptsSignedInt64BoundariesForMint() {
    Transaction maxMintTx = ConwayTx.decodeBody(mintBody("1b 7fffffffffffffff"), false);
    assertEquals(BigInteger.valueOf(Long.MAX_VALUE), maxMintTx.mint().quantities().get(ASSET_ID));

    Transaction minMintTx = ConwayTx.decodeBody(mintBody("3b 7fffffffffffffff"), false);
    assertEquals(BigInteger.valueOf(Long.MIN_VALUE), minMintTx.mint().quantities().get(ASSET_ID));
  }

  @Test
  void acceptsUnsignedWord64ForOutputAssetsAndRejectsZeroOrNegative() {
    BigInteger twoPow63 = BigInteger.ONE.shiftLeft(63);
    BigInteger maxWord64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

    Transaction txTwoPow63 = ConwayTx.decodeBody(outputAssetBody("1b 8000000000000000"), false);
    assertEquals(
        twoPow63, txTwoPow63.outputs().getFirst().value().multiAsset().quantities().get(ASSET_ID));

    Transaction txMaxWord64 = ConwayTx.decodeBody(outputAssetBody("1b ffffffffffffffff"), false);
    assertEquals(
        maxWord64,
        txMaxWord64.outputs().getFirst().value().multiAsset().quantities().get(ASSET_ID));

    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(outputAssetBody("00"), false));
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(outputAssetBody("20"), false));
  }
}
