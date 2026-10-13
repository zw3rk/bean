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
 * A voter appears once in {@code voting_procedures} (transaction body key 19).
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: the field is a {@code Map Voter (Map
 * GovActionId (VotingProcedure era))} read by {@code decodeMapByKey} ({@code Procedures.hs:439-446}
 * in {@code eras/conway/impl/src/Cardano/Ledger/Conway/Governance}). From decoder version 9 that is
 * {@code decodeMapLikeEnforceNoDuplicates} ({@code Decoder.hs:800-813} in {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding}): the entries are collected,
 * {@code Map.fromList} builds the map ({@code Decoder.hs:824-846}), and {@code
 * decodeListLikeEnforceNoDuplicates} fails the decode when the size of the map differs from the
 * number of entries read ({@code Decoder.hs:1033-1053}). A key is a {@code Voter}, the role and the
 * hash ({@code Procedures.hs:351-355}, {@code Procedures.hs:384-392}).
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code Procedures.hs:402-409}, {@code
 * Procedures.hs:332-336}, {@code Procedures.hs:349-357}; {@code Decoder.hs:775-788}, {@code
 * Decoder.hs:799-821}, {@code Decoder.hs:1008-1028}. Conway decodes at version 9 and Dijkstra at
 * 12, so both refuse the transaction, and a block that carries it. Hand-built.
 */
final class VotingProceduresDuplicateVoterTest {

  private static final String RULE = "Conway/Governance/Procedures.hs:439-446 (decodeMapByKey)";

  /** {@code voter = [role, hash28]}. */
  private static byte[] voter(int role, int fill) {
    return cat(hex("82"), uint(role), bstr(filled(28, fill)));
  }

  /** {@code gov_action_id = [tx_id, index]}. */
  private static byte[] action(int index) {
    return cat(hex("82"), bstr(filled(32, 0x3e)), uint(index));
  }

  private static final byte[] NO = hex("8200f6"); // voting_procedure = [0, null]
  private static final byte[] YES = hex("8201f6"); // voting_procedure = [1, null]

  /** One entry of the voter map: {@code voter => {action => procedure}}. */
  private static byte[] entry(byte[] voter, byte[] action, byte[] procedure) {
    return cat(voter, hex("a1"), action, procedure);
  }

  /** A body whose key 19 is the definite map of {@code entries}. */
  private static TailFieldFixtures.Case definite(String name, byte[]... entries) {
    return body(name, cat(new byte[] {(byte) (0xa0 | entries.length)}, cat(entries)));
  }

  /** A body whose key 19 is the indefinite map of {@code entries}. */
  private static TailFieldFixtures.Case indefinite(String name, byte[]... entries) {
    return body(name, cat(hex("bf"), cat(entries), hex("ff")));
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
  void aVoterWrittenTwiceIsRefused() {
    byte[] v = voter(2, 0x1c);
    assertRefused(
        definite("a voter with two maps", entry(v, action(0), YES), entry(v, action(1), NO)));
    assertRefused(
        definite(
            "a voter with the same map twice", entry(v, action(0), YES), entry(v, action(0), YES)));
    assertRefused(
        definite(
            "a voter repeated after another voter",
            entry(v, action(0), YES),
            entry(voter(2, 0x2d), action(0), YES),
            entry(v, action(0), NO)));
    assertRefused(
        indefinite(
            "a voter with two maps in an indefinite map",
            entry(v, action(0), YES),
            entry(v, action(1), NO)));
  }

  @Test
  void everyRoleRefusesItsRepeatedVoter() {
    for (int role = 0; role <= 4; role++) {
      byte[] v = voter(role, 0x1c);
      assertRefused(
          definite("role " + role + " twice", entry(v, action(0), YES), entry(v, action(1), NO)));
    }
  }

  /** The valid neighbour: two voters, each with its own map. */
  @Test
  void twoVotersEachKeepTheirVotes() {
    TailFieldFixtures.Case c =
        definite(
            "two voters",
            entry(voter(2, 0x1c), action(0), YES),
            entry(voter(2, 0x2d), action(0), NO));
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      Map<Voter, Map<GovActionId, Vote>> votes = votes(c, major);
      GovActionId id = new GovActionId(filled(32, 0x3e), 0);
      assertEquals(2, votes.size(), "two voters at major " + major);
      assertEquals(Vote.YES, votes.get(new Voter(Role.DREP_KEY, filled(28, 0x1c))).get(id));
      assertEquals(Vote.NO, votes.get(new Voter(Role.DREP_KEY, filled(28, 0x2d))).get(id));
    }
    assertBlockDecoded(c);
    assertBlockDecoded(
        indefinite(
            "two voters in an indefinite map",
            entry(voter(2, 0x1c), action(0), YES),
            entry(voter(2, 0x2d), action(0), NO)));
  }

  /** The valid neighbour: the role is part of the key, so one hash under five roles is five. */
  @Test
  void oneHashUnderAnotherRoleIsAnotherVoter() {
    TailFieldFixtures.Case c =
        definite(
            "one hash, five roles",
            entry(voter(0, 0x1c), action(0), YES),
            entry(voter(1, 0x1c), action(0), NO),
            entry(voter(2, 0x1c), action(0), YES),
            entry(voter(3, 0x1c), action(0), NO),
            entry(voter(4, 0x1c), action(0), YES));
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      Map<Voter, Map<GovActionId, Vote>> votes = votes(c, major);
      assertEquals(5, votes.size(), "five voters at major " + major);
      GovActionId id = new GovActionId(filled(32, 0x3e), 0);
      for (Role role : Role.values()) {
        assertEquals(
            role.ordinal() % 2 == 0 ? Vote.YES : Vote.NO,
            votes.get(new Voter(role, filled(28, 0x1c))).get(id),
            role + " at major " + major);
      }
    }
    assertBlockDecoded(c);
  }
}
