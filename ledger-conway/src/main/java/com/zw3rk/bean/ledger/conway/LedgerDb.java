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

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;

/**
 * The ledger database: a UTxO {@code (TxIn -> UtxoEntry)} plus a bounded
 * sequence of the most recent block {@link LedgerDiff}s, so the last {@code k}
 * blocks can be rolled back (the Ouroboros security parameter). The UTxO map
 * always reflects the current tip; the diff history lets {@link #rollbackTo}
 * undo blocks down to a prior point.
 *
 * <p>Diffs older than {@code k} blocks fall off the history and become
 * immutable — their effect stays in the UTxO but they can no longer be rolled
 * back (rolling back further than {@code k} is a protocol violation). Snapshot
 * persistence is layered on top by the node.
 *
 * <p>This holds only the recent diffs plus the live UTxO in memory; it does not
 * grow with chain length. (The large UTxO itself is destined for the off-heap
 * store; today it is the in-heap map loaded from the snapshot.)
 */
public final class LedgerDb {

  private final Map<Transaction.Input, UtxoEntry> utxo;
  private final int k;
  private final Deque<Anchored> history = new ArrayDeque<>(); // newest last; size <= k
  private LedgerPoint anchor; // the immutable baseline point (advances as diffs roll off)
  private LedgerPoint tip;

  private record Anchored(LedgerPoint point, LedgerDiff diff) {}

  /**
   * @param utxo the UTxO at {@code start} (mutated in place as blocks apply/roll back)
   * @param start the point the UTxO currently reflects (e.g. the snapshot point)
   * @param k the security parameter — the maximum rollback depth retained
   */
  public LedgerDb(Map<Transaction.Input, UtxoEntry> utxo, LedgerPoint start, int k) {
    this.utxo = utxo;
    this.k = k;
    this.anchor = start;
    this.tip = start;
  }

  public LedgerPoint tip() {
    return tip;
  }

  /** Encode the current ledger state (tip + UTxO) to a durable snapshot. */
  public byte[] writeSnapshot() {
    return LedgerSnapshot.encode(tip, utxo);
  }

  /** Reload a LedgerDb from a {@link #writeSnapshot} blob; its tip becomes the anchor. */
  public static LedgerDb fromSnapshot(byte[] snapshot, int k) {
    LedgerSnapshot.Loaded loaded = LedgerSnapshot.decode(snapshot);
    return new LedgerDb(loaded.utxo(), loaded.tip(), k);
  }

  public int utxoSize() {
    return utxo.size();
  }

  public UtxoEntry get(Transaction.Input input) {
    return utxo.get(input);
  }

  public boolean contains(Transaction.Input input) {
    return utxo.containsKey(input);
  }

  /** Apply a diff to the UTxO and record it, advancing the tip to {@code point}. */
  public void apply(LedgerPoint point, LedgerDiff diff) {
    diff.consumed().keySet().forEach(utxo::remove);
    utxo.putAll(diff.produced());
    commit(point, diff);
  }

  /**
   * Record a diff whose forward effect the caller has <em>already</em> applied to
   * the shared UTxO (e.g. {@link LedgerValidator} as it validated the block).
   * Only the history and tip advance; the UTxO is left untouched.
   */
  public void commit(LedgerPoint point, LedgerDiff diff) {
    history.addLast(new Anchored(point, diff));
    if (history.size() > k) {
      anchor = history.removeFirst().point(); // oldest diff is now immutable
    }
    tip = point;
  }

  /**
   * Roll the UTxO back to {@code point}, undoing every block applied after it.
   * The point must still be retained (the current anchor or a point in the diff
   * history); rolling back further than {@code k} blocks is rejected.
   */
  public void rollbackTo(LedgerPoint point) {
    if (point.equals(tip)) {
      return;
    }
    boolean known =
        point.equals(anchor) || history.stream().anyMatch(a -> a.point().equals(point));
    if (!known) {
      throw new IllegalStateException("cannot roll back to " + point + " (beyond depth " + k + ")");
    }
    while (!history.isEmpty() && !history.peekLast().point().equals(point)) {
      LedgerDiff diff = history.removeLast().diff();
      diff.produced().keySet().forEach(utxo::remove); // remove what the block produced
      utxo.putAll(diff.consumed()); // restore what it consumed
    }
    tip = point;
  }
}
