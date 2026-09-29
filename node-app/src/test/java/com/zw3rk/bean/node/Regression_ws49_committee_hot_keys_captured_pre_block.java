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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS49 item 2 (pre-existing, reported by WS48). {@link RatifyMonitor} freezes the pulser inputs for
 * the NEXT boundary at the crossing block ({@code freezePrunedProposals}/{@code postEnact}).
 * Upstream's {@code setFreshDRepPulsingState} snapshots the committee state BEFORE the crossing
 * block's body is folded (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs}: EPOCH
 * runs at TICK, ahead of the block). {@code NodeBootstrap.composeFollowSink} folds the governance
 * tracker before this monitor for the SAME block, so a live re-read of the committee hot keys at
 * {@code postEnact} time already includes that block's own {@code auth_committee_hot} — one
 * boundary early.
 *
 * <p>Fix: the hot keys are captured pre-block ({@link
 * RatifyMonitor#captureGovernanceBeforeCrossingBlock}), like the rest of the frozen gov, and {@code
 * postEnact} crosses them with the FRESH (post-enactment) committee membership instead of re-
 * reading both live at once.
 *
 * <p>(−) An authorization made IN the crossing block must not be in that boundary's freeze.
 */
final class Regression_ws49_committee_hot_keys_captured_pre_block {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final Credential C1 = Credential.keyHash(filled(0xC1));
  private static final Credential H1 = Credential.keyHash(filled(0xA1));

  @Test
  void anAuthorizationInTheCrossingBlockIsNotInThatBoundarysFreeze() {
    var membership = new CommitteeMembership(Map.of(C1, 1_000L), Ratio.of(1, 2), true);
    // Pre-block: C1 has not authorized a hot key yet.
    Map<Credential, Optional<Credential>> hotKeys = new HashMap<>();

    RatifyMonitor monitor =
        RatifyMonitor.pointAware(
            EPOCHS,
            0L, // bootstrapEpoch: the first monitored boundary enters epoch 1
            GovRelation.ROOT,
            () -> GovState.EMPTY,
            () -> VoteDelegationState.EMPTY,
            c -> 0L,
            Map::of,
            com.zw3rk.bean.ledger.conway.ConwayProtocolParams::pparams,
            epoch -> inputsWith(hotKeys),
            (epoch, pp) -> {});
    monitor.trackCommittee(() -> membership, m -> {}, () -> Map.copyOf(hotKeys), 0L);

    // The pre-block capture: taken before the crossing block folds its own certificate.
    monitor.captureGovernanceBeforeCrossingBlock(1L);
    // The crossing block's own auth_committee_hot, folded into the live tracker by the time
    // RatifyMonitor.applyBlock runs for the SAME block (NodeBootstrap.composeFollowSink folds
    // governance ahead of this monitor).
    hotKeys.put(C1, Optional.of(H1));

    monitor.applyBlock(point(100), new byte[0]); // the crossing block, entering epoch 1

    byte[] payload = monitor.exportPulserSidecar(Point.at(100, new byte[32])).orElseThrow();
    CommitteeState freeze1 = PulserFreezeSidecarCodec.decode(payload).inputs().committee();

    assertEquals(1, freeze1.members().size(), "fixture: one seat, C1");
    assertTrue(
        freeze1.members().get(0).hotCredential().isEmpty(),
        "C1's hot key arrived IN the crossing block; it must not be in epoch 1's freeze");
  }

  private static Inputs inputsWith(Map<Credential, Optional<Credential>> hotKeys) {
    return new Inputs(
        new DRepStakeDistribution(Map.of()),
        cred -> false,
        java.util.List.of(),
        0L,
        GovernanceBoot.committeeStateFrom(
            new CommitteeMembership(Map.of(C1, 1_000L), Ratio.of(1, 2), true),
            Map.copyOf(hotKeys),
            0L,
            2L),
        id -> 0L,
        0L);
  }

  private static byte[] filled(int b) {
    byte[] a = new byte[28];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static com.zw3rk.bean.ledger.conway.LedgerPoint point(long slot) {
    return new com.zw3rk.bean.ledger.conway.LedgerPoint(slot, new byte[32]);
  }
}
