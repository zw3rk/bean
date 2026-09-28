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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS11: a Dijkstra tip is protocol major 12, where {@code WdrlNotDelegatedToDRep} is gone
 * ({@code Dijkstra/Rules/Ledger.hs:534}). A mempool whose stored major is still the seeded Conway
 * value (11) must not reject a key-hash withdrawal that has no DRep delegation.
 */
final class Regression_ws11_dijkstra_withdrawal_uses_major_12 {

  private static final Credential STAKER = Credential.keyHash(filled(28, 0x44));
  private static final long COIN = 2_000_000L;

  @Test
  void aDijkstraTipAdmitsAWithdrawalWithNoDrepDelegation() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x21), 0);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(spent, UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setProtocolMajor(11); // magic-164 seeded Conway major
    mempool.setDijkstraTip(() -> true);
    mempool.setDRepDelegations(ignored -> false);
    mempool.setRewardAccounts(zero(Set.of(STAKER)));

    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(STAKER.hash(), 0, account, 1, 28);
    byte[] address = new byte[29];
    address[0] = 0x60;
    Transaction tx =
        new Transaction(
            filled(32, 0x71),
            List.of(spent),
            List.of(new Transaction.Output(address, Transaction.Value.ada(COIN))),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(new Transaction.Withdrawal(account, 0)));
    assertTrue(
        mempool.add(new Mempool.Tx(tx, new WitnessSet(List.of()), 200)),
        "Dijkstra removed WdrlNotDelegatedToDRep; major 12 must admit this withdrawal");
  }

  private static RewardAccountView zero(Set<Credential> registered) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          queried.add(c);
          if (registered.contains(c)) {
            resolved.put(c, 0L);
          }
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
