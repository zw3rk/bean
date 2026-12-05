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

import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.CARDANO_DATABASE_UNAVAILABLE;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.REGISTERED;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.SIGNED;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * rel-mithril 2026-11-22: a snapshot-booted signer with CardanoDatabase OFF (the default) takes the
 * legacy CardanoDatabase path every tick. That path cannot fold the from-genesis digest, so it
 * skips, and it logged the WS79 WARNING on EVERY tick: the mainnet producer's journal showed one
 * such WARNING every ~31 s (about 2,800 a day) from 2026-11-19 to 2026-11-21, drowning the signer's
 * real state lines. The WARNING stays (WS79: the degrade must be visible), but once per epoch: the
 * cause cannot change within an epoch on a snapshot-booted store.
 */
final class Regression_mithril_cdb_digest_unavailable_warns_once_per_epoch {

  private static final String LINE = "CardanoDatabase digest unavailable for epoch";

  @TempDir Path dir;

  @Test
  void manyTicksInOneEpochWarnOnce() throws Exception {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    MithrilSignerLoop loop =
        new MithrilSignerLoop(
            new EntityRuntimeHarness.FixedObserver(),
            h.aggregator,
            h.custody,
            h.context(),
            new MithrilSignerLoop.Config(Duration.ofSeconds(30), true),
            null,
            null);
    assertEquals(REGISTERED, loop.tick());
    String log =
        stderrOf(
            () -> {
              assertEquals(SIGNED, loop.tick());
              for (int i = 0; i < 6; i++) {
                assertEquals(CARDANO_DATABASE_UNAVAILABLE, loop.tick());
              }
            });
    assertEquals(1, occurrences(log, LINE), "one WARNING for the epoch, not one per tick:\n" + log);
  }

  @Test
  void aNewEpochWarnsAgain() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    MithrilSignerLoop loop =
        new MithrilSignerLoop(
            new EntityRuntimeHarness.FixedObserver(),
            h.aggregator,
            h.custody,
            h.context(),
            new MithrilSignerLoop.Config(Duration.ofSeconds(30), true));
    RuntimeException cause = new IllegalStateException("chunk 0 is not folded");
    String log =
        stderrOf(
            () -> {
              loop.warnCardanoDatabaseDigestUnavailable(640L, cause);
              loop.warnCardanoDatabaseDigestUnavailable(640L, cause);
              loop.warnCardanoDatabaseDigestUnavailable(641L, cause);
              loop.warnCardanoDatabaseDigestUnavailable(641L, cause);
            });
    assertEquals(2, occurrences(log, LINE), "one WARNING per epoch:\n" + log);
    assertEquals(1, occurrences(log, LINE + " 640"), log);
    assertEquals(1, occurrences(log, LINE + " 641"), log);
  }

  private static int occurrences(String haystack, String needle) {
    int n = 0;
    for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
      n++;
    }
    return n;
  }

  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static String stderrOf(ThrowingRunnable call) {
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      call.run();
    } catch (Exception e) {
      throw new AssertionError(e);
    } finally {
      System.setErr(saved);
    }
    return err.toString();
  }
}
