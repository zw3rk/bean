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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.tx;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;

/**
 * Hand-built inputs for the typed-field bound tests (cluster {@code tail}). Every field is spelled
 * from the rule's shape; no dataset byte is used. A {@link Case} is one transaction body plus one
 * witness set; a {@link Pair} is the in-range spelling of a field and the out-of-range one.
 */
final class TailFieldFixtures {

  private TailFieldFixtures() {}

  /** Mainnet protocol major 11: decoder version 9. */
  static final int CONWAY = 11;

  /** A Dijkstra tip: protocol major 12, decoder version 12. */
  static final int DIJKSTRA = 12;

  /** The transaction body and the witness set of one transaction. */
  record Case(String name, String mirrors, byte[] body, byte[] wits) {}

  /** The in-range spelling of one field and the out-of-range one. */
  record Pair(Case ok, Case bad) {}

  static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  /** A definite text string of {@code n} ASCII bytes. */
  static byte[] text(int n) {
    return new CborWriter().writeText("a".repeat(n)).toByteArray();
  }

  /** A byte string of {@code n} bytes. */
  static byte[] h(int n) {
    return bstr(filled(n, 0x1c));
  }

  static byte[] anchor(byte[] url, byte[] hash) {
    return cat(hex("82"), url, hash);
  }

  static final byte[] GOOD_ANCHOR = anchor(text(2), h(32));

  static final byte[] KEY_CRED = cat(hex("8200"), h(28));

  static final byte[] ADDR = cat(hex("61"), filled(28, 0x2a));

  static Pair bodyPair(String name, String mirrors, byte[] ok, byte[] bad) {
    return new Pair(
        new Case(name, mirrors, ok, hex("a0")), new Case(name, mirrors, bad, hex("a0")));
  }

  static Pair witsPair(String name, String mirrors, byte[] ok, byte[] bad) {
    byte[] minBody = ConwayCborDatasetWrappers.MIN_BODY;
    return new Pair(new Case(name, mirrors, minBody, ok), new Case(name, mirrors, minBody, bad));
  }

  static byte[] txOf(Case c) {
    return tx(c.body(), c.wits(), hex("f6"));
  }

  /** The transaction is read by the production wire decoder at {@code major}. */
  static void assertWireAccepted(Case c, int major) {
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(txOf(c), major), c.name() + " @" + major);
  }

  /** The wire decoder refuses the transaction at {@code major}. */
  static void assertWireRefused(Case c, int major) {
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txOf(c), major),
        c.name() + " @" + major + " (" + c.mirrors() + ")");
  }

  /** One-transaction block-body segments of a Conway block. */
  static List<byte[]> segments(Case c) {
    return List.of(cat(hex("81"), c.body()), cat(hex("81"), c.wits()), hex("a0"), hex("80"));
  }

  /** The block body decodes and keeps the transaction decoded (not contained). */
  static void assertBlockDecoded(Case c) {
    ConwayBlockBody body =
        assertDoesNotThrow(() -> ConwayBlockBody.decode(segments(c)), c.name() + " (block)");
    assertTrue(body.transactions().get(0).decoded(), c.name() + ": decoded in the block");
  }

  /** The block body is refused: the transaction is not contained as undecodable. */
  static void assertBlockRefused(Case c) {
    assertThrows(
        RuntimeException.class,
        () -> ConwayBlockBody.decode(segments(c)),
        c.name() + " (block, " + c.mirrors() + ")");
  }

  /** In-range accepted and out-of-range refused, on the wire at both majors and in a block. */
  static void assertBounded(Pair p) {
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      assertWireAccepted(p.ok(), major);
      assertWireRefused(p.bad(), major);
    }
    assertBlockDecoded(p.ok());
    assertBlockRefused(p.bad());
  }

  // ---- shapes shared by the tests ----------------------------------------------------------

  static byte[] cert(byte[] certificate) {
    return ConwayCborDatasetWrappers.bodyWith(4, ConwayCborDatasetWrappers.list1(certificate));
  }

  /**
   * {@code [3, operator, vrf, pledge, cost, margin, reward_account, owners, [relay], metadata]}.
   */
  static byte[] poolRegistration(byte[] relay, byte[] metadata) {
    return cat(
        hex("8a03"),
        h(28),
        h(32),
        hex("0000d81e820102"),
        ConwayCborDatasetWrappers.rewardAccount(),
        hex("80"),
        ConwayCborDatasetWrappers.list1(relay),
        metadata);
  }

  static byte[] poolCert(byte[] relay) {
    return cert(poolRegistration(relay, hex("f6")));
  }

  static final byte[] VOTER = cat(hex("8200"), h(28)); // [0, cc_hot_key_hash]
  static final byte[] ACTION_ID = cat(hex("82"), h(32), hex("00")); // [tx_id, 0]

  /** Body key 19: one voter, one action, {@code [vote = 1, anchor]}. */
  static byte[] vote(byte[] anchor) {
    return ConwayCborDatasetWrappers.bodyWith(
        19, cat(hex("a1"), VOTER, hex("a1"), ACTION_ID, hex("8201"), anchor));
  }

  /** Body key 20: one proposal {@code [0, reward_account, gov_action, anchor]}. */
  static byte[] proposal(byte[] govAction, byte[] anchor) {
    return ConwayCborDatasetWrappers.bodyWith(
        20,
        ConwayCborDatasetWrappers.list1(
            cat(hex("8400"), ConwayCborDatasetWrappers.rewardAccount(), govAction, anchor)));
  }

  static final byte[] INFO_ACTION = hex("8106");
}
