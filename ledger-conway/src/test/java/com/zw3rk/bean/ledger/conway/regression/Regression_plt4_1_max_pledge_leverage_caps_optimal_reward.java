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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.EnactedParamUpdate;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.Rewards;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * PLT4-1: the Dijkstra CIP-50 {@code maxPledgeLeverage} cap (protocol-parameter update key 38).
 * Upstream {@code cardano-ledger} threads it into {@code maxPool}, capping {@code sigma'} at {@code
 * min(sigma, z0, maxPledgeLeverage * pR)}; bean always computed {@code sigma' = min(sigma, z0)} and
 * over-paid pools whose stake exceeded {@code maxPledgeLeverage * pR}.
 */
final class Regression_plt4_1_max_pledge_leverage_caps_optimal_reward {

  // The audit probe's numbers: a pool with 20% of the stake and a tiny pledge, a0 = 0 so the
  // optimal reward is exactly R * sigma'.
  private static final long AVAILABLE = 500L;
  private static final long TOTAL_STAKE = 5_000L;
  private static final long POOL_STAKE = 1_000L;
  private static final long PLEDGE = 10L;

  private static CborWriter ratio(CborWriter w, long n, long d) {
    return w.writeTag(30).writeArrayHeader(2).writeUInt(n).writeUInt(d);
  }

  private static LedgerPoint point(long slot) {
    byte[] h = new byte[32];
    h[0] = (byte) slot;
    return new LedgerPoint(slot, h);
  }

  @Test
  void leverageCapsSigmaPrime() {
    // sigma = 1/5, z0 = 1, pR = 1/500, leverage 2: sigma' = min(1/5, 1, 1/250) = 1/250,
    // so maxPool = floor(500 * 1/250) = 2 — not the uncapped floor(500 * 1/5) = 100.
    BigInteger capped =
        Rewards.optimalRewardExact(
            AVAILABLE, Ratio.ZERO, 1, PLEDGE, POOL_STAKE, TOTAL_STAKE, Ratio.of(2, 1));
    assertEquals(BigInteger.valueOf(2), capped);
    BigInteger uncapped =
        Rewards.optimalRewardExact(AVAILABLE, Ratio.ZERO, 1, PLEDGE, POOL_STAKE, TOTAL_STAKE);
    assertEquals(BigInteger.valueOf(100), uncapped);
  }

  @Test
  void unsetLeverageIsByteIdenticalToTheOldFormula() {
    // Positive control: null leverage (Conway) and a non-binding leverage leave the reward alone.
    BigInteger base =
        Rewards.optimalRewardExact(AVAILABLE, Ratio.ZERO, 1, PLEDGE, POOL_STAKE, TOTAL_STAKE);
    assertEquals(
        base,
        Rewards.optimalRewardExact(
            AVAILABLE, Ratio.ZERO, 1, PLEDGE, POOL_STAKE, TOTAL_STAKE, Ratio.of(1_000, 1)));
    assertEquals(100L, Rewards.optimalReward(1000, Ratio.ZERO, 10, 0, 1000, 1000));
  }

  @Test
  void negativeOptimalRewardIsClampedAtZero() {
    // UPSTREAM-LEDGER-1: a leverage below one (here 0, and a saturated pledge with no stake and
    // a0 > 0) drives the bracket negative upstream; bean clamps at zero.
    assertEquals(
        BigInteger.ZERO,
        Rewards.optimalRewardExact(
            AVAILABLE, Ratio.ZERO, 1, PLEDGE, POOL_STAKE, TOTAL_STAKE, Ratio.ZERO));
    BigInteger saturatedPledgeNoStake =
        Rewards.optimalRewardExact(500, Ratio.ONE, 1, PLEDGE, 0, TOTAL_STAKE);
    assertEquals(BigInteger.ZERO, saturatedPledgeNoStake);
    assertTrue(
        Rewards.optimalRewardExact(500, Ratio.ONE, 1, PLEDGE, 0, TOTAL_STAKE, Ratio.ZERO).signum()
            >= 0);
  }

  @Test
  void enactedKey38DecodesAndOverlays() {
    byte[] update = ratio(new CborWriter().writeMapHeader(1).writeUInt(38), 2, 1).toByteArray();
    EnactedParamUpdate fields = EnactedParamUpdate.decode(update);
    assertEquals(Optional.of(Ratio.of(2, 1)), fields.maxPledgeLeverage());
    assertTrue(fields.touchesRewardParams());
    RewardParams base = new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500);
    RewardParams overlaid = fields.overlay(base);
    assertEquals(Ratio.of(2, 1), overlaid.maxPledgeLeverage());
    assertEquals(base.rho(), overlaid.rho());
    // An unrelated update leaves the leverage (and the staging) alone.
    byte[] rhoOnly = ratio(new CborWriter().writeMapHeader(1).writeUInt(10), 1, 100).toByteArray();
    RewardParams rhoStaged = EnactedParamUpdate.decode(rhoOnly).overlay(base);
    assertNull(rhoStaged.maxPledgeLeverage());
    assertEquals(Ratio.of(1, 100), rhoStaged.rho());
    assertEquals(base.tau(), rhoStaged.tau());
  }

  /**
   * A null key 38 carries no ratio, but it is present: upstream decodes it as {@code SJust
   * (MaxPledgeLeverage SNothing)} and enacting it clears the cap (HC3; this test once pinned it as
   * an absent key).
   */
  @Test
  void enactedKey38NullDecodesAsAnExplicitClear() {
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(38).writeNull().toByteArray();
    EnactedParamUpdate fields = EnactedParamUpdate.decode(update);
    assertEquals(Optional.empty(), fields.maxPledgeLeverage());
    assertTrue(fields.maxPledgeLeverageCleared());
    assertTrue(fields.touchesRewardParams());
    RewardParams capped =
        new RewardParams(
            Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500, Ratio.ZERO, Ratio.of(2, 1));
    assertNull(fields.overlay(capped).maxPledgeLeverage());
  }

  /** A Dijkstra-length served array: entries 0..34 as plain uints, the leverage ratio at 35. */
  private static byte[] dijkstraArray(long leverageNum, long leverageDen, boolean withLeverage) {
    CborWriter w = new CborWriter().writeArrayHeader(36);
    for (int i = 0; i < 36; i++) {
      switch (i) {
        case 8 -> w.writeUInt(500); // nOpt
        case 9 -> ratio(w, 3, 10); // a0
        case 10 -> ratio(w, 6, 1000); // rho
        case 11 -> ratio(w, 1, 5); // tau
        case 12 -> w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // protocol version
        case 35 -> {
          if (withLeverage) {
            ratio(w, leverageNum, leverageDen);
          } else {
            w.writeNull();
          }
        }
        default -> w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /** A Conway-length served array: 31 entries, no leverage slot. */
  private static byte[] conwayArray() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      switch (i) {
        case 8 -> w.writeUInt(500); // nOpt
        case 9 -> ratio(w, 3, 10); // a0
        case 10 -> ratio(w, 6, 1000); // rho
        case 11 -> ratio(w, 1, 5); // tau
        case 12 -> w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
        default -> w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  @Test
  void rewardParamsFromArrayReadsTheLeverageTail() {
    RewardParams dijkstra = SnapshotLoader.rewardParamsFromArray(dijkstraArray(2, 1, true));
    assertEquals(Ratio.of(2, 1), dijkstra.maxPledgeLeverage());
    assertEquals(Ratio.of(6, 1000), dijkstra.rho());
    // An explicit null is unset, and a Conway array has no slot at all.
    assertNull(
        SnapshotLoader.rewardParamsFromArray(dijkstraArray(0, 1, false)).maxPledgeLeverage());
    assertNull(SnapshotLoader.rewardParamsFromArray(conwayArray()).maxPledgeLeverage());
  }

  @Test
  void enactedLeverageReachesSigmaStaging() {
    LedgerState s = new LedgerState();
    RewardParams boot = new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500);
    s.seedRewardParams(boot);
    s.enableJournal(10);
    s.beginBlock(point(1));
    s.commitBlock();
    s.beginBlock(point(2));
    byte[] leverage = ratio(new CborWriter().writeMapHeader(1).writeUInt(38), 2, 1).toByteArray();
    s.applyEnactedParameterUpdates(5, List.of(leverage));
    s.commitBlock();
    RewardParams staged =
        new RewardParams(boot.rho(), boot.tau(), boot.a0(), boot.nOpt(), boot.d(), Ratio.of(2, 1));
    assertEquals(Map.of(5L, staged), s.snapshot().stagedRewardParams());
    s.rollbackTo(point(1));
    assertEquals(Map.of(), s.snapshot().stagedRewardParams());
  }
}
