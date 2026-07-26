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
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Rollback-aware DEX pool tracking: latest state per pool + undo on rollback (rules 4/8/9). */
final class DexPoolTrackerTest {

  private static final byte[] TOKEN = tokenPolicy();

  private static byte[] tokenPolicy() {
    byte[] p = new byte[28];
    p[0] = (byte) 0xCC;
    return p;
  }

  private static String hex(String poolId) {
    return HexFormat.of().formatHex(poolId.getBytes(UTF_8));
  }

  /** A block holding one Minswap V1 ADA/X pool UTxO (ada reserve = coin, X reserve = value). */
  private static IngestBlock poolBlock(
      long slot, int hashFill, long blockNo, int txid, String poolId, long ada, long reserveX) {
    MultiAsset value =
        new MultiAsset(
            Map.of(
                new AssetId(MinswapV1.POOL_NFT_POLICY, poolId.getBytes(UTF_8)),
                BigInteger.ONE,
                new AssetId(TOKEN, "X".getBytes(UTF_8)),
                BigInteger.valueOf(reserveX)));
    Transaction.Output out = Fixtures.assetOut(Fixtures.baseAddress(0x09, 0x09), ada, value);
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(txid, List.of(), List.of(out)))));
  }

  private static IngestBlock v1AndV2CollisionBlock() {
    byte[] poolId = "p".getBytes(UTF_8);
    Transaction.Output v1 =
        Fixtures.assetOut(
            Fixtures.baseAddress(0x09, 0x09),
            1_000_000L,
            new MultiAsset(
                Map.of(
                    new AssetId(MinswapV1.POOL_NFT_POLICY, poolId),
                    BigInteger.ONE,
                    new AssetId(TOKEN, "X".getBytes(UTF_8)),
                    BigInteger.valueOf(100))));
    Transaction.Output v2 =
        Fixtures.assetOut(
            minswapV2PoolAddress(),
            2_000_000L,
            new MultiAsset(
                Map.of(
                    new AssetId(MinswapV2.AUTHEN_POLICY, MinswapV2.MSP),
                    BigInteger.ONE,
                    new AssetId(MinswapV2.AUTHEN_POLICY, poolId),
                    BigInteger.valueOf(500),
                    new AssetId(TOKEN, "Y".getBytes(UTF_8)),
                    BigInteger.valueOf(200))));
    return new IngestBlock(
        Fixtures.point(100, 0xA1),
        1,
        List.of(Fixtures.btx(Fixtures.tx(0x10, List.of(), List.of(v1, v2)))));
  }

  @Test
  void tracksLatestThenRollsBackToPriorState() {
    DexPoolTracker t = new DexPoolTracker();
    IndexPoint p1 = Fixtures.point(100, 0xA1);

    t.apply(poolBlock(100, 0xA1, 1, 0x10, "p1", 2_000_000L, 1000));
    PoolState s1 = t.latest(hex("p1")).orElseThrow();
    assertEquals(Dex.MINSWAP_V1, s1.dex());
    assertTrue(s1.isAdaA());
    assertEquals(BigInteger.valueOf(2_000_000L), s1.reserveA(), "ADA reserve = coin");
    assertEquals(BigInteger.valueOf(1000), s1.reserveB());

    // Block 2: a swap moved the reserves.
    t.apply(poolBlock(200, 0xB2, 2, 0x20, "p1", 3_000_000L, 1500));
    assertEquals(BigInteger.valueOf(1500), t.latest(hex("p1")).orElseThrow().reserveB());

    t.rollbackTo(p1); // undo block 2
    assertEquals(
        BigInteger.valueOf(1000),
        t.latest(hex("p1")).orElseThrow().reserveB(),
        "rolled back to the block-1 pool state");

    t.rollbackToOrigin();
    assertTrue(t.latest(hex("p1")).isEmpty());
    assertEquals(0, t.poolCount());
  }

  @Test
  void rollbackOnlyRevertsPoolsAfterTheTarget() {
    DexPoolTracker t = new DexPoolTracker();
    t.apply(poolBlock(100, 0xA1, 1, 0x10, "A", 1_000_000L, 100)); // block 1: pool A
    t.apply(poolBlock(200, 0xB2, 2, 0x20, "B", 2_000_000L, 200)); // block 2: pool B

    t.rollbackTo(Fixtures.point(100, 0xA1)); // undo block 2 only
    assertTrue(t.latest(hex("A")).isPresent(), "pool A (block 1) survives");
    assertTrue(t.latest(hex("B")).isEmpty(), "pool B (block 2) is rolled back");
    assertEquals(1, t.poolCount());
  }

  @Test
  void poolIdsAreDexLocalSoCrossDexCollisionsDoNotOverwrite() {
    DexPoolTracker t = new DexPoolTracker();
    t.apply(v1AndV2CollisionBlock());

    assertEquals(2, t.poolCount(), "same pool_id bytes on two DEXs remain distinct");
    assertTrue(t.allLatest().stream().anyMatch(p -> p.dex() == Dex.MINSWAP_V1));
    assertTrue(t.allLatest().stream().anyMatch(p -> p.dex() == Dex.MINSWAP_V2));
  }

  @Test
  void snapshotRoundTripsLatestPoolsWithEmptyRollbackJournal() {
    DexPoolTracker t = new DexPoolTracker();
    t.apply(poolBlock(100, 0xA1, 1, 0x10, "p1", 2_000_000L, 1000));
    t.apply(poolBlock(200, 0xB2, 2, 0x20, "p1", 3_000_000L, 1500));
    IndexPoint baseline = t.tip().orElseThrow();

    DexPoolTracker restored = new DexPoolTracker();
    restored.restore(t.snapshot());
    assertEquals(t.tip(), restored.tip());
    assertEquals(t.poolCount(), restored.poolCount());
    assertEquals(BigInteger.valueOf(1500), restored.latest(hex("p1")).orElseThrow().reserveB());

    restored.apply(poolBlock(300, 0xC3, 3, 0x30, "p1", 4_000_000L, 1800));
    restored.rollbackTo(baseline);
    assertEquals(BigInteger.valueOf(1500), restored.latest(hex("p1")).orElseThrow().reserveB());
    assertThrows(
        IllegalArgumentException.class, () -> restored.rollbackTo(Fixtures.point(100, 0xA1)));
    assertEquals(BigInteger.valueOf(1500), restored.latest(hex("p1")).orElseThrow().reserveB());
  }

  private static byte[] minswapV2PoolAddress() {
    byte[] credential = HexFormat.of().parseHex(MinswapV2.POOL_CRED_HEX);
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(credential, 0, address, 1, credential.length);
    Arrays.fill(address, 29, address.length, (byte) 0x07);
    return address;
  }

  @Test
  void subscribeFoldsBusEvents() {
    ChainEventBus bus = new ChainEventBus();
    DexPoolTracker t = new DexPoolTracker();
    t.subscribe(bus);

    bus.publish(new ChainEvent.RollForward(poolBlock(100, 0xA1, 1, 0x10, "p", 1_000_000L, 500)));
    assertEquals(1, t.poolCount(), "rollforward folded via the bus");

    bus.publish(new ChainEvent.RollBackwardToOrigin());
    assertEquals(0, t.poolCount(), "rollback-to-origin clears the tracker");
  }
}
