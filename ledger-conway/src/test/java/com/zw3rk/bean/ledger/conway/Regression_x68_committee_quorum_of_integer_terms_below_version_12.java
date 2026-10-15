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
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.txOf;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * X68: below decoder version 12 the terms of a committee quorum are any integers, and the value is
 * their reduced ratio.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}. The threshold of {@code UpdateCommittee}
 * is a {@code UnitInterval} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Governance/
 * Procedures.hs:897}, decoded at {@code :943} and {@code :969}), a {@code BoundedRatio UnitInterval
 * Word64} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:544-561}). Below decoder
 * version 12 its {@code DecCBOR} is {@code fromPlainDecoder fromCBOR} ({@code
 * BaseTypes.hs:417-428}), which is {@code Plain.decodeRationalWithTag} then {@code boundRational}
 * ({@code BaseTypes.hs:387-403}). {@code decodeRationalWithTag} reads both terms with {@code
 * decodeInteger} (major 0 or 1, or a bignum), fails on a zero denominator and builds {@code n % d},
 * which reduces and puts the sign on the numerator ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}). {@code
 * fromRationalBoundedRatio} then bounds the <em>reduced</em> terms to {@code [0, maxBound ::
 * Word64]} ({@code BaseTypes.hs:349-361}) and {@code fromRatioBoundedRatio} the value to {@code [0,
 * 1]} ({@code :366-379}). From decoder version 12 the decoder is {@code
 * decodeIntegralRational @Word64}: each term a {@code Word64} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-272}).
 *
 * <p>cardano-ledger-conway-1.22.1.0 has the same rule below version 12: {@code Procedures.hs:827,
 * :866}; {@code BaseTypes.hs:371-387} ({@code FromCBOR}), {@code :391-393} with the class default
 * {@code fromPlainDecoder fromCBOR} ({@code Decoding/DecCBOR.hs:93-97}), {@code :333-345}, {@code
 * :350-363}, {@code :509-526}; the same {@code Plain.hs:159-168}. Mainnet decodes at versions 9 to
 * 11, so a block with such a quorum is one the relays serve. Hand-built inputs.
 */
final class Regression_x68_committee_quorum_of_integer_terms_below_version_12 {

  private static final String RULE =
      "Plain.hs:159-168 (decodeInteger, n % d), BaseTypes.hs:349-379";

  /** A body with one proposal {@code [4, null, [], {}, quorum]}: no member removed, none added. */
  private static TailFieldFixtures.Case updateCommittee(String name, String quorumHex) {
    return new TailFieldFixtures.Case(
        name, RULE, proposal(cat(hex("8504f680a0"), hex(quorumHex)), GOOD_ANCHOR), hex("a0"));
  }

  /** One-transaction block segments, the transaction marked valid or {@code is_valid = false}. */
  private static List<byte[]> segments(TailFieldFixtures.Case c, boolean valid) {
    return List.of(
        cat(hex("81"), c.body()), cat(hex("81"), c.wits()), hex("a0"), hex(valid ? "80" : "8100"));
  }

  private static Governance.UnitInterval quorumOf(Transaction tx) {
    return ((Governance.GovAction.UpdateCommittee) tx.governanceProposals().get(0).action())
        .quorum();
  }

  private static void assertQuorum(
      long numerator, long denominator, Governance.UnitInterval quorum, String where) {
    assertEquals(BigInteger.valueOf(numerator), quorum.numerator(), where + ": numerator");
    assertEquals(BigInteger.valueOf(denominator), quorum.denominator(), where + ": denominator");
  }

  /**
   * The quorum decodes on the wire and in a block, the transaction valid or not, and every reader
   * holds the reduced pair {@code numerator/denominator}: the verdict, the block, the fold.
   */
  private static void assertDecodesAs(String name, String quorumHex, long num, long den) {
    TailFieldFixtures.Case c = updateCommittee(name, quorumHex);
    ConwayTx.DecodedTransaction wire =
        assertDoesNotThrow(
            () -> ConwayTx.decodeTransaction(txOf(c), CONWAY), name + " on the wire (Conway)");
    assertQuorum(num, den, quorumOf(wire.body()), name + " on the wire");
    for (boolean valid : new boolean[] {true, false}) {
      ConwayBlockBody block =
          assertDoesNotThrow(
              () -> ConwayBlockBody.decode(segments(c, valid)),
              name + " in a block, is_valid=" + valid);
      ConwayBlockBody.BlockTransaction tx = block.transactions().get(0);
      assertTrue(tx.decoded(), name + ": decoded in the block, is_valid=" + valid);
      assertEquals(valid, tx.valid(), name + ": the validity flag");
      assertQuorum(num, den, quorumOf(tx.tx()), name + " in a block, is_valid=" + valid);
    }
    Governance.GovAction.UpdateCommittee folded =
        (Governance.GovAction.UpdateCommittee)
            Governance.fromTxBody(c.body()).proposals().get(0).action();
    assertQuorum(num, den, folded.quorum(), name + " in the fold");
  }

  // ---- the defect: refused before, a value both trees decode ---------------------------------

  /** Probe cases b and c of X65-F2: bignum terms, reduced to 1/2. */
  @Test
  void aQuorumOfBignumTermsDecodesBelowVersion12() {
    assertDecodesAs(
        "30([big 2^64, big 2^65])", "d81e82c249010000000000000000c249020000000000000000", 1, 2);
    assertDecodesAs("30([big 1, big 2])", "d81e82c24101c24102", 1, 2);
    assertDecodesAs(
        "30([big 2^64, big 2^64])", "d81e82c249010000000000000000c249010000000000000000", 1, 1);
  }

  /** Probe case e of X65-F2: negative terms, the sign normalised onto the numerator. */
  @Test
  void aQuorumOfNegativeTermsDecodesBelowVersion12() {
    assertDecodesAs("30([-1, -2])", "d81e822021", 1, 2);
    assertDecodesAs("30([-2, -4])", "d81e822123", 1, 2);
    assertDecodesAs("30([big -1, big -2])", "d81e82c34100c34101", 1, 2);
    assertDecodesAs("30([0, -5])", "d81e820024", 0, 1);
  }

  /**
   * The value reaches a script as Haskell's reduced ratio: {@code transBoundedRational} of the
   * decoded {@code n % d} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:710}).
   */
  @Test
  void theScriptSeesTheReducedQuorum() {
    TailFieldFixtures.Case c = updateCommittee("30([-1, -2])", "d81e822021");
    Governance.UnitInterval quorum =
        quorumOf(assertDoesNotThrow(() -> ConwayTx.decodeTransaction(txOf(c), CONWAY)).body());
    assertArrayEquals(
        ScriptContextBuilder.committeeQuorum(
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.TWO)),
        ScriptContextBuilder.committeeQuorum(quorum));
  }

  /**
   * A proposal procedure set ({@code OSet}) holds a value once whatever the spelling of its quorum
   * terms ({@code Conway/TxBody.hs:248-253}, {@code OSet/Strict.hs:109-110} at {@code a8202cd7f3}):
   * the bignum and the negative spelling of 1/2 next to the plain one is a duplicate.
   */
  @Test
  void aQuorumSpelledWithOtherTermsIsTheSameProposal() {
    byte[] plain = proposalOf("d81e820102");
    for (String other : new String[] {"d81e82c24101c24102", "d81e822021"}) {
      TailFieldFixtures.Case c =
          new TailFieldFixtures.Case(
              "1/2 twice, spelled " + other,
              "OSet/Strict.hs:109-110",
              ConwayCborDatasetWrappers.bodyWith(20, cat(hex("82"), plain, proposalOf(other))),
              hex("a0"));
      TxFieldRefused wire =
          assertThrows(TxFieldRefused.class, () -> ConwayTx.decodeTransaction(txOf(c), CONWAY));
      assertTrue(wire.getMessage().contains("twice"), wire.getMessage());
      assertThrows(TxFieldRefused.class, () -> ConwayBlockBody.decode(segments(c, true)));
    }
  }

  private static byte[] proposalOf(String quorumHex) {
    return cat(
        hex("8400"),
        ConwayCborDatasetWrappers.rewardAccount(),
        cat(hex("8504f680a0"), hex(quorumHex)),
        GOOD_ANCHOR);
  }

  // ---- the valid neighbours: what stays as it was --------------------------------------------

  /** A pair of Word64 terms is held as written, as before (every consumer reduces it). */
  @Test
  void aQuorumOfWord64TermsKeepsItsWrittenPair() {
    assertDecodesAs("30([2, 4])", "d81e820204", 2, 4);
    assertDecodesAs("30([1, 2])", "d81e820102", 1, 2);
  }

  /**
   * From decoder version 12 the terms are {@code Word64} ({@code DecCBOR.hs:263-272}): a bignum or
   * a negative term is refused on a Dijkstra tip.
   */
  @Test
  void fromVersion12TheTermsAreWord64() {
    for (String quorum :
        new String[] {
          "d81e82c249010000000000000000c249020000000000000000",
          "d81e82c24101c24102",
          "d81e822021",
          "d81e82c34100c34101"
        }) {
      TailFieldFixtures.Case c = updateCommittee(quorum, quorum);
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeTransaction(txOf(c), DIJKSTRA),
          quorum + " at version 12");
    }
    TailFieldFixtures.Case word64 = updateCommittee("30([2, 4])", "d81e820204");
    assertQuorum(
        2,
        4,
        quorumOf(ConwayTx.decodeTransaction(txOf(word64), DIJKSTRA).body()),
        "30([2, 4]) at version 12");
  }

  /**
   * The bounds that stay below version 12: a value below zero, a reduced term past {@code Word64}
   * (probe case a), a value above one, a zero denominator, and a tag that is not a bignum.
   */
  @Test
  void theBoundsOfTheReducedValueStay() {
    String[][] refused = {
      {"30([-1, 2]) is below zero", "d81e822002"},
      {"30([1, -2]) is below zero", "d81e820121"},
      {
        "30([big 2^64, big 2^64+1]) has reduced terms past Word64",
        "d81e82c249010000000000000000c249010000000000000001"
      },
      {"30([-3, -2]) is above one", "d81e822221"},
      {"30([big 3, big 2]) is above one", "d81e82c24103c24102"},
      {"30([1, 0]) has a zero denominator", "d81e820100"},
      {"30([big 1, big 0]) has a zero denominator", "d81e82c24101c240"},
      {"30([1(1), 2]) has a term that is not an integer", "d81e82c10102"}
    };
    for (String[] r : refused) {
      TailFieldFixtures.Case c = updateCommittee(r[0], r[1]);
      assertThrows(RuntimeException.class, () -> ConwayTx.decodeTransaction(txOf(c), CONWAY), r[0]);
      assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(segments(c, true)), r[0]);
    }
  }
}
