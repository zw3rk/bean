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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.UnitInterval;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The <b>current constitutional-committee state</b> the cardanoscan governance surface needs — the
 * committee's members (each a cold credential → its authorized hot credential + term-end epoch),
 * plus the committee's quorum threshold and whether it currently stands (a no-confidence enactment
 * dissolves it). Neither {@link LedgerProjection} (which keeps only the tabled governance proposals
 * + raw votes) nor the ledger-accounting {@code LedgerState} tracks the committee's membership, so
 * this folds it — off the same {@link com.zw3rk.bean.index.ingest.ChainEventBus
 * ChainEventBus} the index does — and is rollback-aware (an inverse-op journal mirroring {@link
 * GovernanceStateTracker}).
 *
 * <p><b>What it tracks.</b> Starting from a <em>seed</em> committee (the snapshot/genesis
 * committee: cold credential → term epoch, plus the quorum threshold, plus any hot-credential
 * authorizations already in force), it folds the two committee-affecting certificates each followed
 * block carries:
 *
 * <ul>
 *   <li>{@link LedgerStateEventProjection.CommitteeHotAuthorized} ({@code auth_committee_hot}) — a
 *       member authorizes (or rotates to) a hot credential; committee members never vote with their
 *       cold key directly. Applied only to a cold credential that is a current member.
 *   <li>{@link LedgerStateEventProjection.CommitteeColdResigned} ({@code resign_committee_cold}) —
 *       a member resigns; its hot credential stops counting. It stays in the committee map (still a
 *       cold member until its term expires or an {@code UpdateCommittee} removes it) but holds no
 *       counting hot credential.
 * </ul>
 *
 * <p><b>Term expiry</b> is <em>not</em> a fold mutation — it is a pure function of the epoch a
 * query asks about: a member is expired at epoch {@code E} iff {@code E > termEpoch} (upstream
 * {@code committeeAcceptedRatio} ignores expired members). So the fold stores the term epoch per
 * member and {@link Member#activeAt(long)} / {@link #activeCountAt(long)} evaluate it at query
 * time.
 *
 * <p><b>Enactment gating.</b> An {@link GovAction.UpdateCommittee} (add/remove members + set the
 * quorum) or an {@link GovAction.NoConfidence} (dissolve the committee) only takes effect once it
 * is <em>ratified and enacted</em> at an epoch boundary. bean-index does not yet run RATIFY/ENACT
 * (that is out of the accounting scope — ADR-0033; the ratify wiring is tasks&nbsp;#68/#71), so
 * there is no production caller feeding enacted actions here today: the served committee is the
 * seed folded with the auth/resign certs and evaluated for term expiry — exactly the committee the
 * ledger holds until an enactment lands. The {@link #apply(IngestBlock, java.util.List) enactment
 * hook} is implemented and unit-tested so the ratify wiring can drive it (rollback-aware) with no
 * change here; until then it is exercised only by tests with synthetic enacted actions.
 *
 * <p><b>Scope / honesty.</b> Like the DRep/anchor/metadata projections, it is re-derived by
 * re-folding the post-bootstrap tail on start (not persisted): a snapshot-bootstrapped index seeds
 * the committee from the snapshot and folds auth/resign cast <em>after</em> the snapshot; a
 * from-genesis fold that seeds no committee sees only the certs (and cannot attribute a term epoch
 * to a cold credential it never saw seeded, so it ignores such certs — documented in {@link
 * #foldCommitteeEvent}).
 *
 * <p>Thread-confined: folds on the single index-writer thread, exactly like {@link
 * LedgerProjection}.
 */
public final class CommitteeStateTracker {

  /**
   * One committee member as folded: its term-end epoch, its currently-authorized hot credential (or
   * empty if it never authorized one or has since resigned), and whether its last authorization
   * action was a resignation (distinguishing a resigned member from one that simply never
   * authorized a hot credential — both hold no counting hot credential).
   */
  public record Member(long termEpoch, Optional<Credential> hotCredential, boolean resigned) {
    public Member {
      Objects.requireNonNull(hotCredential, "hotCredential");
    }

    /** A freshly-seeded/added member: known term, no hot credential yet, not resigned. */
    static Member of(long termEpoch) {
      return new Member(termEpoch, Optional.empty(), false);
    }

    /**
     * This member with {@code hot} authorized (supersedes any prior authorization / resignation).
     */
    Member withHot(Credential hot) {
      return new Member(termEpoch, Optional.of(hot), false);
    }

    /** This member after it resigns: its hot credential stops counting. */
    Member resign() {
      return new Member(termEpoch, Optional.empty(), true);
    }

    /** Whether this member's term has expired as of {@code epoch} ({@code epoch > termEpoch}). */
    public boolean expiredAt(long epoch) {
      return epoch > termEpoch;
    }

    /**
     * Whether this member's vote counts at {@code epoch}: it holds an authorized hot credential,
     * has not resigned, and its term has not expired (upstream {@code committeeAcceptedRatio}).
     */
    public boolean activeAt(long epoch) {
      return hotCredential.isPresent() && !resigned && !expiredAt(epoch);
    }
  }

  /** Cold credential → its folded {@link Member}. Insertion-ordered for a deterministic render. */
  private final Map<Credential, Member> members = new LinkedHashMap<>();

  /** The committee's quorum threshold (the ratio of counting members that must vote Yes). */
  private Ratio threshold;

  /**
   * Whether a committee currently stands. Seeded {@code true} when a committee is seeded; an
   * enacted {@link GovAction.NoConfidence} sets it {@code false} (and clears the members); a
   * subsequent enacted {@link GovAction.UpdateCommittee} re-establishes it.
   */
  private boolean committee;

  private final Deque<Undo> undoLog = new ArrayDeque<>();
  private final int maxRollbackDepth;
  private IndexPoint tip;

  /** An empty tracker (no committee seeded) — the from-genesis / pre-seed start. */
  public CommitteeStateTracker() {
    this(Map.of(), Map.of(), Ratio.ZERO, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  /**
   * Seed from a snapshot/genesis committee (cold credential → term epoch) + its quorum threshold,
   * with every member starting un-authorized (no hot credential). Default rollback depth.
   */
  public CommitteeStateTracker(Map<Credential, Long> seedMembers, Ratio threshold) {
    this(seedMembers, Map.of(), threshold, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  /**
   * Seed the full committee: the members (cold → term epoch), their in-force hot-credential
   * authorizations (cold → its hot credential; a cold present with {@link Optional#empty()} has
   * resigned; a cold absent from the map never authorized one), and the quorum threshold.
   *
   * @param seedMembers cold credential → term-end epoch (the snapshot {@code committee} members)
   * @param hotAuthorizations cold credential → its authorized hot credential (the snapshot {@code
   *     VState} committee authorizations); {@link Optional#empty()} = resigned
   * @param threshold the committee quorum ({@code unit_interval})
   * @param maxRollbackDepth how many folded blocks can be rolled back (the seed is never rolled
   *     off)
   */
  public CommitteeStateTracker(
      Map<Credential, Long> seedMembers,
      Map<Credential, Optional<Credential>> hotAuthorizations,
      Ratio threshold,
      int maxRollbackDepth) {
    Objects.requireNonNull(seedMembers, "seedMembers");
    Objects.requireNonNull(hotAuthorizations, "hotAuthorizations");
    this.threshold = Objects.requireNonNull(threshold, "threshold");
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.maxRollbackDepth = maxRollbackDepth;
    seedMembers.forEach(
        (cold, term) -> {
          Optional<Credential> hot = hotAuthorizations.getOrDefault(cold, Optional.empty());
          boolean resigned = hotAuthorizations.containsKey(cold) && hot.isEmpty();
          members.put(cold, new Member(term, hot, resigned));
        });
    this.committee = !members.isEmpty();
  }

  // ================================ ingest ======================================================

  /** Fold one block's committee certificates (valid transactions only). No enacted actions. */
  public void apply(IngestBlock block) {
    apply(block, java.util.List.of());
  }

  /**
   * Fold one block: first any governance actions <em>enacted</em> at the epoch boundary this block
   * begins ({@link GovAction.UpdateCommittee} / {@link GovAction.NoConfidence} — supplied by the
   * ratify wiring, empty until it lands, see the class doc), then the block's committee
   * certificates ({@code auth_committee_hot} / {@code resign_committee_cold}). Enactment precedes
   * the certs because the ledger's EPOCH/RATIFY transition runs before the new epoch's first block
   * body.
   */
  public void apply(IngestBlock block, java.util.List<GovAction> enactedActions) {
    Objects.requireNonNull(block, "block");
    Objects.requireNonNull(enactedActions, "enactedActions");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: " + block.point() + " <= tip " + tip);
    }
    Undo undo = new Undo(tip);
    for (GovAction enacted : enactedActions) {
      foldEnacted(undo, enacted);
    }
    for (var transaction : block.transactions()) {
      for (LedgerStateEventProjection.CommitteeEvent event :
          LedgerIndexingProjection.fromBlockTransaction(transaction).stateEvents().committee()) {
        foldCommitteeEvent(undo, event);
      }
    }
    undoLog.addLast(undo);
    while (undoLog.size() > maxRollbackDepth) {
      undoLog.removeFirst();
    }
    tip = block.point();
  }

  /**
   * Fold a committee authorization / resignation certificate; other certs carry no committee edge.
   */
  private void foldCommitteeEvent(Undo undo, LedgerStateEventProjection.CommitteeEvent event) {
    switch (event) {
      case LedgerStateEventProjection.CommitteeHotAuthorized authorization ->
          authHot(undo, credential(authorization.cold()), credential(authorization.hot()));
      case LedgerStateEventProjection.CommitteeColdResigned resignation ->
          resignCold(undo, credential(resignation.cold()));
    }
  }

  private static Credential credential(LedgerStateEventProjection.Credential credential) {
    return new Credential(credential.script(), credential.hash());
  }

  /**
   * A cold member authorizes {@code hot}. Only a cold credential that is a <em>current member</em>
   * can hold a counting hot credential, so an authorization for an unknown cold credential (never
   * seeded, never added by an enacted {@code UpdateCommittee}) is ignored — it is not a committee
   * member. This matches the served "current committee members" view; the ledger records the raw
   * authorization in its {@code VState} regardless, but a non-member's authorization never counts.
   */
  private void authHot(Undo undo, Credential cold, Credential hot) {
    Member prev = members.get(cold);
    if (prev == null) {
      return; // not a committee member: no counting hot credential to hold
    }
    replaceMember(undo, cold, prev, prev.withHot(hot));
  }

  /**
   * A cold member resigns: its hot credential stops counting (it stays a member until
   * term/removal).
   */
  private void resignCold(Undo undo, Credential cold) {
    Member prev = members.get(cold);
    if (prev == null) {
      return; // not a committee member
    }
    replaceMember(undo, cold, prev, prev.resign());
  }

  /** Replace a member's folded state, journaling the inverse (restore the prior state). */
  private void replaceMember(Undo undo, Credential cold, Member prev, Member next) {
    if (prev.equals(next)) {
      return; // no-op (e.g. re-authorizing the same hot credential): nothing to invert
    }
    members.put(cold, next);
    undo.add(() -> members.put(cold, prev));
  }

  /**
   * Apply an <em>enacted</em> governance action to the committee (see the enactment-gating note in
   * the class doc). An {@link GovAction.UpdateCommittee} removes the listed cold members, adds the
   * listed ones (cold → term epoch, un-authorized) and sets the quorum; a {@link
   * GovAction.NoConfidence} dissolves the committee (clears the members, drops {@code committee}).
   * The whole committee state (members map + threshold + {@code committee} flag) is snapshotted for
   * the inverse, since an enactment is a bulk change.
   */
  private void foldEnacted(Undo undo, GovAction enacted) {
    switch (enacted) {
      case GovAction.UpdateCommittee uc -> {
        snapshotForUndo(undo);
        for (Credential removed : uc.removed()) {
          members.remove(removed);
        }
        for (var added : uc.added()) {
          members.put(added.coldCredential(), Member.of(added.epoch()));
        }
        threshold = toRatio(uc.quorum());
        committee = true;
      }
      case GovAction.NoConfidence ignored -> {
        snapshotForUndo(undo);
        members.clear();
        committee = false;
      }
      default -> {
        /* other enacted actions (pparam/hardfork/constitution/…) don't touch the committee */
      }
    }
  }

  /** Journal a full-committee-state inverse (bulk enactment restore). */
  private void snapshotForUndo(Undo undo) {
    Map<Credential, Member> before = new LinkedHashMap<>(members);
    Ratio beforeThreshold = threshold;
    boolean beforeCommittee = committee;
    undo.add(
        () -> {
          members.clear();
          members.putAll(before);
          threshold = beforeThreshold;
          committee = beforeCommittee;
        });
  }

  private static Ratio toRatio(UnitInterval q) {
    return new Ratio(q.numerator(), q.denominator());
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

  /** Roll every folded block off, restoring the seeded committee (the bootstrap baseline). */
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

  /** The committee quorum threshold currently in force. */
  public Ratio threshold() {
    return threshold;
  }

  /**
   * Whether a committee currently stands (false after an enacted no-confidence, until re-elected).
   */
  public boolean hasCommittee() {
    return committee;
  }

  /** The current committee members (cold credential → {@link Member}). Returns an ordered copy. */
  public Map<Credential, Member> members() {
    return Collections.unmodifiableMap(new LinkedHashMap<>(members));
  }

  /** The folded state of a single cold member, if it is a current member. */
  public Optional<Member> member(Credential cold) {
    return Optional.ofNullable(members.get(cold));
  }

  /** How many members are current members (regardless of activity). */
  public int memberCount() {
    return members.size();
  }

  /** How many members' votes count as of {@code epoch} (authorized, not resigned, not expired). */
  public int activeCountAt(long epoch) {
    int n = 0;
    for (Member m : members.values()) {
      if (m.activeAt(epoch)) {
        n++;
      }
    }
    return n;
  }

  /** A block's inverse-op journal + the tip to restore (mirrors {@link GovernanceStateTracker}). */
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
