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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.node.RatifyMonitor;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * <b>L-ENACT2, the recurring half</b> — {@code RatifyMonitor}'s opt-in enact path ({@code
 * -Dcardano.bean.ratify.enact}) must not mark an epoch done when its fan-out threw part-way.
 *
 * <p>The monitor advanced its own relation, pruned the proposals, called the enact consumer, and
 * set {@code lastMonitoredEpoch} whatever happened — so a consumer throw after the served write
 * left validation and admission on the old pparams for the rest of the epoch. It now keeps the
 * computed candidate and re-delivers THAT to the consumer on the following blocks (bounded), never
 * recomputing it: the relation has already moved on, so a recomputation would ratify against the
 * wrong chain.
 */
final class Regression_lenact2_ratify_monitor_retries_the_enact_fan_out {

  private static final byte[] PPARAMS = HexFormat.of().parseHex("8D000000000000000000000000820A00");
  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final long BOOTSTRAP = 1000;

  /** (−) A throw inside the fan-out is retried on the next block with the same candidate. */
  @Test
  void aFailedFanOutIsRetriedOnTheNextBlock() {
    List<byte[]> applied = new ArrayList<>();
    int[] calls = {0};
    RatifyMonitor m =
        monitor(
            pp -> {
              if (calls[0]++ == 0) {
                throw new IllegalStateException("mempool refresh momentarily failed");
              }
              applied.add(pp);
            });

    m.applyBlock(point(EPOCHS.firstSlotOf(BOOTSTRAP + 1)), new byte[0]); // boundary: throws
    m.applyBlock(point(EPOCHS.firstSlotOf(BOOTSTRAP + 1) + 1), new byte[0]); // same epoch

    assertEquals(2, calls[0], "the fan-out must be re-delivered, not dropped for the epoch");
    assertEquals(1, applied.size());
    assertArrayEquals(PPARAMS, applied.get(0), "the SAME candidate is re-delivered");
    assertEquals(0, m.skippedEnactments(), "a recovered fan-out is not a skipped epoch");
  }

  /** (+) A persistent failure is abandoned after a bounded number of blocks, counted once. */
  @Test
  void aPersistentFailureIsAbandonedAndCountedOnce() {
    int[] calls = {0};
    RatifyMonitor m =
        monitor(
            pp -> {
              calls[0]++;
              throw new IllegalStateException("persistently unavailable");
            });
    long first = EPOCHS.firstSlotOf(BOOTSTRAP + 1);
    for (int block = 0; block < 40; block++) {
      m.applyBlock(point(first + block), new byte[0]);
    }
    assertTrue(calls[0] > 1 && calls[0] < 40, "bounded retries, not every block: " + calls[0]);
    assertEquals(1, m.skippedEnactments());
  }

  /** (+) A successful fan-out is delivered once per epoch. */
  @Test
  void aSuccessfulFanOutIsDeliveredOncePerEpoch() {
    int[] calls = {0};
    RatifyMonitor m = monitor(pp -> calls[0]++);
    long first = EPOCHS.firstSlotOf(BOOTSTRAP + 1);
    for (int block = 0; block < 5; block++) {
      m.applyBlock(point(first + block), new byte[0]);
    }
    assertEquals(1, calls[0]);
  }

  private static RatifyMonitor monitor(Consumer<byte[]> enact) {
    return new RatifyMonitor(
        EPOCHS,
        BOOTSTRAP,
        GovRelation.ROOT,
        () -> GovState.EMPTY,
        () -> VoteDelegationState.EMPTY,
        (Credential c) -> 0L,
        Map::of,
        () -> PPARAMS,
        epoch ->
            new Inputs(
                new DRepStakeDistribution(Map.of()),
                cred -> false,
                List.of(),
                0L,
                new CommitteeState(List.of(), Ratio.ZERO, false, false),
                id -> 1_000_000L,
                GovernanceEnactment.UNBOUNDED_TREASURY),
        enact);
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, new byte[32]);
  }
}
