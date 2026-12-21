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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.node.LateForgeSpinner.Result;
import com.zw3rk.bean.node.LateForgeSpinner.TipView;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N32: the ENFORCE late spin must apply the equal-height Praos tiebreak, like the OFF/MONITOR gate.
 * Rule: ouroboros-consensus {@code Ouroboros.Consensus.Protocol.Praos.Common.comparePraos} (equal
 * block number, then the restricted VRF tiebreaker), reused here via {@link
 * ChainOrder#preferCandidate}. It lives in ouroboros-consensus, not in the cardano-ledger pins
 * (a8202cd7f3 and conway-1.22.1.0), so the two ledger trees cannot differ on it.
 */
final class LateForgeSpinnerVrfTiebreakTest {

  private static final long S = 1_000;
  private static final ChainOrder ORDER = ChainOrder.conway();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static SelectView view(long slot, int issuer, int vrf) {
    return new SelectView(100, slot, filled(28, issuer), 0, filled(64, vrf));
  }

  private static Result spin(SelectView ours, SelectView cand, boolean abandon) {
    ForgeSyncGate.BestCandidateTip best =
        new ForgeSyncGate.BestCandidateTip(cand, filled(32, 0xCC));
    return LateForgeSpinner.awaitForgeableTip(
        S,
        45,
        50,
        () -> S,
        System::currentTimeMillis,
        () -> new TipView(S - 5, 100),
        () -> 100,
        true,
        new TipEvents(),
        () -> ours,
        () ->
            new ForgeSyncGate.ForgeGateSnapshot(
                best, ForgeSyncGate.WeightedBoosts.INACTIVE, null),
        abandon,
        ORDER);
  }

  @Test
  @Timeout(10)
  void equalHeightSiblingThatWinsTheVrfTiebreakStopsTheForge() {
    SelectView ours = view(50, 0xA1, 0x80);
    SelectView cand = view(52, 0xB2, 0x40);
    assertTrue(ORDER.preferCandidate(ours, cand), "sanity: the candidate wins the tie");
    assertFalse(spin(ours, cand, true).shouldForge());
  }

  @Test
  @Timeout(10)
  void equalHeightTieWeWinStillForges() {
    SelectView ours = view(50, 0xA1, 0x40);
    SelectView cand = view(52, 0xB2, 0x80);
    assertFalse(ORDER.preferCandidate(ours, cand), "sanity: our VRF wins");
    assertTrue(spin(ours, cand, true).shouldForge());
  }

  @Test
  @Timeout(10)
  void withoutTheAbandonPolicyAnEqualHeightSiblingStillForges() {
    SelectView ours = view(50, 0xA1, 0x80);
    SelectView cand = view(52, 0xB2, 0x40);
    assertTrue(spin(ours, cand, false).shouldForge());
  }
}
