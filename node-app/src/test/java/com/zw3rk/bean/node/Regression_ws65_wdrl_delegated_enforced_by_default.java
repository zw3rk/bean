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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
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
 * WS65 addendum (2026-10-01): {@link MonitoredRule#WITHDRAWALS_DELEGATED} is now enforced on the
 * block path <b>without any property set</b> — the owner-decision flip from ISVALID-ENFORCE. The
 * fixture mirrors {@code Regression_isvalid_gaps_withdrawals_delegated}'s key-hash,
 * not-DRep-delegated withdrawal, built at the {@link BlockValidator} layer so the structured
 * rejection line (WS64) is observable end-to-end.
 */
final class Regression_ws65_wdrl_delegated_enforced_by_default {

  private static final Credential KEY = Credential.keyHash(filled(28, 0x11));
  private static final long FUNDED = 10_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Spends {@code in}, withdraws 0 from {@code KEY}'s (undelegated) reward account. */
  private static Transaction tx(int id, Transaction.Input in) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0; // a testnet reward account with a key-hash credential
    System.arraycopy(KEY.hash(), 0, rewardAccount, 1, 28);
    return new Transaction(
        filled(32, id),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(FUNDED))),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(), null, 0),
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(new Transaction.Withdrawal(rewardAccount, 0)));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
  }

  /** {@link #KEY} registered with a 0 balance, which a 0 withdrawal drains exactly. */
  private static RewardAccountView zeroBalanceAccount() {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          if (c != null) {
            queried.add(c);
            if (KEY.equals(c)) {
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

  private static BlockValidator validatorOver(Transaction.Input spent) {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(spent, UtxoEntry.ofCoin(FUNDED));
    BlockValidator v = new BlockValidator(live, null, -1, true);
    v.setRewardAccounts(zeroBalanceAccount());
    v.setDRepDelegations(c -> false); // KEY is never delegated
    v.setEnactedProtocolMajor(() -> 10); // the rule binds from protocol major 10
    return v;
  }

  @Test
  void theBlockPathRejectsAnUndelegatedWithdrawalWithNoPropertySet() {
    assertNull(
        System.getProperty(MonitoredRule.WITHDRAWALS_DELEGATED.property()),
        "this test proves the DEFAULT, not an opt-in — no property may be set");
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    BlockValidator v = validatorOver(spent);
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx(0x61, spent))));

    ValidationException rejected =
        assertThrows(ValidationException.class, () -> v.check(10, filled(32, 0x77), body));
    assertEquals(MonitoredRule.WITHDRAWALS_DELEGATED.name(), v.lastRejectionCause().orElseThrow());
    assertTrue(
        rejected.getMessage().contains("cause=" + MonitoredRule.WITHDRAWALS_DELEGATED.name()),
        rejected.getMessage());
    assertTrue(
        rejected.getMessage().contains("-D" + MonitoredRule.WITHDRAWALS_DELEGATED.property()),
        rejected.getMessage());
  }

  @Test
  void theKillSwitchStillRevertsToCountOnly() {
    String property = MonitoredRule.WITHDRAWALS_DELEGATED.property();
    System.setProperty(property, "false");
    try {
      Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
      BlockValidator v = validatorOver(spent);
      ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx(0x62, spent))));
      assertTrue(
          v.check(10, filled(32, 0x78), body),
          "monitor-only: the per-rule switch is off, so the violation never reaches"
              + " BlockValidator's own divergence list (it is counted inside LedgerValidator)");
      assertEquals(
          1,
          v.monitoredDivergenceCount(MonitoredRule.WITHDRAWALS_DELEGATED),
          "but it is still counted, via absorbMonitored");
    } finally {
      System.clearProperty(property);
    }
  }
}
