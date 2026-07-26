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
package com.zw3rk.bean.index.dex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.dex.pending.DexOrderIntent;
import com.zw3rk.bean.dex.pending.MinswapV1OrderDef;
import com.zw3rk.bean.dex.pending.PendingDexOrder;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Minswap V1 order-datum decoding for the pending-order overlay. */
final class MinswapV1OrderDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final MinswapV1OrderDef DEF = new MinswapV1OrderDef();
  private static final BigInteger BATCHER_FEE = BigInteger.valueOf(2_000_000L);
  private static final BigInteger DEPOSIT_ADA = BigInteger.valueOf(2_000_000L);
  private static final AssetId TOKEN =
      new AssetId(
          HEX.parseHex("25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2"),
          HEX.parseHex("544f4b454e"));

  @Test
  void decodesAdaToTokenSwapExactIn() {
    long amountIn = 5_000_000L;
    byte[] datum = orderDatum(0, asset(Optional.of(TOKEN)), 1_234L, BATCHER_FEE, DEPOSIT_ADA);

    DexOrderIntent intent =
        DEF.decodeOrderIntent(MultiAsset.EMPTY, amountIn + 4_000_000L, datum).orElseThrow();

    assertEquals("swap_exact_in", intent.kind());
    assertTrue(intent.offer().isAda());
    assertEquals(BigInteger.valueOf(amountIn), intent.offer().amount());
    assertEquals(TOKEN, intent.minimumReceive().asset().orElseThrow());
    assertEquals(BigInteger.valueOf(1_234L), intent.minimumReceive().amount());
  }

  @Test
  void decodesTokenToAdaSwapExactOut() {
    byte[] datum = orderDatum(1, asset(Optional.empty()), 3_000_000L, BATCHER_FEE, DEPOSIT_ADA);
    MultiAsset value = new MultiAsset(Map.of(TOKEN, BigInteger.valueOf(99_000L)));

    DexOrderIntent intent = DEF.decodeOrderIntent(value, 4_000_000L, datum).orElseThrow();

    assertEquals("swap_exact_out", intent.kind());
    assertEquals(TOKEN, intent.offer().asset().orElseThrow());
    assertEquals(BigInteger.valueOf(99_000L), intent.offer().amount());
    assertTrue(intent.minimumReceive().isAda());
    assertEquals(BigInteger.valueOf(3_000_000L), intent.minimumReceive().amount());
  }

  @Test
  void nonSwapOrAmbiguousOrdersDecodeToEmpty() {
    assertTrue(
        DEF.decodeOrderIntent(
                MultiAsset.EMPTY,
                5_000_000L,
                orderDatum(2, asset(Optional.of(TOKEN)), 1, BATCHER_FEE, DEPOSIT_ADA))
            .isEmpty());
    assertTrue(DEF.decodeOrderIntent(MultiAsset.EMPTY, 5_000_000L, new byte[] {0x01}).isEmpty());
    assertTrue(
        DEF.decodeOrderIntent(
                new MultiAsset(
                    Map.of(
                        TOKEN,
                        BigInteger.ONE,
                        new AssetId(new byte[28], new byte[] {0x01}),
                        BigInteger.ONE)),
                4_000_000L,
                orderDatum(0, asset(Optional.empty()), 1, BATCHER_FEE, DEPOSIT_ADA))
            .isEmpty());
  }

  @Test
  void nonPositiveSwapAmountsDecodeToEmpty() {
    assertTrue(
        DEF.decodeOrderIntent(
                MultiAsset.EMPTY,
                5_000_000L,
                orderDatum(0, asset(Optional.of(TOKEN)), 0, BATCHER_FEE, DEPOSIT_ADA))
            .isEmpty());
    assertTrue(
        DEF.decodeOrderIntent(
                MultiAsset.EMPTY,
                BATCHER_FEE.longValueExact() + DEPOSIT_ADA.longValueExact(),
                orderDatum(0, asset(Optional.of(TOKEN)), 1, BATCHER_FEE, DEPOSIT_ADA))
            .isEmpty());
    assertTrue(
        DEF.decodeOrderIntent(
                new MultiAsset(Map.of(TOKEN, BigInteger.ZERO)),
                4_000_000L,
                orderDatum(1, asset(Optional.empty()), 1, BATCHER_FEE, DEPOSIT_ADA))
            .isEmpty());
  }

  @Test
  void detectorAttachesDecodedIntentWhenDatumIsInline() {
    byte[] orderAddr = scriptAddr(HEX.parseHex(MinswapV1.ORDER_CRED_HEX));
    byte[] datum = orderDatum(0, asset(Optional.of(TOKEN)), 1_234L, BATCHER_FEE, DEPOSIT_ADA);
    Transaction tx =
        Fixtures.tx(
            0x60,
            List.of(),
            List.of(
                Fixtures.datumOut(
                    orderAddr, 9_000_000L, new Transaction.Output.OutputDatum(null, datum))));

    PendingDexOrder order = new PendingOrderTransactionDetector().detect(tx, "tx-minswap").get(0);

    assertEquals(Dex.MINSWAP_V1, order.dex());
    assertTrue(order.intent().isPresent());
    assertEquals(BigInteger.valueOf(5_000_000L), order.intent().orElseThrow().offer().amount());
  }

  private static byte[] orderDatum(
      long stepAlt,
      byte[] desiredAsset,
      long receiveAmount,
      BigInteger batcherFee,
      BigInteger depositAda) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(6);
    writeIgnoredAddress(w);
    writeIgnoredAddress(w);
    w.writeTag(122).writeArrayHeader(0);
    writeConstr(w, stepAlt, 2);
    w.writeEncoded(desiredAsset);
    w.writeUInt(receiveAmount);
    w.writeUInt(batcherFee.longValueExact());
    w.writeUInt(depositAda.longValueExact());
    return w.toByteArray();
  }

  private static byte[] asset(Optional<AssetId> asset) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(2);
    if (asset.isEmpty()) {
      w.writeBytes(new byte[0]).writeBytes(new byte[0]);
    } else {
      w.writeBytes(asset.get().policyId()).writeBytes(asset.get().assetName());
    }
    return w.toByteArray();
  }

  private static void writeIgnoredAddress(CborWriter w) {
    w.writeTag(121).writeArrayHeader(0);
  }

  private static void writeConstr(CborWriter w, long alternative, long fields) {
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(fields);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(fields);
    }
  }

  private static byte[] scriptAddr(byte[] cred) {
    byte[] addr = new byte[29];
    addr[0] = 0x71;
    System.arraycopy(cred, 0, addr, 1, 28);
    return addr;
  }
}
