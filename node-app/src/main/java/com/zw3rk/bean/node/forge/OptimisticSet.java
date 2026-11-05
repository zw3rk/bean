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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * The optimistic candidate set of a speculative build on the pending parent H (plan item 3): the
 * held set reconciled at our tip T, minus H's own transactions (the same top-level id), minus every
 * transaction that shares a sub-transaction with H or whose spending, reference or collateral
 * inputs intersect the inputs H consumes (all levels; a phase-2-invalid H transaction consumes its
 * collateral only), minus the descendants of those conflict-removed transactions and of H's
 * phase-2-invalid ones, whose regular outputs never exist. The descendants of the valid
 * transactions H includes are KEPT: their parents' outputs exist on chain once H is adopted.
 *
 * <p>This is only a starting point. It is a prediction, never a validity proof: the commit gate
 * re-judges the result against the post-H state ({@code Mempool.retainForgeable}).
 */
public final class OptimisticSet {

  private OptimisticSet() {}

  /**
   * @param excluded top-level tx ids (hex) that must not be candidates: H's own, the conflicts and
   *     the descendants of the conflicts
   * @param included top-level tx ids (hex) of held transactions that H itself includes; they stay
   *     in the ancestor view (the post-H chain has their outputs) but are not candidates
   * @param conflictRemoved how many held transactions were removed by a conflict with H (an input
   *     conflict; for {@link #rebaseOnto}, also a state conflict)
   */
  public record Result(Set<String> excluded, Set<String> included, int conflictRemoved) {}

  /**
   * The first reason H must not be speculated on from its content alone, or null. Every level of
   * every transaction is walked: certificates, withdrawals, direct deposits, governance proposals
   * or votes and treasury donations change ledger state in ways a UTxO-conflict test cannot see.
   */
  public static String noSpeculateReason(List<Mempool.Tx> hTxs) {
    for (Mempool.Tx tx : hTxs) {
      List<TxLevelProjection.TxLevel> levels = tx.levels();
      if (levels.isEmpty()) {
        return "unknown-form";
      }
      String r = contentReason(tx.transaction());
      if (r != null) {
        return r;
      }
      for (TxLevelProjection.TxLevel level : levels) {
        if (level.conway() == null) {
          return "unknown-form";
        }
        r = contentReason(level.conway());
        if (r != null) {
          return r;
        }
      }
    }
    return null;
  }

  private static String contentReason(Transaction t) {
    if (t.certificates() != null
        && (!t.certificates().certs().isEmpty()
            || t.certificates().poolRegistration()
            || t.certificates().keyRegistrations() > 0
            || t.certificates().keyDeregistrations() > 0)) {
      return "h-certificates";
    }
    if (t.withdrawals() != 0
        || (t.withdrawalEntries() != null && !t.withdrawalEntries().isEmpty())) {
      return "h-withdrawals";
    }
    if (!t.directDeposits().isEmpty()) {
      return "h-direct-deposits";
    }
    if (t.hasGovernanceActions()
        || (t.governance() != null
            && (!t.governance().proposals().isEmpty() || !t.governance().votes().isEmpty()))) {
      return "h-governance";
    }
    if (t.donation() != 0) {
      return "h-donation";
    }
    return null;
  }

  /** Compute the exclusion sets for the held set {@code held} and H's transactions. */
  public static Result compute(List<Mempool.Tx> held, List<Mempool.Tx> hTxs) {
    return compute(held, hTxs, false);
  }

  /**
   * The candidates of the EB a CERTIFYING RB announces: the held set rebased onto the certified
   * closure, which the RB applies before this EB (upstream {@code partitionMempool} revalidates the
   * mempool against parent + closure + tick, ouroboros-consensus leios-prototype eb760ad93,
   * NodeKernel/Forge.hs:794-836). Bean has no forge-time post-closure state, so it predicts that
   * revalidation: the closure's own transactions, every input conflict with them and the
   * descendants of the conflicts leave, as in {@link #compute}.
   *
   * <p>That prediction is exact only for a transaction whose validity depends on the UTxO, the
   * parameters and the slot alone. When the closure also touches other ledger state ({@link
   * #stateful}), every held transaction that touches such state at any level leaves too, with its
   * descendants.
   */
  public static Result rebaseOnto(List<Mempool.Tx> held, List<Mempool.Tx> closure) {
    boolean statefulClosure = false;
    for (Mempool.Tx tx : closure) {
      statefulClosure |= stateful(tx);
    }
    return compute(held, closure, statefulClosure);
  }

  /**
   * Whether any level of {@code tx} touches ledger state beyond the UTxO: the content {@link
   * #noSpeculateReason} names (it also flags an unknown form), or the pass state {@link
   * Mempool#touchesPassState} sees, which adds the Dijkstra account balance intervals (body keys 26
   * and 27) — judged against the account balances a closure's withdrawals and deposits move.
   */
  static boolean stateful(Mempool.Tx tx) {
    return noSpeculateReason(List.of(tx)) != null || Mempool.touchesPassState(tx);
  }

  private static Result compute(
      List<Mempool.Tx> held, List<Mempool.Tx> hTxs, boolean excludeStateful) {
    Set<String> hTopIds = new HashSet<>();
    Set<String> hIds = new HashSet<>();
    Set<String> consumed = new HashSet<>();
    // Ids (any level) of H's phase-2-invalid transactions: they produce none of their regular
    // outputs, so a held transaction spending one leaves like a conflict's descendant.
    Set<String> noOutputs = new HashSet<>();
    for (Mempool.Tx tx : hTxs) {
      hTopIds.add(hex(tx.transaction().txId()));
      addIds(tx, hIds);
      if (tx.valid()) {
        collectConsumed(tx.transaction(), consumed);
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          collectConsumed(level.conway(), consumed);
        }
      } else {
        // A phase-2-invalid transaction consumes its collateral only; its spend inputs stay.
        collectCollateral(tx.transaction(), consumed);
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          collectCollateral(level.conway(), consumed);
        }
        addIds(tx, noOutputs);
      }
    }
    Set<String> excluded = new HashSet<>();
    Set<String> included = new HashSet<>();
    Set<String> removedIds = new HashSet<>(); // ids (any level) of conflict-removed transactions
    int conflicts = 0;
    List<Mempool.Tx> rest = new ArrayList<>(held.size());
    for (Mempool.Tx tx : held) {
      final String top = hex(tx.transaction().txId());
      // Only the same top-level transaction is H's own. Another overlap is a shared
      // sub-transaction (two Dijkstra batchers can wrap the same one): H applies it, so the held
      // batch is a conflict, and it and its descendants leave.
      if (hTopIds.contains(top)) {
        included.add(top);
        excluded.add(top);
        continue;
      }
      Set<String> ids = new HashSet<>();
      addIds(tx, ids);
      if (intersects(ids, hIds) || touches(tx, consumed) || (excludeStateful && stateful(tx))) {
        excluded.add(top);
        removedIds.addAll(ids);
        conflicts++;
      } else {
        rest.add(tx);
      }
    }
    // Descendants of the conflict-removed and of H's invalid transactions, to a fixpoint (a
    // parent can follow its child).
    removedIds.addAll(noOutputs);
    boolean changed = !removedIds.isEmpty();
    while (changed) {
      changed = false;
      for (int i = 0; i < rest.size(); i++) {
        Mempool.Tx tx = rest.get(i);
        if (dependsOn(tx, removedIds)) {
          Set<String> ids = new HashSet<>();
          addIds(tx, ids);
          excluded.add(hex(tx.transaction().txId()));
          removedIds.addAll(ids);
          rest.remove(i--);
          changed = true;
        }
      }
    }
    return new Result(Set.copyOf(excluded), Set.copyOf(included), conflicts);
  }

  /**
   * Whether {@code few} (one transaction's ids) and {@code many} (H's ids) share an element.
   * Iterates {@code few} only: {@link Collections#disjoint} iterates its SECOND argument when the
   * first is a {@link Set}, which made this O(|H|) per held transaction, O(held x closure) per
   * rebase (712 ms on darwin-2 for a 2,565-tx closure over 20,000 held, 2026-11-03).
   */
  private static boolean intersects(Set<String> few, Set<String> many) {
    for (String id : few) {
      if (many.contains(id)) {
        return true;
      }
    }
    return false;
  }

  private static void addIds(Mempool.Tx tx, Set<String> out) {
    out.add(hex(tx.transaction().txId()));
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      out.add(hex(level.txId()));
    }
  }

  /** A phase-2-invalid transaction's consumed inputs: its collateral. */
  private static void collectCollateral(Transaction t, Set<String> out) {
    if (t.collateral() != null) {
      for (Transaction.Input in : t.collateral().inputs()) {
        out.add(key(in));
      }
    }
  }

  /**
   * Inputs a valid H transaction consumes: its spend inputs, and (conservatively) its collateral.
   */
  private static void collectConsumed(Transaction t, Set<String> out) {
    for (Transaction.Input in : t.inputs()) {
      out.add(key(in));
    }
    if (t.collateral() != null) {
      for (Transaction.Input in : t.collateral().inputs()) {
        out.add(key(in));
      }
    }
  }

  /** Whether any spend, reference or collateral input of any level of {@code tx} is consumed. */
  private static boolean touches(Mempool.Tx tx, Set<String> consumed) {
    if (touches(tx.transaction(), consumed)) {
      return true;
    }
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      if (touches(level.conway(), consumed)) {
        return true;
      }
    }
    return false;
  }

  private static boolean touches(Transaction t, Set<String> consumed) {
    for (Transaction.Input in : t.readInputs()) {
      if (consumed.contains(key(in))) {
        return true;
      }
    }
    if (t.collateral() != null) {
      for (Transaction.Input in : t.collateral().inputs()) {
        if (consumed.contains(key(in))) {
          return true;
        }
      }
    }
    return false;
  }

  /** Whether any input of any level of {@code tx} spends an output of one of {@code producers}. */
  private static boolean dependsOn(Mempool.Tx tx, Set<String> producers) {
    if (dependsOn(tx.transaction(), producers)) {
      return true;
    }
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      if (dependsOn(level.conway(), producers)) {
        return true;
      }
    }
    return false;
  }

  private static boolean dependsOn(Transaction t, Set<String> producers) {
    for (Transaction.Input in : t.readInputs()) {
      if (producers.contains(hex(in.txId()))) {
        return true;
      }
    }
    if (t.collateral() != null) {
      for (Transaction.Input in : t.collateral().inputs()) {
        if (producers.contains(hex(in.txId()))) {
          return true;
        }
      }
    }
    return false;
  }

  private static String key(Transaction.Input in) {
    return hex(in.txId()) + "#" + in.index();
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }
}
