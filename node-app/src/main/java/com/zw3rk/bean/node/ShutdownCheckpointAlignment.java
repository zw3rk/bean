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

import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.Optional;
import java.util.function.LongFunction;

/**
 * H1: the shutdown hook's three checkpoint writes at ONE settled block, so a TRUST restart resumes.
 *
 * <p>{@code LedgerCheckpointResume.validate} requires the UTxO overlay's flushed frontier, the #78
 * η checkpoint and the settled ledger checkpoint to name the same point. They were written on their
 * own cadences (η every 15 s by the nonce thread, the overlay and the ledger checkpoint every 60 s,
 * the ledger write gated on η naming its point), and the shutdown hook persisted the overlay at the
 * durable tip while η still named an older block: the ledger write was skipped and a clean SIGTERM
 * left the overlay one block past the checkpoint (preview, 2026-11-22: frontier 128643825,
 * checkpoint 128643815). On a pruned store that refusal stops the boot.
 *
 * <p>The order is: seal the nonce checkpointer at the settled tip, but at no block above what the
 * overlay has applied (it writes η there and then nothing more), persist the overlay no further
 * than that block, and fold the ledger checkpoint to exactly that block. Each step stays a separate
 * isolated shutdown step; without a sealed block (no multi-peer follow, or nothing settled) the
 * last two behave as before.
 */
final class ShutdownCheckpointAlignment {

  private ShutdownCheckpointAlignment() {}

  /**
   * Step 1: the block the sealed η checkpoint names, or empty. {@code overlayApplied} is the point
   * the UTxO overlay has applied: η is sealed at no block above it, or the overlay could not be
   * persisted at the same block (a stop during catch-up, or a stored block not yet applied).
   */
  static Optional<StoredBlock> sealNonceCheckpoint(
      LongFunction<Optional<StoredBlock>> seal, Optional<LedgerPoint> overlayApplied) {
    if (seal == null || overlayApplied.isEmpty()) {
      return Optional.empty();
    }
    return seal.apply(overlayApplied.get().slot());
  }

  /**
   * The highest point the UTxO overlay can persist at: the multi-fork sink's effective persist
   * point (the applied point, bounded by the HC21 anchor when past points are on), else the live
   * overlay's applied point. It is the seal ceiling: a seal above it would name a block the
   * overlay's final checkpoint cannot reach.
   */
  static Optional<LedgerPoint> overlayApplied(MultiForkUtxoSink sink, LiveUtxo overlay) {
    if (sink != null) {
      return sink.persistCeilingPoint();
    }
    return overlay == null ? Optional.empty() : Optional.ofNullable(overlay.currentPoint());
  }

  /**
   * The block number of the UTxO overlay's durable frontier, the highest block the settled ledger
   * checkpointer may fold to (the periodic tick and the boot use the same bound): {@code -1} while
   * the frontier is still the unstored snapshot base, {@link Long#MAX_VALUE} (no bound) for an
   * overlay that reports no durable frontier.
   */
  static long overlayFrontierBlockNo(LiveUtxo overlay, ChainDb chainDb) {
    if (!(overlay instanceof SnapshotUtxoLsm lsm)) {
      return Long.MAX_VALUE;
    }
    LedgerPoint frontier = lsm.resumePoint();
    if (frontier == null) {
      return -1L;
    }
    return chainDb.get(frontier.hash()).map(StoredBlock::blockNo).orElse(-1L);
  }

  /** Step 2: the slot the final UTxO-overlay checkpoint may reach. */
  static long overlayBound(long durableSlot, Optional<StoredBlock> sealed) {
    return sealed.map(b -> Math.min(durableSlot, b.slotNo())).orElse(durableSlot);
  }

  /**
   * The seal step's frozen outcome, published once: whether a seal was attempted at all, and the
   * block it named (empty on timeout / nothing to seal / a throwing seal). Steps 2–3 read this
   * single ref instead of re-reading the live seal state twice — a seal completing between step
   * 2's check and step 3's would otherwise fold σ at the sealed block while the overlay skipped,
   * the exact three-files-at-three-points shape the skip exists to prevent.
   */
  record SealOutcome(boolean attempted, Optional<StoredBlock> sealed) {
    /** The timeout case: the seal worker is still parked, so nothing was sealed. */
    static SealOutcome unsealed() {
      return new SealOutcome(true, Optional.empty());
    }
  }

  /**
   * Round-2 A: whether steps 2–3 must be skipped because the seal produced no block. A seal was
   * attempted (multi-peer follow with an applied overlay) but {@code sealed} is empty — it timed
   * out on the 30 s bound or found nothing to seal. Persisting the overlay at the durable tip, or
   * folding the ledger checkpoint with no sealed block, would move files the 60 s cadence left
   * aligned (overlay == σ == η point): the ledger pass is additionally gated on η, so the overlay
   * would advance alone, and a late-completing abandoned seal worker rewriting η afterwards (now
   * guarded in {@code SettledNonceCheckpointer.sealAtSettledTip}, but the skip is what keeps the
   * common case aligned) would leave three files at three points. The next boot's {@code
   * LedgerCheckpointResume.validate} would then refuse TRUST and fold afresh — hours on mainnet.
   * Skipping keeps the on-disk bundle the last complete aligned one; the backstop freshening is
   * lost for this stop only.
   *
   * <p>False only when no seal was attempted at all (no multi-peer follow, or nothing applied):
   * the legacy backstop behaviour is unchanged there.
   */
  static boolean skipUnsealedShutdown(boolean sealAttempted, Optional<StoredBlock> sealed) {
    return sealAttempted && sealed.isEmpty();
  }

  /** Step 3: the final settled ledger checkpoint, at the sealed block when there is one. */
  static Optional<Long> finalLedgerCheckpoint(
      SettledLedgerCheckpointer checkpointer, ChainDb chainDb, Optional<StoredBlock> sealed) {
    if (checkpointer == null) {
      return Optional.empty();
    }
    return sealed.isPresent()
        ? checkpointer.advanceAtShutdown(chainDb, sealed.get().blockNo())
        : checkpointer.advanceAtShutdown(chainDb);
  }
}
