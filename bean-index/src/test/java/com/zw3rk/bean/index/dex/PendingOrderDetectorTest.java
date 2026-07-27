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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.dex.pending.PendingDexOrder;
import com.zw3rk.bean.dex.pending.PendingOrderDetector;
import com.zw3rk.bean.dex.pending.PendingOrderOutput;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Pending DEX-order detection: outputs at a known order/batcher script (rules 4/8). */
final class PendingOrderDetectorTest {

  /** A mainnet enterprise script address (type 0x71) with the given 28-byte payment credential. */
  private static byte[] scriptAddr(byte[] cred) {
    byte[] addr = new byte[29];
    addr[0] = 0x71;
    System.arraycopy(cred, 0, addr, 1, 28);
    return addr;
  }

  @Test
  void detectsAnOrderOutputAtTheV2OrderScript() {
    byte[] orderAddr = scriptAddr(HexFormat.of().parseHex(MinswapV2.ORDER_CRED_HEX));
    List<PendingDexOrder> orders =
        new PendingOrderDetector()
            .detect(
                List.of(
                    new PendingOrderOutput(
                        orderAddr, MultiAsset.EMPTY, 5_000_000L, Optional.empty())),
                "tx1");
    assertEquals(1, orders.size());
    assertEquals(Dex.MINSWAP_V2, orders.get(0).dex());
    assertEquals(0, orders.get(0).outputIndex());
    assertEquals(5_000_000L, orders.get(0).coin());
    assertEquals("tx1", orders.get(0).txId());
    assertTrue(orders.get(0).intent().isEmpty());
  }

  @Test
  void v2InlineOrderDatumStaysVisibleButUndecodedWithoutPoolContext() {
    byte[] orderAddr = scriptAddr(HexFormat.of().parseHex(MinswapV2.ORDER_CRED_HEX));
    byte[] inlineDatum =
        v2OrderDatum(new AssetId(MinswapV2.AUTHEN_POLICY, HexFormat.of().parseHex("12345678")));
    Transaction tx =
        Fixtures.tx(
            0x11,
            List.of(),
            List.of(
                new Transaction.Output(
                    orderAddr,
                    new Transaction.Value(
                        5_000_000L,
                        KalxasFixtures.toLedger(
                            new MultiAsset(
                                Map.of(tradedAsset(), BigInteger.valueOf(99_000L))))),
                    0,
                    0,
                    null,
                    new Transaction.Output.OutputDatum(null, inlineDatum))));

    PendingDexOrder order = new PendingOrderTransactionDetector().detect(tx, "tx-v2-inline").get(0);

    assertEquals(Dex.MINSWAP_V2, order.dex());
    assertEquals(BigInteger.valueOf(99_000L), order.value().quantities().get(tradedAsset()));
    assertArrayEquals(inlineDatum, order.datum().orElseThrow());
    assertTrue(
        order.intent().isEmpty(),
        "V2 intent must not be guessed from order value without LP asset pool-pair context");
  }

  @Test
  void aNonOrderTransactionYieldsNothing() {
    Transaction tx =
        Fixtures.tx(
            0x20,
            List.of(),
            List.of(Fixtures.adaOut(Fixtures.baseAddress(0x01, 0x02), 1_000_000L)));
    assertTrue(new PendingOrderTransactionDetector().detect(tx, "tx2").isEmpty());
  }

  private static byte[] v2OrderDatum(AssetId lpAsset) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(9);
    writeIgnoredAddress(w);
    writeIgnoredAddress(w);
    w.writeTag(122).writeArrayHeader(0);
    writeIgnoredAddress(w);
    w.writeTag(122).writeArrayHeader(0);
    writeAsset(w, Optional.of(lpAsset));
    writeConstr(w, 0, 2);
    writeUIntTuple(w, 1_000_000L);
    writeUIntTuple(w, 1L);
    w.writeUInt(2_000_000L);
    w.writeTag(122).writeArrayHeader(0);
    return w.toByteArray();
  }

  private static AssetId tradedAsset() {
    return new AssetId(
        HexFormat.of().parseHex("01010101010101010101010101010101010101010101010101010101"),
        HexFormat.of().parseHex("544f4b454e"));
  }

  private static void writeIgnoredAddress(CborWriter w) {
    w.writeTag(121).writeArrayHeader(0);
  }

  private static void writeAsset(CborWriter w, Optional<AssetId> asset) {
    w.writeTag(121).writeArrayHeader(2);
    if (asset.isEmpty()) {
      w.writeBytes(new byte[0]).writeBytes(new byte[0]);
    } else {
      w.writeBytes(asset.get().policyId()).writeBytes(asset.get().assetName());
    }
  }

  private static void writeUIntTuple(CborWriter w, long amount) {
    w.writeArrayHeader(3);
    w.writeBytes(new byte[0]).writeBytes(new byte[0]).writeUInt(amount);
  }

  private static void writeConstr(CborWriter w, long alternative, long fields) {
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(fields);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(fields);
    }
  }
}
