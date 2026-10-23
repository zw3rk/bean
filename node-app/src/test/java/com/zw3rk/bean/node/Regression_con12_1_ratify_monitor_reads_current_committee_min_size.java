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

import com.zw3rk.bean.cbor.CborWriter;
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
 * CON12-1: {@link RatifyMonitor} judged committee health in {@code postEnact} against a boot-time
 * {@code committeeMinSize} scalar, instead of reading {@code committeeMinSize} (index 24 of the
 * Conway {@code PParams} array) from the parameter array the boundary puts in force. A {@code
 * ParameterChange} raising the minimum left the monitor believing a 1-member committee was still
 * healthy, so committee-gated actions could ratify when they should not.
 *
 * <p>Each adversarial case below fails pre-fix (health stays {@code true} on the stale boot scalar)
 * and passes post-fix; each control passes both pre- and post-fix.
 */
final class Regression_con12_1_ratify_monitor_reads_current_committee_min_size {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final Credential C1 = Credential.keyHash(filled(0xC1));
  private static final Credential H1 = Credential.keyHash(filled(0xA1));

  /** A full 31-field deployed-Conway {@code PParams} array with the given committee minimum. */
  static byte[] pparams(long committeeMinSize) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    w.writeUInt(44); // 0 minFeeA
    w.writeUInt(155_381); // 1 minFeeB
    w.writeUInt(90_112); // 2 maxBlockBodySize
    w.writeUInt(16_384); // 3 maxTxSize
    w.writeUInt(1_100); // 4 maxBlockHeaderSize
    w.writeUInt(2_000_000); // 5 keyDeposit
    w.writeUInt(500_000_000); // 6 poolDeposit
    w.writeUInt(18); // 7 eMax
    w.writeUInt(500); // 8 nOpt
    ratio(w, 3, 10); // 9 a0
    ratio(w, 3, 1_000); // 10 rho
    ratio(w, 2, 10); // 11 tau
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // 12 protocolVersion
    w.writeUInt(170_000_000); // 13 minPoolCost
    w.writeUInt(4_310); // 14 coinsPerUtxOByte
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    ratio(w, 577, 10_000);
    ratio(w, 721, 10_000_000);
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 18 maxBlockExUnits
    w.writeUInt(5_000); // 19 maxValSize
    w.writeUInt(150); // 20 collateralPercentage
    w.writeUInt(3); // 21 maxCollateralInputs
    w.writeArrayHeader(5); // 22 poolVotingThresholds
    for (int i = 0; i < 5; i++) {
      ratio(w, 51, 100);
    }
    w.writeArrayHeader(10); // 23 drepVotingThresholds
    for (int i = 0; i < 10; i++) {
      ratio(w, 51, 100);
    }
    w.writeUInt(committeeMinSize); // 24 committeeMinSize
    w.writeUInt(146); // 25 committeeMaxTermLength
    w.writeUInt(6); // 26 govActionLifetime
    w.writeUInt(100_000_000_000L); // 27 govActionDeposit
    w.writeUInt(500_000_000); // 28 drepDeposit
    w.writeUInt(20); // 29 drepActivity
    ratio(w, 15, 1); // 30 minFeeRefScriptCostPerByte
    return w.toByteArray();
  }

  private static void ratio(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  private static RatifyMonitor monitor(
      byte[] pp, long bootMinSize, Map<Credential, Optional<Credential>> hotKeys) {
    CommitteeMembership membership =
        new CommitteeMembership(Map.of(C1, 1_000L), Ratio.of(1, 2), true);
    RatifyMonitor monitor =
        RatifyMonitor.pointAware(
            EPOCHS,
            0L, // bootstrapEpoch: the first monitored boundary enters epoch 1
            GovRelation.ROOT,
            () -> GovState.EMPTY,
            () -> VoteDelegationState.EMPTY,
            c -> 0L,
            Map::of,
            () -> pp,
            epoch ->
                new Inputs(
                    new DRepStakeDistribution(Map.of()),
                    cred -> false,
                    java.util.List.of(),
                    0L,
                    GovernanceBoot.committeeStateFrom(
                        membership, Map.copyOf(hotKeys), bootMinSize, 2L),
                    id -> 0L,
                    0L),
            (epoch, enacted) -> {});
    monitor.trackCommittee(() -> membership, m -> {}, () -> Map.copyOf(hotKeys), bootMinSize);
    return monitor;
  }

  private static CommitteeState freezeCommittee(RatifyMonitor monitor) {
    byte[] payload = monitor.exportPulserSidecar(Point.at(100, new byte[32])).orElseThrow();
    return PulserFreezeSidecarCodec.decode(payload).inputs().committee();
  }

  @Test
  void raisedMinimumMakesCommitteeUnhealthy() {
    Map<Credential, Optional<Credential>> hotKeys = new HashMap<>();
    hotKeys.put(C1, Optional.of(H1)); // one active seat
    byte[] pp = pparams(2);
    RatifyMonitor monitor = monitor(pp, 1L, hotKeys);
    monitor.seedEmptyEraEntryPulser(0, pp, GovRelation.ROOT);
    monitor.captureGovernanceBeforeCrossingBlock(1L);

    monitor.applyBlock(
        new com.zw3rk.bean.ledger.conway.LedgerPoint(100, new byte[32]), new byte[0]);

    // The post-enactment freeze judges the same way: the stale boot scalar 1 must not survive.
    CommitteeState after = freezeCommittee(monitor);
    assertEquals(1, after.members().size(), "fixture: one seat, C1");
    assertFalse(
        after.healthy(),
        "postEnact must read committeeMinSize 2 from the enacted array, not boot scalar 1");
  }

  @Test
  void loweredMinimumRestoresHealthy() {
    Map<Credential, Optional<Credential>> hotKeys = new HashMap<>();
    hotKeys.put(C1, Optional.of(H1)); // one active seat
    byte[] pp = pparams(1);
    RatifyMonitor monitor = monitor(pp, 2L, hotKeys);
    monitor.seedEmptyEraEntryPulser(0, pp, GovRelation.ROOT);
    monitor.captureGovernanceBeforeCrossingBlock(1L);
    monitor.applyBlock(
        new com.zw3rk.bean.ledger.conway.LedgerPoint(100, new byte[32]), new byte[0]);

    assertTrue(
        freezeCommittee(monitor).healthy(),
        "1 active seat meets a lowered in-force committeeMinSize of 1");
  }

  @Test
  void minimalPparamsFallsBackToBootScalar() {
    assertEquals(2L, RatifyMonitor.committeeMinSizeOf(pparams(2), 1L));
    assertEquals(1L, RatifyMonitor.committeeMinSizeOf(new byte[0], 1L));
    assertEquals(1L, RatifyMonitor.committeeMinSizeOf(null, 1L));
    assertEquals(7L, RatifyMonitor.committeeMinSizeOf(new byte[] {(byte) 0x81, 0x00}, 7L));

    Map<Credential, Optional<Credential>> hotKeys = new HashMap<>();
    hotKeys.put(C1, Optional.of(H1)); // one active seat
    RatifyMonitor monitor = monitor(new byte[0], 1L, hotKeys);
    monitor.seedEmptyEraEntryPulser(0, new byte[0], GovRelation.ROOT);
    monitor.captureGovernanceBeforeCrossingBlock(1L);
    // The tally cannot run on unreadable pparams (boundary skipped), but the assembled freeze
    // is stored before the throw.
    monitor.applyBlock(
        new com.zw3rk.bean.ledger.conway.LedgerPoint(100, new byte[32]), new byte[0]);

    // Unreadable pparams: the freeze keeps the boot-scalar verdict (healthy), as before.
    assertTrue(freezeCommittee(monitor).healthy());
  }

  private static byte[] filled(int b) {
    byte[] a = new byte[28];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
