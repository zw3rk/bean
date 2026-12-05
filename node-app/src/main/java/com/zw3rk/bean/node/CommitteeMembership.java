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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * WS48: the constitutional committee the recurring monitor tallies against, as a value — upstream's
 * {@code cgsCommittee} (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs:325}): each
 * member's cold credential with its term-end epoch, and the quorum. {@code present} is false after
 * an enacted {@code NoConfidence} (no committee; no members). The gov checkpoint does not carry it,
 * so each pulser freeze does, and a TRUST resume restores it from the checkpoint's freeze.
 *
 * <p>{@code members} is unmodifiable and iterates in {@link #ORDER}, whatever map it was built
 * from.
 */
/**
 * DEBUG-EPOCHSTATE (tag 8): the enacted committee membership the splice reads (members with terms,
 * quorum, presence). Public so the N2C query path can bind it.
 */
public record CommitteeMembership(Map<Credential, Long> members, Ratio quorum, boolean present) {

  /**
   * The order {@link #members} iterates in: script flag first, then the hash as unsigned bytes (the
   * gov checkpoint codec's order). The seats of a pulser freeze are built by walking the members
   * ({@code GovernanceBoot.committeeStateFrom}), a seat does not name its cold credential, and the
   * freeze sidecar writes the seats as it finds them. One fixed order is therefore what makes the
   * sidecar's bytes the same on every JVM; a {@code Map.copyOf} iterates in an order the JDK salts
   * per process.
   */
  static final Comparator<Credential> ORDER =
      Comparator.comparing(Credential::isScript)
          .thenComparing(Credential::hash, Arrays::compareUnsigned);

  public CommitteeMembership {
    SortedMap<Credential, Long> ordered = new TreeMap<>(ORDER);
    members.forEach((cold, term) -> ordered.put(cold, Objects.requireNonNull(term, "term")));
    members = Collections.unmodifiableSortedMap(ordered);
    Objects.requireNonNull(quorum, "quorum");
  }
}
