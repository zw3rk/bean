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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * ZD126: {@code LedgerValidator.openAccountsPass} is "the only supported way" to build the
 * credential union of a pass, and the pass is held to it: {@code registeredAccount} refuses a
 * stake certificate whose credential the snapshot did not resolve ({@code covers}). Its union held
 * the withdrawal and direct-deposit accounts only, where the mempool's and the forge-retention
 * unions also add the stake credentials of the certificates ({@code collectStakeCredentials}).
 */
final class Regression_zd126_open_accounts_pass_covers_stake_certificates {

  private static final Credential STAKE = Credential.keyHash(filled(28, 0x44));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A view that registers nothing and records what it was asked about. */
  private static final class RecordingView implements RewardAccountView {
    final Set<Credential> asked = new HashSet<>();

    @Override
    public Accounts lookup(Collection<Credential> credentials) {
      asked.addAll(credentials);
      return new Accounts(Set.copyOf(credentials), Map.of(), 1L);
    }

    @Override
    public long accountsVersion() {
      return 1L;
    }
  }

  private static Transaction txWith(Cert... certs) {
    return new Transaction(
        filled(32, 0x5A),
        List.of(new Transaction.Input(filled(32, 1), 0)),
        List.of(),
        0,
        0,
        0,
        new Certificates(0, 0, false, 0, 0, List.of(certs)),
        Transaction.Collateral.NONE);
  }

  /** (−) A pass over a registration certificate resolves the credential it is judged against. */
  @Test
  void theUnionCoversTheStakeCredentialsOfCertificates() {
    RecordingView view = new RecordingView();
    Cert registration = new Cert.RegStaking(STAKE, java.util.OptionalLong.of(2_000_000));
    RewardAccountView.Overlay pass =
        LedgerValidator.openAccountsPass(view, List.of(txWith(registration)));
    assertNotNull(pass);
    assertTrue(pass.covers(STAKE));
    assertTrue(view.asked.contains(STAKE));
  }

  /** (−) The same for a deregistration and a delegation. */
  @Test
  void theUnionCoversEveryCertificateKindTheRegistrationRulesJudge() {
    for (Cert cert :
        List.of(
            new Cert.UnRegStaking(STAKE, java.util.OptionalLong.of(2_000_000)),
            new Cert.DelegStaking(STAKE, new Cert.Delegatee.Stake(filled(28, 0x61))))) {
      RewardAccountView.Overlay pass =
          LedgerValidator.openAccountsPass(new RecordingView(), List.of(txWith(cert)));
      assertNotNull(pass, cert.getClass().getSimpleName());
      assertTrue(pass.covers(STAKE), cert.getClass().getSimpleName());
    }
  }

  /** (+) A transaction that names no account still builds no pass. */
  @Test
  void aTransactionWithoutAccountsOrCertificatesBuildsNoPass() {
    assertNull(LedgerValidator.openAccountsPass(new RecordingView(), List.of(txWith())));
    assertFalse(new RecordingView().asked.contains(STAKE));
  }
}
