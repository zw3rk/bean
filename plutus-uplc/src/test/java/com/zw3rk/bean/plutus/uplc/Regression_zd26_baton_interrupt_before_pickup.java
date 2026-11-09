/* Copyright 2026 zw3rk pte. ltd. and Moritz Angermann <moritz@zw3rk.com> (Apache-2.0) */
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * ZD26: a caller interrupted before the baton worker picked its task up used to leave the baton
 * busy forever and the worker hot-spinning in park(). Callers that arrive already interrupted bail
 * out at once, which hits that window reliably across many iterations.
 */
class Regression_zd26_baton_interrupt_before_pickup {

  private static AtomicBoolean busyFlag() throws Exception {
    Field baton = DeepStack.class.getDeclaredField("BATON");
    baton.setAccessible(true);
    Object worker = baton.get(null);
    Field busy = worker.getClass().getDeclaredField("busy");
    busy.setAccessible(true);
    return (AtomicBoolean) busy.get(worker);
  }

  private static long batonCpuNanos() {
    ThreadMXBean mx = ManagementFactory.getThreadMXBean();
    for (Thread t : Thread.getAllStackTraces().keySet()) {
      if (t.getName().equals("bean-uplc-deep-stack-baton")) {
        return mx.getThreadCpuTime(t.threadId());
      }
    }
    throw new AssertionError("baton thread not found");
  }

  @Test
  void interruptedCallersNeverWedgeTheBatonOrSpinTheWorker() throws Exception {
    // (+) warm the baton, then storm it with already-interrupted callers.
    assertEquals("ok", DeepStack.run("warm", () -> "ok"));
    for (int i = 0; i < 3000; i++) {
      Thread.currentThread().interrupt();
      try {
        DeepStack.run("storm", () -> "x");
      } catch (IllegalStateException expected) {
        // fail-closed interrupted caller
      } finally {
        Thread.interrupted();
      }
    }
    AtomicBoolean busy = busyFlag();
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (busy.get() && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertFalse(busy.get(), "baton busy flag must be released after interrupted callers");

    // (-) a wedged worker burns a core; a healthy idle one burns ~nothing.
    Thread.sleep(200);
    long before = batonCpuNanos();
    Thread.sleep(500);
    long burnt = batonCpuNanos() - before;
    assertTrue(burnt < 250_000_000L, "idle baton worker burnt " + burnt + " ns CPU in 500 ms");

    // and the baton still serves uncontended callers on the fast path
    assertEquals("after", DeepStack.run("after", () -> "after"));
    assertFalse(busy.get(), "baton released after a normal run");
  }
}
