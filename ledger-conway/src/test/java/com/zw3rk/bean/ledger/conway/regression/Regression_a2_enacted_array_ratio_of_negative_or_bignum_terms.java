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
import com.zw3rk.bean.ledger.conway.EnactedParamUpdate;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * A2: a ratio the ledger accepted as a pair of negative terms, or of bignums, is read as the same
 * value from the served protocol-parameter array an enacted update is copied into.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}). The pool pledge influence is a {@code
 * NonNegativeInterval}, the expansion rate and the treasury growth rate are {@code UnitInterval}s
 * ({@code eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:664-668}), the two prices and the
 * reference script cost are {@code NonNegativeInterval}s ({@code :678, :708}); each is a {@code
 * BoundedRatio b Word64} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:295,
 * :469-470, :544-545}). Below decoder version 12 its decoder is {@code Plain.decodeRationalWithTag}
 * then {@code boundRational} ({@code BaseTypes.hs:396-403, :419-428}): {@code assertTag 30}, a list
 * in either length form of exactly two {@code decodeInteger} terms, a non-zero denominator, and the
 * value {@code n % d} ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/
 * Plain.hs:159-168}). {@code %} reduces and puts the sign on the numerator, so {@code 30([-1, -2])}
 * and the bignum pair {@code 30([2(h'01'), 2(h'02')])} are both {@code 1 % 2}; {@code
 * boundRational} keeps a value whose reduced terms are within {@code Word64} and which lies in the
 * interval of its type ({@code fromRationalBoundedRatio}, {@code BaseTypes.hs:349-361}; {@code
 * :366-379}; {@code [0, 1]} at {@code :559-561}, {@code [0, maxBound]} at {@code :484-486}). The
 * ledger then applies the whole update ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:89-91}).
 *
 * <p>{@code cardano-ledger-conway-1.22.1.0} reads the same way at every decoder version ({@code
 * BaseTypes.hs:380-387, :389-393, :333-345}; {@code Plain.hs:159-168}; {@code Enact.hs:89-91}). The
 * pin differs only from decoder version 12, where it reads each written term as a {@code Word64}
 * ({@code BaseTypes.hs:419-428}; {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-272}), a subset of
 * what is read here.
 *
 * <p>bean copies an enacted update's value into the served array byte for byte ({@code
 * Enact.applyParameterChange}), so that array holds the spelling the proposal used. Inputs are
 * hand-built CBOR.
 */
final class Regression_a2_enacted_array_ratio_of_negative_or_bignum_terms {

  /** {@code 30([1, 2])}, the canonical spelling. */
  private static final String HALF = "d81e 82 01 02";

  /** {@code 30([-1, -2])}: {@code (-1) % (-2) = 1 % 2}. */
  private static final String HALF_OF_NEGATIVE_TERMS = "d81e 82 20 21";

  /** {@code 30([2(h'01'), 2(h'c8')])}: two positive bignums, {@code 1 % 200}. */
  private static final String ONE_IN_200_OF_BIGNUMS = "d81e 82 c24101 c241c8";

  /** {@code 30([3(h'00'), 3(h'03')])}: two negative bignums, {@code (-1) % (-4) = 1 % 4}. */
  private static final String QUARTER_OF_NEGATIVE_BIGNUMS = "d81e 82 c34100 c34103";

  private static final RewardParams SIGMAS_OWN =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(2, 10), Ratio.of(3, 10), 150);

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static LedgerPoint point(long slot) {
    byte[] h = new byte[32];
    h[0] = (byte) slot;
    return new LedgerPoint(slot, h);
  }

  /**
   * A served Conway protocol-parameter array of 31 fields whose ratio slots hold the given items: 9
   * the pool pledge influence, 10 the expansion rate, 11 the treasury growth rate, 16 the two
   * prices, 30 the reference script cost. {@code n_opt} (8) is 500; every other slot is a value of
   * its type.
   */
  private static byte[] served(String a0, String rho, String tau, String prices, String refCost) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      switch (i) {
        case 8 -> w.writeUInt(500);
        case 9 -> w.writeEncoded(hex(a0));
        case 10 -> w.writeEncoded(hex(rho));
        case 11 -> w.writeEncoded(hex(tau));
        case 12 -> w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // protocol version
        case 15 -> w.writeMapHeader(0); // cost models
        case 16 -> w.writeEncoded(hex(prices));
        case 17, 18 -> w.writeArrayHeader(2).writeUInt(1).writeUInt(2); // execution units
        case 30 -> w.writeEncoded(hex(refCost));
        default -> w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  private static byte[] servedRewardRatios(String a0, String rho, String tau) {
    return served(a0, rho, tau, "82" + HALF + HALF, HALF);
  }

  /**
   * The failing half, the reward ratios. Before the fix the array reader took major type 0 terms
   * only: the negative term and the bignum each failed the read, so the accounting fold could not
   * stage the enacted rates ({@code LedgerAccountingProvider}) and the enact sink kept the previous
   * ones ({@code LedgerStateTracker.stageEnactedRewardParams}).
   */
  @Test
  void theRewardRatiosOfAnEnactedArrayAreReadReduced() {
    RewardParams read =
        SnapshotLoader.rewardParamsFromArray(
            servedRewardRatios(
                HALF_OF_NEGATIVE_TERMS, ONE_IN_200_OF_BIGNUMS, QUARTER_OF_NEGATIVE_BIGNUMS));

    assertEquals(new RewardParams(Ratio.of(1, 200), Ratio.of(1, 4), Ratio.of(1, 2), 500), read);
  }

  /**
   * The failing half, the neighbouring ratios of the same array: the prices {@code [30([-1, -2]),
   * 30([2(h'03'), 2(h'03e8')])]} are {@code 1 % 2} and {@code 3 % 1000}, and the reference script
   * cost {@code 30([-15, -1])} is {@code 15 % 1}. The fields after them are still read in place.
   */
  @Test
  void thePricesAndTheReferenceScriptCostOfAnEnactedArrayAreReadReduced() {
    ProtocolParams read =
        SnapshotLoader.protocolParamsFromArray(
            served(
                HALF,
                HALF,
                HALF,
                "82" + HALF_OF_NEGATIVE_TERMS + "d81e 82 c24103 c24203e8",
                "d81e 82 2e 20"));

    assertEquals(Ratio.of(1, 2), read.priceMem());
    assertEquals(Ratio.of(3, 1000), read.priceSteps());
    assertEquals(Ratio.of(15, 1), read.minFeeRefScriptCostPerByte());
    assertEquals(1L, read.maxTxExUnitsMem(), "the field after the prices");
    assertEquals(27L, read.govActionDeposit(), "and one further on");
  }

  /**
   * The valid neighbours, read the same before and after: the canonical spelling and an unreduced
   * pair of unsigned terms ({@code 30([2, 4])}, {@code 30([5, 1000])}, {@code 30([25, 100])}).
   */
  @Test
  void aRatioOfUnsignedTermsIsReadAsBefore() {
    assertEquals(
        new RewardParams(Ratio.of(1, 2), Ratio.of(1, 2), Ratio.of(1, 2), 500),
        SnapshotLoader.rewardParamsFromArray(servedRewardRatios(HALF, HALF, HALF)));
    assertEquals(
        new RewardParams(Ratio.of(1, 200), Ratio.of(1, 4), Ratio.of(1, 2), 500),
        SnapshotLoader.rewardParamsFromArray(
            servedRewardRatios("d81e 82 02 04", "d81e 82 05 1903e8", "d81e 82 1819 1864")));
    ProtocolParams read =
        SnapshotLoader.protocolParamsFromArray(
            served(HALF, HALF, HALF, "82 d81e 82 190241 192710 d81e 82 02 04", "d81e 82 0f 01"));
    assertEquals(Ratio.of(577, 10_000), read.priceMem());
    assertEquals(Ratio.of(1, 2), read.priceSteps());
    assertEquals(Ratio.of(15, 1), read.minFeeRefScriptCostPerByte());
  }

  /**
   * The bounds that stay, refused before and after: a value below zero ({@code 30([-1, 2])}, which
   * {@code boundRational} refuses for every interval, {@code BaseTypes.hs:355}), a reduced term
   * past {@code maxBound :: Word64} ({@code 30([1, 2^64])}, the same line), a zero denominator
   * ({@code Plain.hs:165}) and a pair without tag 30 ({@code assertTag 30}, {@code Plain.hs:161,
   * :180-188}).
   */
  @Test
  void aRatioOutsideItsTypeStaysRefused() {
    for (String refused :
        List.of(
            "d81e 82 20 02", "d81e 82 01 c249010000000000000000", "d81e 82 01 00", "82 01 02")) {
      assertThrows(
          RuntimeException.class,
          () -> SnapshotLoader.rewardParamsFromArray(servedRewardRatios(HALF, refused, HALF)),
          refused);
    }
  }

  /**
   * The shape the decoder asserts, which the earlier array reader did not: it consumed any tag and
   * ignored the length of the list, so {@code 31([1, 2])} read as one half, and so did {@code
   * 30([1, 2, 3])} with its third term left for the next field. {@code Plain.decodeRationalWithTag}
   * fails on both ({@code assertTag 30}, {@code Plain.hs:161}; {@code DecoderErrorSizeMismatch
   * "Rational" 2}, {@code :167}), so neither is a value an enacted update or a ledger snapshot can
   * hold. Each is the last ratio the reader takes here, the treasury growth rate.
   */
  @Test
  void aRatioUnderAnotherTagOrOfThreeTermsIsRefused() {
    for (String refused : List.of("d81f 82 01 02", "d81e 83 01 02 03", "d81e 81 01")) {
      assertThrows(
          RuntimeException.class,
          () -> SnapshotLoader.rewardParamsFromArray(servedRewardRatios(HALF, HALF, refused)),
          refused);
    }
  }

  /**
   * The same update on σ's own path, which reads the update map and not the array. {@code {8: 300,
   * 9: 30([-1, -2]), 10: 30([2(h'01'), 2(h'c8')]), 11: 30([3(h'00'), 3(h'03')]), 29: 7}}: every
   * ratio is read reduced, and the keys beside them are read too.
   */
  @Test
  void theUpdateMapReaderReadsTheSameRatios() {
    assertEquals(
        new EnactedParamUpdate(
            OptionalLong.of(300),
            Optional.of(Ratio.of(1, 2)),
            Optional.of(Ratio.of(1, 200)),
            Optional.of(Ratio.of(1, 4)),
            OptionalLong.of(7)),
        EnactedParamUpdate.decode(update()));
  }

  /**
   * σ applies that update whole: the three rates are staged for the epoch it is enacted for and the
   * lifetime the same map sets is adopted ({@code Enact.hs:89-91} applies every field of the
   * update).
   */
  @Test
  void sigmaAppliesAnEnactedUpdateOfSuchRatiosWithTheKeysBesideThem() {
    LedgerState s = new LedgerState();
    s.seedRewardParams(SIGMAS_OWN);
    s.seedGovActionLifetime(100L);
    s.enableJournal(10);
    s.beginBlock(point(1));
    s.applyEnactedParameterUpdates(5, List.of(update()));
    s.commitBlock();

    assertEquals(
        Map.of(5L, new RewardParams(Ratio.of(1, 200), Ratio.of(1, 4), Ratio.of(1, 2), 300)),
        s.snapshot().stagedRewardParams());
    assertEquals(7L, s.govActionLifetime(), "the other key of the same update is applied");
  }

  /**
   * The rule set a stored update is read under. {@link PParamUpdateGrammar.Rules#STORED} takes the
   * terms of the Conway decoder ({@code decodeInteger}, {@code Plain.hs:162}), so nothing a verdict
   * accepted below decoder version 12 is refused when the update is read back: the pair of negative
   * terms and the pair of bignums read as under the Conway rules.
   */
  @Test
  void theStoredRulesTakeTheTermsOfTheConwayDecoder() {
    for (String half : List.of(HALF, HALF_OF_NEGATIVE_TERMS, "d81e 82 c24101 c24102")) {
      byte[] rho = hex("a1 0a" + half);
      assertEquals(
          List.of(BigInteger.ONE, BigInteger.TWO),
          ratioAt(rho, PParamUpdateGrammar.Rules.STORED),
          half);
      assertEquals(
          List.of(BigInteger.ONE, BigInteger.TWO),
          ratioAt(rho, PParamUpdateGrammar.Rules.CONWAY),
          half);
    }
  }

  private static byte[] update() {
    return hex(
        "a5 08 19012c"
            + " 09"
            + HALF_OF_NEGATIVE_TERMS
            + " 0a"
            + ONE_IN_200_OF_BIGNUMS
            + " 0b"
            + QUARTER_OF_NEGATIVE_BIGNUMS
            + " 181d 07");
  }

  /** The one ratio of {@code update}, as the typed reader reports it under {@code rules}. */
  private static List<BigInteger> ratioAt(byte[] update, PParamUpdateGrammar.Rules rules) {
    List<BigInteger> terms = new ArrayList<>();
    PParamUpdateGrammar.read(
        new CborReader(MemorySegment.ofArray(update)),
        rules,
        new PParamUpdateGrammar.Sink() {
          @Override
          public void ratio(long key, BigInteger numerator, BigInteger denominator) {
            terms.add(numerator);
            terms.add(denominator);
          }
        });
    return terms;
  }
}
