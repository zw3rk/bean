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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.DRepDelegatorChange;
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
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS11: {@code unreg_drep} clears every delegator of that DRep before a later transaction in the
 * same block is judged. cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/GovCert.hs:244-254}:
 *
 * <pre>{@code
 * clearDRepDelegations delegs accountsMap =
 *   foldr (Map.adjust (dRepDelegationAccountStateL .~ Nothing)) accountsMap delegs
 * }</pre>
 */
final class Regression_ws11_drep_delegators {

  private static final Credential DREP = Credential.keyHash(filled(28, 0xD1));
  private static final Credential STAKER = Credential.keyHash(filled(28, 0x33));
  private static final Transaction.Input FIRST = input(0x01);
  private static final Transaction.Input SECOND = input(0x02);
  private static final long COIN = 2_000_000L;

  @Test
  void unregDrepClearsDelegatorsBeforeTheNextTx() {
    LedgerValidator v = validator();
    v.setBlockEnforce(MonitoredRule.WITHDRAWALS_DELEGATED, true);
    v.applyBlockTransaction(block(0x11, FIRST, unreg(DREP)));
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(block(0x12, SECOND, Certificates.NONE)));
    assertEquals(
        ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep.class,
        rejected.structuredError().orElseThrow().getClass());
  }

  @Test
  void unregDropsTheSetAndRollbackRestoresIt() {
    LedgerState s = new LedgerState();
    s.enableJournal(10);
    s.seedDRepDelegators(Map.of(DREP, Set.of(STAKER)));
    s.beginBlock(new LedgerPoint(2, filled(32, 2)));
    s.applyStakeCerts(only(new DRepDelegatorChange.DropDRep(DREP)));
    s.commitBlock();
    assertTrue(s.delegatorsOf(DREP).isEmpty());
    assertTrue(s.drepDelegationCleared(STAKER));

    s.rollbackTo(new LedgerPoint(0, filled(32, 0)));
    assertEquals(Set.of(STAKER), s.delegatorsOf(DREP));
    assertFalse(s.drepDelegationCleared(STAKER));
  }

  @Test
  void aClearedDelegatorFailsTheNextValidator() {
    LedgerState s = new LedgerState();
    s.seedDRepDelegators(Map.of(DREP, Set.of(STAKER)));
    s.applyStakeCerts(only(new DRepDelegatorChange.DropDRep(DREP)));
    LedgerValidator v = validator();
    v.setDRepDelegatorIndex(index(s));
    v.setBlockEnforce(MonitoredRule.WITHDRAWALS_DELEGATED, true);
    assertThrows(
        ValidationException.class,
        () -> v.applyBlockTransaction(block(0x12, SECOND, Certificates.NONE)));
  }

  @Test
  void anEmptyRestoreDoesNotMeanNobodyDelegates() {
    LedgerState seeded = new LedgerState();
    seeded.seedDRepDelegators(Map.of(DREP, Set.of(STAKER)));
    seeded.applyStakeCerts(only(new DRepDelegatorChange.DropDRep(DREP)));
    LedgerState restored = new LedgerState();
    restored.restore(seeded.snapshot());
    assertFalse(restored.drepDelegationCleared(STAKER));
    assertTrue(restored.delegatorsOf(DREP).isEmpty());

    LedgerValidator v = validator();
    v.setDRepDelegatorIndex(index(restored));
    v.setBlockEnforce(MonitoredRule.WITHDRAWALS_DELEGATED, true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(0x12, SECOND, Certificates.NONE)));
  }

  private static StakeDelegationCerts.TxStakeCerts only(DRepDelegatorChange change) {
    return new StakeDelegationCerts.TxStakeCerts(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        Map.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(change));
  }

  private static LedgerValidator.DRepDelegatorIndex index(LedgerState s) {
    return new LedgerValidator.DRepDelegatorIndex() {
      @Override
      public Set<Credential> delegatorsOf(Credential drep) {
        return s.delegatorsOf(drep);
      }

      @Override
      public boolean cleared(Credential staker) {
        return s.drepDelegationCleared(staker);
      }
    };
  }

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(FIRST, UtxoEntry.ofCoin(COIN));
    utxo.put(SECOND, UtxoEntry.ofCoin(COIN));
    LedgerValidator v = new LedgerValidator(utxo, null, 0);
    v.setProtocolMajor(10);
    v.setRewardAccounts(zero(Set.of(STAKER)));
    v.setDRepDelegations(STAKER::equals);
    v.setDRepDelegatorIndex(
        new LedgerValidator.DRepDelegatorIndex() {
          @Override
          public Set<Credential> delegatorsOf(Credential drep) {
            return DREP.equals(drep) ? Set.of(STAKER) : Set.of();
          }

          @Override
          public boolean cleared(Credential staker) {
            return false;
          }
        });
    return v;
  }

  private static Certificates unreg(Credential drep) {
    return new Certificates(0, 0, false, 0, 0, List.of(new Cert.UnRegDRep(drep, 0)));
  }

  private static ConwayBlockBody.BlockTransaction block(
      int id, Transaction.Input in, Certificates certs) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(STAKER.hash(), 0, account, 1, 28);
    byte[] address = new byte[29];
    address[0] = 0x60;
    Transaction tx =
        new Transaction(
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
            -1,
            List.of(),
            id == 0x12 ? List.of(new Transaction.Withdrawal(account, 0)) : List.of());
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(8, id), new WitnessSet(List.of()), filled(4, id), null, true);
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

  private static Transaction.Input input(int b) {
    return new Transaction.Input(filled(32, b), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
