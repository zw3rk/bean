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
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * CON-8 — the single-peer monitor judges the leadership-σ threshold only against a SETTLED
 * distribution. The epoch e+1 distribution answers from the {@code mark} snapshot as soon as the
 * fold enters epoch e, but a boundary-crossing reorg can still re-freeze {@code mark} until the
 * 3k/f settlement frontier passes; judging σ from the unsettled mark false-rejects canonical
 * headers. Beyond the frontier the monitor verifies the σ-independent ocert/KES/VRF chain only —
 * exactly like the multi-peer validator.
 */
final class Regression_sec_con8_settled_leadership_only {

  private static final byte[] ISSUER_A = filled(28, 0xA1);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A header check that passes crypto but fails leadership — the shape of a canonical header from a
   * low-σ pool judged against the wrong (unsettled) mark: its VRF/ocert/KES chain is valid, only
   * the threshold computed from the provisional distribution rejects it.
   */
  private static final class CryptoPassLeadershipFail implements HeaderMonitor.HeaderCheck {
    final List<Boolean> leadershipSeen = new ArrayList<>();

    @Override
    public boolean verify(
        byte[] raw,
        byte[] epochNonce,
        Ratio sigma,
        Ratio activeSlotCoeff,
        long slotsPerKesPeriod,
        int maxKesEvolutions,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      leadershipSeen.add(checkLeadership);
      return !checkLeadership;
    }
  }

  private static BlockHeader header(long slot) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot,
        slot,
        new byte[0],
        ISSUER_A,
        filled(64, 0x20),
        1L,
        filled(32, 0x44),
        0L,
        9L,
        0L,
        new byte[] {(byte) slot, (byte) (slot >> 8)});
  }

  private static PoolDistribution distribution() {
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(ISSUER_A, filled(32, 0x22), 1, 20, 1_000L)), 1_000L);
  }

  /**
   * A live distribution whose leadership frontier sits at epoch 0 while the fold has entered epoch
   * 1: epoch 1's σ comes from the not-yet-settled mark.
   */
  private static PoolDistributionSource unsettledAtEpochOne(PoolDistribution distr) {
    return new PoolDistributionSource() {
      @Override
      public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
        return Optional.of(distr);
      }

      @Override
      public long leadershipSettledEpoch() {
        return 0;
      }
    };
  }

  private static HeaderMonitor monitor(
      CryptoPassLeadershipFail check, PoolDistributionSource live) {
    HeaderMonitor m =
        new HeaderMonitor(
            new PraosNonces(
                new Nonce(filled(32, 0x01)),
                new Nonce(filled(32, 0x02)),
                new Nonce(filled(32, 0x03)),
                new Nonce(filled(32, 0x04)),
                new Nonce(filled(32, 0x05))),
            0L,
            TEN_SLOT_EPOCHS,
            distribution(),
            Map.of(),
            Ratio.of(1, 20),
            2L,
            129_600L,
            62,
            check);
    m.setLiveDistribution(live);
    return m;
  }

  @Test
  void leadershipIsNotJudgedAgainstAnUnsettledMark() {
    CryptoPassLeadershipFail check = new CryptoPassLeadershipFail();
    HeaderMonitor m = monitor(check, unsettledAtEpochOne(distribution()));

    // Slot 15 is epoch 1; the frontier covers only epoch 0 — the issuer's σ is provisional.
    assertTrue(
        m.check(header(15)), "a crypto-valid header is admitted while its epoch's σ is unsettled");
    assertEquals(
        List.of(Boolean.FALSE),
        check.leadershipSeen,
        "the threshold was not judged — crypto-only, like the multi-peer validator");
  }

  @Test
  void leadershipIsJudgedOnceTheFrontierCoversTheEpoch() {
    CryptoPassLeadershipFail check = new CryptoPassLeadershipFail();
    PoolDistributionSource settled =
        new PoolDistributionSource() {
          @Override
          public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
            return Optional.of(distribution());
          }

          @Override
          public long leadershipSettledEpoch() {
            return 10;
          }
        };
    HeaderMonitor m = monitor(check, settled);

    // Monitor mode never throws: the leadership failure reads as a divergence, and the threshold
    // WAS judged (the crypto chain's verdict is consulted with leadership on).
    m.check(header(5));
    assertEquals(
        List.of(Boolean.TRUE),
        check.leadershipSeen,
        "the threshold is judged once the epoch is settled");
  }
}
