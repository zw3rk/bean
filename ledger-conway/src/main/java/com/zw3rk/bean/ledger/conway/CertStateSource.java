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
          case Cert.RegDeleg registration -> {
            credentials.add(registration.stake());
            addDelegateeDRep(credentials, registration.delegatee());
          }
          // NDC-4 DELEG: a delegation is judged against its delegator's registration and its
          // delegatee DRep's, so both are requested; a credential nobody asked about reads as
          // unregistered.
          case Cert.DelegStaking delegation -> {
            credentials.add(delegation.stake());
            addDelegateeDRep(credentials, delegation.delegatee());
          }
          case Cert.UnRegStaking deregistration -> credentials.add(deregistration.stake());
          case Cert.RegDRep registration -> credentials.add(registration.drep());
          case Cert.UnRegDRep deregistration -> credentials.add(deregistration.drep());
          // ZD123: an update_drep is judged against its DRep's registration
          // (LedgerValidator.requireDRepRegistrations), so the projection must answer for it.
          case Cert.UpdateDRep update -> credentials.add(update.drep());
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
        // NDC-4: TreasuryWithdrawalReturnAccountsDoNotExist asks whether each withdrawal target
        // is registered, so the snapshot must be asked about them.
        if (proposal.action() instanceof Governance.GovAction.TreasuryWithdrawals withdrawals) {
          for (byte[] target : withdrawals.rewardAccounts()) {
            Credential targetCredential = Addresses.rewardAccountCredential(target);
            if (targetCredential != null) {
              credentials.add(targetCredential);
            }
          }
        }
      }
      // NDC-4: VotersDoNotExist asks whether each voting DRep is registered.
      LedgerValidator.collectDRepVoters(tx, credentials);
    }
    return credentials;
  }

  /**
   * Pool ids whose parent membership can affect these transactions: the pools they register
   * (deposit accounting), the pool a stake delegation names and the pool a retirement names (NDC-4:
   * {@code DelegateeStakePoolNotRegisteredDELEG}, {@code StakePoolNotRegisteredOnKeyPOOL}), and the
   * existence of a pool that votes ({@code VotersDoNotExist}).
   */
  static Set<String> poolIdsFor(Collection<Transaction> transactions) {
    Set<String> poolIds = new LinkedHashSet<>();
    java.util.HexFormat hex = java.util.HexFormat.of();
    for (Transaction tx : transactions) {
      for (Cert cert : tx.certificates().certs()) {
        switch (cert) {
          case Cert.PoolRegister registration -> poolIds.add(hex.formatHex(registration.poolId()));
          case Cert.PoolRetire retirement -> poolIds.add(hex.formatHex(retirement.poolId()));
          case Cert.DelegStaking delegation -> addDelegateePool(poolIds, delegation.delegatee());
          case Cert.RegDeleg registration -> addDelegateePool(poolIds, registration.delegatee());
          // ZD122: a bls_key_registration_cert (tag 19) is judged against its pool's registration
          // (LeiosKeyRegistrationRule, StakePoolNotRegistered), so the projection must answer for
          // the pool it names.
          case Cert.LeiosKeyRegister keyRegistration ->
              poolIds.add(hex.formatHex(keyRegistration.poolId()));
          default -> {
            // No other certificate names a pool whose membership is judged.
          }
        }
      }
      // NDC-4: VotersDoNotExist asks whether each voting stake pool is registered.
      if (!tx.governance().votes().isEmpty()) {
        for (Governance.Voter voter : tx.governance().votes().keySet()) {
          if (voter.role() == Governance.Role.POOL_KEY) {
            poolIds.add(java.util.HexFormat.of().formatHex(voter.hash()));
          }
        }
      }
    }
    return poolIds;
  }

  /** The pool (28-byte key hash) a delegation targets, or null for a vote-only delegation. */
  static byte[] delegateePool(Cert.Delegatee delegatee) {
    return switch (delegatee) {
      case Cert.Delegatee.Stake stake -> stake.poolId();
      case Cert.Delegatee.StakeVote stakeVote -> stakeVote.poolId();
      case Cert.Delegatee.Vote ignored -> null;
    };
  }

  /**
   * The registered-DRep credential a delegation targets, or null when it targets none: a stake-only
   * delegation, {@code DRepAlwaysAbstain} and {@code DRepAlwaysNoConfidence} name no registration.
   */
  static Credential delegateeDRep(Cert.Delegatee delegatee) {
    Cert.DRep drep =
        switch (delegatee) {
          case Cert.Delegatee.Stake ignored -> null;
          case Cert.Delegatee.Vote vote -> vote.drep();
          case Cert.Delegatee.StakeVote stakeVote -> stakeVote.drep();
        };
    return drep instanceof Cert.DRep.Cred cred ? cred.credential() : null;
  }

  private static void addDelegateeDRep(Set<Credential> into, Cert.Delegatee delegatee) {
    Credential drep = delegateeDRep(delegatee);
    if (drep != null) {
      into.add(drep);
    }
  }

  private static void addDelegateePool(Set<String> into, Cert.Delegatee delegatee) {
    byte[] pool = delegateePool(delegatee);
    if (pool != null) {
      into.add(java.util.HexFormat.of().formatHex(pool));
    }
  }

  /** Adapt a fixed immutable state, primarily for tests and already-forked candidate state. */
  static CertStateSource fixed(CertState state) {
    return (credentials, poolIds) -> state;
  }
}
