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
package com.zw3rk.bean.index;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CredentialRef;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The <b>reward-account withdrawal ledger</b> the cardanoscan reward-account surface needs to serve
 * {@code rewardsWithdrawn} — the cumulative lovelace each reward account has withdrawn. It is the
 * <em>withdrawal</em> side of the account, complementing the reward-<em>earned</em> per-epoch
 * history ({@link LedgerAccountingHistory}): the per-epoch history says what a credential earned
 * crossing each boundary; this says how much it has since claimed off its reward balance.
 *
 * <p>Neither {@link LedgerProjection} nor the retained {@link LedgerAccountingHistory} tracks the
 * withdrawal side (the accounting {@code LedgerState} nets withdrawals into the live reward balance
 * but keeps no per-account running total), so this folds the same blocks the index does, off the
 * same {@link com.zw3rk.bean.index.ingest.ChainEventBus}, and is rollback-aware (an
 * inverse-op journal mirroring {@link GovernanceStateTracker} / {@link LedgerProjection}).
 *
 * <p><b>What it tracks:</b> for every reward account (keyed by its stake {@link Credential}), the
 * sum of the {@code coin} of every {@code withdrawal} (tx_body key 5) in a <em>valid</em>
 * transaction. Phase-2-failed transactions apply no withdrawal (only collateral is consumed), so
 * their withdrawal entries are ignored — matching the ledger.
 *
 * <p><b>Scope / honesty:</b> like the DRep/governance trackers this is <em>not</em> persisted — it
 * re-derives by re-folding the post-bootstrap tail on start. On a snapshot-bootstrapped index it
 * therefore counts only withdrawals made <em>after</em> the snapshot; a from-genesis fold counts
 * them all. It is a running total of what the fold has observed, not a snapshot-seeded lifetime
 * figure.
 *
 * <p>Thread-confined: folds on the single index-writer thread, exactly like {@link
 * LedgerProjection}.
 */
public final class WithdrawalTracker {

  /** Stake credential (reward account) → total lovelace withdrawn so far. */
  private final Map<Credential, Long> withdrawnByAccount = new HashMap<>();

  private final Deque<Undo> undoLog = new ArrayDeque<>();
  private final int maxRollbackDepth;
  private IndexPoint tip;

  public WithdrawalTracker() {
    this(InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public WithdrawalTracker(int maxRollbackDepth) {
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.maxRollbackDepth = maxRollbackDepth;
  }

  // ================================ ingest ======================================================

  /** Fold one block's withdrawals (valid transactions only). */
  public void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: " + block.point() + " <= tip " + tip);
    }
    Undo undo = new Undo(tip);
    for (BlockTransaction btx : block.transactions()) {
      if (!btx.valid()) {
        continue; // phase-2-failed txs withdraw nothing (only collateral is consumed)
      }
      Transaction tx = btx.tx();
      for (Transaction.Withdrawal w : tx.withdrawalEntries()) {
        credentialOf(w.rewardAccount()).ifPresent(cred -> add(undo, cred, w.coin()));
      }
    }
    undoLog.addLast(undo);
    while (undoLog.size() > maxRollbackDepth) {
      undoLog.removeFirst();
    }
    tip = block.point();
  }

  /**
   * Add {@code coin} to {@code cred}'s running total, recording the exact prior value to invert.
   */
  private void add(Undo undo, Credential cred, long coin) {
    if (coin == 0) {
      return; // a zero withdrawal changes no total: nothing to accumulate or invert
    }
    Long prev = withdrawnByAccount.get(cred);
    withdrawnByAccount.put(cred, (prev == null ? 0L : prev) + coin);
    undo.add(
        () -> {
          if (prev == null) {
            withdrawnByAccount.remove(cred);
          } else {
            withdrawnByAccount.put(cred, prev);
          }
        });
  }

  /**
   * The stake credential of a 29-byte reward account (header {@code 0xE_} key / {@code 0xF_}
   * script), or empty when the account bytes are too short to carry a 28-byte hash. Mirrors {@code
   * ScanAccountApi.credentialOf} so the fold and the query resolve the same key.
   */
  private static Optional<Credential> credentialOf(byte[] rewardAccount) {
    if (rewardAccount == null || rewardAccount.length < 29) {
      return Optional.empty();
    }
    byte[] hash = Arrays.copyOfRange(rewardAccount, 1, 29);
    return Optional.of(
        (rewardAccount[0] & 0xF0) == 0xF0 ? Credential.scriptHash(hash) : Credential.keyHash(hash));
  }

  // ================================ rollback ====================================================

  public void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    while (tip != null && tip.compareTo(target) > 0 && !undoLog.isEmpty()) {
      Undo undo = undoLog.removeLast();
      undo.undoAll();
      tip = undo.previousTip;
    }
    if (!target.equals(tip)) {
      throw new IllegalArgumentException(
          "cannot roll back to " + target + " (tip now " + tip + ")");
    }
  }

  public void rollbackToOrigin() {
    while (!undoLog.isEmpty()) {
      Undo undo = undoLog.removeLast();
      undo.undoAll();
    }
    tip = null;
  }

  // ================================ queries =====================================================

  public Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  /** The cumulative lovelace {@code cred} has withdrawn; 0 for an account that never withdrew. */
  public long withdrawnBy(Credential cred) {
    Long total = withdrawnByAccount.get(cred);
    return total == null ? 0L : total;
  }

  /** The cumulative lovelace an owner-neutral staking credential has withdrawn. */
  public long withdrawnBy(CredentialRef cred) {
    Objects.requireNonNull(cred, "cred");
    return withdrawnBy(new Credential(cred.script(), cred.hash()));
  }

  /** The number of distinct reward accounts that have withdrawn at least once. */
  public int accountCount() {
    return withdrawnByAccount.size();
  }

  /** A block's inverse-op journal + the tip to restore. */
  private static final class Undo {
    private final IndexPoint previousTip;
    private final Deque<Runnable> inverse = new ArrayDeque<>();

    Undo(IndexPoint previousTip) {
      this.previousTip = previousTip;
    }

    void add(Runnable r) {
      inverse.push(r);
    }

    void undoAll() {
      while (!inverse.isEmpty()) {
        inverse.pop().run();
      }
    }
  }
}
