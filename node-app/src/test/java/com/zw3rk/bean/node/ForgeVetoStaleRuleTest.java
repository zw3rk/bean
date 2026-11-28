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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.node.ForgeSyncGate.ForgeAction;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The stale-tip veto redesign (2026-11-28, vetocompare 2026-11-28): the fixed K=45 wall-clock lag
 * threshold vetoed 76 adopted blocks in 40 h on darwin-2 leios (f=0.05), because 46-121 idle slots
 * are ordinary Poisson spacing on a low-density net (a block every ~22 s), not a stale fork.
 *
 * <p>The rule under test: veto-eligible only when P(no block in L slots) = (1−f)^L falls below the
 * configured bound (default 1e-4; f=0.05 ⇒ L=180), OR when a validated peer chain is strictly
 * ahead by height. The OR keeps the peer-ahead axis that provably caught a real orphan (slot
 * 3434319, lag 20 — below every K, so only the fork-choice axis could have vetoed it) while the
 * probability bound retires the lag axis that caused all 76 wrong vetoes.
 */
final class ForgeVetoStaleRuleTest {

  private static final double F_LEIOS = 0.05; // leios/magic-164 (and mainnet) active-slot coeff
  private static final double P_BOUND = ForgeSyncGate.DEFAULT_STALE_TIP_P_BOUND; // 1e-4
  private static final long S = 4_000_000L; // a leader slot
  private static final long NOW = 9_000L; // == deadline ⇒ the monitor's instantaneous decision
  private static final long NO_CANDIDATE = Long.MIN_VALUE; // no validated peer candidate (fail-open)

  // ---- threshold math ------------------------------------------------------

  @Test
  void defaultBoundIsOneInTenThousand() {
    assertEquals(1e-4, P_BOUND, "the configured default bound");
  }

  @Test
  void leiosDensityGives180SlotThreshold() {
    assertEquals(
        180, ForgeSyncGate.staleTipLagThreshold(F_LEIOS, P_BOUND),
        "ceil(ln(1e-4)/ln(0.95)) = ceil(179.57) = 180");
  }

  @Test
  void denserNetMovesTheThresholdDown() {
    // f taken from genesis, never a bean constant: a different f moves the threshold.
    assertEquals(
        88, ForgeSyncGate.staleTipLagThreshold(0.10, P_BOUND),
        "ceil(ln(1e-4)/ln(0.9)) = ceil(87.42) = 88");
    assertEquals(
        14, ForgeSyncGate.staleTipLagThreshold(0.50, P_BOUND),
        "ceil(ln(1e-4)/ln(0.5)) = ceil(13.29) = 14");
  }

  @Test
  void tighterBoundMovesTheThresholdUp() {
    assertEquals(
        270, ForgeSyncGate.staleTipLagThreshold(F_LEIOS, 1e-6),
        "ceil(ln(1e-6)/ln(0.95)) = ceil(269.35) = 270");
  }

  @Test
  void degenerateInputsFailOpen_neverVetoOnLagAlone() {
    assertEquals(Long.MAX_VALUE, ForgeSyncGate.staleTipLagThreshold(0.0, P_BOUND), "f=0");
    assertEquals(Long.MAX_VALUE, ForgeSyncGate.staleTipLagThreshold(-0.05, P_BOUND), "f<0");
    assertEquals(Long.MAX_VALUE, ForgeSyncGate.staleTipLagThreshold(1.5, P_BOUND), "f>1");
    assertEquals(Long.MAX_VALUE, ForgeSyncGate.staleTipLagThreshold(F_LEIOS, 0.0), "bound=0");
    assertEquals(Long.MAX_VALUE, ForgeSyncGate.staleTipLagThreshold(F_LEIOS, 1.0), "bound=1");
    assertEquals(
        Long.MAX_VALUE,
        ForgeSyncGate.staleTipLagThreshold(Double.NaN, P_BOUND),
        "unparseable f");
  }

  @Test
  void explicitKBeatsTheDerivedThreshold_unsetDefersToIt() {
    assertEquals(
        45,
        ForgeSyncGate.resolveStaleTipThreshold(45, /* explicit= */ true, F_LEIOS, P_BOUND),
        "an explicitly set K wins verbatim (the operator override)");
    assertEquals(
        180,
        ForgeSyncGate.resolveStaleTipThreshold(45, /* explicit= */ false, F_LEIOS, P_BOUND),
        "an unset K (the default sentinel) must not shadow the derived threshold");
  }

  // ---- the monitor decision (instantaneous: now == deadline ⇒ FORGE or SKIP) --------

  /** The monitor's instantaneous verdict for a tip {@code lag} behind wall-clock. */
  private static ForgeAction monitorVerdict(long lag, long tipBlockNo, long bestCandidate) {
    long threshold =
        ForgeSyncGate.resolveStaleTipThreshold(45, /* explicit= */ false, F_LEIOS, P_BOUND);
    return ForgeSyncGate.forgeAction(
        S - lag, tipBlockNo, S, S, NOW, NOW, threshold, bestCandidate, /* following= */ true);
  }

  @Test
  void gapAboveTheProbabilityThresholdWouldVeto_positive() {
    assertEquals(
        ForgeAction.SKIP, monitorVerdict(181, 500, NO_CANDIDATE), "181 > 180 ⇒ veto-eligible");
    assertEquals(
        ForgeAction.SKIP, monitorVerdict(300, 500, NO_CANDIDATE), "deep gap ⇒ veto-eligible");
  }

  @Test
  void gapAtExactlyTheThresholdStillForges_boundary() {
    assertEquals(
        ForgeAction.FORGE, monitorVerdict(180, 500, NO_CANDIDATE), "exactly L is not past L");
  }

  @Test
  void wrongVetoLagsNowForge_noPeerAhead_negative() {
    // The 76 wrong vetoes (vetocompare table: adopted blocks the old K=45 rule would have
    // skipped). Lags span 46-121 — every one below the derived 180 with no peer ahead, so the
    // new rule forges all of them. Representative lags incl. the observed min and max.
    long[] lags = {46, 47, 48, 51, 55, 58, 62, 66, 68, 73, 83, 92, 101, 105, 121};
    for (long lag : lags) {
      assertEquals(
          ForgeAction.FORGE,
          monitorVerdict(lag, 500, NO_CANDIDATE),
          "adopted-block lag " + lag + " must FORGE under the new rule (the 76-wrong regression)");
    }
  }

  @Test
  void peerAheadWouldVetoEvenBelowTheLagThreshold_positive() {
    // Slot battle lost at lag 20 (vetocompare §6 correct rows): below every lag threshold, so
    // this is the peer-tip-ahead axis firing — the OR the redesign keeps.
    assertEquals(
        ForgeAction.SKIP,
        monitorVerdict(20, 152_824, 152_825),
        "a validated peer strictly ahead vetoes regardless of wall-clock lag");
  }

  @Test
  void slotBattleLagsForgeWithoutPeerEvidence_honestMisses() {
    // The other 5 correct vetoes (lags 47, 48, 47, 62, 101 — all same-slot battles, vetocompare
    // §6): with no validated peer ahead recorded, the new rule forges. Stated honestly: the old
    // rule caught these only because its threshold sat inside normal Poisson spacing (indistinguishable
    // from the 76 wrong on the recorded evidence); no tip rule catches same-slot battles — the 22
    // missed orphans prove that axis is out of scope.
    long[] lags = {47, 48, 47, 62, 101};
    for (long lag : lags) {
      assertEquals(
          ForgeAction.FORGE,
          monitorVerdict(lag, 500, NO_CANDIDATE),
          "lag " + lag + " with no peer ahead forges (known residual miss, recorded here)");
    }
  }

  @Test
  void noBlockProbabilityMatchesTheObservedGapScale() {
    // P(46 idle slots at f=0.05) ≈ 0.095 — a ~1-in-10 event, not stale-fork evidence.
    assertEquals(
        0.0945, ForgeSyncGate.noBlockProbability(46, F_LEIOS), 1e-4, "P(no block in 46 slots)");
    assertTrue(
        ForgeSyncGate.noBlockProbability(46, F_LEIOS) > P_BOUND,
        "the smallest wrong-veto gap is far above the veto bound");
    assertTrue(
        ForgeSyncGate.noBlockProbability(180, F_LEIOS) < P_BOUND,
        "the threshold gap is below the bound by construction");
  }

  // ---- NodeConfig ----------------------------------------------------------

  @Test
  void stalePBoundDefaultsToOneInTenThousand_unsetKIsNotExplicit() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertEquals(1e-4, c.forgeVetoStalePBound(), "default probability bound");
    assertEquals(false, c.forgeMaxSlotsBehindSet(), "an unset K is not an override");
    // The pre-existing default VALUE is untouched (guard: never weaken this assertion).
    assertEquals(45, c.forgeMaxSlotsBehind(), "default K value");
  }

  @Test
  void explicitKFlagsTheOverride_boundParses() {
    NodeConfig c =
        NodeConfig.parse(
            new String[] {
              "--forge-max-slots-behind", "30", "--forge-veto-stale-p-bound", "1e-2"
            });
    assertEquals(30, c.forgeMaxSlotsBehind());
    assertEquals(true, c.forgeMaxSlotsBehindSet(), "CLI K counts as explicit");
    assertEquals(1e-2, c.forgeVetoStalePBound());
  }

  @Test
  void boundRejectsTheDegenerateEndpoints() {
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--forge-veto-stale-p-bound", "0"}),
        "bound 0 would veto every idle slot");
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--forge-veto-stale-p-bound", "1"}),
        "bound 1 would silently disable the lag axis");
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--forge-veto-stale-p-bound", "banana"}),
        "a non-numeric bound fails loudly, never silently defaulting");
  }

  // ---- monitor log fields --------------------------------------------------

  /** A {@link ForgeTelemetrySink} that runs the task inline and captures the log write. */
  private static String loggedLine(
      long leaderSlot,
      Optional<StoredBlock> tip,
      long wallClockSlot,
      long threshold,
      double f,
      long bestCandidate) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      ProducerWiring.monitorForgeVetoVerdict(
          leaderSlot,
          tip,
          wallClockSlot,
          NOW,
          threshold,
          f,
          bestCandidate,
          /* following= */ true,
          ForgeTelemetrySink.DIRECT);
    } finally {
      System.setErr(saved);
    }
    return buf.toString(StandardCharsets.UTF_8);
  }

  private static Optional<StoredBlock> tip(long blockNo, long slotNo) {
    return Optional.of(new StoredBlock(blockNo, slotNo, new byte[32], new byte[0], new byte[0]));
  }

  @Test
  void monitorLogKeepsItsPrefixAndGainsTheRuleFields() {
    String line = loggedLine(S, tip(500, S - 100), S, 180, F_LEIOS, NO_CANDIDATE);
    assertTrue(line.contains("[forge-veto monitor]"), "the parsed prefix is intact");
    assertTrue(line.contains("lag=100"), "observed lag");
    assertTrue(line.contains("threshold=180"), "effective threshold");
    assertTrue(line.contains("p_no_block=0.00592"), "gap implausibility under f=0.05");
    assertTrue(line.contains("peer_tip_ahead=false"), "no validated peer ahead");
    assertTrue(line.contains("would FORGE"), "100 < 180 with no peer ahead ⇒ FORGE");
  }

  @Test
  void monitorLogMarksPeerTipAhead() {
    String line = loggedLine(S, tip(500, S - 20), S, 180, F_LEIOS, 501);
    assertTrue(line.contains("peer_tip_ahead=true"), "a strictly higher candidate shows");
    assertTrue(line.contains("would SKIP"), "peer-ahead vetoes below the lag threshold");
  }
}
