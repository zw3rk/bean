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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.HeaderMonitor;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * #201, forge side: an installed leadership schedule must be revalidated against the η in force,
 * not trusted for the rest of the epoch.
 *
 * <p>{@link LeadershipScheduleProvider} installs a schedule once — {@code requestBuildAsync}
 * short-circuits on {@code schedules.containsKey(epoch)} — so a build that ran on a not-yet-frozen
 * η governed the whole epoch. The failure is <b>asymmetric and silent</b>: a false positive is
 * caught downstream ({@code certFor}'s η guard makes the forge recompute, so no invalid block can
 * result), but a false <em>negative</em> — an elected slot the wrong schedule omits — is never even
 * evaluated, because {@code ProducerService} calls {@code produce()} only for the pool indices an
 * installed schedule names. That is a silently missed block, against the standing goal of landing
 * every elected slot.
 *
 * <p>The upstream cause is fixed in {@code LiveEpochNonce} (see {@code
 * Regression_201_leadership_schedule_unfrozen_eta}); this is the second line of defence, so no
 * future η-readiness slip can poison a whole epoch again.
 */
final class Regression_201_schedule_eta_revalidation {

  private static final EpochSchedule MAINNET = EpochSchedule.forNetwork("mainnet");
  private static final long WINDOW = HeaderMonitor.randomnessStabilisationWindow(2160);
  private static final Ratio F = Ratio.of(1, 20);

  @Test
  @DisplayName("an installed schedule built on a different η is dropped, not trusted for the epoch")
  void installedScheduleIsRevalidatedAgainstTheEtaInForce() {
    byte[][] inForce = {filled((byte) 0x64)};
    LeadershipScheduleProvider provider =
        new LeadershipScheduleProvider(
            MAINNET,
            F,
            WINDOW,
            epoch -> inForce[0],
            List.of(new byte[64]),
            List.of(epoch -> Ratio.of(1, 2)));

    long slot = MAINNET.firstSlotOf(646) + 10;
    long epoch = MAINNET.epochOf(slot);
    provider.install(
        epoch,
        LeadershipSchedule.compute(
            epoch,
            slot,
            slot + 1,
            filled((byte) 0x64),
            F,
            List.of(new LeadershipSchedule.PoolLeadershipInputs(new byte[64], Ratio.of(1, 2)))));
    assertTrue(provider.scheduleFor(epoch).isPresent(), "the schedule is installed");

    // The η in force moves (the fold reached the boundary and finalised a different one). The
    // installed schedule is now a projection of a chain that never happened.
    inForce[0] = filled((byte) 0x65);

    assertTrue(
        provider.leadersAt(slot).isEmpty(),
        "leadersAt must defer to the live per-slot check, not answer from a stale-η schedule");
    assertTrue(
        provider.scheduleFor(epoch).isEmpty(), "and the poisoned schedule must be dropped");
  }


  private static byte[] filled(byte value) {
    byte[] nonce = new byte[32];
    Arrays.fill(nonce, value);
    return nonce;
  }
}
