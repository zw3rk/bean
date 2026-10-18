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
 * <p><b>Three postures.</b> {@link #UNKNOWN} means the committee is not wired (the validator must
 * not claim a verdict: it neither judges nor refuses, at admission (also under {@code
 * requireCertState}, NDC-B1) and on a followed block, where it is "not judged"). {@link #EMPTY}
 * means the committee is known and there is none (upstream {@code SNothing}): every committee
 * certificate is {@code CommitteeIsUnknown} and every committee voter {@code VotersDoNotExist}.
 * Anything else is a known committee.
 *
 * <p>Immutable value: {@link #authorize}/{@link #resign} return a new instance and are the identity
 * on {@link #UNKNOWN} (an unwired committee has nothing to fold into).
 */
public record ConstitutionalCommitteeState(
    Map<Credential, Optional<Credential>> authorizations,
    Map<Credential, Long> members,
    boolean known) {

  /** Not wired: the validators must not judge committee rules against it. */
  public static final ConstitutionalCommitteeState UNKNOWN =
      new ConstitutionalCommitteeState(Map.of(), Map.of(), false);

  /** Known and without a committee (upstream {@code SNothing}) and without authorisations. */
  public static final ConstitutionalCommitteeState EMPTY =
      new ConstitutionalCommitteeState(Map.of(), Map.of(), true);

  /** Defensive immutable copies. */
  public ConstitutionalCommitteeState {
    authorizations = Map.copyOf(authorizations);
    members = Map.copyOf(members);
  }

  /** A known committee state. */
  public static ConstitutionalCommitteeState of(
      Map<Credential, Optional<Credential>> authorizations, Map<Credential, Long> members) {
    return new ConstitutionalCommitteeState(authorizations, members, true);
  }

  /**
   * Fold a {@code ConwayAuthCommitteeHotKey cold hot} (cert tag 14): the entry becomes {@code
   * CommitteeHotCredential hot}. Identity on {@link #UNKNOWN}.
   */
  public ConstitutionalCommitteeState authorize(Credential cold, Credential hot) {
    return known ? withAuthorization(cold, Optional.of(hot)) : this;
  }

  /**
   * Fold a {@code ConwayResignCommitteeColdKey cold} (cert tag 15): the entry becomes {@code
   * CommitteeMemberResigned}. Identity on {@link #UNKNOWN}.
   */
  public ConstitutionalCommitteeState resign(Credential cold) {
    return known ? withAuthorization(cold, Optional.empty()) : this;
  }

  private ConstitutionalCommitteeState withAuthorization(
      Credential cold, Optional<Credential> hot) {
    Map<Credential, Optional<Credential>> next = new HashMap<>(authorizations);
    next.put(cold, hot);
    return new ConstitutionalCommitteeState(next, members, true);
  }

  /**
   * Fold a transaction's committee certificates (tags 14 and 15) in order; any other certificate is
   * ignored. Identity on {@link #UNKNOWN}.
   */
  public ConstitutionalCommitteeState applyCerts(List<Cert> certs) {
    ConstitutionalCommitteeState s = this;
    for (Cert c : certs) {
      s =
          switch (c) {
            case Cert.AuthHotCommittee a -> s.authorize(a.cold(), a.hot());
            case Cert.ResignColdCommittee r -> s.resign(r.cold());
            default -> s;
          };
    }
    return s;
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
