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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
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
 * <b>ISVALID-GAPS item 2</b>: {@code validateWithdrawalsDelegated} was not implemented.
 * cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Ledger.hs:390-398}, on the Phase2Valid arm
 * of LEDGER:
 *
 * <pre>{@code
 * unless (hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL)) $
 *   runTest $ validateWithdrawalsDelegated accounts tx
 * }</pre>
 *
 * with {@code accounts} taken before CERTS. Every key-hash withdrawal account must be registered
 * and DRep-delegated. Script accounts are exempt (not exercised here: they need a script witness).
 * Protocol version 9 (bootstrap) is exempt, and Dijkstra removed the rule. Admission enforces it.
 * The block path counts and logs a violation ({@link MonitoredRule#WITHDRAWALS_DELEGATED}) and
 * rejects only when that rule is enforced.
 */
final class Regression_isvalid_gaps_withdrawals_delegated {

  private static final Credential KEY = Credential.keyHash(filled(28, 0x11));
  private static final Credential DELEGATED = Credential.keyHash(filled(28, 0x33));

  private static final Transaction.Input FIRST = input(0x01);
  private static final Transaction.Input SECOND = input(0x02);
  private static final Transaction.Input COLLATERAL = input(0x03);
  private static final long FUNDED = 10_000_000L;

  // ---- admission: enforced -------------------------------------------------------------------

  @Test
  void admissionRejectsAKeyHashWithdrawalWithoutADRepDelegation() {
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(10).applyTransaction(tx(0x51, FIRST, KEY, Certificates.NONE), wits()));
    ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep err =
        assertInstanceOf(
            ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep.class,
            rejected.structuredError().orElse(null),
            rejected.getMessage());
    assertEquals(1, err.stakeKeyHashes().size());
    assertArrayEquals(KEY.hash(), err.stakeKeyHashes().get(0));
  }

  @Test
  void admissionAcceptsADelegatedAccount() {
    Transaction tx = tx(0x52, FIRST, DELEGATED, Certificates.NONE);
    assertDoesNotThrow(() -> validator(10).applyTransaction(tx, wits()));
  }

  @Test
  void theBootstrapPhaseAndDijkstraAreExempt() {
    assertDoesNotThrow(
        () -> validator(9).applyTransaction(tx(0x54, FIRST, KEY, Certificates.NONE), wits()),
        "unless (hardforkConwayBootstrapPhase pv)");
    assertDoesNotThrow(
        () -> validator(12).applyTransaction(tx(0x55, FIRST, KEY, Certificates.NONE), wits()),
        "WdrlNotDelegatedToDRep has been removed in Dijkstra");
  }

  @Test
  void delegatingInTheSameTransactionIsTooLate() {
    assertThrows(
        ValidationException.class,
        () -> validator(10).applyTransaction(tx(0x56, FIRST, KEY, voteDeleg(KEY)), wits()),
        "the rule reads the accounts before CERTS");
  }

  // ---- block path: counted, and rejected only when enforced -------------------------------------

  @Test
  void theBlockPathCountsAChainValidViolationAndAppliesTheTx() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): WITHDRAWALS_DELEGATED now enforces by
    // default (MonitoredRule.DEFAULT_ENFORCED); this test's own intent is the count-only path, so
    // it selects that explicitly instead of relying on the old implicit default.
    LedgerValidator v = validator(10);
    v.setBlockEnforce(MonitoredRule.WITHDRAWALS_DELEGATED, false);
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(blockTx(tx(0x61, FIRST, KEY, Certificates.NONE), true)));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.WITHDRAWALS_DELEGATED));
    assertFalse(v.contains(FIRST), "the chain-valid tx applied");
  }

  @Test
  void theBlockPathRejectsAChainValidViolationWhenEnforced() {
    LedgerValidator v = validator(10);
    v.setBlockEnforce(MonitoredRule.WITHDRAWALS_DELEGATED, true);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(blockTx(tx(0x62, FIRST, KEY, Certificates.NONE), true)));
    assertInstanceOf(
        ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep.class,
        rejected.structuredError().orElse(null));
  }

  @Test
  void aChainInvalidTxIsNotJudged() {
    LedgerValidator v = validator(10);
    v.setBlockEnforce(MonitoredRule.WITHDRAWALS_DELEGATED, true);
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(blockTx(tx(0x63, FIRST, KEY, Certificates.NONE), false)),
        "upstream runs validateWithdrawalsDelegated on the Phase2Valid arm only");
  }

  @Test
  void anEarlierTransactionsVoteDelegationCountsForALaterOne() {
    LedgerValidator v = validator(10);
    v.setBlockEnforce(MonitoredRule.WITHDRAWALS_DELEGATED, true);
    v.applyBlockTransaction(blockTx(tx(0x64, FIRST, DELEGATED, voteDeleg(KEY)), true));
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(blockTx(tx(0x65, SECOND, KEY, Certificates.NONE), true)));
  }

  @Test
  void anEarlierTransactionsDeregistrationRemovesTheDelegation() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): WITHDRAWALS_DELEGATED now enforces by
    // default; this test's own intent is the count-only path, so it selects that explicitly.
    LedgerValidator v = validator(10);
    v.setBlockEnforce(MonitoredRule.WITHDRAWALS_DELEGATED, false);
    Certificates unreg =
        new Certificates(
            0, 0, false, 0, 0, List.of(new Cert.UnRegStaking(DELEGATED, OptionalLong.empty())));
    v.applyBlockTransaction(blockTx(tx(0x66, FIRST, DELEGATED, unreg), true));
    assertEquals(
        0,
        v.monitoredDivergenceCount(MonitoredRule.WITHDRAWALS_DELEGATED),
        "its own deregistration is a certificate, applied after the rule");
    v.applyBlockTransaction(blockTx(tx(0x67, SECOND, DELEGATED, Certificates.NONE), true));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.WITHDRAWALS_DELEGATED));
  }

  @Test
  void anUnwiredViewIsNotAViolation() {
    LedgerValidator v = validator(10);
    v.setDRepDelegations(null);
    assertDoesNotThrow(() -> v.applyTransaction(tx(0x68, FIRST, KEY, Certificates.NONE), wits()));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static LedgerValidator validator(int protocolMajor) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(FIRST, UtxoEntry.ofCoin(FUNDED));
    utxo.put(SECOND, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator v = new LedgerValidator(utxo);
    v.setProtocolMajor(protocolMajor);
    v.setRewardAccounts(zeroBalanceAccounts(Set.of(KEY, DELEGATED)));
    v.setDRepDelegations(DELEGATED::equals);
    return v;
  }

  private static Certificates voteDeleg(Credential staker) {
    return new Certificates(
        0,
        0,
        false,
        0,
        0,
        List.of(
            new Cert.DelegStaking(staker, new Cert.Delegatee.Vote(new Cert.DRep.AlwaysAbstain()))));
  }

  /** Spends {@code in}, withdraws 0 from {@code account}'s reward account, pays it all out. */
  private static Transaction tx(int id, Transaction.Input in, Credential account, Certificates c) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0; // a testnet reward account with a key-hash credential
    System.arraycopy(account.hash(), 0, rewardAccount, 1, 28);
    return new Transaction(
        filled(32, id),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(FUNDED))),
        0,
        0,
        0,
        c,
        new Transaction.Collateral(List.of(COLLATERAL), null, 0),
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(new Transaction.Withdrawal(rewardAccount, 0)));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), wits(), filled(10, 0), null, valid);
  }

  private static WitnessSet wits() {
    return new WitnessSet(List.of());
  }

  /** Every listed credential registered with a 0 balance, which a 0 withdrawal drains exactly. */
  private static RewardAccountView zeroBalanceAccounts(Set<Credential> registered) {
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

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
