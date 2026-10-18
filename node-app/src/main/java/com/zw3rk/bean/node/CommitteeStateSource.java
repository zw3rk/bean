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

import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import java.util.function.Supplier;

/**
 * The committee seam of the node (NDC-4 committee): composes the {@link
 * ConstitutionalCommitteeState} the transaction rules judge against from the two sources the node
 * already keeps for RATIFY, and hands it to the validators by decorating the certificate-state
 * snapshots they read ({@link CertState#withCommittee}).
 *
 * <ul>
 *   <li>the <b>hot-key authorisations</b> are the consensus {@link GovernanceTracker}'s fold of the
 *       tag-14/15 certificates ({@code committeeHotAuthorizations}), pruned at each epoch boundary
 *       to the enacted members exactly as upstream's {@code updateCommitteeState};
 *   <li>the <b>enacted members</b> are the RATIFY monitor's {@link FullNodeMain.LiveCommittee}.
 * </ul>
 *
 * <p>A boot without a committee seed has {@link #UNWIRED}: the decorators are the identity, the
 * validators see {@link ConstitutionalCommitteeState#UNKNOWN}, a committee-reading transaction is
 * refused at admission under {@code requireCertState} (fail closed) and nothing is counted on a
 * followed block (never a false verdict).
 *
 * <p>Immutable: no state of its own beyond the two sources it reads at each call, so a snapshot is
 * as current as the trackers are.
 */
final class CommitteeStateSource {

  /** No committee wired: every decorator is the identity. */
  static final CommitteeStateSource UNWIRED = new CommitteeStateSource(null);

  private final Supplier<ConstitutionalCommitteeState> source;

  private CommitteeStateSource(Supplier<ConstitutionalCommitteeState> source) {
    this.source = source;
  }

  /** A source over an arbitrary supplier (tests, and the boot composition below). */
  static CommitteeStateSource of(Supplier<ConstitutionalCommitteeState> source) {
    return source == null ? UNWIRED : new CommitteeStateSource(source);
  }

  /**
   * The source over the live trackers, or {@link #UNWIRED} when either is absent: a committee of
   * which only one half is known is not a committee state.
   */
  static CommitteeStateSource of(GovernanceTracker tracker, FullNodeMain.LiveCommittee committee) {
    if (tracker == null || committee == null) {
      return UNWIRED;
    }
    return new CommitteeStateSource(
        () ->
            new ConstitutionalCommitteeState(
                tracker.committeeHotAuthorizations(), committee.members(), true));
  }

  boolean wired() {
    return source != null;
  }

  /** The committee as the trackers hold it now; {@code UNKNOWN} when unwired. */
  ConstitutionalCommitteeState current() {
    return source == null ? ConstitutionalCommitteeState.UNKNOWN : source.get();
  }

  /** The committee supplier, or null when unwired (for the block validator's setter). */
  Supplier<ConstitutionalCommitteeState> supplier() {
    return source;
  }

  /** {@code state} with the current committee; the identity when unwired or {@code state} null. */
  CertState decorate(CertState state) {
    return state == null || source == null ? state : state.withCommittee(source.get());
  }

  /** {@code inner} with every snapshot decorated; {@code inner} itself when unwired. */
  CertStateSource decorate(CertStateSource inner) {
    if (inner == null || source == null) {
      return inner;
    }
    return (credentials, poolIds) -> decorate(inner.snapshot(credentials, poolIds));
  }
}
