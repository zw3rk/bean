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

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The accumulating on-chain governance state — proposals tabled on the chain and the votes cast on
 * each — built by folding each transaction's {@link Governance.TxGovernance} as blocks apply.
 *
 * <p>Increment 2 of the live-pparams enactment milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}): <b>accumulation only</b>. A proposal is tabled
 * under its {@code gov_action_id = (proposing_tx_id, proposal_index)}; a voter's latest vote on an
 * action overwrites an earlier one (the ledger's re-vote rule). Ratification against thresholds,
 * enactment, expiry, and the prev-action-id chain are later increments (3–5).
 *
 * <p>Immutable: {@link #applyTx} returns a new {@code GovState}, leaving the receiver unchanged.
 */
public final class GovState {

  private final Map<GovActionId, ProposalProcedure> tabled;
  private final Map<GovActionId, VoteTable> votes;
  private final Map<GovActionId, ProposalMeta> proposalMeta;

  /**
   * The per-proposal fields a byte-exact {@code GovActionState} needs beyond the typed proposal +
   * votes: the epoch the proposal was tabled in ({@code gasProposedIn}), its expiry epoch ({@code
   * gasExpiresAfter} = {@code gasProposedIn + govActionLifetime}, cardano-ledger {@code
   * Gov.addAction}), and the <b>verbatim</b> {@code proposal_procedure} CBOR captured from the
   * tabling tx body (byte-exact, including the anchor the typed {@link ProposalProcedure} drops).
   * Recorded only for proposals tabled by a <em>followed</em> block (a snapshot-tabled proposal is
   * served verbatim from the snapshot, so it needs no meta here) — this is what lets the N2C {@code
   * GetProposals} reply re-serialise a byte-exact GovActionState for a post-snapshot proposal,
   * closing residual 2.
   */
  public record ProposalMeta(long proposedIn, long expiresAfter, byte[] rawProcedure) {
    public ProposalMeta {
      rawProcedure = rawProcedure.clone();
    }

    /** WARNING: returns the internal array (not a copy); callers must not mutate it. */
    @Override
    public byte[] rawProcedure() {
      return rawProcedure;
    }
  }

  /** The empty governance state (no tabled proposals, no votes). */
  public static final GovState EMPTY = new GovState(Map.of(), Map.of(), Map.of());

  private GovState(
      Map<GovActionId, ProposalProcedure> tabled,
      Map<GovActionId, VoteTable> votes,
      Map<GovActionId, ProposalMeta> proposalMeta) {
    this.tabled = tabled;
    this.votes = votes;
    this.proposalMeta = proposalMeta;
  }

  /**
   * Seed a gov-state from an existing set of tabled proposals + their votes — e.g. the proposals a
   * bootstrap snapshot's {@code ConwayGovState} already carries (predating the followed blocks).
   * Defensive copies are taken; subsequent {@link #applyTx} folds followed-block governance on top.
   */
  public static GovState seeded(
      Map<GovActionId, ProposalProcedure> tabled, Map<GovActionId, Map<Voter, Vote>> votes) {
    Map<GovActionId, VoteTable> copied = new LinkedHashMap<>();
    votes.forEach((id, perVoter) -> copied.put(id, VoteTable.flat(perVoter)));
    // Snapshot-seeded proposals carry no per-proposal meta — they are served verbatim from the
    // snapshot's GovActionState bytes, not re-serialised from this state.
    return new GovState(new LinkedHashMap<>(tabled), copied, Map.of());
  }

  /**
   * Restore a governance state from its fully-decomposed checkpoint fields — the inverse of {@link
   * #tabledProposals()} / {@link #votes()} / {@link #proposalMeta(GovActionId)} — used by {@code
   * GovStateCheckpointCodec} (#157 WP-A, {@code lode/plan/157-ledger-checkpoint-resume.md}) to
   * reconstruct an exact {@code GovState} on node restart. Unlike {@link #seeded}, this also
   * restores the per-proposal {@link ProposalMeta} a followed-block-tabled proposal carries — the
   * gap {@link #seeded} deliberately leaves empty (a snapshot-tabled proposal has no meta by
   * construction). Defensive copies are taken of every input collection.
   */
  public static GovState restore(
      Map<GovActionId, ProposalProcedure> tabled,
      Map<GovActionId, Map<Voter, Vote>> votes,
      Map<GovActionId, ProposalMeta> proposalMeta) {
    Map<GovActionId, VoteTable> copiedVotes = new LinkedHashMap<>();
    votes.forEach((id, perVoter) -> copiedVotes.put(id, VoteTable.flat(perVoter)));
    return new GovState(
        new LinkedHashMap<>(tabled), copiedVotes, new LinkedHashMap<>(proposalMeta));
  }

  /**
   * Fold one transaction's governance in: table each proposal under {@code (txId, index)}, and
   * record each vote (a voter's later vote on the same action overwrites the earlier one). Returns
   * a new {@code GovState}; an empty {@link TxGovernance} returns {@code this} unchanged. This
   * overload records no per-proposal meta (the proposals it tables are not byte-reconstructible as a
   * GovActionState); {@link #applyAll} with a meta-carrying {@link TxGov} does.
   */
  public GovState applyTx(byte[] txId, TxGovernance gov) {
    return applyAll(java.util.List.of(new TxGov(txId, gov)));
  }

  /**
   * One proposing transaction's id paired with its governance, for batch folding. When {@code
   * proposedIn} is non-negative the proposals it tables are recorded with the meta a byte-exact
   * GovActionState needs — {@code proposedIn} (the epoch) + the verbatim {@code rawProcedures} (one
   * per proposal, in tabling order, parallel to {@code gov.proposals()}); {@code expiresAfter} =
   * {@code proposedIn + govActionLifetime} (the {@code govActionLifetime} pparam) — so the live
   * GetProposals reply can serialise a post-snapshot proposal byte-exactly. A {@code proposedIn} of
   * {@code -1} (or absent raw procedures) records no meta (the legacy fold path).
   */
  public record TxGov(
      byte[] txId,
      TxGovernance gov,
      java.util.List<byte[]> rawProcedures,
      long proposedIn,
      long govActionLifetime) {

    /** Legacy: no per-proposal meta (no epoch / raw procedures). */
    public TxGov(byte[] txId, TxGovernance gov) {
      this(txId, gov, java.util.List.of(), -1, -1);
    }
  }

  /**
   * Fold a whole block's governance in a <b>single</b> copy of the outer maps, adding one
   * structurally-shared vote overlay for each touched action. Folding tx-by-tx copy-on-writes hot
   * action vote maps repeatedly; cloning a hot action's full voter map per block is still too much
   * for replay. Batching keeps the result identical (proposals tabled in tx/index order; a voter's
   * later vote overwrites its earlier one) while retaining rollback-safe immutable states. Empty
   * input returns {@code this} unchanged.
   */
  public GovState applyAll(java.util.List<TxGov> txs) {
    boolean any = false;
    for (TxGov t : txs) {
      if (!t.gov().isEmpty()) {
        any = true;
        break;
      }
    }
    if (!any) {
      return this;
    }
    // Structural sharing: shallow-copy the outer maps, then attach one immutable vote overlay per
    // touched action for the whole batch. This avoids cloning a hot action's full voter map on every
    // block while keeping prior GovState values rollback-safe.
    Map<GovActionId, ProposalProcedure> newTabled = new LinkedHashMap<>(tabled);
    Map<GovActionId, VoteTable> newVotes = new LinkedHashMap<>(votes);
    Map<GovActionId, ProposalMeta> newMeta = new LinkedHashMap<>(proposalMeta);
    Map<GovActionId, Map<Voter, Vote>> changedVotes = new LinkedHashMap<>();
    for (TxGov t : txs) {
      TxGovernance gov = t.gov();
      if (gov.isEmpty()) {
        continue;
      }
      for (int i = 0; i < gov.proposals().size(); i++) {
        GovActionId id = new GovActionId(t.txId(), i);
        newTabled.put(id, gov.proposals().get(i));
        // Record the per-proposal meta a byte-exact GovActionState needs, when the fold supplied it
        // (proposedIn ≥ 0 and a parallel verbatim procedure for this proposal index). gasExpiresAfter
        // = proposedIn + govActionLifetime (cardano-ledger Gov.addAction). Insertion-ordered so the
        // served Seq appends post-snapshot proposals in tabling order (proposalsActions order).
        if (t.proposedIn() >= 0 && i < t.rawProcedures().size()) {
          newMeta.put(
              id,
              new ProposalMeta(
                  t.proposedIn(),
                  t.proposedIn() + t.govActionLifetime(),
                  t.rawProcedures().get(i)));
        }
      }
      gov.votes()
          .forEach(
              (voter, perAction) ->
                  perAction.forEach(
                      (id, vote) ->
                          changedVotes
                              .computeIfAbsent(id, ignored -> new LinkedHashMap<>())
                              .put(voter, vote)));
    }
    changedVotes.forEach(
        (id, updates) -> {
          // L-GOV2: attach votes only to a known action. Upstream adds a vote only when its id is
          // in `proposalsActionsMap proposals`, after the transaction's own proposals are folded
          // (proposalsAddVote is an OMap.adjust, a no-op for an absent id —
          // Conway/Rules/Gov.hs:569-613). An orphan table for an action never tabled is never
          // pruned: removeProposals only drops ids that were tabled. Judged against the whole
          // batch's proposals, not per transaction, so this adds no order dependency between the
          // transactions of one fold (an RB's own and its Endorser Block's); a chain-valid block
          // never votes before its action is tabled, so the two readings agree on valid input.
          if (!newTabled.containsKey(id)) {
            return;
          }
          VoteTable existing = newVotes.get(id);
          newVotes.put(id, (existing == null ? VoteTable.empty() : existing).with(updates));
        });
    return new GovState(newTabled, newVotes, newMeta);
  }

  /**
   * L-GOVPRUNE: the ids upstream {@code proposalsApplyEnactment} removes at an epoch boundary
   * (cardano-ledger {@code a8202cd7f3}, {@code Conway/Governance/Proposals.hs:492-556}), in the
   * order it removes them:
   *
   * <ol>
   *   <li>every {@code expired} id <em>with its descendants</em> ({@code
   *       proposalsRemoveWithDescendants expiredGais}) — a descendant is a tabled proposal of the
   *       same purpose whose {@code prevGovActionId} chains to a removed one;
   *   <li>then, per {@code enacted} id in enactment order: the id itself, and — for a chaining
   *       purpose — its <em>siblings</em> (every other tabled proposal of that purpose whose parent
   *       is the same root, i.e. whose {@code prevGovActionId} equals the enacted one's) with their
   *       descendants. {@code TreasuryWithdrawals} and {@code InfoAction} do not chain, so only the
   *       id itself goes.
   * </ol>
   *
   * Ids not tabled here are ignored. Pure; {@link #removeProposals} applies the result.
   */
  public java.util.LinkedHashSet<GovActionId> idsRemovedByEnactment(
      java.util.List<GovActionId> enacted, java.util.Collection<GovActionId> expired) {
    java.util.LinkedHashSet<GovActionId> removed = new java.util.LinkedHashSet<>();
    for (GovActionId id : expired) {
      removeWithDescendants(id, removed);
    }
    for (GovActionId id : enacted) {
      ProposalProcedure p = tabled.get(id);
      if (p == null || removed.contains(id)) {
        continue;
      }
      removed.add(id);
      Optional<RatifyRules.Purpose> purpose = RatifyRules.purposeOf(p.action());
      if (purpose.isEmpty()) {
        continue;
      }
      Optional<GovActionId> parent = p.action().prevActionId();
      for (Map.Entry<GovActionId, ProposalProcedure> e : tabled.entrySet()) {
        GovAction a = e.getValue().action();
        if (!e.getKey().equals(id)
            && purpose.equals(RatifyRules.purposeOf(a))
            && parent.equals(a.prevActionId())) {
          removeWithDescendants(e.getKey(), removed);
        }
      }
    }
    return removed;
  }

  /** Add {@code root} (if tabled) and every same-purpose proposal chaining to it to {@code out}. */
  private void removeWithDescendants(GovActionId root, java.util.Set<GovActionId> out) {
    java.util.ArrayDeque<GovActionId> work = new java.util.ArrayDeque<>();
    work.add(root);
    while (!work.isEmpty()) {
      GovActionId id = work.poll();
      ProposalProcedure p = tabled.get(id);
      if (p == null || !out.add(id)) {
        continue;
      }
      Optional<RatifyRules.Purpose> purpose = RatifyRules.purposeOf(p.action());
      if (purpose.isEmpty()) {
        continue; // a non-chaining action has no children
      }
      for (Map.Entry<GovActionId, ProposalProcedure> e : tabled.entrySet()) {
        GovAction a = e.getValue().action();
        if (purpose.equals(RatifyRules.purposeOf(a)) && Optional.of(id).equals(a.prevActionId())) {
          work.add(e.getKey());
        }
      }
    }
  }

  /**
   * A new {@code GovState} with the given proposals (and their accumulated votes) removed — the
   * ENACT/expiry cleanup the ledger applies at each epoch boundary (a proposal that is enacted,
   * expired, or whose lineage is dropped leaves the tabled set). Ids not currently tabled are
   * ignored. Uses the same structural sharing as {@link #applyTx}.
   */
  public GovState removeProposals(java.util.Collection<GovActionId> ids) {
    if (ids.isEmpty()) {
      return this;
    }
    Map<GovActionId, ProposalProcedure> newTabled = new LinkedHashMap<>(tabled);
    Map<GovActionId, VoteTable> newVotes = new LinkedHashMap<>(votes);
    Map<GovActionId, ProposalMeta> newMeta = new LinkedHashMap<>(proposalMeta);
    for (GovActionId id : ids) {
      newTabled.remove(id);
      newVotes.remove(id);
      newMeta.remove(id);
    }
    return new GovState(newTabled, newVotes, newMeta);
  }

  /** All currently-tabled proposals, by gov-action id. */
  public Map<GovActionId, ProposalProcedure> tabledProposals() {
    return Collections.unmodifiableMap(tabled);
  }

  /** The tabled proposal with this id, if any. */
  public Optional<ProposalProcedure> proposal(GovActionId id) {
    return Optional.ofNullable(tabled.get(id));
  }

  /** The votes cast on an action so far (voter → their latest vote). */
  public Map<Voter, Vote> votesFor(GovActionId id) {
    VoteTable table = votes.get(id);
    return table == null ? Map.of() : Collections.unmodifiableMap(table.toMap());
  }

  /**
   * The byte-exact {@code GovActionState} meta ({@code proposedIn}/{@code expiresAfter}/verbatim
   * procedure) of a proposal tabled by a <em>followed</em> block, if recorded. Empty for a
   * snapshot-seeded proposal (served verbatim from the snapshot) or one folded via the legacy
   * meta-less path. Drives the N2C {@code GetProposals} reply for post-snapshot proposals.
   */
  public Optional<ProposalMeta> proposalMeta(GovActionId id) {
    return Optional.ofNullable(proposalMeta.get(id));
  }

  /**
   * The gov-action ids of proposals tabled by a followed block that carry byte-exact {@link
   * ProposalMeta}, in tabling (insertion) order — so the served {@code GetProposals} Seq appends them
   * after the snapshot proposals in {@code proposalsActions} order. Only ids still tabled are
   * included (an enacted/expired one was dropped by {@link #removeProposals}).
   */
  public java.util.List<GovActionId> postSnapshotProposalIds() {
    java.util.List<GovActionId> ids = new java.util.ArrayList<>(proposalMeta.size());
    for (GovActionId id : proposalMeta.keySet()) {
      if (tabled.containsKey(id)) {
        ids.add(id);
      }
    }
    return ids;
  }

  /** All accumulated votes, keyed by gov-action id then voter. */
  public Map<GovActionId, Map<Voter, Vote>> votes() {
    Map<GovActionId, Map<Voter, Vote>> copy = new LinkedHashMap<>();
    votes.forEach((id, perVoter) -> copy.put(id, Collections.unmodifiableMap(perVoter.toMap())));
    return Collections.unmodifiableMap(copy);
  }

  /**
   * Return an equivalent state with each accumulated vote table flattened. This is intentionally
   * explicit instead of automatic: rollback-aware callers can compact only after their rollback
   * window has advanced, avoiding repeated full copies of hot governance actions in retained
   * checkpoints.
   */
  public GovState compactVotes() {
    if (votes.isEmpty()) {
      return this;
    }
    Map<GovActionId, VoteTable> compacted = new LinkedHashMap<>();
    votes.forEach((id, perVoter) -> compacted.put(id, perVoter.compact()));
    return new GovState(tabled, compacted, proposalMeta);
  }

  /** Number of tabled proposals. */
  public int tabledCount() {
    return tabled.size();
  }

  /**
   * Immutable, structurally-shared voter table for one governance action. A hot action can receive
   * votes across thousands of blocks; cloning its whole voter map on every block is both quadratic
   * and breaks heap sizing during replay. Overlay tables append the current block's changes without
   * copying the base. {@link #compactVotes()} flattens overlays at a caller-controlled cadence.
   */
  private interface VoteTable {
    static VoteTable empty() {
      return FlatVoteTable.EMPTY;
    }

    static VoteTable flat(Map<Voter, Vote> votes) {
      return votes.isEmpty() ? empty() : new FlatVoteTable(new LinkedHashMap<>(votes));
    }

    Vote get(Voter voter);

    int size();

    Map<Voter, Vote> toMap();

    VoteTable with(Map<Voter, Vote> updates);

    VoteTable compact();
  }

  private static final class FlatVoteTable implements VoteTable {
    private static final FlatVoteTable EMPTY = new FlatVoteTable(Map.of());

    private final Map<Voter, Vote> votes;

    private FlatVoteTable(Map<Voter, Vote> votes) {
      this.votes = votes;
    }

    @Override
    public Vote get(Voter voter) {
      return votes.get(voter);
    }

    @Override
    public int size() {
      return votes.size();
    }

    @Override
    public Map<Voter, Vote> toMap() {
      return new LinkedHashMap<>(votes);
    }

    @Override
    public VoteTable with(Map<Voter, Vote> updates) {
      return updates.isEmpty() ? this : new OverlayVoteTable(this, updates);
    }

    @Override
    public VoteTable compact() {
      return this;
    }
  }

  private static final class OverlayVoteTable implements VoteTable {
    private final VoteTable base;
    private final Map<Voter, Vote> latest;
    private final int size;

    private OverlayVoteTable(VoteTable base, Map<Voter, Vote> latest) {
      this.base = base;
      this.latest = new LinkedHashMap<>(latest);
      int s = base.size();
      for (Voter voter : latest.keySet()) {
        if (base.get(voter) == null) {
          s++;
        }
      }
      this.size = s;
    }

    @Override
    public Vote get(Voter voter) {
      return latest.containsKey(voter) ? latest.get(voter) : base.get(voter);
    }

    @Override
    public int size() {
      return size;
    }

    @Override
    public Map<Voter, Vote> toMap() {
      Map<Voter, Vote> out = base.toMap();
      out.putAll(latest);
      return out;
    }

    @Override
    public VoteTable with(Map<Voter, Vote> updates) {
      return updates.isEmpty() ? this : new OverlayVoteTable(this, updates);
    }

    @Override
    public VoteTable compact() {
      return VoteTable.flat(toMap());
    }
  }
}
