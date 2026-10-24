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

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Atomic, targeted projection of validation-relevant certificate state.
 *
 * <p>The registered stake-credential population is too large to copy for every admission or block.
 * A validation pass therefore names the credentials and pool ids it can inspect, and the live state
 * owner resolves that union under one synchronization boundary. The returned immutable {@link
 * CertState} is the exact parent state onto which the pass folds accepted transactions in order.
 */
@FunctionalInterface
public interface CertStateSource {

  /** Return one parent-state snapshot covering every requested credential and pool, or null. */
  CertState snapshot(Collection<Credential> credentials, Collection<String> poolIds);

  /**
   * Credentials whose parent state can affect these transactions: stake credentials (membership and
   * deposit) and, since L-REFUND-DREPSEED, DRep credentials (the recorded deposit a {@code
   * unreg_drep_cert} must refund exactly). One collection serves both: a projection resolves each
   * requested credential against the stake and the DRep records independently.
   */
  static Set<Credential> credentialsFor(Collection<Transaction> transactions) {
    Set<Credential> credentials = new LinkedHashSet<>();
    for (Transaction tx : transactions) {
      for (Cert cert : tx.certificates().certs()) {
        switch (cert) {
          case Cert.RegStaking registration -> credentials.add(registration.stake());
          case Cert.RegDeleg registration -> credentials.add(registration.stake());
          case Cert.UnRegStaking deregistration -> credentials.add(deregistration.stake());
          case Cert.RegDRep registration -> credentials.add(registration.drep());
          case Cert.UnRegDRep deregistration -> credentials.add(deregistration.drep());
          default -> {
            // Other certificate kinds do not change stake-account registration membership.
          }
        }
      }
      for (Governance.ProposalProcedure proposal : tx.governanceProposals()) {
        Credential credential = Addresses.rewardAccountCredential(proposal.rewardAccount());
        if (credential != null) {
          credentials.add(credential);
        }
        // GOV23-1: a TreasuryWithdrawals action pays its beneficiary accounts, so their
        // registration is judged too — project every beneficiary credential as well.
        if (proposal.action() instanceof Governance.GovAction.TreasuryWithdrawals withdrawals) {
          for (byte[] target : withdrawals.rewardAccounts()) {
            Credential beneficiary = Addresses.rewardAccountCredential(target);
            if (beneficiary != null) {
              credentials.add(beneficiary);
            }
          }
        }
      }
    }
    return credentials;
  }

  /** Pool ids whose parent membership can affect deposit accounting in these transactions. */
  static Set<String> poolIdsFor(Collection<Transaction> transactions) {
    Set<String> poolIds = new LinkedHashSet<>();
    for (Transaction tx : transactions) {
      for (Cert cert : tx.certificates().certs()) {
        if (cert instanceof Cert.PoolRegister registration) {
          poolIds.add(java.util.HexFormat.of().formatHex(registration.poolId()));
        }
      }
    }
    return poolIds;
  }

  /** Adapt a fixed immutable state, primarily for tests and already-forked candidate state. */
  static CertStateSource fixed(CertState state) {
    return (credentials, poolIds) -> state;
  }
}
