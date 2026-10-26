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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.ParamScheduleAuthority.Decision;
import com.zw3rk.bean.node.ParamScheduleAuthority.Source;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import com.zw3rk.bean.node.leios.EnactedParamHistory;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Q4 (owner decision 2026-10-26): an enacted {@code maxEndorserBlockReferencesSize} above the W42
 * wire ceiling (600,000 B) no longer stops the schedule. The EB limits (keys 45 and 46) stay at the
 * last valid values from that epoch on, an ERROR is logged once per epoch, the metrics say so, and
 * the governed-parameter authority turns non-authoritative. Boot replay, live boundary, rollback
 * and a checkpoint restore all give the same answer.
 */
final class LeiosParamsKeepOldTest {

  private static final long CEILING = 600_000;

  private static final LeiosGenesisParams GENESIS =
      new LeiosGenesisParams(
          1_000,
          4_000,
          7_000,
          900,
          Ratio.of(3, 4),
          308_000,
          2_000_000,
          720_000_000L,
          200_000_000_000L,
          1_048_576);

  private static LeiosParamsSchedule schedule() {
    return new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
  }

  private static byte[] f4() {
    return W43Updates.update(46L, 5_000_000L, 45L, 769_231L);
  }

  private static String capture(Runnable r) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(buf, true));
      r.run();
    } finally {
      System.setErr(saved);
    }
    return buf.toString();
  }

  private static int occurrences(String text, String needle) {
    int n = 0;
    for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) {
      n++;
    }
    return n;
  }

  @Test
  void aLiveBoundaryKeepsTheLastValidLimitsAndDoesNotThrow() {
    LeiosParamsSchedule s = schedule();
    String log = capture(() -> assertDoesNotThrow(() -> s.enact(30, List.of(f4()))));
    // keys 45 and 46 graduate together: both stay at the last valid values
    assertEquals(308_000, s.paramsFor(30).sizeEb());
    assertEquals(2_000_000, s.paramsFor(30).sizeEbTx());
    assertEquals(769_231, s.netParamsFor(30).maxEndorserBlockReferencesSize());
    assertEquals(5_000_000, s.netParamsFor(30).maxEndorserBlockTxsSize());
    assertTrue(s.rejectedEnactmentInForce());
    assertEquals(1, s.rejectedEnactmentsTotal());
    assertEquals(
        List.of(new LeiosParamsSchedule.Rejection(30, 45, 769_231, CEILING)), s.rejections());
    assertEquals(1, occurrences(log, "REJECTED ENACTMENT entering epoch 30"), log);
    assertTrue(log.contains("769231") && log.contains("600000") && log.contains("key 45"), log);
  }

  @Test
  void theOtherKeysOfAnEnactmentAreStillFollowed() {
    LeiosParamsSchedule s = schedule();
    s.enact(30, List.of(f4()));
    s.enact(31, List.of(W43Updates.update(41L, 2_500L, 42L, 4_100L)));
    LeiosParams p = s.paramsFor(31);
    assertEquals(3, p.lVote(), "key 41 follows while key 45 is kept out");
    assertEquals(308_000, p.sizeEb());
    assertTrue(s.rejectedEnactmentInForce(), "key 45 is still above the ceiling");
  }

  @Test
  void aLaterEnactmentUnderTheCeilingRestoresNormalFollowingIncludingKey46() {
    LeiosParamsSchedule s = schedule();
    s.enact(30, List.of(f4()));
    s.enact(32, List.of(W43Updates.update(45L, 500_000L)));
    assertFalse(s.rejectedEnactmentInForce());
    assertEquals(500_000, s.paramsFor(32).sizeEb());
    assertEquals(5_000_000, s.paramsFor(32).sizeEbTx(), "the network's key 46 is followed again");
    assertEquals(308_000, s.paramsFor(31).sizeEb(), "epoch 31 is still the kept-old epoch");
    assertEquals(1, s.rejectedEnactmentsTotal());
  }

  @Test
  void theErrorIsLoggedOncePerEpochAcrossRecrossingsAndReplays() {
    LeiosParamsSchedule s = schedule();
    String log =
        capture(
            () -> {
              s.enact(30, List.of(f4()));
              s.enact(30, List.of(f4())); // a rollback that re-crosses the boundary
              s.discardAfter(29);
              s.enact(30, List.of(f4()));
            });
    assertEquals(1, occurrences(log, "REJECTED ENACTMENT entering epoch 30"), log);
    assertEquals(1, s.rejectedEnactmentsTotal());
    String second = capture(() -> s.enact(31, List.of(W43Updates.update(41L, 2_500L))));
    assertEquals(1, occurrences(second, "REJECTED ENACTMENT entering epoch 31"), second);
    assertEquals(2, s.rejectedEnactmentsTotal());
  }

  @Test
  void aRollbackAcrossTheBoundaryDropsTheRejection() {
    LeiosParamsSchedule s = schedule();
    s.enact(30, List.of(f4()));
    s.discardAfter(29);
    assertFalse(s.rejectedEnactmentInForce());
    assertEquals(List.of(), s.rejections());
    assertEquals(308_000, s.paramsFor(30).sizeEb());
    assertEquals(
        GENESIS.maxEndorserBlockReferencesSize(),
        s.netParamsFor(30).maxEndorserBlockReferencesSize());
    s.enact(30, List.of(f4()));
    assertTrue(s.rejectedEnactmentInForce());
  }

  @Test
  void bootReplayEqualsTheLiveBoundaryAndACheckpointRestoreAcceptsTheHistory() {
    LeiosParamsSchedule live = schedule();
    live.enact(30, List.of(f4()));
    live.enact(31, List.of(W43Updates.update(46L, 10_000_000L)));
    live.enact(33, List.of(W43Updates.update(45L, 400_000L)));

    // boot replay: the same enactments, in order, on a fresh schedule
    LeiosParamsSchedule replay = schedule();
    replay.enact(30, List.of(f4()));
    replay.enact(31, List.of(W43Updates.update(46L, 10_000_000L)));
    replay.enact(33, List.of(W43Updates.update(45L, 400_000L)));

    // TRUST resume: the history stored with the checkpoint, checked and then restored
    byte[] payload = ParamRestore.encodePayload(live, null, 40);
    LeiosParamsSchedule resumed = schedule();
    assertNull(ParamRestore.payloadCheck(resumed, null).problem(payload));
    EnactedParamHistory history = live.snapshotHistory(40);
    resumed.checkRestore(history);
    resumed.restore(history);

    for (long epoch = 29; epoch <= 36; epoch++) {
      assertEquals(live.paramsFor(epoch), replay.paramsFor(epoch), "replay, epoch " + epoch);
      assertEquals(live.paramsFor(epoch), resumed.paramsFor(epoch), "restore, epoch " + epoch);
      assertEquals(
          live.rejectedEnactmentInForce(epoch),
          resumed.rejectedEnactmentInForce(epoch),
          "restore, epoch " + epoch);
    }
    assertEquals(live.rejections(), replay.rejections());
    assertEquals(live.rejections(), resumed.rejections());
    assertEquals(live.describe(), resumed.describe());
    assertEquals(308_000, resumed.paramsFor(31).sizeEb());
    assertEquals(400_000, resumed.paramsFor(33).sizeEb());
    assertEquals(10_000_000, resumed.paramsFor(33).sizeEbTx());
  }

  @Test
  void theEnactedUpdatesSinkNoLongerThrows() {
    LeiosParamsSchedule s = schedule();
    var sink = ValidationStage.enactedUpdatesSink(s, null, null, null);
    assertDoesNotThrow(() -> sink.accept(30L, List.of(f4())));
    assertTrue(s.rejectedEnactmentInForce());
  }

  @Test
  void theAuthorityGaugeTurnsZeroWhileTheRejectionHoldsWithoutACandidateFailure() {
    LeiosParamsSchedule s = schedule();
    Decision refold = new Decision(Source.REFOLD, true, "", 0L);
    String before = ParamScheduleAuthority.prometheus(s, null, refold, null);
    assertTrue(
        before.contains(
            "bean_param_schedule_authoritative{schedule=\"leios\",source=\"refold\"} 1"),
        before);
    assertTrue(before.contains("bean_leios_param_rejected_enactment_in_force 0"), before);

    capture(() -> s.enact(30, List.of(f4())));
    String during = ParamScheduleAuthority.prometheus(s, null, refold, null);
    assertTrue(
        during.contains(
            "bean_param_schedule_authoritative{schedule=\"leios\",source=\"refold\"} 0"),
        during);
    assertTrue(during.contains("bean_leios_param_rejected_enactment_in_force 1"), during);
    assertTrue(during.contains("bean_leios_param_rejected_enactments_total 1"), during);
    assertEquals(0L, refold.candidateFailures(), "not a RATIFY candidate failure");

    s.enact(32, List.of(W43Updates.update(45L, 500_000L)));
    String after = ParamScheduleAuthority.prometheus(s, null, refold, null);
    assertTrue(
        after.contains("bean_param_schedule_authoritative{schedule=\"leios\",source=\"refold\"} 1"),
        after);
    assertTrue(after.contains("bean_leios_param_rejected_enactment_in_force 0"), after);
    assertTrue(after.contains("bean_leios_param_rejected_enactments_total 1"), after);
  }

  @Test
  void theCeilingItselfIsNotARejection() {
    LeiosParamsSchedule s = schedule();
    s.enact(30, List.of(W43Updates.update(45L, CEILING)));
    assertFalse(s.rejectedEnactmentInForce());
    assertEquals(CEILING, s.paramsFor(30).sizeEb());
    assertEquals(0, s.rejectedEnactmentsTotal());
  }

  @Test
  void anUnarmedScheduleHasNoCeiling() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(GENESIS, 1_000, 90_112);
    s.enact(30, List.of(f4()));
    assertEquals(769_231, s.paramsFor(30).sizeEb());
    assertFalse(s.rejectedEnactmentInForce());
  }
}
