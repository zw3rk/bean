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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (2026-07-15 deep review, LOWLVL-12): {@code ImmutableDb.dropSegment} unlinked a pruned
 * segment only after {@code while (seg.inflight() > 0) Thread.onSpinWait();} — an <b>unbounded</b>
 * busy-wait for its in-flight reads to drain, run while holding the store monitor ({@code
 * pruneBelow} is {@code synchronized}). A single read wedged on a sick disk therefore pinned the
 * spin forever and, with it, the monitor — freezing <em>every</em> {@link ImmutableDb#append} on
 * the settled store (a silent whole-node wedge).
 *
 * <p>The fix bounds the drain like {@code LsmUtxoStore}'s run-close (a max attempt count, then a
 * leave-the-mapping fallback): past the cap it stops closing/unlinking the segment and returns,
 * leaking one segment fd/file — strictly better than freezing the store. The segment is already
 * unhooked from the manager and its blocks removed from the indices before the wait, so the store
 * stays consistent and usable, and the other prunable segments still drop normally.
 *
 * <p>RED before the fix: the pinned (never-draining) reader makes {@code pruneBelow} spin forever,
 * so the pruning thread never terminates within the join budget.
 */
final class Regression_lowlvl12_dropsegment_bounded_spin {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    h[30] = (byte) (b >> 8);
    return h;
  }

  private static byte[] header(int b) {
    return new byte[] {(byte) (b + 100), (byte) (b >> 8)};
  }

  private static byte[] body(int b) {
    return new byte[] {(byte) b, (byte) (b + 1), (byte) (b + 2)};
  }

  /** One block per segment (a ~64 B record exceeds the 40 B budget), so seg id == block number. */
  private static ImmutableDb perBlockSegments(Path store) {
    return new ImmutableDb(store, new SealPolicy(40, 0, 0));
  }

  @Test
  @Timeout(60)
  void pruneWithAWedgedReaderIsBoundedAndLeavesTheStoreUsable(@TempDir Path dir) throws Exception {
    ImmutableDb db = perBlockSegments(dir.resolve("immutable"));
    for (int i = 0; i < 10; i++) {
      db.append(i, 100L * i, hash(i), header(i), body(i)); // slots 0..900, one per segment
    }

    // Simulate a read wedged mid-access on the OLDEST prunable segment (seg 0). dropSegment(seg 0)
    // — the first segment pruneBelow(450) drops — must not spin forever waiting for it to drain.
    db.segmentForTest(0).pinInflightForTest();

    // Run the prune off-thread on a (daemon) virtual thread so a pre-fix unbounded spin cannot wedge
    // the test JVM; the main thread fails fast via the liveness assertion below WITHOUT touching the
    // (monitor-guarded) store, so it never blocks behind a still-spinning pruner.
    AtomicLong removed = new AtomicLong(-1);
    Thread pruner = Thread.ofVirtual().start(() -> removed.set(db.pruneBelow(450))); // drops seg 0..4
    pruner.join(Duration.ofSeconds(15));

    // The bug: an unbounded spin means the pruner is still alive here (spinning under the monitor).
    assertFalse(
        pruner.isAlive(),
        "pruneBelow must bound its inflight-drain wait, not spin forever on a wedged reader");
    assertEquals(5, removed.get(), "blocks with slot < 450 (segments 0..4) are all dropped");

    // Reached only once the prune returned (GREEN). The store stayed consistent and usable despite
    // leaking seg 0's mapping.
    assertEquals(5, db.size(), "index reflects the pruned suffix");
    assertTrue(db.get(hash(0)).isEmpty(), "seg 0's block dropped from the index");
    assertTrue(db.get(hash(4)).isEmpty(), "slot 400 < 450 ⇒ pruned");
    assertArrayEquals(
        body(5), db.get(hash(5)).orElseThrow().body(), "slot 500 ≥ 450 ⇒ kept and readable");
    assertEquals(9, db.tip().orElseThrow().blockNo(), "tip unchanged");

    // Appends still succeed — the monitor was never frozen.
    db.append(10, 1000, hash(10), header(10), body(10));
    assertEquals(10, db.tip().orElseThrow().blockNo(), "append after the bounded prune works");
    assertEquals(6, db.size());
    db.close();
  }
}
