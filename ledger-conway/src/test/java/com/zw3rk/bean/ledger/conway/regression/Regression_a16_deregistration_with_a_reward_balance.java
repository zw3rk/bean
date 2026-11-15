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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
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
 * A16: a stake deregistration is refused while its reward account still holds a balance, at
 * admission, after every adopted block and before signing.
 *
 * <p>The rule is DELEG's, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:263-271} (the relays' {@code
 * cardano-ledger-conway-1.22.1.0}: the same lines, the same text):
 *
 * <pre>{@code
 * checkStakeKeyHasZeroRewardBalance = do
 *   accountState <- mAccountState
 *   let balanceCompact = accountState ^. balanceAccountStateL
 *   guard (balanceCompact /= mempty)
 *   Just $ fromCompact balanceCompact
 * ...
 * failOnJust checkStakeKeyHasZeroRewardBalance
 *   (injectFailure . StakeKeyHasNonZeroAccountBalanceDELEG)
 * }</pre>
 *
 * <p>The balance it reads is the one this transaction's own withdrawals left: LEDGER drains the
 * accounts before it runs CERTS ({@code Rules/Ledger.hs:399-410}, {@code drainAccounts withdrawals}
 * then {@code trans @(EraRule "CERTS" era)}; up to protocol version 10 the same drain sits at the
 * base of CERTS, {@code Rules/Certs.hs:232-250}). So withdrawing the whole balance and
 * deregistering in one transaction is the valid way out.
 *
 * <p>The mempool never read the balance on this path. A deregistration with no withdrawal was
 * admitted whatever the account held, and one admitted at balance zero stayed held after the epoch
 * boundary credited the account. Either is a block every stock node refuses.
 */
final class Regression_a16_deregistration_with_a_reward_balance {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long FEE = 1_000_000L;
  private static final long INPUT = 11_000_000L;
  private static final long REWARDS = 700L;
  private static final ProtocolParams PP = new ProtocolParams(0, 0, KEY_DEPOSIT, 0);

  private static final Credential STAKE = Credential.keyHash(MempoolTxs.keyHash(0x33));

  // ---------------------------------------------------------------------------------------------
  // (−) a balance is left behind
  // ---------------------------------------------------------------------------------------------

  /** (−) The account holds 700 and the transaction withdraws nothing. */
  @Test
  void aDeregistrationOfAnAccountWithABalanceIsRefusedAtAdmission() {
    Transaction.Input in = input(1);
    TipAccounts tip = new TipAccounts().account(STAKE, REWARDS);

    assertFalse(
        mempool(tip, in).add(held(unreg(1, in, 0))),
        "the account still holds its rewards: StakeKeyHasNonZeroAccountBalanceDELEG");
  }

  /**
   * (−) Admitted at balance zero, then the epoch boundary credits the account. Upstream's mempool
   * re-applies the held deregistration to the new state and refuses it.
   */
  @Test
  void aHeldDeregistrationIsDroppedOnceTheAccountIsCredited() {
    Transaction.Input in = input(2);
    TipAccounts tip = new TipAccounts().account(STAKE, 0);
    Mempool mempool = mempool(tip, in);
    assertTrue(mempool.add(held(unreg(2, in, 0))), "valid while the account is empty");

    tip.account(STAKE, REWARDS); // the reward update at the boundary
    mempool.revalidate();

    assertTrue(mempool.snapshot().isEmpty(), "the account holds a balance at the tip now");
  }

  /** (−) The same credit between the last revalidation and the forge. */
  @Test
  void aDeregistrationIsNotPackedOnceTheAccountIsCredited() {
    Transaction.Input in = input(3);
    TipAccounts tip = new TipAccounts().account(STAKE, 0);
    Mempool mempool = mempool(tip, in);
    assertTrue(mempool.add(held(unreg(3, in, 0))));
    List<Mempool.Tx> held = mempool.snapshot();

    tip.account(STAKE, REWARDS);

    assertTrue(
        Mempool.retainForgeable(held, held, tip, mempool.forgeValidationState()).isEmpty(),
        "a deregistration that strands a reward balance must not be signed into a block");
  }

  /**
   * (−) The packed subset is not the held set: the withdrawal that emptied the account is held, but
   * the body carries only the deregistration that relied on it.
   */
  @Test
  void aDeregistrationIsNotPackedWithoutTheHeldWithdrawalThatEmptiedItsAccount() {
    Transaction.Input first = input(4);
    Transaction.Input second = input(5);
    TipAccounts tip = new TipAccounts().account(STAKE, REWARDS);
    Mempool mempool = mempool(tip, first, second);
    Mempool.Tx withdrawal = held(withdraw(4, first, REWARDS));
    Mempool.Tx deregistration = held(unreg(5, second, 0));
    assertTrue(mempool.add(withdrawal));
    assertTrue(mempool.add(deregistration), "behind the held withdrawal the account is empty");
    List<Mempool.Tx> held = mempool.snapshot();

    assertTrue(
        Mempool.retainForgeable(held, List.of(deregistration), tip, mempool.forgeValidationState())
            .isEmpty(),
        "without the withdrawal in the body, the account still holds its rewards");
    assertEquals(
        2, Mempool.retainForgeable(held, held, tip, mempool.forgeValidationState()).size());
  }

  // ---------------------------------------------------------------------------------------------
  // (+) the valid neighbours
  // ---------------------------------------------------------------------------------------------

  /** (+) Withdrawing the whole balance and deregistering in one transaction is the way out. */
  @Test
  void withdrawingTheBalanceAndDeregisteringInOneTransactionIsAdmittedKeptAndPacked() {
    Transaction.Input in = input(6);
    TipAccounts tip = new TipAccounts().account(STAKE, REWARDS);
    Mempool mempool = mempool(tip, in);

    assertTrue(mempool.add(held(unreg(6, in, REWARDS))));
    mempool.revalidate();
    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(1, held.size());
    assertEquals(
        1, Mempool.retainForgeable(held, held, tip, mempool.forgeValidationState()).size());
  }

  /** (+) An account with no balance deregisters without a withdrawal. */
  @Test
  void aDeregistrationOfAnEmptyAccountIsAdmittedKeptAndPacked() {
    Transaction.Input in = input(7);
    TipAccounts tip = new TipAccounts().account(STAKE, 0);
    Mempool mempool = mempool(tip, in);

    assertTrue(mempool.add(held(unreg(7, in, 0))));
    mempool.revalidate();
    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(1, held.size());
    assertEquals(
        1, Mempool.retainForgeable(held, held, tip, mempool.forgeValidationState()).size());
  }

  /**
   * (+) A followed block is not judged by this rule. Verdicts on blocks stay logged only, and a
   * tightening there needs a history replay first: it would trust bean's own reward balances.
   */
  @Test
  void aFollowedBlockIsNotJudgedByThisRule() {
    Transaction.Input in = input(8);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(INPUT));
    LedgerValidator blockPath = new LedgerValidator(utxo, PP);
    blockPath.setRewardAccounts(new TipAccounts().account(STAKE, REWARDS));
    ConwayBlockBody.BlockTransaction inBlock =
        new ConwayBlockBody.BlockTransaction(
            unreg(8, in, 0), filled(10, 0), noWits(), filled(10, 0), null, true);

    blockPath.beginBlock();
    assertDoesNotThrow(() -> blockPath.applyBlockTransaction(inBlock));
  }

  // ---------------------------------------------------------------------------------------------
  // fixture
  // ---------------------------------------------------------------------------------------------

  /** The registered accounts at the tip, as the test moves them: credential to reward balance. */
  private static final class TipAccounts implements RewardAccountView {
    private final Map<Credential, Long> registered = new HashMap<>();
    private long version;

    TipAccounts account(Credential credential, long balance) {
      registered.put(credential, balance);
      version++;
      return this;
    }

    @Override
    public Accounts lookup(Collection<Credential> credentials) {
      Set<Credential> queried = new LinkedHashSet<>(credentials);
      Map<Credential, Long> resolved = new HashMap<>();
      for (Credential credential : queried) {
        if (registered.containsKey(credential)) {
          resolved.put(credential, registered.get(credential));
        }
      }
      return new Accounts(queried, resolved, version);
    }

    @Override
    public long accountsVersion() {
      return version;
    }
  }

  /** A full-validation mempool over {@code inputs}, judging accounts from {@code tip}. */
  private static Mempool mempool(TipAccounts tip, Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(INPUT));
    }
    Mempool mempool = new Mempool(utxo, PP, -1, 1 << 20);
    mempool.setRewardAccounts(tip);
    return mempool;
  }

  /**
   * {@code unreg_cert} (tag 8) of {@link #STAKE} refunding {@code keyDeposit}, withdrawing {@code
   * withdrawn} from its reward account first (no withdrawal when zero).
   */
  private static Transaction unreg(int seed, Transaction.Input in, long withdrawn) {
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            0,
            KEY_DEPOSIT,
            List.of(new Cert.UnRegStaking(STAKE, OptionalLong.of(KEY_DEPOSIT))));
    return tx(seed, in, INPUT + KEY_DEPOSIT + withdrawn - FEE, certs, withdrawn);
  }

  /** A withdrawal of {@code withdrawn} from {@link #STAKE}'s reward account, nothing else. */
  private static Transaction withdraw(int seed, Transaction.Input in, long withdrawn) {
    return tx(seed, in, INPUT + withdrawn - FEE, Certificates.NONE, withdrawn);
  }

  private static Transaction tx(
      int seed, Transaction.Input in, long out, Certificates certs, long withdrawn) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(STAKE.hash(), 0, rewardAccount, 1, 28);
    return new Transaction(
        Blake2b.hash256(new byte[] {0x50, 0x16, (byte) seed}),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(out))),
        FEE,
        withdrawn,
        0L,
        certs,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1L,
        List.of(),
        withdrawn == 0 ? List.of() : List.of(new Transaction.Withdrawal(rewardAccount, withdrawn)));
  }

  private static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }

  private static WitnessSet noWits() {
    return new WitnessSet(List.of());
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
