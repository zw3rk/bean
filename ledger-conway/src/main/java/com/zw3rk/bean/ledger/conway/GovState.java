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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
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
 * <p>It also carries the {@link DRepActivity} of the same point (each DRep's expiry and the
 * dormant-epoch counter). This class does not fold it: the expiry moves with a transaction's votes,
 * proposals <em>and</em> DRep certificates in one order, which only the governance fold has
 * together ({@code GovernanceTracker}). It rides here so that everything that captures, freezes,
 * checkpoints or digests a governance state takes the expiries of the same instant with it.
 *
 * <p>Immutable: {@link #applyTx} returns a new {@code GovState}, leaving the receiver unchanged.
 */
public final class GovState {

  private final Map<GovActionId, ProposalProcedure> tabled;
  private final Map<GovActionId, VoteTable> votes;
  private final Map<GovActionId, ProposalMeta> proposalMeta;

  /** The DRep expiries and the dormant-epoch counter of this state's point; never null. */
  private final DRepActivity drepActivity;

  /**
   * The per-proposal fields a byte-exact {@code GovActionState} needs beyond the typed proposal +
   * votes: the epoch the proposal was tabled in ({@code gasProposedIn}), its expiry epoch ({@code
   * gasExpiresAfter} = {@code gasProposedIn + govActionLifetime}, cardano-ledger {@code
   * Gov.addAction}), and the <b>verbatim</b> {@code proposal_procedure} CBOR captured from the
   * tabling tx body (byte-exact, including the anchor the typed {@link ProposalProcedure} drops).
   * {@link #applyAll} records it only for proposals tabled by a <em>followed</em> block (a
   * snapshot-tabled proposal served from an in-memory snapshot needs no meta — it is served
   * verbatim from that snapshot instead); {@link #withProposalMeta} (WS87) additively attaches it
   * for a snapshot-tabled proposal too, once at boot, so a TRUST resume that lacks the in-memory
   * snapshot can still serve it. This is what lets the N2C {@code GetProposals} reply re-serialise
   * a byte-exact GovActionState for a post-snapshot proposal (closing residual 2) and, after WS87,
   * for a snapshot-tabled one surviving a TRUST resume.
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
  public static final GovState EMPTY =
      new GovState(Map.of(), Map.of(), Map.of(), DRepActivity.UNTRACKED);

  private GovState(
      Map<GovActionId, ProposalProcedure> tabled,
      Map<GovActionId, VoteTable> votes,
      Map<GovActionId, ProposalMeta> proposalMeta,
      DRepActivity drepActivity) {
    this.tabled = tabled;
    this.votes = votes;
    this.proposalMeta = proposalMeta;
    this.drepActivity = drepActivity;
  }

  /**
   * The DRep expiries and the dormant-epoch counter of this state's point. {@link
   * DRepActivity#UNTRACKED} unless {@link #withDRepActivity} gave it one: {@link #seeded} and
   * {@link #restore} know none.
   */
  public DRepActivity drepActivity() {
    return drepActivity;
  }

  /** This state with {@code activity} as its DRep expiries; proposals and votes unchanged. */
  public GovState withDRepActivity(DRepActivity activity) {
    java.util.Objects.requireNonNull(activity, "activity");
    return activity == drepActivity ? this : new GovState(tabled, votes, proposalMeta, activity);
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
    // Snapshot-seeded proposals carry no per-proposal meta by default — they are served verbatim
    // from the snapshot's GovActionState bytes, not re-serialised from this state. The caller may
    // attach it anyway via withProposalMeta (WS87), so it survives a checkpoint even when the
    // snapshot's own bytes are not re-read (a TRUST resume).
    return new GovState(new LinkedHashMap<>(tabled), copied, Map.of(), DRepActivity.UNTRACKED);
  }

  /**
   * Restore a governance state from its fully-decomposed checkpoint fields — the inverse of {@link
   * #tabledProposals()} / {@link #votes()} / {@link #proposalMeta(GovActionId)} — used by {@code
   * GovStateCheckpointCodec} (#157 WP-A, {@code lode/plan/157-ledger-checkpoint-resume.md}) to
   * reconstruct an exact {@code GovState} on node restart. Unlike {@link #seeded}, this restores
   * whatever {@link ProposalMeta} the checkpoint recorded for each tabled id — a followed-block
   * proposal always had it; a snapshot-tabled one has it only if {@link #withProposalMeta} (WS87)
   * attached it before the checkpoint was written (an older checkpoint has none, same as {@link
   * #seeded}). Defensive copies are taken of every input collection.
   */
  public static GovState restore(
      Map<GovActionId, ProposalProcedure> tabled,
      Map<GovActionId, Map<Voter, Vote>> votes,
      Map<GovActionId, ProposalMeta> proposalMeta) {
    Map<GovActionId, VoteTable> copiedVotes = new LinkedHashMap<>();
    votes.forEach((id, perVoter) -> copiedVotes.put(id, VoteTable.flat(perVoter)));
    return new GovState(
        new LinkedHashMap<>(tabled),
        copiedVotes,
        new LinkedHashMap<>(proposalMeta),
        DRepActivity.UNTRACKED);
  }

  /**
   * A new {@code GovState} with {@code meta} attached for already-tabled ids (WS87) — closes the
   * gap {@link #seeded}'s own javadoc names: a snapshot-tabled proposal is normally served verbatim
   * from the snapshot held in memory at boot, but that source is unavailable on a TRUST resume that
   * does not re-read the snapshot. Called once at boot, right after {@link #seeded}, with each
   * snapshot-tabled proposal's own byte-exact meta (its {@code gasProposedIn}/{@code
   * gasExpiresAfter}/verbatim procedure, {@code SnapshotGovStateLoader.decodeProposalMeta}), so
   * {@link #proposalMeta(GovActionId)} is populated uniformly for every tabled proposal regardless
   * of origin — which {@link com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec}
   * then persists for every tabled id, not only followed-block ones, closing the TRUST-resume gap.
   * An id in {@code meta} that is not (or no longer) tabled is ignored (defensive: the normal
   * caller only ever supplies ids this same boot step just tabled via {@link #seeded}).
   */
  public GovState withProposalMeta(Map<GovActionId, ProposalMeta> meta) {
    if (meta.isEmpty()) {
      return this;
    }
    Map<GovActionId, ProposalMeta> newMeta = new LinkedHashMap<>(proposalMeta);
    meta.forEach(
        (id, m) -> {
          if (tabled.containsKey(id)) {
            newMeta.put(id, m);
          }
        });
    return new GovState(tabled, votes, newMeta, drepActivity);
  }

  /**
   * Fold one transaction's governance in: table each proposal under {@code (txId, index)}, and
   * record each vote (a voter's later vote on the same action overwrites the earlier one). Returns
   * a new {@code GovState}; an empty {@link TxGovernance} returns {@code this} unchanged. This
   * overload records no per-proposal meta (the proposals it tables are not byte-reconstructible as
   * a GovActionState); {@link #applyAll} with a meta-carrying {@link TxGov} does.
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
    // Structural sharing with lazy copy-on-write: each outer map is shallow-copied only when it
    // is actually mutated, then one immutable vote overlay per touched action is attached for the
    // whole batch. This avoids cloning a hot action's full voter map on every block while keeping
    // prior GovState values rollback-safe. When nothing changed, returns `this`.
    Map<GovActionId, ProposalProcedure> newTabled = null;
    Map<GovActionId, VoteTable> newVotes = null;
    Map<GovActionId, ProposalMeta> newMeta = null;
    Map<GovActionId, Map<Voter, Vote>> changedVotes = null;
    for (TxGov t : txs) {
      TxGovernance gov = t.gov();
      if (gov.isEmpty()) {
        continue;
      }
      for (int i = 0; i < gov.proposals().size(); i++) {
        GovActionId id = new GovActionId(t.txId(), i);
        if (newTabled == null) {
          newTabled = new LinkedHashMap<>(tabled);
        }
        newTabled.put(id, gov.proposals().get(i));
        // Record the per-proposal meta a byte-exact GovActionState needs, when the fold supplied it
        // (proposedIn ≥ 0 and a parallel verbatim procedure for this proposal index).
        // gasExpiresAfter
        // = proposedIn + govActionLifetime (cardano-ledger Gov.addAction). Insertion-ordered so the
        // served Seq appends post-snapshot proposals in tabling order (proposalsActions order).
        if (t.proposedIn() >= 0 && i < t.rawProcedures().size()) {
          if (newMeta == null) {
            newMeta = new LinkedHashMap<>(proposalMeta);
          }
          newMeta.put(
              id,
              new ProposalMeta(
                  t.proposedIn(),
                  t.proposedIn() + t.govActionLifetime(),
                  t.rawProcedures().get(i)));
        }
      }
      if (!gov.votes().isEmpty()) {
        if (changedVotes == null) {
          changedVotes = new LinkedHashMap<>();
        }
        Map<GovActionId, Map<Voter, Vote>> acc = changedVotes;
        gov.votes()
            .forEach(
                (voter, perAction) ->
                    perAction.forEach(
                        (id, vote) ->
                            acc.computeIfAbsent(id, ignored -> new LinkedHashMap<>())
                                .put(voter, vote)));
      }
    }
    if (changedVotes != null) {
      // L-GOV2: attach votes only to a known action. Upstream adds a vote only when its id is
      // in `proposalsActionsMap proposals`, after the transaction's own proposals are folded
      // (proposalsAddVote is an OMap.adjust, a no-op for an absent id —
      // Conway/Rules/Gov.hs:569-613). An orphan table for an action never tabled is never
      // pruned: removeProposals only drops ids that were tabled. Judged against the whole
      // batch's proposals, not per transaction, so this adds no order dependency between the
      // transactions of one fold (an RB's own and its Endorser Block's); a chain-valid block
      // never votes before its action is tabled, so the two readings agree on valid input.
      Map<GovActionId, ProposalProcedure> tabledView = newTabled != null ? newTabled : tabled;
      for (Map.Entry<GovActionId, Map<Voter, Vote>> e : changedVotes.entrySet()) {
        GovActionId id = e.getKey();
        if (!tabledView.containsKey(id)) {
          continue;
        }
        if (newVotes == null) {
          newVotes = new LinkedHashMap<>(votes);
        }
        VoteTable existing = newVotes.get(id);
        newVotes.put(id, (existing == null ? VoteTable.empty() : existing).with(e.getValue()));
      }
    }
    if (newTabled == null && newVotes == null && newMeta == null) {
      return this;
    }
    return new GovState(
        newTabled != null ? newTabled : tabled,
        newVotes != null ? newVotes : votes,
        newMeta != null ? newMeta : proposalMeta,
        drepActivity);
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
    Map<PurposePrevKey, List<GovActionId>> childrenByPrev = null;
    for (GovActionId id : expired) {
      ProposalProcedure p = tabled.get(id);
      if (p == null) {
        continue; // removeWithDescendants would poll an untabled root and stop
      }
      if (childrenByPrev == null && RatifyRules.purposeOf(p.action()).isPresent()) {
        childrenByPrev = buildChildrenIndex();
      }
      removeWithDescendants(id, removed, childrenByPrev);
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
      if (childrenByPrev == null) {
        childrenByPrev = buildChildrenIndex();
      }
      Optional<GovActionId> parent = p.action().prevActionId();
      for (GovActionId sibling :
          childrenByPrev.getOrDefault(new PurposePrevKey(purpose.get(), parent), List.of())) {
        if (!sibling.equals(id)) {
          removeWithDescendants(sibling, removed, childrenByPrev);
        }
      }
    }
    return removed;
  }

  /** Add {@code root} (if tabled) and every same-purpose proposal chaining to it to {@code out}. */
  private void removeWithDescendants(
      GovActionId root,
      java.util.Set<GovActionId> out,
      Map<PurposePrevKey, List<GovActionId>> childrenByPrev) {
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
      // Non-null here: every chaining id dequeued was either a chaining root the caller indexed
      // for, or a child served from the index itself.
      for (GovActionId child :
          childrenByPrev.getOrDefault(
              new PurposePrevKey(purpose.get(), Optional.of(id)), List.of())) {
        work.add(child);
      }
    }
  }

  /** Index each chaining proposal under its {@code (purpose, prevActionId)} in table order. */
  private Map<PurposePrevKey, List<GovActionId>> buildChildrenIndex() {
    Map<PurposePrevKey, List<GovActionId>> index = new HashMap<>();
    for (Map.Entry<GovActionId, ProposalProcedure> e : tabled.entrySet()) {
      GovAction a = e.getValue().action();
      Optional<RatifyRules.Purpose> purpose = RatifyRules.purposeOf(a);
      if (purpose.isEmpty()) {
        continue; // TreasuryWithdrawals and InfoAction do not chain
      }
      index
          .computeIfAbsent(
              new PurposePrevKey(purpose.get(), a.prevActionId()), k -> new ArrayList<>())
          .add(e.getKey());
    }
    return index;
  }

  /** The {@code (purpose, prevActionId)} key a chaining proposal is indexed under. */
  private record PurposePrevKey(RatifyRules.Purpose purpose, Optional<GovActionId> prevId) {}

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
    return new GovState(newTabled, newVotes, newMeta, drepActivity);
  }

  /**
   * This state without the votes the DReps {@code dreps} cast on any tabled action: what GOV does
   * for the DReps a transaction's certificates unregister, after it has added that transaction's
   * own votes (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Gov.hs:610-625}, {@code
   * cleanupProposalVotes}: {@code gasDRepVotes} without the keys of every {@code UnRegDRepTxCert}).
   * A DRep that registers again starts with no vote. Committee and pool votes are other maps
   * upstream and stay here, as does the vote of a DRep whose credential differs only in being a key
   * or a script. An action left with no vote has no vote table, like one nobody voted on. Returns
   * {@code this} when no vote is removed.
   *
   * <p>{@link #applyAll} cannot do this itself: a {@link TxGovernance} holds a transaction's
   * proposals and votes, not its certificates. The fold that has both calls this after it.
   */
  public GovState withoutDRepVotes(java.util.Collection<Credential> dreps) {
    if (dreps.isEmpty() || votes.isEmpty()) {
      return this;
    }
    java.util.List<Voter> voters = dRepVoters(dreps);
    Map<GovActionId, VoteTable> newVotes = null;
    for (Map.Entry<GovActionId, VoteTable> entry : votes.entrySet()) {
      VoteTable table = entry.getValue();
      if (!votedByAny(table, voters)) {
        continue; // this action's table is shared with the receiver, untouched
      }
      Map<Voter, Vote> left = table.toMap();
      voters.forEach(left::remove);
      if (newVotes == null) {
        newVotes = new LinkedHashMap<>(votes);
      }
      if (left.isEmpty()) {
        newVotes.remove(entry.getKey());
      } else {
        newVotes.put(entry.getKey(), VoteTable.flat(left));
      }
    }
    return newVotes == null ? this : new GovState(tabled, newVotes, proposalMeta, drepActivity);
  }

  /**
   * The actions on which one of the DReps {@code dreps} has a vote: exactly the actions whose votes
   * {@link #withoutDRepVotes} changes, in this state's order. A fold that keeps an undo record
   * reads this before it removes the votes, so that it can record what each of those actions held
   * (the removal reaches actions the transaction itself never names).
   */
  public java.util.Set<GovActionId> actionsWithDRepVotes(java.util.Collection<Credential> dreps) {
    if (dreps.isEmpty() || votes.isEmpty()) {
      return java.util.Set.of();
    }
    java.util.List<Voter> voters = dRepVoters(dreps);
    java.util.Set<GovActionId> ids = new java.util.LinkedHashSet<>();
    for (Map.Entry<GovActionId, VoteTable> entry : votes.entrySet()) {
      if (votedByAny(entry.getValue(), voters)) {
        ids.add(entry.getKey());
      }
    }
    return ids;
  }

  /**
   * This state without the votes the stake pools {@code poolIds} (key hashes) cast on any tabled
   * action: what Dijkstra's POOLREAP does for the pools retiring at the epoch boundary
   * (cardano-ledger #6379, {@code Dijkstra/Rules/PoolReap.hs} {@code poolReapTransition}: {@code
   * gasStakePoolVotes} without the retiring pool ids, applied to every proposal). A pool that
   * retires and later re-registers starts with no vote. DRep and committee votes are other maps
   * upstream and stay here. Returns {@code this} when no vote is removed.
   */
  public GovState withoutStakePoolVotes(java.util.Collection<byte[]> poolIds) {
    return withoutStakePoolVotesExcept(poolIds, Map.of());
  }

  /**
   * As {@link #withoutStakePoolVotes}, except that a vote listed in {@code keepByAction} for its
   * action stands: the crossing block's own post-tick votes (cast after EPOCH/POOLREAP, so a pool
   * that retired at the boundary and re-registered in that block voted legally). The exemption is
   * per (action, voter): the pool's older vote on any other action is still removed. Returns
   * {@code this} when no vote is removed.
   */
  public GovState withoutStakePoolVotesExcept(
      java.util.Collection<byte[]> poolIds,
      java.util.Map<GovActionId, ? extends java.util.Collection<Voter>> keepByAction) {
    if (poolIds.isEmpty() || votes.isEmpty()) {
      return this;
    }
    java.util.List<Voter> voters = stakePoolVoters(poolIds);
    Map<GovActionId, VoteTable> newVotes = null;
    for (Map.Entry<GovActionId, VoteTable> entry : votes.entrySet()) {
      VoteTable table = entry.getValue();
      if (!votedByAny(table, voters)) {
        continue; // this action's table is shared with the receiver, untouched
      }
      java.util.Collection<Voter> keep =
          keepByAction == null ? null : keepByAction.get(entry.getKey());
      Map<Voter, Vote> left = table.toMap();
      int before = left.size();
      for (Voter voter : voters) {
        if (keep == null || !keep.contains(voter)) {
          left.remove(voter);
        }
      }
      if (left.size() == before) {
        continue; // every vote of these pools on this action is kept
      }
      if (newVotes == null) {
        newVotes = new LinkedHashMap<>(votes);
      }
      if (left.isEmpty()) {
        newVotes.remove(entry.getKey());
      } else {
        newVotes.put(entry.getKey(), VoteTable.flat(left));
      }
    }
    return newVotes == null ? this : new GovState(tabled, newVotes, proposalMeta, drepActivity);
  }

  /**
   * The actions on which one of the stake pools {@code poolIds} has a vote: exactly the actions
   * whose votes {@link #withoutStakePoolVotes} changes, in this state's order. A fold that keeps an
   * undo record reads this before it removes the votes (the {@link #actionsWithDRepVotes} twin).
   */
  public java.util.Set<GovActionId> actionsWithStakePoolVotes(
      java.util.Collection<byte[]> poolIds) {
    if (poolIds.isEmpty() || votes.isEmpty()) {
      return java.util.Set.of();
    }
    java.util.List<Voter> voters = stakePoolVoters(poolIds);
    java.util.Set<GovActionId> ids = new java.util.LinkedHashSet<>();
    for (Map.Entry<GovActionId, VoteTable> entry : votes.entrySet()) {
      if (votedByAny(entry.getValue(), voters)) {
        ids.add(entry.getKey());
      }
    }
    return ids;
  }

  /** The voters the stake-pool key hashes {@code poolIds} vote as (role {@code POOL_KEY}). */
  private static java.util.List<Voter> stakePoolVoters(java.util.Collection<byte[]> poolIds) {
    java.util.List<Voter> voters = new java.util.ArrayList<>(poolIds.size());
    for (byte[] poolId : poolIds) {
      voters.add(new Voter(Governance.Role.POOL_KEY, poolId));
    }
    return voters;
  }

  /** The voters the DRep credentials {@code dreps} vote as: a key or a script DRep each. */
  private static java.util.List<Voter> dRepVoters(java.util.Collection<Credential> dreps) {
    java.util.List<Voter> voters = new java.util.ArrayList<>(dreps.size());
    for (Credential drep : dreps) {
      voters.add(
          new Voter(
              drep.isScript() ? Governance.Role.DREP_SCRIPT : Governance.Role.DREP_KEY,
              drep.hash()));
    }
    return voters;
  }

  /** Whether {@code table} holds a vote of one of {@code voters}. */
  private static boolean votedByAny(VoteTable table, java.util.List<Voter> voters) {
    for (Voter voter : voters) {
      if (table.get(voter) != null) {
        return true;
      }
    }
    return false;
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
   * The gov-action ids that carry byte-exact {@link ProposalMeta}, in insertion order. Historically
   * only a followed-block-tabled proposal carried meta (hence the name) — so the served {@code
   * GetProposals} Seq appended these after the snapshot proposals in {@code proposalsActions}
   * order; since WS87 a snapshot-tabled proposal can carry meta too ({@link #withProposalMeta},
   * attached once at boot), so this may also include snapshot-origin ids. Only ids still tabled are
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
    return new GovState(tabled, compacted, proposalMeta, drepActivity);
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

    /**
     * The newest layer that holds {@code voter} answers. A loop down the chain, not a call into
     * {@code base} (CBOR-DEPTH): the chain grows by one layer per block that votes on the action,
     * and only a restart or a rollback flattens it, so a voter who votes in every block of an
     * action's lifetime (six epochs on mainnet) would grow the recursion past any thread stack.
     */
    @Override
    public Vote get(Voter voter) {
      VoteTable table = this;
      while (table instanceof OverlayVoteTable o) {
        if (o.latest.containsKey(voter)) {
          return o.latest.get(voter);
        }
        table = o.base;
      }
      return table.get(voter);
    }

    @Override
    public int size() {
      return size;
    }

    @Override
    public Map<Voter, Vote> toMap() {
      // Iterative single-map replay: walk the overlay chain pushing each `latest` layer, then
      // copy the root table once and replay the layers oldest-to-newest — one allocation no
      // matter how deep the chain is, instead of one intermediate map per overlay level.
      ArrayDeque<Map<Voter, Vote>> layers = new ArrayDeque<>();
      VoteTable root = this;
      while (root instanceof OverlayVoteTable o) {
        layers.push(o.latest);
        root = o.base;
      }
      Map<Voter, Vote> out = LinkedHashMap.newLinkedHashMap(this.size);
      if (root instanceof FlatVoteTable f) {
        out.putAll(f.votes);
      } else {
        out.putAll(root.toMap());
      }
      while (!layers.isEmpty()) {
        out.putAll(layers.pop());
      }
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
