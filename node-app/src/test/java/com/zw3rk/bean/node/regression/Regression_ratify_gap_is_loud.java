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
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * A boundary that throws before the pulser is stored must not go quiet. Every later epoch enacts
 * nothing (fail-closed) and says so: one WARNING, and one count, per epoch.
 */
final class Regression_ratify_gap_is_loud {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final long BOOTSTRAP = 1000;

  @Test
  void aSkippedBoundaryWarnsAndCountsAtEveryLaterEpoch() {
    int[] govReads = {0};
    int[] enactCalls = {0};
    Supplier<GovState> gov =
        () -> {
          if (govReads[0]++ == 0) {
            throw new IllegalStateException("applyBlock blew up before the freeze");
          }
          return GovState.EMPTY;
        };
    RatifyMonitor m = monitor(gov, pp -> enactCalls[0]++);
    long skipped = EPOCHS.firstSlotOf(BOOTSTRAP + 1);
    long gap = EPOCHS.firstSlotOf(BOOTSTRAP + 2);
    long later = EPOCHS.firstSlotOf(BOOTSTRAP + 3);

    String first = captureErr(() -> m.applyBlock(point(skipped), new byte[0]));
    assertEquals(1, m.skippedEnactments(), "the throw itself is the one skipped enactment");
    assertEquals(0, m.missingPulserEpochs(), "the skipped boundary is not yet a later gap");
    assertEquals(0, countGaps(first), "the skip log is not the gap warning");

    String second =
        captureErr(
            () -> {
              m.applyBlock(point(gap), new byte[0]);
              m.applyBlock(point(gap + 1), new byte[0]);
            });
    assertEquals(1, m.missingPulserEpochs(), "one count for the epoch, not one per block");
    assertEquals(1, countGaps(second), "one WARNING for the epoch, not one per block");
    assertTrue(
        second.contains(gapLine(BOOTSTRAP + 2)),
        "gap warning must name the epoch and the recovery: " + second);

    String third = captureErr(() -> m.applyBlock(point(later), new byte[0]));
    assertEquals(2, m.missingPulserEpochs());
    assertTrue(third.contains(gapLine(BOOTSTRAP + 3)), third);
    assertEquals(0, enactCalls[0], "a gap enacts nothing");
  }

  /** The line the operator greps. Epoch is the one that enacts nothing. */
  private static String gapLine(long epoch) {
    return "RATIFY-monitor epoch "
        + epoch
        + ": no pulser frozen for "
        + (epoch - 1)
        + "; enacting nothing; restart from a checkpoint with a sidecar or refold to recover";
  }

  private static int countGaps(String err) {
    int n = 0;
    for (String line : err.split("\n")) {
      if (line.contains("no pulser frozen for")) {
        n++;
      }
    }
    return n;
  }

  private static String captureErr(Runnable body) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      body.run();
    } finally {
      System.setErr(saved);
    }
    return buf.toString(StandardCharsets.UTF_8);
  }

  private static RatifyMonitor monitor(
      Supplier<GovState> gov, java.util.function.Consumer<byte[]> enact) {
    return new RatifyMonitor(
        EPOCHS,
        BOOTSTRAP,
        GovRelation.ROOT,
        gov,
        () -> VoteDelegationState.EMPTY,
        (Credential c) -> 0L,
        Map::of,
        () -> new byte[0],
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
