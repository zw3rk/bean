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

import com.zw3rk.bean.ledger.conway.DelegationCerts.CertificateStep;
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
 * <p>A staker's later vote-delegation overwrites its account delegation. {@code unreg_drep} sets
 * that delegation to nothing for every staker still in the DRep's {@code drepDelegs}
 * (cardano-ledger {@code a8202cd7f3}, {@code GovCert.hs:233-254}), at every protocol version.
 * Re-delegation of an existing account only inserts into the new DRep's set during the bootstrap
 * phase (major &lt; 10, {@code Deleg.hs:350-375}, issue #4772); from major 10 it moves. Entering
 * major 10 rebuilds the sets ({@code HardFork.hs:75-105}). The gov checkpoint stores the account
 * map ({@link #delegations()}); the reverse sets are rebuilt from it on restore, which is the
 * post-migration shape. PV9 multi-membership lives only until that restore or the migration.
 *
 * <p>Weighting these delegations by actual stake (from the UTxO/rewards at the epoch snapshot) to
 * produce the DRep stake distribution, and the vote tally against thresholds, are later increments
 * (4–5). Immutable: {@link #applyTx} returns a new state, leaving the receiver unchanged.
 */
public final class VoteDelegationState {

  /** Conway genesis protocol major. Bootstrap delegation rules apply below {@link #POST_BOOTSTRAP_MAJOR}. */
  public static final int CONWAY_GENESIS_MAJOR = 9;

  /** Conway bootstrap ends at the transition into major 10 ({@code Deleg.hs} / {@code HardFork.hs}). */
  public static final int POST_BOOTSTRAP_MAJOR = 10;

  private final Map<Credential, DRep> delegations; // staker -> its current DRep
  private final Set<Credential> registeredDReps; // currently-registered DRep credentials

  /**
   * Upstream {@code drepDelegs}. A staker may sit in more than one set during the bootstrap phase.
   * Format 2 of the gov checkpoint stores this map. A format-1 restore still rebuilds it from
   * {@link #delegations}, which is the post-migration shape, and that resume is refused below
   * major 10.
   */
  private final Map<Credential, Set<Credential>> drepDelegs;

  /** Enacted protocol major this state was folded at. Conway genesis is 9. */
  private final int enactedMajor;

  /** The empty state (no delegations, no registered DReps), at Conway genesis major 9. */
  public static final VoteDelegationState EMPTY =
      new VoteDelegationState(Map.of(), Set.of(), Map.of(), CONWAY_GENESIS_MAJOR);

  private VoteDelegationState(
      Map<Credential, DRep> delegations,
      Set<Credential> registeredDReps,
      Map<Credential, Set<Credential>> drepDelegs,
      int enactedMajor) {
    this.delegations = delegations;
    this.registeredDReps = registeredDReps;
    this.drepDelegs = drepDelegs;
    this.enactedMajor = enactedMajor;
  }

  /**
   * A state seeded from a bootstrap snapshot's vote-delegations ({@code staker → DRep}, {@link
   * SnapshotLoader#loadVoteDelegations}) — the byte-exact source for {@code
   * GetFilteredVoteDelegatees} before the live fold accumulates more. The DRep registration set is
   * left empty (a snapshot-seeded state tracks only the delegations the query needs; followed certs
   * grow the registered set).
   */
  public static VoteDelegationState ofDelegations(Map<Credential, DRep> delegations) {
    Map<Credential, DRep> forward = Map.copyOf(delegations);
    return new VoteDelegationState(forward, Set.of(), reverseFrom(forward), CONWAY_GENESIS_MAJOR);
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
    Map<Credential, DRep> forward = Map.copyOf(delegations);
    return new VoteDelegationState(
        forward, Set.copyOf(registeredDReps), reverseFrom(forward), CONWAY_GENESIS_MAJOR);
  }

  /**
   * Format-2 restore: the account map, the registered set, the PV9 multi-sets, and the enacted
   * major. Does not rebuild the sets from the account map.
   */
  public static VoteDelegationState restore(
      Map<Credential, DRep> delegations,
      Set<Credential> registeredDReps,
      Map<Credential, Set<Credential>> drepDelegs,
      int enactedMajor) {
    return new VoteDelegationState(
        Map.copyOf(delegations),
        Set.copyOf(registeredDReps),
        freeze(mutableReverse(drepDelegs == null ? Map.of() : drepDelegs)),
        enactedMajor);
  }

  /** The enacted major stored with this state. */
  public int enactedMajor() {
    return enactedMajor;
  }

  /** {@code drepDelegs}, credentialed DRep to stake credentials. Empty sets are omitted. */
  public Map<Credential, Set<Credential>> drepDelegs() {
    return Collections.unmodifiableMap(drepDelegs);
  }

  /** Same sets and accounts, recorded at {@code major}. */
  public VoteDelegationState withEnactedMajor(int major) {
    if (major == enactedMajor) {
      return this;
    }
    return new VoteDelegationState(delegations, registeredDReps, drepDelegs, major);
  }

  /**
   * Fold one transaction at protocol major 10 or later (a move, not the bootstrap insert). An empty
   * {@link TxDelegations} returns {@code this} unchanged.
   */
  public VoteDelegationState applyTx(TxDelegations d) {
    return applyAll(java.util.List.of(d));
  }

  /** {@link #applyAll(java.util.List, int)} at major 10. */
  public VoteDelegationState applyAll(java.util.List<TxDelegations> ds) {
    return applyAll(ds, POST_BOOTSTRAP_MAJOR);
  }

  /**
   * Fold a whole block in one copy of the maps, one certificate at a time, in {@link
   * TxDelegations#certificateOrder()}. Major &lt; 10 keeps a re-delegated staker in the old
   * credentialed DRep's set ({@code preserveIncorrectDelegation}). Unregistering that DRep then
   * clears the account even if it has since moved. Empty input returns {@code this}.
   */
  public VoteDelegationState applyAll(java.util.List<TxDelegations> ds, int protocolMajor) {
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
    boolean bootstrap = protocolMajor < POST_BOOTSTRAP_MAJOR;
    Map<Credential, DRep> forward = new LinkedHashMap<>(delegations);
    Set<Credential> registered = new LinkedHashSet<>(registeredDReps);
    Map<Credential, Set<Credential>> reverse = mutableReverse(drepDelegs);
    for (TxDelegations d : ds) {
      for (CertificateStep step : d.certificateOrder()) {
        applyStep(step, bootstrap, forward, registered, reverse);
      }
    }
    return new VoteDelegationState(
        Map.copyOf(forward), Set.copyOf(registered), freeze(reverse), enactedMajor);
  }

  private static void applyStep(
      CertificateStep step,
      boolean bootstrap,
      Map<Credential, DRep> forward,
      Set<Credential> registered,
      Map<Credential, Set<Credential>> reverse) {
    switch (step) {
      case CertificateStep.RegisterDRep reg -> registered.add(reg.drep());
      case CertificateStep.UnregisterDRep unreg -> {
        registered.remove(unreg.drep());
        Set<Credential> members = reverse.remove(unreg.drep());
        if (members != null) {
          for (Credential staker : members) {
            forward.remove(staker);
          }
        }
      }
      case CertificateStep.DeregisterStake drop -> {
        Credential staker = drop.staker();
        DRep prior = forward.remove(staker);
        Credential old = credentialOf(prior);
        if (old != null) {
          removeMember(reverse, old, staker);
        }
      }
      case CertificateStep.Delegate vote ->
          applyVote(vote.delegation(), bootstrap, forward, reverse);
    }
  }

  private static void applyVote(
      VoteDelegation vd,
      boolean bootstrap,
      Map<Credential, DRep> forward,
      Map<Credential, Set<Credential>> reverse) {
    boolean existed = forward.containsKey(vd.staker());
    DRep prior = forward.get(vd.staker());
    Credential old = credentialOf(prior);
    Credential neu = credentialOf(vd.target());
    forward.put(vd.staker(), vd.target());
    boolean insertOnly = neu != null && (!existed || bootstrap);
    if (insertOnly) {
      addMember(reverse, neu, vd.staker());
    } else if (existed) {
      if (old != null && (neu == null || !old.equals(neu))) {
        removeMember(reverse, old, vd.staker());
      }
      if (neu != null && (old == null || !old.equals(neu))) {
        addMember(reverse, neu, vd.staker());
      }
    } else if (neu != null) {
      addMember(reverse, neu, vd.staker());
    }
  }

  /**
   * Transition into protocol major 10 ({@code HardFork.hs:82-105}). Resets every {@code drepDelegs},
   * drops an account delegation to a DRep that is not registered, and rebuilds the sets from what
   * remains. Abstain and no-confidence delegations stay.
   */
  public VoteDelegationState migrateIntoProtocolVersion10() {
    Map<Credential, DRep> kept = new LinkedHashMap<>();
    Map<Credential, Set<Credential>> rebuilt = new LinkedHashMap<>();
    for (Map.Entry<Credential, DRep> e : delegations.entrySet()) {
      Credential cred = credentialOf(e.getValue());
      if (cred == null) {
        kept.put(e.getKey(), e.getValue());
      } else if (registeredDReps.contains(cred)) {
        kept.put(e.getKey(), e.getValue());
        addMember(rebuilt, cred, e.getKey());
      }
    }
    return new VoteDelegationState(Map.copyOf(kept), registeredDReps, freeze(rebuilt), enactedMajor);
  }

  /** Stake credentials in {@code drep}'s {@code drepDelegs}. Empty is nobody, not unknown. */
  public Set<Credential> delegatorsOf(Credential drep) {
    Set<Credential> members = drepDelegs.get(drep);
    return members == null || members.isEmpty() ? Set.of() : Set.copyOf(members);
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

  private static Credential credentialOf(DRep drep) {
    return drep instanceof DRep.Credentialed c ? c.credential() : null;
  }

  private static Map<Credential, Set<Credential>> reverseFrom(Map<Credential, DRep> forward) {
    Map<Credential, Set<Credential>> reverse = new LinkedHashMap<>();
    for (Map.Entry<Credential, DRep> e : forward.entrySet()) {
      Credential cred = credentialOf(e.getValue());
      if (cred != null) {
        addMember(reverse, cred, e.getKey());
      }
    }
    return freeze(reverse);
  }

  private static Map<Credential, Set<Credential>> mutableReverse(
      Map<Credential, Set<Credential>> reverse) {
    Map<Credential, Set<Credential>> copy = new LinkedHashMap<>();
    reverse.forEach((drep, members) -> copy.put(drep, new LinkedHashSet<>(members)));
    return copy;
  }

  private static Map<Credential, Set<Credential>> freeze(Map<Credential, Set<Credential>> reverse) {
    Map<Credential, Set<Credential>> out = new LinkedHashMap<>();
    reverse.forEach(
        (drep, members) -> {
          if (drep != null && members != null && !members.isEmpty()) {
            out.put(drep, Set.copyOf(members));
          }
        });
    return out.isEmpty() ? Map.of() : Map.copyOf(out);
  }

  private static void addMember(
      Map<Credential, Set<Credential>> reverse, Credential drep, Credential staker) {
    reverse.computeIfAbsent(drep, k -> new LinkedHashSet<>()).add(staker);
  }

  private static void removeMember(
      Map<Credential, Set<Credential>> reverse, Credential drep, Credential staker) {
    Set<Credential> members = reverse.get(drep);
    if (members == null) {
      return;
    }
    members.remove(staker);
    if (members.isEmpty()) {
      reverse.remove(drep);
    }
  }
}
