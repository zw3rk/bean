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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.math.BigInteger;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>A5</b>): the two terms of a pre-Conway ratio ({@code a0}, {@code rho},
 * {@code tau}, {@code d}; update keys 9 to 12) were read as unsigned integers, so an update whose
 * ratio is written with two negative terms, or with bignum terms, did not decode and the block
 * carrying it was not folded.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}. Below decoder version 12 a bounded ratio
 * is {@code Plain.decodeRationalWithTag} followed by {@code boundRational} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:396-403}, selected at {@code :417-428};
 * a pre-Conway update is read at the era's version, 2 to 7):
 *
 * <ul>
 *   <li>each term is {@code decodeInteger} ({@code
 *       libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}): an unsigned or a
 *       negative integer, or a bignum, the one-byte tag head {@code c2} / {@code c3} over a
 *       definite byte string (cborg 0.2.10.0 {@code Codec/CBOR/Read.hs:1758-1851, :2667-2700});
 *   <li>the value is {@code n % d}, reduced and with the sign on the numerator ({@code
 *       Plain.hs:166}), so {@code (-1) % (-2)} is {@code 1 % 2};
 *   <li>both reduced terms are within {@code Word64} ({@code fromRationalBoundedRatio}, {@code
 *       BaseTypes.hs:349-361}), which refuses a negative ratio.
 * </ul>
 *
 * The same at {@code cardano-ledger-conway-1.22.1.0} ({@code BaseTypes.hs:380-393, :333-345},
 * {@code Plain.hs:159-168}).
 */
final class Regression_a5_preconway_ratio_integer_terms {

  private static final HexFormat HEX = HexFormat.of();

  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  private static ParamValue.Rational ratio(String updateHex, int key) {
    ParamsUpdate update = UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
    return (ParamValue.Rational) update.value(key).orElseThrow();
  }

  private static void assertRefused(String updateHex) {
    assertThrows(
        RuntimeException.class,
        () -> UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex)),
        updateHex);
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** {@code {10: 30([-1, -2])}}: rho is {@code (-1) % (-2) = 1 % 2}; the wire bytes are kept. */
  @Test
  void aPairOfNegativeTermsIsTheRatioOfItsTerms() {
    ParamValue.Rational rho = ratio("a10ad81e822021", 10);
    assertEquals(Ratio.of(1, 2), rho.ratio());
    assertArrayEquals(HEX.parseHex("d81e822021"), rho.raw());
  }

  /** {@code 0 % (-5)} is {@code 0 % 1}, the lower bound of every interval. */
  @Test
  void zeroOverANegativeDenominatorIsZero() {
    assertEquals(Ratio.ZERO, ratio("a10ad81e820024", 10).ratio());
  }

  /** {@code {10: 30([2(h'01'), 2(h'02')])}} and the negative bignum pair: both are 1/2. */
  @Test
  void bignumTermsAreIntegers() {
    assertEquals(Ratio.of(1, 2), ratio("a10ad81e82c24101c24102", 10).ratio());
    // 3(h'') = -1, 3(h'01') = -2
    assertEquals(Ratio.of(1, 2), ratio("a10ad81e82c340c34101", 10).ratio());
    // 2^65 over 2^66: neither term fits Word64, the reduced ratio 1/2 does
    assertEquals(
        Ratio.of(1, 2),
        ratio("a10ad81e82c249020000000000000000c249040000000000000000", 10).ratio());
  }

  /** A term from 2^63 is that unsigned value, not a negative number. */
  @Test
  void anUnsignedTermAboveInt63KeepsItsValue() {
    // {9: 30([2^64 - 1, 1])}: a0, a NonNegativeInterval, at its upper bound
    ParamValue.Rational a0 = ratio("a109d81e821bffffffffffffffff01", 9);
    assertEquals(new Ratio(WORD64_MAX, BigInteger.ONE), a0.ratio());
  }

  /** The update reaches the fold: {@code fromTxBody} of a body carrying the negative pair. */
  @Test
  void theBodyCarryingTheNegativePairDecodes() {
    // {6: [{h'aa…' (28 bytes): {10: 30([-1, -2])}}, 5]}
    String key = "aa".repeat(28);
    byte[] body = HEX.parseHex("a10682a1581c" + key + "a10ad81e82202105");
    Update update = UpdateProposals.fromTxBody(body).orElseThrow();
    assertEquals(5L, update.targetEpoch());
    ParamValue.Rational rho =
        (ParamValue.Rational) update.byGenesisKey().get(key).value(10).orElseThrow();
    assertEquals(Ratio.of(1, 2), rho.ratio());
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** The plain unsigned pair decodes as before. */
  @Test
  void theUnsignedPairStillDecodes() {
    ParamValue.Rational rho = ratio("a10ad81e820102", 10);
    assertEquals(Ratio.of(1, 2), rho.ratio());
    assertArrayEquals(HEX.parseHex("d81e820102"), rho.raw());
    assertEquals(Ratio.of(3, 10), ratio("a109d81e82030a", 9).ratio());
  }

  /** A negative ratio is below every interval: {@code -1/2} in either spelling stays refused. */
  @Test
  void aNegativeRatioStaysRefused() {
    assertRefused("a10ad81e822002"); // 30([-1, 2])
    assertRefused("a10ad81e820121"); // 30([1, -2])
    assertRefused("a10ad81e82c34002"); // 30([3(h''), 2]) = -1/2
  }

  /** A reduced term above {@code maxBound Word64} is refused, for a0 as for the unit intervals. */
  @Test
  void aReducedTermOutsideWord64StaysRefused() {
    assertRefused("a109d81e82c24901000000000000000001"); // a0 = 2^64 / 1
    assertRefused("a10ad81e8201c249010000000000000000"); // rho = 1 / 2^64
  }

  /** What cborg's {@code decodeInteger} does not read as an integer is still refused. */
  @Test
  void aTermThatIsNotAnIntegerStaysRefused() {
    assertRefused("a10ad81e82c25f4101ff02"); // bignum over a chunked byte string
    assertRefused("a10ad81e82d802410102"); // the two-byte tag head d8 02
    assertRefused("a10ad81e82c20102"); // 30([2(1), 2]): tag 2 over an integer
    assertRefused("a10ad81e82c1410102"); // 30([1(h'01'), 2]): another tag
    assertRefused("a10ad81e82410102"); // 30([h'01', 2]): a bare byte string
    assertRefused("a10ad81e820100"); // 30([1, 0]): denominator zero
  }
}
