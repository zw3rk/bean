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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for the residual named by {@link Regression_m_god2_residue_rebuild_off_monitor}: after
 * a pparams change, {@code pruneConfirmed} (the adopt path) reaches the full rebuild through its
 * nested {@code revalidate()} while it already holds the mempool monitor, so that rebuild still
 * evaluates scripts under the monitor. M-GOD2-RESIDUE moved the direct {@code revalidate()} caller
 * off the monitor and left this nested one. {@code setProtocolParams} now runs that rebuild itself,
 * off the monitor, before it returns — the worker below is that call.
 *
 * <p>Two forced interleavings, no sleeps. (a) observes the worker inside the evaluator, as the
 * residue regression does, and fails if a mempool read is BLOCKED on the monitor that worker owns.
 * (b) opens a latch only once that observation is true, and only then reads the forge snapshot, so
 * the read cannot land before or after the rebuild's script pass.
 */
final class Regression_prune_confirmed_rebuild_off_lock {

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
  @DisplayName("(-) a mempool read is not held behind the pparams rebuild")
  void readIsNotHeldBehindPruneConfirmedRebuild() throws Exception {
    Held h = held(0x51);
    Thread worker =
        new Thread(
            () -> h.mempool.setProtocolParams(new ProtocolParams(0, 0)), "pparams-rebuild");
    assertNotHeldBehind(h.mempool::currentSlot, worker, "setProtocolParams");
    assertEquals(1, h.mempool.size(), "the passing transaction stays held");
    assertFalse(
        h.mempool.forgeRebuildPending(), "the rebuild that setProtocolParams runs releases the forge");
  }

  @Test
  @Timeout(300)
  @DisplayName("(-) a forge snapshot taken mid-rebuild does not pack a stale tx")
  void forgeSnapshotMidRebuildDoesNotPackAStaleTx() throws Exception {
    Held h = held(0x52);
    byte[] id = Phase2AdmitFixture.txId(h.tx);
    CountDownLatch evaluating = new CountDownLatch(1);
    CountDownLatch sampled = new CountDownLatch(1);
    AtomicReference<List<Mempool.Tx>> snap = new AtomicReference<>();
    AtomicReference<Mempool.ForgeValidationState> state = new AtomicReference<>();
    Thread worker =
        new Thread(
            () -> h.mempool.setProtocolParams(new ProtocolParams(0, 0)), "pparams-rebuild");
    Thread sampler =
        new Thread(
            () -> {
              try {
                if (!evaluating.await(60, TimeUnit.SECONDS)) {
                  return;
                }
                snap.set(h.mempool.forgeSnapshot());
                state.set(h.mempool.forgeValidationState());
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              } finally {
                sampled.countDown();
              }
            },
            "forge-sampler");
    sampler.start();
    worker.start();
    while (!Phase2AdmitFixture.inEvaluator(worker)) {
      assertTrue(worker.isAlive(), "setProtocolParams finished before it evaluated scripts");
      Thread.onSpinWait();
    }
    // The latch is the interleaving: the sampler reads only after this observation.
    evaluating.countDown();
    assertTrue(sampled.await(60, TimeUnit.SECONDS), "the forge sampler did not finish");
    assertTrue(
        worker.isAlive() && Phase2AdmitFixture.inEvaluator(worker),
        "the forge snapshot must be read while setProtocolParams is still evaluating scripts");
    boolean packed =
        snap.get().stream().anyMatch(tx -> Arrays.equals(tx.transaction().txId(), id));
    assertFalse(
        packed,
        "a forge snapshot taken mid-rebuild packs a tx validated under stale pparams ("
            + snap.get().size()
            + " tx)");
    assertNull(
        state.get(), "forgeValidationState authorized a pack before the rebuild committed");
    worker.join();
    sampler.join();
    assertEquals(1, h.mempool.size(), "the rebuild keeps the transaction once it commits");
    assertEquals(1, h.mempool.forgeSnapshot().size(), "the forge gate lifts after the rebuild");
    assertNotNull(h.mempool.forgeValidationState(), "forge state returns with the committed view");
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private record Held(Mempool mempool, byte[] tx) {}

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
    return new Held(mempool, tx);
  }

  /**
   * Start {@code worker}, wait until it evaluates scripts, then run {@code op}: fail if {@code op}
   * is BLOCKED on the monitor the evaluating worker owns.
   */
  private static void assertNotHeldBehind(Runnable op, Thread worker, String what)
      throws Exception {
    worker.start();
    awaitInEvaluator(worker);
    Thread probe = new Thread(op, "prune-probe");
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
                + " while it executes Plutus scripts (PRUNE-NESTED-REBUILD)");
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
