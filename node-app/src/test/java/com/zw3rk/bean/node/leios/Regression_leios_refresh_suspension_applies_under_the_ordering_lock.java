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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A committee refresh must apply its VOTING-STATE transition in the same act that claims its place
 * in the freshness ordering — not afterwards.
 *
 * <p><b>The defect.</b> {@code refreshCommittee} took the freshness decision under {@code
 * committeeLifecycle}'s write lock and got the ordering of the DECISIONS right: both outcomes claim
 * {@code newestRefreshConsidered}, and a superseded outcome changes nothing. But the externally
 * visible side effects — {@code suspendVoting} on the empty path, {@code resumeVoting} on the
 * success path — ran AFTER that lock was released. Two refreshes could therefore claim their
 * tickets in one order and apply their transitions in the opposite one.
 *
 * <p><b>What that costs, in both directions.</b>
 *
 * <ul>
 *   <li>An older SUCCESS takes ticket 1 and releases the lock. A newer EMPTY takes ticket 2 and
 *       suspends voting. The older success then lifts that suspension: the node announces that
 *       voting RESUMED while its seat table cannot be re-derived.
 *   <li>An older EMPTY takes ticket 1 and releases the lock. A newer SUCCESS takes ticket 2 and
 *       recovers the node. The older empty then suspends it again: the node goes silent on the
 *       strength of a join failure against an epoch it has already moved past.
 * </ul>
 *
 * <p>Epoch binding ({@code CommitteeState.sourceEpoch}) means neither case casts or certifies
 * wrongly — both fail closed. This is a LIVENESS and false-operator-signal defect, and the
 * suspension exists for exactly one purpose: to tell an operator the truth about why the node is
 * silent ({@code BEAN-ADR-20260817-10}).
 *
 * <p><b>The rule.</b> The transition is applied under the same write lock that claims the ticket,
 * so the two orders are one order. Only the LOGGING is deferred — I/O must stay out of a fair write
 * lock that every voter is queued behind.
 *
 * <p><b>Deterministic by construction, not raced.</b> {@code refreshCommittee} is the composition
 * of {@link LeiosProducerService#applyRefresh} (everything up to the lock release) and {@link
 * LeiosProducerService#reportRefresh} (everything after it). Driving the two halves separately
 * states "an older refresh paused at the instant it released the lock, a newer one ran to
 * completion, the older one then finished" exactly — sequentially, with no threads, no sleeps and
 * nothing decided by who wins a scheduling race. Calling both halves in immediate succession is
 * what production does.
 */
final class Regression_leios_refresh_suspension_applies_under_the_ordering_lock {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 11 + i + 1);
    }
    return b;
  }

  private static final byte[] P0 = pool(0); // bean's own pool
  private static final byte[] P1 = pool(1);
  private static final byte[] P2 = pool(2);

  /** Committee A: bean (100) + P1 (300) — the committee the service boots on. */
  private static LeiosBlsStakeDistribution distA() {
    return LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300)));
  }

  /** Committee B: A plus P2 (400). Every seat renumbers, so installing it is visible. */
  private static LeiosBlsStakeDistribution distB() {
    return LeiosTestStake.keyed(
        List.of(new PoolStake(P0, 100), new PoolStake(P1, 300), new PoolStake(P2, 400)));
  }

  /** What a failed {@code leios_key} join hands the refresh: nothing at all. */
  private static LeiosBlsStakeDistribution joinFailed() {
    return LeiosTestStake.keyed(List.of());
  }

  private static LeiosProducerService serviceOnA() {
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            distA(),
            LeiosTestStake.operators(List.of(P0)),
            List.of(P0),
            PARAMS,
            new Mempool(new HashMap<>(), null, -1, 1 << 20),
            new LeiosProducerStore())
        .orElseThrow();
  }

  /** Run {@code body} with {@code System.err} captured, and return what it printed. */
  private static String captureErr(Runnable body) {
    PrintStream saved = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      body.run();
    } finally {
      System.setErr(saved);
    }
    return buf.toString(StandardCharsets.UTF_8);
  }

  /**
   * (-) DIRECTION ONE. An older SUCCESS, paused at the lock release, must not lift the suspension a
   * newer EMPTY imposed while it was paused.
   */
  @Test
  @DisplayName("(-) an older success paused at the lock release must not lift a newer suspension")
  void anOlderSuccessPausedAtTheLockReleaseMustNotLiftANewerSuspension() {
    LeiosProducerService svc = serviceOnA();

    // Epoch E (ticket 1) reaches the instant its write lock is released. It is the freshest refresh
    // so far, so it legitimately installs committee B.
    LeiosProducerService.RefreshDecision older = svc.applyRefresh(0, distB(), 1);
    assertFalse(
        svc.votingSuspended(), "precondition: nothing has suspended voting up to this point");

    // Epoch E+1 (ticket 2) runs to completion inside that window: its leios_key join failed, so it
    // claims the watermark and stops voting.
    assertFalse(svc.refreshCommittee(0, joinFailed(), 2), "an empty refresh swaps nothing");
    assertTrue(svc.votingSuspended(), "precondition: the newer refresh suspended voting");

    // The older refresh now finishes. Everything left for it to do is I/O.
    String log = captureErr(() -> svc.reportRefresh(older));

    assertTrue(
        svc.votingSuspended(),
        "voting must stay suspended: the refresh that proved the seat table can be re-derived is"
            + " the OLDER one, and the node has moved past the epoch it read. Lifting here reports"
            + " a recovery while epoch binding refuses every current-epoch slot — the node is"
            + " silent and says it is not");
    assertFalse(
        log.contains("voting RESUMES"),
        "and it must not announce a recovery that did not happen: " + log);
    assertTrue(svc.status().contains("voting=SUSPENDED"), svc.status());
  }

  /**
   * (-) DIRECTION TWO, the symmetric half. An older EMPTY, paused at the lock release, must not
   * suspend a node that a newer SUCCESS recovered while it was paused.
   */
  @Test
  @DisplayName("(-) an older empty paused at the lock release must not re-suspend a recovered node")
  void anOlderEmptyPausedAtTheLockReleaseMustNotResuspendARecoveredNode() {
    LeiosProducerService svc = serviceOnA();

    // Epoch E (ticket 1) comes back empty and reaches the instant its write lock is released.
    LeiosProducerService.RefreshDecision older = svc.applyRefresh(0, joinFailed(), 1);

    // Epoch E+1 (ticket 2) runs to completion inside that window: the join worked again, the seat
    // table is current, the node is voting.
    assertTrue(svc.refreshCommittee(0, distB(), 2), "the newer refresh re-derives and installs");
    assertFalse(svc.votingSuspended(), "precondition: the newer refresh has the node voting");

    // The older refresh now finishes. Everything left for it to do is I/O.
    captureErr(() -> svc.reportRefresh(older));

    assertFalse(
        svc.votingSuspended(),
        "the join that failed was reading an epoch the node has already moved past, so it says"
            + " nothing about the committee in force — suspending on it silences a node whose seat"
            + " table is current and re-derivable, and only a later refresh can wake it again");
    assertFalse(svc.status().contains("voting=SUSPENDED"), svc.status());
    assertEquals(1L, svc.currentCommitteeState().generation(), "and nothing was disturbed");
  }

  /**
   * (+) The property behind both directions, stated directly: the post-lock half REPORTS and
   * nothing else. Every outcome — empty, success, superseded — has already applied whatever voting
   * transition it implies by the time it is handed over, and handing it over changes nothing more.
   */
  @Test
  @DisplayName("(+) the post-lock half reports only — it applies no voting transition of its own")
  void thePostLockHalfAppliesNoVotingTransition() {
    LeiosProducerService svc = serviceOnA();

    LeiosProducerService.RefreshDecision empty = svc.applyRefresh(0, joinFailed(), 1);
    assertTrue(
        svc.votingSuspended(),
        "the EMPTY outcome must have stopped voting before its lock was released");
    assertTrue(empty.suspensionImposed(), "and must report that it is the call that did so");
    captureErr(() -> assertFalse(svc.reportRefresh(empty)));
    assertTrue(svc.votingSuspended(), "reporting it changes nothing");

    LeiosProducerService.RefreshDecision success = svc.applyRefresh(0, distB(), 2);
    assertFalse(
        svc.votingSuspended(),
        "the SUCCESS outcome must have resumed voting before its lock was released");
    assertTrue(success.suspensionLifted(), "and must report that it is the call that did so");
    captureErr(() -> assertTrue(svc.reportRefresh(success)));
    assertFalse(svc.votingSuspended(), "reporting it changes nothing");

    LeiosProducerService.RefreshDecision superseded = svc.applyRefresh(0, joinFailed(), 1);
    assertTrue(superseded.superseded(), "precondition: ticket 1 is behind the watermark");
    assertFalse(superseded.suspensionImposed(), "a superseded outcome changes nothing at all");
    assertFalse(svc.votingSuspended(), "so voting is untouched");
    captureErr(() -> assertFalse(svc.reportRefresh(superseded)));
    assertFalse(svc.votingSuspended(), "and reporting it is untouched too");
  }

  /**
   * (+) Recovery must not require the distribution to ALSO change. A re-derivation that produces
   * the identical committee proves exactly what the suspension was waiting for, so it lifts it —
   * and it must do so in the same act as the effective-no-op decision, not after it.
   */
  @Test
  @DisplayName("(+) an effective no-op still recovers, and recovers under the ordering lock")
  void anEffectiveNoOpRecoversUnderTheOrderingLock() {
    LeiosProducerService svc = serviceOnA();

    captureErr(() -> assertFalse(svc.refreshCommittee(0, joinFailed(), 1)));
    assertTrue(svc.votingSuspended(), "precondition: the failed join stopped voting");

    // The identical committee, re-derived. Nothing a vote depends on changed.
    LeiosProducerService.RefreshDecision noop = svc.applyRefresh(0, distA(), 2);
    assertFalse(
        svc.votingSuspended(),
        "a successful re-derivation that happens to match must recover the node too — requiring"
            + " the stake to also move would leave a healthy node silent for as long as it is"
            + " stable");
    assertTrue(noop.suspensionLifted());
    String log =
        captureErr(() -> assertFalse(svc.reportRefresh(noop), "and still reports no swap"));
    assertTrue(log.contains("voting RESUMES"), "announcing the recovery exactly once: " + log);
    assertEquals(0L, svc.currentCommitteeState().generation(), "no generation burned on a no-op");
  }
}
