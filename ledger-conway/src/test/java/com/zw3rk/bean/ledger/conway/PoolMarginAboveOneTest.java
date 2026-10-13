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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.CONWAY;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.DIJKSTRA;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.segments;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.txOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.TailFieldFixtures.Case;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * C4: a pool margin is a value of the unit interval, so a margin above one fails the decode.
 *
 * <p>The margin is a {@code UnitInterval} ({@code sppMargin}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:459, :705} at cardano-ledger
 * {@code a8202cd7f3}), a {@code BoundedRatio} whose upper bound is one ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:559-561}, {@code maxBound = BoundedRatio
 * (1 % 1)}). Its decoder passes the rational through {@code boundRational} and fails on {@code
 * Nothing} ({@code BaseTypes.hs:396-403} below decoder version 12, {@code :419-428} from 12), and
 * {@code boundRational} is {@code Nothing} above the bound ({@code fromRatioBoundedRatio}, {@code
 * BaseTypes.hs:366-378}: {@code r > unboundRational upperBound}). The comparison is of the value,
 * so {@code 2/2} is one and is kept.
 *
 * <p>The relays' {@code cardano-ledger-conway-1.22.1.0} has the same rule: {@code StakePool.hs:426,
 * :558}, {@code BaseTypes.hs:524-526}, {@code :380-387}, {@code :350-362}.
 *
 * <p>The defect: both readers of the margin ({@code ConwayTx}, the verdict; {@code
 * StakeDelegationCerts}, the stake fold) kept any non-negative rational, so a registration with a
 * margin above one was decoded and its parameters stored.
 *
 * <p>Every input is hand-built from the rule's shape.
 */
final class PoolMarginAboveOneTest {

  /** {@code [3, operator, vrf, pledge, cost, margin, reward_account, owners, relays, nil]}. */
  private static Case registration(String name, String marginHex) {
    byte[] certificate =
        cat(
            hex("8a03"),
            h(28),
            h(32),
            hex("0000"),
            hex(marginHex),
            ConwayCborDatasetWrappers.rewardAccount(),
            hex("80"),
            hex("80"),
            hex("f6"));
    return new Case(name, "hand-built", TailFieldFixtures.cert(certificate), hex("a0"));
  }

  private static double wireMargin(Case c, int major) {
    return ConwayTx.decodeTransaction(txOf(c), major).body().certificates().certs().stream()
        .filter(Cert.PoolRegister.class::isInstance)
        .map(Cert.PoolRegister.class::cast)
        .findFirst()
        .orElseThrow()
        .margin();
  }

  private static Ratio foldMargin(Case c) {
    return StakeDelegationCerts.fromTxBody(c.body()).poolRegistrations().get(0).params().margin();
  }

  /** Whether a fetched block keeps the transaction decoded, so that the fold would apply it. */
  private static boolean decodedInABlock(Case c) {
    try {
      return ConwayBlockBody.decode(segments(c)).transactions().get(0).decoded();
    } catch (RuntimeException blockRefused) {
      return false;
    }
  }

  // ---- the defect: a margin above one -----------------------------------------------------------

  @Test
  @DisplayName("(-) C4: a pool margin above one is refused on the wire, in a block and in the fold")
  void aMarginAboveOneIsRefusedOnEveryPath() {
    String[][] aboveOne = {
      {"margin 30([2, 1])", "d81e82" + "02" + "01"},
      {"margin 30([3, 2])", "d81e82" + "03" + "02"},
      {"margin 30([2^64 - 1, 2^64 - 2])", "d81e82" + "1bffffffffffffffff" + "1bfffffffffffffffe"},
    };
    for (String[] entry : aboveOne) {
      Case c = registration(entry[0], entry[1]);
      assertThrows(RuntimeException.class, () -> wireMargin(c, CONWAY), entry[0] + " (wire, 11)");
      assertThrows(RuntimeException.class, () -> wireMargin(c, DIJKSTRA), entry[0] + " (wire, 12)");
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeBody(c.body(), false),
          entry[0] + " (the body re-read of the stake fold)");
      assertThrows(RuntimeException.class, () -> foldMargin(c), entry[0] + " (fold)");
      assertFalse(decodedInABlock(c), entry[0] + " (block)");
    }
  }

  @Test
  @DisplayName("(-) C4: bignum terms that reduce to a margin above one are refused")
  void aMarginOfBignumTermsAboveOneIsRefused() {
    // 2^65 / 2^64 is 2: both terms are above Word64, the reduced terms are not.
    String twoPow65 = "c249" + "02" + "00".repeat(8);
    String twoPow64 = "c249" + "01" + "00".repeat(8);
    Case c = registration("margin 30([2^65, 2^64])", "d81e82" + twoPow65 + twoPow64);
    assertThrows(RuntimeException.class, () -> wireMargin(c, CONWAY));
    assertThrows(RuntimeException.class, () -> foldMargin(c));
    assertFalse(decodedInABlock(c));
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  @Test
  @DisplayName("(+) a pool margin of zero, one half and exactly one still decodes")
  void aMarginInTheUnitIntervalStillDecodes() {
    Object[][] inside = {
      {"margin 30([0, 1])", "d81e82" + "00" + "01", Ratio.ZERO},
      {"margin 30([1, 2])", "d81e82" + "01" + "02", Ratio.of(1, 2)},
      {"margin 30([1, 1])", "d81e82" + "01" + "01", Ratio.ONE},
      {"margin 30([2, 2])", "d81e82" + "02" + "02", Ratio.ONE},
      {
        "margin 30([2^64 - 1, 2^64 - 1])",
        "d81e82" + "1bffffffffffffffff" + "1bffffffffffffffff",
        Ratio.ONE
      },
    };
    for (Object[] entry : inside) {
      String name = (String) entry[0];
      Ratio expected = (Ratio) entry[2];
      Case c = registration(name, (String) entry[1]);
      double asDouble = expected.numerator().doubleValue() / expected.denominator().doubleValue();
      assertEquals(asDouble, wireMargin(c, CONWAY), 0.0, name + " (wire, 11)");
      assertEquals(asDouble, wireMargin(c, DIJKSTRA), 0.0, name + " (wire, 12)");
      assertTrue(decodedInABlock(c), name + " (block)");
      assertEquals(expected, foldMargin(c), name + " (fold)");
    }
  }
}
