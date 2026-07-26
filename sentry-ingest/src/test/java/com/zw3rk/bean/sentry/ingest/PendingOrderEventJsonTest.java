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
package com.zw3rk.bean.sentry.ingest;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.dex.pending.DexOrderIntent;
import com.zw3rk.bean.dex.pending.PendingDexOrder;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Positive and escaping vectors for the sentry-owned pending-order JSON adapter. */
final class PendingOrderEventJsonTest {

  @Test
  void shapesTimestampedPendingAndFilledEvents() {
    PendingDexOrder order =
        new PendingDexOrder(
            Dex.MINSWAP_V2, "tx1", 0, MultiAsset.EMPTY, 5_000_000L, Optional.empty());

    String pending = PendingOrderEventJson.pending("preview", order, 1_782_691_200_123_456_789L);
    String filled =
        PendingOrderEventJson.event("preview", order, "filled", 1_782_691_201_000_000_000L);

    assertTrue(pending.contains("\"network\":\"preview\""));
    assertTrue(pending.contains("\"status\":\"pending\""));
    assertTrue(pending.contains("\"dex\":\"MINSWAP_V2\""));
    assertTrue(pending.contains("\"tx_id\":\"tx1\""));
    assertTrue(pending.contains("\"last_seen\":\"2026-06-29T00:00:00.123456789Z\""));
    assertTrue(filled.contains("\"status\":\"filled\""));
  }

  @Test
  void rendersDecodedIntentAndEscapesTransportStrings() {
    AssetId token = new AssetId(new byte[28], new byte[] {0x01, 0x02});
    DexOrderIntent intent =
        DexOrderIntent.swapExactIn(
            Optional.empty(),
            DexOrderIntent.AssetAmount.ada(BigInteger.valueOf(5_000_000L)),
            DexOrderIntent.AssetAmount.nativeAsset(token, BigInteger.valueOf(42)));
    PendingDexOrder order =
        new PendingDexOrder(
            Dex.MINSWAP_V1,
            "tx\"\\\n",
            1,
            MultiAsset.EMPTY,
            9_000_000L,
            Optional.empty(),
            Optional.of(intent));

    String event = PendingOrderEventJson.pending("main\nnet", order, 0);

    assertTrue(event.contains("\"network\":\"main\\nnet\""));
    assertTrue(event.contains("\"tx_id\":\"tx\\\"\\\\\\n\""));
    assertTrue(event.contains("\"intent\":{"));
    assertTrue(event.contains("\"offer\":{\"asset\":\"lovelace\",\"amount\":\"5000000\"}"));
    assertTrue(
        event.contains(
            "\"minimum_receive\":{\"asset\":\""
                + "00000000000000000000000000000000000000000000000000000000.0102"
                + "\",\"amount\":\"42\"}"));
  }
}
