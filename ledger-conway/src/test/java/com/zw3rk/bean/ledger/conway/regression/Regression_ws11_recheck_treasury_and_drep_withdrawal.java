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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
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
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS11: {@code ConwayTreasuryValueMismatch} and {@code ConwayWdrlNotDelegatedToDRep} are enforced
 * at admission, but the adopt path's incremental revalidation and the pre-sign forge subset do not
 * re-judge them. A held transaction that was valid against the previous treasury, or only because
 * an earlier held vote-delegation is still in the pool, is then packed. Stock nodes reject the
 * block.
 */
final class Regression_ws11_recheck_treasury_and_drep_withdrawal {

  private static final long COIN = 2_000_000L;
  private static final long TREASURY = 1_000L;
  private static final ProtocolParams PP = new ProtocolParams(0, 0);

  private static final Credential STAKER = Credential.keyHash(filled(28, 0x33));

  @Test
  void aTreasuryChangeDropsTheHeldTxOnIncrementalRevalidationAndAtForge() {
    long[] treasury = {TREASURY};
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    Transaction.Input spent = input(0x01);
    tip.put(spent, UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(tip, PP, 0, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setTreasury(epoch -> OptionalLong.of(treasury[0]));

    Mempool.Tx tx = treasuryTx(0x11, spent, TREASURY);
    assertTrue(mempool.add(tx), "the declared treasury matches the current one");

    treasury[0] = TREASURY + 1; // epoch boundary moved casTreasury
    mempool.revalidate();
    assertEquals(0, mempool.size(), "incremental revalidation must drop the stale treasury tx");

    Mempool fresh = new Mempool(tip, PP, 0, 1 << 20);
    fresh.setProtocolMajor(10);
    fresh.setTreasury(epoch -> OptionalLong.of(TREASURY + 1));
    assertTrue(
        Mempool.retainForgeable(
                List.of(tx), List.of(tx), null, fresh.forgeValidationState())
            .isEmpty(),
        "the packed subset must not sign a treasury the ledger no longer holds");
  }

  @Test
  void aDroppedVoteDelegationCascadesTheWithdrawal() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    Transaction.Input first = input(0x21);
    Transaction.Input second = input(0x22);
    tip.put(first, UtxoEntry.ofCoin(COIN));
    tip.put(second, UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(tip, PP, 0, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setDRepDelegations(ignored -> false);
    mempool.setRewardAccounts(zeroBalance(Set.of(STAKER)));

    Mempool.Tx delegation = voteTx(0x31, first);
    Mempool.Tx withdrawal = withdrawTx(0x32, second);
    assertTrue(mempool.add(delegation), "the vote-delegation is valid on its own");
    assertTrue(
        mempool.add(withdrawal),
        "the withdrawal is valid only because the held delegation is still in front of it");

    tip.remove(first); // the predecessor's input was spent; the withdrawal's input was not
    mempool.revalidate();
    assertEquals(
        0,
        mempool.size(),
        "dropping the vote-delegation must cascade onto the withdrawal");

    Mempool packed = new Mempool(new HashMap<>(Map.of(second, UtxoEntry.ofCoin(COIN))), PP, 0, 1 << 20);
    packed.setProtocolMajor(10);
    packed.setDRepDelegations(ignored -> false);
    assertTrue(
        Mempool.retainForgeable(
                List.of(delegation, withdrawal),
                List.of(withdrawal),
                zeroBalance(Set.of(STAKER)),
                packed.forgeValidationState())
            .isEmpty(),
        "a packed body that kept the withdrawal and dropped the delegation is not forgeable");
  }

  private static Mempool.Tx treasuryTx(int id, Transaction.Input in, long declared) {
    return new Mempool.Tx(body(id, in, Certificates.NONE, List.of(), declared), wits(), 200);
  }

  private static Mempool.Tx voteTx(int id, Transaction.Input in) {
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            0,
            0,
            List.of(
                new Cert.DelegStaking(
                    STAKER, new Cert.Delegatee.Vote(new Cert.DRep.AlwaysAbstain()))));
    return new Mempool.Tx(body(id, in, certs, List.of(), -1), wits(), 200);
  }

  private static Mempool.Tx withdrawTx(int id, Transaction.Input in) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(STAKER.hash(), 0, account, 1, 28);
    return new Mempool.Tx(
        body(
            id,
            in,
            Certificates.NONE,
            List.of(new Transaction.Withdrawal(account, 0)),
            -1),
        wits(),
        200);
  }

  private static Transaction body(
      int id,
      Transaction.Input in,
      Certificates certs,
      List<Transaction.Withdrawal> withdrawals,
      long treasury) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    return new Transaction(
        filled(32, id),
        List.of(in),
        List.of(new Transaction.Output(address, Transaction.Value.ada(COIN))),
        0,
        0,
        0,
        certs,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        treasury,
        List.of(),
        withdrawals);
  }

  private static WitnessSet wits() {
    return new WitnessSet(List.of());
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(filled(32, b), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static RewardAccountView zeroBalance(Set<Credential> registered) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          if (c != null) {
            queried.add(c);
            if (registered.contains(c)) {
              resolved.put(c, 0L);
            }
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
}
