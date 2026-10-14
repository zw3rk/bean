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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import org.junit.jupiter.api.Test;

/**
 * P7: every credential the top transaction or a sub-transaction names in {@code
 * required_top_level_guards} (body key 24) is one of the top transaction's {@code guards} (body key
 * 14).
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:309-314} (the revision the Leios
 * testnet runs, {@code d93c6546}, has the same lines): the keys of the top body's map and of every
 * sub-transaction body's map, as one set, minus the top body's {@code guards}, must be empty, else
 * {@code MissingRequiredGuards}. The relays' {@code cardano-ledger-conway-1.22.1.0} runs no rule on
 * a sub-transaction; the owner ruled on 2026-10-14 that the Dijkstra era follows {@code d93c6546}.
 *
 * <p>bean checked only that a key-hash entry of a sub-transaction's map carries no datum. A
 * hierarchy whose sub-transaction required a guard the top transaction did not list was accepted,
 * and the required guard was never witnessed.
 *
 * <p>Every level is signed by the one key {@link HierarchyWire#keyHash()}; a guard on that key is
 * witnessed, so the missing guard is the only thing wrong with each refused transaction.
 */
final class Regression_p7_required_top_level_guards_are_guards {

  /** A key-hash credential nothing in the fixture signs for. */
  private static final byte[] OTHER_KEY =
      new CborWriter()
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeBytes(HierarchyWire.filled(28, 0x24))
          .toByteArray();

  private static void validate(byte[] tx) {
    HierarchyWire.validator(HierarchyWire.utxo())
        .validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W36));
  }

  private static void assertMissingRequiredGuards(byte[] tx) {
    ValidationException refused = assertThrows(ValidationException.class, () -> validate(tx));
    assertTrue(refused.getMessage().contains("MissingRequiredGuards"), refused.getMessage());
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (−) The sub-transaction requires a key the top transaction's guards do not list. */
  @Test
  void aSubTransactionRequiringAGuardTheParentDoesNotListIsRefused() {
    byte[] sub = signed(subBody(requiredTopLevelGuards(OTHER_KEY, nil())));
    assertMissingRequiredGuards(
        signed(parentBody(guards(keyHashCredential()), subTransactions(sub))));
  }

  /** (−) The sub-transaction requires a guard and the top transaction lists no guards at all. */
  @Test
  void aSubTransactionRequiringAGuardOfAParentWithoutGuardsIsRefused() {
    byte[] sub = signed(subBody(requiredTopLevelGuards(keyHashCredential(), nil())));
    assertMissingRequiredGuards(signed(parentBody(subTransactions(sub))));
  }

  /** (−) The top transaction's own key 24 names a credential its guards do not list. */
  @Test
  void aTopTransactionRequiringAGuardItDoesNotListIsRefused() {
    assertMissingRequiredGuards(
        signed(parentBody(guards(keyHashCredential()), requiredTopLevelGuards(OTHER_KEY, nil()))));
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) The sub-transaction requires a guard the top transaction lists. */
  @Test
  void aSubTransactionRequiringAGuardTheParentListsIsAccepted() {
    byte[] sub = signed(subBody(requiredTopLevelGuards(keyHashCredential(), nil())));
    assertDoesNotThrow(
        () -> validate(signed(parentBody(guards(keyHashCredential()), subTransactions(sub)))));
  }

  /** (+) Both levels require the one guard the top transaction lists. */
  @Test
  void bothLevelsRequiringTheParentsGuardIsAccepted() {
    byte[] sub = signed(subBody(requiredTopLevelGuards(keyHashCredential(), nil())));
    assertDoesNotThrow(
        () ->
            validate(
                signed(
                    parentBody(
                        guards(keyHashCredential()),
                        subTransactions(sub),
                        requiredTopLevelGuards(keyHashCredential(), nil())))));
  }

  /** (+) A hierarchy in which no level requires a guard needs no guards. */
  @Test
  void aHierarchyRequiringNoGuardNeedsNone() {
    assertDoesNotThrow(() -> validate(signed(parentBody(subTransactions(signed(subBody()))))));
  }
}
