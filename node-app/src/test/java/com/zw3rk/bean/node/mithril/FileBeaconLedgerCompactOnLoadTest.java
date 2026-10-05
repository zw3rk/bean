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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2e: the record counter that triggers compaction restarts with the process, so a node restarted
 * more often than it records a threshold's worth of rows never compacted. A load that finds a log
 * at or above the threshold now compacts it once.
 */
final class FileBeaconLedgerCompactOnLoadTest {

  @TempDir Path tmp;

  private static final SignedEntityKind CTX = SignedEntityKind.CARDANO_TRANSACTIONS;

  private static String key(long epoch) {
    return BeaconLedger.beaconKey(new Beacon.CardanoTransactions(epoch, epoch * 100));
  }

  private Path threeRowsAcrossOldAndNewEpochs() {
    Path dir = tmp.resolve("ledger");
    FileBeaconLedger writer = new FileBeaconLedger(dir, 1000);
    writer.record(CTX, key(1), TickOutcome.SIGNED, 1);
    writer.record(CTX, key(2), TickOutcome.SIGNED, 1);
    writer.record(CTX, key(10), TickOutcome.SIGNED, 1);
    return dir;
  }

  @Test
  void aLogAtTheThresholdIsCompactedWhenLoaded() throws IOException {
    Path dir = threeRowsAcrossOldAndNewEpochs();

    FileBeaconLedger reopened = new FileBeaconLedger(dir, 3);

    assertEquals(1, Files.readAllLines(dir.resolve("entries.log")).size());
    assertFalse(reopened.handled(CTX, key(1)));
    assertTrue(reopened.handled(CTX, key(10)));
    assertTrue(new FileBeaconLedger(dir, 3).handled(CTX, key(10)), "and it reopens cleanly");
  }

  @Test
  void aLogBelowTheThresholdIsLeftAlone() throws IOException {
    Path dir = threeRowsAcrossOldAndNewEpochs();

    FileBeaconLedger reopened = new FileBeaconLedger(dir, 4);

    assertEquals(3, Files.readAllLines(dir.resolve("entries.log")).size());
    assertTrue(reopened.handled(CTX, key(1)));
  }
}
