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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Shared DEX per-block step used by export and live tracking paths. */
final class DexBlockStepTest {

  private static final byte[] TOKEN = tokenPolicy();

  @Test
  void firstPoolSightingEmitsStateButNoReserveDeltaTrade() {
    DexBlockStep step = new DexBlockStep(DexRegistry.mainnet());
    Map<String, PoolState> prevPool = new HashMap<>();

    DexBlockStep.Result result = step.apply(poolBlock(100, 0xA1, 1, 0x10, 1000, 100), prevPool);

    assertEquals(1, result.pools().size());
    assertTrue(result.contextTrades().isEmpty());
    assertTrue(result.reserveDeltaTrades().isEmpty());
    assertTrue(result.swaps().isEmpty());
    assertEquals(1, result.poolTransitions().size());
    assertNull(result.poolTransitions().getFirst().previous());
    assertEquals(result.pools().getFirst(), result.poolTransitions().getFirst().current());
    assertEquals(
        result.pools().getFirst(), prevPool.get(result.poolTransitions().getFirst().poolId()));
  }

  @Test
  void secondPoolStateEmitsOneReserveDeltaTrade() {
    DexBlockStep step = new DexBlockStep(DexRegistry.mainnet());
    Map<String, PoolState> prevPool = new HashMap<>();

    step.apply(poolBlock(100, 0xA1, 1, 0x10, 1000, 100), prevPool);
    DexBlockStep.Result result = step.apply(poolBlock(200, 0xB2, 2, 0x20, 1100, 91), prevPool);

    assertEquals(1, result.pools().size());
    assertEquals(1, result.reserveDeltaTrades().size());
    assertEquals(result.reserveDeltaTrades(), result.swaps());
    assertEquals(BigInteger.valueOf(100), result.swaps().getFirst().adaVolume().orElseThrow());
    assertEquals(1, result.poolTransitions().size());
    assertEquals(result.pools().getFirst(), result.poolTransitions().getFirst().current());
  }

  @Test
  void contextOnlyDexEmitsContextTradeWithoutReserveFallback() {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    DexBlockStep step =
        new DexBlockStep(
            new DexRegistry(List.of(new MinswapV1(), new MinswapV2(), new SundaeSwapV3())),
            c.index(),
            DexTransactionContextTradeDecoders.sundaeSwapV3(),
            DexTransactionContextOrderBookFillDecoders.none());
    Map<String, PoolState> prevPool = new HashMap<>();

    step.apply(previousSundaePoolBlock(c), prevPool);
    DexBlockStep.Result result = step.apply(c.block(), prevPool);

    assertEquals(1, result.pools().size());
    assertEquals(1, result.contextTrades().size());
    assertTrue(result.reserveDeltaTrades().isEmpty(), "context-only DEX must not fall back");
    assertEquals(result.contextTrades(), result.swaps());
    assertEquals(Dex.SUNDAESWAP_V3, result.swaps().getFirst().dex());
  }

  @Test
  void throwingContextDecoderFailsClosed() {
    DexBlockStep step =
        new DexBlockStep(
            DexRegistry.mainnet(),
            new InMemoryIndex(),
            List.of(
                (slot, blockNo, tx, projected, index) -> {
                  throw new IllegalStateException("bad context");
                }),
            DexTransactionContextOrderBookFillDecoders.none());

    DexBlockStep.Result result =
        step.apply(poolBlock(100, 0xA1, 1, 0x10, 1000, 100), new HashMap<>());

    assertEquals(1, result.pools().size());
    assertTrue(result.contextTrades().isEmpty());
    assertTrue(result.swaps().isEmpty());
  }

  private static byte[] tokenPolicy() {
    byte[] p = new byte[28];
    p[0] = (byte) 0xCC;
    return p;
  }

  private static IngestBlock poolBlock(
      long slot, int hashFill, long blockNo, int txid, long ada, long min) {
    MultiAsset value =
        new MultiAsset(
            Map.of(
                new AssetId(MinswapV1.POOL_NFT_POLICY, "p".getBytes(UTF_8)),
                BigInteger.ONE,
                new AssetId(TOKEN, "MIN".getBytes(UTF_8)),
                BigInteger.valueOf(min)));
    Transaction.Output out = Fixtures.assetOut(Fixtures.baseAddress(0x09, 0x09), ada, value);
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(txid, List.of(), List.of(out)))));
  }

  private static IngestBlock previousSundaePoolBlock(SundaeSwapV3FixtureSupport.Case c) {
    Match match = c.pool().match();
    Transaction.Output out =
        new Transaction.Output(
            match.address(),
            new Transaction.Value(match.coin(), KalxasFixtures.toLedger(match.assets())),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, c.pool().inlineDatum()));
    return new IngestBlock(
        Fixtures.point(c.scoop().slot() - 1, 0x51),
        c.scoop().blockNo() - 1,
        List.of(Fixtures.btx(Fixtures.tx(0x51, List.of(), List.of(out)))));
  }
}
