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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * CN20: leadership verdicts are enforced only against a settled distribution (VRFKeyUnknown /
 * VRFLeaderValueTooBig); an unwired or unsettled one stays fail-safe (admit) and is counted
 * separately from judged refusals.
 */
final class PeerHeaderValidatorCn20Test {

  private static final byte[] ISSUER_A = filled(28, 0xA1);
  private static final byte[] ISSUER_B = filled(28, 0xB2);
  private static final EpochSchedule EPOCHS = new EpochSchedule(10, 0, 0, 10);
  /** Fails iff leadership is asserted: a non-leading header. */
  private static final PeerHeaderValidator.HeaderCrypto FAILS_LEADERSHIP =
      (raw, nonce, sigma, checkLeadership, vrfHash) -> !checkLeadership;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BlockHeader header(long slot, byte[] issuer, int seed) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA, slot, slot, new byte[0], issuer, filled(64, 0x20), 1L,
        filled(32, 0x44), 0L, 9L, 0L, new byte[] {(byte) seed, (byte) slot});
  }

  private static PeerHeaderValidator validator(PeerHeaderValidator.LeadershipMode mode) {
    PraosNonces n =
        new PraosNonces(
            new Nonce(filled(32, 1)), new Nonce(filled(32, 2)), new Nonce(filled(32, 3)),
            new Nonce(filled(32, 4)), new Nonce(filled(32, 5)));
    return new PeerHeaderValidator(
        n, 0L, new HashMap<>(), 0L, Map.of(), EPOCHS, 2L, FAILS_LEADERSHIP, 100, mode,
        Ratio.of(1, 20));
  }

  private static PoolDistributionSource source(PoolDistribution pd, long frontier) {
    return new PoolDistributionSource() {
      @Override
      public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
        return Optional.of(pd);
      }

      @Override
      public long currentEpoch() {
        return frontier;
      }

      @Override
      public long leadershipSettledEpoch() {
        return frontier;
      }
    };
  }

  private static PoolDistribution pdWithA() {
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(ISSUER_A, new byte[32], 1, 100, 1)), 100);
  }

  @Test
  void cn20_settledSigmaEnforcedAndCountedAsJudged() {
    long before = PeerHeaderValidator.leadershipJudgedWouldReject();
    PeerHeaderValidator v = validator(PeerHeaderValidator.LeadershipMode.ENFORCE);
    v.setLiveDistribution(source(pdWithA(), 1L));
    assertFalse(v.verify(header(15, ISSUER_A, 1)), "threshold failure refused under settled sigma");
    assertEquals(before + 1, PeerHeaderValidator.leadershipJudgedWouldReject());
  }

  @Test
  void cn20_absentIssuerInSettledSigmaRefusedAndCounted() {
    long before = PeerHeaderValidator.leadershipJudgedWouldReject();
    PeerHeaderValidator v = validator(PeerHeaderValidator.LeadershipMode.ENFORCE);
    v.setLiveDistribution(source(pdWithA(), 1L));
    assertFalse(v.verify(header(15, ISSUER_B, 1)), "VRFKeyUnknown");
    assertEquals(before + 1, PeerHeaderValidator.leadershipJudgedWouldReject());
  }

  @Test
  void cn20_unwiredSigmaAdmittedAndCountedUnjudged() {
    long unwired = PeerHeaderValidator.leadershipUnjudgedUnwired();
    long judged = PeerHeaderValidator.leadershipJudgedWouldReject();
    PeerHeaderValidator v = validator(PeerHeaderValidator.LeadershipMode.ENFORCE);
    assertTrue(v.verify(header(15, ISSUER_B, 1)), "no distribution for epoch 1: fail-safe admit");
    assertEquals(unwired + 1, PeerHeaderValidator.leadershipUnjudgedUnwired());
    assertEquals(judged, PeerHeaderValidator.leadershipJudgedWouldReject());
  }

  @Test
  void cn20_beyondSettledFrontierAdmittedAndCountedUnjudged() {
    long unsettled = PeerHeaderValidator.leadershipUnjudgedUnsettled();
    PeerHeaderValidator v = validator(PeerHeaderValidator.LeadershipMode.ENFORCE);
    v.setLiveDistribution(source(pdWithA(), 0L));
    assertTrue(v.verify(header(15, ISSUER_A, 1)), "beyond the horizon: fail-safe admit (#149)");
    assertEquals(unsettled + 1, PeerHeaderValidator.leadershipUnjudgedUnsettled());
  }

  @Test
  void cn20_monitorAdmitsButCountsJudgedWouldReject() {
    long before = PeerHeaderValidator.leadershipJudgedWouldReject();
    PeerHeaderValidator v = validator(PeerHeaderValidator.LeadershipMode.MONITOR);
    v.setLiveDistribution(source(pdWithA(), 1L));
    assertTrue(v.verify(header(15, ISSUER_A, 1)), "gate off (monitor): admit");
    assertEquals(before + 1, PeerHeaderValidator.leadershipJudgedWouldReject());
  }

  @Test
  void cn20_offCountsNothing() {
    long a = PeerHeaderValidator.leadershipJudgedWouldReject();
    long b = PeerHeaderValidator.leadershipUnjudgedUnwired();
    PeerHeaderValidator v = validator(PeerHeaderValidator.LeadershipMode.OFF);
    assertTrue(v.verify(header(15, ISSUER_A, 1)));
    assertEquals(a, PeerHeaderValidator.leadershipJudgedWouldReject());
    assertEquals(b, PeerHeaderValidator.leadershipUnjudgedUnwired());
  }
}
