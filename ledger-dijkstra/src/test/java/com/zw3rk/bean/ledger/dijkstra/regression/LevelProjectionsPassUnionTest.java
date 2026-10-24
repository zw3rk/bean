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

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.FEE;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link DijkstraLedgerValidator#levelProjections}: the levels a Leios closure pass builds its
 * credential union over (LedgerHandleTxApplier.beginAccountsPass). From {@code prototype-2026w36}
 * on a sub-transaction withdraws too (E16; cardano-ledger {@code d93c6546}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubEntities.hs:261-264}), so a union over
 * the top transactions alone would not cover an account only a sub level withdraws from.
 */
final class LevelProjectionsPassUnionTest {

  private static final long BALANCE = 1_000_000L;
  private static final long WITHDRAWN = 400_000L;

  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(HierarchyWire.keyHash(), 0, account, 1, 28);
    return account;
  }

  private static Credential account() {
    return Credential.keyHash(HierarchyWire.keyHash());
  }

  /** A hierarchy in which only the sub-transaction withdraws. */
  private static DijkstraTx.DecodedTransaction subOnlyWithdrawal() {
    byte[] sub =
        signed(
            body(
                inputs(SUB_IN),
                outputs(SUB_COIN + WITHDRAWN),
                new HierarchyWire.Field(
                    5,
                    new CborWriter()
                        .writeMapHeader(1)
                        .writeBytes(rewardAccount())
                        .writeUInt(WITHDRAWN)
                        .toByteArray())));
    return DijkstraTx.decodeTransaction(
        signed(body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(sub))),
        LeiosPrototype.W42);
  }

  private static RewardAccountView accounts() {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>(credentials);
        Map<Credential, Long> resolved = new HashMap<>();
        if (queried.contains(account())) {
          resolved.put(account(), BALANCE);
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  @Test
  void theSubLevelIsAProjectionAndTheTopTransactionComesLast() {
    List<Transaction> levels = DijkstraLedgerValidator.levelProjections(subOnlyWithdrawal());
    assertEquals(2, levels.size());
    assertEquals(1, levels.get(0).withdrawalEntries().size(), "the sub level withdraws");
    assertTrue(levels.get(1).withdrawalEntries().isEmpty(), "the top transaction does not");
  }

  @Test
  void aUnionOverEveryLevelCoversASubOnlyWithdrawal() {
    DijkstraTx.DecodedTransaction tx = subOnlyWithdrawal();
    RewardAccountView.Overlay overlay =
        LedgerValidator.openAccountsPass(accounts(), DijkstraLedgerValidator.levelProjections(tx));
    assertNotNull(overlay, "the sub level's account is in the union");
    overlay.setWithdrawalPrototype(LeiosPrototype.W42);
    DijkstraLedgerValidator validator = HierarchyWire.validator(HierarchyWire.utxo());
    validator.pinAccounts(overlay);
    assertDoesNotThrow(() -> validator.validate(tx));
    assertEquals(BALANCE - WITHDRAWN, overlay.balanceOf(account()), "the pass took it");
  }
}
