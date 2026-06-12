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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The combined accept decision {@code acceptedByEveryone = committeeAccepted ∧ spoAccepted ∧
 * dRepAccepted} (upstream {@code Conway/Rules/Ratify.hs}) — tying the three tally ratios ({@link
 * VoteTally}) to the three selected thresholds ({@link RatifyThresholds}).
 */
final class RatifyTest {

  // All thresholds set to 1/2 for a simple "ratio >= 0.5" gate.
  private static DRepVotingThresholds dvt() {
    Ratio h = Ratio.of(1, 2);
    return new DRepVotingThresholds(h, h, h, h, h, h, h, h, h, h);
  }

  private static PoolVotingThresholds pvt() {
    Ratio h = Ratio.of(1, 2);
    return new PoolVotingThresholds(h, h, h, h, h);
  }

  private static GovAction hardFork() {
    return new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0));
  }

  @Test
  void hardForkAcceptedWhenAllThreeBodiesMeetThreshold() {
    // DRep 0.6, SPO 0.7, CC 0.8 — all ≥ 0.5, committee healthy → accepted.
    assertTrue(
        Ratify.acceptedByEveryone(
            hardFork(),
            Ratio.of(6, 10),
            Ratio.of(7, 10),
            Ratio.of(8, 10),
            dvt(),
            pvt(),
            Ratio.of(1, 2),
            true,
            true));
  }

  @Test
  void hardForkRejectedWhenOneBodyBelowThreshold() {
    // SPO at 0.4 < 0.5 → rejected even though DRep + CC pass.
    assertFalse(
        Ratify.acceptedByEveryone(
            hardFork(),
            Ratio.of(6, 10),
            Ratio.of(4, 10),
            Ratio.of(8, 10),
            dvt(),
            pvt(),
            Ratio.of(1, 2),
            true,
            true));
  }

  @Test
  void hardForkRejectedWhenCommitteeUnhealthy() {
    // No healthy committee → committee gate is NoVotingThreshold → rejected regardless of ratios.
    assertFalse(
        Ratify.acceptedByEveryone(
            hardFork(),
            Ratio.ONE,
            Ratio.ONE,
            Ratio.ONE,
            dvt(),
            pvt(),
            Ratio.of(1, 2),
            true,
            false));
  }

  @Test
  void newConstitutionIgnoresSpoVote() {
    // SPOs do not vote on NewConstitution (NoVotingAllowed) — a 0 SPO ratio must not block it.
    assertTrue(
        Ratify.acceptedByEveryone(
            new GovAction.NewConstitution(Optional.empty()),
            Ratio.of(6, 10),
            Ratio.ZERO,
            Ratio.of(8, 10),
            dvt(),
            pvt(),
            Ratio.of(1, 2),
            true,
            true));
  }

  @Test
  void infoActionNeverAccepted() {
    // InfoAction has no threshold for any body → never ratifies, even with unanimous support.
    assertFalse(
        Ratify.acceptedByEveryone(
            new GovAction.InfoAction(),
            Ratio.ONE,
            Ratio.ONE,
            Ratio.ONE,
            dvt(),
            pvt(),
            Ratio.of(1, 2),
            true,
            true));
  }
}
