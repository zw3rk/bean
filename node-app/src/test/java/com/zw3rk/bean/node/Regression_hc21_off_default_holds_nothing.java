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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.AcquireOutcome;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.Acquisition;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * HC21 review F1/F2/F7: with neither {@code -Dcardano.bean.n2c.lsq.pastPoints} nor {@code
 * -Dcardano.bean.n2c.lsq.pastPointShadow} set — the default — the node binds no resolver and the
 * ledger journal records no typed priors, so a held acquisition holds nothing and the journal costs
 * what it did before HC21; {@code /metrics} reports the mode.
 */
final class Regression_hc21_off_default_holds_nothing {

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    return new LedgerPoint(slot, hash);
  }

  @Test
  void theDefaultBindsNoResolverRecordsNoPriorsAndPinsNothing() {
    System.clearProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY);
    System.clearProperty(LocalStateQueryDispatcher.SHADOW_PROPERTY);
    LedgerStateTracker tracker =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"), 0, 0, 0, 16);
    tracker.ledgerState().seedJournalAnchor(point(9));
    List<LedgerPoint> chain = new ArrayList<>(List.of(point(9)));
    ChainReader reader =
        new ChainReader() {
          @Override
          public Tip tip() {
            LedgerPoint p = chain.get(chain.size() - 1);
            return new Tip(new Point(p.slot(), p.hash()), p.slot());
          }

          @Override
          public Optional<Point> findIntersect(List<Point> points) {
            return Optional.empty();
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return Optional.empty();
          }

          @Override
          public Optional<byte[]> block(Point point) {
            return Optional.empty();
          }
        };
    ChainNodeQueryState live = new ChainNodeQueryState(reader, null);
    LocalStateQueryDispatcher queries = new LocalStateQueryDispatcher(2, live, () -> Era.CONWAY);
    assertTrue(tracker.recordsTypedPriors(), "the library default records priors");

    PastPointWiring.bind(queries, live, reader, tracker, null, null, null, null, 4, null);

    assertFalse(tracker.recordsTypedPriors(), "the default switches the typed priors off");
    for (long slot = 10; slot < 40; slot++) {
      tracker.applyBlock(point(slot), conwayBlock());
      chain.add(point(slot));
    }
    assertEquals(List.of(), tracker.retainedPoints(), "no point is pinnable");
    assertTrue(tracker.pinAt(point(39)).isEmpty(), "nothing can pin");
    Acquisition tip = queries.acquireSession(null, false);
    assertEquals(AcquireOutcome.ACQUIRED, tip.outcome(), "the tip acquires on the live path");
    assertEquals(
        AcquireOutcome.POINT_TOO_OLD,
        queries.acquireSession(null, true).outcome(),
        "ImmutableTip is refused as on master");
    for (long slot = 40; slot < 60; slot++) {
      tracker.applyBlock(point(slot), conwayBlock());
      chain.add(point(slot));
      tip.session().answer(new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray());
    }
    assertEquals(0, tracker.pinCountLockFree(), "a held acquisition holds no ledger pin");
    tip.release().run();
    assertThrows(
        IllegalStateException.class,
        () -> tracker.ledgerState().recordTypedPriors(true),
        "switched off for good");
    String metrics = MetricsSections.shared().render();
    assertTrue(metrics.contains("bean_lsq_past_points_mode{mode=\"off\"} 1"), metrics);
    assertTrue(metrics.contains("bean_ledger_typed_priors 0"), metrics);
    assertTrue(metrics.contains("bean_lsq_ledger_pins 0"), metrics);
    assertTrue(metrics.contains("bean_lsq_pin_shadow_queries_total{result=\"compared\"}"), metrics);
  }

  /** {@code [7, [header, [], [], {}, []]]}: an empty Conway block. */
  private static byte[] conwayBlock() {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1)
            .writeUInt(1)
            .writeBytes(new byte[32])
            .writeBytes(new byte[32])
            .writeBytes(new byte[32])
            .writeArrayHeader(2)
            .writeBytes(new byte[64])
            .writeBytes(new byte[80])
            .writeUInt(1)
            .writeBytes(new byte[32])
            .writeArrayHeader(4)
            .writeBytes(new byte[32])
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(new byte[64])
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(new byte[448])
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }
}
