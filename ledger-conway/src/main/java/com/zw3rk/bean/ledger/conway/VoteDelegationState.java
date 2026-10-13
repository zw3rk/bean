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
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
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
 * phase (major &lt; 10, {@code Deleg.hs:350-375}, issue #4772); from major 10 it moves. The
 * bootstrap phase also admits a delegation to a DRep that is not registered ({@code
 * Deleg.hs:223-229}): the account points at it and it joins no set, because a set belongs to a
 * registered DRep and starts empty at its registration ({@code Deleg.hs:366-368}, {@code
 * GovCert.hs:229}). Entering major 10 rebuilds the sets ({@code HardFork.hs:75-105}). The gov
 * checkpoint stores the account map ({@link #delegations()}); the reverse sets are rebuilt from it
 * on restore, which is the post-migration shape. PV9 multi-membership lives only until that restore
 * or the migration.
 *
 * <p>Weighting these delegations by actual stake (from the UTxO/rewards at the epoch snapshot) to
 * produce the DRep stake distribution, and the vote tally against thresholds, are later increments
 * (4–5). Immutable: {@link #applyTx} returns a new state, leaving the receiver unchanged.
 *
 * <p><b>How the state is held.</b> The three collections are persistent ({@link PersistentMap},
 * {@link PersistentSet}): a fold returns a state that shares everything it did not touch with the
 * state before it, so a block costs in proportion to its certificates and not to the number of
 * delegations on the chain. Mainnet holds about 280,000 of them; copying the forward map, the
 * registered set and the reverse index for every block that carried a certificate was nine tenths
 * of the cold-boot replay ({@code reports/FS-P1.md}). A state a reader took stays the state it
 * took: a later fold builds new nodes and never writes to old ones. The collections iterate in an
 * order that depends on their keys alone, the same in every JVM.
 */
public final class VoteDelegationState {

  /**
   * Conway genesis protocol major. Bootstrap delegation rules apply below {@link
   * #POST_BOOTSTRAP_MAJOR}.
   */
  public static final int CONWAY_GENESIS_MAJOR = 9;

  /**
   * Conway bootstrap ends at the transition into major 10 ({@code Deleg.hs} / {@code HardFork.hs}).
   */
  public static final int POST_BOOTSTRAP_MAJOR = 10;

  /**
   * Orders two credentials whose hash codes are equal, inside the persistent collections: script
   * flag first, then the hash bytes, unsigned. The same order the gov checkpoint writes in.
   */
  private static final Comparator<Credential> CREDENTIAL_ORDER =
      Comparator.comparing(Credential::isScript)
          .thenComparing(Credential::hash, Arrays::compareUnsigned);

  private final PersistentMap<Credential, DRep> delegations; // staker -> its current DRep
  private final PersistentSet<Credential> registeredDReps; // currently-registered DRep credentials

  /**
   * Upstream {@code drepDelegs}. A staker may sit in more than one set during the bootstrap phase.
   * Format 2 of the gov checkpoint stores this map. A format-1 restore still rebuilds it from
   * {@link #delegations}, which is the post-migration shape, and that resume is refused below major
   * 10. No set in it is empty.
   */
  private final PersistentMap<Credential, PersistentSet<Credential>> drepDelegs;

  /** Enacted protocol major this state was folded at. Conway genesis is 9. */
  private final int enactedMajor;

  /** The empty state (no delegations, no registered DReps), at Conway genesis major 9. */
  public static final VoteDelegationState EMPTY =
      new VoteDelegationState(
          PersistentMap.empty(CREDENTIAL_ORDER),
          PersistentSet.empty(CREDENTIAL_ORDER),
          PersistentMap.empty(CREDENTIAL_ORDER),
          CONWAY_GENESIS_MAJOR);

  private VoteDelegationState(
      PersistentMap<Credential, DRep> delegations,
      PersistentSet<Credential> registeredDReps,
      PersistentMap<Credential, PersistentSet<Credential>> drepDelegs,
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
    PersistentMap<Credential, DRep> forward = PersistentMap.copyOf(delegations, CREDENTIAL_ORDER);
    return new VoteDelegationState(
        forward, PersistentSet.empty(CREDENTIAL_ORDER), reverseFrom(forward), CONWAY_GENESIS_MAJOR);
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
    PersistentMap<Credential, DRep> forward = PersistentMap.copyOf(delegations, CREDENTIAL_ORDER);
    return new VoteDelegationState(
        forward,
        PersistentSet.copyOf(registeredDReps, CREDENTIAL_ORDER),
        reverseFrom(forward),
        CONWAY_GENESIS_MAJOR);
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
        PersistentMap.copyOf(delegations, CREDENTIAL_ORDER),
        PersistentSet.copyOf(registeredDReps, CREDENTIAL_ORDER),
        reverseOf(drepDelegs == null ? Map.of() : drepDelegs),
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
   * Fold a whole block, one certificate at a time, in {@link TxDelegations#certificateOrder()}.
   * Major &lt; 10 keeps a re-delegated staker in the old credentialed DRep's set ({@code
   * preserveIncorrectDelegation}). Unregistering that DRep then clears the account even if it has
   * since moved. Major &lt; 10 adds a staker only to the set of a DRep that is registered when the
   * certificate is applied. Empty input returns {@code this}. The result shares with this state
   * everything the certificates did not touch; this state is not changed.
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
    Fold fold = new Fold(delegations, registeredDReps, drepDelegs);
    boolean bootstrap = protocolMajor < POST_BOOTSTRAP_MAJOR;
    for (TxDelegations d : ds) {
      for (CertificateStep step : d.certificateOrder()) {
        fold.apply(step, bootstrap);
      }
    }
    return new VoteDelegationState(fold.forward, fold.registered, fold.reverse, enactedMajor);
  }

  /**
   * The three collections while a batch of certificates folds into them. Each field always holds an
   * immutable value: a step replaces the reference and never writes into what it pointed at.
   */
  private static final class Fold {
    PersistentMap<Credential, DRep> forward;
    PersistentSet<Credential> registered;
    PersistentMap<Credential, PersistentSet<Credential>> reverse;

    Fold(
        PersistentMap<Credential, DRep> forward,
        PersistentSet<Credential> registered,
        PersistentMap<Credential, PersistentSet<Credential>> reverse) {
      this.forward = forward;
      this.registered = registered;
      this.reverse = reverse;
    }

    void apply(CertificateStep step, boolean bootstrap) {
      switch (step) {
        case CertificateStep.RegisterDRep reg -> registered = registered.with(reg.drep());
        case CertificateStep.UnregisterDRep unreg -> {
          registered = registered.without(unreg.drep());
          PersistentSet<Credential> members = reverse.get(unreg.drep());
          if (members != null) {
            reverse = reverse.without(unreg.drep());
            for (Credential staker : members) {
              forward = forward.without(staker);
            }
          }
        }
        case CertificateStep.DeregisterStake drop -> {
          Credential staker = drop.staker();
          DRep prior = forward.get(staker);
          forward = forward.without(staker);
          Credential old = credentialOf(prior);
          if (old != null) {
            removeMember(old, staker);
          }
        }
        case CertificateStep.Delegate vote -> applyVote(vote.delegation(), bootstrap);
      }
    }

    private void applyVote(VoteDelegation vd, boolean bootstrap) {
      DRep prior = forward.get(vd.staker());
      boolean existed = prior != null;
      Credential old = credentialOf(prior);
      Credential neu = credentialOf(vd.target());
      forward = forward.with(vd.staker(), vd.target());
      boolean insertOnly = neu != null && (!existed || bootstrap);
      if (insertOnly) {
        // Deleg.hs:366-368 inserts with Map.adjust on vsDReps: drepDelegs is a field of a
        // registered DRep's state, so a target that is not registered has no set to join. The
        // account pointer above is set all the same (:377-379). Only the bootstrap phase can meet
        // such a target: from major 10 the rule refuses the delegation (:223-229).
        if (!bootstrap || registered.contains(neu)) {
          addMember(neu, vd.staker());
        }
      } else if (existed) {
        if (old != null && (neu == null || !old.equals(neu))) {
          removeMember(old, vd.staker());
        }
        if (neu != null && (old == null || !old.equals(neu))) {
          addMember(neu, vd.staker());
        }
      } else if (neu != null) {
        addMember(neu, vd.staker());
      }
    }

    private void addMember(Credential drep, Credential staker) {
      PersistentSet<Credential> members = reverse.get(drep);
      PersistentSet<Credential> grown =
          (members == null ? PersistentSet.<Credential>empty(CREDENTIAL_ORDER) : members)
              .with(staker);
      if (grown != members) {
        reverse = reverse.with(drep, grown);
      }
    }

    private void removeMember(Credential drep, Credential staker) {
      PersistentSet<Credential> members = reverse.get(drep);
      if (members == null) {
        return;
      }
      PersistentSet<Credential> left = members.without(staker);
      if (left.isEmpty()) {
        reverse = reverse.without(drep);
      } else if (left != members) {
        reverse = reverse.with(drep, left);
      }
    }
  }

  /**
   * Transition into protocol major 10 ({@code HardFork.hs:82-105}). Resets every {@code
   * drepDelegs}, drops an account delegation to a DRep that is not registered, and rebuilds the
   * sets from what remains. Abstain and no-confidence delegations stay.
   */
  public VoteDelegationState migrateIntoProtocolVersion10() {
    PersistentMap<Credential, DRep> kept = delegations;
    Map<Credential, PersistentSet<Credential>> rebuilt = new HashMap<>();
    for (Map.Entry<Credential, DRep> e : delegations.entrySet()) {
      Credential cred = credentialOf(e.getValue());
      if (cred == null) {
        continue; // abstain / no-confidence: kept, in no set
      }
      if (registeredDReps.contains(cred)) {
        rebuilt.merge(
            cred,
            PersistentSet.<Credential>empty(CREDENTIAL_ORDER).with(e.getKey()),
            (members, one) -> members.with(e.getKey()));
      } else {
        kept = kept.without(e.getKey());
      }
    }
    return new VoteDelegationState(
        kept, registeredDReps, PersistentMap.copyOf(rebuilt, CREDENTIAL_ORDER), enactedMajor);
  }

  /**
   * This state with earlier values put back: what a rollback does with the undo record of the
   * blocks it removes ({@code GovernanceTracker.rollbackTo}). Each staker in {@code delegations}
   * gets the delegation given, or none when it is empty; each credential in {@code registered} is
   * registered or not as its flag says; each DRep in {@code drepDelegs} gets the set given, or no
   * set when it is {@code null} or empty. Whatever the three maps do not name stays as it is and is
   * shared with this state, so the cost follows the size of the undo record, not of the state. The
   * sets are put back as given and not rebuilt from the account map: during major 9 a staker can be
   * in more than one. The enacted major is kept.
   */
  public VoteDelegationState withRestored(
      Map<Credential, Optional<DRep>> delegations,
      Map<Credential, Boolean> registered,
      Map<Credential, Set<Credential>> drepDelegs) {
    PersistentMap<Credential, DRep> forward = this.delegations;
    for (Map.Entry<Credential, Optional<DRep>> e : delegations.entrySet()) {
      forward =
          e.getValue().isPresent()
              ? forward.with(e.getKey(), e.getValue().get())
              : forward.without(e.getKey());
    }
    PersistentSet<Credential> dreps = this.registeredDReps;
    for (Map.Entry<Credential, Boolean> e : registered.entrySet()) {
      dreps = e.getValue() ? dreps.with(e.getKey()) : dreps.without(e.getKey());
    }
    PersistentMap<Credential, PersistentSet<Credential>> reverse = this.drepDelegs;
    for (Map.Entry<Credential, Set<Credential>> e : drepDelegs.entrySet()) {
      Set<Credential> members = e.getValue();
      reverse =
          members == null || members.isEmpty()
              ? reverse.without(e.getKey())
              : reverse.with(e.getKey(), persistent(members));
    }
    return new VoteDelegationState(forward, dreps, reverse, enactedMajor);
  }

  /** {@code members} as a persistent set: itself when {@link #delegatorsOf} handed it out. */
  @SuppressWarnings("unchecked")
  private static PersistentSet<Credential> persistent(Set<Credential> members) {
    return members instanceof PersistentSet<?> held
        ? (PersistentSet<Credential>) held
        : PersistentSet.copyOf(members, CREDENTIAL_ORDER);
  }

  /**
   * Stake credentials in {@code drep}'s {@code drepDelegs}. Empty is nobody, not unknown. The set
   * is immutable and is the one this state holds: handing it back to {@link #withRestored} costs
   * nothing.
   */
  public Set<Credential> delegatorsOf(Credential drep) {
    PersistentSet<Credential> members = drepDelegs.get(drep);
    return members == null ? Set.of() : members;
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

  /** The reverse sets a forward map implies: each credentialed target's stakers. */
  private static PersistentMap<Credential, PersistentSet<Credential>> reverseFrom(
      PersistentMap<Credential, DRep> forward) {
    Map<Credential, PersistentSet<Credential>> reverse = new HashMap<>();
    forward.forEach(
        (staker, target) -> {
          Credential cred = credentialOf(target);
          if (cred != null) {
            reverse.merge(
                cred,
                PersistentSet.<Credential>empty(CREDENTIAL_ORDER).with(staker),
                (members, one) -> members.with(staker));
          }
        });
    return PersistentMap.copyOf(reverse, CREDENTIAL_ORDER);
  }

  /**
   * The given reverse sets as held here: a {@code null} DRep key and an empty set are left out, a
   * {@code null} set or member is refused.
   */
  private static PersistentMap<Credential, PersistentSet<Credential>> reverseOf(
      Map<Credential, Set<Credential>> sets) {
    PersistentMap<Credential, PersistentSet<Credential>> reverse =
        PersistentMap.empty(CREDENTIAL_ORDER);
    for (Map.Entry<Credential, Set<Credential>> e : sets.entrySet()) {
      Set<Credential> members = Objects.requireNonNull(e.getValue(), "members");
      if (e.getKey() != null && !members.isEmpty()) {
        reverse = reverse.with(e.getKey(), persistent(members));
      }
    }
    return reverse;
  }
}
