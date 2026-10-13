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
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBlockDecoded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.segments;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.txOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * The quorum of an {@code update_committee} action is a unit interval: at most 1.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: the threshold of {@code UpdateCommittee}
 * is a {@code UnitInterval} ({@code Procedures.hs:888-897} in {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance}, decoded at {@code Procedures.hs:943} and,
 * from decoder version 12, {@code Procedures.hs:965-970}), a {@code BoundedRatio UnitInterval
 * Word64} ({@code BaseTypes.hs:544-545} in {@code libs/cardano-ledger-core/src/Cardano/Ledger}).
 * Its decoder reads the rational and passes it to {@code boundRational}, failing with {@code
 * DecoderErrorCustom "BoundedRatio"} on {@code Nothing} ({@code BaseTypes.hs:398-403} below version
 * 12, {@code BaseTypes.hs:419-428} from 12). {@code boundRational} is {@code
 * fromRationalBoundedRatio} ({@code BaseTypes.hs:343}, {@code BaseTypes.hs:349-361}), which ends in
 * {@code fromRatioBoundedRatio}: {@code Nothing} when the value is above {@code maxBound} ({@code
 * BaseTypes.hs:366-379}), and {@code maxBound} of a unit interval is {@code 1 % 1} ({@code
 * BaseTypes.hs:559-561}).
 *
 * <p>The same bound at {@code cardano-ledger-conway-1.22.1.0}: {@code Procedures.hs:818-827},
 * {@code Procedures.hs:866}; {@code BaseTypes.hs:509-510}, {@code BaseTypes.hs:382-387}, {@code
 * BaseTypes.hs:391-393}, {@code BaseTypes.hs:327}, {@code BaseTypes.hs:333-345}, {@code
 * BaseTypes.hs:350-363}, {@code BaseTypes.hs:524-526}. That tag has no version 12 arm; how a term
 * is written differs there, the bound does not. Hand-built.
 */
final class CommitteeQuorumBoundTest {

  private static final String RULE = "Ledger/BaseTypes.hs:366-379, :559-561 (boundRational)";

  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  /** {@code #6.30([numerator, denominator])}. */
  private static byte[] ratio(BigInteger numerator, BigInteger denominator) {
    return new CborWriter()
        .writeTag(30)
        .writeArrayHeader(2)
        .writeInteger(numerator)
        .writeInteger(denominator)
        .toByteArray();
  }

  private static byte[] ratio(long numerator, long denominator) {
    return ratio(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator));
  }

  /** A body with one proposal {@code [4, null, [], {}, quorum]}: no member removed, none added. */
  private static TailFieldFixtures.Case updateCommittee(String name, byte[] quorum) {
    return new TailFieldFixtures.Case(
        name, RULE, proposal(cat(hex("8504f680a0"), quorum), GOOD_ANCHOR), hex("a0"));
  }

  /** The wire decoder refuses the transaction in both eras, and the block decoder the block. */
  private static void assertRefused(TailFieldFixtures.Case c) {
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      assertThrows(
          TxFieldRefused.class,
          () -> ConwayTx.decodeTransaction(txOf(c), major),
          c.name() + " on the wire at major " + major);
    }
    assertThrows(
        TxFieldRefused.class,
        () -> ConwayBlockBody.decode(segments(c)),
        c.name() + " in a block: the block is refused, the transaction is not contained");
  }

  /** The transaction decodes in both eras and in a block, and the quorum keeps the written pair. */
  private static void assertKept(String name, BigInteger numerator, BigInteger denominator) {
    TailFieldFixtures.Case c = updateCommittee(name, ratio(numerator, denominator));
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      Governance.GovAction.UpdateCommittee action =
          (Governance.GovAction.UpdateCommittee)
              ConwayTx.decodeTransaction(txOf(c), major)
                  .body()
                  .governance()
                  .proposals()
                  .get(0)
                  .action();
      assertEquals(numerator, action.quorum().numerator(), name + " at major " + major);
      assertEquals(denominator, action.quorum().denominator(), name + " at major " + major);
    }
    assertBlockDecoded(c);
  }

  @Test
  void aQuorumAboveOneIsRefused() {
    assertRefused(updateCommittee("quorum 2/1", hex("d81e820201")));
    assertRefused(updateCommittee("quorum 3/2", ratio(3, 2)));
    assertRefused(updateCommittee("quorum 7/6", ratio(7, 6)));
    assertRefused(updateCommittee("quorum 101/100", ratio(101, 100)));
  }

  /** The terms are compared as integers: neither 2^63 nor 2^64-1 reads as a negative. */
  @Test
  void aQuorumAboveOneWithTermsPastLongIsRefused() {
    BigInteger twoTo63 = BigInteger.ONE.shiftLeft(63);
    assertRefused(updateCommittee("quorum (2^64-1)/1", ratio(WORD64_MAX, BigInteger.ONE)));
    assertRefused(
        updateCommittee("quorum 2^63/(2^63-1)", ratio(twoTo63, twoTo63.subtract(BigInteger.ONE))));
    assertRefused(
        updateCommittee(
            "quorum (2^64-1)/(2^64-2)", ratio(WORD64_MAX, WORD64_MAX.subtract(BigInteger.ONE))));
  }

  /** The valid neighbours: zero, a proper fraction, and one. */
  @Test
  void aQuorumFromZeroToOneIsKept() {
    assertKept("quorum 0/1", BigInteger.ZERO, BigInteger.ONE);
    assertKept("quorum 1/2", BigInteger.ONE, BigInteger.TWO);
    assertKept("quorum 2/3", BigInteger.TWO, BigInteger.valueOf(3));
    assertKept("quorum 1/1", BigInteger.ONE, BigInteger.ONE);
  }

  /** The valid neighbours: the bound is on the value, so an unreduced pair equal to one is kept. */
  @Test
  void anUnreducedQuorumIsBoundedByItsValue() {
    assertKept("quorum 2/6", BigInteger.TWO, BigInteger.valueOf(6));
    assertKept("quorum 4/4", BigInteger.valueOf(4), BigInteger.valueOf(4));
    assertKept("quorum (2^64-1)/(2^64-1)", WORD64_MAX, WORD64_MAX);
    BigInteger twoTo63 = BigInteger.ONE.shiftLeft(63);
    assertKept("quorum (2^63-1)/2^63", twoTo63.subtract(BigInteger.ONE), twoTo63);
  }
}
