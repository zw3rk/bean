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

import org.junit.jupiter.api.Test;

/**
 * Conway min-fee: the linear term plus the tiered reference-script surcharge (H-11). Values are
 * computed by hand from cardano-ledger's {@code tierRefScriptFee} (multiplier 6/5, stride 25600,
 * the running price and accumulator kept exact and floored once at the very end).
 */
final class ProtocolParamsTest {

  // mainnet/preview value: minFeeRefScriptCostPerByte = 15 lovelace/byte.
  private static final Ratio FIFTEEN = Ratio.of(15, 1);

  @Test
  void tierWithinTheFirstStrideIsLinearInBaseFee() {
    assertEquals(0, ProtocolParams.tierRefScriptFee(FIFTEEN, 0));
    assertEquals(15, ProtocolParams.tierRefScriptFee(FIFTEEN, 1));
    assertEquals(1500, ProtocolParams.tierRefScriptFee(FIFTEEN, 100));
    // the last byte before the first stride boundary (25600) is still at the base price
    assertEquals(25599L * 15, ProtocolParams.tierRefScriptFee(FIFTEEN, 25599));
  }

  @Test
  void strideBoundariesGrowThePricePerByteByTheMultiplier() {
    // exactly one full stride: 25600 bytes at 15 = 384000; nothing spills into the next tier
    assertEquals(384000, ProtocolParams.tierRefScriptFee(FIFTEEN, 25600));
    // one byte into the second tier is charged at 15 * 6/5 = 18
    assertEquals(384000 + 18, ProtocolParams.tierRefScriptFee(FIFTEEN, 25601));
    // two full strides: 25600*15 + 25600*18 = 384000 + 460800 = 844800
    assertEquals(844800, ProtocolParams.tierRefScriptFee(FIFTEEN, 51200));
    // one byte into the third tier adds floor(1 * 15*(6/5)^2) = floor(21.6) = 21
    assertEquals(844800 + 21, ProtocolParams.tierRefScriptFee(FIFTEEN, 51201));
  }

  @Test
  void floorIsAppliedOnceOverTheExactRationalSum() {
    // A fractional base fee exercises the rational accumulator: the floor is taken once over the
    // whole sum, never per tier — matching cardano-ledger (a per-tier floor would diverge).
    Ratio half = Ratio.of(1, 2);
    assertEquals(1, ProtocolParams.tierRefScriptFee(half, 3)); // floor(3 * 1/2) = floor(1.5)
    // tier1 = 25600*1/2 = 12800 (exact); +1 byte at 1/2*6/5 = 3/5 -> floor(12800.6) = 12800
    assertEquals(12800, ProtocolParams.tierRefScriptFee(half, 25601));
    // tier1 12800 + tier2 25600*3/5 = 15360 -> 28160; +1 byte at 3/5*6/5 = 18/25 -> floor(28160.72)
    assertEquals(28160, ProtocolParams.tierRefScriptFee(half, 51201));
  }

  @Test
  void minFeeAddsTheSurchargeToTheLinearTerm() {
    ProtocolParams pp = new ProtocolParams(44, 155381, 0, 0, 0, 0, FIFTEEN);
    long linear = 1000L * 44 + 155381; // 199381
    assertEquals(linear, pp.minFee(1000)); // no reference scripts -> linear term only
    assertEquals(linear + 500L * 15, pp.minFee(1000, 500)); // 500 ref-script bytes, within tier 1
  }

  @Test
  void zeroCostPerByteMeansNoSurcharge() {
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO);
    assertEquals(0, pp.minFee(123, 999_999));
  }

  @Test
  void unsignedHighBitFeeCoefficientsRemainNonNegativeInMinFeeExact() {
    long twoPow63 = Long.MIN_VALUE; // 0x8000_0000_0000_0000 as unsigned Word64
    ProtocolParams pp = new ProtocolParams(twoPow63, twoPow63, 0, 0, 0, 0, Ratio.ZERO);
    java.math.BigInteger expectedTwoPow63 = java.math.BigInteger.ONE.shiftLeft(63);
    java.math.BigInteger exact =
        pp.minFeeExact(2L, 0L, java.math.BigInteger.ZERO, java.math.BigInteger.ZERO);
    assertEquals(expectedTwoPow63.multiply(java.math.BigInteger.valueOf(3)), exact);
  }
}
