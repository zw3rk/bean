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
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;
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
  static final CommitteeStateSource UNWIRED = new CommitteeStateSource(null, null, null);

  private static final System.Logger LOG = System.getLogger(CommitteeStateSource.class.getName());

  /** Attempts to read a certificate snapshot and the committee at one and the same point. */
  private static final int PARENT_READ_ATTEMPTS = 3;

  private final Supplier<ConstitutionalCommitteeState> source;

  /**
   * Snapshots that fell back to the FALLBACK posture because no consistent parent pair was found.
   */
  private final java.util.concurrent.atomic.AtomicLong fallbacks =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * Snapshots whose committee was {@code BOUNDARY_PENDING} (NDC-B18 fix4): one per pending
   * snapshot, so a boundary counts as many as there are snapshots taken while it is pending; the
   * first is logged at INFO and a pending view that persists into a second block of the same epoch
   * at WARNING (NDC fix5 R5).
   */
  private final java.util.concurrent.atomic.AtomicLong pendings =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * Point views of an epoch the RATIFY monitor SKIPPED (NDC fix5 L2): counted whether or not the
   * {@code FALLBACK} mapping is on.
   */
  private final java.util.concurrent.atomic.AtomicLong skipFallbacks;

  /** The last skipped epoch the WARNING was logged for: one line per skipped epoch. */
  private final java.util.concurrent.atomic.AtomicLong lastSkipLoggedEpoch =
      new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);

  /** The committee at an exact point; empty answer when that point is not retained. Or null. */
  private final Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint;

  /**
   * The newest epoch whose RATIFY boundary work is done ({@code LiveCommittee#enteredEpoch}), or
   * null when this source has no RATIFY monitor behind it (NDC-B20/B21).
   */
  private final LongSupplier enteredEpoch;

  private CommitteeStateSource(
      Supplier<ConstitutionalCommitteeState> source,
      Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint,
      LongSupplier enteredEpoch) {
    this(source, atPoint, enteredEpoch, new java.util.concurrent.atomic.AtomicLong(), null);
  }

  /** The slot-to-epoch map of the pending test, or null; for the persistent-pending WARNING. */
  private final LongUnaryOperator epochOfSlot;

  private CommitteeStateSource(
      Supplier<ConstitutionalCommitteeState> source,
      Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint,
      LongSupplier enteredEpoch,
      java.util.concurrent.atomic.AtomicLong skipFallbacks,
      LongUnaryOperator epochOfSlot) {
    this.source = source;
    this.atPoint = atPoint;
    this.enteredEpoch = enteredEpoch;
    this.skipFallbacks = skipFallbacks;
    this.epochOfSlot = epochOfSlot;
  }

  /**
   * NDC fix5 (L2/R4): whether a point in an epoch whose boundary the RATIFY monitor skipped is
   * answered {@code FALLBACK}. Default on ({@code -Dcardano.bean.forge.skipFallback=false} turns it
   * off): the hazard is a refused block, the cost is the governance transactions of one epoch after
   * an event that is already a WARNING. The count and the WARNING are on either way.
   */
  static boolean skipFallbackDefault() {
    return Boolean.parseBoolean(System.getProperty("cardano.bean.forge.skipFallback", "true"));
  }

  /** A source over an arbitrary supplier (tests, and the boot composition below). */
  static CommitteeStateSource of(Supplier<ConstitutionalCommitteeState> source) {
    return source == null ? UNWIRED : new CommitteeStateSource(source, null, null);
  }

  /**
   * The source over the live trackers, with no epoch schedule: the point view is never pending.
   * Tests and callers that have no {@code EpochSchedule}.
   */
  static CommitteeStateSource of(GovernanceTracker tracker, FullNodeMain.LiveCommittee committee) {
    return of(tracker, committee, null);
  }

  /**
   * The source over the live trackers, or {@link #UNWIRED} when either is absent: a committee of
   * which only one half is known is not a committee state.
   *
   * <p>NDC-B18 fix4: with {@code epochOfSlot}, the point view answers {@link
   * ConstitutionalCommitteeState#BOUNDARY_PENDING} for a point whose epoch the RATIFY monitor has
   * not entered ({@link FullNodeMain.LiveCommittee#enteredEpoch}). The ledger tracker crosses a
   * boundary (and the mempool publishes its readiness) BEFORE the monitor adopts the enacted
   * committee and prunes the hot keys, so for that interval the pair read at the new point is the
   * previous epoch's committee: neither the one a stock node judges the first block of the epoch
   * against, nor empty.
   */
  static CommitteeStateSource of(
      GovernanceTracker tracker,
      FullNodeMain.LiveCommittee committee,
      LongUnaryOperator epochOfSlot) {
    return of(tracker, committee, epochOfSlot, skipFallbackDefault());
  }

  /**
   * As above, with the skipped-boundary mapping explicit (NDC fix5 L2/R4): with {@code
   * skipFallback}, a point in an epoch at or after {@link
   * FullNodeMain.LiveCommittee#staleFromEpoch} is answered {@link
   * ConstitutionalCommitteeState#FALLBACK}.
   */
  static CommitteeStateSource of(
      GovernanceTracker tracker,
      FullNodeMain.LiveCommittee committee,
      LongUnaryOperator epochOfSlot,
      boolean skipFallback) {
    if (tracker == null || committee == null) {
      return UNWIRED;
    }
    java.util.concurrent.atomic.AtomicLong skipFallbacks =
        new java.util.concurrent.atomic.AtomicLong();
    CommitteeStateSource[] self = new CommitteeStateSource[1];
    self[0] =
        new CommitteeStateSource(
            () ->
                tracker.committeeMarkersKnown()
                    ? new ConstitutionalCommitteeState(
                        tracker.committeeHotAuthorizations(), committee.members(), true)
                    : ConstitutionalCommitteeState.UNKNOWN,
            point ->
                tracker.committeeMarkersKnown()
                    ? pendingOrKnown(self[0], tracker, committee, epochOfSlot, skipFallback, point)
                    : Optional.of(ConstitutionalCommitteeState.UNKNOWN),
            committee::enteredEpoch,
            skipFallbacks,
            epochOfSlot);
    return self[0];
  }

  /**
   * The point view for {@link #of(GovernanceTracker, FullNodeMain.LiveCommittee,
   * LongUnaryOperator)}.
   */
  private static Optional<ConstitutionalCommitteeState> pendingOrKnown(
      CommitteeStateSource self,
      GovernanceTracker tracker,
      FullNodeMain.LiveCommittee committee,
      LongUnaryOperator epochOfSlot,
      boolean skipFallback,
      LedgerPoint point) {
    if (epochOfSlot != null
        && point != null
        && epochOfSlot.applyAsLong(point.slot()) > committee.enteredEpoch()) {
      return Optional.of(ConstitutionalCommitteeState.BOUNDARY_PENDING);
    }
    if (epochOfSlot != null && point != null) {
      long pointEpoch = epochOfSlot.applyAsLong(point.slot());
      long stale = committee.staleFromEpoch();
      if (pointEpoch >= stale) {
        // NDC fix5 (L2/R4): the monitor skipped the boundary into `stale`, so the members, the
        // hot keys, the proposal set and the roots from there on may differ from the chain's.
        self.noteSkipFallback(stale, pointEpoch, skipFallback);
        if (skipFallback) {
          return Optional.of(ConstitutionalCommitteeState.FALLBACK);
        }
      }
    }
    return tracker
        .committeeHotAuthorizationsAt(point)
        .flatMap(
            keys ->
                committee
                    .membersAt(point)
                    .map(members -> new ConstitutionalCommitteeState(keys, members, true)));
  }

  /**
   * A source over an arbitrary live supplier and a point-addressed view, for tests of {@link
   * #decorateAtParent} that do not run a governance tracker.
   */
  static CommitteeStateSource of(
      Supplier<ConstitutionalCommitteeState> live,
      Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint) {
    return live == null ? UNWIRED : new CommitteeStateSource(live, atPoint, null);
  }

  /**
   * The committee as of {@code point} (both halves, NDC-B18); empty when not retained. The function
   * a block validator pins its legs with. Null when this source has no point-addressed view.
   */
  Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint() {
    return atPoint;
  }

  /**
   * How many snapshots carried the FALLBACK posture instead of the parent's committee (NDC-B18).
   */
  long fallbackCount() {
    return fallbacks.get();
  }

  /** How many snapshots carried the pending posture, see {@code BOUNDARY_PENDING}. */
  long pendingCount() {
    return pendings.get();
  }

  /**
   * How many point views fell in an epoch whose boundary the monitor skipped (NDC fix5 L2), whether
   * or not they were answered {@code FALLBACK}.
   */
  long skipFallbackCount() {
    return skipFallbacks.get();
  }

  /** Counts a view of a skipped epoch; logs once per skipped epoch (WARNING). */
  private void noteSkipFallback(long staleFromEpoch, long pointEpoch, boolean skipFallback) {
    skipFallbacks.incrementAndGet();
    long previous = lastSkipLoggedEpoch.getAndSet(staleFromEpoch);
    if (previous != staleFromEpoch) {
      LOG.log(
          System.Logger.Level.WARNING,
          "committee view of epoch "
              + pointEpoch
              + " follows a RATIFY boundary the monitor SKIPPED (epoch "
              + staleFromEpoch
              + "): the members, hot keys, proposal set and roots may differ from the chain's; "
              + (skipFallback
                  ? "the view is FALLBACK and the forge withholds governance transactions"
                  : "the FALLBACK mapping is off (-Dcardano.bean.forge.skipFallback=false)")
              + " until a tallied boundary or a sidecar repairs it");
    }
  }

  boolean wired() {
    return source != null;
  }

  /**
   * NDC-B20/B21: the epoch the RATIFY monitor has entered, as a lock-free read for the mempool's
   * forge state; null when this source has no monitor behind it ({@link #UNWIRED}, or a source over
   * a bare supplier). The forge then withholds nothing for the boundary.
   */
  LongSupplier enteredEpochSource() {
    return enteredEpoch;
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
   * retained for that point, the snapshot carries {@link ConstitutionalCommitteeState#FALLBACK}
   * (NDC-B18 fix4: nothing is judged against another point's committee, the forge withholds
   * committee transactions), and the miss is counted and logged. The identity when unwired; the
   * live decoration when this source has no point-addressed view.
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
            if (committee.get().posture()
                == ConstitutionalCommitteeState.Posture.BOUNDARY_PENDING) {
              notePending(before);
            }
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
            "committee view not retained for the parent point of the certificate snapshot; the"
                + " committee rules are not judged and the forge withholds committee transactions"
                + " (fallback #"
                + misses
                + ")");
      }
      // NDC-B18 fix4 (m2): a posture, not the live view: the live committee is another point's,
      // so nothing is judged against it and the forge withholds committee transactions.
      CertState live = inner.snapshot(credentials, poolIds);
      return live == null ? null : live.withCommittee(ConstitutionalCommitteeState.FALLBACK);
    };
  }

  /** The pending run being watched: the epoch, the first slot seen and the last slot counted. */
  private long pendingEpoch = Long.MIN_VALUE;

  private long pendingFirstSlot;
  private long pendingLastSlot;

  /** Pending snapshots of the watched epoch at a slot after the first (the WARNING case). */
  private long pendingRepeats;

  /**
   * Counts a pending snapshot at {@code point}. The first is logged at INFO (a pending view is
   * expected for the instant between the ledger crossing a boundary and the RATIFY monitor entering
   * it). A pending snapshot for the SAME epoch at a DIFFERENT slot means a second block of the
   * epoch was applied while the view is still pending: the monitor is not entering the epoch, and
   * committee and governance transactions stay withheld at the forge. That is logged at WARNING
   * (NDC fix5 R5), thinned to the first and then every 64th. Snapshots at one slot are one block
   * read many times (admission, revalidation, every forge tick) and say nothing.
   */
  private void notePending(LedgerPoint point) {
    long n = pendings.incrementAndGet();
    if (n == 1) {
      LOG.log(
          System.Logger.Level.INFO,
          "committee view of the parent point is BOUNDARY_PENDING (the RATIFY monitor has not"
              + " entered its epoch): committee and governance transactions are not signed until"
              + " it has; counted, expected for the instant after each epoch boundary");
    }
    if (point == null || epochOfSlot == null) {
      return;
    }
    long epoch = epochOfSlot.applyAsLong(point.slot());
    long repeats;
    long firstSlot;
    synchronized (this) {
      if (epoch != pendingEpoch) {
        pendingEpoch = epoch;
        pendingFirstSlot = point.slot();
        pendingLastSlot = point.slot();
        pendingRepeats = 0;
        return;
      }
      if (point.slot() == pendingLastSlot) {
        return;
      }
      pendingLastSlot = point.slot();
      repeats = ++pendingRepeats;
      firstSlot = pendingFirstSlot;
    }
    if (repeats == 1 || repeats % 64 == 0) {
      LOG.log(
          System.Logger.Level.WARNING,
          "committee view still BOUNDARY_PENDING at slot "
              + point.slot()
              + " (epoch "
              + epoch
              + "), first seen at slot "
              + firstSlot
              + ": the RATIFY monitor has not entered "
              + epoch
              + "; committee and governance transactions are withheld at the forge (pending"
              + " repeat #"
              + repeats
              + ")");
    }
  }

  /**
   * The committee counters as one status line (NDC fix5 R5), for the 30 s status loop: pending and
   * fallback snapshots, point views of a skipped epoch, and the block path's pending answers
   * ({@code blockPathPending}, from {@code BlockValidator#committeePending}). Totals: compute the
   * marginal rate between two lines.
   */
  String statusLine(long blockPathPending) {
    return String.format(
        "committee pending=%d fallback=%d skipFallback=%d blockPathPending=%d",
        pendings.get(), fallbacks.get(), skipFallbacks.get(), blockPathPending);
  }

  /** {@code inner} with every snapshot decorated; {@code inner} itself when unwired. */
  CertStateSource decorate(CertStateSource inner) {
    if (inner == null || source == null) {
      return inner;
    }
    return (credentials, poolIds) -> decorate(inner.snapshot(credentials, poolIds));
  }
}
