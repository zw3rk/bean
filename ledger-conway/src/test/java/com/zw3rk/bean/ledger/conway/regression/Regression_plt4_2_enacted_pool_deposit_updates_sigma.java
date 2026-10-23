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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.EnactedParamUpdate;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * PLT4-2: an enacted {@code poolDeposit} change (protocol-parameter update key 6) must reach {@code
 * LedgerState.poolDeposit}. Before the fix σ kept the bootstrap value, so a pool registered after
 * the enactment recorded the stale deposit and POOLREAP refunded the wrong amount.
 */
final class Regression_plt4_2_enacted_pool_deposit_updates_sigma {

  private static final HexFormat HEX = HexFormat.of();
  private static final long BOOT_DEPOSIT = 500_000_000L;
  private static final long ENACTED_DEPOSIT = 400_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static LedgerPoint point(long slot) {
    byte[] h = new byte[32];
    h[0] = (byte) slot;
    return new LedgerPoint(slot, h);
  }

  private static LedgerState sigma() {
    LedgerState s = new LedgerState();
    s.seedRewardParams(new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500));
    s.seedPoolDeposit(BOOT_DEPOSIT);
    s.enableJournal(10);
    return s;
  }

  private static byte[] poolDepositUpdate(long deposit) {
    return new CborWriter().writeMapHeader(1).writeUInt(6).writeUInt(deposit).toByteArray();
  }

  @Test
  void enactedKey6Decodes() {
    EnactedParamUpdate fields = EnactedParamUpdate.decode(poolDepositUpdate(ENACTED_DEPOSIT));
    assertEquals(OptionalLong.of(ENACTED_DEPOSIT), fields.poolDeposit());
    // An update that sets nothing σ tracks decodes to empties.
    EnactedParamUpdate empty =
        EnactedParamUpdate.decode(
            new CborWriter().writeMapHeader(1).writeUInt(30).writeUInt(1).toByteArray());
    assertEquals(OptionalLong.empty(), empty.poolDeposit());
  }

  @Test
  void enactedPoolDepositReachesSigmaAndNewRegistrations() {
    LedgerState s = sigma();
    s.beginBlock(point(1));
    s.commitBlock();
    s.beginBlock(point(2));
    s.applyEnactedParameterUpdates(5, List.of(poolDepositUpdate(ENACTED_DEPOSIT)));
    s.commitBlock();
    assertEquals(ENACTED_DEPOSIT, s.poolDeposit());

    // A pool registered after the enactment records the enacted deposit, not the bootstrap one.
    byte[] poolId = filled(28, 0xD2);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new PoolRegistration(
                    poolId,
                    filled(32, 0xDC),
                    new PoolParameters(
                        1_000L, 340L, Ratio.of(1, 50), key(0x97), List.of(key(0x77))))),
            List.of()));
    assertEquals(ENACTED_DEPOSIT, s.poolDepositOf(HEX.formatHex(poolId)));
  }

  @Test
  void enactmentWithoutKey6LeavesTheDepositAlone() {
    LedgerState s = sigma();
    s.beginBlock(point(1));
    // Positive control: a rho-only update (and a keyDeposit update) must not move poolDeposit.
    byte[] rho =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(10)
            .writeTag(30)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(100)
            .toByteArray();
    byte[] keyDeposit =
        new CborWriter().writeMapHeader(1).writeUInt(5).writeUInt(2_000_000L).toByteArray();
    s.applyEnactedParameterUpdates(5, List.of(rho, keyDeposit));
    s.commitBlock();
    assertEquals(BOOT_DEPOSIT, s.poolDeposit());
    assertEquals(2_000_000L, s.keyDeposit());
  }

  @Test
  void rollbackAcrossTheEnactmentRestoresTheDeposit() {
    LedgerState s = sigma();
    s.beginBlock(point(1));
    s.commitBlock();
    s.beginBlock(point(2));
    s.applyEnactedParameterUpdates(5, List.of(poolDepositUpdate(ENACTED_DEPOSIT)));
    s.commitBlock();
    assertEquals(ENACTED_DEPOSIT, s.poolDeposit());
    s.rollbackTo(point(1));
    assertEquals(BOOT_DEPOSIT, s.poolDeposit());
  }
}
