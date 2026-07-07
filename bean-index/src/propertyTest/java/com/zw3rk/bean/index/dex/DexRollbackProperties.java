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

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

/**
 * Volatile-window rollback correctness for the DEX serving projections (ADR-0028; rules 4/8). The
 * {@link DexPoolTracker} (latest pool state per pool) and {@link DexTradeTracker} (per-pair volume
 * + recent-trades ring, the OHLC source) are rollback-aware folds over the follow stream. Random
 * Minswap-V1 pool-state sequences are folded, then the volatile tail is rolled back to a random
 * earlier tip; the resulting settled snapshot must equal a from-scratch fold over the surviving
 * chain prefix — the DEX analog of the asset-projection drift guard. Self-contained builders (the
 * {@code propertyTest} source set cannot see the {@code test} fixtures).
 */
class DexRollbackProperties {

  // A 28-byte non-NFT token policy for the pool's paired asset (the "X" side of the ADA/X pool).
  private static final byte[] TOKEN = fill(28, 0xCC);
  private static final int N_POOLS = 3;

  /** One pool-state observation in a block: which pool, and its new (ada, X) reserves. */
  record PoolUpdate(int pool, long ada, long reserveX) {}

  record Scenario(List<List<PoolUpdate>> blocks, int rollbackTo) {}

  @Property(tries = 60)
  void dexPoolTrackerSnapshotEqualsPrefixFoldAfterRollback(@ForAll("scenarios") Scenario s) {
    List<IngestBlock> chain = materialize(s.blocks());
    int n = chain.size();
    int k = Math.min(s.rollbackTo(), n - 1);

    DexPoolTracker full = new DexPoolTracker();
    chain.forEach(full::apply);
    full.rollbackTo(chain.get(k).point());

    DexPoolTracker prefix = new DexPoolTracker();
    for (int i = 0; i <= k; i++) {
      prefix.apply(chain.get(i));
    }

    assertEquals(prefix.tip(), full.tip(), "pool tracker tip");
    assertEquals(prefix.poolCount(), full.poolCount(), "pool count after rollback");
    assertEquals(prefix.snapshot(), full.snapshot(), "pool-state snapshot == prefix fold");
  }

  @Property(tries = 60)
  void dexTradeTrackerSnapshotEqualsPrefixFoldAfterRollback(@ForAll("scenarios") Scenario s) {
    List<IngestBlock> chain = materialize(s.blocks());
    int n = chain.size();
    int k = Math.min(s.rollbackTo(), n - 1);

    DexTradeTracker full = new DexTradeTracker();
    chain.forEach(full::apply);
    full.rollbackTo(chain.get(k).point());

    DexTradeTracker prefix = new DexTradeTracker();
    for (int i = 0; i <= k; i++) {
      prefix.apply(chain.get(i));
    }

    assertEquals(prefix.tip(), full.tip(), "trade tracker tip");
    assertEquals(prefix.pairs(), full.pairs(), "trading pairs after rollback");
    assertEquals(prefix.snapshot(), full.snapshot(), "trade/volume snapshot == prefix fold");
  }

  @Provide
  Arbitrary<Scenario> scenarios() {
    Arbitrary<PoolUpdate> update =
        Combinators.combine(
                Arbitraries.integers().between(0, N_POOLS - 1),
                Arbitraries.longs().between(1_000_000L, 10_000_000L),
                Arbitraries.longs().between(1L, 100_000L))
            .as(PoolUpdate::new);
    Arbitrary<List<PoolUpdate>> blockPlan = update.list().ofMinSize(0).ofMaxSize(3);
    Arbitrary<List<List<PoolUpdate>>> blocks = blockPlan.list().ofMinSize(1).ofMaxSize(6);
    return blocks.flatMap(
        bs -> Arbitraries.integers().between(0, bs.size() - 1).map(k -> new Scenario(bs, k)));
  }

  // ---- deterministic materializer --------------------------------------------------------------

  private List<IngestBlock> materialize(List<List<PoolUpdate>> plan) {
    int[] txCounter = {1};
    List<IngestBlock> out = new ArrayList<>();
    for (int i = 0; i < plan.size(); i++) {
      List<BlockTransaction> txs = new ArrayList<>();
      for (PoolUpdate u : plan.get(i)) {
        txs.add(poolTx(txCounter[0]++, "p" + u.pool(), u.ada(), u.reserveX(), i + 1L));
      }
      out.add(new IngestBlock(point(i), i + 1L, txs));
    }
    return out;
  }

  /** A Minswap-V1 ADA/X pool UTxO tx: NFT (policy=pool-nft, name=poolId) + X reserve. */
  private static BlockTransaction poolTx(
      int txCounter, String poolId, long ada, long reserveX, long blockNo) {
    Map<AssetId, BigInteger> value = new LinkedHashMap<>();
    value.put(new AssetId(MinswapV1.POOL_NFT_POLICY, poolId.getBytes(UTF_8)), BigInteger.ONE);
    value.put(new AssetId(TOKEN, "X".getBytes(UTF_8)), BigInteger.valueOf(reserveX));
    Transaction.Output out =
        new Transaction.Output(poolAddress(), new Transaction.Value(ada, new MultiAsset(value)));
    Transaction tx = new Transaction(txId(txCounter), List.of(), List.of(out), 0L);
    return new BlockTransaction(tx, tx.txId(), new WitnessSet(List.of()), new byte[0], null, true);
  }

  private static byte[] poolAddress() {
    byte[] a = new byte[57];
    a[0] = 0x00; // base address, testnet
    java.util.Arrays.fill(a, 1, 29, (byte) 0x09);
    java.util.Arrays.fill(a, 29, 57, (byte) 0x09);
    return a;
  }

  private static IndexPoint point(int i) {
    return new IndexPoint((i + 1) * 10L, seq(32, i + 1));
  }

  private static byte[] txId(int n) {
    return seq(32, n);
  }

  private static byte[] seq(int len, int n) {
    byte[] b = new byte[len];
    b[0] = (byte) (n >>> 24);
    b[1] = (byte) (n >>> 16);
    b[2] = (byte) (n >>> 8);
    b[3] = (byte) n;
    return b;
  }

  private static byte[] fill(int len, int b) {
    byte[] out = new byte[len];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }
}
