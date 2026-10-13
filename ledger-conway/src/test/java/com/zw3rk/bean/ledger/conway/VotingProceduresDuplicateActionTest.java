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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A voter votes once on a governance action in {@code voting_procedures} (transaction body key 19).
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: each voter's value is a {@code Map
 * GovActionId (VotingProcedure era)}, read by {@code subMap <- decCBOR} ({@code
 * Procedures.hs:441-442} in {@code eras/conway/impl/src/Cardano/Ledger/Conway/Governance}). {@code
 * DecCBOR (Map k v)} is {@code decodeMap} ({@code DecCBOR.hs:473-474} in {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding}), which is {@code decodeMapByKey}
 * ({@code Decoder.hs:791-796}): from decoder version 9 {@code decodeMapLikeEnforceNoDuplicates}
 * ({@code Decoder.hs:800-813}, {@code Decoder.hs:824-846}), failing the decode when the map built
 * by {@code Map.fromList} holds fewer entries than were read ({@code Decoder.hs:1033-1053}). A key
 * is a {@code GovActionId}: the transaction id and a {@code Word16} index ({@code
 * Procedures.hs:160}, {@code Procedures.hs:174-178}, {@code Procedures.hs:181-189}).
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code Procedures.hs:404-405}, {@code
 * Procedures.hs:159}, {@code Procedures.hs:172-176}; {@code DecCBOR.hs:405-406}; {@code
 * Decoder.hs:766-771}, {@code Decoder.hs:775-788}, {@code Decoder.hs:799-821}, {@code
 * Decoder.hs:1008-1028}. Conway decodes at version 9 and Dijkstra at 12, so both refuse the
 * transaction, and a block that carries it. Hand-built.
 */
final class VotingProceduresDuplicateActionTest {

  private static final String RULE = "Conway/Governance/Procedures.hs:441-442 (decCBOR of a Map)";

  private static final byte[] VOTER = cat(hex("8202"), bstr(filled(28, 0x1c))); // [2, drep key]
  private static final byte[] OTHER_VOTER = cat(hex("8202"), bstr(filled(28, 0x2d)));

  /** {@code gov_action_id = [tx_id, index]}. */
  private static byte[] action(int txFill, int index) {
    return cat(hex("82"), bstr(filled(32, txFill)), uint(index));
  }

  private static final byte[] NO = hex("8200f6"); // voting_procedure = [0, null]
  private static final byte[] YES = hex("8201f6"); // voting_procedure = [1, null]

  /** One voter's definite map of {@code [action, procedure, action, procedure, ...]}. */
  private static byte[] definite(byte[]... actionsAndProcedures) {
    return cat(
        new byte[] {(byte) (0xa0 | actionsAndProcedures.length / 2)}, cat(actionsAndProcedures));
  }

  /** One voter's indefinite map of {@code [action, procedure, action, procedure, ...]}. */
  private static byte[] indefinite(byte[]... actionsAndProcedures) {
    return cat(hex("bf"), cat(actionsAndProcedures), hex("ff"));
  }

  /** A body whose key 19 is {@code {VOTER => votes}}. */
  private static TailFieldFixtures.Case oneVoter(String name, byte[] votes) {
    return body(name, cat(hex("a1"), VOTER, votes));
  }

  private static TailFieldFixtures.Case body(String name, byte[] votingProcedures) {
    return new TailFieldFixtures.Case(name, RULE, bodyWith(19, votingProcedures), hex("a0"));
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

  private static Map<Voter, Map<GovActionId, Vote>> votes(TailFieldFixtures.Case c, int major) {
    return ConwayTx.decodeTransaction(txOf(c), major).body().governance().votes();
  }

  @Test
  void anActionVotedOnTwiceByOneVoterIsRefused() {
    byte[] a = action(0x3e, 0);
    assertRefused(oneVoter("yes then no on one action", definite(a, YES, a, NO)));
    assertRefused(oneVoter("the same vote twice on one action", definite(a, YES, a, YES)));
    assertRefused(
        oneVoter(
            "an action repeated after another action",
            definite(a, YES, action(0x3e, 1), YES, a, NO)));
    assertRefused(oneVoter("yes then no on one action, indefinite map", indefinite(a, YES, a, NO)));
  }

  /** The key is the decoded {@code GovActionId}, not its bytes: index 0 written as {@code 1800}. */
  @Test
  void anActionWrittenInTwoSpellingsIsOneAction() {
    byte[] shortHead = action(0x3e, 0);
    byte[] longHead = cat(hex("82"), bstr(filled(32, 0x3e)), hex("1800"));
    assertRefused(oneVoter("index 0 as 00 and as 1800", definite(shortHead, YES, longHead, NO)));
  }

  @Test
  void theRepeatIsRefusedForTheSecondVoterToo() {
    byte[] a = action(0x3e, 0);
    assertRefused(
        body(
            "the second voter votes twice on one action",
            cat(hex("a2"), VOTER, definite(a, YES), OTHER_VOTER, definite(a, YES, a, NO))));
  }

  /** The valid neighbour: one voter, two actions that differ in the index or in the id. */
  @Test
  void oneVoterVotesOnDifferentActions() {
    TailFieldFixtures.Case c =
        oneVoter(
            "three actions",
            definite(action(0x3e, 0), YES, action(0x3e, 1), NO, action(0x4f, 0), YES));
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      Map<GovActionId, Vote> votes =
          votes(c, major).get(new Voter(Role.DREP_KEY, filled(28, 0x1c)));
      assertEquals(3, votes.size(), "three votes at major " + major);
      assertEquals(Vote.YES, votes.get(new GovActionId(filled(32, 0x3e), 0)));
      assertEquals(Vote.NO, votes.get(new GovActionId(filled(32, 0x3e), 1)));
      assertEquals(Vote.YES, votes.get(new GovActionId(filled(32, 0x4f), 0)));
    }
    assertBlockDecoded(c);
    assertBlockDecoded(
        oneVoter(
            "two actions, indefinite map", indefinite(action(0x3e, 0), YES, action(0x3e, 1), NO)));
  }

  /** The valid neighbour: the action map is per voter, so two voters vote on one action. */
  @Test
  void twoVotersVoteOnTheSameAction() {
    byte[] a = action(0x3e, 0);
    TailFieldFixtures.Case c =
        body(
            "two voters, one action",
            cat(hex("a2"), VOTER, definite(a, YES), OTHER_VOTER, definite(a, NO)));
    GovActionId id = new GovActionId(filled(32, 0x3e), 0);
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      Map<Voter, Map<GovActionId, Vote>> votes = votes(c, major);
      assertEquals(Vote.YES, votes.get(new Voter(Role.DREP_KEY, filled(28, 0x1c))).get(id));
      assertEquals(Vote.NO, votes.get(new Voter(Role.DREP_KEY, filled(28, 0x2d))).get(id));
    }
    assertBlockDecoded(c);
  }
}
