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

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.SelectView;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Wave P2: {@link ForgeSyncGate} weighted overloads — the forge gate must agree with weighted fork
 * choice (never forge a born-orphan onto a lighter chain; never let a longer-but-lighter candidate
 * suppress forging on our heavier chain), with INACTIVE boosts delegating to legacy bit-for-bit.
 */
final class ForgeSyncGatePerasTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static SelectView view(long blockNo, long slot, int issuer, int vrf) {
    return new SelectView(blockNo, slot, filled(28, issuer), 0, filled(64, vrf));
  }

  private static ForgeSyncGate.BestCandidateTip best(SelectView v) {
    return new ForgeSyncGate.BestCandidateTip(v, filled(32, 0xCC));
  }

  private static ForgeSyncGate.WeightedBoosts active(long ourBoost, long candBoost) {
    return new ForgeSyncGate.WeightedBoosts(ourBoost, candBoost, true);
  }

  private final ChainOrder order = ChainOrder.conway();

  @Test
  void shorterHeavierCandidateByTwoOrMoreSkipsForge() {
    SelectView ours = view(105, 105, 0xA0, 0x10);
    // Candidate 3 blocks SHORTER but boosted +10: total 112 vs ours 105 → heavier by 7 → skip,
    // where the legacy height gate would happily forge (we look "ahead" by raw height).
    ForgeSyncGate.BestCandidateTip cand = best(view(102, 106, 0xB0, 0xFF));
    assertFalse(
        ForgeSyncGate.onBestValidatedChain(ours, cand, true, order, active(0, 10)),
        "weighted-heavier candidate by >=2 must skip (no born-orphan forge)");
    assertTrue(
        ForgeSyncGate.onBestValidatedChain(ours, cand, true, order),
        "legacy control: raw-height gate forges (we are ahead by blockNo)");
    assertTrue(
        ForgeSyncGate.behindNetworkByHeight(ours, cand, true, active(0, 10)),
        "weighted behind-by-height counts the heavier shorter candidate");
    assertFalse(
        ForgeSyncGate.behindNetworkByHeight(ours, cand, true),
        "legacy control: not behind by raw height");
  }

  @Test
  void longerLighterCandidateNoLongerSuppressesForgeOnHeavierChain() {
    // Ours boosted heavier; candidate 3 blocks LONGER but lighter. Legacy height gate skips
    // (two+ behind by height); weighted forges on our heavier chain.
    SelectView ours = view(102, 105, 0xA0, 0x10);
    ForgeSyncGate.BestCandidateTip cand = best(view(105, 106, 0xB0, 0x01));
    assertTrue(
        ForgeSyncGate.onBestValidatedChain(ours, cand, true, order, active(10, 0)),
        "ours heavier (112 > 105): forge despite candidate's raw height lead");
    assertFalse(
        ForgeSyncGate.onBestValidatedChain(ours, cand, true, order),
        "legacy control: two+ behind by height skips");
    assertFalse(ForgeSyncGate.behindNetworkByHeight(ours, cand, true, active(10, 0)));
  }

  @Test
  void candidateExactlyOneWeightAheadIsAFairBattle() {
    SelectView ours = view(100, 100, 0xA0, 0x10);
    ForgeSyncGate.BestCandidateTip cand = best(view(99, 101, 0xB0, 0xFF));
    // cand total 99+2=101, ours 100: exactly one ahead → forge (mirrors vetoge2 one-above rule).
    assertTrue(ForgeSyncGate.onBestValidatedChain(ours, cand, true, order, active(0, 2)));
    assertFalse(ForgeSyncGate.behindNetworkByHeight(ours, cand, true, active(0, 2)));
  }

  @Test
  void equalWeightUsesPraosTiebreakOnlyUnderAbandonPolicy() {
    SelectView ours = view(100, 100, 0xA0, 0x80);
    // Equal totals (100 vs 98+2), in-window, candidate VRF smaller → policy ON skips,
    // policy OFF forges (legacy equal-height treatment).
    ForgeSyncGate.BestCandidateTip candLow = best(view(98, 101, 0xB0, 0x40));
    assertFalse(ForgeSyncGate.onBestValidatedChain(ours, candLow, true, order, active(0, 2)));
    assertTrue(ForgeSyncGate.onBestValidatedChain(ours, candLow, false, order, active(0, 2)));
    // Candidate VRF larger → policy ON still forges (we win the tiebreak).
    ForgeSyncGate.BestCandidateTip candHigh = best(view(98, 101, 0xB0, 0x90));
    assertTrue(ForgeSyncGate.onBestValidatedChain(ours, candHigh, true, order, active(0, 2)));
  }

  @Test
  void inactiveBoostsDelegateToLegacyExactly() {
    SelectView ours = view(100, 100, 0xA0, 0x80);
    ForgeSyncGate.BestCandidateTip cand = best(view(103, 101, 0xB0, 0x01));
    // Boost values present but INACTIVE flag: must behave as legacy (height decides).
    ForgeSyncGate.WeightedBoosts inactive = new ForgeSyncGate.WeightedBoosts(0, 50, false);
    assertEquals(
        ForgeSyncGate.onBestValidatedChain(ours, cand, true, order),
        ForgeSyncGate.onBestValidatedChain(ours, cand, true, order, inactive));
    assertEquals(
        ForgeSyncGate.behindNetworkByHeight(ours, cand, true),
        ForgeSyncGate.behindNetworkByHeight(ours, cand, true, inactive));
    assertEquals(
        ForgeSyncGate.onBestValidatedChain(ours, cand, true, order),
        ForgeSyncGate.onBestValidatedChain(
            ours, cand, true, order, ForgeSyncGate.WeightedBoosts.INACTIVE));
  }

  @Test
  void weightedLegacyForgeSkipReturnsOnWorseForkForHeavierCandidate() {
    // Caught-up inputs (tips at wall-clock, fresh network tip) so only the fork sub-gate decides.
    SelectView ours = view(105, 1000, 0xA0, 0x10);
    ForgeSyncGate.BestCandidateTip cand = best(view(102, 1001, 0xB0, 0xFF));
    var skip =
        ForgeSyncGate.legacyForgeSkip(
            NodeConfig.ForgeVetoMode.OFF,
            1000,
            1000,
            1000,
            true,
            ours,
            cand,
            true,
            order,
            true,
            false,
            active(0, 10));
    assertEquals(
        ForgeSyncGate.LegacySkip.TIP_TOO_STALE,
        skip,
        "heavier candidate >=2 ahead trips the weighted peer-ahead floor first");
  }

  @Test
  void candidateTotalZeroNeverReportsBehind() {
    // HIGH-1: candTotal == 0 (genesis candidate, no boost) must not underflow to unsigned max.
    SelectView ours = view(100, 100, 0xA0, 0x10);
    ForgeSyncGate.BestCandidateTip cand = best(view(0, 1, 0xB0, 0xFF));
    assertFalse(
        ForgeSyncGate.behindNetworkByHeight(ours, cand, true, active(0, 0)),
        "candTotal 0 is NOT two-or-more heavier than ours");
    assertTrue(ForgeSyncGate.onBestValidatedChain(ours, cand, true, order, active(0, 0)));
  }

  @Test
  void ourTotalAtLongMaxSaturatesInsteadOfOverflowing() {
    // HIGH-1: ourBoost == Long.MAX_VALUE saturates (never wraps), so we never falsely skip.
    SelectView ours = view(100, 100, 0xA0, 0x10);
    ForgeSyncGate.BestCandidateTip cand = best(view(101, 101, 0xB0, 0x01));
    assertTrue(
        ForgeSyncGate.onBestValidatedChain(ours, cand, true, order, active(Long.MAX_VALUE, 0)),
        "saturated ourTotal stays maximal: forge");
    assertFalse(ForgeSyncGate.behindNetworkByHeight(ours, cand, true, active(Long.MAX_VALUE, 0)));
    // Symmetric: a saturated candidate total IS at least two heavier than a small ours.
    assertFalse(
        ForgeSyncGate.onBestValidatedChain(ours, cand, true, order, active(0, Long.MAX_VALUE)));
  }

  @Test
  void boostsBoundToAnotherTipHashDoNotApply() {
    // CRITICAL-5: forTip drops boosts computed against a different our-tip.
    byte[] hashA = filled(32, 0xAA);
    byte[] hashB = filled(32, 0xBB);
    var boosts = new ForgeSyncGate.WeightedBoosts(0, 10, true, hashA);
    assertEquals(boosts, boosts.forTip(hashA));
    assertEquals(ForgeSyncGate.WeightedBoosts.INACTIVE, boosts.forTip(hashB));
    var snapshot = new ForgeSyncGate.ForgeGateSnapshot(null, boosts, hashA);
    assertEquals(boosts, snapshot.boostsForCurrentTip(hashA));
    assertEquals(ForgeSyncGate.WeightedBoosts.INACTIVE, snapshot.boostsForCurrentTip(hashB));
  }
}
