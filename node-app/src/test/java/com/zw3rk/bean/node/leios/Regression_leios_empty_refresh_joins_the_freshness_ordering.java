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
 * A committee refresh that FAILS must take its place in the freshness ordering, exactly as one that
 * succeeds does.
 *
 * <p><b>The defect.</b> {@code refreshCommittee} built its candidate outside the write lock and
 * ordered the result by an entry ticket taken at call entry — but only on the path that produced a
 * candidate. An empty distribution (the {@code leios_key} join failed) returned early, suspending
 * voting without ever reaching the write lock, so its ticket left {@code newestRefreshConsidered}
 * untouched and had no effect on the ordering at all.
 *
 * <p><b>What that costs.</b> Refresh E starts first and slowly builds a valid candidate. Refresh
 * E+1 starts later, comes back empty, and suspends voting. Refresh E then wakes up, finds no
 * watermark in its way, installs its epoch-old committee as the NEWEST generation, and lifts the
 * suspension the newer refresh imposed. Epoch binding ({@code CommitteeState.sourceEpoch}) means
 * bean now fails CLOSED rather than casting under a stale seat table — but the service has just
 * announced that voting RESUMED while it cannot vote for a single current-epoch slot. An operator
 * reading "voting RESUMES" has been told the node recovered when it did not, which is the one
 * signal {@code BEAN-ADR-20260817-10} exists to make trustworthy.
 *
 * <p><b>The rule.</b> Success and failure are decided under the same watermark: an older refresh
 * can neither install over, nor lift a suspension imposed by, a newer one — and a newer success
 * cannot be re-suspended by an older failure either.
 *
 * <p><b>Deterministic by construction.</b> The entry ticket is handed over through the
 * package-private seam, so "started earlier, finished later" is stated exactly rather than produced
 * by racing two threads and hoping.
 */
final class Regression_leios_empty_refresh_joins_the_freshness_ordering {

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
   * (-) THE DEFECT. An older refresh must not install its stale committee over — nor lift the
   * suspension imposed by — a newer refresh that failed.
   */
  @Test
  @DisplayName("(-) an older refresh must not lift a suspension a newer failed refresh imposed")
  void anOlderRefreshMustNotLiftANewerRefreshesSuspension() {
    LeiosProducerService svc = serviceOnA();

    // Epoch E+1 (ticket 2) finishes first, with nothing: the leios_key join failed.
    assertFalse(svc.refreshCommittee(0, joinFailed(), 2), "an empty refresh swaps nothing");
    assertTrue(svc.votingSuspended(), "precondition: the newer refresh suspended voting");

    // Epoch E (ticket 1) finally finishes building, an epoch too late.
    String log = captureErr(() -> assertFalse(
        svc.refreshCommittee(0, distB(), 1),
        "a candidate from an EARLIER refresh must be dropped, not installed as the newest"));

    assertTrue(
        svc.votingSuspended(),
        "voting must stay suspended: the only refresh that has proved the seat table can be"
            + " re-derived is the OLDER one, and its committee is an epoch out of date. Epoch"
            + " binding then refuses every current-epoch slot anyway, so the node reports that it"
            + " recovered while it cannot cast a single vote");
    assertFalse(
        log.contains("voting RESUMES"),
        "and it must not announce a recovery that did not happen: " + log);
    assertTrue(svc.status().contains("voting=SUSPENDED"), svc.status());
    assertEquals(
        0L,
        svc.currentCommitteeState().generation(),
        "no generation may be burned on a superseded candidate");
    assertEquals(
        2,
        svc.currentCommitteeState().committee().size(),
        "committee A must still be in force — installing B here would make an epoch-old seat table"
            + " the newest generation");
  }

  /**
   * (-) The symmetric half. An older refresh that FAILED must not suspend a node whose seat table a
   * newer refresh has already re-derived successfully — the failure is evidence about an epoch that
   * has already been superseded.
   */
  @Test
  @DisplayName("(-) an older failed refresh must not suspend a node a newer refresh has recovered")
  void anOlderFailedRefreshMustNotSuspendANewerSuccess() {
    LeiosProducerService svc = serviceOnA();

    assertTrue(svc.refreshCommittee(0, distB(), 2), "the newer refresh installs its committee");
    assertFalse(svc.votingSuspended(), "precondition: bean is voting");

    assertFalse(
        svc.refreshCommittee(0, joinFailed(), 1), "an older empty refresh swaps nothing either");

    assertFalse(
        svc.votingSuspended(),
        "the join that failed was reading an epoch the node has already moved past, so it says"
            + " nothing about the committee in force — suspending on it silences a node whose seat"
            + " table is current and re-derivable");
    assertEquals(1L, svc.currentCommitteeState().generation(), "and nothing was disturbed");
  }

  /**
   * (+) The ordering must not swallow the ordinary sequence: a failure followed by a LATER success
   * still suspends and then recovers. A watermark strict enough to drop a legitimate later refresh
   * would leave a healthy node silent forever, which is far worse than the defect above.
   */
  @Test
  @DisplayName("(+) a failure followed by a later refresh still suspends, then recovers")
  void aFailureFollowedByALaterRefreshStillRecovers() {
    LeiosProducerService svc = serviceOnA();

    assertFalse(svc.refreshCommittee(0, joinFailed(), 1));
    assertTrue(svc.votingSuspended(), "the failure suspends");

    String log =
        captureErr(
            () -> assertTrue(svc.refreshCommittee(0, distB(), 2), "the later refresh installs"));

    assertFalse(svc.votingSuspended(), "and lifts the suspension");
    assertTrue(log.contains("voting RESUMES"), "announcing the recovery exactly here: " + log);
    assertEquals(1L, svc.currentCommitteeState().generation());
  }

  /**
   * (+) A failure claims the watermark, so it is not merely ignored: a refresh started before it is
   * dropped, and one started after it is honoured. Without the first half the defect returns; with
   * only the first half the node freezes.
   */
  @Test
  @DisplayName("(+) a failed refresh moves the watermark — older dropped, newer honoured")
  void aFailedRefreshMovesTheWatermarkInBothDirections() {
    LeiosProducerService svc = serviceOnA();

    assertFalse(svc.refreshCommittee(0, joinFailed(), 5), "the failure at ticket 5 claims it");
    assertFalse(svc.refreshCommittee(0, distB(), 4), "ticket 4 is behind it and is dropped");
    assertEquals(0L, svc.currentCommitteeState().generation(), "nothing installed");
    assertTrue(svc.votingSuspended(), "and the suspension stands");

    assertTrue(svc.refreshCommittee(0, distB(), 6), "ticket 6 is ahead of it and installs");
    assertFalse(svc.votingSuspended());
    assertEquals(1L, svc.currentCommitteeState().generation());
  }
}
