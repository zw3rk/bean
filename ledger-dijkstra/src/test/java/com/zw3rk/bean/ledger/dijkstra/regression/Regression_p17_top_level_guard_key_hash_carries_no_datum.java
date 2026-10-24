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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.guards;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHashCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.nil;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.parentBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.requiredTopLevelGuards;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.uint;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import org.junit.jupiter.api.Test;

/**
 * P17: a key-hash credential in the {@code required_top_level_guards} (body key 24) of a
 * <em>top-level</em> body carries no datum.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: the top-level UTXOW runs {@code
 * validateGuardDatums scriptsProvided txBody} on the top-level body ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:317}), and for a key-hash
 * credential the datum must be {@code SNothing}, else {@code MalformedGuardDatums} ({@code
 * :461-476}). Key 24 is a field of both levels there ({@code Dijkstra/TxBody.hs:433-439}). The
 * relays' {@code cardano-ledger-conway-1.22.1.0} reads key 24 in a sub-transaction body only
 * ({@code Dijkstra/TxBody.hs:408-414}), so a top-level body that carries it does not decode there
 * at all ({@code :427}, {@code invalidField}): both refuse the transactions refused here.
 *
 * <p>bean admits key 24 at the top level under {@code prototype-2026w36} and ran the datum rule on
 * the sub-transaction bodies only, so the parent's own map was never read: with no
 * sub-transactions, and with them.
 *
 * <p>The credential is also a guard of the transaction (key 14), signed for, so that the datum is
 * the only thing wrong with the refused transactions ({@code MissingRequiredGuards}, {@code
 * Utxow.hs:309-314}, is another rule).
 */
final class Regression_p17_top_level_guard_key_hash_carries_no_datum {

  private static final byte[] DATUM = uint(42);

  private static void validate(byte[] tx) {
    HierarchyWire.validator(HierarchyWire.utxo())
        .validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42));
  }

  /** A transaction with no sub-transactions whose key 24 maps the signing key hash to a datum. */
  private static byte[] singleLevel(byte[] datum) {
    return signed(
        parentBody(
            guards(keyHashCredential()), requiredTopLevelGuards(keyHashCredential(), datum)));
  }

  /** The same key 24 on the parent of a hierarchy; the sub-transaction carries none. */
  private static byte[] hierarchy(byte[] datum) {
    return signed(
        parentBody(
            guards(keyHashCredential()),
            subTransactions(signed(subBody())),
            requiredTopLevelGuards(keyHashCredential(), datum)));
  }

  private static void assertMalformedGuardDatums(byte[] tx) {
    ValidationException refused = assertThrows(ValidationException.class, () -> validate(tx));
    assertTrue(refused.getMessage().contains("MalformedGuardDatums"), refused.getMessage());
    // The parent's failure, not the sub-transaction rule's (SubMalformedGuardDatums).
    assertFalse(refused.getMessage().contains("SubMalformedGuardDatums"), refused.getMessage());
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (−) No sub-transactions: the single-level path never read key 24. */
  @Test
  void aKeyHashGuardWithADatumIsRefusedOnATransactionWithoutSubTransactions() {
    assertMalformedGuardDatums(singleLevel(DATUM));
  }

  /** (−) With sub-transactions: the datum rule ran on the sub bodies only. */
  @Test
  void aKeyHashGuardWithADatumIsRefusedOnTheParentOfAHierarchy() {
    assertMalformedGuardDatums(hierarchy(DATUM));
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) The same transaction with a nil datum. */
  @Test
  void aKeyHashGuardWithNoDatumIsAcceptedOnATransactionWithoutSubTransactions() {
    assertDoesNotThrow(() -> validate(singleLevel(nil())));
  }

  /** (+) The same hierarchy with a nil datum. */
  @Test
  void aKeyHashGuardWithNoDatumIsAcceptedOnTheParentOfAHierarchy() {
    assertDoesNotThrow(() -> validate(hierarchy(nil())));
  }
}
