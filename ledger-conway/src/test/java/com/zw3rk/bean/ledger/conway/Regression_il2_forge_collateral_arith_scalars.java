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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * IL2: CN85 (exact collateral coin sum), CN100 (unsigned owner/member stake in rewards), CN106
 * (Word32/Word16 pparams scalars). CN97 lives in {@link StrictBlockVectorCheckTest}; CN98 in
 * {@code Regression_il2_cn98_sub_level_collateral}.
 */
final class Regression_il2_forge_collateral_arith_scalars {

  // ── CN85 ────────────────────────────────────────────────────────────────────────────────────

  @Test
  void cn85_collateralSumIsExactAboveTwoToTheSixtyThree() {
    BigInteger big = BigInteger.ONE.shiftLeft(63).subtract(BigInteger.ONE); // 2^63 - 1
    BigInteger sum = ExactCoinArithmetic.add(BigInteger.ZERO, Long.MAX_VALUE, "c"); // +
    sum = ExactCoinArithmetic.add(sum, Long.MAX_VALUE, "c"); // regression: used to throw
    assertEquals(big.shiftLeft(1), sum);
    // a coin held as raw uint64 bits (>= 2^63 reads negative) is its unsigned magnitude
    assertEquals(
        BigInteger.ONE.shiftLeft(63),
        ExactCoinArithmetic.add(BigInteger.ZERO, Long.MIN_VALUE, "c"));
  }

  @Test
  void cn85_ordinarySumsAreUnchanged() {
    assertEquals(
        BigInteger.valueOf(7),
        ExactCoinArithmetic.add(ExactCoinArithmetic.add(BigInteger.ZERO, 3, "c"), 4, "c"));
    assertEquals(BigInteger.ZERO, ExactCoinArithmetic.add(BigInteger.ZERO, 0, "c")); // -
  }

  // ── CN100 ───────────────────────────────────────────────────────────────────────────────────

  @Test
  void cn100_ownerStakeAboveTwoToTheSixtyThreeMeetsASmallPledge() {
    BigInteger pot = BigInteger.valueOf(1000);
    // owner stake 2^63 (raw bits = Long.MIN_VALUE) meets pledge 1: the full pot is paid
    assertEquals(pot, Rewards.poolPotExact(1, Long.MIN_VALUE, Ratio.ONE, pot)); // regression
    assertEquals(pot, Rewards.poolPotExact(1, 5, Ratio.ONE, pot)); // + unchanged
  }

  @Test
  void cn100_pledgeAboveOwnerStakeStillPaysNothing() {
    BigInteger pot = BigInteger.valueOf(1000);
    assertEquals(BigInteger.ZERO, Rewards.poolPotExact(10, 5, Ratio.ONE, pot)); // -
    // pledge 2^63 vs owner stake 1: unmet
    assertEquals(BigInteger.ZERO, Rewards.poolPotExact(Long.MIN_VALUE, 1, Ratio.ONE, pot));
  }

  @Test
  void cn100_memberStakeAboveTwoToTheSixtyThreeEarnsItsRate() {
    // rate 1/4 per lovelace; member stake 2^63 earns 2^61
    assertEquals(1L << 61, Rewards.memberRewardFromRate(Ratio.of(1, 4), Long.MIN_VALUE));
    assertEquals(2L, Rewards.memberRewardFromRate(Ratio.of(1, 4), 8)); // +
    assertEquals(0L, Rewards.memberRewardFromRate(Ratio.of(1, 4), 0)); // -
  }

  @Test
  void cn100_poolStakeAboveTwoToTheSixtyThreeYieldsAMemberRate() {
    Ratio rate =
        Rewards.memberRewardRateExact(
            BigInteger.valueOf(1000), 0, Ratio.ZERO, Long.MIN_VALUE, 1L << 40);
    assertEquals(new Ratio(BigInteger.valueOf(1000), BigInteger.ONE.shiftLeft(63)), rate);
    assertEquals(
        Ratio.ZERO,
        Rewards.memberRewardRateExact(BigInteger.valueOf(1000), 0, Ratio.ZERO, 0, 1L << 40)); // -
  }

  // ── CN106 ───────────────────────────────────────────────────────────────────────────────────

  private static byte[] pparamsWith(int index, long value) {
    CborWriter w = new CborWriter().writeArrayHeader(30);
    for (int i = 0; i < 30; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(11).writeUInt(0);
      } else {
        w.writeUInt(i == index ? value : i);
      }
    }
    return w.toByteArray();
  }

  @Test
  void cn106_word32AndWord16BoundsAreAcceptedAtTheirMaximum() {
    assertEquals(
        0xFFFF_FFFFL,
        PParamsScalars.decode(pparamsWith(2, 0xFFFF_FFFFL)).scalars().get("maxBlockBodySize")); // +
    assertEquals(
        0xFFFFL, PParamsScalars.decode(pparamsWith(4, 0xFFFFL)).scalars().get("maxBlockHeaderSize"));
    assertEquals(
        0xFFFFL, PParamsScalars.decode(pparamsWith(21, 0xFFFFL)).scalars().get("maxCollateralInputs"));
  }

  @Test
  void cn106_valuesPastTheirTypeAreRefused() {
    for (int index : new int[] {2, 3, 19, 25}) {
      assertThrows(
          CborException.class,
          () -> PParamsScalars.decode(pparamsWith(index, 0x1_0000_0000L)),
          "Word32 index " + index);
    }
    for (int index : new int[] {4, 20, 21, 24}) {
      assertThrows(
          CborException.class,
          () -> PParamsScalars.decode(pparamsWith(index, 0x1_0000L)),
          "Word16 index " + index);
    }
  }
}
