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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S3 (fold-l0): the {@link TipPublisher} inside the production composite order. The composite
 * applies and rolls back through the ordering lock; the publisher — its last member — tracks
 * the tip, republishes the retained block number on rollback, stays transparent to {@code
 * appliedPoint}, and never publishes for a refused apply. A replay through the coordinator's
 * replay guard publishes the same way without the caller holding the lock (the B2 shape).
 */
final class TipPublisherWiringTest {

  @TempDir Path dir;

  @Test
  void publisherTracksAppliesAndRollbacksThroughTheProductionComposite() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.open(dir, 8)) {
      var ledger = stack.ledger();
      for (long s = 1; s <= 3; s++) {
        stack.ordering().applyDecoded(TrackerLiveLedgerFixtures.blockAt(stack, s));
        LedgerPoint tip = TrackerLiveLedgerFixtures.pointAt(s);
        assertEquals(tip, stack.publisher().tip().point(), "tip tracks block " + s);
        assertEquals(tip, ledger.tip().point(), "the adapter reads the live record");
        assertEquals(1, ledger.tip().blockNo(), "the synthetic header number is plumbed");
        assertTrue(ledger.tip().header().lastFoldedSlot() > 0);
      }
      // The composite's resume constraint is the sinks', not the publisher's.
      assertEquals(
          Optional.of(TrackerLiveLedgerFixtures.pointAt(3)),
          stack.composite().appliedPoint(),
          "the passive publisher does not constrain the resume point");
      stack.ordering().rollbackTo(TrackerLiveLedgerFixtures.pointAt(1));
      assertEquals(TrackerLiveLedgerFixtures.pointAt(1), stack.publisher().tip().point());
      assertEquals(1, stack.publisher().tip().blockNo(), "the retained number is republished");
    }
  }

  @Test
  void replayThroughTheOrderingGuardPublishesWithoutHoldingTheLock() throws Exception {
    // Boot replay drives the core composite without the ordering lock (the follow owns it).
    // Through the coordinator's replay guard each call takes the lock, so the publisher's
    // debug ordering check holds and the tip tracks the replay — the B2 shape.
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.open(dir, 8)) {
      var guarded = stack.ordering().guardReplaySink(stack.composite());
      for (long s = 1; s <= 2; s++) {
        guarded.applyDecoded(TrackerLiveLedgerFixtures.blockAt(stack, s));
      }
      LedgerPoint tip = TrackerLiveLedgerFixtures.pointAt(2);
      assertEquals(tip, stack.publisher().tip().point(), "the tip tracks the guarded replay");
      assertEquals(tip, stack.ledger().tip().point(), "the adapter reads the replayed record");
    }
  }

  @Test
  void refusedApplyLeavesTheTip() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.open(dir, 8)) {
      LedgerPoint before = stack.publisher().tip().point();
      assertThrows(
          RuntimeException.class,
          () ->
              stack
                  .ordering()
                  .applyBlock(new LedgerPoint(100, new byte[32]), new byte[] {0x00}));
      assertEquals(before, stack.publisher().tip().point(), "no partial publish");
      assertEquals(
          before, stack.composite().appliedPoint().orElseThrow(), "the sinks rewound as well");
    }
  }
}
