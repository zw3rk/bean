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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for <b>M-GOD2</b> (2026-09-18 adversarial review, Medium): phase-2 CEK evaluation ran
 * under the {@code synchronized} mempool monitor, so every other mempool operation — the adopt
 * path's {@code pruneConfirmed}, {@code revalidate}, other admissions — queued behind script
 * execution. Measured on the unfixed tree ({@link MempoolPhase2MonitorBench}): under a 4-thread
 * Plutus flood at the mainnet {@code maxTxExUnits}, one {@code pruneConfirmed} waited p50 350-960
 * ms and up to 3.7 s.
 *
 * <p>The fix evaluates the scripts off the monitor against inputs captured under it, and commits
 * the verdict under the monitor only while that capture still describes the mempool state.
 *
 * <p>The interleaving is forced by observation, not by timing: the probe starts only once the
 * admitting thread is seen inside the Plutus evaluator, and the verdict is either "the probe
 * finished while the admitter was still evaluating" (fixed) or "the probe is BLOCKED on the monitor
 * the evaluating admitter owns" (the defect).
 */
final class Regression_m_god2_phase2_off_monitor {

  /** A budget large enough that {@link Phase2AdmitFixture#OMEGA} runs for a long while. */
  private static final long LONG_MEM = 2_000_000_000L;

  private static final long LONG_STEPS = 10_000_000_000_000L;

  @Test
  @Timeout(120)
  @DisplayName("(-) the adopt-path prune is not held behind another admission's CEK")
  void pruneIsNotHeldBehindAnAdmissionsCek() throws Exception {
    Heavy h = heavy(0x31);
    Thread admitter = new Thread(() -> h.mempool.admit(h.tx), "god2-admitter");
    admitter.start();
    awaitInEvaluator(admitter);

    Thread probe = new Thread(() -> h.mempool.pruneConfirmed(List.of(), 1L), "god2-prune");
    probe.start();
    ThreadMXBean mx = ManagementFactory.getThreadMXBean();
    while (probe.isAlive()) {
      ThreadInfo info = mx.getThreadInfo(probe.threadId());
      if (info != null
          && info.getThreadState() == Thread.State.BLOCKED
          && info.getLockOwnerId() == admitter.threadId()
          && Phase2AdmitFixture.inEvaluator(admitter)) {
        admitter.join();
        probe.join();
        fail(
            "pruneConfirmed is BLOCKED on the mempool monitor held by an admission that is"
                + " executing Plutus scripts (lock "
                + info.getLockName()
                + ") — the adopt path queues behind CEK work (M-GOD2)");
      }
      Thread.onSpinWait();
    }
    assertTrue(
        admitter.isAlive() && Phase2AdmitFixture.inEvaluator(admitter),
        "the prune must have completed while the admission was still evaluating scripts");
    admitter.join();
  }

  @Test
  @Timeout(120)
  @DisplayName("(-) a second admission is not held behind another admission's CEK")
  void secondAdmissionIsNotHeldBehindACek() throws Exception {
    Heavy h = heavy(0x32);
    Transaction.Input plain = input(0x61, 0);
    h.base.put(plain, UtxoEntry.ofCoin(2_000_000L));
    h.mempool.revalidate();
    byte[] transfer = Phase2AdmitFixture.transferTx(plain, 2_000_000L);

    Thread admitter = new Thread(() -> h.mempool.admit(h.tx), "god2-admitter");
    admitter.start();
    awaitInEvaluator(admitter);

    AtomicReference<Mempool.Result> second = new AtomicReference<>();
    Thread other = new Thread(() -> second.set(h.mempool.admit(transfer)), "god2-second");
    other.start();
    ThreadMXBean mx = ManagementFactory.getThreadMXBean();
    while (other.isAlive()) {
      ThreadInfo info = mx.getThreadInfo(other.threadId());
      if (info != null
          && info.getThreadState() == Thread.State.BLOCKED
          && info.getLockOwnerId() == admitter.threadId()
          && Phase2AdmitFixture.inEvaluator(admitter)) {
        admitter.join();
        other.join();
        fail("a script-free admission is BLOCKED behind another admission's CEK (M-GOD2)");
      }
      Thread.onSpinWait();
    }
    assertTrue(admitter.isAlive(), "the transfer must have been admitted during the CEK");
    assertInstanceOf(Mempool.Accepted.class, second.get());
    admitter.join();
  }

  @Test
  @DisplayName("(+) verdicts are unchanged: a passing script is admitted, a failing one refused")
  void verdictsAreUnchanged() {
    WitnessSet.PlutusScript pass = v3(Phase2AdmitFixture.PASS);
    WitnessSet.PlutusScript loop = v3(Phase2AdmitFixture.OMEGA);
    Transaction.Input a = input(0x71, 0);
    Transaction.Input b = input(0x72, 0);
    Transaction.Input collateral = input(0xCC, 7);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(a, scriptLocked(pass, 3_000_000L));
    utxo.put(b, scriptLocked(loop, 3_000_000L));
    utxo.put(collateral, UtxoEntry.ofCoin(5_000_000L));
    Mempool mempool = Phase2AdmitFixture.mempool(utxo);
    List<TxObserver.Verdict> seen = new ArrayList<>();
    mempool.observe(o -> seen.add(o.verdict()));

    byte[] ok = plutusTx(a, collateral, 3_000_000L, pass, 1_000_000L, 1_000_000L);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(ok));
    assertTrue(mempool.hasTx(Phase2AdmitFixture.txId(ok)));

    byte[] bad = plutusTx(b, collateral, 3_000_000L, loop, 100_000L, 100_000_000L);
    Mempool.Rejected r = assertInstanceOf(Mempool.Rejected.class, mempool.admit(bad));
    assertTrue(r.reason().startsWith("phase-2 script validation failed"), r.reason());
    assertInstanceOf(ConwayApplyTxErr.ValidationTagMismatch.class, r.structured().orElseThrow());
    assertFalse(mempool.hasTx(Phase2AdmitFixture.txId(bad)));

    assertEquals(
        List.of(TxObserver.Verdict.ACCEPTED, TxObserver.Verdict.INVALID),
        seen,
        "the observer sees exactly one verdict per admission — a deferred first pass is silent");
    assertEquals(0, mempool.phase2Reevaluations(), "nothing changed, so nothing re-evaluated");
  }

  @Test
  @Timeout(120)
  @DisplayName("(+) a state change during the CEK re-evaluates under the monitor")
  void aStateChangeDuringTheCekIsReevaluated() throws Exception {
    Heavy h = heavy(0x33);
    AtomicReference<Mempool.Result> result = new AtomicReference<>();
    Thread admitter = new Thread(() -> result.set(h.mempool.admit(h.tx)), "god2-admitter");
    admitter.start();
    awaitInEvaluator(admitter);
    // The captured verdict was costed under the old parameters; it must not be committed.
    h.mempool.setProtocolParams(new ProtocolParams(0, 0));
    admitter.join();

    Mempool.Rejected r = assertInstanceOf(Mempool.Rejected.class, result.get());
    assertTrue(r.reason().startsWith("phase-2 script validation failed"), r.reason());
    assertEquals(1, h.mempool.phase2Reevaluations(), "the stale verdict was discarded");
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private record Heavy(Mempool mempool, Map<Transaction.Input, UtxoEntry> base, byte[] tx) {}

  /** A mempool plus a budget-exhausting Plutus spend that evaluates for a long while. */
  private static Heavy heavy(int seed) {
    WitnessSet.PlutusScript loop = v3(Phase2AdmitFixture.OMEGA);
    Transaction.Input in = input(seed, 0);
    Transaction.Input collateral = input(0xCC, seed);
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(in, scriptLocked(loop, 5_000_000L));
    base.put(collateral, UtxoEntry.ofCoin(5_000_000L));
    Mempool mempool = new Mempool(base, Phase2AdmitFixture.FREE, -1, 1L << 26);
    mempool.setPhase2Enforce(true);
    return new Heavy(
        mempool, base, plutusTx(in, collateral, 5_000_000L, loop, LONG_MEM, LONG_STEPS));
  }

  /** Spin until {@code t} is observed inside the Plutus evaluator; fail if it finishes first. */
  private static void awaitInEvaluator(Thread t) {
    while (!Phase2AdmitFixture.inEvaluator(t)) {
      assertTrue(t.isAlive(), "the admission finished before it was seen evaluating scripts");
      Thread.onSpinWait();
    }
  }
}
