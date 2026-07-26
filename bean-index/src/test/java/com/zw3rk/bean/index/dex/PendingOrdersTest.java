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

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Pending-swap overlay: stream-event shaping + confirmed-vs-pending reconciliation (rules 4/8). */
final class PendingOrdersTest {

  private static PendingDexOrder order(String txId, int idx, long coin) {
    return new PendingDexOrder(Dex.MINSWAP_V2, txId, idx, MultiAsset.EMPTY, coin, Optional.empty());
  }

  private static PendingDexOrder orderWithIntent(String txId, int idx, long coin) {
    AssetId token = new AssetId(new byte[28], new byte[] {0x01, 0x02});
    DexOrderIntent intent =
        DexOrderIntent.swapExactIn(
            Optional.empty(),
            DexOrderIntent.AssetAmount.ada(BigInteger.valueOf(5_000_000L)),
            DexOrderIntent.AssetAmount.nativeAsset(token, BigInteger.valueOf(42L)));
    return new PendingDexOrder(
        Dex.MINSWAP_V1, txId, idx, MultiAsset.EMPTY, coin, Optional.empty(), Optional.of(intent));
  }

  @Test
  void shapesAPendingStreamEvent() {
    String e = PendingOrders.eventJson("preview", order("tx1", 0, 5_000_000L));
    assertTrue(e.contains("\"network\":\"preview\""));
    assertTrue(e.contains("\"status\":\"pending\""));
    assertTrue(e.contains("\"dex\":\"MINSWAP_V2\""));
    assertTrue(e.contains("\"tx_id\":\"tx1\""));
    assertTrue(e.contains("\"output_index\":0"));
    assertTrue(e.contains("\"coin\":5000000"));
  }

  @Test
  void shapesTimestampedPendingStreamEvent() {
    String e =
        PendingOrders.eventJson("preview", order("tx1", 0, 5_000_000L), 1_782_691_200_123_456_789L);
    assertTrue(e.contains("\"last_seen\":\"2026-06-29T00:00:00.123456789Z\""));
  }

  @Test
  void shapesPendingStreamEventWithDecodedIntent() {
    String e = PendingOrders.eventJson("mainnet", orderWithIntent("tx2", 1, 9_000_000L));
    assertTrue(e.contains("\"intent\":{"));
    assertTrue(e.contains("\"kind\":\"swap_exact_in\""));
    assertTrue(e.contains("\"offer\":{\"asset\":\"lovelace\",\"amount\":\"5000000\"}"));
    assertTrue(
        e.contains(
            "\"minimum_receive\":{\"asset\":\""
                + "00000000000000000000000000000000000000000000000000000000.0102"
                + "\",\"amount\":\"42\"}"));
  }

  @Test
  void shapesAFilledStreamEvent() {
    String e = PendingOrders.eventJson("preview", order("tx1", 0, 5_000_000L), "filled");
    assertTrue(e.contains("\"network\":\"preview\""));
    assertTrue(e.contains("\"status\":\"filled\""));
    assertTrue(e.contains("\"tx_id\":\"tx1\""));
  }

  @Test
  void reconcilesFilledVsOpenByConsumedOutput() {
    PendingDexOrder o1 = order("tx1", 0, 1_000_000L); // key tx1#0 — consumed by a batcher
    PendingDexOrder o2 = order("tx2", 1, 2_000_000L); // key tx2#1 — still open
    PendingOrders.Reconciliation r = PendingOrders.reconcile(List.of(o1, o2), Set.of("tx1#0"));
    assertEquals(List.of(o1), r.filled(), "the consumed order is filled");
    assertEquals(List.of(o2), r.open(), "the unconsumed order is still open");
  }

  @Test
  void emptyConsumedSetLeavesAllOpen() {
    PendingDexOrder o = order("tx9", 0, 1L);
    PendingOrders.Reconciliation r = PendingOrders.reconcile(List.of(o), Set.of());
    assertTrue(r.filled().isEmpty());
    assertEquals(List.of(o), r.open());
  }

  @Test
  void ledgerInputKeysUseTypedFieldsNotInputRendering() {
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) 0x5a);
    Transaction.Input input = new Transaction.Input(txId, 7);

    assertEquals(HexFormat.of().formatHex(txId) + "#7", PendingOrders.key(txId, 7));
    assertEquals(HexFormat.of().formatHex(txId) + "#7", PendingOrders.key(input));
  }
}
