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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.HeaderMonitor;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ZD15: the forge's leader-VRF cache HIT skips {@code isLeader}, which is sound only for the σ the
 * schedule decided with. The schedule keeps each pool's swept σ and the provider answers {@code
 * sigmaAgrees}; the forge re-runs {@code isLeader} live when it does not.
 */
final class Regression_zd15_cache_hit_rechecks_a_moved_sigma {

  private static final EpochSchedule MAINNET = EpochSchedule.forNetwork("mainnet");
  private static final long WINDOW = HeaderMonitor.randomnessStabilisationWindow(2160);
  private static final Ratio F = Ratio.of(1, 20);

  private static byte[] eta() {
    byte[] n = new byte[32];
    Arrays.fill(n, (byte) 0x64);
    return n;
  }

  private static LeadershipSchedule schedule(long epoch, long slot, Ratio sigma) {
    return LeadershipSchedule.compute(
        epoch,
        slot,
        slot + 1,
        eta(),
        F,
        List.of(new LeadershipSchedule.PoolLeadershipInputs(new byte[64], sigma)));
  }

  /** (+) the swept σ agrees; (-) a different σ, an unknown pool and a null σ do not. */
  @Test
  void theScheduleKeepsTheSigmaItSweptWith() {
    long slot = MAINNET.firstSlotOf(646) + 10;
    LeadershipSchedule s = schedule(MAINNET.epochOf(slot), slot, Ratio.of(1, 2));
    assertTrue(s.sigmaMatches(0, Ratio.of(1, 2)));
    assertTrue(s.sigmaMatches(0, Ratio.of(2, 4)), "equal rationals agree");
    assertFalse(s.sigmaMatches(0, Ratio.of(1, 3)));
    assertFalse(s.sigmaMatches(1, Ratio.of(1, 2)));
    assertFalse(s.sigmaMatches(0, null));
  }

  /** The provider answers through the installed schedule; no schedule means "do not trust". */
  @Test
  void theProviderAgreesOnlyWithAnInstalledSchedulesSigma() {
    LeadershipScheduleProvider provider =
        new LeadershipScheduleProvider(
            MAINNET,
            F,
            WINDOW,
            epoch -> eta(),
            List.of(new byte[64]),
            List.of(epoch -> Ratio.of(1, 2)));
    long slot = MAINNET.firstSlotOf(646) + 10;
    long epoch = MAINNET.epochOf(slot);
    assertFalse(provider.sigmaAgrees(0, slot, Ratio.of(1, 2)), "no schedule installed yet");
    provider.install(epoch, schedule(epoch, slot, Ratio.of(1, 2)));
    assertTrue(provider.sigmaAgrees(0, slot, Ratio.of(1, 2)));
    assertFalse(provider.sigmaAgrees(0, slot, Ratio.of(1, 3)), "a moved σ is not trusted");
  }
}
