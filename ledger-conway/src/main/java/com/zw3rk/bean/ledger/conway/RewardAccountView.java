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

/**
 * A read-only view of the live <b>reward-account</b> (upstream: <em>accounts</em>) state — the two
 * facts the withdrawal rule needs about a staking credential.
 *
 * <p>This is the resolver cardano-ledger calls {@code lookupAccountState}: {@link
 * #isAccountRegistered} answers whether the account exists at all, and {@link #rewardBalance}
 * answers what it currently holds. Both are needed and neither substitutes for the other —
 * registration, <em>not</em> a non-zero balance, is the membership test, so a registered account
 * whose balance is 0 is a legitimate target for a 0-lovelace withdrawal while an unregistered one is
 * not a legitimate target for any withdrawal. (bean's {@code rewardBalances} map only holds non-zero
 * entries, so {@code containsKey} would wrongly report a registered, fully-withdrawn account as
 * missing.)
 *
 * <p>{@link LedgerState} implements this directly over its live {@code registeredStake} +
 * {@code rewardBalances}, which are already journaled for reorg undo — so a view backed by the
 * ledger state is rollback-safe with no additional bookkeeping.
 *
 * @see LedgerValidator#setRewardAccounts(RewardAccountView)
 * @see <a
 *     href="https://github.com/IntersectMBO/cardano-ledger">Cardano.Ledger.State.Account.withdrawalsThatDoNotDrainAccounts</a>
 */
public interface RewardAccountView {

  /**
   * Whether {@code stakeCredential} is a currently <b>registered</b> staking credential. Upstream:
   * {@code lookupAccountState credential accounts} returning {@code Just}.
   */
  boolean isAccountRegistered(Credential stakeCredential);

  /**
   * The account's current reward balance in lovelace, or {@code 0} when it holds nothing. Only
   * meaningful when {@link #isAccountRegistered} is {@code true}.
   */
  long rewardBalance(Credential stakeCredential);

  /**
   * A monotone version of the reward/registration state as a whole. It changes whenever <em>any</em>
   * account's balance or registration changes — a withdrawal, a (de)registration, a MIR, a
   * deposit refund, or the epoch-boundary reward credit.
   *
   * <p>A held transaction's withdrawal verdict is a function of this state, so an unchanged version
   * means every previously-computed withdrawal verdict is still valid and revalidation may skip the
   * re-check; a changed version means withdrawal-bearing transactions must be re-validated. This is
   * what makes state-aware mempool revalidation cheap in the common case (no reward-state change ⇒
   * no work) without ever being unsound (any change ⇒ full re-check).
   */
  long accountsVersion();
}
