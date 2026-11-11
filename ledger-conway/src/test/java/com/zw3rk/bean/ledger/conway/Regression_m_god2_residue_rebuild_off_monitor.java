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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.input;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.plutusTx;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.scriptLocked;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.v3;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for <b>M-GOD2-RESIDUE</b>: M-GOD2 ({@code 6a2aaa6fc}) moved phase-2 evaluation off the
 * mempool monitor for {@code admit} only. The full rebuild after a pparams change ({@code
 * revalidate()}'s rebuild branch, {@code revalidate(Map)}), the full-validation upgrade ({@code
 * setFullValidation}) and the rollback re-admit ({@code reAdmitDrainedAbove}) still re-ran every
 * held Plutus transaction's scripts under the monitor. Measured on the unfixed tree ({@link
 * MempoolRebuildMonitorBench}): the adopt path's {@code pruneConfirmed} waited for the whole pass,
 * p50 468 ms for a rebuild and 385 ms for a re-admit of 40 held countdown transactions, linear in
 * the held Plutus set.
 *
 * <p><b>Not covered: the rebuild inside {@code pruneConfirmed}.</b> After a pparams change the
 * next {@code pruneConfirmed} (the adopt path) reaches the full rebuild through its own nested
 * {@code revalidate()}, while it already holds the monitor, so that rebuild still evaluates under
 * the monitor. Only a direct {@code revalidate()} caller gets the off-monitor evaluation.
 *
 * <p>The interleaving is forced by observation, as in {@link Regression_m_god2_phase2_off_monitor}:
 * the probe starts once the worker is seen inside the Plutus evaluator, and fails if it is BLOCKED
 * on the monitor that the evaluating worker owns.
 */
final class Regression_m_god2_residue_rebuild_off_monitor {

  private static final long LONG_MEM = 2_000_000_000L;
  private static final long LONG_STEPS = 10_000_000_000_000L;

  /** Counts {@code n} down to 0, then returns unit: long CPU work that passes. */
  private static final String COUNTDOWN =
      "(program 1.0.0 (lam ctx [(lam l [[l l] (con integer 300000)]) (lam self (lam n (force"
          + " [[[(force (builtin ifThenElse)) [[(builtin lessThanEqualsInteger) n] (con integer"
          + " 0)]] (delay (con unit ()))] (delay [[self self] [[(builtin subtractInteger) n] (con"
          + " integer 1)]])])))]))";

  @Test
  @Timeout(300)
  @DisplayName("(-) a mempool read is not held behind the pparams-change rebuild's CEK")
  void readIsNotHeldBehindTheRebuild() throws Exception {
    Held h = held(0x41);
    // setProtocolParams arms the withhold and runs the rebuild before it returns. A later
    // revalidate() is incremental and never enters the evaluator.
    Thread worker =
        new Thread(
            () -> h.mempool.setProtocolParams(new ProtocolParams(0, 0)), "residue-rebuild");
    assertNotHeldBehind(h.mempool::currentSlot, worker, "setProtocolParams rebuild");
    assertEquals(1, h.mempool.size(), "the passing transaction stays held");
  }

  @Test
  @Timeout(300)
  @DisplayName("(-) the prune is not held behind setFullValidation's CEK")
  void pruneIsNotHeldBehindTheUpgrade() throws Exception {
    Held h = held(0x42);
    Thread worker =
        new Thread(
            () -> h.mempool.setFullValidation(h.base, new ProtocolParams(0, 0), -1),
            "residue-upgrade");
    assertNotHeldBehind(
        () -> h.mempool.pruneConfirmed(List.of(), 1L), worker, "setFullValidation");
    assertEquals(1, h.mempool.size(), "the passing transaction stays held");
  }

  @Test
  @Timeout(300)
  @DisplayName("(-) the prune is not held behind the rollback re-admit's CEK")
  void pruneIsNotHeldBehindTheReadmit() throws Exception {
    Held h = held(0x43);
    h.mempool.remove(List.of(Phase2AdmitFixture.txId(h.tx)), 100L); // confirmed at slot 100
    assertEquals(0, h.mempool.size(), "fixture: drained");
    int[] readmitted = new int[1];
    Thread worker =
        new Thread(() -> readmitted[0] = h.mempool.reAdmitDrainedAbove(99L), "residue-readmit");
    assertNotHeldBehind(
        () -> h.mempool.pruneConfirmed(List.of(), 1L), worker, "reAdmitDrainedAbove");
    assertEquals(1, readmitted[0], "the rolled-back transaction returns");
    assertEquals(0, h.mempool.phase2Reevaluations(), "nothing moved, so the verdict was reused");
  }

  @Test
  @Timeout(300)
  @DisplayName("(+) a pparams change during the rebuild's CEK re-evaluates under the monitor")
  void aStateChangeDuringTheRebuildIsReevaluated() throws Exception {
    Held h = held(0x44);
    Thread worker =
        new Thread(
            () -> h.mempool.setProtocolParams(new ProtocolParams(0, 0)), "residue-rebuild");
    worker.start();
    awaitInEvaluator(worker);
    // The off-monitor verdict was costed under the parameters now being replaced.
    h.mempool.setProtocolParams(new ProtocolParams(0, 0));
    worker.join();
    assertEquals(1, h.mempool.phase2Reevaluations(), "the stale verdict was discarded");
    assertEquals(1, h.mempool.size(), "re-judged under the monitor, it still passes");
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private record Held(Mempool mempool, Map<Transaction.Input, UtxoEntry> base, byte[] tx) {}

  /** A full-validation, phase-2-enforcing mempool holding one long-running, passing Plutus tx. */
  private static Held held(int seed) {
    WitnessSet.PlutusScript script = v3(COUNTDOWN);
    Transaction.Input in = input(seed, 0);
    Transaction.Input collateral = input(0xCC, seed);
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(in, scriptLocked(script, 5_000_000L));
    base.put(collateral, UtxoEntry.ofCoin(5_000_000L));
    Mempool mempool = new Mempool(base, Phase2AdmitFixture.FREE, -1, 1L << 26);
    mempool.setPhase2Enforce(true);
    byte[] tx = plutusTx(in, collateral, 5_000_000L, script, LONG_MEM, LONG_STEPS);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx), "fixture: the countdown passes");
    return new Held(mempool, base, tx);
  }

  /**
   * Start {@code worker}, wait until it evaluates scripts, then run {@code op}: fail if {@code op}
   * is BLOCKED on the monitor the evaluating worker owns.
   */
  private static void assertNotHeldBehind(Runnable op, Thread worker, String what)
      throws Exception {
    worker.start();
    awaitInEvaluator(worker);
    Thread probe = new Thread(op, "residue-probe");
    probe.start();
    ThreadMXBean mx = ManagementFactory.getThreadMXBean();
    while (probe.isAlive()) {
      ThreadInfo info = mx.getThreadInfo(probe.threadId());
      if (info != null
          && info.getThreadState() == Thread.State.BLOCKED
          && info.getLockOwnerId() == worker.threadId()
          && Phase2AdmitFixture.inEvaluator(worker)) {
        worker.join();
        probe.join();
        fail(
            "a mempool operation is BLOCKED on the monitor held by "
                + what
                + " while it executes Plutus scripts (M-GOD2-RESIDUE)");
      }
      Thread.onSpinWait();
    }
    assertTrue(
        worker.isAlive() && Phase2AdmitFixture.inEvaluator(worker),
        "the probe must have completed while " + what + " was still evaluating scripts");
    worker.join();
  }

  /** Spin until {@code t} is observed inside the Plutus evaluator; fail if it finishes first. */
  private static void awaitInEvaluator(Thread t) {
    while (!Phase2AdmitFixture.inEvaluator(t)) {
      assertTrue(t.isAlive(), "the worker finished before it was seen evaluating scripts");
      Thread.onSpinWait();
    }
  }
}
