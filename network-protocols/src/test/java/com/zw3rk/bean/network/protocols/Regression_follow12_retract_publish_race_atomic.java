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
package com.zw3rk.bean.network.protocols;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * FOLLOW-12 — {@code PendingHeaderBuffer.retractIfAbsent} must clear its slot atomically.
 *
 * <p>The old body was a check-then-act on a plain {@code volatile}: {@code Pending p = pending; if
 * (p != null && absent) { if (pending == p) pending = null; }}. A {@link
 * PendingHeaderBuffer#publish} of a NEWER forge landing between the {@code pending == p} check and
 * the {@code pending = null} write is silently clobbered — that block loses its fast-path announce
 * (it falls back to the slower ChainDb notify, so it is degraded, not lost, but the announce
 * latency the whole buffer exists to cut is gone). The fix replaces the check-then-act with an
 * {@link java.util.concurrent.atomic.AtomicReference#compareAndSet}, which clears only the exact
 * carrier the retract examined — a concurrent publish makes the CAS fail, leaving the newer entry
 * intact.
 */
final class Regression_follow12_retract_publish_race_atomic {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * Deterministic contract: a retract that examined the OLD carrier must not clobber a NEWER forge
   * published while its {@code absentFromChain} predicate ran. Locks the compare-and-set semantics
   * without a race.
   */
  @Test
  void aRetractOfTheOldEntryDoesNotClobberANewerForgePublishedMeanwhile() {
    PendingHeaderBuffer buf = new PendingHeaderBuffer();
    byte[] older = hash(11);
    byte[] newer = hash(12);
    buf.publish(hash(10), 1100L, older, bytes(100, 40), bytes(101, 80));

    // The predicate reports the OLD block absent — but a newer forge lands (publish) during the test,
    // exactly the interleaving the CAS must survive.
    buf.retractIfAbsent(
        h -> {
          buf.publish(hash(11), 1200L, newer, bytes(120, 40), bytes(121, 80));
          return true; // the older block is gone from our chain
        });

    Optional<Point> pending = buf.pendingPoint();
    assertTrue(pending.isPresent(), "the newer forge is NOT clobbered by the stale retract");
    assertEquals(Point.at(1200L, newer), pending.orElseThrow(), "the newer forge is still pending");
  }

  /**
   * Concurrency: a retract that only ever targets the OLD entry, racing a publish of a NEW entry.
   * Under the atomic compare-and-set the newer entry survives in EVERY interleaving (the CAS can
   * only clear the exact older carrier); the old check-then-act could null it out in the window
   * between the check and the write. Many rounds exercise the race; the invariant holds on every
   * one with the fix, so this never flakes on correct code.
   */
  @Test
  @Timeout(60)
  void concurrentRetractOfTheOldEntryNeverLosesTheNewPublish() throws Exception {
    final int rounds = 20_000;
    byte[] older = hash(11);
    byte[] newer = hash(12);

    for (int i = 0; i < rounds; i++) {
      PendingHeaderBuffer buf = new PendingHeaderBuffer();
      buf.publish(hash(10), 1100L, older, bytes(100, 40), bytes(101, 80));

      CyclicBarrier start = new CyclicBarrier(2);
      // Retractor: only clears if it read the OLDER carrier (predicate matches older's hash only).
      Thread retractor =
          Thread.ofVirtual()
              .start(
                  () -> {
                    await(start);
                    buf.retractIfAbsent(h -> Arrays.equals(h, older));
                  });
      // Publisher: installs the NEWER forge — it must never be lost.
      Thread publisher =
          Thread.ofVirtual()
              .start(
                  () -> {
                    await(start);
                    buf.publish(hash(11), 1200L, newer, bytes(120, 40), bytes(121, 80));
                  });
      retractor.join();
      publisher.join();

      Optional<Point> pending = buf.pendingPoint();
      assertTrue(
          pending.isPresent() && pending.orElseThrow().equals(Point.at(1200L, newer)),
          "round "
              + i
              + ": the newer publish must survive a concurrent retract of the older entry (got "
              + pending
              + ")");
    }
  }

  private static void await(CyclicBarrier b) {
    try {
      b.await();
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }
}
