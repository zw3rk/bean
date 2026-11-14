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
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.proposal;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.rewardAccount;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * HC1: a supplied-but-empty guarded {@code transaction_body} field fails the whole body decode from
 * Conway on.
 *
 * <p>Conway reads keys 4 (certificates), 5 (withdrawals), 13 (collateral inputs), 18 (reference
 * inputs), 19 (voting procedures) and 20 (proposal procedures) with {@code fieldGuarded
 * (emptyFailure name "non-empty")} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/
 * TxBody.hs:197-253} at {@code a8202cd7f3} and {@code cardano-ledger-conway-1.22.1.0}); Dijkstra
 * guards the same keys with {@code failOnNull} ({@code Dijkstra/TxBody.hs:372-428} at {@code
 * d93c6546}). A voter's own vote map must not be empty either ({@code
 * Conway/Governance/Procedures.hs:439-446}). bean decoded all of them as absent, so its mempool
 * admitted, and its block path applied, transactions no stock node can deserialize.
 *
 * <p>(-) cases fail before the fix and pass after; (+) cases hold on both.
 */
final class Regression_hc1_supplied_empty_body_fields {

  private static final List<String> EMPTY_SETS = List.of("80", "9fff", "d9010280", "d901029fff");

  private static final List<String> EMPTY_MAPS = List.of("a0", "bfff");

  private static final int[] KEYS_SETS = {4, 13, 18, 20};

  private static final int[] KEYS_MAPS = {5, 19};

  private static final byte[] TX_IN = cat(hex("825820"), filled(32, 0x11), hex("00"));

  private static final byte[] VOTER = cat(hex("8200581c"), filled(28, 0x22)); // committee hot key

  private static final byte[] GOV_ACTION_ID = cat(hex("825820"), filled(32, 0x33), hex("00"));

  /** One well-formed element per guarded key, valid at decoder versions 9 and 12. */
  private static byte[] nonEmpty(int key) {
    return switch (key) {
      case 4 -> cat(hex("81" + "8307" + "8200581c"), filled(28, 0x44), hex("00")); // reg_cert
      case 5 -> cat(hex("a1"), rewardAccount(), hex("00"));
      case 13, 18 -> cat(hex("81"), TX_IN);
      case 19 -> cat(hex("a1"), VOTER, hex("a1"), GOV_ACTION_ID, hex("8200f6"));
      case 20 -> cat(hex("81"), proposal(hex("8106"))); // an info action
      default -> throw new IllegalArgumentException("key " + key);
    };
  }

  private static void assertRefusedEverywhere(byte[] body, String what) {
    for (int version : new int[] {9, 12}) {
      IllegalStateException refused =
          assertThrows(
              IllegalStateException.class,
              () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, version),
              what + " at decoder version " + version);
      assertTrue(
          refused.getMessage().contains("must be non-empty when supplied")
              || refused.getMessage().contains("require votes"),
          what + ": " + refused.getMessage());
    }
    for (int major : new int[] {9, 10, 11, 12}) {
      assertThrows(
          IllegalStateException.class,
          () -> ConwayTx.decodeTransaction(txWithBody(body), major),
          what + " on the wire at major " + major);
    }
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeConwayTransaction(txWithBody(body)),
        what + " on the Conway entry");
    assertThrows(
        RuntimeException.class,
        () -> ConwayBlockBody.decode(blockSegments(body)),
        what + " in a Conway block: the block is refused");
  }

  private static List<byte[]> blockSegments(byte[] body) {
    return List.of(cat(hex("81"), body), hex("81a0"), hex("a0"), hex("80"));
  }

  /** (-) Each guarded set-valued key, in every empty spelling, fails the decode. */
  @Test
  void anEmptySetValuedFieldIsRefused() {
    for (int key : KEYS_SETS) {
      for (String empty : EMPTY_SETS) {
        assertRefusedEverywhere(bodyWith(key, hex(empty)), "key " + key + " = " + empty);
      }
    }
  }

  /** (-) Each guarded map-valued key, definite or indefinite, fails the decode. */
  @Test
  void anEmptyMapValuedFieldIsRefused() {
    for (int key : KEYS_MAPS) {
      for (String empty : EMPTY_MAPS) {
        assertRefusedEverywhere(bodyWith(key, hex(empty)), "key " + key + " = " + empty);
      }
    }
  }

  /** (-) A voter whose vote map is empty fails the decode ("VotingProcedures require votes"). */
  @Test
  void aVoterWithoutVotesIsRefused() {
    for (String empty : EMPTY_MAPS) {
      assertRefusedEverywhere(
          bodyWith(19, cat(hex("a1"), VOTER, hex(empty))), "a voter with votes = " + empty);
    }
  }

  /** (+) A non-empty value of each guarded key still decodes at both decoder versions. */
  @Test
  void aNonEmptyFieldStillDecodes() {
    for (int key : new int[] {4, 5, 13, 18, 19, 20}) {
      byte[] body = bodyWith(key, nonEmpty(key));
      for (int major : new int[] {9, 12}) {
        assertDoesNotThrow(
            () -> ConwayTx.decodeTransaction(txWithBody(body), major), "key " + key + " @" + major);
      }
      assertDoesNotThrow(() -> ConwayBlockBody.decode(blockSegments(body)), "key " + key);
    }
  }

  /**
   * (+) The re-read of a stored or admitted body (the lenient reader) and a pre-Conway body keep
   * what they hold: Babbage and earlier have no such guard ({@code Babbage/TxBody.hs} reads these
   * keys with {@code field}), and a re-read never throws on a body bean already holds.
   */
  @Test
  void theLenientReReadAndPreConwayBodiesAreUnaffected() {
    for (int key : new int[] {4, 5, 13, 18, 19, 20}) {
      byte[] body = bodyWith(key, hex(key == 5 || key == 19 ? "a0" : "80"));
      assertDoesNotThrow(() -> ConwayTx.decodeBody(body), "lenient re-read, key " + key);
    }
    for (int key : new int[] {4, 5, 13, 18}) {
      byte[] body = bodyWith(key, hex(key == 5 ? "a0" : "80"));
      assertDoesNotThrow(() -> ConwayTx.decodeBody(body, true), "lenient pre-Conway, key " + key);
      assertDoesNotThrow(
          () -> ConwayTx.decodeBody(body, true, ConwayTx.BodyLevel.TOP_LEVEL, 9),
          "pre-Conway verdict, key " + key);
      assertDoesNotThrow(
          () -> ConwayBlockBody.decode(blockSegments(body), true), "pre-Conway block, key " + key);
    }
  }

  /** (+) An absent guarded field is legal: the guard runs only for a key on the wire. */
  @Test
  void anAbsentFieldStaysLegal() {
    byte[] body = hex("a3008001800200");
    for (int major : new int[] {9, 12}) {
      assertDoesNotThrow(() -> ConwayTx.decodeTransaction(txWithBody(body), major));
    }
  }
}
