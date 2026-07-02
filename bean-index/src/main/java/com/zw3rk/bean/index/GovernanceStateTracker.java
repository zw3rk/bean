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

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.ToLongFunction;

/**
 * The <b>vote-delegation graph</b> the cardanoscan governance surface needs to attribute DRep
 * <b>voting power</b> — the on-chain-derivable half that neither {@link LedgerProjection} (which
 * drops the DRep target of a vote delegation — it keeps only the stake→pool edge) nor the
 * ledger-accounting {@code LedgerState} (whose {@code StakeDelegationCerts} {@code skipValue()}s
 * the DRep) tracks. It folds the same blocks the index does, off the same {@link ChainEventBus},
 * and is rollback-aware (an inverse-op journal mirroring {@link LedgerProjection}).
 *
 * <p><b>What it tracks:</b> for every stake credential, the {@link Cert.DRep} it currently
 * delegates its <em>vote</em> to — set by a {@code vote_deleg}/{@code stake_vote_deleg} certificate
 * (Conway on-chain tags 9/10) or a {@code (stake_)vote_reg_deleg} certificate (tags 12/13), and
 * cleared when the credential deregisters ({@code unreg_staking}). Pool-only delegations ({@code
 * Delegatee.Stake}) carry no vote target and are ignored. A reverse index (DRep → its delegating
 * credentials) makes {@link #votingPowerOf} an O(delegators) fold.
 *
 * <p><b>Voting power</b> = the total <em>active</em> stake of the credentials that vote-delegate to
 * a DRep. This class only owns the delegation graph; the per-credential stake is supplied by the
 * caller as a {@link ToLongFunction} (in production, the ledger {@code set}-snapshot stake — the
 * exact per-epoch distribution ratification weights DRep votes by — via the accounting projection),
 * so the tracker stays free of any ledger-accounting dependency and is trivially unit-testable with
 * a known-stake function.
 *
 * <p><b>Scope / honesty:</b> this is <em>delegation</em> state, not <em>ratification</em> state.
 * The current constitutional-committee membership + threshold (governance enactment of {@code
 * update_committee} actions) is out of the accounting scope and is <em>not</em> tracked here. Like
 * the DRep/anchor projections, it is re-derived by re-folding the post-bootstrap tail on start (not
 * persisted): on a snapshot-bootstrapped index it therefore sees only vote delegations cast
 * <em>after</em> the snapshot; a from-genesis fold sees them all.
 *
 * <p>Thread-confined: folds on the single index-writer thread, exactly like {@link
 * LedgerProjection}.
 */
public final class GovernanceStateTracker {

  /** Stake credential → the DRep it currently vote-delegates to. */
  private final Map<Credential, Cert.DRep> voteDelegation = new HashMap<>();

  /** Reverse index: DRep → the set of stake credentials that vote-delegate to it. */
  private final Map<Cert.DRep, Set<Credential>> delegatorsByDrep = new HashMap<>();

  private final Deque<Undo> undoLog = new ArrayDeque<>();
  private final int maxRollbackDepth;
  private IndexPoint tip;

  public GovernanceStateTracker() {
    this(InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public GovernanceStateTracker(int maxRollbackDepth) {
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.maxRollbackDepth = maxRollbackDepth;
  }

  // ================================ ingest ======================================================

  /** Fold one block's vote-delegation certificates (valid transactions only). */
  public void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: " + block.point() + " <= tip " + tip);
    }
    Undo undo = new Undo(tip);
    for (BlockTransaction btx : block.transactions()) {
      if (!btx.valid()) {
        continue; // phase-2-failed txs apply no certificates (only collateral)
      }
      Transaction tx = btx.tx();
      for (Cert cert : tx.certificates().certs()) {
        foldCert(undo, cert);
      }
    }
    undoLog.addLast(undo);
    while (undoLog.size() > maxRollbackDepth) {
      undoLog.removeFirst();
    }
    tip = block.point();
  }

  private void foldCert(Undo undo, Cert cert) {
    switch (cert) {
      case Cert.DelegStaking d ->
          voteTargetOf(d.delegatee()).ifPresent(dr -> set(undo, d.stake(), dr));
      case Cert.RegDeleg d -> voteTargetOf(d.delegatee()).ifPresent(dr -> set(undo, d.stake(), dr));
      case Cert.UnRegStaking u -> clear(undo, u.stake());
      default -> {
        /* pool-only delegations + pool/DRep/committee certs carry no vote-delegation edge */
      }
    }
  }

  /** The vote target of a delegatee, if it carries one ({@code Stake}-only delegations do not). */
  private static Optional<Cert.DRep> voteTargetOf(Cert.Delegatee delegatee) {
    return switch (delegatee) {
      case Cert.Delegatee.Vote v -> Optional.of(v.drep());
      case Cert.Delegatee.StakeVote sv -> Optional.of(sv.drep());
      case Cert.Delegatee.Stake ignored -> Optional.empty();
    };
  }

  /** Point {@code stake}'s vote delegation at {@code drep}, keeping the reverse index in step. */
  private void set(Undo undo, Credential stake, Cert.DRep drep) {
    Cert.DRep prev = voteDelegation.put(stake, drep);
    if (Objects.equals(prev, drep)) {
      return; // no-op re-delegation to the same DRep: nothing to invert
    }
    if (prev != null) {
      removeDelegator(prev, stake);
    }
    addDelegator(drep, stake);
    undo.add(
        () -> {
          removeDelegator(drep, stake);
          if (prev == null) {
            voteDelegation.remove(stake);
          } else {
            voteDelegation.put(stake, prev);
            addDelegator(prev, stake);
          }
        });
  }

  /** Drop {@code stake}'s vote delegation (it deregistered), keeping the reverse index in step. */
  private void clear(Undo undo, Credential stake) {
    Cert.DRep prev = voteDelegation.remove(stake);
    if (prev == null) {
      return;
    }
    removeDelegator(prev, stake);
    undo.add(
        () -> {
          voteDelegation.put(stake, prev);
          addDelegator(prev, stake);
        });
  }

  private void addDelegator(Cert.DRep drep, Credential stake) {
    delegatorsByDrep.computeIfAbsent(drep, k -> new HashSet<>()).add(stake);
  }

  private void removeDelegator(Cert.DRep drep, Credential stake) {
    Set<Credential> set = delegatorsByDrep.get(drep);
    if (set != null && set.remove(stake) && set.isEmpty()) {
      delegatorsByDrep.remove(drep);
    }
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

  /** The DRep a stake credential currently vote-delegates to, if any. */
  public Optional<Cert.DRep> voteDelegationOf(Credential stake) {
    return Optional.ofNullable(voteDelegation.get(stake));
  }

  /**
   * A read-only view of the whole {@code staker → Cert.DRep} vote-delegation graph — the forward
   * map this tracker folds. Symmetric with ledger-conway's {@code
   * VoteDelegationState.delegations()}; {@link BeanRatifyInputs#voteDelegationState} bridges it to
   * that ledger-conway type so the Conway ratify/enact engine can weight DRep votes by stake. The
   * returned map is an unmodifiable live view — read it on the writer thread (like every other
   * query here).
   */
  public Map<Credential, Cert.DRep> voteDelegations() {
    return Collections.unmodifiableMap(voteDelegation);
  }

  /** The stake credentials that currently vote-delegate to {@code drep}. Returns a copy. */
  public Set<Credential> delegatorsOf(Cert.DRep drep) {
    Set<Credential> set = delegatorsByDrep.get(drep);
    return set == null ? Set.of() : Collections.unmodifiableSet(new HashSet<>(set));
  }

  /** How many stake credentials currently vote-delegate to {@code drep}. */
  public int delegatorCount(Cert.DRep drep) {
    Set<Credential> set = delegatorsByDrep.get(drep);
    return set == null ? 0 : set.size();
  }

  /**
   * The stake-weighted voting power of {@code drep} = the sum of {@code stakeOf} over every
   * credential that vote-delegates to it. 0 for a DRep with no delegators.
   */
  public long votingPowerOf(Cert.DRep drep, ToLongFunction<Credential> stakeOf) {
    Objects.requireNonNull(stakeOf, "stakeOf");
    Set<Credential> set = delegatorsByDrep.get(drep);
    if (set == null) {
      return 0L;
    }
    long total = 0L;
    for (Credential c : set) {
      total += stakeOf.applyAsLong(c);
    }
    return total;
  }

  /** Convenience: {@link #votingPowerOf} for a credential (non-predefined) DRep. */
  public long votingPowerOfCredential(
      Credential drepCredential, ToLongFunction<Credential> stakeOf) {
    return votingPowerOf(new Cert.DRep.Cred(drepCredential), stakeOf);
  }

  /** The number of distinct DReps that currently hold at least one vote delegation. */
  public int delegatedDrepCount() {
    return delegatorsByDrep.size();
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
