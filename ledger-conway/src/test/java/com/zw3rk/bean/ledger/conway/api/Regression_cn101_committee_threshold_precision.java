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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Ratio;
import org.junit.jupiter.api.Test;

/**
 * CN101: the conway-genesis committee threshold given as a bare JSON number is read as the
 * reference's {@code UnitInterval} reader does ({@code fromScientificBoundedRatioWord64},
 * {@code BaseTypes.hs:452}): a decimal with more than 19 places is "too precise" and refuses the
 * genesis, instead of seeding a ratio over an unbounded power of ten.
 */
final class Regression_cn101_committee_threshold_precision {

  private static String genesis(String threshold) {
    return """
        { "committee": {
            "members": { "keyHash-73737373737373737373737373737373737373737373737373737373": 20 },
            "threshold": %s } }
        """
        .formatted(threshold);
  }

  private static Ratio threshold(String json) {
    return LedgerAccountingGenesisSeed.conwayGovernance(genesis(json)).committeeThreshold();
  }

  @Test
  void tooPreciseBareDecimalIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> threshold("1e-20")); // regression
    assertThrows(IllegalArgumentException.class, () -> threshold("0.00000000000000000001"));
  }

  @Test
  void nineteenPlacesAndOrdinaryThresholdsAreAccepted() {
    assertEquals(Ratio.of(1, 2), threshold("0.5")); // +
    assertEquals(Ratio.of(2, 3), threshold("{ \"numerator\": 2, \"denominator\": 3 }"));
    assertEquals(Ratio.of(1, 1), threshold("1"));
    assertEquals(Ratio.of(51, 100), threshold("0.51"));
    assertEquals(
        new Ratio(java.math.BigInteger.ONE, java.math.BigInteger.TEN.pow(19)),
        threshold("0.0000000000000000001")); // 19 places: the widest the reference reads
  }
}
