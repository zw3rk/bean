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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.ParamScheduleAuthority.Decision;
import com.zw3rk.bean.node.ParamScheduleAuthority.Source;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * PARAM-RESTORE phase 1: the authority decision, the {@code PARAM-RESTORE} boot line, the gauge,
 * and the default-off refusal. Log lines are read from the console logger's streams (WARNING and
 * ERROR go to stderr, INFO to stdout), the project's idiom for asserting on a log line.
 */
final class ParamScheduleAuthorityTest {

  /** magic-164's dijkstra-genesis Leios block after the owner-visible epoch-24 values. */
  private static final LeiosGenesisParams GENESIS =
      new LeiosGenesisParams(
          1_000,
          4_000,
          40_000,
          900,
          new Ratio(BigInteger.valueOf(3), BigInteger.valueOf(4)),
          40_000,
          260_000,
          1,
          1,
          4_000_000);

  /** {@code {45: 308000, 46: 2000000}} - the epoch-24 enactment on magic-164. */
  private static byte[] ebLimitsUpdate() {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(45)
        .writeUInt(308_000)
        .writeUInt(46)
        .writeUInt(2_000_000)
        .toByteArray();
  }

  private static LeiosParamsSchedule enacted() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(GENESIS, 1_000, 90_112);
    s.enact(24, List.of(ebLimitsUpdate()));
    return s;
  }

  private static LeiosParamsSchedule genesisOnly() {
    return new LeiosParamsSchedule(GENESIS, 1_000, 90_112);
  }

  /** Captured output of one call. */
  private record Logs(String out, String err) {}

  private static Logs capture(Runnable body) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream savedOut = System.out;
    PrintStream savedErr = System.err;
    try {
      System.setOut(new PrintStream(out, true));
      System.setErr(new PrintStream(err, true));
      body.run();
    } finally {
      System.setOut(savedOut);
      System.setErr(savedErr);
    }
    return new Logs(out.toString(), err.toString());
  }

  private static Supplier<Decision> refold() {
    return () -> ParamScheduleAuthority.decide(false, true, true, 21_514);
  }

  // ----- the decision ----------------------------------------------------------------------

  @Test
  void aRefoldFromBlockZeroWithAnArmedMonitorIsAuthoritative() {
    Decision d = ParamScheduleAuthority.decide(false, true, true, 21_514);
    assertEquals(Source.REFOLD, d.source());
    assertTrue(d.authoritative());
  }

  @Test
  void anEmptyStoreIsAColdStartAndAuthoritative() {
    Decision d = ParamScheduleAuthority.decide(false, true, true, 0);
    assertEquals(Source.COLD_START, d.source());
    assertTrue(d.authoritative());
  }

  @Test
  void aRefoldRefusedForAFrontPrunedStoreIsAGenesisFallback() {
    Decision d = ParamScheduleAuthority.decide(false, true, false, 500);
    assertEquals(Source.GENESIS_FALLBACK, d.source());
    assertFalse(d.authoritative());
    assertTrue(d.reason().contains("genesis block"), d.reason());
  }

  @Test
  void noMonitorIsAGenesisFallbackWhateverElseHolds() {
    for (boolean snapshot : new boolean[] {false, true}) {
      Decision d = ParamScheduleAuthority.decide(snapshot, false, true, 100);
      assertEquals(Source.GENESIS_FALLBACK, d.source());
      assertFalse(d.authoritative());
      assertTrue(d.reason().contains("no RATIFY monitor"), d.reason());
    }
  }

  @Test
  void aSnapshotBootIsNotAuthoritativeUntilItSeedsFromTheSnapshotArray() {
    Decision d = ParamScheduleAuthority.decide(true, true, false, 0);
    assertEquals(Source.SNAPSHOT_GENESIS_BASE, d.source());
    assertFalse(d.authoritative());
    assertTrue(d.reason().contains("snapshot"), d.reason());
  }

  // ----- the PARAM-RESTORE line ------------------------------------------------------------

  @Test
  void theRefoldLineNamesSourceTipEpochAndTheEnactedTable() {
    Logs logs =
        capture(
            () ->
                ParamScheduleAuthority.report(
                    enacted(), null, refold().get(), true, 24, 21_514, null, false));
    String line = lineWith(logs.out(), "PARAM-RESTORE leios");
    assertTrue(line.contains("source=refold"), line);
    assertTrue(line.contains("authoritative=true"), line);
    assertTrue(line.contains("tipEpoch=24"), line);
    assertTrue(line.contains("refoldedBlocks=21514"), line);
    assertTrue(line.contains("24: LeiosParams["), line);
    assertTrue(line.contains("sizeEb=308000"), line);
    assertTrue(line.contains("sizeEbTx=2000000"), line);
    assertTrue(line.contains("genesis: LeiosParams["), line);
    assertTrue(line.contains("sizeEb=40000"), "the genesis entry stays in the table: " + line);
    assertFalse(
        logs.err().contains("PARAM-RESTORE"),
        "an authoritative boot has no PARAM-RESTORE line at WARNING or ERROR: " + logs.err());
  }

  @Test
  void aScheduleWithNoEnactmentShowsOnlyTheGenesisEntry() {
    Logs logs =
        capture(
            () ->
                ParamScheduleAuthority.report(
                    genesisOnly(), null, refold().get(), true, 3, 100, null, false));
    String line = lineWith(logs.out(), "PARAM-RESTORE leios");
    assertTrue(line.contains("genesis: LeiosParams["), line);
    assertFalse(line.contains(", 24:"), line);
    assertTrue(line.contains("sizeEb=40000"), line);
  }

  @Test
  void anUnknownTipEpochIsSaidSo() {
    Logs logs =
        capture(
            () ->
                ParamScheduleAuthority.report(
                    enacted(), null, refold().get(), false, -1, 5, null, false));
    assertTrue(lineWith(logs.out(), "PARAM-RESTORE leios").contains("tipEpoch=unknown"));
  }

  // ----- the gauge --------------------------------------------------------------------------

  @Test
  void theGaugeIsOneWhenAuthoritativeAndZeroOnAGenesisFallback() {
    capture(
        () ->
            ParamScheduleAuthority.report(
                enacted(), null, refold().get(), true, 24, 5, null, false));
    String authoritative = MetricsSections.shared().render();
    assertTrue(
        authoritative.contains(
            "bean_param_schedule_authoritative{schedule=\"leios\",source=\"refold\"} 1"),
        authoritative);

    Decision fallback = ParamScheduleAuthority.decide(false, true, false, 500);
    capture(
        () ->
            ParamScheduleAuthority.report(
                genesisOnly(), null, fallback, true, 24, 500, null, false));
    String zero = MetricsSections.shared().render();
    assertTrue(
        zero.contains(
            "bean_param_schedule_authoritative{schedule=\"leios\",source=\"genesis-fallback\"} 0"),
        zero);
    assertFalse(
        zero.contains("source=\"refold\""),
        "a second boot replaces the first one's lines: " + zero);
  }

  // ----- the fallback: ERROR now, refusal behind the property --------------------------------

  @Test
  void aGenesisFallbackProducerLogsErrorAndKeepsRunningWhileTheRefusalIsOff() {
    Decision fallback = ParamScheduleAuthority.decide(false, true, false, 500);
    Logs logs =
        capture(
            () ->
                ParamScheduleAuthority.report(
                    genesisOnly(), null, fallback, true, 24, 500, null, false));
    String line = lineWith(logs.err(), "PARAM-RESTORE leios");
    assertTrue(line.contains("authoritative=false"), line);
    assertTrue(line.contains("source=genesis-fallback"), line);
    assertTrue(line.contains("reason="), line);
    assertTrue(line.contains("refusal is OFF"), line);
    assertEquals("", logs.out(), "the fallback line is at ERROR, not INFO");
  }

  @Test
  void withTheRefusalOnAGenesisFallbackProducerIsRefusedAndTheLineSaysRefusalIsOn() {
    Decision fallback = ParamScheduleAuthority.decide(false, true, false, 500);
    ParamScheduleAuthority.Refused[] refused = new ParamScheduleAuthority.Refused[1];
    Logs logs =
        capture(
            () ->
                refused[0] =
                    assertThrows(
                        ParamScheduleAuthority.Refused.class,
                        () ->
                            ParamScheduleAuthority.report(
                                genesisOnly(), null, fallback, true, 24, 500, null, true)));
    assertTrue(refused[0].getMessage().contains(ParamScheduleAuthority.REFUSE_PROPERTY));
    assertTrue(refused[0].getMessage().contains("genesis block"), refused[0].getMessage());
    // The line reports the argument the refusal acts on, not the JVM property (unset here).
    assertTrue(lineWith(logs.err(), "PARAM-RESTORE leios").contains("refusal is ON"), logs.err());
  }

  @Test
  void theRefusalDoesNotTouchAnAuthoritativeProducerOrANonProducer() {
    Decision fallback = ParamScheduleAuthority.decide(false, true, false, 500);
    // authoritative producer
    capture(
        () ->
            ParamScheduleAuthority.report(
                enacted(), null, refold().get(), true, 24, 5, null, true));
    // non-producer on a fallback: ERROR, no refusal
    Logs logs =
        capture(
            () ->
                ParamScheduleAuthority.report(
                    genesisOnly(), null, fallback, false, 24, 500, null, true));
    assertTrue(logs.err().contains("authoritative=false"), logs.err());
  }

  @Test
  void aCapsOnlyFallbackIsAWarningAndNeverRefuses() {
    Decision fallback = ParamScheduleAuthority.decide(false, true, false, 500);
    RefScriptCapSchedule caps = new RefScriptCapSchedule(1_048_576, 204_800);
    Logs logs =
        capture(
            () ->
                ParamScheduleAuthority.report(null, caps, fallback, true, 24, 500, null, true));
    String line = lineWith(logs.err(), "PARAM-RESTORE ref-script-caps");
    assertTrue(line.contains("perBlock=1048576,perTx=204800"), line);
  }

  @Test
  void aSnapshotBootDoesNotReportTheCapsScheduleItDoesNotUse() {
    Decision snapshot = ParamScheduleAuthority.decide(true, true, false, 0);
    RefScriptCapSchedule caps = new RefScriptCapSchedule(1_048_576, 204_800);
    Logs logs =
        capture(
            () ->
                ParamScheduleAuthority.report(
                    genesisOnly(), caps, snapshot, false, 7, 0, null, false));
    assertTrue(logs.err().contains("PARAM-RESTORE leios"), logs.err());
    assertFalse((logs.out() + logs.err()).contains("PARAM-RESTORE ref-script-caps"));
  }

  @Test
  void theCapsTableListsAnEnactedChange() {
    RefScriptCapSchedule caps = new RefScriptCapSchedule(1_048_576, 204_800);
    byte[] update =
        new CborWriter().writeMapHeader(1).writeUInt(35).writeUInt(300_000).toByteArray();
    caps.enact(24, List.of(update));
    Logs logs =
        capture(
            () ->
                ParamScheduleAuthority.report(
                    null, caps, refold().get(), false, 24, 5, null, false));
    String line = lineWith(logs.out(), "PARAM-RESTORE ref-script-caps");
    assertTrue(line.contains("genesis: perBlock=1048576,perTx=204800"), line);
    assertTrue(line.contains("24: perBlock=1048576,perTx=300000"), line);
  }

  // ----- candidate failures during the re-fold -----------------------------------------------

  @Test
  void aRefoldWithACandidateFailureIsNotAuthoritativeAndNamesTheCount() {
    Decision d = ParamScheduleAuthority.decide(false, true, true, 21_514, 2);
    assertEquals(Source.REFOLD, d.source());
    assertFalse(d.authoritative());
    assertTrue(d.reason().contains("threw at 2 boundary(ies) during the re-fold"), d.reason());
  }

  @Test
  void aRefoldWithoutCandidateFailuresStaysAuthoritative() {
    Decision d = ParamScheduleAuthority.decide(false, true, true, 21_514, 0);
    assertEquals(Source.REFOLD, d.source());
    assertTrue(d.authoritative());
    assertEquals("", d.reason());
  }

  @Test
  void aThrowingCandidateDuringTheRefoldGivesGaugeZeroErrorAndTheCountInTheLine() {
    RatifyMonitor monitor = throwingMonitor();
    monitor.enactedIdsForEpoch(1001); // the failure the re-fold would have seen
    assertEquals(1L, monitor.enactCandidateFailures());
    Decision d =
        ParamScheduleAuthority.decide(false, true, true, 500, monitor.enactCandidateFailures());

    Logs logs =
        capture(
            () ->
                ParamScheduleAuthority.report(
                    enacted(), null, d, true, 24, 500, monitor, false));
    String line = lineWith(logs.err(), "PARAM-RESTORE leios");
    assertTrue(line.contains("source=refold"), line);
    assertTrue(line.contains("authoritative=false"), line);
    assertTrue(line.contains("candidateFailures=1"), line);
    assertTrue(line.contains("threw at 1 boundary(ies)"), line);
    String metrics = MetricsSections.shared().render();
    assertTrue(
        metrics.contains(
            "bean_param_schedule_authoritative{schedule=\"leios\",source=\"refold\"} 0"),
        metrics);
    assertTrue(metrics.contains("bean_ratify_enact_candidate_failed_total 1"), metrics);

    assertThrows(
        ParamScheduleAuthority.Refused.class,
        () ->
            capture(
                () ->
                    ParamScheduleAuthority.report(
                        enacted(), null, d, true, 24, 500, monitor, true)));
  }

  @Test
  void aCleanRefoldLineShowsZeroCandidateFailures() {
    Logs logs =
        capture(
            () ->
                ParamScheduleAuthority.report(
                    enacted(), null, refold().get(), true, 24, 5, throwingMonitor(), true));
    assertTrue(
        lineWith(logs.out(), "PARAM-RESTORE leios").contains("candidateFailures=0"), logs.out());
  }

  // ----- the caps gauge on a snapshot boot ----------------------------------------------------

  @Test
  void aSnapshotBootExportsNoCapsGaugeButStillTheLeiosOne() {
    Decision snapshot = ParamScheduleAuthority.decide(true, true, false, 0);
    RefScriptCapSchedule caps = new RefScriptCapSchedule(1_048_576, 204_800);
    String text = ParamScheduleAuthority.prometheus(genesisOnly(), caps, snapshot, null);
    assertTrue(
        text.contains(
            "bean_param_schedule_authoritative{schedule=\"leios\","
                + "source=\"snapshot-genesis-base\"} 0"),
        text);
    assertFalse(text.contains("ref_script_caps"), text);
  }

  @Test
  void aFromGenesisBootExportsTheCapsGauge() {
    RefScriptCapSchedule caps = new RefScriptCapSchedule(1_048_576, 204_800);
    String text = ParamScheduleAuthority.prometheus(null, caps, refold().get(), null);
    assertTrue(
        text.contains(
            "bean_param_schedule_authoritative{schedule=\"ref_script_caps\",source=\"refold\"}"
                + " 1"),
        text);
  }

  private static RatifyMonitor throwingMonitor() {
    return new RatifyMonitor(
        com.zw3rk.bean.consensus.runtime.EpochSchedule.forNetwork("preview"),
        1000,
        com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation.ROOT,
        () -> {
          throw new IllegalStateException("boom");
        },
        () -> com.zw3rk.bean.ledger.conway.VoteDelegationState.EMPTY,
        (com.zw3rk.bean.ledger.conway.Credential c) -> 0L,
        java.util.Map::of,
        () -> new byte[0],
        epoch -> null);
  }

  private static String lineWith(String text, String needle) {
    return text.lines()
        .filter(l -> l.contains(needle))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no line with '" + needle + "' in:\n" + text));
  }

  /** C4: no re-fold attempted (no shelley genesis or no ledger tracker): the reason says so. */
  @Test
  void aBootThatNeverAttemptedTheRefoldSaysSoAndDoesNotBlameTheStore() {
    Decision d =
        ParamScheduleAuthority.decide(false, true, false, 500, 0L, ParamRestore.Seeded.NONE, false);
    assertEquals(Source.GENESIS_FALLBACK, d.source());
    assertFalse(d.authoritative());
    assertTrue(d.reason().contains("did not run"), d.reason());
    assertFalse(d.reason().contains("genesis block"), d.reason());
    // an attempted-but-refused re-fold keeps the store reason
    Decision refused =
        ParamScheduleAuthority.decide(false, true, false, 500, 0L, ParamRestore.Seeded.NONE, true);
    assertTrue(refused.reason().contains("genesis block"), refused.reason());
  }

  /** C4: the re-fold verdict comes from what the replay folded, not from asking the store again. */
  @Test
  void theRefoldVerdictFollowsWhatTheReplayFolded() {
    assertTrue(LedgerStage.refoldRan(true, 0, 0), "an empty store is a cold start");
    assertTrue(LedgerStage.refoldRan(true, 500, 500));
    assertFalse(LedgerStage.refoldRan(true, 500, 0), "the replay refused a front-pruned store");
    assertFalse(LedgerStage.refoldRan(false, 500, 500), "no monitor armed");
  }
}
