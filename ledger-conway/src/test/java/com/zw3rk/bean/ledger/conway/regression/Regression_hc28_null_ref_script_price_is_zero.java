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

import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * HC28: a parameter set without {@code minFeeRefScriptCostPerByte} (key 33 — a hand- or tool-built
 * set; genesis and snapshot loads always pass {@code Ratio.ZERO}) priced reference-script bytes by
 * multiplying with {@code null}, so the exact min-fee path threw. It now prices them at zero, as an
 * absent execution price already does ({@code txScriptFeeExact}).
 *
 * <p>(-) Before the fix every call below threw {@link NullPointerException}. (+) A real price still
 * charges the tiered surcharge.
 */
final class Regression_hc28_null_ref_script_price_is_zero {

  private static ProtocolParams params(Ratio refScriptPrice) {
    return new ProtocolParams(44, 155_381, 0, 0, 16_384, 4_310, refScriptPrice);
  }

  @Test
  void absentPriceChargesNoSurcharge() {
    // (-) 30 000 bytes of reference scripts at an absent price: the tier-free min fee.
    BigInteger tierFree = BigInteger.valueOf(44L * 300 + 155_381);
    assertEquals(tierFree, params(null).minFeeExact(300, 30_000, BigInteger.ZERO, BigInteger.ZERO));
    assertEquals(BigInteger.ZERO, ProtocolParams.tierRefScriptFeeExact(null, 30_000));
  }

  @Test
  void absentPriceWithoutReferenceScriptsIsTheBaseFee() {
    // (-) the exact path is taken for a null price even with no reference scripts.
    assertEquals(
        BigInteger.valueOf(44L * 300 + 155_381),
        params(null).minFeeExact(300, 0, BigInteger.ZERO, BigInteger.ZERO));
  }

  @Test
  void aRealPriceStillCharges() {
    // (+) control: 15 lovelace/byte over 1 000 bytes (inside the first 25 KiB tier) = 15 000.
    assertEquals(
        BigInteger.valueOf(44L * 300 + 155_381 + 15_000),
        params(Ratio.ofLong(15)).minFeeExact(300, 1_000, BigInteger.ZERO, BigInteger.ZERO));
  }
}
