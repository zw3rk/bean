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
package com.zw3rk.bean.diagnostics.checkpoint;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.runtime.RatifyDecisionLog;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;

/**
 * The <b>write side</b> of the #157 consistent-checkpoint resume (WP-D): maintains a {@link
 * LedgerCheckpoint} at the chain store's <b>settled</b> tip, so a later restart can resume σ +
 * governance near the tip instead of re-folding the whole {@code [snapshot, tip]} residue.
 *
 * <p><b>Why an independent settled fold (mirroring {@code SettledNonceCheckpointer}, #78).</b> The
 * live {@link LedgerStateTracker} runs at the <em>volatile</em> tip and its undo journal is
 * destructive, so it cannot cheaply produce a non-destructive snapshot at the settled tip (the
 * point the UTxO overlay's Option-C checkpoint and the #78 η checkpoint both key to). So — exactly
 * as #78 does for η — this keeps its <em>own</em> σ + gov trackers that fold only the settled
 * (immutable, never-rolled-back) chain forward from disk, lagging at the settled tip. On each
 * {@link #advance} it writes the bundle at that settled tip, consistent by construction with the
 * UTxO + η frontiers. The trackers are the caller's to seed (the same snapshot seed / restored
 * checkpoint the live path uses); this class only folds them forward and serialises them.
 *
 * <p><b>Cost.</b> A second σ+gov fold ≈ a second copy of the settled accounting state (tens of MB
 * on preview/preprod; a few hundred MB on mainnet — the σ triple dominates, see {@code
 * LedgerStateCheckpointCodec}). It is behind the default-OFF {@code
 * -Dcardano.bean.ledger.checkpoint} flag and the live flip is owner-gated per network, so the
 * mainnet cost is opt-in and deliberate.
 *
 * <p><b>Fail-safe, never a torn/partial write.</b> {@link #advance} writes the bundle <em>only</em>
 * when σ+gov have folded exactly to the settled tip <em>and</em> the on-disk #78 η checkpoint keys
 * to the same point (so the resume's four-way validation, {@link LedgerCheckpointResume#validate},
 * can succeed). If they do not align on a given pass it writes nothing and retries next cadence — a
 * missing/stale bundle only costs the fast-resume, never correctness (the resume falls back to the
 * fresh fold). Every failure is swallowed and logged; boot/shutdown must never be wedged by it.
 *
 * <p><b>One owner of the fold at a time (X13).</b> Two threads drive it: the periodic {@code
 * overlay-checkpoint} task ({@link #advance}) and the {@code node-shutdown} hook ({@link
 * #advanceAtShutdown}). Every pass holds {@link #passLock}, so a stop that arrives mid-pass never
 * puts a second thread into the settled pair (which would tell it a block twice). The shutdown pass
 * waits for a running pass at most {@link #SHUTDOWN_WAIT} and then writes the final checkpoint. It
 * only ever reads the settled store and folds forward, so it never contends with the volatile fork
 * choice.
 */
public final class SettledLedgerCheckpointer {

  private static final System.Logger LOG =
      System.getLogger(SettledLedgerCheckpointer.class.getName());

  /**
   * How long the shutdown pass waits for a running pass before it gives up the final checkpoint. At
   * the tip a pass folds about a minute of settled blocks, and an epoch boundary's σ fold takes
   * seconds; the hook still has to persist and close the stores after this step, inside the stop
   * timeout of the service manager (systemd's default is 90 s).
   */
  public static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(30);

  /** Bytes the σ encoder buffers before handing them to the checkpoint file. */
  private static final int SIGMA_STREAM_BUFFER = 1 << 20;

  /**
   * Held for a whole pass: guards the trackers, the fold cursor, {@link #settledSink} and {@link
   * #lastFolded}.
   */
  private final ReentrantLock passLock = new ReentrantLock();

  private final LedgerStateTracker settledTracker;
  private final GovernanceTracker settledGov;

  /**
   * WS39: what the live pair was told beyond each block (RATIFY/ENACT decisions, the enacted
   * major). With it the settled pair folds a block only after the live pair finished it, and with
   * the same decisions; without it (tests, offline tools) the settled pair folds the chain alone.
   */
  private final RatifyDecisionLog decisions;

  private final Path
      dbDir; // holds both the ledger-checkpoint bundle and the #78 praos-nonce sidecar

  /**
   * WS95: wraps the settled pair in the certified-EB fold the live pair goes through, so a CertRB
   * reaches the pair with the closure it certifies (identity off the Leios path). See {@link
   * #foldTo}.
   */
  private final UnaryOperator<BlockSink> certifiedClosureFold;

  /** The settled pair behind {@link #certifiedClosureFold}, built on first use. */
  private BlockSink settledSink;

  /** Whether the last block handed to {@link #settledSink} was folded. */
  private boolean lastFolded;

  // The fold cursor: the last settled point folded into the trackers. Initially the seed point
  // (which may be the unstored snapshot base); after the first advance it is a stored settled
  // block.
  private byte[] cursorHash;
  private long cursorSlot;
  private long cursorBlockNo; // Long.MIN_VALUE until the first stored block is folded
  private long lastWrittenSlot = Long.MIN_VALUE;

  /**
   * RT3: the slot of the checkpoint on disk when a TRUST restart can resume from it, else {@link
   * Long#MIN_VALUE}. A TRUST resume needs the pulser sidecar ({@code SnapshotBoot.trustLedger}),
   * and each write replaces the previous checkpoint, so a write without the sidecar leaves nothing
   * resumable. The history pruner floors at this slot: below it a restart could not fold.
   */
  private volatile long publishedResumableSlot = Long.MIN_VALUE;

  /**
   * Payload of the pulser sidecar for a settled point, or empty when the live monitor has no freeze
   * for that epoch. Set after the monitor exists. Absent keeps the checkpoint without a sidecar,
   * and the next boot fresh-folds.
   *
   * <p>WS38 L2: {@code volatile} — {@link #setPulserSidecar} is called once from the boot thread
   * ({@code ValidationStage}), after the periodic {@code overlay-checkpoint} task ({@code
   * LocalServicesStage}) has already started reading this field from a different thread. There is
   * no other synchronization between the two, so without a happens-before edge the checkpoint
   * thread could keep observing the no-op default indefinitely.
   */
  private volatile java.util.function.Function<Point, Optional<byte[]>> pulserSidecar =
      point -> Optional.empty();

  /**
   * RT3: the slot of the checkpoint on disk when a TRUST restart can resume from it (it carries the
   * pulser sidecar), or empty.
   */
  public java.util.OptionalLong resumableSlot() {
    long slot = publishedResumableSlot;
    return slot == Long.MIN_VALUE
        ? java.util.OptionalLong.empty()
        : java.util.OptionalLong.of(slot);
  }

  public void setPulserSidecar(java.util.function.Function<Point, Optional<byte[]>> source) {
    this.pulserSidecar = source == null ? point -> Optional.empty() : source;
  }

  /**
   * Payload of the parameter-history sidecar ({@link ParamHistorySidecarStore}) for a settled
   * point, or empty when this node governs no parameters. Only entries at or below the settled
   * point's epoch belong in it: those boundaries are in the immutable chain and cannot roll back.
   * A checkpoint without it is not resumed where the node needs it ({@code
   * LedgerCheckpointResume.validate}). {@code volatile}, like {@link #pulserSidecar}.
   */
  private volatile java.util.function.Function<Point, Optional<byte[]>> paramHistorySidecar =
      point -> Optional.empty();

  public void setParamHistorySidecar(java.util.function.Function<Point, Optional<byte[]>> source) {
    this.paramHistorySidecar = source == null ? point -> Optional.empty() : source;
  }

  /** Best-effort write outcome plus the immutable input consumed by this pass. */
  public record AdvanceResult(
      Optional<Long> writtenSlot, long blocksScanned, long immutableBytesScanned) {
    public AdvanceResult {
      writtenSlot = writtenSlot == null ? Optional.empty() : writtenSlot;
      if (blocksScanned < 0 || immutableBytesScanned < 0) {
        throw new IllegalArgumentException("negative settled scan counters");
      }
    }
  }

  private static final class ScanBudget {
    private final long maxBlocks;
    private final long maxBytes;
    private long blocks;
    private long bytes;

    ScanBudget(long maxBlocks, long maxBytes) {
      this.maxBlocks = maxBlocks;
      this.maxBytes = maxBytes;
    }

    void take(StoredBlock block) {
      if (blocks >= maxBlocks) {
        throw new IllegalArgumentException("settled scan exceeds maxBlocksScanned=" + maxBlocks);
      }
      blocks++;
      long blockBytes = Math.addExact(block.header().length, block.body().length);
      if (blockBytes > maxBytes - bytes) {
        throw new IllegalArgumentException(
            "settled scan exceeds maxImmutableBytesScanned=" + maxBytes);
      }
      bytes += blockBytes;
    }
  }

  /**
   * @param settledTracker the σ tracker to fold the settled chain into — seeded by the caller at
   *     {@code seedPoint} (the snapshot seed, or a restored prior checkpoint), and NOT shared with
   *     the live leadership tracker
   * @param settledGov the governance tracker to fold the settled chain into — likewise seeded and
   *     not shared with the live one
   * @param dbDir the node's {@code --db-dir}: where the {@link LedgerCheckpoint} bundle and the #78
   *     {@link PraosNonceCheckpoint} both live
   * @param seedPoint the point the two trackers are currently seeded at (the fold starts at its
   *     successor); {@code Long.MIN_VALUE} block number if it is the unstored snapshot base
   */
  public SettledLedgerCheckpointer(
      LedgerStateTracker settledTracker,
      GovernanceTracker settledGov,
      Path dbDir,
      LedgerPoint seedPoint) {
    this(settledTracker, settledGov, dbDir, seedPoint, null);
  }

  /**
   * As above, replaying the live pair's decisions from {@code decisions} (WS39). The node wires
   * this one: the settled pair must reach the state the live pair reaches at the same point.
   */
  public SettledLedgerCheckpointer(
      LedgerStateTracker settledTracker,
      GovernanceTracker settledGov,
      Path dbDir,
      LedgerPoint seedPoint,
      RatifyDecisionLog decisions) {
    this(settledTracker, settledGov, dbDir, seedPoint, decisions, UnaryOperator.identity());
  }

  /**
   * As above, folding each settled CertRB with the Endorser Block closure it certifies (WS95).
   * {@code certifiedClosureFold} wraps the settled pair in the same certified-EB fold the live pair
   * goes through, over the same EB store: upstream applies that closure whenever it applies the
   * block, fresh or replayed from disk (ouroboros-consensus {@code 27fa649} {@code
   * Storage/LedgerDB/Forker.hs:651-662}, {@code :574-594}). Without it a checkpoint on a Leios net
   * holds none of the certified closures.
   */
  public SettledLedgerCheckpointer(
      LedgerStateTracker settledTracker,
      GovernanceTracker settledGov,
      Path dbDir,
      LedgerPoint seedPoint,
      RatifyDecisionLog decisions,
      UnaryOperator<BlockSink> certifiedClosureFold) {
    this.certifiedClosureFold =
        certifiedClosureFold == null ? UnaryOperator.identity() : certifiedClosureFold;
    this.settledTracker = settledTracker;
    this.settledGov = settledGov;
    this.decisions = decisions;
    if (decisions != null) {
      decisions.answerSettled(settledTracker);
      decisions.answerSettled(settledGov);
    }
    this.dbDir = dbDir;
    this.cursorHash = seedPoint == null ? new byte[0] : seedPoint.hash().clone();
    this.cursorSlot = seedPoint == null ? Long.MIN_VALUE : seedPoint.slot();
    this.cursorBlockNo = Long.MIN_VALUE; // the seed is (usually) the unstored snapshot base
  }

  /**
   * Fold any newly-settled blocks (cursor → the store's settled tip) into the σ + gov trackers and,
   * if they reached the settled tip AND the #78 η checkpoint keys to the same point, (re)write the
   * {@link LedgerCheckpoint} there. Cheap + idempotent: a no-op when nothing settled (or nothing
   * new settled) since the last call. Best-effort — every failure is swallowed (a stale bundle only
   * costs the fast-resume, never correctness).
   *
   * @return the settled slot the bundle now covers, or empty if nothing was written this pass
   */
  public Optional<Long> advance(ChainDb chainDb) {
    return advanceBounded(chainDb, Long.MAX_VALUE, Long.MAX_VALUE).writtenSlot();
  }

  /**
   * Bounded counterpart used by offline diagnostics. The limits count every visited stored block
   * and its header plus body bytes, including blocks skipped by the seed cursor.
   */
  public Optional<Long> advance(
      ChainDb chainDb, long maxBlocksScanned, long maxImmutableBytesScanned) {
    return advanceBounded(chainDb, maxBlocksScanned, maxImmutableBytesScanned).writtenSlot();
  }

  /**
   * Run one bounded best-effort pass and retain its consumed input counters for aggregation. Waits
   * for a pass another thread is running.
   */
  public AdvanceResult advanceBounded(
      ChainDb chainDb, long maxBlocksScanned, long maxImmutableBytesScanned) {
    passLock.lock();
    try {
      return pass(chainDb, maxBlocksScanned, maxImmutableBytesScanned);
    } finally {
      passLock.unlock();
    }
  }

  /**
   * The {@code node-shutdown} hook's final pass: waits for a running pass at most {@link
   * #SHUTDOWN_WAIT}, then runs as {@link #advance}. When the wait runs out it writes nothing and
   * logs a WARNING, so a stuck pass cannot hang the stop; the bundle on disk stays the last one
   * written.
   *
   * @return the settled slot the bundle now covers, or empty if nothing was written by this pass
   */
  public Optional<Long> advanceAtShutdown(ChainDb chainDb) {
    return advanceAtShutdown(chainDb, SHUTDOWN_WAIT);
  }

  /**
   * H1: as {@link #advance(ChainDb)}, folding no further than the settled block numbered {@code
   * targetBlockNo}: the block the UTxO overlay's durable frontier names. The checkpoint can only be
   * resumed at that frontier, so a fold past it (the chain store leads the overlay during a
   * catch-up) would leave nothing the shutdown could align.
   */
  public Optional<Long> advanceTo(ChainDb chainDb, long targetBlockNo) {
    passLock.lock();
    try {
      return pass(chainDb, Long.MAX_VALUE, Long.MAX_VALUE, targetBlockNo).writtenSlot();
    } finally {
      passLock.unlock();
    }
  }

  /**
   * H1: the final pass, folding no further than the settled block numbered {@code targetBlockNo}
   * (the block the sealed η checkpoint and the final UTxO-overlay checkpoint name), so the three
   * files a TRUST restart compares name one point. Writes nothing when the fold cannot stop there
   * (its cursor is already past it).
   */
  public Optional<Long> advanceAtShutdown(ChainDb chainDb, long targetBlockNo) {
    return advanceAtShutdown(chainDb, SHUTDOWN_WAIT, targetBlockNo);
  }

  /** As {@link #advanceAtShutdown(ChainDb)}, waiting at most {@code maxWait}. */
  Optional<Long> advanceAtShutdown(ChainDb chainDb, Duration maxWait) {
    return advanceAtShutdown(chainDb, maxWait, Long.MAX_VALUE);
  }

  private Optional<Long> advanceAtShutdown(ChainDb chainDb, Duration maxWait, long targetBlockNo) {
    boolean owner;
    try {
      owner = passLock.tryLock(maxWait.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      owner = false;
    }
    if (!owner) {
      LOG.log(
          System.Logger.Level.WARNING,
          "[ledger-checkpoint] final settled checkpoint skipped: a running pass still holds the"
              + " settled fold after "
              + maxWait.toMillis()
              + " ms; the stop goes on and the bundle on disk stays the last one written");
      return Optional.empty();
    }
    try {
      return pass(chainDb, Long.MAX_VALUE, Long.MAX_VALUE, targetBlockNo).writtenSlot();
    } finally {
      passLock.unlock();
    }
  }

  /** One pass to the settled tip; the caller holds {@link #passLock}. */
  private AdvanceResult pass(
      ChainDb chainDb, long maxBlocksScanned, long maxImmutableBytesScanned) {
    return pass(chainDb, maxBlocksScanned, maxImmutableBytesScanned, Long.MAX_VALUE);
  }

  /**
   * One pass to the settled tip, or to the settled block numbered {@code targetBlockNo} when that
   * is lower; the caller holds {@link #passLock}.
   */
  private AdvanceResult pass(
      ChainDb chainDb, long maxBlocksScanned, long maxImmutableBytesScanned, long targetBlockNo) {
    if (maxBlocksScanned < 1 || maxImmutableBytesScanned < 1) {
      throw new IllegalArgumentException("settled scan limits must be positive");
    }
    ScanBudget budget = new ScanBudget(maxBlocksScanned, maxImmutableBytesScanned);
    try {
      Optional<StoredBlock> settled = chainDb.settledTip();
      if (settled.isEmpty()) {
        return result(Optional.empty(), budget); // nothing settled yet
      }
      long settledNo = Math.min(settled.get().blockNo(), targetBlockNo);
      if (targetBlockNo != Long.MAX_VALUE
          && cursorBlockNo != Long.MIN_VALUE
          && cursorBlockNo > targetBlockNo) {
        LOG.log(
            System.Logger.Level.WARNING,
            "[ledger-checkpoint] settled checkpoint skipped: the fold is already past block "
                + targetBlockNo
                + " that the UTxO (and at shutdown the η) checkpoint names");
        return result(Optional.empty(), budget);
      }
      if (cursorBlockNo != Long.MIN_VALUE
          && settledNo <= cursorBlockNo
          && cursorSlot == lastWrittenSlot) {
        return result(Optional.empty(), budget); // already checkpointed at the settled tip
      }
      foldTo(chainDb, settledNo, budget);

      // Only write when σ+gov folded EXACTLY to the settled tip (a fold gap/failure left it short ⇒
      // skip — never a partial). cursorBlockNo == settledNo means we reached it.
      if (cursorBlockNo != settledNo) {
        return result(Optional.empty(), budget);
      }
      // σ-integrity gate (#157 / key-23 containment, 2026-09-17). Until RB decode refusals were
      // CONTAINED, this could not happen: a body bean could not fold THREW out of applyBlock, the
      // cursor fell short of the settled tip, and the `cursorBlockNo != settledNo` test above
      // refused the write by construction. Containment removed that accident — the fold now
      // "succeeds" (counted, not applied), the cursor reaches the tip, and without this guard a
      // checkpoint carrying a KNOWN σ HOLE would be persisted. That artifact is durable and the
      // codec stores no census, so a later TRUST-mode resume would load the holey σ with a FRESH,
      // CLEAN census, `sigmaDependentStateReady()` would return true, and the node would arm
      // forging on a σ it knows is wrong — defeating ProducerWiring's "a tracker that has skipped a
      // body can never silently become forgeable again" invariant across the restart boundary.
      // A checkpoint is only ever as trustworthy as the fold that produced it.
      if (!settledTracker.sigmaFoldCensus().clean()) {
        return result(Optional.empty(), budget);
      }
      Point settledPoint = Point.at(cursorSlot, cursorHash);

      // Consistency gate: the #78 η checkpoint must key to the SAME settled point (else a resume
      // fails validate() predicate 3). Skip + retry next cadence when η has not yet caught up — no
      // torn write. The UTxO overlay is flushed to this settled tip by the caller's Option-C
      // persist
      // on the same cadence, so the resume's overlay predicate holds by construction.
      Optional<PraosNonceCheckpoint> eta =
          PraosNonceCheckpoint.readFrom(PraosNonceCheckpoint.defaultPath(dbDir));
      if (eta.isEmpty()
          || eta.get().slot() != cursorSlot
          || !Arrays.equals(eta.get().hash(), cursorHash)) {
        return result(Optional.empty(), budget);
      }

      // Streamed: the encoded σ is hundreds of MiB on mainnet, so it goes straight to the file
      // (counted first, written second) instead of existing as byte[] — and again as the record's
      // defensive copy — for the length of the write.
      var sigmaSnapshot = settledTracker.ledgerState().snapshot();
      // WS87 (supervisor review 2026-10-02): this IS the production checkpoint a TRUST resume
      // reads (LedgerCheckpointResume.restoreGovernance) — persist the snapshot pulser the settled
      // tracker was seeded with (LedgerStage.settledGovernance), so a later TRUST resume can serve
      // GetProposals while still in the snapshot's own epoch without re-reading snapshotStateBytes.
      byte[] gov =
          GovStateCheckpointCodec.encode(
              settledGov.govState(),
              settledGov.delegationState(),
              settledGov.snapshotPulserEpoch(),
              settledGov.snapshotPulserRaw());
      // RT3: from here until a sidecar is written, the checkpoint on disk is not resumable.
      publishedResumableSlot = Long.MIN_VALUE;
      LedgerCheckpointStore.write(
          dbDir,
          settledPoint,
          out -> LedgerStateCheckpointCodec.encodeTo(sigmaSnapshot, out, SIGMA_STREAM_BUFFER),
          gov);
      boolean resumable = false;
      try {
        Optional<byte[]> pulser = pulserSidecar.apply(settledPoint);
        if (pulser.isPresent()) {
          // WS46 (b): with the committee hot keys the settled governance holds at this point. The
          // gov blob does not carry them, and a TRUST resume needs them for the next freeze.
          // NDC-B11: the resigned markers go with the keys, and so does whether they are complete.
          PulserFreezeSidecarStore.write(
              dbDir,
              settledPoint,
              pulser.get(),
              settledGov.committeeHotAuthorizations(),
              settledGov.committeeMarkersKnown());
          resumable = true;
        }
      } catch (RuntimeException | java.io.IOException sidecarFailed) {
        LOG.log(
            System.Logger.Level.WARNING,
            "[ledger-checkpoint] pulser sidecar not written (TRUST stays on the fresh fold): "
                + sidecarFailed);
      }
      try {
        Optional<byte[]> params = paramHistorySidecar.apply(settledPoint);
        if (params.isPresent()) {
          ParamHistorySidecarStore.write(dbDir, settledPoint, params.get());
        }
      } catch (RuntimeException | java.io.IOException sidecarFailed) {
        resumable = false;
        LOG.log(
            System.Logger.Level.WARNING,
            "[ledger-checkpoint] parameter-history sidecar not written (a TRUST resume of this"
                + " checkpoint is refused and folds afresh): "
                + sidecarFailed);
      }
      lastWrittenSlot = cursorSlot;
      if (resumable) {
        publishedResumableSlot = cursorSlot;
      }
      return result(Optional.of(cursorSlot), budget);
    } catch (RuntimeException | java.io.IOException best) {
      // Best-effort: a checkpoint is an optimisation, never a correctness dependency. Never wedge
      // the periodic task / shutdown hook.
      LOG.log(
          System.Logger.Level.WARNING, "[ledger-checkpoint] #157 settled write skipped: " + best);
      return result(Optional.empty(), budget);
    }
  }

  /**
   * Fold the settled chain from the cursor up to (and including) block number {@code settledNo}.
   */
  private void foldTo(ChainDb chainDb, long settledNo, ScanBudget budget) {
    // Where the walk starts: the cursor's successor. When the cursor is the unstored snapshot base
    // (get(cursorHash) empty) start at the store's earliest retained block — the same walk the boot
    // SettledSinkReplay uses (the store is contiguous with the snapshot on a normal boot).
    boolean cursorStored = cursorHash.length > 0 && chainDb.get(cursorHash).isPresent();
    Optional<StoredBlock> cur = cursorStored ? chainDb.next(cursorHash) : chainDb.next(null);
    while (cur.isPresent() && cur.get().blockNo() <= settledNo) {
      StoredBlock b = cur.get();
      budget.take(b);
      // Skip anything at/below the seed the trackers already carry (idempotent; the trackers' own
      // per-point guard also skips, but this avoids re-decoding).
      if (cursorBlockNo != Long.MIN_VALUE && b.blockNo() <= cursorBlockNo) {
        cur = chainDb.next(b.hash());
        continue;
      }
      LedgerPoint p = new LedgerPoint(b.slotNo(), b.hash());
      // b.body() is the bare cardanoBlock arm — the exact bytes the follow / boot replay feed the
      // sinks. Fold σ then gov; each is fold-only (settled blocks are trusted) + idempotent per
      // point.
      // WS39: with the live decisions at this block. Not yet known (the live pair has not finished
      // it, or rolled it back) or no longer vouched for: stop BEFORE it. The cursor then falls
      // short of the settled tip and advance writes nothing past this block. Asked before the
      // certified-EB fold resolves anything, so a block that waits leaves no state behind there.
      if (decisions != null && !decisions.settledReady(p)) {
        return;
      }
      if (settledSink == null) {
        settledSink = certifiedClosureFold.apply(new SettledPair());
      }
      lastFolded = false;
      settledSink.applyBlock(p, b.body());
      if (!lastFolded) {
        settledSink = null; // the fold may have marked state it did not fold: start afresh
        return;
      }
      cursorHash = b.hash();
      cursorSlot = b.slotNo();
      cursorBlockNo = b.blockNo();
      cur = chainDb.next(b.hash());
    }
  }

  /**
   * The settled σ + governance pair as one sink: a block folds both trackers, with the live
   * decisions when there are any, and with the certified closure the certified-EB fold resolved.
   * The settled chain is immutable, so nothing ever rolls it back.
   */
  private final class SettledPair implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      fold(point, rawBlock, null);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      fold(point, rawBlock, endorserBlockTxBodies);
    }

    @Override
    public void applyCertifiedBlock(
        LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
      fold(point, rawBlock, certifiedClosure);
    }

    private void fold(LedgerPoint point, byte[] rawBlock, List<byte[]> closure) {
      if (decisions != null) {
        lastFolded = decisions.foldSettled(point, rawBlock, closure, settledTracker, settledGov);
        return;
      }
      if (closure == null) {
        settledTracker.applyBlock(point, rawBlock);
      } else {
        settledTracker.applyCertifiedBlock(point, rawBlock, closure);
      }
      settledGov.applyBlock(point, rawBlock, closure == null ? List.of() : closure);
      lastFolded = true;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      throw new UnsupportedOperationException("the settled pair never rolls back");
    }
  }

  private static AdvanceResult result(Optional<Long> writtenSlot, ScanBudget budget) {
    return new AdvanceResult(writtenSlot, budget.blocks, budget.bytes);
  }
}
