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
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Optional;
import java.util.function.Function;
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
 * <p>A boot without a committee seed has {@link #UNWIRED}: the decorators are the identity and the
 * validators see {@link ConstitutionalCommitteeState#UNKNOWN}. UNKNOWN neither judges nor refuses
 * (NDC-B1): a committee-reading transaction is admitted as it was before the committee rules
 * existed, and nothing is counted on a followed block (never a false verdict). The same view is
 * served when the tracker's hot keys lack the resigned markers (NDC-B11: a TRUST resume from a
 * pre-marker sidecar, {@link GovernanceTracker#committeeMarkersKnown}).
 *
 * <p>Immutable: no state of its own beyond the sources it reads at each call. {@link
 * #decorateAtParent} pins BOTH halves to the ledger point of the certificate snapshot they ride in
 * (NDC-B12, NDC-B18: the members come from {@code LiveCommittee#membersAt}), so the halves of one
 * {@link CertState} describe one parent state. {@link #atPoint()} is the same view for the block
 * path, which judges captured MONITOR hand-offs and anchored fork legs against the committee of
 * their own parent (never the live one).
 */
final class CommitteeStateSource {

  /** No committee wired: every decorator is the identity. */
  static final CommitteeStateSource UNWIRED = new CommitteeStateSource(null, null);

  private static final System.Logger LOG = System.getLogger(CommitteeStateSource.class.getName());

  /** Attempts to read a certificate snapshot and the committee at one and the same point. */
  private static final int PARENT_READ_ATTEMPTS = 3;

  private final Supplier<ConstitutionalCommitteeState> source;

  /** Snapshots that fell back to the live committee because no consistent parent pair was found. */
  private final java.util.concurrent.atomic.AtomicLong fallbacks =
      new java.util.concurrent.atomic.AtomicLong();

  /** The committee at an exact point; empty answer when that point is not retained. Or null. */
  private final Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint;

  private CommitteeStateSource(
      Supplier<ConstitutionalCommitteeState> source,
      Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint) {
    this.source = source;
    this.atPoint = atPoint;
  }

  /** A source over an arbitrary supplier (tests, and the boot composition below). */
  static CommitteeStateSource of(Supplier<ConstitutionalCommitteeState> source) {
    return source == null ? UNWIRED : new CommitteeStateSource(source, null);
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
            tracker.committeeMarkersKnown()
                ? new ConstitutionalCommitteeState(
                    tracker.committeeHotAuthorizations(), committee.members(), true)
                : ConstitutionalCommitteeState.UNKNOWN,
        point ->
            tracker.committeeMarkersKnown()
                ? tracker
                    .committeeHotAuthorizationsAt(point)
                    .flatMap(
                        keys ->
                            committee
                                .membersAt(point)
                                .map(
                                    members ->
                                        new ConstitutionalCommitteeState(keys, members, true)))
                : Optional.of(ConstitutionalCommitteeState.UNKNOWN));
  }

  /**
   * A source over an arbitrary live supplier and a point-addressed view, for tests of {@link
   * #decorateAtParent} that do not run a governance tracker.
   */
  static CommitteeStateSource of(
      Supplier<ConstitutionalCommitteeState> live,
      Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint) {
    return live == null ? UNWIRED : new CommitteeStateSource(live, atPoint);
  }

  /**
   * The committee as of {@code point} (both halves, NDC-B18); empty when not retained. The function
   * a block validator pins its legs with. Null when this source has no point-addressed view.
   */
  Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint() {
    return atPoint;
  }

  /** How many snapshots used the live committee instead of the parent's (NDC-B18). */
  long fallbackCount() {
    return fallbacks.get();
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

  /**
   * NDC-B12: {@code inner} with every snapshot's committee read at the ledger point the snapshot
   * describes, not at the instant the decoration runs. The certificate snapshot is the parent state
   * of the judged (forged) block; the governance tracker that holds the hot keys is a separate
   * object, so a block folded between the two reads would pair a parent's accounts with another
   * point's committee. {@code appliedPoint} is the ledger tracker's applied point; the snapshot is
   * accepted only when that point is the same before and after it was taken, and the committee is
   * then reconstructed at that point ({@link GovernanceTracker#committeeHotAuthorizationsAt}). When
   * no consistent pair is found in {@value #PARENT_READ_ATTEMPTS} attempts, or the hot keys are not
   * retained for that point, the live view is used as before, and the miss is logged. The identity
   * when unwired; the live decoration when this source has no point-addressed view.
   */
  CertStateSource decorateAtParent(CertStateSource inner, Supplier<LedgerPoint> appliedPoint) {
    if (inner == null || source == null) {
      return inner;
    }
    if (atPoint == null || appliedPoint == null) {
      return decorate(inner);
    }
    return (credentials, poolIds) -> {
      for (int attempt = 0; attempt < PARENT_READ_ATTEMPTS; attempt++) {
        LedgerPoint before = appliedPoint.get();
        CertState state = inner.snapshot(credentials, poolIds);
        if (state == null) {
          return null;
        }
        if (before != null && before.equals(appliedPoint.get())) {
          Optional<ConstitutionalCommitteeState> committee = atPoint.apply(before);
          if (committee.isPresent()) {
            return state.withCommittee(committee.get());
          }
        }
      }
      // The live view is another point's: it is what NDC-B12/B18 pin against, so a miss is loud
      // (WARNING, counted; the log is thinned to the first and then every 64th).
      long misses = fallbacks.incrementAndGet();
      if (misses == 1 || misses % 64 == 0) {
        LOG.log(
            System.Logger.Level.WARNING,
            "committee view not retained for the parent point of the certificate snapshot; using"
                + " the live view (fallback #"
                + misses
                + ")");
      }
      return decorate(inner.snapshot(credentials, poolIds));
    };
  }

  /** {@code inner} with every snapshot decorated; {@code inner} itself when unwired. */
  CertStateSource decorate(CertStateSource inner) {
    if (inner == null || source == null) {
      return inner;
    }
    return (credentials, poolIds) -> decorate(inner.snapshot(credentials, poolIds));
  }
}
