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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

/**
 * Property tests for the index core (ADR-0011; rules 4/8): rollback is idempotent — applying a
 * chain and rolling back to an earlier tip yields exactly the state of having applied only the
 * prefix — and rollback-to-origin empties. Self-contained jqwik generators (the {@code
 * propertyTest} source set cannot see the {@code test} fixtures).
 */
class IndexProperties {

  private static final AssetId FOO =
      new AssetId(fill(28, 0xF0), "FOO".getBytes(StandardCharsets.UTF_8));

  record Out(int addrFill, long coin) {}

  record BlockSpec(List<Out> outs, long mintQty) {}

  record Scenario(List<BlockSpec> blocks, int rollbackTo) {}

  @Property(tries = 200)
  void rollbackToEarlierTipEqualsApplyingThePrefix(@ForAll("scenarios") Scenario s) {
    int n = s.blocks().size();
    int k = s.rollbackTo();

    InMemoryIndex prefix = build(s.blocks(), k + 1);
    InMemoryIndex full = build(s.blocks(), n);
    full.rollbackTo(point(k));

    assertEquals(prefix.tip(), full.tip());
    assertEquals(prefix.matchCount(), full.matchCount());
    assertEquals(prefix.allMatches(), full.allMatches(), "match set after rollback == prefix");
    assertEquals(prefix.assetSupply(FOO), full.assetSupply(FOO), "supply after rollback == prefix");
  }

  @Property(tries = 100)
  void rollbackToOriginEmptiesTheIndex(@ForAll("scenarios") Scenario s) {
    InMemoryIndex idx = build(s.blocks(), s.blocks().size());
    idx.rollbackToOrigin();
    assertTrue(idx.tip().isEmpty());
    assertEquals(0, idx.matchCount());
    assertEquals(BigInteger.ZERO, idx.assetSupply(FOO));
  }

  @Provide
  Arbitrary<Scenario> scenarios() {
    Arbitrary<Out> out =
        Combinators.combine(
                Arbitraries.integers().between(1, 200), Arbitraries.longs().between(1L, 1_000_000L))
            .as(Out::new);
    Arbitrary<BlockSpec> spec =
        Combinators.combine(
                out.list().ofMinSize(1).ofMaxSize(3), Arbitraries.longs().between(0L, 1000L))
            .as(BlockSpec::new);
    Arbitrary<List<BlockSpec>> blocks = spec.list().ofMinSize(2).ofMaxSize(8);
    return blocks.flatMap(
        bs -> Arbitraries.integers().between(0, bs.size() - 1).map(k -> new Scenario(bs, k)));
  }

  // ---- builders --------------------------------------------------------------------------------

  /** Apply the first {@code count} blocks of the scenario into a fresh index. */
  private static InMemoryIndex build(List<BlockSpec> blocks, int count) {
    InMemoryIndex idx = new InMemoryIndex();
    for (int i = 0; i < count; i++) {
      idx.apply(block(i, blocks.get(i)));
    }
    return idx;
  }

  /** Block {@code i}: txid/point keyed by {@code i}, outputs per spec, optional FOO mint. */
  private static IngestBlock block(int i, BlockSpec spec) {
    List<Transaction.Output> outs = new ArrayList<>();
    for (Out o : spec.outs()) {
      outs.add(new Transaction.Output(baseAddress(o.addrFill()), Transaction.Value.ada(o.coin())));
    }
    byte[] txId = fill(32, i + 1);
    Transaction tx =
        spec.mintQty() > 0
            ? new Transaction(
                txId,
                List.of(),
                outs,
                0L,
                0L,
                0L,
                Certificates.NONE,
                Transaction.Collateral.NONE,
                List.of(),
                Transaction.ValidityInterval.ALWAYS,
                oneAsset(FOO, spec.mintQty()))
            : new Transaction(txId, List.of(), outs, 0L);
    BlockTransaction btx =
        new BlockTransaction(tx, tx.txId(), new WitnessSet(List.of()), new byte[0], null, true);
    return new IngestBlock(point(i), i + 1L, List.of(btx));
  }

  private static IndexPoint point(int i) {
    return new IndexPoint((i + 1) * 10L, fill(32, i + 1));
  }

  private static byte[] baseAddress(int fill) {
    byte[] a = new byte[57];
    a[0] = 0x00; // base address, testnet
    Arrays.fill(a, 1, 29, (byte) fill);
    Arrays.fill(a, 29, 57, (byte) fill);
    return a;
  }

  private static MultiAsset oneAsset(AssetId id, long qty) {
    var ledgerId = new com.zw3rk.bean.ledger.conway.AssetId(id.policyId(), id.assetName());
    return new MultiAsset(Map.of(ledgerId, BigInteger.valueOf(qty)));
  }

  private static byte[] fill(int len, int b) {
    byte[] out = new byte[len];
    Arrays.fill(out, (byte) b);
    return out;
  }
}
