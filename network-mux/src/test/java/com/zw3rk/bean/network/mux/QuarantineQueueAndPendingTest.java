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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Review of 8c9f1c9ed: the queued copies have a byte budget (drop and count beyond it), a receipt
 * for an item not yet written says "pending" rather than claiming a file, and a boot sweeps the
 * {@code .tmp} files a crash left.
 */
final class QuarantineQueueAndPendingTest {

  @TempDir Path tmp;

  private static Quarantine.Item item() {
    return new Quarantine.Item(
        "tx-submission2", "responder", "p", null, null, new IllegalStateException("x"), null);
  }

  private static void await(java.util.function.BooleanSupplier c) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!c.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertTrue(c.getAsBoolean(), "not within 10 s");
  }

  @Test
  void anItemOverTheQueuedByteBudgetIsDroppedAndCounted() {
    Quarantine.Config tight = new Quarantine.Config(1 << 10, 100, 1 << 20, 64, 4);
    Quarantine q = Quarantine.onDisk(tmp.resolve("q"), tight, "v");
    Quarantine.Receipt r = q.quarantine(item(), new byte[10], 0, 10);
    assertNull(r.file(), "dropped: no file is claimed");
    assertTrue(r.describe().contains("quarantine=dropped"), r.describe());
    assertEquals(1L, q.dropped().get("tx-submission2"));
    assertEquals(0L, q.written().getOrDefault("tx-submission2", 0L));
  }

  @Test
  void aReceiptSaysPendingUntilTheFileIsWritten() throws Exception {
    Quarantine q = Quarantine.onDisk(tmp.resolve("q"), Quarantine.Config.DEFAULTS, "v");
    byte[] bytes = {1, 2, 3, 4};
    Quarantine.Receipt first = q.quarantine(item(), bytes, 0, 4);
    assertTrue(first.pending(), "queued, not yet written");
    assertTrue(first.describe().contains("(pending)"), first.describe());
    await(() -> q.written().getOrDefault("tx-submission2", 0L) == 1L);
    Quarantine.Receipt again = q.quarantine(item(), bytes, 0, 4);
    assertTrue(again.duplicate());
    assertFalse(again.pending(), "written: the file is claimed");
    assertFalse(again.describe().contains("(pending)"), again.describe());
    assertTrue(Files.exists(again.file()));
  }

  @Test
  void aBootSweepsStaleTmpFiles() throws Exception {
    Path dir = Files.createDirectories(tmp.resolve("q"));
    Path stale =
        Files.write(dir.resolve("20261218T000000.000Z-x-p-000000000000.cbor.tmp"), new byte[3]);
    Quarantine.onDisk(dir, Quarantine.Config.DEFAULTS, "v");
    assertFalse(Files.exists(stale), "the half-written file is gone");
  }
}
