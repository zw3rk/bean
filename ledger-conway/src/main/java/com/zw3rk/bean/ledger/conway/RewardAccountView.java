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
import java.util.Set;

/**
 * A read-only view of the live <b>reward-account</b> (upstream: <em>accounts</em>) state — the
 * facts the withdrawal drain rule needs about a transaction's staking credentials (#204).
 *
 * <p>This is the resolver cardano-ledger calls {@code lookupAccountState}, but taken for <b>all</b>
 * of a transaction's withdrawals at once. That is deliberate: a transaction may withdraw from
 * several accounts, and the rule's verdict must be computed against a single consistent instant. A
 * per-credential getter would let a followed block land between two lookups and yield a torn view —
 * half the accounts pre-block, half post-block — so the interface exposes only the batch form.
 *
 * <p><b>Threading.</b> {@link LedgerState} is explicitly <em>not</em> synchronized ("confinement
 * and locking are the caller's responsibility"), while the mempool is driven by many protocol
 * threads. The production implementation is therefore the owner of the ledger state — {@code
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
   * The current transition version — see {@link Accounts#version()}. Diagnostic: it names the
   * ledger instant a snapshot was taken at, so a recorded verdict can say what it was judged
   * against.
   *
   * <p><b>Not a revalidation gate.</b> Deciding "the version has not moved, so held withdrawal
   * verdicts still hold" is unsound, because the held set is account state too: a held transaction
   * that registered or drained an account can be dropped by expiry, a spent input or eviction with
   * this version untouched, and a dependent held transaction would keep a verdict that is now
   * wrong. Passes re-check withdrawal-bearing transactions unconditionally instead; the
   * authoritative value for any one decision is the version carried by the {@link Accounts}
   * snapshot it was computed from (#204).
   */
  long accountsVersion();

  /**
   * The account facts the withdrawal drain rule reads, and the only thing it is allowed to read.
   *
   * <p>Two things implement it: a frozen {@link Accounts} snapshot, and an {@link Overlay} over
   * one. The rule is written against this interface precisely so it cannot tell them apart — a
   * single-transaction admission judges against the snapshot, a multi-transaction pass against the
   * overlay, and the verdict logic is the same code in both cases (#204).
   */
  interface AccountFacts {

    /**
     * Whether these facts can answer for {@code credential} at all — see {@link Accounts#covers}.
     */
    boolean covers(Credential credential);

    /** Whether {@code credential} is a registered account — the rule's membership test. */
    boolean isRegistered(Credential credential);

    /** The account's balance; {@code 0} when absent. Meaningful only once {@link #isRegistered}. */
    long balanceOf(Credential credential);

    /**
     * Whether {@link #balanceOf} is the account's true balance. False only for an account a view
     * knows the membership of but not the amount — an epoch-crossing leg judged before the reward
     * payout is known (node-app {@code BlockValidator.boundaryViews}). A rule that reads the amount
     * then abstains instead of judging a stand-in (L2, HC8 residual). The drain rule never asks:
     * the view stands in the leg's declared total for such an account.
     */
    default boolean balanceKnown(Credential credential) {
      return true;
    }

    /** The transition version of the underlying snapshot — see {@link Accounts#version()}. */
    long version();
  }

  /**
   * An atomic snapshot of the requested reward accounts.
   *
   * <p>{@code registeredBalances} carries one entry per <b>registered</b> credential mapped to its
   * balance in lovelace. A credential that is <em>absent from the map</em> is not registered —
   * which is a different thing from being registered with a zero balance, and the distinction is
   * exactly what the drain rule turns on: a 0-lovelace withdrawal from a registered empty account
   * is valid, while any withdrawal from an unregistered account is a missing-account failure.
   *
   * <p>{@code queried} records which credentials this snapshot actually resolved, so "absent
   * because unregistered" stays distinguishable from "absent because never asked about". Without
   * it, reusing one snapshot across a whole pass would silently answer <em>unregistered</em> for
   * any credential the pass forgot to include in its union — a wrong rejection dressed up as a rule
   * verdict. {@link #covers} makes that a detectable programming error instead.
   */
  record Accounts(
      Set<Credential> queried,
      Map<Credential, Long> registeredBalances,
      long version,
      Set<Credential> balanceUnknown)
      implements AccountFacts {

    public Accounts {
      queried = Set.copyOf(queried);
      registeredBalances = Map.copyOf(registeredBalances);
      balanceUnknown = balanceUnknown == null ? Set.of() : Set.copyOf(balanceUnknown);
    }

    /** A snapshot whose every balance is known — every source but an epoch-crossing stand-in. */
    public Accounts(
        Set<Credential> queried, Map<Credential, Long> registeredBalances, long version) {
      this(queried, registeredBalances, version, Set.of());
    }

    /** Whether this snapshot's balance for {@code credential} is the true one (L2). */
    @Override
    public boolean balanceKnown(Credential credential) {
      return !balanceUnknown.contains(credential);
    }

    /** Whether this snapshot resolved {@code credential} at all — see the {@code queried} note. */
    @Override
    public boolean covers(Credential credential) {
      return queried.contains(credential);
    }

    /** Whether {@code credential} was a registered account at the snapshot instant. */
    @Override
    public boolean isRegistered(Credential credential) {
      return registeredBalances.containsKey(credential);
    }

    /**
     * The account's balance at the snapshot instant; {@code 0} when absent. Only meaningful once
     * {@link #isRegistered} has confirmed the account exists.
     */
    @Override
    public long balanceOf(Credential credential) {
      return registeredBalances.getOrDefault(credential, 0L);
    }
  }

  /**
   * The account state a multi-transaction <b>pass</b> validates against: an immutable {@link
   * Accounts} snapshot plus the effects of the transactions the pass has already accepted.
   *
   * <p>A snapshot alone is not enough, and assuming otherwise is a way to build an invalid block.
   * Two transactions can each withdraw the same funded account; judged independently against one
   * frozen snapshot both look like complete drains, so both are admitted and packed — but the first
   * empties the account, and the second's non-zero withdrawal is then an {@code
   * IncompleteWithdrawals} failure that invalidates the whole block. The snapshot supplies
   * <em>atomicity</em> (no followed block is seen half-applied); this overlay supplies
   * <em>sequencing</em> (transaction N+1 sees what transaction N did). Both are required.
   *
   * <p>Only the state the drain rule reads is modelled: a validated withdrawal debits its account
   * (emptying it under Conway/{@code prototype-2026w35}, subtracting the declared amount under
   * {@code prototype-2026w36} — see {@link #applyValidated}), and registration/de-registration
   * change whether an account exists at all, which is the rule's membership test. Rewards are
   * credited at epoch boundaries, never by a transaction, and both withdrawal arithmetics only
   * lower a balance. The one transaction effect that raises a balance is a Dijkstra direct deposit
   * ({@code prototype-2026w36} on, {@link Transaction#directDeposits()}), paid in after the
   * certificates.
   *
   * <p>Mutable and <b>not</b> thread-safe: it belongs to one pass on one thread, over an immutable
   * base that was resolved atomically. Its {@link #version} stays the base snapshot's: the
   * overlay's own accumulated effects are not ledger transitions, so the version continues to
   * identify the chain instant the pass is judging against (#204).
   */
  final class Overlay implements AccountFacts {

    private final AccountFacts base;
    private final Map<Credential, Long> balances = new java.util.HashMap<>();
    private final Set<Credential> registered = new java.util.HashSet<>();
    private final Set<Credential> deregistered = new java.util.HashSet<>();

    /**
     * The Leios prototype generation whose withdrawal arithmetic this overlay applies, or {@code
     * null} for the process-wide {@linkplain LeiosPrototype#active() armed} one (the normal case —
     * the boot sequence arms it from the network's own genesis, and nothing armed means {@link
     * LeiosPrototype#NONE}, today's deployed generation). Set explicitly only by a test that wants
     * one overlay to fold differently from the process.
     *
     * <p>Resolved lazily rather than captured at construction, mirroring {@code
     * LedgerStateTracker.txLevels}, so an overlay built before the boot sequence arms still folds
     * with the armed generation.
     */
    private LeiosPrototype withdrawalPrototype;

    /**
     * An overlay over account facts — a snapshot, or another overlay. The second is how a Dijkstra
     * hierarchy is judged level by level inside a pass (E16): a scratch overlay over the pass
     * overlay carries the effects of the transaction's own earlier levels, and is discarded, while
     * the pass overlay receives the transaction's effects only once it is accepted.
     */
    public Overlay(AccountFacts base) {
      this.base = java.util.Objects.requireNonNull(base, "base");
    }

    /** Publish a direct scratch child's effects after the transaction has fully succeeded. */
    public void commitChild(Overlay child) {
      if (child.base != this) {
        throw new IllegalArgumentException("account overlay is not a direct child");
      }
      balances.putAll(child.balances);
      for (Credential credential : child.registered) {
        deregistered.remove(credential);
        registered.add(credential);
      }
      for (Credential credential : child.deregistered) {
        balances.remove(credential);
        registered.remove(credential);
        deregistered.add(credential);
      }
    }

    /**
     * Fold this overlay's withdrawals with {@code prototype}'s arithmetic instead of the
     * process-wide armed generation. {@code null} restores the armed one. Tests only; production
     * arms once, at boot.
     */
    public void setWithdrawalPrototype(LeiosPrototype prototype) {
      this.withdrawalPrototype = prototype;
    }

    /** The generation in force for this overlay — the explicit one, else the process's. */
    private LeiosPrototype withdrawalPrototype() {
      LeiosPrototype explicit = withdrawalPrototype;
      return explicit != null ? explicit : LeiosPrototype.active();
    }

    /** The base snapshot's version — the chain instant this pass is judging against. */
    @Override
    public long version() {
      return base.version();
    }

    /** Whether this overlay can answer for {@code credential} — see {@link Accounts#covers}. */
    @Override
    public boolean covers(Credential credential) {
      return base.covers(credential)
          || registered.contains(credential)
          || deregistered.contains(credential);
    }

    /** Whether {@code credential} is a registered account given the pass so far. */
    @Override
    public boolean isRegistered(Credential credential) {
      if (registered.contains(credential)) {
        return true;
      }
      if (deregistered.contains(credential)) {
        return false;
      }
      return base.isRegistered(credential);
    }

    /** The account's balance given the pass so far. */
    @Override
    public long balanceOf(Credential credential) {
      Long overridden = balances.get(credential);
      return overridden != null ? overridden : base.balanceOf(credential);
    }

    /**
     * Known when the base knows it, or when the pass registered the account (it then starts empty).
     * A withdrawal or deposit applied over an unknown balance leaves it unknown.
     */
    @Override
    public boolean balanceKnown(Credential credential) {
      return registered.contains(credential) || base.balanceKnown(credential);
    }

    /**
     * Fold {@code tx}'s reward/registration effects in, after it has validated. Call this for every
     * transaction the pass accepts, in order, so the next one is judged against the state it will
     * actually meet on-chain.
     *
     * <p>Certificates are applied <em>after</em> the transaction, never during it: upstream runs
     * the withdrawal rule ahead of DELEGS, so a transaction that registers a credential and
     * withdraws from it in one go is judged against the pre-transaction (unregistered) state.
     */
    public void applyValidated(Transaction tx) {
      applyWithdrawals(tx);
      for (Cert cert : tx.certificates().certs()) {
        switch (cert) {
          case Cert.RegStaking reg -> register(reg.stake());
          case Cert.RegDeleg reg -> register(reg.stake());
          case Cert.UnRegStaking unreg -> deregister(unreg.stake());
          default -> {
            // Pool, DRep, committee and MIR certificates do not change reward-account membership.
          }
        }
      }
      // E17: direct deposits are paid in AFTER the certificates (see applyDirectDeposits).
      applyDirectDeposits(tx);
    }

    /**
     * Take {@code tx}'s withdrawals from their accounts, with the generation's arithmetic (see the
     * comment inside). {@link #applyValidated} calls it before the certificates; a caller that
     * folds a level whose certificates it does not apply — a Dijkstra sub level (E16) — calls it
     * alone.
     */
    public void applyWithdrawals(Transaction tx) {
      boolean subtract = withdrawalPrototype().atLeast(LeiosPrototype.W42);
      for (Transaction.Withdrawal w : tx.withdrawalEntries()) {
        Credential c = Addresses.rewardAccountCredential(w.rewardAccount());
        if (c != null) {
          // w36 applies upstream applyWithdrawals — SUBTRACT the declared amount
          // (Account.hs:284-292) — where Conway and w35 apply drainAccounts and zero the account
          // (Account.hs:273-281). Reading balanceOf (overlay-then-base) rather than
          // base.balanceOf is load-bearing: two withdrawals from one account in the same pass must
          // each see what the previous one left, or both subtract from the ORIGINAL balance and
          // the pass builds a block the network invalidates. Clamped at 0 for the same reason the
          // σ fold clamps — upstream's subtractCompactCoin is an unguarded Word64 that wraps, and
          // is safe only behind the rule that just ran.
          long bal = balanceOf(c);
          long next = Long.compareUnsigned(w.coin(), bal) >= 0 ? 0L : bal - w.coin();
          balances.put(c, subtract ? next : 0L);
        }
      }
    }

    /**
     * Pay {@code tx}'s Dijkstra direct deposits ({@link Transaction#directDeposits()}, body key 25,
     * {@code prototype-2026w36} on) into the accounts registered now. {@link #applyValidated} calls
     * it after the certificates; a caller that folds a level whose certificates it does not apply
     * calls it alone.
     *
     * <p>ENTITIES applies {@code applyDirectDeposits} to the accounts after CERTS (cardano-ledger
     * {@code d93c6546}, {@code Rules/Entities.hs:306-310}; {@code a8202cd7f3}, {@code :299-303}),
     * and {@code updateAccountBalances} adjusts a registered account only ({@code
     * State/Account.hs:297-327}). An account the pass's snapshot does not cover reads as
     * unregistered and is skipped: no rule of the pass reads its balance, because every account a
     * pass withdraws from is covered.
     */
    public void applyDirectDeposits(Transaction tx) {
      for (Transaction.DirectDeposit deposit : tx.directDeposits()) {
        Credential c = Addresses.rewardAccountCredential(deposit.rewardAccount());
        if (c != null && isRegistered(c)) {
          balances.put(c, creditedBalance(balanceOf(c), deposit.coin()));
        }
      }
    }

    /**
     * {@code balance + coin}, the coin read unsigned, held at {@link Long#MAX_VALUE} rather than
     * wrapped: a deposit is paid for in value conservation, so no valid sum comes near it.
     */
    private static long creditedBalance(long balance, long coin) {
      if (coin < 0) {
        return Long.MAX_VALUE;
      }
      long sum = balance + coin;
      return sum < balance ? Long.MAX_VALUE : sum;
    }

    private void register(Credential c) {
      if (c == null) {
        return;
      }
      registered.add(c);
      deregistered.remove(c);
      balances.put(c, 0L); // a freshly registered account starts empty
    }

    private void deregister(Credential c) {
      if (c == null) {
        return;
      }
      deregistered.add(c);
      registered.remove(c);
      balances.remove(c);
    }
  }
}
