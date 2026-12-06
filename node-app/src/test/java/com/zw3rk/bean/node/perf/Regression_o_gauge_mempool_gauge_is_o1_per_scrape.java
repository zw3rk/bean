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
package com.zw3rk.bean.node.perf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.MempoolPruneBlockSink;
import com.zw3rk.bean.node.MempoolTxs;
import com.zw3rk.bean.node.perf.MetricsServer.MempoolGauges;
import java.io.IOException;
import java.io.InputStream;
import java.util.AbstractList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * O-GAUGE — the {@code /metrics} mempool gauge must not walk the mempool per scrape.
 *
 * <p>{@code MempoolGauges.of} summed {@link Mempool.Tx#size()} over {@code
 * servedView().transactions()}, so every Prometheus scrape was a full pass over the held set — 42k
 * transactions under the magic-164 flood, on a block producer, for a number the mempool already
 * maintains incrementally on every admit and every eviction. It also read the depth
 * ({@code sizeLockFree()}) and the byte sum as two separate lock-free reads, so a scrape could pair
 * a count from one publish with bytes from another.
 *
 * <p>The published {@link Mempool.Served} view now carries its own byte total, so the gauge is one
 * object read and the two numbers always belong together.
 */
final class Regression_o_gauge_mempool_gauge_is_o1_per_scrape {

  /**
   * (−) The scrape must not touch a single element of the served list. The list counts element
   * reads; a walk over 5,000 transactions registers 5,000 and this fails.
   */
  @Test
  void aScrapeReadsNoElementOfTheServedView() {
    AtomicInteger reads = new AtomicInteger();
    Mempool.Tx tx = MempoolTxs.of(MempoolTxs.minimal(1));
    List<Mempool.Tx> counting = counting(5_000, tx, reads);

    MempoolGauges gauges =
        MempoolGauges.ofView(new Mempool.Served(counting, 1, 2, 5_000L * tx.size()));

    assertEquals(0, reads.get(), "the gauge walked the mempool instead of reading its total");
    assertEquals(5_000, gauges.txs());
    assertEquals(5_000L * tx.size(), gauges.bytes());
  }

  /**
   * (+) And the published total is the truth, not an approximation: it matches a walk over a REAL
   * mempool both after admitting a block's transactions and after pruning them again. A running
   * total that drifts would be worse than the walk it replaces.
   */
  @Test
  void thePublishedTotalMatchesAWalkAcrossAdmitAndPrune() throws IOException {
    byte[] rawBlock = fixture("/block/preview-conway-block-txs.cbor");
    BlockView view = BlockView.decode(rawBlock);
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    Assumptions.assumeTrue(!body.transactions().isEmpty(), "fixture block carries no txs");

    Mempool mempool = Mempool.witnessesValid(10_000_000);
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      mempool.admit(standalone(bt));
    }
    assertTrue(mempool.sizeLockFree() > 0, "block txs admitted");
    assertAgreesWithAWalk(mempool);

    new MempoolPruneBlockSink(mempool)
        .applyBlock(new LedgerPoint(view.header().slot(), view.headerHash()), rawBlock);
    assertEquals(0, mempool.sizeLockFree(), "the adopted block's transactions are pruned");
    assertAgreesWithAWalk(mempool);
    assertEquals(0, MempoolGauges.of(mempool).bytes(), "an empty mempool occupies no bytes");
  }

  /** (+) The null contract is unchanged: no mempool wired means zero, not a throw. */
  @Test
  void anUnwiredMempoolStillReadsZero() {
    assertEquals(0, MempoolGauges.of((Mempool) null).txs());
    assertEquals(0, MempoolGauges.of((Mempool) null).bytes());
    assertEquals(0, MempoolGauges.ofView(null).bytes());
  }

  // ---- harness -------------------------------------------------------------------------------

  private static void assertAgreesWithAWalk(Mempool mempool) {
    Mempool.Served published = mempool.servedView();
    long walked = 0;
    for (Mempool.Tx tx : published.transactions()) {
      walked += Mempool.measure(tx); // CN19: the byte measure is size + 4
    }
    assertEquals(walked, published.bytes(), "the running total drifted from the held set");
    assertEquals(walked, MempoolGauges.of(mempool).bytes());
    assertEquals(published.transactions().size(), MempoolGauges.of(mempool).txs());
  }

  /** A served list that records every ELEMENT read; {@code size()} stays free, as production uses. */
  private static List<Mempool.Tx> counting(int n, Mempool.Tx tx, AtomicInteger reads) {
    return new AbstractList<>() {
      @Override
      public Mempool.Tx get(int index) {
        reads.incrementAndGet();
        return tx;
      }

      @Override
      public int size() {
        return n;
      }
    };
  }

  /** Rebuild a standalone Conway tx CBOR ({@code [body, wits, is_valid, aux/null]}). */
  private static byte[] standalone(ConwayBlockBody.BlockTransaction bt) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(bt.bodyBytes())
            .writeEncoded(bt.witnessBytes())
            .writeBool(bt.valid());
    if (bt.auxBytes() != null) {
      w.writeEncoded(bt.auxBytes());
    } else {
      w.writeNull();
    }
    return w.toByteArray();
  }

  private static byte[] fixture(String resource) throws IOException {
    try (InputStream in =
        Regression_o_gauge_mempool_gauge_is_o1_per_scrape.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IOException("missing test fixture " + resource);
      }
      return in.readAllBytes();
    }
  }
}
