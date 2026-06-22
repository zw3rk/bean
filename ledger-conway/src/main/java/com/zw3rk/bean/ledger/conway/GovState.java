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
  private final Map<GovActionId, Map<Voter, Vote>> votes;

  /** The empty governance state (no tabled proposals, no votes). */
  public static final GovState EMPTY = new GovState(Map.of(), Map.of());

  private GovState(
      Map<GovActionId, ProposalProcedure> tabled, Map<GovActionId, Map<Voter, Vote>> votes) {
    this.tabled = tabled;
    this.votes = votes;
  }

  /**
   * Seed a gov-state from an existing set of tabled proposals + their votes — e.g. the proposals a
   * bootstrap snapshot's {@code ConwayGovState} already carries (predating the followed blocks).
   * Defensive copies are taken; subsequent {@link #applyTx} folds followed-block governance on top.
   */
  public static GovState seeded(
      Map<GovActionId, ProposalProcedure> tabled, Map<GovActionId, Map<Voter, Vote>> votes) {
    Map<GovActionId, Map<Voter, Vote>> copied = new LinkedHashMap<>();
    votes.forEach((id, perVoter) -> copied.put(id, new LinkedHashMap<>(perVoter)));
    return new GovState(new LinkedHashMap<>(tabled), copied);
  }

  /**
   * Fold one transaction's governance in: table each proposal under {@code (txId, index)}, and
   * record each vote (a voter's later vote on the same action overwrites the earlier one). Returns
   * a new {@code GovState}; an empty {@link TxGovernance} returns {@code this} unchanged.
   */
  public GovState applyTx(byte[] txId, TxGovernance gov) {
    if (gov.isEmpty()) {
      return this;
    }
    Map<GovActionId, ProposalProcedure> newTabled = new LinkedHashMap<>(tabled);
    for (int i = 0; i < gov.proposals().size(); i++) {
      newTabled.put(new GovActionId(txId, i), gov.proposals().get(i));
    }
    // Structural sharing: shallow-copy the outer votes map (the per-action inner maps stay shared
    // with the receiver, which never mutates them — GovState is immutable), then clone-on-write only
    // the inner maps this tx actually touches. That makes applyTx allocate O(touched actions) rather
    // than O(all accumulated votes) per call — without it, a vote-surge epoch is O(votes²) churn.
    Map<GovActionId, Map<Voter, Vote>> newVotes = new LinkedHashMap<>(votes);
    java.util.Set<GovActionId> clonedThisTx = new java.util.HashSet<>();
    gov.votes()
        .forEach(
            (voter, perAction) ->
                perAction.forEach(
                    (id, vote) -> {
                      Map<Voter, Vote> perVoter = newVotes.get(id);
                      if (clonedThisTx.add(id)) { // first touch this tx → copy-on-write (or create)
                        perVoter =
                            perVoter == null ? new LinkedHashMap<>() : new LinkedHashMap<>(perVoter);
                        newVotes.put(id, perVoter);
                      }
                      perVoter.put(voter, vote);
                    }));
    return new GovState(newTabled, newVotes);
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
    Map<GovActionId, Map<Voter, Vote>> newVotes = new LinkedHashMap<>(votes);
    for (GovActionId id : ids) {
      newTabled.remove(id);
      newVotes.remove(id);
    }
    return new GovState(newTabled, newVotes);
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
    return Collections.unmodifiableMap(votes.getOrDefault(id, Map.of()));
  }

  /** Number of tabled proposals. */
  public int tabledCount() {
    return tabled.size();
  }
}
