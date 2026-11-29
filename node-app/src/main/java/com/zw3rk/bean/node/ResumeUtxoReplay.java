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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;

/**
 * From-db resume seam for the live UTxO's volatile window (RCA: {@code
 * lode/research/storage/utxo-resume-loses-volatile-window.md}).
 *
 * <p><b>The gap this closes.</b> On a <em>snapshot-less</em> (from-genesis) restart the off-heap
 * LSM UTxO overlay resumes only at its durable checkpoint (the settled tip — {@code
 * SnapshotUtxoLsm.loadCheckpoint}), and the {@link MultiForkUtxoSink} is rooted there. σ ({@code
 * FromGenesisCertStateReplay}) and η ({@code FromGenesisEpochNonce}) are re-folded from the WHOLE
 * local {@link ChainDb} on boot, but nothing re-applies the UTxO's <b>volatile window</b> {@code
 * (checkpoint, local-tip]}: {@link SettledSinkReplay} — the primitive that walks the local chain
 * (settled {@code ImmutableDb} + reloaded volatile-fragment sidecar) into the UTxO — runs only on
 * the snapshot path, and the from-genesis follow seeds at the LOCAL chain tip and validates
 * <em>forward</em>, so it never re-delivers that window. The sink's per-point idempotency guard
 * then jumps from the checkpoint straight to {@code local-tip + 1}, and every UTxO created in the
 * last-k window (e.g. that day's wallet funding) is permanently absent from the query view until a
 * genesis resync — the live signature observed 2026-07-22 (bundle {@code c556bbaa8}). Fix (1)
 * ({@code 2a0f71ef7}) surfaced it by (correctly) delegating folding to the durable-tip-bounded
 * {@code persistUpTo}, so the volatile window is no longer settled into the runs and is now
 * consistently dropped on restart.
 *
 * <p><b>The fix.</b> Re-apply that window from the local {@link ChainDb} into the UTxO sub-sink on
 * a from-genesis resume — the from-db analogue of what the snapshot path already does, and of what
 * a genesis replay does for the whole chain. It reuses {@link SettledSinkReplay} verbatim (the
 * local block-apply path — <em>not</em> reinvented), fed the UTxO sub-sink <em>only</em> (the
 * {@link MultiForkUtxoSink}, EB-fold-wrapped on Leios) so the from-genesis σ/η/gov trackers —
 * already at the tip from their own boot replays — are never re-fed. It composes with fix (1) (the
 * re-applied window lands in the volatile layers; the next {@code persistUpTo} still folds only the
 * ≥k-deep prefix) and fix (3) ({@code DeepReanchorRederive}, an orthogonal live-reorg self-heal).
 * {@link SettledSinkReplay} catches a per-block apply throw and stops at the last good point, so a
 * Leios missing-EB-closure degrades to the prior behaviour for the residual tail — never a wedge.
 */
public final class ResumeUtxoReplay {

  private ResumeUtxoReplay() {}

  /**
   * Re-apply the local {@link ChainDb}'s window {@code (resumeFrom, tip]} into {@code utxoSink}
   * (settled {@code ImmutableDb} + the reloaded volatile fragment), advancing the resumed UTxO
   * overlay to the local chain tip before the follow starts. Idempotent per point (the sink skips a
   * block at or below its applied point) and bounded to what is on local disk.
   *
   * @param chainDb the local chain store (settled + volatile fragment) — never mutated here
   * @param utxoSink the UTxO sub-sink to advance (the {@link MultiForkUtxoSink}, EB-fold-wrapped on
   *     Leios); MUST NOT be the composed follow sink, whose σ/η/gov are already at the tip
   * @param resumeFrom the resumed overlay's durable checkpoint — blocks at or below it are skipped
   * @return the number of blocks re-applied (0 when there is nothing above {@code resumeFrom})
   */
  public static long rebuild(ChainDb chainDb, BlockSink utxoSink, LedgerPoint resumeFrom) {
    if (chainDb == null || utxoSink == null || resumeFrom == null) {
      return 0L;
    }
    // Reuse the boot local-chain replay verbatim: walk the ChainDb (settled ImmutableDb + reloaded
    // volatile fragment) from resumeFrom forward, folding each block into utxoSink. The sink's
    // per-point idempotency guard makes a block at or below its applied point a no-op, so feeding
    // the UTxO sub-sink (already at resumeFrom) re-applies exactly the window (resumeFrom, tip].
    // The
    // fold stays durable-tip-bounded (the re-applied blocks land in the volatile layers; the next
    // persistUpTo folds only the ≥k-deep prefix), and a per-block apply throw stops the replay at
    // the last good point rather than wedging the boot.
    return SettledSinkReplay.rebuild(chainDb, utxoSink, resumeFrom);
  }
}
