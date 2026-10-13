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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.CONWAY;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.DIJKSTRA;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBlockDecoded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.segments;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.txOf;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A proposal procedure appears once in {@code proposal_procedures} (transaction body key 20).
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: the field is an {@code OSet
 * (ProposalProcedure era)} ({@code TxBody.hs:140}, {@code TxBody.hs:248-253} in {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway}; the Dijkstra body at {@code Dijkstra/TxBody.hs:184},
 * {@code Dijkstra/TxBody.hs:415-421}). {@code decodeOSet} is {@code
 * decodeSetLikeEnforceNoDuplicates (flip snoc)} with the size of the set ({@code
 * OSet/Strict.hs:109-110}, {@code OSet/Strict.hs:115-116} in {@code libs/cardano-data/src/Data}):
 * {@code snoc} leaves the set as it is for an element it already holds ({@code
 * OSet/Strict.hs:170-174}), and the decode fails when the size differs from the number of elements
 * read ({@code Decoder.hs:1073-1075}, {@code Decoder.hs:1043-1052} in {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding}). Membership is the derived {@code
 * Ord} of the decoded {@code ProposalProcedure} ({@code Governance/Procedures.hs:535-541}): two
 * procedures of one value are one element, however each is written.
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code TxBody.hs:140}, {@code
 * TxBody.hs:248-253}; {@code OSet/Strict.hs:109-110}, {@code OSet/Strict.hs:115-116}, {@code
 * OSet/Strict.hs:170-174}; {@code Decoder.hs:1048-1050}, {@code Decoder.hs:1018-1027}; {@code
 * Governance/Procedures.hs:487-493}. Hand-built.
 */
final class ProposalProceduresDuplicateTest {

  private static final String RULE = "cardano-data Data/OSet/Strict.hs:109-110 (decodeOSet)";

  /** A reward account: header {@code e1}, then the 28-byte credential. */
  private static byte[] account(int fill) {
    return bstr(cat(hex("e1"), filled(28, fill)));
  }

  /** {@code anchor = [url, hash32]}. */
  private static byte[] anchor(String url, int fill) {
    return cat(hex("82"), new CborWriter().writeText(url).toByteArray(), bstr(filled(32, fill)));
  }

  /** {@code proposal_procedure = [deposit, reward_account, gov_action, anchor]}. */
  private static byte[] procedure(byte[] deposit, byte[] account, byte[] action, byte[] anchor) {
    return cat(hex("84"), deposit, account, action, anchor);
  }

  private static byte[] procedure(byte[] action) {
    return procedure(uint(1_000_000), account(0x2a), action, anchor("a", 0x1c));
  }

  private static final byte[] INFO = hex("8106"); // [6]
  private static final byte[] NO_CONFIDENCE = hex("8203f6"); // [3, null]

  /** {@code [4, null, [], {}, #6.30([numerator, denominator])]}. */
  private static byte[] updateCommittee(long numerator, long denominator) {
    return cat(hex("8504f680a0d81e82"), uint(numerator), uint(denominator));
  }

  /** {@code [2, {account => coin, ...}, null]}; {@code accountsAndCoins} alternates the two. */
  private static byte[] withdrawals(byte[]... accountsAndCoins) {
    return cat(
        hex("8302"),
        new byte[] {(byte) (0xa0 | accountsAndCoins.length / 2)},
        cat(accountsAndCoins),
        hex("f6"));
  }

  /** {@code [0, null, update, null]}. */
  private static byte[] parameterChange(String updateHex) {
    return cat(hex("8400f6"), hex(updateHex), hex("f6"));
  }

  /** A body whose key 20 is the definite list of {@code procedures}. */
  private static TailFieldFixtures.Case definite(String name, byte[]... procedures) {
    return body(name, cat(new byte[] {(byte) (0x80 | procedures.length)}, cat(procedures)));
  }

  private static TailFieldFixtures.Case body(String name, byte[] proposalProcedures) {
    return new TailFieldFixtures.Case(name, RULE, bodyWith(20, proposalProcedures), hex("a0"));
  }

  /**
   * The wire decoder refuses the transaction in both eras and the block decoder the block, each for
   * the repeated procedure.
   */
  private static void assertRefused(TailFieldFixtures.Case c) {
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      assertRepeat(
          assertThrows(
              TxFieldRefused.class,
              () -> ConwayTx.decodeTransaction(txOf(c), major),
              c.name() + " on the wire at major " + major),
          c.name());
    }
    assertRepeat(
        assertThrows(
            TxFieldRefused.class,
            () -> ConwayBlockBody.decode(segments(c)),
            c.name() + " in a block: the block is refused, the transaction is not contained"),
        c.name());
  }

  private static void assertRepeat(TxFieldRefused refusal, String name) {
    assertTrue(
        refusal.getMessage().contains("proposal_procedures holds a procedure twice"),
        name + ": refused for the repeat, was: " + refusal.getMessage());
  }

  /** The transaction decodes in both eras and in a block; returns the proposals read at Conway. */
  private static List<ProposalProcedure> assertDecoded(TailFieldFixtures.Case c, int expected) {
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      assertEquals(
          expected,
          ConwayTx.decodeTransaction(txOf(c), major).body().governance().proposals().size(),
          c.name() + " at major " + major);
    }
    assertBlockDecoded(c);
    return ConwayTx.decodeTransaction(txOf(c), CONWAY).body().governance().proposals();
  }

  @Test
  void aProcedureWrittenTwiceIsRefused() {
    byte[] info = procedure(INFO);
    assertRefused(definite("two equal info actions", info, info));
    assertRefused(
        body("two equal info actions under set tag 258", cat(hex("d9010282"), info, info)));
    assertRefused(
        body("two equal info actions, indefinite list", cat(hex("9f"), info, info, hex("ff"))));
    assertRefused(
        definite("a procedure repeated after another", info, procedure(NO_CONFIDENCE), info));
  }

  @Test
  void everyKindOfActionRefusesItsRepeat() {
    byte[][] actions = {
      parameterChange("a10001"),
      hex("8301f6820a00"), // [1, null, [10, 0]]
      withdrawals(account(0x11), uint(5)),
      NO_CONFIDENCE,
      updateCommittee(1, 2),
      cat(hex("8305f682"), anchor("c", 0x33), hex("f6")), // [5, null, [anchor, null]]
      INFO
    };
    for (int tag = 0; tag < actions.length; tag++) {
      byte[] p = procedure(actions[tag]);
      assertRefused(definite("gov_action " + tag + " twice", p, p));
    }
  }

  /**
   * The element is the decoded value, not its bytes: each pair below is one {@code
   * ProposalProcedure} written in two ways (a longer integer head, an unreduced ratio, the entries
   * of a map in another order).
   */
  @Test
  void oneValueInTwoSpellingsIsOneProcedure() {
    assertRefused(
        definite(
            "deposit 5 as 05 and as 1805",
            procedure(hex("05"), account(0x2a), INFO, anchor("a", 0x1c)),
            procedure(hex("1805"), account(0x2a), INFO, anchor("a", 0x1c))));
    assertRefused(
        definite(
            "quorum 1/2 and 2/4",
            procedure(updateCommittee(1, 2)),
            procedure(updateCommittee(2, 4))));
    assertRefused(
        definite(
            "two withdrawals in either order",
            procedure(withdrawals(account(0x11), uint(5), account(0x22), uint(7))),
            procedure(withdrawals(account(0x22), uint(7), account(0x11), uint(5)))));
    assertRefused(
        definite(
            "two updated parameters in either order",
            procedure(parameterChange("a200010102")),
            procedure(parameterChange("a201020001"))));
  }

  /** The valid neighbour: one procedure, and two that differ in exactly one field. */
  @Test
  void proceduresThatDifferInOneFieldAreTwo() {
    byte[] base = procedure(uint(5), account(0x2a), INFO, anchor("a", 0x1c));
    assertDecoded(definite("one procedure", base), 1);
    assertDecoded(
        definite("the deposit", base, procedure(uint(6), account(0x2a), INFO, anchor("a", 0x1c))),
        2);
    assertDecoded(
        definite(
            "the return account", base, procedure(uint(5), account(0x2b), INFO, anchor("a", 0x1c))),
        2);
    assertDecoded(
        definite(
            "the action",
            base,
            procedure(uint(5), account(0x2a), NO_CONFIDENCE, anchor("a", 0x1c))),
        2);
    assertDecoded(
        definite(
            "the anchor url", base, procedure(uint(5), account(0x2a), INFO, anchor("b", 0x1c))),
        2);
    assertDecoded(
        definite(
            "the anchor hash", base, procedure(uint(5), account(0x2a), INFO, anchor("a", 0x1d))),
        2);
    assertDecoded(body("two under set tag 258", cat(hex("d9010282"), base, procedure(INFO))), 2);
  }

  /** The valid neighbour: actions of one kind whose values differ stay apart, in wire order. */
  @Test
  void actionsOfOneKindThatDifferAreTwo() {
    List<ProposalProcedure> quorums =
        assertDecoded(
            definite(
                "quorum 1/2 and 1/3",
                procedure(updateCommittee(1, 2)),
                procedure(updateCommittee(1, 3))),
            2);
    assertEquals(
        2, ((GovAction.UpdateCommittee) quorums.get(0).action()).quorum().denominator().intValue());
    assertEquals(
        3, ((GovAction.UpdateCommittee) quorums.get(1).action()).quorum().denominator().intValue());

    List<ProposalProcedure> coins =
        assertDecoded(
            definite(
                "one account, 5 and 6 lovelace",
                procedure(withdrawals(account(0x11), uint(5))),
                procedure(withdrawals(account(0x11), uint(6)))),
            2);
    assertEquals(List.of(5L), ((GovAction.TreasuryWithdrawals) coins.get(0).action()).coins());
    assertEquals(List.of(6L), ((GovAction.TreasuryWithdrawals) coins.get(1).action()).coins());

    List<ProposalProcedure> updates =
        assertDecoded(
            definite(
                "minFeeA 1 and minFeeA 2",
                procedure(parameterChange("a10001")),
                procedure(parameterChange("a10002"))),
            2);
    assertInstanceOf(GovAction.ParameterChange.class, updates.get(0).action());
    assertInstanceOf(GovAction.ParameterChange.class, updates.get(1).action());
  }
}
