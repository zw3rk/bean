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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * NDC fix5 (L3/R5): a committee view that stays {@code BOUNDARY_PENDING} into a second block of the
 * same epoch is loud. A pending view is expected for the instant between the ledger crossing a
 * boundary and the RATIFY monitor entering it; when a second block of the epoch is applied and the
 * view is still pending, the monitor is not entering the epoch and committee and governance
 * transactions stay withheld at the forge, which was visible only as a count. The snapshots of one
 * block (admission, revalidation, every forge tick) are not a second block. The counters are one
 * status line.
 */
final class Regression_ndc4_fix5_persistent_pending_is_a_warning {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final long E = 5L;
  private static final String NEEDLE = "still BOUNDARY_PENDING";

  /** The monitor has entered E (seeded), so any point in E+1 or later is pending. */
  private final FullNodeMain.LiveCommittee committee =
      new FullNodeMain.LiveCommittee(Map.of(), Ratio.of(1, 2), true).enteredEpochSeed(E);

  private final CommitteeStateSource source =
      CommitteeStateSource.of(new GovernanceTracker(), committee, EPOCHS::epochOf);

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) slot);
    return new LedgerPoint(slot, hash);
  }

  /** Takes one certificate snapshot at {@code slot}, returning what was logged meanwhile. */
  private String snapshotAt(long slot) {
    CertStateSource inner = (credentials, pools) -> CertState.EMPTY;
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    PrintStream savedErr = System.err;
    try {
      System.setErr(new PrintStream(errBuf, true));
      source.decorateAtParent(inner, () -> point(slot)).snapshot(List.of(), List.of());
    } finally {
      System.setErr(savedErr);
    }
    return errBuf.toString();
  }

  private static int occurrences(String text, String needle) {
    int n = 0;
    for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + 1)) {
      n++;
    }
    return n;
  }

  /** (-) A second block of the epoch, still pending: one WARNING naming the epoch and slots. */
  @Test
  void aSecondBlockOfThePendingEpochIsAWarning() {
    long first = EPOCHS.firstSlotOf(E + 1);

    assertEquals(0, occurrences(snapshotAt(first), NEEDLE), "the first pending block: no WARNING");
    String second = snapshotAt(first + 20);

    assertEquals(1, occurrences(second, NEEDLE), second);
    org.junit.jupiter.api.Assertions.assertTrue(
        second.contains("first seen at slot " + first), second);
  }

  /** (+) The snapshots of one block are one block: no WARNING however often they are taken. */
  @Test
  void manySnapshotsAtOneSlotAreNotAWarning() {
    long first = EPOCHS.firstSlotOf(E + 1);

    String log = snapshotAt(first) + snapshotAt(first) + snapshotAt(first);

    assertEquals(0, occurrences(log, NEEDLE), log);
    assertEquals(3, source.pendingCount(), "still counted");
  }

  /** (+) The first pending block of the NEXT epoch starts a new run: no WARNING. */
  @Test
  void theFirstPendingBlockOfTheNextEpochIsNotAWarning() {
    snapshotAt(EPOCHS.firstSlotOf(E + 1));

    String log = snapshotAt(EPOCHS.firstSlotOf(E + 2));

    assertEquals(0, occurrences(log, NEEDLE), log);
  }

  /** (+) Thinned: the first repeat and every 64th, not every block. */
  @Test
  void theWarningIsThinned() {
    long first = EPOCHS.firstSlotOf(E + 1);
    snapshotAt(first);
    int warnings = 0;
    for (int i = 1; i <= 130; i++) {
      warnings += occurrences(snapshotAt(first + i), NEEDLE);
    }

    assertEquals(3, warnings, "repeat #1, #64 and #128");
  }

  /** The counters as one status line, a pure function of the source and the block path's count. */
  @Test
  void theStatusLineCarriesTheCounters() {
    snapshotAt(EPOCHS.firstSlotOf(E + 1));
    snapshotAt(EPOCHS.firstSlotOf(E + 1) + 1);

    assertEquals(
        "committee pending=2 fallback=0 skipFallback=0 blockPathPending=7", source.statusLine(7));
  }
}
