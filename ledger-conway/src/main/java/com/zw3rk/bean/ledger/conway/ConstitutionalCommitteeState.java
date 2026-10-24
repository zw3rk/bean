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

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The constitutional-committee view the transaction rules judge against (NDC-4 committee, the K
 * seam): the hot-key authorisations of the upstream {@code CommitteeState} plus the enacted
 * committee's members. It is the <b>committee seam</b> of the validators; it rides in {@link
 * CertState#committee()} so it travels with the existing pass / forge / block / Dijkstra
 * propagation of the certificate state.
 *
 * <p><b>Upstream semantics</b> (cardano-ledger pin {@code a8202cd7f3}, tag {@code
 * cardano-ledger-conway-1.22.1.0}; paths under {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/}):
 *
 * <ul>
 *   <li>{@code authorizations} is {@code csCommitteeCreds} ({@code State/CertState.hs}): cold →
 *       {@code CommitteeHotCredential hot} (present) or {@code CommitteeMemberResigned} ({@link
 *       Optional#empty()}). An <em>absent</em> cold credential was never authorised. It is keyed by
 *       any cold credential GOVCERT accepted (a current member or a potential future one), and is
 *       pruned at each epoch boundary to the enacted members ({@code Rules/Epoch.hs
 *       updateCommitteeState}).
 *   <li>{@code members} is the enacted committee {@code committeeMembers} (cold → term epoch). No
 *       rule here reads the term; it only decides who is <em>elected</em> ({@code Governance.hs
 *       authorizedElectedHotCommitteeCredentials}).
 * </ul>
 *
 * <p><b>Postures</b> ({@link Posture}). {@link #BOUNDARY_PENDING} and {@link #FALLBACK} (NDC-B18
 * fix4) behave as UNKNOWN for the rules and additionally make the forge withhold committee
 * transactions. {@link #UNKNOWN} means the committee is not wired (the validator must not claim a
 * verdict: it neither judges nor refuses, at admission (also under {@code requireCertState},
 * NDC-B1) and on a followed block, where it is "not judged"). {@link #EMPTY} means the committee is
 * known and there is none (upstream {@code SNothing}): every committee certificate is {@code
 * CommitteeIsUnknown} and every committee voter {@code VotersDoNotExist}. Anything else is a known
 * committee.
 *
 * <p>Immutable value: {@link #authorize}/{@link #resign} return a new instance and are the identity
 * on {@link #UNKNOWN} (an unwired committee has nothing to fold into).
 */
public record ConstitutionalCommitteeState(
    Map<Credential, Optional<Credential>> authorizations,
    Map<Credential, Long> members,
    Posture posture) {

  /**
   * How far the view can be trusted (NDC-B18 fix4). Only {@link #KNOWN} is judged. {@link #UNWIRED}
   * claims nothing and the forge withholds nothing (NDC-B1). {@link #BOUNDARY_PENDING} and {@link
   * #FALLBACK} claim nothing either, but the forge must not sign a committee-reading transaction
   * under them: the view is not the committee of the parent point.
   */
  public enum Posture {
    /** A committee state that is judged. */
    KNOWN,
    /** Not wired (NDC-B1): neither judged nor refused, nothing withheld at the forge. */
    UNWIRED,
    /**
     * The parent point is in an epoch the RATIFY monitor has not entered yet: the members and the
     * hot-key prune of the previous epoch are still in force. Present, not empty.
     */
    BOUNDARY_PENDING,
    /** No consistent parent pair was found and the live view would be another point's. */
    FALLBACK
  }

  /** Not wired: the validators must not judge committee rules against it. */
  public static final ConstitutionalCommitteeState UNKNOWN =
      new ConstitutionalCommitteeState(Map.of(), Map.of(), Posture.UNWIRED);

  /** Known and without a committee (upstream {@code SNothing}) and without authorisations. */
  public static final ConstitutionalCommitteeState EMPTY =
      new ConstitutionalCommitteeState(Map.of(), Map.of(), Posture.KNOWN);

  /**
   * The epoch of the parent point has not been entered by the RATIFY monitor (NDC-B18 fix4): not
   * judged, and withheld at the forge.
   */
  public static final ConstitutionalCommitteeState BOUNDARY_PENDING =
      new ConstitutionalCommitteeState(Map.of(), Map.of(), Posture.BOUNDARY_PENDING);

  /**
   * The parent point's committee was not retained (NDC-B18 fix4): not judged, withheld at the
   * forge.
   */
  public static final ConstitutionalCommitteeState FALLBACK =
      new ConstitutionalCommitteeState(Map.of(), Map.of(), Posture.FALLBACK);

  /**
   * The pre-fix4 shape: {@code true} is {@link Posture#KNOWN}, {@code false} {@link
   * Posture#UNWIRED}.
   */
  public ConstitutionalCommitteeState(
      Map<Credential, Optional<Credential>> authorizations,
      Map<Credential, Long> members,
      boolean known) {
    this(authorizations, members, known ? Posture.KNOWN : Posture.UNWIRED);
  }

  /** Whether this is a committee state the rules judge against. */
  public boolean known() {
    return posture == Posture.KNOWN;
  }

  /**
   * Whether the forge must not sign a committee-reading transaction under this view (NDC-B18 fix4):
   * {@link Posture#BOUNDARY_PENDING} and {@link Posture#FALLBACK}. {@link #UNKNOWN} withholds
   * nothing.
   */
  public boolean withheldFromForge() {
    return posture == Posture.BOUNDARY_PENDING || posture == Posture.FALLBACK;
  }

  /** Defensive immutable copies. */
  public ConstitutionalCommitteeState {
    authorizations = Map.copyOf(authorizations);
    members = Map.copyOf(members);
    // NDC fix5 (R9): a null posture would be read as "not withheld" (it equals no constant) and
    // as "not known", i.e. silently treated as an unwired view; refuse it where it is made.
    posture = java.util.Objects.requireNonNull(posture, "posture");
  }

  /** A known committee state. */
  public static ConstitutionalCommitteeState of(
      Map<Credential, Optional<Credential>> authorizations, Map<Credential, Long> members) {
    return new ConstitutionalCommitteeState(authorizations, members, Posture.KNOWN);
  }

  /**
   * Fold a {@code ConwayAuthCommitteeHotKey cold hot} (cert tag 14): the entry becomes {@code
   * CommitteeHotCredential hot}. Identity on {@link #UNKNOWN}.
   */
  public ConstitutionalCommitteeState authorize(Credential cold, Credential hot) {
    return known() ? withAuthorization(cold, Optional.of(hot)) : this;
  }

  /**
   * Fold a {@code ConwayResignCommitteeColdKey cold} (cert tag 15): the entry becomes {@code
   * CommitteeMemberResigned}. Identity on {@link #UNKNOWN}.
   */
  public ConstitutionalCommitteeState resign(Credential cold) {
    return known() ? withAuthorization(cold, Optional.empty()) : this;
  }

  private ConstitutionalCommitteeState withAuthorization(
      Credential cold, Optional<Credential> hot) {
    Map<Credential, Optional<Credential>> next = new HashMap<>(authorizations);
    next.put(cold, hot);
    return new ConstitutionalCommitteeState(next, members, Posture.KNOWN);
  }

  /**
   * Fold a transaction's committee certificates (tags 14 and 15) in order; any other certificate is
   * ignored. Identity on {@link #UNKNOWN}.
   */
  public ConstitutionalCommitteeState applyCerts(List<Cert> certs) {
    Map<Credential, Optional<Credential>> next = null;
    boolean isKnown = known();
    for (Cert c : certs) {
      switch (c) {
        case Cert.AuthHotCommittee a -> {
          if (isKnown) {
            if (next == null) {
              next = new HashMap<>(authorizations);
            }
            next.put(java.util.Objects.requireNonNull(a.cold()), Optional.of(a.hot()));
          }
        }
        case Cert.ResignColdCommittee r -> {
          if (isKnown) {
            if (next == null) {
              next = new HashMap<>(authorizations);
            }
            next.put(java.util.Objects.requireNonNull(r.cold()), Optional.empty());
          }
        }
        default -> {}
      }
    }
    return next == null ? this : new ConstitutionalCommitteeState(next, members, Posture.KNOWN);
  }

  /** Whether {@code cold} has resigned ({@code CommitteeMemberResigned}). */
  public boolean isResigned(Credential cold) {
    Optional<Credential> hot = authorizations.get(cold);
    return hot != null && hot.isEmpty();
  }

  /** Whether {@code cold} is a member of the enacted committee. */
  public boolean isMember(Credential cold) {
    return members.containsKey(cold);
  }

  /**
   * Every non-resigned hot credential (upstream {@code authorizedHotCommitteeCredentials}): a
   * committee voter is known iff its hot credential is in this set, elected or not.
   */
  public Set<Credential> authorizedHot() {
    Set<Credential> hot = new HashSet<>();
    for (Optional<Credential> h : authorizations.values()) {
      h.ifPresent(hot::add);
    }
    return hot;
  }

  /**
   * The hot credentials whose cold credential is a member of the enacted committee (upstream {@code
   * authorizedElectedHotCommitteeCredentials}: {@code csCommitteeCreds ∩ committeeMembers}, no term
   * check).
   */
  public Set<Credential> authorizedElectedHot() {
    Set<Credential> hot = new HashSet<>();
    for (Map.Entry<Credential, Optional<Credential>> e : authorizations.entrySet()) {
      if (members.containsKey(e.getKey())) {
        e.getValue().ifPresent(hot::add);
      }
    }
    return hot;
  }
}
