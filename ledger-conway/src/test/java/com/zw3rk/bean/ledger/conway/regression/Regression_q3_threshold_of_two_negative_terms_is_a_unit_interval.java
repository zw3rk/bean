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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.RatifyThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.VotingThresholdsView;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Q3: a voting threshold written with two negative terms is the unit interval of its reduced value,
 * and the reader of the served parameters reads it as that value.
 *
 * <p>The rule. A threshold is a {@code UnitInterval}, a {@code BoundedRatio}. Below decoder version
 * 12 it is read by {@code Plain.decodeRationalWithTag} and then {@code boundRational}
 * (cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:396-403}, selected at {@code :417-428}).
 * The terms are {@code decodeInteger} and the value is {@code n % d} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}); {@code %} reduces and
 * puts the sign on the numerator, so {@code 30([-1, -2])} is {@code 1 % 2}. {@code boundRational}
 * then checks the <em>reduced</em> terms against {@code Word64} ({@code fromRationalBoundedRatio},
 * {@code BaseTypes.hs:349-361}) and the value against the bounds of the type ({@code :366-379}).
 * {@code cardano-ledger-conway-1.22.1.0}, the relays' revision, has the same text ({@code
 * BaseTypes.hs:380-387, :333-345, :350-363}; {@code Plain.hs} is the same file). The two revisions
 * differ only from decoder version 12, where the pin reads {@code Word64} terms ({@code
 * BaseTypes.hs:419-428}) and the release has no such branch ({@code :391-393}).
 *
 * <p>The path. The transaction gate ({@link PParamUpdateGrammar}) takes such an update below
 * version 12, the proposal keeps the bytes of its update, {@link Enact#applyParameterChange} writes
 * the bytes of a threshold group into slot 22 or 23 of the served array, and {@link
 * RatifyThresholds#decode} reads that slot for the next proposal it judges. That reader refused a
 * negative term, whatever the value.
 */
final class Regression_q3_threshold_of_two_negative_terms_is_a_unit_interval {

  private static final HexFormat HEX = HexFormat.of();

  private static final Ratio HALF = Ratio.of(1, 2);

  /** {@code #6.30([1, 2])}. */
  private static final String ONE_OVER_TWO = "d81e82" + "01" + "02";

  /** {@code #6.30([1, 4])}. */
  private static final String ONE_OVER_FOUR = "d81e82" + "01" + "04";

  /** {@code #6.30([-1, -2])}: {@code (-1) % (-2)} is {@code 1 % 2}. */
  private static final String MINUS_ONE_OVER_MINUS_TWO = "d81e82" + "20" + "21";

  /** The same pair as bignums: {@code 0xC3} over the bytes of {@code n} is {@code -1 - n}. */
  private static final String MINUS_ONE_OVER_MINUS_TWO_AS_BIGNUMS = "d81e82" + "c340" + "c34101";

  /**
   * {@code #6.30([1, 2])} with both terms as bignums ({@code 0xC2} over the bytes of {@code n}).
   */
  private static final String ONE_OVER_TWO_AS_BIGNUMS = "d81e82" + "c24101" + "c24102";

  /** A group of {@code k} thresholds, each the given item, as a definite array. */
  private static String group(int k, String threshold) {
    return (k == 5 ? "85" : "8a") + threshold.repeat(k);
  }

  /**
   * A 31-field Conway parameters array at protocol 10.0 with the given groups in slot 22 ({@code
   * pool_voting_thresholds}) and slot 23 ({@code drep_voting_thresholds}); every other field {@code
   * i} is the unsigned integer {@code i}.
   */
  private static byte[] pparams(String poolGroup, String dRepGroup) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // protocol_version
      } else if (i == 22) {
        w.writeEncoded(HEX.parseHex(poolGroup));
      } else if (i == 23) {
        w.writeEncoded(HEX.parseHex(dRepGroup));
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  private static PoolVotingThresholds pool(Ratio t) {
    return new PoolVotingThresholds(t, t, t, t, t);
  }

  private static DRepVotingThresholds dRep(Ratio t) {
    return new DRepVotingThresholds(t, t, t, t, t, t, t, t, t, t);
  }

  /** The defect: every pool and DRep threshold spelled {@code 30([-1, -2])} is one half. */
  @Test
  void aThresholdOfTwoNegativeTermsIsItsReducedValue() {
    VotingThresholdsView read =
        RatifyThresholds.decode(
            pparams(group(5, MINUS_ONE_OVER_MINUS_TWO), group(10, MINUS_ONE_OVER_MINUS_TWO)));

    assertEquals(pool(HALF), read.pool());
    assertEquals(dRep(HALF), read.dRep());
  }

  /** The same value with bignum terms: {@code decodeInteger} reads a bignum of either sign. */
  @Test
  void aThresholdOfTwoNegativeBignumTermsIsItsReducedValue() {
    VotingThresholdsView read =
        RatifyThresholds.decode(
            pparams(
                group(5, MINUS_ONE_OVER_MINUS_TWO_AS_BIGNUMS),
                group(10, MINUS_ONE_OVER_MINUS_TWO_AS_BIGNUMS)));

    assertEquals(pool(HALF), read.pool());
    assertEquals(dRep(HALF), read.dRep());
  }

  /** {@code 0 % (-5)} is {@code 0 % 1}: the sign of the denominator alone refuses nothing. */
  @Test
  void zeroOverANegativeDenominatorIsZero() {
    String zeroOverMinusFive = "d81e82" + "00" + "24";

    VotingThresholdsView read =
        RatifyThresholds.decode(pparams(group(5, zeroOverMinusFive), group(10, ONE_OVER_TWO)));

    assertEquals(pool(Ratio.ZERO), read.pool());
    assertEquals(dRep(HALF), read.dRep());
  }

  /**
   * The bound is on the reduced terms: {@code (-1) % (-(2^64 - 1))} has the largest denominator a
   * {@code Word64} holds.
   */
  @Test
  void theReducedTermsOfANegativePairMayFillWord64() {
    String minusOneOverMinusMaxWord64 = "d81e82" + "20" + "3bfffffffffffffffe";

    VotingThresholdsView read =
        RatifyThresholds.decode(
            pparams(group(5, minusOneOverMinusMaxWord64), group(10, ONE_OVER_TWO)));

    assertEquals(
        pool(new Ratio(BigInteger.ONE, new BigInteger("18446744073709551615"))), read.pool());
  }

  /**
   * The path the bytes arrive on: the gate takes the update at the Conway decoder version, the
   * enactment writes the group into the served array, and the next read of that array returns the
   * enacted thresholds.
   */
  @Test
  void anEnactedUpdateWithSuchThresholdsIsReadAtTheNextProposal() {
    byte[] update =
        HEX.parseHex(
            "a2"
                + ("1819" + group(5, MINUS_ONE_OVER_MINUS_TWO)) // 25: pool_voting_thresholds
                + ("181a" + group(10, MINUS_ONE_OVER_MINUS_TWO))); // 26: drep_voting_thresholds
    PParamUpdateGrammar.read(
        new CborReader(MemorySegment.ofArray(update)),
        PParamUpdateGrammar.Rules.CONWAY,
        new PParamUpdateGrammar.Sink() {});

    byte[] enacted =
        Enact.applyParameterChange(
            pparams(group(5, ONE_OVER_FOUR), group(10, ONE_OVER_FOUR)), update);
    VotingThresholdsView read = RatifyThresholds.decode(enacted);

    assertEquals(pool(HALF), read.pool());
    assertEquals(dRep(HALF), read.dRep());
  }

  /** The valid neighbour: the usual spelling and the bignum spelling read as before. */
  @Test
  void theUsualSpellingsReadAsBefore() {
    for (String half : new String[] {ONE_OVER_TWO, ONE_OVER_TWO_AS_BIGNUMS}) {
      VotingThresholdsView read =
          RatifyThresholds.decode(pparams(group(5, half), group(10, ONE_OVER_FOUR)));

      assertEquals(pool(HALF), read.pool(), half);
      assertEquals(dRep(Ratio.of(1, 4)), read.dRep(), half);
    }
  }

  /**
   * A negative value stays refused: one negative term leaves the sign on the reduced numerator,
   * below {@code minBound :: Word64}.
   */
  @Test
  void aNegativeValueIsStillRefused() {
    String minusOneOverTwo = "d81e82" + "20" + "02";
    String oneOverMinusTwo = "d81e82" + "01" + "21";
    for (String negative : new String[] {minusOneOverTwo, oneOverMinusTwo}) {
      byte[] array = pparams(group(5, negative), group(10, ONE_OVER_TWO));

      assertThrows(RuntimeException.class, () -> RatifyThresholds.decode(array), negative);
    }
  }

  /** A zero denominator stays refused, whatever the sign of the numerator. */
  @Test
  void aZeroDenominatorIsStillRefused() {
    String oneOverZero = "d81e82" + "01" + "00";
    String minusOneOverZero = "d81e82" + "20" + "00";
    for (String undefined : new String[] {oneOverZero, minusOneOverZero}) {
      byte[] array = pparams(group(5, undefined), group(10, ONE_OVER_TWO));

      assertThrows(RuntimeException.class, () -> RatifyThresholds.decode(array), undefined);
    }
  }

  /**
   * A reduced term past {@code Word64} stays refused: {@code (-1) % (-(2^64))} reduces to a
   * denominator of {@code 2^64}.
   */
  @Test
  void aReducedTermPastWord64IsStillRefused() {
    String minusOneOverMinusTwoToThe64 = "d81e82" + "20" + "c348ffffffffffffffff";
    byte[] array = pparams(group(5, minusOneOverMinusTwoToThe64), group(10, ONE_OVER_TWO));

    assertThrows(RuntimeException.class, () -> RatifyThresholds.decode(array));
  }
}
