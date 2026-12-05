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

import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.consensus.ledger.HeaderState;
import com.zw3rk.bean.consensus.ledger.Tip;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * S3 (fold-l0 R3): the last member of the follow composite. After every apply or rollback — and
 * after the composite's own all-or-nothing rewind republishes the parent — it publishes the one
 * volatile {@link Tip} record the {@link TrackerLiveLedger} reads. In L0 the record has no
 * readers; S4 moves the first consumers onto it.
 *
 * <p>The publisher is deliberately a pure observer: composite membership (last position) is what
 * orders it after every state sink, so it reads only the tracker and the header monitor. The
 * composite's atomicity already guarantees it runs only for blocks every earlier member accepted,
 * and rewinds it with the rest on a later failure.
 *
 * <p><b>Lock order (§2.3).</b> The publisher takes no lock itself. It runs as a composite member,
 * so every publish already holds the adoption ordering lock (level 2); each component is then
 * read under its own monitor (level 3), one at a time, never nested — the same order the
 * composite fan-out takes them in. The {@code orderingHeld} probe asserts this in debug builds
 * ({@code -ea}, which the test JVMs enable): publishing outside the ordering lock would let a
 * concurrent adoption interleave the component reads.
 *
 * <p><b>Header (M3).</b> The header part is a point-keyed {@link HeaderMonitor#headerStateAt
 * history lookup} at the applied point, never a live read. When the lookup misses — evicted
 * history, a monitor that was never fed (as on {@code --peers} in L0), or no monitor at all —
 * the tip carries the {@link #UNAVAILABLE_HEADER} sentinel instead of another point's state. A
 * record component cannot throw, so {@code Tip.header()} cannot follow {@code
 * LedgerView.header()}'s {@code StateUnavailable} rule; the sentinel (last folded slot {@code
 * -1}) is what S3 states for that case.
 *
 * <p><b>Block number.</b> No sink tracks it, so the publisher decodes it from the block's header:
 * free on the {@code applyDecoded} path (the shared view), one header-only decode on the raw
 * paths. A rollback carries no bytes, so the last numbers are retained (bounded below) and the
 * target's number is republished; an unknown number is {@code -1}, never a guess.
 *
 * <p><b>Erratum 2026-11-30 (S4a; owner go; scope tightened).</b> Because this publisher runs last,
 * while a member applies block N the tip still names N-1 and the tracker already sits at N. No
 * reader may mix a {@code tip()}/{@code atTip()} read with live tracker state, and no member after
 * SIGMA (MEMPOOL, RATIFY) may rely on the tip naming the block being applied; in-composite reads
 * that run before the tracker commits N (UTXO-phase cert verifier, SIGMA boundary warm) are fine.
 * The mempool keeps reading the tracker until LAP becomes the live ledger (L1/L2). The full text
 * lives on {@link com.zw3rk.bean.consensus.ledger.LiveLedger}; the acceptance test is {@code
 * LiveLedgerInCompositeProbeTest} (kept {@code @Disabled} until then).
 */
final class TipPublisher implements BlockSink {

  /** The header a tip carries when no header state is retained for its point (see class doc). */
  static final HeaderState UNAVAILABLE_HEADER =
      new HeaderState(
          new PraosNonces(Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL),
          -1,
          -1,
          new byte[32],
          Map.of(),
          -1,
          HeaderValidator.LeiosPredecessor.UNKNOWN);

  /**
   * S4b (fold-l0): the η snapshot a tip carries when the header monitor never fed it (as on
   * {@code --peers} in L0, where the forge keeps its override source — Q5/N4). Epoch {@code -1}
   * with neutral nonces, so every non-negative epoch reads empty.
   */
  static final Tip.EpochNonces UNAVAILABLE_NONCES =
      new Tip.EpochNonces(-1, new byte[0], new byte[0], false);

  /**
   * How many recent block numbers are retained for rollbacks. Covers the largest security-parameter
   * window (2160) with margin; S8 replaces this with frame-exact numbers.
   */
  private static final int RETAINED_BLOCK_NUMBERS = 4096;

  private final LedgerStateTracker tracker;
  private final HeaderMonitor headerMonitor; // nullable: some paths boot without one
  private final java.util.function.LongSupplier enactedMajor;
  private final java.util.function.BooleanSupplier orderingHeld;

  private volatile Tip tip;

  /** Recent numbers, oldest first; pruned above the rollback target and beyond the bound. */
  private final Deque<Map.Entry<LedgerPoint, Long>> blockNumbers = new ArrayDeque<>();

  TipPublisher(
      LedgerStateTracker tracker,
      HeaderMonitor headerMonitor,
      java.util.function.LongSupplier enactedMajor,
      java.util.function.BooleanSupplier orderingHeld,
      LedgerPoint initialPoint) {
    this.tracker = java.util.Objects.requireNonNull(tracker, "tracker");
    this.headerMonitor = headerMonitor;
    this.enactedMajor = java.util.Objects.requireNonNull(enactedMajor, "enactedMajor");
    this.orderingHeld = java.util.Objects.requireNonNull(orderingHeld, "orderingHeld");
    this.tip = buildTip(java.util.Objects.requireNonNull(initialPoint, "initialPoint"), -1);
  }

  /** The live record. Lock-free: one volatile read (M1). Never null. */
  Tip tip() {
    return tip;
  }

  // ---- BlockSink: every entry point ends in exactly one publish ----

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    publish(point, blockNoOf(rawBlock));
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    publish(point, blockNoOf(rawBlock));
  }

  @Override
  public void applyCertifiedBlock(
      LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
    publish(point, blockNoOf(rawBlock));
  }

  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    long blockNo = -1;
    if (pre.decoded() && pre.view() != null) {
      try {
        blockNo = pre.view().header().blockNo();
      } catch (RuntimeException undecodable) {
        blockNo = -1;
      }
    }
    if (blockNo < 0) {
      blockNo = blockNoOf(pre.rawBlock());
    }
    publish(pre.point(), blockNo);
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    publish(point, retainedBlockNo(point));
  }

  // ---- a passive observer: no resume constraint, no scopes, no batch work ----

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return Optional.empty();
  }

  // ---- internals ----

  /**
   * Publish the tip for {@code point}. Runs under the adoption ordering lock (asserted in debug
   * builds); each component read then takes only its own monitor.
   */
  private void publish(LedgerPoint point, long blockNo) {
    assert orderingHeld.getAsBoolean() : "TipPublisher.publish outside the adoption ordering lock";
    tip = buildTip(point, blockNo);
    if (blockNo >= 0) {
      rememberBlockNo(point, blockNo);
    }
  }

  private Tip buildTip(LedgerPoint point, long blockNo) {
    // The published point is the just-applied (or just-rolled-back-to) one, so its epoch is the
    // ledger's live epoch — the Tip.epoch contract, kit-pinned — and the pair comes from one
    // tracker hold so it can never straddle a boundary tick.
    final long epoch;
    final OptionalLong treasury;
    synchronized (tracker) {
      epoch = tracker.currentEpoch();
      treasury = tracker.treasuryInEpoch(epoch);
    }
    HeaderState header =
        headerMonitor == null
            ? UNAVAILABLE_HEADER
            : headerMonitor.headerStateAt(point).orElse(UNAVAILABLE_HEADER);
    // S4b: one η snapshot per adoption (the HeaderMonitor freeze rule read once, under the
    // ordering lock, so the forge's tip read cannot straddle a boundary tick — ZD56). An
    // unfed monitor (as on --peers) publishes the neutral snapshot; the forge keeps its
    // override source there (Q5/N4).
    Tip.EpochNonces nonces =
        headerMonitor == null
            ? UNAVAILABLE_NONCES
            : snapshotNonces(headerMonitor.epochSnapshot());
    return new Tip(
        point,
        blockNo,
        epoch,
        (int) enactedMajor.getAsLong(),
        header,
        tracker.accountsVersion(),
        treasury,
        tracker.sigmaDependentStateReady(),
        nonces);
  }

  /** The monitor's freeze rule as the tip's η snapshot (fresh arrays per snapshot). */
  private static Tip.EpochNonces snapshotNonces(HeaderMonitor.EpochSnapshot snapshot) {
    return new Tip.EpochNonces(
        snapshot.epoch(), snapshot.live(), snapshot.next(), snapshot.nextFrozen());
  }

  /**
   * The block's number from its header, or {@code -1} when the bytes do not decode (unparsed
   * eras). The composite only delivers bytes every earlier member accepted, so a failure here is
   * a shape this node skips, not a block the tip must refuse.
   */
  private static long blockNoOf(byte[] rawBlock) {
    try {
      return BlockView.decodeHeaderOnly(rawBlock).header().blockNo();
    } catch (RuntimeException undecodable) {
      return -1;
    }
  }

  /**
   * The number recorded when {@code point} was applied, pruning the numbers above a rollback
   * target first; {@code -1} when the point was never applied through this publisher.
   */
  private long retainedBlockNo(LedgerPoint point) {
    while (!blockNumbers.isEmpty() && isAbove(blockNumbers.peekLast().getKey(), point)) {
      blockNumbers.removeLast();
    }
    for (Map.Entry<LedgerPoint, Long> e : blockNumbers) {
      if (e.getKey().equals(point)) {
        return e.getValue();
      }
    }
    return -1;
  }

  private void rememberBlockNo(LedgerPoint point, long blockNo) {
    while (!blockNumbers.isEmpty() && isAbove(blockNumbers.peekLast().getKey(), point)) {
      blockNumbers.removeLast();
    }
    blockNumbers.removeIf(e -> e.getKey().equals(point));
    blockNumbers.addLast(Map.entry(point, blockNo));
    while (blockNumbers.size() > RETAINED_BLOCK_NUMBERS) {
      blockNumbers.removeFirst();
    }
  }

  private static boolean isAbove(LedgerPoint a, LedgerPoint b) {
    return a.slot() > b.slot() || (a.slot() == b.slot() && !a.equals(b));
  }
}
