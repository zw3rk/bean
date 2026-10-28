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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * E21 / Fable H2: {@link ChainDb#switchToForkGuarded} evaluates the commit guard, the displaced
 * probe and the switch in ONE monitor section, and on the fenced path takes the settle fence BEFORE
 * (and off) the monitor. A caller that held the monitor across {@code switchToFork} would park in
 * {@code awaitSettleQuiescent} while the settler needs the monitor to clear {@code settleInFlight}:
 * a deadlock. These tests drive the fenced path with the latched settle appender and a settle in
 * flight.
 */
final class Regression_e21_switch_to_fork_guarded {

  private static final int K = 2;

  private static byte[] hash32(int n, int variant) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    b[1] = (byte) variant;
    b[31] = (byte) 0xAB;
    return b;
  }

  private static ChainDb.Block block(int n) {
    return new ChainDb.Block(
        n,
        100L * n,
        hash32(n, 0),
        n == 0 ? new byte[0] : hash32(n - 1, 0),
        new byte[] {(byte) n},
        new byte[] {(byte) 0x02});
  }

  /** The fork block 2' whose parent is the (unvaried) block 1. */
  private static ChainDb.Block fork2() {
    return new ChainDb.Block(
        2, 201, hash32(2, 9), hash32(1, 0), new byte[] {(byte) 0x72}, new byte[] {(byte) 0x02});
  }

  private record Held(ChainDb db, ImmutableDb immutable, CountDownLatch releaseAppend) {
    void release() {
      releaseAppend.countDown();
    }
  }

  /** Blocks 0..5, k = 2, the settler parked inside the first append (a settle in flight). */
  private static Held holdSettle(Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    CountDownLatch enteredAppend = new CountDownLatch(1);
    CountDownLatch releaseAppend = new CountDownLatch(1);
    ChainDb.SettleAppender latched =
        (blockNo, slotNo, hash, header, body) -> {
          enteredAppend.countDown();
          try {
            releaseAppend.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          immutable.append(blockNo, slotNo, hash, header, body, false);
        };
    ChainDb db = new ChainDb(immutable, K, latched);
    for (int n = 0; n <= 5; n++) {
      assertTrue(db.addBlock(block(n)));
    }
    assertTrue(enteredAppend.await(5, TimeUnit.SECONDS), "settler is inside the first append");
    return new Held(db, immutable, releaseAppend);
  }

  private static void awaitParkedIn(Thread waiter, String method) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Thread.State state = waiter.getState();
      if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
        for (StackTraceElement frame : waiter.getStackTrace()) {
          if (frame.getClassName().endsWith(".ChainDb") && frame.getMethodName().equals(method)) {
            return;
          }
        }
      }
      Thread.sleep(10);
    }
    throw new AssertionError("never parked in ChainDb." + method + " state=" + waiter.getState());
  }

  /**
   * (+) fenced path, settle in flight: the trusted deep re-anchor onto block 1 parks in the settle
   * fence OFF the monitor (another thread can enter it meanwhile), then runs guard + probe + switch
   * in one monitor section once the settle completes.
   */
  @Test
  @Timeout(60)
  void theFencedPathTakesTheFenceOffTheMonitorThenGuardsAndSwitchesInOneSection(@TempDir Path dir)
      throws Exception {
    Held held = holdSettle(dir);
    try {
      AtomicInteger guardCalls = new AtomicInteger();
      AtomicBoolean guardHeldMonitor = new AtomicBoolean();
      AtomicBoolean probeHeldMonitor = new AtomicBoolean();
      AtomicReference<ChainDb.GuardedFork> result = new AtomicReference<>();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread reanchor =
          new Thread(
              () -> {
                try {
                  result.set(
                      held.db()
                          .switchToForkGuarded(
                              hash32(1, 0),
                              List.of(fork2()),
                              true,
                              () -> {
                                guardCalls.incrementAndGet();
                                guardHeldMonitor.set(Thread.holdsLock(held.db()));
                                return true;
                              },
                              () -> {
                                probeHeldMonitor.set(Thread.holdsLock(held.db()));
                                List<StoredBlock> above = new ArrayList<>();
                                var next = held.db().next(hash32(1, 0));
                                while (next.isPresent()) {
                                  above.add(next.get());
                                  next = held.db().next(next.get().hash());
                                }
                                return above;
                              }));
                } catch (Throwable t) {
                  failure.set(t);
                }
              },
              "e21-fenced-guarded");
      reanchor.start();
      awaitParkedIn(reanchor, "awaitSettleQuiescent");
      assertNull(result.get(), "still fenced: the settle is in flight");
      assertEquals(0, guardCalls.get(), "the guard does not run before the fence is held");
      // The fence wait is OFF the monitor: a reader enters it while the re-anchor is parked.
      assertEquals(
          5, held.db().tip().orElseThrow().blockNo(), "the monitor is free during the wait");
      held.release();
      reanchor.join(10_000);
      assertFalse(reanchor.isAlive(), "the re-anchor completes once the settle does");
      assertNull(failure.get(), "no failure: " + failure.get());
      ChainDb.GuardedFork fork = result.get();
      assertTrue(fork.switched() && !fork.guardAborted());
      assertEquals(1, guardCalls.get(), "the guard ran exactly once");
      assertTrue(
          guardHeldMonitor.get() && probeHeldMonitor.get(), "guard and probe hold the monitor");
      assertEquals(4, fork.displaced().size(), "blocks 2..5 are the displaced suffix");
      assertEquals(2, held.db().tip().orElseThrow().blockNo());
      assertEquals(9, held.db().tip().orElseThrow().hash()[1], "tip is fork block 2'");
    } finally {
      held.release();
      held.db().close();
    }
  }

  /** (-) fenced path: a failing guard aborts with nothing mutated and the fence released. */
  @Test
  @Timeout(60)
  void aGuardThatFailsOnTheFencedPathMutatesNothing(@TempDir Path dir) throws Exception {
    Held held = holdSettle(dir);
    try {
      held.release();
      ChainDb.GuardedFork fork =
          held.db()
              .switchToForkGuarded(
                  hash32(1, 0), List.of(fork2()), true, () -> false, () -> List.of());
      assertTrue(fork.guardAborted());
      assertFalse(fork.switched());
      assertEquals(5, held.db().tip().orElseThrow().blockNo(), "nothing mutated");
      assertTrue(
          held.db().rollbackTo(hash32(4, 0)),
          "the fence was released: an ordinary rollback still works");
    } finally {
      held.release();
      held.db().close();
    }
  }

  /** (+) structural fast path: ancestor in the fragment, no fence, same single-section contract. */
  @Test
  @Timeout(60)
  void theFastPathGuardsAndSwitchesInOneSection(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int n = 0; n <= 3; n++) {
        assertTrue(db.addBlock(block(n)));
      }
      AtomicBoolean heldMonitor = new AtomicBoolean();
      ChainDb.GuardedFork fork =
          db.switchToForkGuarded(
              hash32(1, 0),
              List.of(fork2()),
              false,
              () -> {
                heldMonitor.set(Thread.holdsLock(db));
                return true;
              },
              () -> List.of(db.tip().orElseThrow()));
      assertTrue(fork.switched());
      assertTrue(heldMonitor.get());
      assertEquals(3, fork.displaced().get(0).blockNo(), "probe saw the pre-switch tip");
      ChainDb.GuardedFork aborted =
          db.switchToForkGuarded(
              hash32(1, 0), List.of(fork2()), false, () -> false, () -> List.of());
      assertTrue(aborted.guardAborted() && !aborted.switched());
    }
  }

  /**
   * (+) a long wait names the guarded section: a forge append blocked behind the guard reads {@code
   * switchToForkGuarded} from {@link ChainDb#monitorHolderDescription()}.
   */
  @Test
  @Timeout(60)
  void aLongMonitorWaitNamesSwitchToForkGuarded(@TempDir Path dir) throws Exception {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int n = 0; n <= 3; n++) {
        assertTrue(db.addBlock(block(n)));
      }
      CountDownLatch inGuard = new CountDownLatch(1);
      CountDownLatch releaseGuard = new CountDownLatch(1);
      Thread switcher =
          new Thread(
              () ->
                  db.switchToForkGuarded(
                      hash32(1, 0),
                      List.of(fork2()),
                      false,
                      () -> {
                        inGuard.countDown();
                        try {
                          releaseGuard.await();
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                        return false;
                      },
                      () -> List.of()),
              "e21-switcher");
      switcher.start();
      assertTrue(inGuard.await(5, TimeUnit.SECONDS));
      Thread forge =
          new Thread(
              () -> db.addBlockTimed(block(4), new long[ChainDb.TIMED_LEN]), "e21-forge-append");
      forge.start();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (forge.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      assertEquals(Thread.State.BLOCKED, forge.getState(), "the append waits on the monitor");
      releaseGuard.countDown();
      forge.join(10_000);
      switcher.join(10_000);
      String holder = db.monitorHolderDescription();
      assertTrue(
          holder != null && holder.startsWith("switchToForkGuarded"),
          "the wait names the guarded section, got: " + holder);
    }
  }
}
