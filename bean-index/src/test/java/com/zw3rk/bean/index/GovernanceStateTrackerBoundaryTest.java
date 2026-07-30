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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Keeps the vote-delegation fold on the owner-neutral certificate-state projection. */
final class GovernanceStateTrackerBoundaryTest {

  @Test
  void trackerUsesOnlyTheLedgerStateEventProjection() throws IOException {
    String relative =
        "bean-index/src/main/java/com/zw3rk/bean/index/GovernanceStateTracker.java";
    String source = Files.readString(sourcePath(relative));

    assertTrue(
        source.contains(
            "import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;"),
        "tracker must import the supported state-event projection");
    assertTrue(
        source.contains(
            "LedgerStateEventProjection.fromBody(transaction.bodyBytes(), transaction.valid())"),
        "tracker must project the transaction's exact body bytes and validity");
    for (String forbidden :
        List.of(
            "import com.zw3rk.bean.ledger.conway.Cert;",
            "import com.zw3rk.bean.ledger.conway.Transaction;",
            "import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;",
            "Cert.",
            "BlockTransaction",
            "fromBlockTransaction(")) {
      assertFalse(
          source.contains(forbidden), () -> "tracker still uses raw ledger type: " + forbidden);
    }
  }

  @Test
  void existingCommitteeTrackerAlsoUsesTheExactBodySeam() throws IOException {
    String relative =
        "bean-index/src/main/java/com/zw3rk/bean/index/CommitteeStateTracker.java";
    String source = Files.readString(sourcePath(relative));

    assertTrue(
        source.contains(
            "LedgerStateEventProjection.fromBody(transaction.bodyBytes(), transaction.valid())"),
        "committee tracker must project the transaction's exact body bytes and validity");
    assertFalse(
        source.contains("LedgerStateEventProjection.fromBlockTransaction("),
        "committee tracker must not consume the raw decoded-transaction facade");
  }

  private static Path sourcePath(String relative) {
    for (Path candidate : List.of(Path.of(relative), Path.of("..", relative))) {
      if (Files.isRegularFile(candidate)) {
        return candidate;
      }
    }
    throw new IllegalStateException("source not found from test cwd: " + relative);
  }
}
