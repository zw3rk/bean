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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.BlockValidator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * #204 — {@link BlockValidator} validates a block's transactions <b>sequentially through one
 * pass-local reward-account overlay</b>, not against independent snapshots.
 *
 * <p>This is the followed-block arm of the same rule the mempool enforces on admission. It matters
 * for two different reasons at once:
 *
 * <ul>
 *   <li><b>Agreement.</b> A block bean follows may legitimately contain a registration followed by a
 *       withdrawal from that account, or a drain followed by a 0-lovelace withdrawal. Judged against
 *       one frozen pre-block snapshot those look invalid, and bean would report a divergence against
 *       a block the network accepted — noise at best, a halted enforce-mode follower at worst.
 *   <li><b>Detection.</b> Conversely a block where two transactions both drain the same balance is
 *       genuinely invalid, and only the overlay can see it.
 * </ul>
 *
 * <p>Both directions are pinned below, because a checker that reports everything and one that
 * reports nothing are equally useless.
 */
final class Regression_204_block_validator_sequential_overlay {

  private static final byte[] STAKE = filled(28, 0x77);
  private static final Credential CREDENTIAL = Credential.keyHash(STAKE);
  private static final long BALANCE = 500_000L;

  // ---- (-) two transactions cannot both drain the same balance ---------------

  @Test
  void secondDrainOfTheSameAccountIsADivergence() {
    Transaction.Input inA = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x02), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(inA, UtxoEntry.ofCoin(1_000_000));
    live.put(inB, UtxoEntry.ofCoin(1_000_000));

    // Each alone is a perfect drain of the on-chain 500_000. Only the overlay knows the first
    // already emptied the account.
    Transaction first = withdrawTx(0x11, inA, BALANCE, 1_400_000, 100_000);
    Transaction second = withdrawTx(0x22, inB, BALANCE, 1_400_000, 100_000);

    List<String> diverge = validator(live).divergences(10, body(first, second));

    assertEquals(1, diverge.size(), "exactly the second transaction diverges: " + diverge);
    assertTrue(
        diverge.get(0).contains("does not drain its reward account")
            && diverge.get(0).contains("the account holds 0"),
        "the second is judged against the post-drain overlay balance: " + diverge.get(0));
  }

  // ---- (+) a drain then a 0-lovelace withdrawal is VALID and must not warn ---

  @Test
  void zeroWithdrawalAfterADrainIsNotADivergence() {
    Transaction.Input inA = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x02), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(inA, UtxoEntry.ofCoin(1_000_000));
    live.put(inB, UtxoEntry.ofCoin(1_000_000));

    // Draining a registered-but-empty account with 0 lovelace is exactly what upstream permits —
    // and against a frozen pre-block snapshot it would look like a 0-vs-500_000 mismatch.
    Transaction drain = withdrawTx(0x11, inA, BALANCE, 1_400_000, 100_000);
    Transaction zero = withdrawTx(0x22, inB, 0, 900_000, 100_000);

    assertEquals(
        List.of(),
        validator(live).divergences(10, body(drain, zero)),
        "the follower must agree with a block the network accepts");
  }

  // ---- one atomic resolution for the whole block ----------------------------

  @Test
  void theWholeBlockResolvesAccountsExactlyOnce() {
    Transaction.Input inA = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x02), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(inA, UtxoEntry.ofCoin(1_000_000));
    live.put(inB, UtxoEntry.ofCoin(1_000_000));

    RecordingView accounts = new RecordingView(Map.of(CREDENTIAL, BALANCE));
    BlockValidator v = new BlockValidator(live, null, -1);
    v.setRewardAccounts(accounts);
    v.divergences(
        10,
        body(
            withdrawTx(0x11, inA, BALANCE, 1_400_000, 100_000),
            withdrawTx(0x22, inB, 0, 900_000, 100_000)));

    assertEquals(
        1,
        accounts.lookups.size(),
        "resolving per transaction would let a followed block land mid-block and judge two"
            + " transactions of ONE block at two different ledger instants");
    assertEquals(Set.of(CREDENTIAL), accounts.lookups.get(0));
  }

  // ---- a withdrawal-free block never touches the view -----------------------

  @Test
  void withdrawalFreeBlockNeverConsultsTheView() {
    Transaction.Input in = new Transaction.Input(filled(32, 0x01), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(in, UtxoEntry.ofCoin(1_000_000));

    RecordingView accounts = new RecordingView(Map.of(CREDENTIAL, BALANCE));
    BlockValidator v = new BlockValidator(live, null, -1);
    v.setRewardAccounts(accounts);

    Transaction plain =
        tx(0x33, List.of(in), List.of(out(900_000)), 100_000, 0, List.of());
    assertEquals(List.of(), v.divergences(10, body(plain)));
    assertTrue(accounts.lookups.isEmpty(), "the common case must not pay for the rule");
  }

  // ---- fixtures --------------------------------------------------------------

  private static BlockValidator validator(Map<Transaction.Input, UtxoEntry> live) {
    BlockValidator v = new BlockValidator(live, null, -1);
    v.setRewardAccounts(new RecordingView(Map.of(CREDENTIAL, BALANCE)));
    return v;
  }

  private static ConwayBlockBody body(Transaction... txs) {
    List<ConwayBlockBody.BlockTransaction> bts = new ArrayList<>();
    for (Transaction tx : txs) {
      bts.add(
          new ConwayBlockBody.BlockTransaction(
              tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true));
    }
    return new ConwayBlockBody(bts);
  }

  /** A tx spending {@code in}, withdrawing {@code withdrawal}: {@code in + w == out + fee}. */
  private static Transaction withdrawTx(
      int tag, Transaction.Input in, long withdrawal, long out, long fee) {
    return tx(
        tag,
        List.of(in),
        List.of(out(out)),
        fee,
        withdrawal,
        List.of(new Transaction.Withdrawal(rewardAddress(), withdrawal)));
  }

  private static Transaction.Output out(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  private static Transaction tx(
      int tag,
      List<Transaction.Input> inputs,
      List<Transaction.Output> outputs,
      long fee,
      long withdrawals,
      List<Transaction.Withdrawal> withdrawalEntries) {
    return new Transaction(
        Blake2b.hash256(new byte[] {(byte) tag}),
        inputs,
        outputs,
        fee,
        withdrawals,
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
        withdrawalEntries,
        List.of(),
        false,
        new Governance.TxGovernance(List.of(), Map.of()));
  }

  /** {@code 0xE0 || stake key hash} — a testnet key-hash reward account. */
  private static byte[] rewardAddress() {
    byte[] addr = new byte[29];
    addr[0] = (byte) 0xE0;
    System.arraycopy(STAKE, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A {@link RewardAccountView} that records every batch it is asked to resolve. */
  private static final class RecordingView implements RewardAccountView {
    private final Map<Credential, Long> balances;
    final List<Set<Credential>> lookups = new ArrayList<>();

    RecordingView(Map<Credential, Long> balances) {
      this.balances = new HashMap<>(balances);
    }

    @Override
    public Accounts lookup(Collection<Credential> credentials) {
      lookups.add(new LinkedHashSet<>(credentials));
      Map<Credential, Long> resolved = new HashMap<>();
      for (Credential c : credentials) {
        Long b = balances.get(c);
        if (b != null) {
          resolved.put(c, b);
        }
      }
      return new Accounts(new LinkedHashSet<>(credentials), resolved, 3L);
    }

    @Override
    public long accountsVersion() {
      return 3L;
    }
  }
}
