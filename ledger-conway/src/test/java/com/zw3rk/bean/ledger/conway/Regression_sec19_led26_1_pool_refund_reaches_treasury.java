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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * LED26-1: a retiring pool whose reward account is unregistered refunds its deposit to the treasury
 * — including when no reward update is applied at the boundary ({@code tickEpoch(null)}), and
 * exactly once when one is ({@code PoolReap.hs:120-169}).
 */
final class Regression_sec19_led26_1_pool_refund_reaches_treasury {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] POOL = filled(28, 0xC2);
  private static final String POOL_HEX = HEX.formatHex(POOL);
  private static final long EPOCH = 300L;
  private static final long DEPOSIT = 500_000_000L;
  private static final long TREASURY = 1_000_000_000L;

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  /** A pool registered (deposit locked) and retired, with an UNREGISTERED reward account. */
  private static LedgerState retiredWithUnregisteredRewardAccount() {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.W42);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, EPOCH);
    s.seedPots(new Pots(TREASURY, 0L, 0L));
    s.seedPoolDeposit(DEPOSIT);
    PoolParameters params =
        new PoolParameters(
            1_000L, 340L, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x95)), List.of());
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(POOL, filled(32, 0x11), params)),
            List.of(),
            Map.of()));
    assertEquals(DEPOSIT, s.poolDepositOf(POOL_HEX));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(POOL, EPOCH + 1)),
            Map.of()));
    return s;
  }

  @Test
  void unclaimedRefundReachesTreasuryWithoutRewardUpdate() {
    LedgerState s = retiredWithUnregisteredRewardAccount();
    s.tickEpoch(null);
    assertEquals(
        TREASURY + DEPOSIT,
        s.pots().orElseThrow().treasury(),
        "the unclaimed pool deposit refunds to the treasury even when epochRewards == null");
    assertTrue(!s.isPoolRegistered(POOL_HEX), "the pool is reaped");
  }

  @Test
  void unclaimedRefundReachesTreasuryExactlyOnceWithRewardUpdate() {
    LedgerState s = retiredWithUnregisteredRewardAccount();
    s.tickEpoch(new RewardsCalculator.Result(Map.of(), 0L, 0L, 0L, Map.of()));
    assertEquals(
        TREASURY + DEPOSIT,
        s.pots().orElseThrow().treasury(),
        "the unclaimed pool deposit is credited exactly once when a reward update is applied");
  }
}
