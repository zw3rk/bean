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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTiming;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ParamRuleProbe;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader.LeiosArrayParams;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W43-1: the Musashi parameter-graduation plan (F3 to F7, `parameter-graduation.mdx` at
 * ouroboros-leios 07e857b1) as synthetic enactments, in order, at successive boundaries. At each
 * step B1's enacted array, B4's view of B1, the Leios schedule, the reference-script cap schedule
 * and the derived {@link LeiosParams} must agree, except where Q4 makes them differ by design (a
 * key 45 above 600,000 B, F4 and F5): there the EB limits stay at the last valid values, the alarm
 * is raised, and B1's shadow reports the disagreement.
 *
 * <p>F2 (keys 45 and 46 = 308,000 and 2,000,000) is the state bean already runs on; it is enacted
 * first so the steps start from the live values.
 */
final class W43GraduationReadinessTest {

  private static final long F2 = 30;
  private static final long F3 = 31;
  private static final long F4 = 32;
  private static final long F5 = 33;
  private static final long F6 = 34;
  private static final long F7 = 35;
  private static final long CEILING = 600_000;
  private static final long SIZE_RB = 90_112;

  @TempDir Path dir;

  private final List<MempoolParamShadow> toClose = new ArrayList<>();

  @AfterEach
  void clean() {
    toClose.forEach(MempoolParamShadow::close);
    toClose.clear();
    MempoolParamShadow.resetForTesting();
    GenesisParamShadow.resetForTesting();
  }

  /** One boot's consumers, built as the boot builds them, plus B4's shadow over B1's state. */
  private final class Rig {
    final GenesisParamShadow b1;
    final LeiosParamsSchedule leios;
    final RefScriptCapSchedule caps;
    final MempoolParamShadow b4;

    Rig(String sub) throws Exception {
      Path d = Files.createDirectories(dir.resolve(sub));
      for (String f : List.of("shelley", "alonzo", "conway", "dijkstra")) {
        Files.writeString(d.resolve(f + "-genesis.json"), B4Rig.text(f + "-genesis.json"));
      }
      ShelleyGenesis shelley = B4Rig.shelley();
      DijkstraGenesis dijkstra = DijkstraGenesis.parse(B4Rig.text("dijkstra-genesis.json"));
      leios =
          LeiosBootWiring.leiosScheduleFor(
              LeiosPrototype.W42, Optional.of(dijkstra), shelley.slotLengthMillis(), SIZE_RB);
      caps = RefScriptCapSchedule.of(dijkstra);
      ProtocolParams base = caps.applyGenesis(shelley.protocolParams());
      b1 =
          GenesisParamShadow.create(
              d.resolve("shelley-genesis.json"),
              shelley,
              new GenesisParamShadow.Sources(
                  () -> ConwayProtocolParams.pparams(),
                  base,
                  caps,
                  leios,
                  () -> 12,
                  ConwayProtocolParams.pparams(),
                  LeiosPrototype.W42,
                  shelley.slotLengthMillis(),
                  SIZE_RB));
      ParamRuleProbe probe = new ParamRuleProbe(0);
      b4 =
          new MempoolParamShadow(
              b1.state(), slot -> slot / 21_600, probe::evaluate, "probe", 1, 16);
      toClose.add(b4);
    }

    /** A boundary into {@code epoch} enacting {@code update}: every consumer sees it. */
    void enact(long epoch, byte[] update) {
      List<byte[]> u = List.of(update);
      leios.enact(epoch, u);
      caps.enact(epoch, u);
      b1.onEnacted(epoch, u);
    }

    void rollbackTo(long epoch) {
      leios.discardAfter(epoch);
      caps.discardAfter(epoch);
      b1.onRollback(epoch);
    }

    /** The same history, applied to a fresh set of consumers the way a TRUST resume does. */
    void resumeFrom(Rig live, long throughEpoch) {
      var history = live.leios.snapshotHistory(throughEpoch);
      leios.checkRestore(history);
      leios.restore(history);
      caps.restore(live.caps.snapshotHistory(throughEpoch));
    }
  }

  // ------------------------------------------------------------------------ the five steps

  private static byte[] f2() {
    return W43Updates.update(45L, 308_000L, 46L, 2_000_000L);
  }

  private static byte[] f3() {
    return W43Updates.update(47L, new long[] {2_160_000_000L, 600_000_000_000L}, 48L, 12_000_000L);
  }

  private static byte[] f4() {
    return W43Updates.update(46L, 5_000_000L, 45L, 769_231L);
  }

  private static byte[] f5() {
    return W43Updates.update(46L, 10_000_000L);
  }

  private static byte[] f6() {
    return W43Updates.update(42L, 6_800L, 41L, 3_800L);
  }

  private static byte[] f7() {
    return W43Updates.update(42L, 4_100L, 41L, 1_100L);
  }

  private static void enactAll(Rig r) {
    r.enact(F2, f2());
    r.enact(F3, f3());
    r.enact(F4, f4());
    r.enact(F5, f5());
    r.enact(F6, f6());
    r.enact(F7, f7());
  }

  // ------------------------------------------------------------------------- the agreement

  private static LeiosArrayParams b1(Rig r, long epoch) {
    return SnapshotLoader.leiosParamsOf(r.b1.state().enactedArrayFor(epoch)).orElseThrow();
  }

  /** The conversion of B1's raw values, with no wire-ceiling guard: what the network enacted. */
  private static LeiosParams raw(LeiosArrayParams a) {
    return LeiosParams.fromDijkstraGenesis(
        a.announcementPeriodMs(),
        a.votePeriodMs(),
        a.diffusionPeriodMs(),
        a.committeeSize(),
        a.quorumThreshold().numerator().longValueExact(),
        a.quorumThreshold().denominator().longValueExact(),
        a.maxEndorserBlockReferencesSize(),
        a.maxEndorserBlockTxsSize(),
        SIZE_RB,
        1_000);
  }

  /** What every consumer must say about {@code epoch}; {@code kept} is the last valid EB limits. */
  private void assertAgree(Rig r, long epoch, boolean rejected, LeiosParams kept) {
    String at = "epoch " + epoch;
    LeiosArrayParams b = b1(r, epoch);

    // B1's served array (the followed keys) carries the same Leios keys as its enacted array
    assertEquals(
        b,
        SnapshotLoader.leiosParamsOf(r.b1.state().servedArrayFor(epoch)).orElseThrow(),
        at + ": served = enacted for the followed keys");

    // the schedule's raw view is B1's, key by key
    var net = r.leios.netParamsFor(epoch);
    assertEquals(b.announcementPeriodMs(), net.announcementPeriodMs(), at + " key 40");
    assertEquals(b.votePeriodMs(), net.votePeriodMs(), at + " key 41");
    assertEquals(b.diffusionPeriodMs(), net.diffusionPeriodMs(), at + " key 42");
    assertEquals(b.committeeSize(), net.committeeSize(), at + " key 43");
    assertEquals(b.quorumThreshold(), net.quorumThreshold(), at + " key 44");
    assertEquals(
        b.maxEndorserBlockReferencesSize(), net.maxEndorserBlockReferencesSize(), at + " key 45");
    assertEquals(b.maxEndorserBlockTxsSize(), net.maxEndorserBlockTxsSize(), at + " key 46");
    assertEquals(
        b.maxEndorserBlockExecutionUnitsMemory(),
        net.maxEndorserBlockExecutionUnitsMemory(),
        at + " key 47 mem");
    assertEquals(
        b.maxEndorserBlockExecutionUnitsSteps(),
        net.maxEndorserBlockExecutionUnitsSteps(),
        at + " key 47 steps");
    assertEquals(
        b.maxRefScriptSizePerEndorserBlock(),
        net.maxRefScriptSizePerEndorserBlock(),
        at + " key 48");

    // the scheduled consumers' own accessors follow keys 47 and 48 without exception
    assertEquals(
        b.maxRefScriptSizePerEndorserBlock(),
        r.leios.maxRefScriptSizePerEbFor(epoch),
        at + " key 48");
    assertEquals(
        b.maxEndorserBlockExecutionUnitsMemory(),
        r.leios.maxEbExUnitsMemFor(epoch),
        at + " key 47 mem");
    assertEquals(
        b.maxEndorserBlockExecutionUnitsSteps(),
        r.leios.maxEbExUnitsStepsFor(epoch),
        at + " key 47 steps");

    // B4's view of B1 and the cap schedule agree on keys 34 and 35 (the graduation never moves
    // them: the steps are keys 41 to 48)
    ProtocolParams b4 = r.b4.b1For(epoch);
    ProtocolParams caps = r.caps.applyTo(new ProtocolParams(0, 0), epoch);
    assertEquals(b4.maxRefScriptSizePerBlock(), caps.maxRefScriptSizePerBlock(), at + " key 34");
    assertEquals(b4.maxRefScriptSizePerTx(), caps.maxRefScriptSizePerTx(), at + " key 35");

    // the derived parameters
    LeiosParams derived = r.leios.paramsFor(epoch);
    LeiosParams expected = raw(b);
    assertEquals(rejected, r.leios.rejectedEnactmentInForce(epoch), at + " rejection flag");
    assertEquals(expected.lHdr(), derived.lHdr(), at);
    assertEquals(expected.lVote(), derived.lVote(), at);
    assertEquals(expected.lDiff(), derived.lDiff(), at);
    assertEquals(expected.minCertificationGap(), derived.minCertificationGap(), at + " cert gap");
    assertEquals(expected.committeeSize(), derived.committeeSize(), at);
    if (!rejected) {
      assertEquals(expected, derived, at + ": derived = the conversion of B1's raw values");
    } else {
      // the designed difference: EB limits kept, everything else as the network enacted
      assertEquals(kept.sizeEb(), derived.sizeEb(), at + " S_EB kept");
      assertEquals(kept.sizeEbTx(), derived.sizeEbTx(), at + " S_EB-tx kept");
      assertTrue(expected.sizeEb() > CEILING, at + ": B1 holds the raw value " + expected.sizeEb());
      assertFalse(expected.equals(derived));
    }
  }

  private static String quietly(Runnable r) {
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

  // -------------------------------------------------------------------------------- tests

  @Test
  void everyStepAgreesAcrossB1B4TheSchedulesAndTheDerivedParameters() throws Exception {
    Rig r = new Rig("live");
    quietly(() -> r.enact(F2, f2()));
    assertAgree(r, F2, false, null);
    LeiosParams f2Params = r.leios.paramsFor(F2);
    assertEquals(308_000, f2Params.sizeEb());
    assertEquals(2_000_000, f2Params.sizeEbTx());

    // F3: key 47 = [2160000000, 600000000000], key 48 = 12000000
    r.enact(F3, f3());
    assertAgree(r, F3, false, null);
    assertEquals(2_160_000_000L, r.leios.maxEbExUnitsMemFor(F3));
    assertEquals(600_000_000_000L, r.leios.maxEbExUnitsStepsFor(F3));
    assertEquals(12_000_000L, r.leios.maxRefScriptSizePerEbFor(F3));
    assertEquals(0, r.leios.rejectedEnactmentsTotal());

    // F4: key 46 = 5000000, key 45 = 769231 (above the wire ceiling): Q4
    String f4Log = quietly(() -> r.enact(F4, f4()));
    assertAgree(r, F4, true, f2Params);
    assertTrue(f4Log.contains("REJECTED ENACTMENT entering epoch " + F4), f4Log);
    assertTrue(r.leios.rejectedEnactmentInForce());
    assertEquals(1, r.leios.rejectedEnactmentsTotal());
    assertEquals(
        List.of(new LeiosParamsSchedule.Rejection(F4, 45, 769_231, CEILING)), r.leios.rejections());
    // keys 47 and 48 from F3 are untouched by the rejection
    assertEquals(2_160_000_000L, r.leios.maxEbExUnitsMemFor(F4));

    // F5: key 46 = 10000000, key 45 still 769231
    String f5Log = quietly(() -> r.enact(F5, f5()));
    assertAgree(r, F5, true, f2Params);
    // F5 sets only key 46: key 45 stays refused (the gauge) but this update is not a new rejection
    assertFalse(f5Log.contains("REJECTED ENACTMENT"), f5Log);
    assertEquals(1, r.leios.rejectedEnactmentsTotal());
    assertTrue(r.leios.rejectedEnactmentInForce());

    // F6: key 42 = 6800, key 41 = 3800
    quietly(() -> r.enact(F6, f6()));
    assertAgree(r, F6, true, f2Params);
    assertEquals(4, r.leios.paramsFor(F6).lVote());
    assertEquals(7, r.leios.paramsFor(F6).lDiff());

    // F7: key 42 = 4100, key 41 = 1100
    quietly(() -> r.enact(F7, f7()));
    assertAgree(r, F7, true, f2Params);
    assertEquals(2, r.leios.paramsFor(F7).lVote());
    assertEquals(5, r.leios.paramsFor(F7).lDiff());
    assertEquals(
        9, r.leios.paramsFor(F7).minCertificationGap(), "(3000 + 1100 + 4100) ms, rounded up");

    // and every earlier epoch still answers what it did
    assertAgree(r, F2 - 1, false, null);
    assertAgree(r, F3, false, null);
  }

  /**
   * rc-2026w44: the vote window follows F6 (key 41 = 3800 ms) and F7 (1100 ms) exactly, in
   * milliseconds, where the fixed rc-2026w43 window bean used before stayed at 3 s + 4 s.
   */
  @Test
  void theVoteWindowFollowsF6AndF7InMilliseconds() throws Exception {
    Rig r = new Rig("window");
    quietly(() -> enactAll(r));
    LeiosParams f5 = r.leios.paramsFor(F5);
    LeiosParams f6 = r.leios.paramsFor(F6);
    LeiosParams f7 = r.leios.paramsFor(F7);
    assertEquals(new LeiosVoteTiming(3_000, 4_000), f5.voteTiming(), "F5 keeps the live window");
    assertEquals(new LeiosVoteTiming(3_000, 3_800), f6.voteTiming());
    assertEquals(new LeiosVoteTiming(3_000, 1_100), f7.voteTiming());
    for (LeiosParams p : List.of(f5, f6, f7)) {
      assertEquals(1_000 + 3, p.votingOpensAt(1_000), "key 40 stays 1000 ms");
    }
    assertEquals(1_000 + 7, f5.voteDeadlineSlot(1_000));
    assertEquals(1_000 + 6, f6.voteDeadlineSlot(1_000), "6.8 s: slot 1006 is the last onset in");
    assertEquals(1_000 + 4, f7.voteDeadlineSlot(1_000), "4.1 s");
    assertTrue(f6.voteTiming().within(0, 6_800));
    assertFalse(f6.voteTiming().within(0, 6_801), "the rounded L_vote = 4 slots would allow it");
  }

  @Test
  void b1ShadowReportsTheLeiosDisagreementOnlyWhereQ4MakesTheScheduleDiffer() throws Exception {
    Rig r = new Rig("shadow");
    quietly(() -> r.enact(F2, f2()));
    assertEquals(0, leiosDisagreements(r), "F2");
    quietly(() -> r.enact(F3, f3()));
    assertEquals(0, leiosDisagreements(r), "F3: schedule and B1 agree");
    quietly(() -> r.enact(F4, f4()));
    assertEquals(1, leiosDisagreements(r), "F4: B1 keeps 769231, the schedule keeps 308000");
    quietly(() -> r.enact(F5, f5()));
    assertEquals(2, leiosDisagreements(r), "F5");
    quietly(() -> r.enact(F6, f6()));
    assertEquals(3, leiosDisagreements(r), "F6: key 45 is still refused");
    // the caps consumer never disagrees: the graduation does not move keys 34 and 35
    assertTrue(
        r.b1
            .prometheus()
            .lines()
            .anyMatch(
                l ->
                    l.equals(
                        "bean_genesis_params_disagreements_total{consumer=\"ref_script_caps\"}"
                            + " 0")));
  }

  private static long leiosDisagreements(Rig r) {
    String prefix = "bean_genesis_params_disagreements_total{consumer=\"leios\"} ";
    return r.b1
        .prometheus()
        .lines()
        .filter(l -> l.startsWith(prefix))
        .findFirst()
        .map(l -> Long.parseLong(l.substring(prefix.length()).trim()))
        .orElseThrow();
  }

  @Test
  void aRollbackAcrossEachBoundaryDropsTheEnactmentEverywhere() throws Exception {
    long[] epochs = {F3, F4, F5, F6, F7};
    byte[][] updates = {f3(), f4(), f5(), f6(), f7()};
    for (int step = 0; step < epochs.length; step++) {
      Rig r = new Rig("rollback" + step);
      quietly(
          () -> {
            r.enact(F2, f2());
          });
      for (int i = 0; i < step; i++) {
        final int k = i;
        quietly(() -> r.enact(epochs[k], updates[k]));
      }
      long e = epochs[step];
      LeiosParams before = r.leios.paramsFor(e);
      LeiosArrayParams b1Before = b1(r, e);
      boolean rejectedBefore = r.leios.rejectedEnactmentInForce(e);

      quietly(() -> r.enact(e, updates[(int) (e - F3)]));
      LeiosParams after = r.leios.paramsFor(e);
      LeiosArrayParams b1After = b1(r, e);

      quietly(() -> r.rollbackTo(e - 1));
      assertEquals(before, r.leios.paramsFor(e), "schedule after rolling back across epoch " + e);
      assertEquals(b1Before, b1(r, e), "B1 after rolling back across epoch " + e);
      assertEquals(
          rejectedBefore, r.leios.rejectedEnactmentInForce(e), "rejection flag, epoch " + e);
      assertEquals(rejectedBefore, r.leios.rejectedEnactmentInForce(), "gauge, epoch " + e);

      // the re-crossing enacts again, and gives what the first crossing gave
      quietly(() -> r.enact(e, updates[(int) (e - F3)]));
      assertEquals(after, r.leios.paramsFor(e), "re-crossing epoch " + e);
      assertEquals(b1After, b1(r, e), "B1 re-crossing epoch " + e);
    }
  }

  @Test
  void aBootReplayAndATrustResumeEqualTheLiveBoundaries() throws Exception {
    Rig live = new Rig("liveboundaries");
    quietly(() -> enactAll(live));

    // boot replay: the refold feeds the same enactments, in order, to fresh consumers
    Rig replay = new Rig("replay");
    quietly(() -> enactAll(replay));

    // TRUST resume: the checkpoint's stored history, checked and restored onto fresh consumers
    Rig resumed = new Rig("resumed");
    quietly(() -> resumed.resumeFrom(live, F7));

    for (long epoch = F2 - 1; epoch <= F7 + 2; epoch++) {
      assertEquals(live.leios.paramsFor(epoch), replay.leios.paramsFor(epoch), "replay " + epoch);
      assertEquals(live.leios.paramsFor(epoch), resumed.leios.paramsFor(epoch), "resume " + epoch);
      assertEquals(
          live.leios.netParamsFor(epoch), resumed.leios.netParamsFor(epoch), "resume net " + epoch);
      assertEquals(
          live.leios.rejectedEnactmentInForce(epoch),
          resumed.leios.rejectedEnactmentInForce(epoch),
          "resume flag " + epoch);
      assertEquals(
          live.leios.maxRefScriptSizePerEbFor(epoch),
          resumed.leios.maxRefScriptSizePerEbFor(epoch),
          "resume key 48 " + epoch);
      assertEquals(
          live.caps.applyTo(new ProtocolParams(0, 0), epoch),
          resumed.caps.applyTo(new ProtocolParams(0, 0), epoch),
          "resume caps " + epoch);
      assertEquals(
          b1(live, epoch).maxEndorserBlockReferencesSize(),
          b1(replay, epoch).maxEndorserBlockReferencesSize(),
          "B1 replay " + epoch);
    }
    assertEquals(live.leios.rejections(), replay.leios.rejections());
    assertEquals(live.leios.rejections(), resumed.leios.rejections());
    assertEquals(live.leios.describe(), resumed.leios.describe());
  }

  @Test
  void aLaterEnactmentBackUnderTheCeilingRestoresFollowing() throws Exception {
    Rig r = new Rig("recover");
    quietly(() -> enactAll(r));
    assertTrue(r.leios.rejectedEnactmentInForce());
    long back = F7 + 1;
    quietly(() -> r.enact(back, W43Updates.update(45L, 480_000L)));
    assertAgree(r, back, false, null);
    assertFalse(r.leios.rejectedEnactmentInForce());
    assertEquals(480_000, r.leios.paramsFor(back).sizeEb());
    assertEquals(10_000_000, r.leios.paramsFor(back).sizeEbTx(), "key 46 of F5 is followed again");
  }
}
