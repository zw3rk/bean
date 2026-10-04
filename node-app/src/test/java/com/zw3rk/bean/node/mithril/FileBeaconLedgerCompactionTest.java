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

/** S2c: the ledger keeps about two epochs; older rows are compacted away (and stay away). */
final class FileBeaconLedgerCompactionTest {

  @TempDir Path tmp;

  private static final SignedEntityKind CTX = SignedEntityKind.CARDANO_TRANSACTIONS;

  private static String key(long epoch) {
    return BeaconLedger.beaconKey(new Beacon.CardanoTransactions(epoch, epoch * 100));
  }

  @Test
  void compactKeepsTheCurrentAndPreviousEpochOnly() throws IOException {
    Path dir = tmp.resolve("ledger");
    FileBeaconLedger ledger = new FileBeaconLedger(dir);
    for (long epoch : new long[] {100, 101, 102}) {
      ledger.record(CTX, key(epoch), TickOutcome.SIGNED, 1);
    }

    ledger.compact(102);

    assertFalse(ledger.handled(CTX, key(100)), "two epochs back is dropped");
    assertTrue(ledger.handled(CTX, key(101)));
    assertTrue(ledger.handled(CTX, key(102)));
    assertEquals(2, Files.readAllLines(dir.resolve("entries.log")).size());
    FileBeaconLedger reopened = new FileBeaconLedger(dir);
    assertFalse(reopened.handled(CTX, key(100)));
    assertTrue(reopened.handled(CTX, key(101)));
    ledger.record(CTX, key(103), TickOutcome.SIGNED, 1); // still appendable after compaction
    assertTrue(new FileBeaconLedger(dir).handled(CTX, key(103)));
  }

  @Test
  void theLedgerCompactsItselfPeriodicallyAgainstTheNewestEpochSeen() throws IOException {
    Path dir = tmp.resolve("auto");
    FileBeaconLedger ledger = new FileBeaconLedger(dir, 3);
    ledger.record(CTX, key(1), TickOutcome.SIGNED, 1);
    ledger.record(CTX, key(2), TickOutcome.SIGNED, 1);
    ledger.record(CTX, key(10), TickOutcome.SIGNED, 1);

    assertFalse(ledger.handled(CTX, key(1)));
    assertFalse(ledger.handled(CTX, key(2)));
    assertTrue(ledger.handled(CTX, key(10)));
    assertEquals(1, Files.readAllLines(dir.resolve("entries.log")).size());
  }
}
