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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (2026-07-15 deep review, LOWLVL-7): {@link ImmutableDb#close()} mutated the store —
 * {@code active.sync()} + {@code writeIndex()} (the sidecar) + every {@code Segment.close()} — while
 * being the <em>only</em> such method that was <b>not</b> {@code synchronized}, unlike {@link
 * ImmutableDb#append}, {@link ImmutableDb#sync()} and {@link ImmutableDb#pruneBelow}. Production is
 * safe only because {@code ChainDb.close()} joins the off-monitor settler first; but any other
 * caller (a test, a tool, the from-genesis loader) that closed the store while a batch append was
 * in flight could interleave close's sidecar write with an append's index mutation — persisting a
 * half-updated {@code index} sidecar — or close a segment channel mid-{@code Segment.append}.
 *
 * <p>The fix marks {@code close()} {@code synchronized}, so it serialises with every other mutating
 * method on the store monitor and can never interleave with an in-flight append. {@code close()}
 * only calls into {@link Segment} (which never re-enters the store monitor) and the private {@code
 * writeIndex()}, so the monitor cannot self-deadlock — {@code closesUnderConcurrentReadsNeverWedge}
 * pins that.
 */
final class Regression_lowlvl7_close_synchronized_vs_append {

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

  /**
   * The mechanical guarantee: {@code close()} carries the {@code synchronized} modifier, so the JVM
   * serialises it against {@code append}/{@code sync}/{@code pruneBelow} on the same monitor. This
   * is the one-word LOWLVL-7 fix expressed as an invariant — it fails on the pre-fix code and can
   * never silently regress.
   */
  @Test
  void closeIsSynchronizedAgainstTheMutatingMethods() throws Exception {
    int mods = ImmutableDb.class.getDeclaredMethod("close").getModifiers();
    assertTrue(
        Modifier.isSynchronized(mods),
        "ImmutableDb.close() must be synchronized so it cannot interleave with append/sync/prune");
  }

  /**
   * A batch appended with {@code fsync=false} + one {@code sync()}, then {@code close()}, must
   * reopen (via the sidecar) to a byte-consistent store: the sidecar close writes is never partial.
   */
  @Test
  void closeAfterABatchAppendReopensToAConsistentStore(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store)) {
      for (int i = 0; i < 12; i++) {
        db.append(i, 100L * i, hash(i), header(i), body(i), false); // deferred fsync
      }
      db.sync();
    } // close() flushes the tail + writes the index sidecar under the monitor

    try (ImmutableDb reopened = new ImmutableDb(store)) {
      assertEquals(12, reopened.size(), "every appended block survived close+reopen");
      assertEquals(11, reopened.tip().orElseThrow().blockNo(), "tip is the last appended block");
      for (int i = 0; i < 12; i++) {
        assertArrayEquals(
            body(i), reopened.get(hash(i)).orElseThrow().body(), "block " + i + " intact");
      }
    }
  }

  /**
   * No self-deadlock: with concurrent readers hammering the store, a full append→close cycle must
   * complete promptly. A synchronized {@code close()} that (hypothetically) re-entered a
   * store-monitor method would wedge here; it does not, because it only touches {@link Segment}.
   */
  @Test
  @Timeout(30)
  void closesUnderConcurrentReadsNeverWedge(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    AtomicBoolean stop = new AtomicBoolean(false);
    ImmutableDb db = new ImmutableDb(store);
    for (int i = 0; i < 8; i++) {
      db.append(i, 100L * i, hash(i), header(i), body(i));
    }
    CountDownLatch readerUp = new CountDownLatch(1);
    Thread reader =
        Thread.ofVirtual()
            .start(
                () -> {
                  readerUp.countDown();
                  while (!stop.get()) {
                    db.get(hash(3)); // lock-free reads racing the close
                    db.tipNumber();
                  }
                });
    assertTrue(readerUp.await(5, TimeUnit.SECONDS), "reader started");
    db.append(8, 800, hash(8), header(8), body(8));
    db.close(); // must return promptly even while reads are in flight
    stop.set(true);
    reader.join();

    try (ImmutableDb reopened = new ImmutableDb(store)) {
      assertEquals(9, reopened.size(), "close persisted the full 0..8 chain");
      assertEquals(8, reopened.tip().orElseThrow().blockNo());
    }
  }
}
