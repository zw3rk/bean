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

import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The accumulating vote-delegation state — which stake credential currently delegates its voting
 * power to which {@link DRep}, and which DRep credentials are currently registered — built by
 * folding each transaction's {@link TxDelegations} as blocks apply.
 *
 * <p>Increment 3b of the live-pparams enactment milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}): <b>delegation accumulation only</b>. A
 * staker's later vote-delegation overwrites its earlier one; a DRep registration adds to the
 * registered set and an unregistration removes it. Per the Conway ledger an unregistration does
 * <em>not</em> rewrite the delegators' records — their delegation survives, but the (now
 * unregistered) DRep's stake stops counting until it re-registers; so {@link #delegationOf} and
 * {@link #isRegistered} are deliberately independent.
 *
 * <p>Weighting these delegations by actual stake (from the UTxO/rewards at the epoch snapshot) to
 * produce the DRep stake distribution, and the vote tally against thresholds, are later increments
 * (4–5). Immutable: {@link #applyTx} returns a new state, leaving the receiver unchanged.
 */
public final class VoteDelegationState {

  private final Map<Credential, DRep> delegations; // staker -> its current DRep
  private final Set<Credential> registeredDReps; // currently-registered DRep credentials

  /** The empty state (no delegations, no registered DReps). */
  public static final VoteDelegationState EMPTY = new VoteDelegationState(Map.of(), Set.of());

  private VoteDelegationState(Map<Credential, DRep> delegations, Set<Credential> registeredDReps) {
    this.delegations = delegations;
    this.registeredDReps = registeredDReps;
  }

  /**
   * A state seeded from a bootstrap snapshot's vote-delegations ({@code staker → DRep}, {@link
   * SnapshotLoader#loadVoteDelegations}) — the byte-exact source for {@code
   * GetFilteredVoteDelegatees} before the live fold accumulates more. The DRep registration set is
   * left empty (a snapshot-seeded state tracks only the delegations the query needs; followed certs
   * grow the registered set).
   */
  public static VoteDelegationState ofDelegations(Map<Credential, DRep> delegations) {
    return new VoteDelegationState(Map.copyOf(delegations), Set.of());
  }

  /**
   * Restore a vote-delegation state from its fully-decomposed checkpoint fields (the current staker
   * → DRep delegations and the registered-DRep set) — used by {@code GovStateCheckpointCodec} (#157
   * WP-A, {@code lode/plan/157-ledger-checkpoint-resume.md}) to reconstruct an exact state on node
   * restart. Unlike {@link #ofDelegations}, this also restores the registered-DRep set (which a
   * snapshot-seeded state deliberately leaves empty). Defensive copies are taken of every input
   * collection.
   */
  public static VoteDelegationState restore(
      Map<Credential, DRep> delegations, Set<Credential> registeredDReps) {
    return new VoteDelegationState(Map.copyOf(delegations), Set.copyOf(registeredDReps));
  }

  /**
   * Fold one transaction's delegations in: register/unregister DRep credentials and record each
   * vote-delegation (a staker's later delegation overwrites the earlier one). Returns a new state;
   * an empty {@link TxDelegations} returns {@code this} unchanged.
   */
  public VoteDelegationState applyTx(TxDelegations d) {
    return applyAll(java.util.List.of(d));
  }

  /**
   * Fold a whole block's delegations in a <b>single</b> copy of the backing maps, rather than one
   * copy per transaction. Folding tx-by-tx (each a full {@code new LinkedHashMap<>(delegations)})
   * is O(map) per tx — O(map · txs) churn per block, and O(map · txs) per epoch — which at
   * Preprod/mainnet scale (10⁵ delegations × a delegation-surge epoch) generates millions of
   * short-lived map entries and OOMs the from-genesis replay via floating garbage. One copy per
   * block keeps the result identical (a later delegation still overwrites an earlier one, in tx
   * order) while cutting the allocation by the transactions-per-block factor. Empty input returns
   * {@code this} unchanged.
   */
  public VoteDelegationState applyAll(java.util.List<TxDelegations> ds) {
    boolean any = false;
    for (TxDelegations d : ds) {
      if (!d.isEmpty()) {
        any = true;
        break;
      }
    }
    if (!any) {
      return this;
    }
    Map<Credential, DRep> newDelegations = new LinkedHashMap<>(delegations);
    Set<Credential> newRegistered = new LinkedHashSet<>(registeredDReps);
    for (TxDelegations d : ds) {
      newRegistered.addAll(d.dRepRegistrations());
      d.dRepUnregistrations().forEach(newRegistered::remove);
      for (VoteDelegation vd : d.voteDelegations()) {
        newDelegations.put(vd.staker(), vd.target());
      }
    }
    return new VoteDelegationState(newDelegations, newRegistered);
  }

  /** The DRep this staker currently delegates its voting power to, if any. */
  public Optional<DRep> delegationOf(Credential staker) {
    return Optional.ofNullable(delegations.get(staker));
  }

  /** Whether this DRep credential is currently registered. */
  public boolean isRegistered(Credential dRep) {
    return registeredDReps.contains(dRep);
  }

  /** All current staker → DRep vote-delegations. */
  public Map<Credential, DRep> delegations() {
    return Collections.unmodifiableMap(delegations);
  }

  /** The currently-registered DRep credentials. */
  public Set<Credential> registeredDReps() {
    return Collections.unmodifiableSet(registeredDReps);
  }
}
