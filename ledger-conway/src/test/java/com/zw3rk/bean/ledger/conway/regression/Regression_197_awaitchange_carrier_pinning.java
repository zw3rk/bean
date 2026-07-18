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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * #197 — the all-peers ChainSync wedge birth mechanism: {@code Mempool.awaitChange} must never
 * block in a <b>monitor wait</b> ({@code Object.wait}) on a virtual thread.
 *
 * <p>Captured in the act on darwin-2 (preprod producer, JDK 25.0.3, 2026-07-18, three independent
 * wedge events at 12:12Z / 12:19Z / 12:38Z): every peer's {@code tx-diffuse} virtual thread sits in
 * a 200 ms {@code Object.wait} poll loop on the ONE shared Mempool monitor while holding a blocking
 * {@code RequestTxIds} reply open (TxSubmission2Client.announce, empty mempool — the steady state).
 * A virtual thread's {@code Object.wait} unmounts only if the JEP 491 preempt-freeze ({@code
 * Continuation::try_preempt} → {@code ObjectMonitor::wait}) succeeds; when it fails, the fallback
 * parks the <b>carrier</b> inside the VM ({@code _ParkEvent->park(millis)}) with NO ForkJoinPool
 * compensation. With ~21 such waiters against 8 carriers, once 8 waits pin simultaneously the whole
 * virtual-thread scheduler is captured: the thread dumps show all 8 ForkJoinPool workers "Carrying
 * virtual thread" pinned at {@code Mempool.awaitChange}, 30 {@code mux-ingress} readers
 * RUNNABLE-but-unmounted (ready, starved), and every consume thread parked in {@code
 * MuxChannel.receive} — all 20 peers' {@code cs.i} freeze within ~0.5 s, and only the
 * platform-thread watchdog reconnect recovers.
 *
 * <p>The same production dumps prove the safe alternative: every {@code LockSupport}-based park in
 * the process (mux queues, sockets, sleeps — thousands per second) unmounted cleanly; only the
 * {@code Object.wait} preempt path pinned. The fix therefore moves the mempool change-signal wait
 * onto a {@code ReentrantLock}/{@code Condition} (LockSupport park), which is the designed
 * virtual-thread yield point. This regression pins that invariant mechanically: a waiter parked
 * inside {@code awaitChange} must show no {@code Object.wait} frame.
 *
 * <p>RCA: lode/reports/2026-07-18-197-wedge-birth-rca.md
 */
final class Regression_197_awaitchange_carrier_pinning {

  private static byte[] id(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  private static Transaction.Output out(long coin) {
    byte[] noCredential = new byte[29];
    java.util.Arrays.fill(noCredential, (byte) 0x80);
    return new Transaction.Output(noCredential, Transaction.Value.ada(coin));
  }

  private static Mempool.Tx tx(byte[] txId, List<Transaction.Input> inputs, long coin) {
    Transaction t = new Transaction(txId, inputs, List.of(out(coin)), 0);
    return new Mempool.Tx(t, new WitnessSet(List.of()), 100);
  }

  private static Mempool relaxedTipMempool(Transaction.Input a, long coin) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(a, UtxoEntry.ofCoin(coin));
    return new Mempool(tip, null, -1, 1 << 20);
  }

  /** Poll the waiter until its stack shows it parked inside {@code Mempool.awaitChange}. */
  private static StackTraceElement[] awaitParkedInAwaitChange(Thread waiter) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      Thread.State s = waiter.getState();
      if (s == Thread.State.WAITING || s == Thread.State.TIMED_WAITING) {
        StackTraceElement[] stack = waiter.getStackTrace();
        boolean inAwaitChange = false;
        for (StackTraceElement e : stack) {
          if (e.getClassName().endsWith(".Mempool") && e.getMethodName().equals("awaitChange")) {
            inAwaitChange = true;
            break;
          }
        }
        if (inAwaitChange) {
          return stack;
        }
      }
      Thread.sleep(10);
    }
    throw new AssertionError("waiter never parked inside Mempool.awaitChange");
  }

  @Test
  @DisplayName("#197: a virtual-thread awaitChange waiter parks via LockSupport, not Object.wait")
  void awaitChangeDoesNotMonitorWaitOnVirtualThread() throws Exception {
    Transaction.Input a = new Transaction.Input(id(0), 0);
    Mempool mempool = relaxedTipMempool(a, 1000);
    long v0 = mempool.changeVersion();

    CountDownLatch done = new CountDownLatch(1);
    Thread waiter =
        Thread.ofVirtual()
            .name("test-tx-diffuse")
            .start(
                () -> {
                  // Mirrors TxSubmission2Client.announce's blocking hold: an event-driven
                  // wait for the mempool to grow, bounded by a re-check timeout.
                  mempool.awaitChange(v0, Duration.ofSeconds(10));
                  done.countDown();
                });
    try {
      StackTraceElement[] stack = awaitParkedInAwaitChange(waiter);

      // The #197 birth mechanism: Object.wait on a virtual thread can pin its carrier
      // (JEP 491 preempt-freeze failure fallback — an uncompensated VM-level carrier park).
      // The wait must be a LockSupport park (the designed virtual-thread yield point).
      boolean monitorWait = false;
      for (StackTraceElement e : stack) {
        if (e.getClassName().equals("java.lang.Object") && e.getMethodName().startsWith("wait")) {
          monitorWait = true;
          break;
        }
      }
      assertFalse(
          monitorWait,
          "awaitChange blocked in Object.wait on a virtual thread — the #197 carrier-pinning"
              + " primitive (8 pinned waiters captured all 8 carriers and froze every peer's"
              + " ChainSync). Stack:\n"
              + java.util.Arrays.toString(stack));
    } finally {
      // Wake the waiter so the test never leaks a parked thread: an accepted tx must
      // release it immediately (the event-driven contract).
      assertTrue(mempool.add(tx(id(1), List.of(a), 1000)), "tx accepted");
      assertTrue(done.await(5, TimeUnit.SECONDS), "waiter released by the accept signal");
    }
  }

  @Test
  @DisplayName("#197: interrupting a parked awaitChange waiter returns promptly, flag restored")
  void awaitChangeInterruptReturnsWithFlagRestored() throws Exception {
    Transaction.Input a = new Transaction.Input(id(0), 0);
    Mempool mempool = relaxedTipMempool(a, 1000);
    long v0 = mempool.changeVersion();

    CountDownLatch done = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicBoolean interrupted =
        new java.util.concurrent.atomic.AtomicBoolean();
    Thread waiter =
        Thread.ofVirtual()
            .name("test-tx-diffuse-interrupt")
            .start(
                () -> {
                  mempool.awaitChange(v0, Duration.ofSeconds(30));
                  interrupted.set(Thread.currentThread().isInterrupted());
                  done.countDown();
                });
    awaitParkedInAwaitChange(waiter);
    waiter.interrupt();
    assertTrue(done.await(5, TimeUnit.SECONDS), "interrupt released the waiter promptly");
    assertTrue(interrupted.get(), "interrupt flag restored for the caller (N2nDuplex teardown)");
  }
}
