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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import java.math.BigInteger;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>A4</b>): the ratio of {@code rho}, {@code tau} and {@code d} of a
 * pre-Conway update (keys 10, 11 and 12) was read without the upper bound of its interval, so an
 * update naming a monetary expansion or a treasury cut above one was decoded, tallied and written
 * into the parameter array.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}. The three parameters are {@code
 * UnitInterval}s in every era that has them ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:119-123}, keys at {@code :444, :453,
 * :462}; {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:248-252}; {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:112-114}). Below decoder version 12 a
 * bounded ratio is {@code Plain.decodeRationalWithTag} followed by {@code boundRational}, and a
 * ratio that is not bound fails the decode ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:386-403}, selected at {@code :417-428}).
 * {@code boundRational} keeps a ratio whose reduced terms are within {@code Word64} ({@code
 * fromRationalBoundedRatio}, {@code :349-361}) and whose value is within {@code [minBound,
 * maxBound]} of its interval ({@code fromRatioBoundedRatio}, {@code :366-379}); for a {@code
 * UnitInterval} that is {@code [0 % 1, 1 % 1]} ({@code :559-561}). So a ratio above one for key 10,
 * 11 or 12 fails the decode of the transaction.
 *
 * <p>{@code a0} (key 9) and the two prices of {@code ex_unit_prices} (key 19) are {@code
 * NonNegativeInterval}s ({@code Shelley/PParams.hs:117}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:172-175}), whose upper bound is
 * {@code maxBound :: Word64} over one ({@code BaseTypes.hs:484-486}): they may exceed one.
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code Shelley/PParams.hs:116-122, :430,
 * :438, :446}, {@code Alonzo/PParams.hs:250-254}, {@code Babbage/PParams.hs:111-113}; {@code
 * BaseTypes.hs:370-393, :333-345, :350-363, :524-526, :449-451}.
 */
final class Regression_a4_preconway_unit_interval_upper_bound {

  private static final HexFormat HEX = HexFormat.of();

  private static ParamsUpdate decode(String updateHex) {
    return UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
  }

  private static ParamValue.Rational ratio(String updateHex, int key) {
    return (ParamValue.Rational) decode(updateHex).value(key).orElseThrow();
  }

  /** Refused, and for the bound: not for a vector that is malformed in some other way. */
  private static void assertAboveOneRefused(String updateHex) {
    CborException refusal = assertThrows(CborException.class, () -> decode(updateHex), updateHex);
    assertTrue(
        refusal.getMessage().contains("unit interval"), updateHex + ": " + refusal.getMessage());
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** {@code {10: 30([2, 1])}}, and the same ratio as {@code tau} and as {@code d}. */
  @Test
  void aUnitIntervalAboveOneIsRefused() {
    assertAboveOneRefused("a10ad81e820201"); // rho
    assertAboveOneRefused("a10bd81e820201"); // tau
    assertAboveOneRefused("a10cd81e820201"); // d
  }

  /** The bound is on the value: every spelling of a ratio above one is refused. */
  @Test
  void everySpellingOfARatioAboveOneIsRefused() {
    assertAboveOneRefused("a10ad81e820302"); // 3/2
    assertAboveOneRefused("a10ad81e820402"); // 4/2, which reduces to 2/1
    assertAboveOneRefused("a10ad81e822120"); // 30([-2, -1]) = 2/1
    assertAboveOneRefused("a10ad81e9f0201ff"); // 30([_ 2, 1])
    // 2(2^65) over 2(2^64): the reduced terms 2 and 1 are within Word64
    assertAboveOneRefused("a10ad81e82c249020000000000000000c249010000000000000000");
  }

  /** {@code (2^64 - 1) / (2^64 - 2)}: the least excess two {@code Word64} terms can spell. */
  @Test
  void aRatioJustAboveOneIsRefused() {
    assertAboveOneRefused("a10ad81e821bffffffffffffffff1bfffffffffffffffe");
  }

  /** The update is refused as a whole: the transaction body carrying it does not decode. */
  @Test
  void theBodyCarryingARatioAboveOneDoesNotDecode() {
    // {6: [{h'aa…' (28 bytes): {0: 44, 10: 30([2, 1])}}, 5]}
    byte[] body = HEX.parseHex("a10682a1581c" + "aa".repeat(28) + "a200182c0ad81e820201" + "05");
    CborException refusal =
        assertThrows(CborException.class, () -> UpdateProposals.fromTxBody(body));
    assertTrue(refusal.getMessage().contains("unit interval"), refusal.getMessage());
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** One is inside the interval, in lowest terms or not; the wire bytes are kept. */
  @Test
  void oneStillDecodes() {
    ParamValue.Rational rho = ratio("a10ad81e820101", 10);
    assertEquals(Ratio.ONE, rho.ratio());
    assertArrayEquals(HEX.parseHex("d81e820101"), rho.raw());

    ParamValue.Rational tau = ratio("a10bd81e820505", 11); // 5/5
    assertEquals(Ratio.ONE, tau.ratio());
    assertArrayEquals(HEX.parseHex("d81e820505"), tau.raw());

    assertEquals(Ratio.ONE, ratio("a10cd81e820101", 12).ratio()); // d = 1, as at the Shelley start
  }

  /** The ratios below one decode as before, down to zero and up to the last one below one. */
  @Test
  void theRatiosWithinTheUnitIntervalStillDecode() {
    assertEquals(Ratio.ZERO, ratio("a10cd81e820001", 12).ratio());
    assertEquals(Ratio.of(1, 3), ratio("a10ad81e820103", 10).ratio());
    assertEquals(Ratio.of(1, 5), ratio("a10bd81e820105", 11).ratio());
    // (2^64 - 2) / (2^64 - 1)
    BigInteger word64Max = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    assertEquals(
        new Ratio(word64Max.subtract(BigInteger.ONE), word64Max),
        ratio("a10ad81e821bfffffffffffffffe1bffffffffffffffff", 10).ratio());
  }

  /**
   * A reducible bignum term of a ratio within the interval decodes (defect <b>L3</b>, closed by the
   * integer terms of A5): {@code {10: 30([2, 2(2^64)])}} is {@code 1 / 2^63}.
   */
  @Test
  void aReducibleBignumRatioWithinTheUnitIntervalStillDecodes() {
    ParamValue.Rational rho = ratio("a10ad81e8202c249010000000000000000", 10);
    assertEquals(new Ratio(BigInteger.ONE, BigInteger.ONE.shiftLeft(63)), rho.ratio());
    assertArrayEquals(HEX.parseHex("d81e8202c249010000000000000000"), rho.raw());
  }

  /** {@code a0} (key 9) is a {@code NonNegativeInterval}: it may exceed one, as before. */
  @Test
  void thePledgeInfluenceAboveOneStillDecodes() {
    assertEquals(Ratio.of(2, 1), ratio("a109d81e820201", 9).ratio());
    assertEquals(Ratio.of(5, 2), ratio("a109d81e820502", 9).ratio());
  }

  /** The prices of {@code ex_unit_prices} (key 19) are {@code NonNegativeInterval}s too. */
  @Test
  void aPriceAboveOneStillDecodes() {
    // {19: [30([2, 1]), 30([3, 1])]}
    ParamsUpdate update = decode("a11382d81e820201d81e820301");
    assertInstanceOf(ParamValue.Structured.class, update.value(19).orElseThrow());
    assertArrayEquals(HEX.parseHex("82d81e820201d81e820301"), update.value(19).orElseThrow().raw());
  }
}
