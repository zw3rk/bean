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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.ForgeSyncGate.ForgeAction;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The stale-tip veto redesign (2026-11-28, vetocompare 2026-11-28): the fixed K=45 wall-clock lag
 * threshold vetoed 76 adopted blocks in 40 h on darwin-2 leios (f=0.05), because 46-121 idle slots
 * are ordinary Poisson spacing on a low-density net (a block every ~22 s), not a stale fork.
 *
 * <p>The rule under test: veto-eligible only when P(no block in L slots) = (1−f)^L falls below the
 * configured bound (default 1e-4; f=0.05 ⇒ L=180), OR when a validated peer chain is at least
 * two blocks ahead by height (vetoge2: one above is a fair slot battle our forge can still win —
 * Leios slot 3819712 — so the peer-ahead veto fires only at +2 or more). The OR keeps the
 * peer-ahead axis while the probability bound retires the lag axis that caused all 76 wrong
 * vetoes.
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
  void peerOneAheadForges_leios3819712Shape_positive() {
    // Recount #2 (2026-12-01): Leios slot 3819712, our tip 170757 (lag 51 < 180) with peer block
    // 170758 pending from slot 3819710 — exactly one above. The old rule logged would-SKIP; the
    // vetoge2 rule FORGEs a fair slot battle (we forged our own 170758 and won the Praos tiebreak;
    // darwin-5 switched to our block).
    assertEquals(
        ForgeAction.FORGE,
        monitorVerdict(51, 170_757, 170_758),
        "Leios 3819712: peer exactly one ahead with lag below threshold ⇒ FORGE");
    assertEquals(
        0.07310, ForgeSyncGate.noBlockProbability(51, F_LEIOS), 1e-5,
        "the 3819712 gap implausibility (p_no_block=0.07310 on the log line)");
  }

  @Test
  void peerTwoAheadSkipsEvenBelowTheLagThreshold_positive() {
    // The vetoge2 veto: a forged block from two behind is strictly shorter than the peer's chain
    // and cannot win — so this SKIPs regardless of wall-clock lag.
    assertEquals(
        ForgeAction.SKIP,
        monitorVerdict(51, 170_757, 170_759),
        "a validated peer two ahead vetoes regardless of wall-clock lag");
    assertEquals(
        ForgeAction.SKIP,
        monitorVerdict(20, 152_824, 152_826),
        "two ahead vetoes even far below the lag threshold");
    // NOTE (residual, kept by name): vetocompare slot 3434319 was a +1 case (tip 152824, peer
    // 152825, lag 20) the old rule vetoed and vetoge2 forges — a lost slot battle, accepted under
    // the owner's 2026-12-01 ruling (a fair battle cardano-node also forges).
  }

  @Test
  void recount1RightCaseShape_peerTwoAheadSkipsAtLag80() {
    // The recount-#1 right case (Leios slot 3692513, lag 80 < 180, peer_tip_ahead=true, our block
    // rolled back at once by peer block 164938) SKIPs under vetoge2 only if the peer was ≥2
    // ahead. The original distance is unrecoverable — the retained monitor line logged only the
    // peer_tip_ahead boolean (no distance, no our-tip height) and every veto line before
    // 2026-12-01 00:48Z was lost to the single-rotation log scheme — so this pins the ≥2-ahead
    // shape at that lag, and the new peer_ahead_blocks log field exists so future recounts can
    // read the distance directly. (If that peer was only +1, vetoge2 would FORGE it.)
    assertEquals(
        ForgeAction.SKIP,
        monitorVerdict(80, 164_936, 164_938),
        "lag 80 with a peer two ahead vetoes (the recount-#1 right-case shape if ≥2 ahead)");
    assertEquals(
        ForgeAction.FORGE,
        monitorVerdict(80, 164_937, 164_938),
        "lag 80 with a peer exactly one ahead forges (fair slot battle)");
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
  void envSourcedKCountsAsExplicit_positive() {
    // The live-preview/preprod posture: the flag arrives via the environment, not the CLI.
    NodeConfig c =
        NodeConfig.parse(
            new String[] {"--network", "preview"},
            Map.of("BEAN_FORGE_MAX_SLOTS_BEHIND", "45"));
    assertEquals(45, c.forgeMaxSlotsBehind());
    assertEquals(true, c.forgeMaxSlotsBehindSet(), "an env-set K pins the override");
    assertEquals(
        45,
        ForgeSyncGate.resolveStaleTipThreshold(
            c.forgeMaxSlotsBehind(), c.forgeMaxSlotsBehindSet(), F_LEIOS, c.forgeVetoStalePBound()),
        "env K=45 keeps the OLD threshold by design (the recount precondition)");
  }

  @Test
  void envSourcedBoundParses_cliBeatsEnv() {
    NodeConfig fromEnv =
        NodeConfig.parse(
            new String[] {"--network", "preview"},
            Map.of("BEAN_FORGE_VETO_STALE_P_BOUND", "1e-2"));
    assertEquals(1e-2, fromEnv.forgeVetoStalePBound(), "env-sourced P bound parses");
    assertEquals(false, fromEnv.forgeMaxSlotsBehindSet(), "an unset K stays unset");

    NodeConfig cliWins =
        NodeConfig.parse(
            new String[] {"--forge-max-slots-behind", "30"},
            Map.of("BEAN_FORGE_MAX_SLOTS_BEHIND", "45"));
    assertEquals(30, cliWins.forgeMaxSlotsBehind(), "CLI beats env");
    assertEquals(true, cliWins.forgeMaxSlotsBehindSet());
  }

  @Test
  void blankEnvKIsNotExplicit_nonNumericEnvFailsLoudly_negative() {
    NodeConfig blank =
        NodeConfig.parse(
            new String[] {"--network", "preview"}, Map.of("BEAN_FORGE_MAX_SLOTS_BEHIND", "  "));
    assertEquals(false, blank.forgeMaxSlotsBehindSet(), "a blank env K is not an override");
    assertEquals(
        180,
        ForgeSyncGate.resolveStaleTipThreshold(
            blank.forgeMaxSlotsBehind(), blank.forgeMaxSlotsBehindSet(), F_LEIOS, P_BOUND),
        "a blank env K defers to the derived threshold");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            NodeConfig.parse(
                new String[] {"--network", "preview"},
                Map.of("BEAN_FORGE_MAX_SLOTS_BEHIND", "soon")),
        "a non-numeric env K fails loudly, never silently defaulting");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            NodeConfig.parse(
                new String[] {"--network", "preview"},
                Map.of("BEAN_FORGE_VETO_STALE_P_BOUND", "wide")),
        "a non-numeric env bound fails loudly, never silently defaulting");
  }

  // ---- praos→f wiring (the threshold the producer actually uses) ----------------

  private static PraosParams genesisF(long num, long den) {
    return new PraosParams(2160, Ratio.of(num, den), 129_600L, 62);
  }

  @Test
  void producerThresholdFollowsTheGenesisF_positive() {
    assertEquals(
        0.05, ProducerWiring.vetoActiveSlots(genesisF(1, 20)), 0.0, "leios/mainnet f=1/20");
    assertEquals(
        180,
        ForgeSyncGate.resolveStaleTipThreshold(
            45, false, ProducerWiring.vetoActiveSlots(genesisF(1, 20)), P_BOUND),
        "the producer's unset-K threshold on f=0.05");
    assertEquals(
        88,
        ForgeSyncGate.resolveStaleTipThreshold(
            45, false, ProducerWiring.vetoActiveSlots(genesisF(1, 10)), P_BOUND),
        "a denser genesis f moves the producer's threshold — never a bean constant");
  }

  @Test
  void producerThresholdIsNotTheOldConstant_explicitKWins_negative() {
    assertNotEquals(
        45,
        ForgeSyncGate.resolveStaleTipThreshold(
            45, false, ProducerWiring.vetoActiveSlots(genesisF(1, 20)), P_BOUND),
        "an unset K must not shadow the derived threshold with the retired 45");
    assertEquals(
        45,
        ForgeSyncGate.resolveStaleTipThreshold(
            45, true, ProducerWiring.vetoActiveSlots(genesisF(1, 20)), P_BOUND),
        "an explicit K still wins verbatim, whatever the genesis f");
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
    return loggedLineWithFork(
        leaderSlot, tip, wallClockSlot, threshold, f, bestCandidate, null, null, false);
  }

  /**
   * As {@link #loggedLine}, with the ENFORCE-equivalent fork-choice inputs: our own tip view, the
   * torn-free best-candidate snapshot, the abandon policy, and the chain order. {@code null}
   * views (or {@code abandon=false}) disarm the equal-height tiebreak — height-only, as before.
   */
  private static String loggedLineWithFork(
      long leaderSlot,
      Optional<StoredBlock> tip,
      long wallClockSlot,
      long threshold,
      double f,
      long bestCandidate,
      SelectView ours,
      ForgeSyncGate.BestCandidateTip best,
      boolean abandon) {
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
          () -> ours,
          () ->
              new ForgeSyncGate.ForgeGateSnapshot(
                  best, ForgeSyncGate.WeightedBoosts.INACTIVE, null),
          abandon,
          ChainOrder.conway(),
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
    assertTrue(line.contains("peer_ahead_blocks=n/a"), "no candidate ⇒ distance unknown");
    assertTrue(line.contains("would FORGE"), "100 < 180 with no peer ahead ⇒ FORGE");
  }

  @Test
  void monitorLogMarksPeerOneAheadAndForges_leios3819712() {
    // vetoge2: exactly one above is a fair slot battle, logged with its distance, and forged.
    // The exact 3819712 shape: tip 170757, lag 51, threshold 180, peer 170758.
    long leaderSlot = 3_819_712L;
    String line =
        loggedLine(leaderSlot, tip(170_757, leaderSlot - 51), leaderSlot, 180, F_LEIOS, 170_758);
    assertTrue(line.contains("[forge-veto monitor]"), "the parsed prefix is intact");
    assertTrue(line.contains("lag=51"), "observed lag");
    assertTrue(line.contains("p_no_block=0.07310"), "the 3819712 gap implausibility");
    assertTrue(line.contains("peer_tip_ahead=true"), "a higher candidate still shows");
    assertTrue(line.contains("peer_ahead_blocks=1"), "the recount-readable peer distance");
    assertTrue(line.contains("would FORGE"), "one ahead ⇒ fair slot battle, forge");
  }

  @Test
  void monitorLogMarksPeerTwoAheadAndSkips() {
    // Two or more above still vetoes below the lag threshold, with its distance logged.
    String line = loggedLine(S, tip(500, S - 20), S, 180, F_LEIOS, 502);
    assertTrue(line.contains("peer_tip_ahead=true"), "a higher candidate shows");
    assertTrue(line.contains("peer_ahead_blocks=2"), "the recount-readable peer distance");
    assertTrue(line.contains("would SKIP"), "two ahead vetoes below the lag threshold");
  }

  // ---- Nit 2: MONITOR logs the ENFORCE-equivalent verdict (equal-height VRF tiebreak) ----

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static SelectView forkView(long slot, int issuer, int vrf) {
    return new SelectView(100, slot, filled(28, issuer), 0, filled(64, vrf));
  }

  private static ForgeSyncGate.BestCandidateTip candidate(SelectView cand) {
    return new ForgeSyncGate.BestCandidateTip(cand, filled(32, 0xCC));
  }

  @Test
  void monitorLogSkipsAnEqualHeightForkWeWouldLose_positive() {
    // Lag 20 « 180 with no height deficit: height-only would FORGE. The validated sibling at the
    // same height wins the VRF tiebreak, so ENFORCE would SKIP — MONITOR must log the same.
    SelectView ours = forkView(50, 0xA1, 0x80);
    SelectView cand = forkView(52, 0xB2, 0x40);
    assertTrue(ChainOrder.conway().preferCandidate(ours, cand), "sanity: we lose the tie");
    String line =
        loggedLineWithFork(S, tip(100, S - 20), S, 180, F_LEIOS, 100, ours, candidate(cand), true);
    assertTrue(line.contains("would SKIP"), "losing the equal-height VRF tie logs SKIP");
  }

  @Test
  void monitorLogForgesAnEqualHeightForkWeWouldWin_positive() {
    SelectView ours = forkView(50, 0xA1, 0x40);
    SelectView cand = forkView(52, 0xB2, 0x80);
    assertFalse(ChainOrder.conway().preferCandidate(ours, cand), "sanity: we win the tie");
    String line =
        loggedLineWithFork(S, tip(100, S - 20), S, 180, F_LEIOS, 100, ours, candidate(cand), true);
    assertTrue(line.contains("would FORGE"), "winning the equal-height VRF tie logs FORGE");
  }

  @Test
  void monitorLogStaysHeightOnlyWithoutTheAbandonPolicy_negative() {
    // Same losing tie, but the policy is off (a relayed producer keeps its tie): height-only.
    SelectView ours = forkView(50, 0xA1, 0x80);
    SelectView cand = forkView(52, 0xB2, 0x40);
    String line =
        loggedLineWithFork(S, tip(100, S - 20), S, 180, F_LEIOS, 100, ours, candidate(cand), false);
    assertTrue(line.contains("would FORGE"), "without abandon, the tiebreak stays disarmed");
  }
}
