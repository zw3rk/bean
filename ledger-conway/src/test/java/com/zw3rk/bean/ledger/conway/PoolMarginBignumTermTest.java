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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.TailFieldFixtures.Case;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A pool margin whose terms are CBOR bignums is the rational the Haskell node reads (defect E5).
 *
 * <p>The margin is a {@code UnitInterval}, a {@code BoundedRatio b Word64}. All citations are
 * cardano-ledger at {@code a8202cd7f3}; the tag {@code cardano-ledger-conway-1.22.1.0} has the same
 * rule below decoder version 12.
 *
 * <ul>
 *   <li>Below decoder version 12 the decoder is {@code Plain.decodeRationalWithTag} ({@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:396-403} through {@code :428}),
 *       which reads each term with {@code decodeInteger} ({@code
 *       libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-167}). cborg's {@code
 *       decodeInteger} takes major type 0, major type 1 and a bignum: the one-byte head {@code
 *       0xC2} or {@code 0xC3} over a definite byte string ({@code Codec/CBOR/Read.hs:1757-1849,
 *       :1853-1885, :2667-2698} at cborg 0.2.10.0).
 *   <li>{@code boundRational} keeps the <em>reduced</em> fraction when both reduced terms fit
 *       {@code Word64} ({@code BaseTypes.hs:349-361}).
 *   <li>From decoder version 12 the terms are {@code Word64} ({@code decodeIntegralRational},
 *       {@code BaseTypes.hs:419-428}, {@code
 *       libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-272}); that
 *       tag has no such narrowing, so only the readers that declare version 12 keep it.
 * </ul>
 *
 * <p>Every input is hand-built from the rule's shape.
 */
final class PoolMarginBignumTermTest {

  /** {@code #6.30([#6.2(h'01'), #6.2(h'02')])}: one half, both terms as positive bignums. */
  private static final byte[] HALF_AS_BIGNUMS = hex("d81e82" + "c24101" + "c24102");

  /** {@code #6.30([1, 2])}: the same value with unsigned-integer terms. */
  private static final byte[] HALF_AS_UINTS = hex("d81e82" + "01" + "02");

  /** {@code [3, operator, vrf, pledge, cost, margin, reward_account, owners, relays, nil]}. */
  private static Case registration(String name, byte[] margin) {
    byte[] certificate =
        cat(
            hex("8a03"),
            h(28),
            h(32),
            hex("0000"),
            margin,
            ConwayCborDatasetWrappers.rewardAccount(),
            hex("80"),
            hex("80"),
            hex("f6"));
    return new Case(name, "hand-built", TailFieldFixtures.cert(certificate), hex("a0"));
  }

  private static CborReader reader(byte[] cbor) {
    return new CborReader(MemorySegment.ofArray(cbor));
  }

  /** A bignum of {@code 2^bits}: head {@code 0xC2}, then the big-endian magnitude. */
  private static byte[] bignumPowerOfTwo(int bits) {
    byte[] magnitude = BigInteger.ONE.shiftLeft(bits).toByteArray();
    int from = magnitude[0] == 0 ? 1 : 0; // drop the sign byte
    byte[] bytes = java.util.Arrays.copyOfRange(magnitude, from, magnitude.length);
    return cat(hex("c2"), ConwayCborDatasetWrappers.bstr(bytes));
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

  // ---- the defect: a bignum term below decoder version 12 ---------------------------------------

  @Test
  @DisplayName(
      "(-) E5: a pool margin of bignum terms is read on the wire, in a block and in the fold")
  void aBignumMarginIsOneHalfOnEveryConwayPath() {
    Case c = registration("margin 30([2(h'01'), 2(h'02')])", HALF_AS_BIGNUMS);

    assertEquals(Ratio.of(1, 2), ConwayCbor.readRational(reader(HALF_AS_BIGNUMS)));
    assertEquals(0.5, wireMargin(c, CONWAY), 0.0, "the mempool wire decoder at protocol major 11");
    assertEquals(
        0.5,
        ConwayTx.decodeBody(c.body(), false).certificates().certs().stream()
            .filter(Cert.PoolRegister.class::isInstance)
            .map(Cert.PoolRegister.class::cast)
            .findFirst()
            .orElseThrow()
            .margin(),
        0.0,
        "the body re-read of the stake fold");
    assertTrue(
        ConwayBlockBody.decode(segments(c)).transactions().get(0).decoded(),
        "a fetched block keeps the transaction decoded, so the fold applies its certificate");
    assertEquals(Ratio.of(1, 2), foldMargin(c), "the certificate the stake fold registers");
  }

  @Test
  @DisplayName("(-) E5: bignum terms above Word64 that reduce into Word64 are kept")
  void bignumTermsAreBoundedAfterReduction() {
    // 2^70 / 2^71 is 1/2: boundRational sees the reduced numerator and denominator.
    byte[] margin = cat(hex("d81e82"), bignumPowerOfTwo(70), bignumPowerOfTwo(71));
    Case c = registration("margin 30([2^70, 2^71])", margin);
    assertEquals(0.5, wireMargin(c, CONWAY), 0.0);
    assertEquals(Ratio.of(1, 2), foldMargin(c));
  }

  // ---- the valid neighbour and the refusals that must stay
  // ----------------------------------------

  @Test
  @DisplayName("(+) a margin of unsigned-integer terms decodes at both decoder versions")
  void aMarginOfUnsignedIntegerTermsStillDecodes() {
    Case c = registration("margin 30([1, 2])", HALF_AS_UINTS);
    assertEquals(0.5, wireMargin(c, CONWAY), 0.0);
    assertEquals(0.5, wireMargin(c, DIJKSTRA), 0.0);
    assertTrue(ConwayBlockBody.decode(segments(c)).transactions().get(0).decoded());
    assertEquals(Ratio.of(1, 2), foldMargin(c));
  }

  @Test
  @DisplayName("(+) at decoder version 12 a bignum term is still refused")
  void atDecoderVersionTwelveATermIsAWord64() {
    Case c = registration("margin 30([2(h'01'), 2(h'02')])", HALF_AS_BIGNUMS);
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeTransaction(txOf(c), DIJKSTRA));
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeBody(c.body(), false, ConwayTx.BodyLevel.TOP_LEVEL, 12));
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txOf(c)),
        "the era-unknown entry reads at decoder version 12");
  }

  @Test
  @DisplayName("(+) a bignum term the Haskell decoder refuses is still refused")
  void aTermOutsideDecodeIntegerOrTheBoundIsRefused() {
    String[][] refused = {
      {"a zero denominator as an empty bignum", "d81e82" + "01" + "c240"},
      {"a negative bignum numerator (-1)", "d81e82" + "c340" + "02"},
      {"the two-byte tag head d8 02 (cborg reads c2 only)", "d81e82" + "d8024101" + "02"},
      {"a bignum over an indefinite byte string", "d81e82" + "c25f4101ff" + "02"},
      {"a bignum tag over an unsigned integer", "d81e82" + "c201" + "02"},
    };
    for (String[] entry : refused) {
      Case c = registration(entry[0], hex(entry[1]));
      assertThrows(RuntimeException.class, () -> wireMargin(c, CONWAY), entry[0] + " (wire)");
      assertThrows(RuntimeException.class, () -> foldMargin(c), entry[0] + " (fold)");
      assertFalse(decodedInABlock(c), entry[0] + " (block)");
    }
  }

  /**
   * Whether a fetched block keeps the transaction decoded. A block whose body the part grammar
   * cannot split (an indefinite string where the decoder reads a definite one) is refused whole.
   */
  private static boolean decodedInABlock(Case c) {
    try {
      return ConwayBlockBody.decode(segments(c)).transactions().get(0).decoded();
    } catch (RuntimeException blockRefused) {
      return false;
    }
  }

  @Test
  @DisplayName("(+) a reduced denominator above Word64 is refused")
  void aReducedTermAboveWord64IsRefused() {
    // 1 / 2^64 does not reduce: the denominator is one above maxBound Word64.
    byte[] margin = cat(hex("d81e82" + "01"), bignumPowerOfTwo(64));
    Case c = registration("margin 30([1, 2^64])", margin);
    assertThrows(RuntimeException.class, () -> wireMargin(c, CONWAY));
    assertThrows(RuntimeException.class, () -> foldMargin(c));
    assertThrows(RuntimeException.class, () -> ConwayCbor.readRational(reader(margin)));
  }
}
