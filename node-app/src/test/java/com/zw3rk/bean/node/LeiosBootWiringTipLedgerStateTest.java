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

import static org.junit.jupiter.api.Assertions.assertSame;

import com.zw3rk.bean.consensus.ledger.LiveLedger;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.consensus.ledger.Tip;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Finding 1 (L0 S4 review): {@code tipLedgerState} with typed priors on and the tip one block
 * behind the tracker (the SIGMA..TIP_PUBLISH window on an epoch-boundary block). A past-point
 * {@code readCore} returns a view out of a released pin, so the read must fall back to the
 * tracker's live state; it may serve through the LiveLedger only when the tip names the
 * tracker's applied point.
 */
final class LeiosBootWiringTipLedgerStateTest {

  @TempDir Path dir;

  @Test
  void tipBehindTheTrackerReadsTheTrackerNotAReleasedPastPoint() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openWithPriors(dir, 8)) {
      for (long s = 1; s <= 2; s++) {
        stack.ledger().apply(TrackerLiveLedgerFixtures.blockAt(stack, s));
      }
      Tip tipAtN1 = stack.publisher().tip();
      stack.ledger().apply(TrackerLiveLedgerFixtures.blockAt(stack, 3));

      // The tip lags: it still names block N-1 while the tracker has applied block N.
      LiveLedger lagging =
          new TrackerLiveLedger(
              stack.tracker(),
              stack.governance(),
              stack.monitor(),
              stack.sink(),
              stack.ordering(),
              () -> tipAtN1);
      LedgerState viaWiring = LeiosBootWiring.tipLedgerState(() -> lagging, stack.tracker());
      // The unbound path is the tracker's own read: the reference answer, with no new direct use
      // of the deprecated seam (the consumer manifest counts tests too).
      assertSame(
          LeiosBootWiring.tipLedgerState(() -> null, stack.tracker()),
          viaWiring,
          "tip behind the tracker: must read the tracker's live state, not a past-point view");
    }
  }

  @Test
  void tipAtTheTrackerServesThroughTheLiveLedger() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openWithPriors(dir, 8)) {
      for (long s = 1; s <= 3; s++) {
        stack.ledger().apply(TrackerLiveLedgerFixtures.blockAt(stack, s));
      }
      LedgerState viaWiring = LeiosBootWiring.tipLedgerState(stack::ledger, stack.tracker());
      // At the applied point readCore is today's tracker read: the same object.
      assertSame(LeiosBootWiring.tipLedgerState(() -> null, stack.tracker()), viaWiring);
    }
  }
}
