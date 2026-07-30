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

import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.WithdrawalDelta;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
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
 * withdrawal side, so this folds the accounting provider's owner-neutral withdrawal deltas and is
 * rollback-aware (an inverse-op journal mirroring {@link LedgerProjection}).
 *
 * <p><b>What it tracks:</b> for every reward account (keyed by its canonical stake {@link
 * Credential}), the sum of the provider's ordered {@link WithdrawalDelta#amount()} values. The
 * provider emits no delta for phase-2-failed transactions, matching the ledger.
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

  /** Fold one block's ordered provider withdrawal deltas. */
  public void apply(IndexPoint point, List<WithdrawalDelta> withdrawals) {
    Objects.requireNonNull(point, "point");
    List<WithdrawalDelta> deltas = List.copyOf(Objects.requireNonNull(withdrawals, "withdrawals"));
    if (tip != null && point.compareTo(tip) <= 0) {
      throw new IllegalArgumentException("non-monotonic apply: " + point + " <= tip " + tip);
    }

    // Validate every addition before changing the tracker, so malformed/overflowing input cannot
    // leave a partially applied block.
    Map<Credential, Long> blockTotals = new LinkedHashMap<>();
    for (WithdrawalDelta delta : deltas) {
      if (delta.amount() != 0L) {
        blockTotals.merge(delta.credential(), delta.amount(), Math::addExact);
      }
    }
    Map<Credential, Long> nextTotals = new LinkedHashMap<>();
    for (Map.Entry<Credential, Long> entry : blockTotals.entrySet()) {
      nextTotals.put(
          entry.getKey(),
          Math.addExact(withdrawnByAccount.getOrDefault(entry.getKey(), 0L), entry.getValue()));
    }

    Undo undo = new Undo(tip);
    for (Map.Entry<Credential, Long> entry : nextTotals.entrySet()) {
      Credential credential = entry.getKey();
      Long previous = withdrawnByAccount.put(credential, entry.getValue());
      undo.add(
          () -> {
            if (previous == null) {
              withdrawnByAccount.remove(credential);
            } else {
              withdrawnByAccount.put(credential, previous);
            }
          });
    }
    undoLog.addLast(undo);
    while (undoLog.size() > maxRollbackDepth) {
      undoLog.removeFirst();
    }
    tip = point;
  }

  // ================================ rollback ====================================================

  public void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    if (target.equals(tip)) {
      return;
    }
    boolean reachable = undoLog.stream().anyMatch(undo -> target.equals(undo.previousTip));
    if (!reachable) {
      throw new IllegalArgumentException("cannot roll back to " + target + " from tip " + tip);
    }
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
    withdrawnByAccount.clear();
    tip = null;
  }

  // ================================ queries =====================================================

  public Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  /** The cumulative lovelace {@code cred} has withdrawn; 0 for an account that never withdrew. */
  public long withdrawnBy(Credential cred) {
    Objects.requireNonNull(cred, "cred");
    Long total = withdrawnByAccount.get(cred);
    return total == null ? 0L : total;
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
