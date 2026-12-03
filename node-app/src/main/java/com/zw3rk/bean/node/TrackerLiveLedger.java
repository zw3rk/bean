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

import com.zw3rk.bean.consensus.ledger.BranchOverlay;
import com.zw3rk.bean.consensus.ledger.HeaderState;
import com.zw3rk.bean.consensus.ledger.LedgerView;
import com.zw3rk.bean.consensus.ledger.LiveLedger;
import com.zw3rk.bean.consensus.ledger.Tip;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.UtxoPin;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.storage.LedgerHandle;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * S3 (fold-l0): the {@link LiveLedger} over today's tracker state. Package-private and deleted at
 * L3; in L0 it moves no consumer (S4 does that) and changes no behaviour — the tracker stays
 * authoritative, and every read below is a direct pass-through to the monitor that serves it
 * today.
 *
 * <p>Sources: the {@link LedgerStateTracker}, the {@link GovernanceTracker}, the {@link
 * HeaderMonitor}, the {@link MultiForkUtxoSink} and the adoption ordering lock. The volatile
 * {@link Tip} record arrives from the {@link TipPublisher} (last composite member, S3-wired).
 *
 * <p><b>Lock order (§2.3, outermost first).</b> Selection monitor → adoption ordering lock →
 * component monitors (taken <b>one at a time, never nested</b>, as the composite fan-out takes
 * them) → UTxO sink → LSM. The fold takes the governance outcome before the tracker monitor
 * (LST :1633-1636), so "tracker outermost" would invert that order; this class never holds two
 * component monitors at once.
 *
 * <p><b>M1.</b> {@link #tip()} reads the one volatile record. {@link #atTip()} reads it too and
 * then captures every component with a <b>point-keyed</b> read (history, pin, first-touch
 * priors) — it takes <b>no ordering lock</b>. Taking it would deadlock against the mempool, a
 * monitor whose admission path calls these sources from inside while the follow thread holds the
 * ordering lock across {@code MempoolPruneBlockSink}. The R2 capture under the ordering lock is
 * for {@link #viewAt} only, which additionally requires the caller to hold no mempool or
 * composite-member monitor (same deadlock, other direction). The epoch/treasury pair is
 * captured under one tracker hold, so it can never straddle a boundary tick; at the tip it is
 * the ledger's live epoch and the treasury in force for it, at a past point the point's own
 * epoch on the fold's schedule with that epoch's treasury (empty once the ledger has folded
 * past it — only the live epoch has a point-addressed treasury in S3).
 *
 * <p><b>M3.</b> {@link LedgerView#header()} is a point-keyed history lookup ({@link
 * HeaderMonitor#headerStateAt}), never a live read. The monitor runs outside the ordering lock
 * and is not fed at all on {@code --peers}, so there the lookup misses and the view fails
 * closed; {@code Tip.header()} carries the publisher sentinel instead (a record cannot throw).
 *
 * <p><b>Window.</b> The tracker's journal is the binding constraint (the other components retain
 * at least as much: governance history and the header history span the same bound, the sink
 * window is twice it). Both {@link #canRollbackTo} and the {@code viewAt} gate read {@code
 * retainsExactly}: the journal's anchor or an exact retained frame, the same set {@code
 * retainedPoints} names with typed priors on — but the journal keeps its frames with priors
 * off, while {@code retainedPoints} goes empty. The default node posture runs with priors off
 * (PastPointWiring), so the priors-gated list would refuse every point including the tip;
 * this gate refuses exactly what today's resolvers refuse in either posture.
 *
 * <p><b>Views.</b> A view captures values eagerly (point, epoch, header, governance,
 * delegation, treasury, UTxO pin) and reads accounts and certificates lazily through the
 * first-touch priors at its exact point — which work in the default posture with typed priors
 * off (B2). Eviction between capture and a lazy read fails closed ({@code StateUnavailable},
 * today's {@code historyPinStale} rule). UTxO pins survive orphaning, and the captured header
 * and governance values survive it by construction, so a view keeps answering for its point
 * across applies and rollbacks; only the lazy account/cert reads can go stale.
 */
final class TrackerLiveLedger implements LiveLedger {

  /**
   * How many times {@link #atTip()} retries a capture orphaned mid-flight (see method doc). High
   * because the kit's writer rolls back on every cycle: its tip is a sawtooth, so a slow reader
   * can catch a just-rolled-back point many times in a row; every retry re-reads the current tip
   * and converges as soon as one capture lands on a retained point.
   */
  private static final int AT_TIP_RETRIES = 64;

  private final LedgerStateTracker tracker;
  private final GovernanceTracker governance;
  private final HeaderMonitor headerMonitor; // nullable: some paths boot without one
  private final MultiForkUtxoSink utxoSink;
  private final AdoptionSinkCoordinator ordering;
  private final Supplier<Tip> tipSource;

  TrackerLiveLedger(
      LedgerStateTracker tracker,
      GovernanceTracker governance,
      HeaderMonitor headerMonitor,
      MultiForkUtxoSink utxoSink,
      AdoptionSinkCoordinator ordering,
      Supplier<Tip> tipSource) {
    this.tracker = java.util.Objects.requireNonNull(tracker, "tracker");
    this.governance = java.util.Objects.requireNonNull(governance, "governance");
    this.headerMonitor = headerMonitor;
    this.utxoSink = java.util.Objects.requireNonNull(utxoSink, "utxoSink");
    this.ordering = java.util.Objects.requireNonNull(ordering, "ordering");
    this.tipSource = java.util.Objects.requireNonNull(tipSource, "tipSource");
  }

  // ---- reads: M1, no ordering lock ----

  @Override
  public Tip tip() {
    return tipSource.get();
  }

  /**
   * A capture at the current tip. Reads the volatile record, then captures every component with
   * a point-keyed read under that component's own monitor — never the ordering lock (M1).
   *
   * <p>A concurrent rollback can orphan the capture point between the tip read and the capture:
   * the capture then throws and is retried against the fresh tip (still no ordering lock),
   * bounded. A capture can also find the header absent for a tip that has since moved on — the
   * bounded retention window (not a tear: every read answered for the captured point, the chain
   * simply outran it). That capture is retried too while the tracker's applied point keeps
   * moving; only a capture whose point is still applied with no header — an unfed monitor, as
   * on {@code --peers} — returns the headerless view. A dropped capture is closed before the
   * retry, so its UTxO pin never outlives the loop.
   */
  @Override
  public LedgerView atTip() {
    for (int i = 0; i < AT_TIP_RETRIES; i++) {
      LedgerPoint t = tip().point();
      TrackerView view;
      try {
        view = capture(t);
      } catch (StateUnavailable orphaned) {
        // A concurrent rollback orphaned the capture point mid-flight; retry at the fresh tip,
        // yielding first so a tight retry loop cannot hog the component monitors the writer
        // needs to make progress.
        yieldToWriter(i);
        continue;
      }
      // The tracker's own applied point decides stability, not a second volatile tip read: if
      // the capture point is still applied, a missing header is truly absent (an unfed monitor,
      // as on --peers) and the headerless view is the answer; otherwise the tip moved on and
      // took the header with it, so retry at the fresh tip.
      try {
        if (view.headerPresent() || tracker.appliedPoint().map(t::equals).orElse(false)) {
          return view;
        }
      } catch (RuntimeException e) {
        // Never let a taken view escape the loop, even on the error path.
        view.close();
        throw e;
      }
      // HC21 leiosleak: the stale capture is nobody's answer — close it before retrying. Its
      // UTxO pin would otherwise stay open in the registry forever while every later fold logs
      // into it (56 immortal pins → ~6k retained entries/s → OOM on darwin-2).
      view.close();
      yieldToWriter(i);
    }
    return capture(tip().point());
  }

  /**
   * Give the adoption thread room between atTip retries. Takes no lock (M1 holds): a yield most
   * rounds, a 1 ms park every eighth so a preempted reader cannot spin against the writer.
   */
  private static void yieldToWriter(int round) {
    if ((round & 7) == 7) {
      java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
    } else {
      Thread.yield();
    }
  }

  // ---- R2: the multi-component capture under the ordering lock ----

  /**
   * A capture at the retained point {@code p}, taken between two whole adoptions. Empty when
   * {@code p} is not retained (the tracker's journal is the gate, as for today's resolvers).
   * Must never be called while holding the mempool monitor or any composite member's monitor
   * (M1: the lock order inverts).
   */
  @Override
  public Optional<LedgerView> viewAt(LedgerPoint p) {
    return ordering.underOrderingLock(
        () -> {
          if (!tracker.retainsExactly(p)) {
            return Optional.empty();
          }
          return Optional.of(capture(p));
        });
  }

  // ---- writer seam: the kit drives the composite through the ordering lock ----

  @Override
  public Applied apply(PreDecodedBlock block) {
    ordering.applyDecoded(block);
    return new Applied(tip());
  }

  @Override
  public Applied applyCertified(PreDecodedBlock block, List<byte[]> closure) {
    ordering.applyCertifiedBlock(block.point(), block.rawBlock(), closure);
    return new Applied(tip());
  }

  /**
   * Check first, then pop: the retention check runs inside the same lock hold as the fan-
   * out, so a refusal changes nothing — the volatile record, the journal and every sink keep
   * their tip. The sinks themselves truncate without checking, so the adapter (not the
   * composite) owns this rule.
   */
  @Override
  public void rollbackTo(LedgerPoint p) throws RollbackBeyondRetention {
    try {
      ordering.underOrderingLock(
          () -> {
            if (!tracker.retainsExactly(p)) {
              throw new RefusedRollback(
                  new RollbackBeyondRetention("below the floor or off the chain: " + p));
            }
            ordering.rollbackTo(p);
            return null;
          });
    } catch (RefusedRollback refused) {
      throw refused.refusal;
    }
  }

  /** Carries the checked refusal out of the ordering-lock supplier (which cannot throw it). */
  private static final class RefusedRollback extends RuntimeException {
    final RollbackBeyondRetention refusal;

    RefusedRollback(RollbackBeyondRetention refusal) {
      super(refusal);
      this.refusal = refusal;
    }
  }

  @Override
  public boolean canRollbackTo(LedgerPoint p) {
    return tracker.retainsExactly(p);
  }

  // ---- the interface seams the tracker implements today: direct delegation ----

  @Override
  public BranchOverlay overlay(LedgerView anchor) {
    throw new UnsupportedOperationException("BranchOverlay arrives in S8 (fold-l0 X4)");
  }

  @Override
  public Optional<PoolDistribution> leiosCommitteeDistributionForEpoch(long epoch) {
    return tracker.leiosCommitteeDistributionForEpoch(epoch);
  }

  @Override
  public Set<String> poolsChangedAtBoundary(long epoch) {
    return tracker.poolsChangedAtBoundary(epoch);
  }

  @Override
  public long currentEpoch() {
    return tracker.currentEpoch();
  }

  @Override
  public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
    return tracker.poolDistributionForEpoch(epoch);
  }

  @Override
  public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
    return tracker.tickedView(request);
  }

  @Override
  public RewardAccountView.Accounts lookup(Collection<Credential> credentials) {
    return tracker.lookup(credentials);
  }

  @Override
  public long accountsVersion() {
    return tracker.accountsVersion();
  }

  // ---- internals ----

  /**
   * Capture every component at {@code p}. Each read is point-keyed under its own monitor, one at
   * a time, never nested (§2.3); a miss means the point fell out from under the capture (an atTip
   * race) or the gate lied, and fails closed. Values are captured eagerly; accounts and
   * certificates stay lazy through the first-touch priors (no typed priors needed).
   *
   * <p>The epoch/treasury pair comes from one tracker hold, so it can never straddle a boundary
   * tick. At the applied point it is the ledger's live epoch and the treasury in force for it
   * (the {@code Tip.epoch} contract, kit-pinned); at a past point it is the point's own epoch on
   * the fold's schedule with that epoch's treasury — empty once the ledger has folded past it,
   * because only the live epoch has a point-addressed treasury in S3.
   */
  private TrackerView capture(LedgerPoint p) {
    final long epoch;
    final OptionalLong treasury;
    synchronized (tracker) {
      if (!tracker.retainsExactly(p)) {
        throw new StateUnavailable("no retained ledger state for " + p);
      }
      if (tracker.appliedPoint().map(p::equals).orElse(false)) {
        epoch = tracker.currentEpoch();
      } else {
        epoch = tracker.epochOfSlot(p.slot());
      }
      treasury = tracker.treasuryInEpoch(epoch);
    }
    // A missing header is stored absent, not thrown: on --peers the monitor is never fed (M3),
    // so every view would otherwise be unusable. Only header() fails closed, per use. But a
    // capture that outlived its point — still absent after the point also left the journal (a
    // writer burst between the gate and this lookup evicted both) — fails closed instead of
    // answering headerless for a point it no longer covers: atTip retries those, like any
    // orphaned capture. On an unfed monitor the point stays retained, so the sentinel path is
    // untouched.
    HeaderState header =
        headerMonitor == null ? null : headerMonitor.headerStateAt(p).orElse(null);
    if (header == null && !tracker.retainsExactly(p)) {
      throw new StateUnavailable("capture at " + p + " outran retention");
    }
    GovernanceTracker.PointState gov =
        governance
            .pointState(p)
            .orElseThrow(() -> new StateUnavailable("no retained governance for " + p));
    UtxoPin pin =
        utxoSink.pin(p).orElseThrow(() -> new StateUnavailable("no retained UTxO for " + p));
    boolean ok = false;
    try {
      TrackerView view =
          new TrackerView(p, epoch, header, gov.govState(), gov.delegationState(), treasury, pin);
      ok = true;
      return view;
    } finally {
      if (!ok) {
        pin.close();
      }
    }
  }

  /**
   * Runs {@code read} against the core ledger state. At the applied point this is today's N2C
   * seam (under this tracker's monitor); at a past point it needs typed priors (Q5) and fails
   * closed without them. The tip check runs inside the same monitor hold as the read, so a
   * rollback between the two cannot misdirect the read at a stale live state. {@code read} must
   * not retain the {@code LedgerState}.
   */
  private <R> R readCoreAt(LedgerPoint p, Function<LedgerState, R> read) {
    synchronized (tracker) {
      if (tracker.appliedPoint().map(p::equals).orElse(false)) {
        return read.apply(tracker.ledgerState());
      }
    }
    if (!tracker.recordsTypedPriors()) {
      throw new StateUnavailable("past-point readCore needs typed priors (Q5): " + p);
    }
    Optional<LedgerState.Pin> pin = tracker.pinAt(p);
    if (pin.isEmpty()) {
      throw new StateUnavailable("no retained ledger state for " + p);
    }
    try {
      return tracker.readAt(pin.get(), read);
    } finally {
      tracker.releasePin(pin.get());
    }
  }

  // ---- the view ----

  private final class TrackerView implements LedgerView {
    private final LedgerPoint point;
    private final long epoch;
    private final HeaderState header;
    private final GovState govState;
    private final VoteDelegationState delegation;
    private final OptionalLong treasury;
    private final UtxoPin pin;
    private volatile boolean closed;

    TrackerView(
        LedgerPoint point,
        long epoch,
        HeaderState header,
        GovState govState,
        VoteDelegationState delegation,
        OptionalLong treasury,
        UtxoPin pin) {
      this.point = point;
      this.epoch = epoch;
      this.header = header;
      this.govState = govState;
      this.delegation = delegation;
      this.treasury = treasury;
      this.pin = pin;
    }

    private void open() {
      if (closed) {
        throw new IllegalStateException("view at " + point + " is closed");
      }
    }

    /** Whether the point-keyed header lookup hit at capture (false on an unfed monitor). */
    boolean headerPresent() {
      return header != null;
    }

    @Override
    public LedgerPoint point() {
      return point;
    }

    @Override
    public long epoch() {
      open();
      return epoch;
    }

    @Override
    public HeaderState header() {
      open();
      if (header == null) {
        // M3: point-keyed lookup with nothing retained — unfed on --peers, or evicted.
        throw new StateUnavailable("no retained header state for " + point);
      }
      return header;
    }

    @Override
    public RewardAccountView.Accounts accounts(Collection<Credential> credentials) {
      open();
      return tracker
          .lookupAt(point, credentials)
          .orElseThrow(() -> new StateUnavailable("accounts evicted for " + point));
    }

    @Override
    public CertState certState(Collection<Credential> credentials, Collection<String> poolIds) {
      open();
      return tracker
          .certStateAt(point, credentials, poolIds)
          .orElseThrow(() -> new StateUnavailable("cert state evicted for " + point));
    }

    @Override
    public GovState govState() {
      open();
      return govState;
    }

    @Override
    public VoteDelegationState voteDelegation() {
      open();
      return delegation;
    }

    @Override
    public ConstitutionalCommitteeState committee() {
      open();
      // S3: the full committee needs the RATIFY-side LiveCommittee (S4d); without its members
      // this is honestly unknown, never another point's committee.
      return ConstitutionalCommitteeState.UNKNOWN;
    }

    @Override
    public byte[] protocolParams() {
      open();
      // S3: no point-addressed pparams source exists outside readCore (past points need typed
      // priors, Q5); the whole-object priors (S6/S7) lift this. Fail closed, not live-wrong.
      throw new StateUnavailable("protocolParams arrives with the S6/S7 whole-object priors");
    }

    @Override
    public OptionalLong treasury() {
      open();
      return treasury;
    }

    @Override
    public LedgerHandle utxo() {
      open();
      return pin.handle();
    }

    @Override
    public <R> R readCore(Function<LedgerState, R> read) {
      open();
      return readCoreAt(point, read);
    }

    @Override
    public byte[] digest() {
      open();
      return digestOf(this);
    }

    @Override
    public void close() {
      closed = true;
      pin.close();
    }
  }

  // ---- the digest: Blake2b over the point-pinned capture ----

  /**
   * The state's digest at the view's point: Blake2b-256 over a canonical preimage of the
   * point-pinned components — point, the view's epoch (the live epoch at the tip, the point's
   * own schedule epoch behind it), treasury, header
   * state (flagged absent when the monitor never fed it, as on {@code --peers}), governance +
   * delegation (the checkpoint codec's deterministic order) and the UTxO entries in TXIN order. Accounts and certificates
   * are query-addressed (no whole-state enumeration in the default posture) and protocol
   * parameters have no point-addressed source in S3, so neither is covered; the F9-full digest
   * (L1) adds them. Deterministic per point within an epoch: a boundary tick moves a past
   * point's treasury input from the live treasury to empty, so views taken on opposite sides
   * of the tick differ, and so can views straddling an intra-epoch treasury change (fees,
   * donations). The adapter's value equals the same function computed directly from the
   * tracker reads at the same instant.
   */
  static byte[] digestOf(TrackerView view) {
    return digestOf(
        new DigestInputs(
            view.point,
            view.epoch,
            view.treasury,
            view.header,
            view.govState,
            view.delegation,
            view.pin.wholeCbor()));
  }

  private static void putPoint(java.io.DataOutputStream out, LedgerPoint p)
      throws java.io.IOException {
    out.writeLong(p.slot());
    out.write(p.hash());
  }

  private static void putHeader(java.io.DataOutputStream out, HeaderState h)
      throws java.io.IOException {
    out.write(h.nonces().epoch().value());
    out.write(h.nonces().evolving().value());
    out.write(h.nonces().candidate().value());
    out.write(h.nonces().lab().value());
    out.write(h.nonces().lastEpochBlock().value());
    out.writeLong(h.lastFoldedSlot());
    out.write(h.prevHash());
    Map<String, Long> counters = new TreeMap<>(h.opcertCounters());
    out.writeInt(counters.size());
    for (Map.Entry<String, Long> e : counters.entrySet()) {
      byte[] key = e.getKey().getBytes(StandardCharsets.UTF_8);
      out.writeInt(key.length);
      out.write(key);
      out.writeLong(e.getValue());
    }
    out.writeLong(h.maxProtocolMajor());
    out.writeBoolean(h.leios().known());
    out.writeLong(h.leios().slot());
    out.writeBoolean(h.leios().announced());
  }

  // ---- test seam: the digest over a standalone capture, without a view ----

  /** Digest inputs for tests that recompute the digest directly from tracker reads. */
  record DigestInputs(
      LedgerPoint point,
      long epoch,
      OptionalLong treasury,
      HeaderState header,
      GovState govState,
      VoteDelegationState delegation,
      byte[] utxoCbor) {}

  static byte[] digestOf(DigestInputs in) {
    java.io.ByteArrayOutputStream pre = new java.io.ByteArrayOutputStream();
    java.io.DataOutputStream out = new java.io.DataOutputStream(pre);
    try {
      out.writeBytes("L0TIP1");
      putPoint(out, in.point);
      out.writeLong(in.epoch);
      out.writeBoolean(in.treasury.isPresent());
      out.writeLong(in.treasury.orElse(0L));
      out.writeBoolean(in.header != null);
      if (in.header != null) {
        putHeader(out, in.header);
      }
      byte[] gov = GovStateCheckpointCodec.encode(in.govState, in.delegation);
      out.writeInt(gov.length);
      out.write(gov);
      byte[] utxo = in.utxoCbor;
      if (utxo == null) {
        out.writeInt(0);
      } else {
        out.writeInt(utxo.length);
        out.write(utxo);
      }
      out.flush();
    } catch (java.io.IOException impossible) {
      throw new AssertionError(impossible);
    }
    return Blake2b.hash256(pre.toByteArray());
  }
}
