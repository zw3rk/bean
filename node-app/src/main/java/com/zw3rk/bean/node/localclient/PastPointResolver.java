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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ledger.LiveLedger;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.AcquireOutcome;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * HC21: resolves a LocalStateQuery acquire target against the node's retained states and captures
 * everything a session needs to answer at the acquired point, as upstream opens a read-only forker
 * (ouroboros-consensus 0ce94ef21 {@code Storage/LedgerDB/V2.hs:613-643}).
 *
 * <p><b>Window.</b> The ledger-applied chain's newest {@code k} blocks and the point just below
 * them, the <em>anchor</em> (upstream: the volatile {@code LedgerSeq} and its anchor, the immutable
 * tip). The ledger's own journal names those points ({@link LedgerStateTracker#retainedPoints}),
 * never the chain store's tip, which can lead the ledger during an adoption.
 *
 * <p><b>Outcomes.</b> {@code VolatileTip} acquires the newest point, {@code ImmutableTip} the
 * anchor; neither fails. A {@code SpecificPoint} acquires when it equals a window point (hash
 * exact); otherwise {@code PointTooOld} when its slot is below the anchor's, else {@code
 * PointNotOnChain} (V2.hs:627-633). Origin ({@code []}) acquires only when the anchor is Origin.
 *
 * <p><b>Lost window points (F4, owner decision 2026-11-21: the tip fallback).</b> The UTxO can be
 * unable to pin a window point: after a REALIGN restart the LSM runs are ahead of the chain and a
 * pin below the flushed frontier is refused; after an inexact rollback or realign no exact handle
 * exists. Such a target is not a failure of the node: when it is the ledger tip ({@code
 * VolatileTip}; {@code ImmutableTip} while the anchor is the tip; a {@code SpecificPoint} at the
 * tip) the acquire falls back to the tip-only path ({@link Fallback}), which answers as with past
 * points off; any other lost point is refused {@code PointTooOld} — it is older than what can be
 * served now — and so is {@code ImmutableTip} while the anchor is lost below the tip (upstream
 * never fails it; bean cannot serve it then). An empty window (nothing retained yet) falls back
 * likewise. Once the points are pinnable again the full path is back.
 *
 * <p><b>Atomicity.</b> Resolution and capture run under the adoption ordering lock, so the ledger,
 * governance and UTxO are all at the point. A component that cannot provide a window point fails
 * the acquire closed ({@link IllegalStateException}: the server ends the connection), never a
 * partial or wrong view.
 */
public final class PastPointResolver {

  /** Runs an action under the node's adoption ordering lock (between two whole adoptions). */
  @FunctionalInterface
  public interface AdoptionOrdering {
    <T> T run(Supplier<T> action);

    /** No lock: single-threaded fixtures and offline tools. */
    AdoptionOrdering NONE =
        new AdoptionOrdering() {
          @Override
          public <T> T run(Supplier<T> action) {
            return action.get();
          }
        };
  }

  /** A UTxO pinned at a point, and its release. */
  public record PinnedUtxo(SnapshotUtxoView view, Runnable release) {}

  /** Pins the UTxO at an exact retained point. */
  @FunctionalInterface
  public interface UtxoPins {
    Optional<PinnedUtxo> pin(LedgerPoint point);
  }

  /** What a resolved acquire holds: the point's tip and query state, and their release. */
  public record Capture(
      Tip tip, Era era, NodeQueryState state, byte[] protocolParameters, Runnable release) {}

  /**
   * Answer the acquire through the tip-only path, with these arguments to it ({@code pointCbor}
   * {@code null} = {@code VolatileTip}). {@code target} names the requested target, for metrics:
   * {@code volatile_tip}, {@code immutable_tip} or {@code specific_point}.
   */
  public record Fallback(String target, byte[] pointCbor, boolean immutableTip) {}

  /**
   * The resolution: a capture, the acquire failure, or a fallback to the tip-only path. {@code
   * lost} marks a failure for a window point the UTxO could not pin (F4).
   */
  public record Result(AcquireOutcome outcome, Capture capture, Fallback fallback, boolean lost) {
    static Result failed(AcquireOutcome outcome) {
      return new Result(outcome, null, null, false);
    }

    static Result acquired(Capture capture) {
      return new Result(AcquireOutcome.ACQUIRED, capture, null, false);
    }

    static Result fallback(Fallback fallback) {
      return new Result(null, null, fallback, false);
    }

    static Result lostPoint() {
      return new Result(AcquireOutcome.POINT_TOO_OLD, null, null, true);
    }
  }

  private final LedgerStateTracker ledger;
  private final GovernanceTracker governance;
  private final UtxoPins utxo;
  private final NodeQueryState live;
  private final ChainReader liveReader;
  private final Function<LedgerPoint, OptionalLong> blockNoAt;
  private final Function<LedgerPoint, Optional<Era>> eraAt;
  private final AdoptionOrdering ordering;
  private final int k;
  private final java.util.function.BooleanSupplier serving;

  /**
   * HC21 Origin: the live era, for a session at Origin before any block (no header to read it from:
   * the genesis state is in the era the node is in at genesis); {@code null} when unbound.
   */
  private volatile java.util.function.Supplier<Era> liveEra;

  /**
   * S4c (fold-l0): the LiveLedger, bound by the wiring once FollowSinkStage builds it. Past-point
   * session reads then run through {@code viewAt(p).readCore} (typed-priors posture, Q5); unset
   * (or a point outside the adapter's window) keeps today's pinned {@code viewOf} gate.
   */
  private volatile Supplier<LiveLedger> liveLedger;

  /** Bind the LiveLedger for past-point session reads; {@code null} keeps today's gate. */
  public void bindLiveLedger(Supplier<LiveLedger> live) {
    this.liveLedger = live;
  }

  /**
   * @param ledger the live ledger tracker (its journal defines the window)
   * @param governance the live governance tracker, or {@code null} on a path without one
   * @param utxo pins the UTxO at a point
   * @param live the node's query state; {@link NodeQueryState#atPoint} builds the pinned copies
   * @param liveReader the chain reader the pinned copies delegate to (all but {@code tip()})
   * @param blockNoAt the block number of a point the chain store holds, if it holds it
   * @param eraAt the era of a point's block, if the chain store holds it
   * @param ordering the adoption ordering lock
   * @param k the network's security parameter (the window's length in blocks)
   * @param serving whether past-point acquires are served (else the dispatcher only shadows)
   */
  public PastPointResolver(
      LedgerStateTracker ledger,
      GovernanceTracker governance,
      UtxoPins utxo,
      NodeQueryState live,
      ChainReader liveReader,
      Function<LedgerPoint, OptionalLong> blockNoAt,
      Function<LedgerPoint, Optional<Era>> eraAt,
      AdoptionOrdering ordering,
      int k,
      java.util.function.BooleanSupplier serving) {
    if (k <= 0) {
      throw new IllegalArgumentException("k must be positive: " + k);
    }
    this.ledger = java.util.Objects.requireNonNull(ledger, "ledger");
    this.governance = governance;
    this.utxo = java.util.Objects.requireNonNull(utxo, "utxo");
    this.live = java.util.Objects.requireNonNull(live, "live");
    this.liveReader = java.util.Objects.requireNonNull(liveReader, "liveReader");
    this.blockNoAt = java.util.Objects.requireNonNull(blockNoAt, "blockNoAt");
    this.eraAt = java.util.Objects.requireNonNull(eraAt, "eraAt");
    this.ordering = java.util.Objects.requireNonNull(ordering, "ordering");
    this.k = k;
    this.serving = java.util.Objects.requireNonNull(serving, "serving");
  }

  /** HC21 Origin: bind the live era ({@link #liveEra}); the dispatcher's current-era source. */
  public void bindLiveEra(java.util.function.Supplier<Era> era) {
    this.liveEra = era;
  }

  /** Whether past-point acquires are served now ({@code false}: the dispatcher only shadows). */
  public boolean serving() {
    return serving.getAsBoolean();
  }

  /** The window: its anchor first, then up to {@code k} points, newest last. Empty if none. */
  public List<LedgerPoint> window() {
    List<LedgerPoint> all = ledger.retainedPoints();
    int from = Math.max(0, all.size() - (k + 1));
    // R4-2: never below the published anchor (monotone, as upstream's immutable tip), so a
    // rollback that leaves the chain shorter does not move ImmutableTip back. Unpublished
    // (Long.MAX_VALUE: no window bound by the wiring) leaves the newest k+1 points.
    long floor = ledger.pastPointAnchorSlotLockFree();
    if (floor != Long.MAX_VALUE) {
      while (from < all.size() && all.get(from).slot() < floor) {
        from++;
      }
    }
    return new ArrayList<>(all.subList(from, all.size()));
  }

  /** The newest retained point (the ledger-applied tip), if any. */
  public Optional<LedgerPoint> tipPoint() {
    List<LedgerPoint> all = ledger.retainedPoints();
    return all.isEmpty() ? Optional.empty() : Optional.of(all.get(all.size() - 1));
  }

  /**
   * The ledger-applied tip without taking the tracker's monitor (a volatile read; the shadow's
   * per-query check must not wait for a fold).
   */
  public Optional<LedgerPoint> tipPointLockFree() {
    return ledger.appliedPointLockFree();
  }

  /**
   * Resolve and capture. {@code pointCbor} is the decoded point of a {@code SpecificPoint} target
   * ({@code []} or {@code [slot, hash]}, already validated by the codec), {@code null} for {@code
   * VolatileTip}; {@code immutableTip} names {@code ImmutableTip}.
   */
  public Result acquire(byte[] pointCbor, boolean immutableTip) {
    return ordering.run(() -> resolveAndCapture(pointCbor, immutableTip));
  }

  private Result resolveAndCapture(byte[] pointCbor, boolean immutableTip) {
    String kind =
        immutableTip ? "immutable_tip" : pointCbor == null ? "volatile_tip" : "specific_point";
    List<LedgerPoint> window = window();
    if (window.isEmpty()) {
      // Nothing retained yet: the tip-only path answers, as with past points off.
      return Result.fallback(new Fallback(kind, pointCbor, immutableTip));
    }
    LedgerPoint anchor = window.get(0);
    LedgerPoint newest = window.get(window.size() - 1);
    // R4-1: the ledger and the UTxO fold only Conway-shaped blocks, so on a public network's
    // from-genesis sync Origin would stay the window's anchor through all of Byron–Babbage. It is
    // upstream's anchor only while the chain itself holds at most k blocks (the LedgerDB's
    // volatile part, V2.hs:572-577 anchorNewest k), so that is when bean honours it.
    boolean originAnchor = anchor.equals(LedgerPoint.ORIGIN);
    boolean originLost = originAnchor && !chainWithinK();
    Tip chainTip = liveReader.tip();
    // R4-1: nothing folded yet while the chain store holds blocks the ledger skipped: the newest
    // window point is Origin, not the chain's tip, so the tip targets go the tip-only path.
    boolean ledgerSkippedTheChain =
        newest.equals(LedgerPoint.ORIGIN) && !chainTip.point().isOrigin();
    LedgerPoint target;
    if (immutableTip) {
      if (originLost) {
        return Result.lostPoint(); // upstream's anchor is a block this window does not hold
      }
      target = anchor; // Origin while the chain holds at most k blocks: the genesis state
    } else if (pointCbor == null) {
      if (ledgerSkippedTheChain) {
        return Result.fallback(new Fallback(kind, null, false));
      }
      target = newest;
    } else {
      Optional<LedgerPoint> requested = decode(pointCbor);
      if (requested.isEmpty()) {
        // Origin. Upstream (ouroboros-consensus 0ce94ef21,
        // Storage/LedgerDB/V2/LedgerSeq.hs:508-512)
        // `rollback pt` answers the anchor when pt is the anchor's tip, and a from-genesis
        // LedgerDB starts as an empty sequence anchored at the genesis state, whose tip is Origin
        // (V2.hs:86-89, initFromGenesis); otherwise Origin < At slot makes it PointTooOld
        // (V2.hs:626-633). So Origin acquires exactly while it is the window's anchor (the first
        // k blocks of a from-genesis sync).
        if (!originAnchor || originLost) {
          return Result.failed(AcquireOutcome.POINT_TOO_OLD);
        }
        requested = Optional.of(LedgerPoint.ORIGIN);
      }
      LedgerPoint p = requested.get();
      if (ledgerSkippedTheChain && !p.equals(LedgerPoint.ORIGIN)) {
        // R4-1 / R5-1: the ledger has folded none of the chain store's blocks, so no block point
        // is in the window. The tip-only path answers, as master: the chain's tip acquires, an
        // older point is PointTooOld (upstream acquires only the k volatile ones, which bean's
        // ledger cannot serve here), anything else PointNotOnChain.
        return Result.fallback(new Fallback(kind, pointCbor, false));
      }
      if (!window.contains(p)) {
        return Result.failed(
            p.slot() < anchor.slot()
                ? AcquireOutcome.POINT_TOO_OLD
                : AcquireOutcome.POINT_NOT_ON_CHAIN);
      }
      target = p;
    }
    Optional<Capture> captured = capture(target, window);
    if (captured.isPresent()) {
      return Result.acquired(captured.get());
    }
    // F4: the UTxO lost the target. The tip goes the tip-only path; anything older is refused.
    LedgerPoint tip = window.get(window.size() - 1);
    if (target.equals(tip)) {
      byte[] at =
          pointCbor == null && !immutableTip
              ? null
              : LedgerPoint.ORIGIN.equals(tip)
                  ? new CborWriter().writeArrayHeader(0).toByteArray()
                  : new CborWriter()
                      .writeArrayHeader(2)
                      .writeUInt(tip.slot())
                      .writeBytes(tip.hash())
                      .toByteArray();
      return Result.fallback(new Fallback(kind, at, false));
    }
    return Result.lostPoint();
  }

  /** The era of the chain store's first block, if it holds one and its header decodes. */
  private Optional<Era> firstBlockEra() {
    try {
      return liveReader
          .nextHeader(Point.ORIGIN)
          .flatMap(
              h -> com.zw3rk.bean.network.protocols.chainsync.BlockHeader.decode(h.header()).era());
    } catch (RuntimeException unreadable) {
      return Optional.empty();
    }
  }

  /**
   * R4-1: whether the chain store holds at most k blocks (its tip is Origin or block number below
   * k; block numbers count from 0), i.e. whether upstream's LedgerDB anchor is still Origin.
   */
  private boolean chainWithinK() {
    Tip t = liveReader.tip();
    return t.point().isOrigin() || t.blockNo() < k;
  }

  /**
   * The session's ledger gate at {@code p}: the LiveLedger's capture when bound and retaining
   * {@code p} (closed with the session), else today's pinned {@code viewOf} gate.
   */
  private LedgerReadGate gateAt(
      LedgerPoint p, LedgerState.Pin pin, List<Runnable> releases) {
    Supplier<LiveLedger> bound = liveLedger;
    LiveLedger live = bound == null ? null : bound.get();
    if (live != null) {
      Optional<com.zw3rk.bean.consensus.ledger.LedgerView> view = live.viewAt(p);
      if (view.isPresent()) {
        releases.add(view.get()::close);
        return LedgerReadGate.overView(view.get());
      }
    }
    final LedgerStateTracker tracker = ledger;
    return LedgerReadGate.over(tracker, () -> tracker.ledgerState().viewOf(pin));
  }

  /**
   * Capture everything a session at {@code p} reads; empty when the UTxO cannot pin {@code p} (a
   * lost window point, F4: nothing else is taken then). A ledger or governance gap at a window
   * point is a defect, and fails closed.
   */
  private Optional<Capture> capture(LedgerPoint p, List<LedgerPoint> window) {
    Optional<PinnedUtxo> utxoPin = utxo.pin(p);
    if (utxoPin.isEmpty()) {
      return Optional.empty();
    }
    PinnedUtxo pinnedUtxo = utxoPin.get();
    List<Runnable> releases = new ArrayList<>();
    releases.add(pinnedUtxo.release());
    Runnable releaseAll =
        () -> {
          for (int i = releases.size() - 1; i >= 0; i--) {
            releases.get(i).run();
          }
          releases.clear();
        };
    try {
      LedgerState.Pin pin =
          ledger
              .pinAt(p)
              .orElseThrow(() -> new IllegalStateException("no ledger state retained at " + p));
      releases.add(() -> ledger.releasePin(pin));
      GovernanceTracker.PointState gov =
          governance == null
              ? null
              : governance
                  .pointState(p)
                  .orElseThrow(() -> new IllegalStateException("no governance retained at " + p));
      // Origin's tip is the genesis point with block number 0, as upstream's TipGenesis.
      Tip tip =
          LedgerPoint.ORIGIN.equals(p)
              ? new Tip(Point.ORIGIN, 0)
              : new Tip(new Point(p.slot(), p.hash()), blockNo(p, window));
      OptionalLong epoch =
          live instanceof SnapshotNodeQueryState sqs
              ? sqs.epochOfSlot(Math.max(0, p.slot()))
              : live instanceof ChainNodeQueryState cqs
                  ? cqs.epochOfSlot(Math.max(0, p.slot()))
                  : OptionalLong.empty();
      byte[] pparams =
          epoch.isPresent()
              ? live.protocolParametersInEpoch(epoch.getAsLong())
              : live.protocolParametersCbor();
      ChainReader reader = new FixedTipChainReader(liveReader, tip);
      // S4c (fold-l0 §1.1: PastPointResolver:386 → viewAt(p).readCore): the session's ledger
      // reads run through the LiveLedger's capture at p — the same first-touch priors the
      // pinned viewOf reads underneath, in the typed-priors posture (Q5). Runs under the
      // ordering lock the acquire already holds (R2). The view is closed on session release;
      // a read after that throws, as a released pin does.
      LedgerReadGate gate = gateAt(p, pin, releases);
      NodeQueryState at =
          live.atPoint(
              new PointSources(
                  reader,
                  pparams,
                  pinnedUtxo.view(),
                  gate,
                  gov == null ? null : gov::delegationState,
                  gov == null ? null : gov::govState));
      if (at == null) {
        throw new IllegalStateException("this query state cannot answer at a past point");
      }
      return Optional.of(new Capture(tip, era(p, window, pparams), at, pparams, once(releaseAll)));
    } catch (RuntimeException e) {
      releaseAll.run();
      throw e;
    }
  }

  /**
   * The era of {@code p}'s block: its header's; without one (the snapshot's own block on a boot
   * that does not hold it), the era of the protocol version in force at {@code p} (F8.5: the
   * nearest newer block is the next era at an era boundary); without parameters either, the nearest
   * newer window block's.
   */
  private Era era(LedgerPoint p, List<LedgerPoint> window, byte[] pparams) {
    if (LedgerPoint.ORIGIN.equals(p)) {
      // R4-1 (era): upstream's genesis ledger state is in the hard-fork combinator's first era,
      // moved on through every hard fork triggered at epoch 0 (ouroboros-consensus-cardano
      // 0ce94ef21 Cardano/Node.hs:961-979, injectInitialExtLedgerState): the era of the chain's
      // first block (Byron on the public networks). Without one, the node's era at genesis.
      Optional<Era> first = firstBlockEra();
      if (first.isPresent()) {
        return first.get();
      }
      java.util.function.Supplier<Era> live = liveEra;
      if (live != null) {
        return live.get();
      }
    }
    Optional<Era> own = LedgerPoint.ORIGIN.equals(p) ? Optional.empty() : eraAt.apply(p);
    if (own.isPresent()) {
      return own.get();
    }
    if (pparams != null) {
      try {
        Optional<Era> byVersion =
            Era.forProtocolMajor(
                Math.toIntExact(
                    com.zw3rk.bean.ledger.conway.Enact.protocolVersionOf(pparams).major()));
        if (byVersion.isPresent()) {
          return byVersion.get();
        }
      } catch (RuntimeException unreadable) {
        // fall back to the newer blocks below
      }
    }
    for (int i = window.indexOf(p); i < window.size(); i++) {
      if (LedgerPoint.ORIGIN.equals(window.get(i))) {
        continue; // no block, no header
      }
      Optional<Era> e = eraAt.apply(window.get(i));
      if (e.isPresent()) {
        return e.get();
      }
    }
    java.util.function.Supplier<Era> era = liveEra;
    if (LedgerPoint.ORIGIN.equals(p) && era != null) {
      return era.get(); // Origin with no block after it yet: the node's own era at genesis
    }
    throw new IllegalStateException("no era for " + p);
  }

  /** The block number of {@code p}: the chain store's, else derived from the window's tip. */
  private long blockNo(LedgerPoint p, List<LedgerPoint> window) {
    OptionalLong direct = blockNoAt.apply(p);
    if (direct.isPresent()) {
      return direct.getAsLong();
    }
    LedgerPoint tip = window.get(window.size() - 1);
    OptionalLong tipNo = blockNoAt.apply(tip);
    if (tipNo.isEmpty()) {
      throw new IllegalStateException("no block number for " + p + " or the tip " + tip);
    }
    // The window is one chain of consecutive blocks.
    return tipNo.getAsLong() - (window.size() - 1 - window.indexOf(p));
  }

  private static Runnable once(Runnable r) {
    java.util.concurrent.atomic.AtomicBoolean done =
        new java.util.concurrent.atomic.AtomicBoolean();
    return () -> {
      if (done.compareAndSet(false, true)) {
        r.run();
      }
    };
  }

  /** {@code []} → empty (Origin); {@code [slot, hash]} → the point. */
  static Optional<LedgerPoint> decode(byte[] pointCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(pointCbor));
    if (r.readArrayHeader() == 0) {
      return Optional.empty();
    }
    long slot = r.readUInt();
    byte[] hash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return Optional.of(new LedgerPoint(slot, hash));
  }

  /** The live chain reader with {@code tip()} answering the acquired point. */
  static final class FixedTipChainReader implements ChainReader {
    private final ChainReader live;
    private final Tip tip;

    FixedTipChainReader(ChainReader live, Tip tip) {
      this.live = live;
      this.tip = tip;
    }

    @Override
    public Tip tip() {
      return tip;
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return live.findIntersect(points);
    }

    @Override
    public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
      return live.nextHeader(cursor);
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return live.block(point);
    }
  }
}
