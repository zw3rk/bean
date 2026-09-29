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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.Point;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS38 L2: the TRUST gate ({@link RatifyMonitor#checkpointCarriesPulserFreeze}) must apply the same
 * epoch-match check {@link RatifyMonitor#installPulserSidecar} already applies. Before the fix, the
 * gate only checked that the sidecar payload decoded — not that its ENCODED epoch matches the point
 * it is filed under — so a stale/mismatched sidecar (same point, wrong encoded epoch) could pass
 * the gate and then fail the install, engaging TRUST with no freeze (H1's cascade starts at the
 * very next boundary).
 */
final class Regression_ws41_l2_trust_gate_matches_install_epoch_check {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long REAL_EPOCH = 6;
  private static final long STALE_ENCODED_EPOCH = 5;

  /**
   * (-) A sidecar filed under a point whose real epoch is 6, but internally encoded as epoch 5 (a
   * stale/mismatched write). The install already refuses it; the gate must refuse it too.
   */
  @Test
  void gateRefusesASidecarWhoseEncodedEpochDoesNotMatchThePoint() throws Exception {
    Point point = Point.at(slot(REAL_EPOCH), filled(32, 9));
    byte[] payload =
        PulserFreezeSidecarCodec.encode(
            STALE_ENCODED_EPOCH, GovState.EMPTY, inputs(), new byte[0], GovRelation.ROOT);
    Path dir = Files.createTempDirectory("ws41-l2-gate-mismatch");
    try {
      PulserFreezeSidecarStore.write(dir, point, payload);
      assertTrue(
          PulserFreezeSidecarStore.load(dir, point).isPresent(),
          "the store itself matches the sidecar to this point (its header key)");

      RatifyMonitor probe = bareMonitor();
      assertFalse(
          probe.installPulserSidecar(point, payload),
          "the install already refuses an encoded epoch that does not match the point");

      assertFalse(
          RatifyMonitor.checkpointCarriesPulserFreeze(dir, point, EPOCHS),
          "the TRUST gate must apply the SAME epoch-match check as the install — else a passed"
              + " gate + a failed install engages TRUST with no freeze");
    } finally {
      deleteRecursively(dir);
    }
  }

  /** (+) A sidecar whose encoded epoch matches the point still passes the gate. */
  @Test
  void gateAcceptsASidecarWhoseEncodedEpochMatchesThePoint() throws Exception {
    Point point = Point.at(slot(REAL_EPOCH), filled(32, 9));
    byte[] payload =
        PulserFreezeSidecarCodec.encode(
            REAL_EPOCH, GovState.EMPTY, inputs(), new byte[0], GovRelation.ROOT);
    Path dir = Files.createTempDirectory("ws41-l2-gate-match");
    try {
      PulserFreezeSidecarStore.write(dir, point, payload);
      RatifyMonitor probe = bareMonitor();
      assertTrue(
          probe.installPulserSidecar(point, payload), "the install accepts a matching epoch");
      assertTrue(
          RatifyMonitor.checkpointCarriesPulserFreeze(dir, point, EPOCHS),
          "the gate must agree and accept it too");
    } finally {
      deleteRecursively(dir);
    }
  }

  private static RatifyMonitor bareMonitor() {
    return new RatifyMonitor(
        EPOCHS,
        4,
        GovRelation.ROOT,
        () -> GovState.EMPTY,
        () -> com.zw3rk.bean.ledger.conway.VoteDelegationState.EMPTY,
        cred -> 0L,
        Map::of,
        () -> new byte[0],
        epoch -> inputs());
  }

  private static Inputs inputs() {
    return new Inputs(
        new DRepStakeDistribution(Map.of()),
        cred -> false,
        List.of(),
        0L,
        new CommitteeState(List.of(), Ratio.ZERO, false, false),
        id -> 1_000_000L,
        GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  private static long slot(long epoch) {
    return EPOCHS.shelleyFirstSlot()
        + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static void deleteRecursively(Path dir) throws Exception {
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // best-effort temp cleanup
                }
              });
    }
  }
}
