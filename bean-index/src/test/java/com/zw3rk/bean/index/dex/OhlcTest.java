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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** OHLC candle aggregation from a pair's trade stream (rules 4/8). */
final class OhlcTest {

  private static final AssetId MIN = new AssetId(new byte[28], "MIN".getBytes(UTF_8));

  /**
   * A buy: {@code adaIn} ADA paid in, {@code tokenOut} MIN out → price = adaIn/tokenOut ADA/token.
   */
  private static DexTrade buy(long slot, long adaIn, long tokenOut) {
    return new DexTrade(
        Dex.MINSWAP_V1,
        "p",
        Optional.empty(),
        BigInteger.valueOf(adaIn),
        Optional.of(MIN),
        BigInteger.valueOf(tokenOut),
        slot,
        slot,
        "tx" + slot);
  }

  @Test
  void bucketsTradesIntoOhlcCandles() {
    List<Candle> candles =
        Ohlc.candles(
            List.of(
                buy(100, 100, 10), // bucket 0: price 10, vol 100
                buy(150, 100, 5), //  bucket 0: price 20, vol 100
                buy(250, 100, 8)), // bucket 200: price 12.5, vol 100
            200);

    assertEquals(2, candles.size());
    Candle c0 = candles.get(0);
    assertEquals(0, c0.bucketStart());
    assertEquals(10.0, c0.open(), 1e-9, "first trade in bucket");
    assertEquals(20.0, c0.high(), 1e-9);
    assertEquals(10.0, c0.low(), 1e-9);
    assertEquals(20.0, c0.close(), 1e-9, "last trade in bucket");
    assertEquals(BigInteger.valueOf(200), c0.volumeAda());
    assertEquals(2, c0.trades());

    Candle c1 = candles.get(1);
    assertEquals(200, c1.bucketStart());
    assertEquals(12.5, c1.open(), 1e-9);
    assertEquals(12.5, c1.close(), 1e-9);
    assertEquals(BigInteger.valueOf(100), c1.volumeAda());
    assertEquals(1, c1.trades());
  }

  @Test
  void singleTradeIsAFlatCandle() {
    Candle c = Ohlc.candles(List.of(buy(50, 90, 9)), 100).get(0);
    assertEquals(10.0, c.open(), 1e-9);
    assertEquals(10.0, c.high(), 1e-9);
    assertEquals(10.0, c.low(), 1e-9);
    assertEquals(10.0, c.close(), 1e-9);
  }

  @Test
  void emptyTradesGiveNoCandles() {
    assertTrue(Ohlc.candles(List.of(), 100).isEmpty());
  }

  @Test
  void nonPositiveIntervalRejected() {
    assertThrows(IllegalArgumentException.class, () -> Ohlc.candles(List.of(), 0));
  }
}
