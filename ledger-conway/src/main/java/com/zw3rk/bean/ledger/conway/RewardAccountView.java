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
import java.util.Map;

/**
 * A read-only view of the live <b>reward-account</b> (upstream: <em>accounts</em>) state — the facts
 * the withdrawal drain rule needs about a transaction's staking credentials (#204).
 *
 * <p>This is the resolver cardano-ledger calls {@code lookupAccountState}, but taken for <b>all</b>
 * of a transaction's withdrawals at once. That is deliberate: a transaction may withdraw from
 * several accounts, and the rule's verdict must be computed against a single consistent instant. A
 * per-credential getter would let a followed block land between two lookups and yield a torn view —
 * half the accounts pre-block, half post-block — so the interface exposes only the batch form.
 *
 * <p><b>Threading.</b> {@link LedgerState} is explicitly <em>not</em> synchronized ("confinement and
 * locking are the caller's responsibility"), while the mempool is driven by many protocol threads.
 * The production implementation is therefore the owner of the ledger state — {@code
 * LedgerStateTracker}, whose methods are all {@code synchronized} — which resolves the whole batch
 * under one acquisition of its monitor. Implementing this directly on a raw {@link LedgerState} is
 * sound only where that state is genuinely confined (tests, single-threaded fixtures).
 *
 * @see LedgerValidator#setRewardAccounts(RewardAccountView)
 * @see <a
 *     href="https://github.com/IntersectMBO/cardano-ledger">Cardano.Ledger.State.Account.withdrawalsThatDoNotDrainAccounts</a>
 */
public interface RewardAccountView {

  /**
   * Resolve every credential in {@code credentials} against one consistent instant of the account
   * state.
   *
   * <p>Implementations must take the whole batch atomically with respect to block application and
   * rollback — no followed block may be observed as applied for one credential and not another.
   */
  Accounts lookup(Collection<Credential> credentials);

  /**
   * The current transition version — see {@link Accounts#version()}. Cheap change detection for
   * callers deciding whether previously-computed withdrawal verdicts can still be trusted; the
   * authoritative value for a given decision is the one carried by the {@link Accounts} snapshot it
   * was computed from.
   */
  long accountsVersion();

  /**
   * An atomic snapshot of the requested reward accounts.
   *
   * <p>{@code registeredBalances} carries one entry per <b>registered</b> credential mapped to its
   * balance in lovelace. A credential that is <em>absent from the map</em> is not registered — which
   * is a different thing from being registered with a zero balance, and the distinction is exactly
   * what the drain rule turns on: a 0-lovelace withdrawal from a registered empty account is valid,
   * while any withdrawal from an unregistered account is a missing-account failure.
   */
  record Accounts(Map<Credential, Long> registeredBalances, long version) {

    public Accounts {
      registeredBalances = Map.copyOf(registeredBalances);
    }

    /** Whether {@code credential} was a registered account at the snapshot instant. */
    public boolean isRegistered(Credential credential) {
      return registeredBalances.containsKey(credential);
    }

    /**
     * The account's balance at the snapshot instant; {@code 0} when absent. Only meaningful once
     * {@link #isRegistered} has confirmed the account exists.
     */
    public long balanceOf(Credential credential) {
      return registeredBalances.getOrDefault(credential, 0L);
    }
  }
}
