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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.index.backend.ProjectionSnapshot;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * The <b>bootstrap catch-up</b> for the ledger-accounting projection on a persistent backend (plan
 * {@code from-genesis-accounting-and-checkpoint.md} §W2c): fold the settled block store into a
 * freshly seeded accounting projection so it catches up to an already-persisted index that is
 * <em>ahead</em> of the seed, then write a settled checkpoint at that tip.
 *
 * <p><b>The gap this closes.</b> A production {@code --backend=rocksdb} / {@code lsm} unit persists
 * its index at some tip {@code T} across restarts, but the accounting projection (σ / ada-pots /
 * rewards) is <em>not</em> in the persisted projection bundle — it is seeded afresh each start
 * (from genesis or a snapshot) and normally catches up only by the post-{@code T} tail the ingest
 * bus replays. So on a persisted index that is already at {@code T}, the accounting projection
 * would lag from its seed point all the way to {@code T} and every accounting-derived field would
 * stay stubbed. This folds the settled store from the seed point up to {@code T} to close that gap.
 *
 * <p><b>Reuse, not reinvention.</b> The fold is {@link ImmutableDbBackfill#run(SettledBlockReader,
 * java.util.function.Consumer, ImmutableDbBackfill.BlockDecoder, IndexPoint, IndexPoint)} with
 * {@code accounting::apply} as the sink (bounded above at {@code T} so the live-follow tail then
 * continues the projection past {@code T} through the same bus, with no double-apply). The
 * checkpoint is {@link AccountingCheckpointStore#write} — the very same mechanism the offline LSM
 * build uses. See {@code MultiEraBlockDecoder#allEras()} for the caller's decoder (carrying the
 * block issuer the reward calc needs).
 *
 * <p><b>Cost.</b> The fold can be the whole history (mainnet); {@link ImmutableDbBackfill} logs
 * progress. It is paid <b>once</b>: the checkpoint written here lets the next restart restore the
 * accounting state instantly (the checkpoint-restore path in the wiring), so the fold does not
 * recur while the persisted tip keeps pace.
 */
public final class AccountingBootstrapCatchup {

  private AccountingBootstrapCatchup() {}

  /**
   * The outcome of a catch-up: the number of settled blocks folded into the accounting projection,
   * and the checkpoint written at the index tip (empty when nothing was folded, the projection did
   * not reach the tip, or no checkpoint dir was given).
   */
  public record Result(
      long folded, Optional<ProjectionSnapshot> checkpoint, boolean truncatedSettledStore) {
    public Result {
      Objects.requireNonNull(checkpoint, "checkpoint");
    }

    /** A no-op result (nothing to catch up). */
    static Result noop() {
      return new Result(0L, Optional.empty(), false);
    }

    /**
     * The guard tripped (task&nbsp;#41): the genesis-seeded projection cannot fold a settled store
     * that does not hold genesis (a silent prefix gap). Nothing folded, no checkpoint; the
     * projection was marked degraded.
     */
    static Result truncatedStore() {
      return new Result(0L, Optional.empty(), true);
    }
  }

  /**
   * Fold {@code reader} into {@code accounting} from {@code resumeAfter} (exclusive; {@code null} =
   * from origin, i.e. the genesis seed) up to and including {@code indexTip}, then — if {@code
   * checkpointDir} is non-null and the fold reached {@code indexTip} — checkpoint the settled
   * accounting state there.
   *
   * <p>No-op (returns {@link Result#noop()}) when the projection is <b>unseeded</b> ({@code
   * currentEpoch < 0} — folding would not tick a boundary, so the accounting fields would stay
   * stubbed; catching up an unseeded projection is meaningless) or is <b>already at/after</b>
   * {@code indexTip} (a checkpoint restore, or a prior catch-up — there is no gap to close).
   *
   * @param reader the settled block store to fold from (the co-located from-genesis store)
   * @param accounting the freshly-seeded accounting projection to catch up (mutated in place)
   * @param decoder the block decoder — {@code MultiEraBlockDecoder.allEras()} in production, so the
   *     issuer pool id the reward calc needs is carried on every era
   * @param indexTip the persisted index tip {@code T} to catch up to (fold no further)
   * @param resumeAfter the accounting seed point (exclusive); {@code null} folds from origin
   * @param checkpointDir the projections dir to checkpoint into, or {@code null} to skip the write
   */
  public static Result run(
      SettledBlockReader reader,
      LedgerAccountingProjection accounting,
      ImmutableDbBackfill.BlockDecoder decoder,
      IndexPoint indexTip,
      IndexPoint resumeAfter,
      Path checkpointDir)
      throws IOException {
    // Back-compat (pre-#73): a genesis fold (resumeAfter == null) captures the whole UTxO, so its
    // checkpoint is complete; a snapshot fold is not. The wiring overload below is explicit.
    return run(
        reader, accounting, decoder, indexTip, resumeAfter, checkpointDir, resumeAfter == null);
  }

  /**
   * As {@link #run(SettledBlockReader, LedgerAccountingProjection,
   * ImmutableDbBackfill.BlockDecoder, IndexPoint, IndexPoint, Path)} but with an explicit {@code
   * captureCompleteStake} (task&nbsp;#73): when {@code true} the checkpoint written at {@code
   * indexTip} carries the FULL from-genesis state (the complete incremental stake + projection
   * accumulators), so a next restart folds only the settled delta rather than re-folding from
   * genesis. When {@code false} it writes the σ/pots-only snapshot-style checkpoint whose
   * incremental stake the restore re-derives from the index.
   */
  public static Result run(
      SettledBlockReader reader,
      LedgerAccountingProjection accounting,
      ImmutableDbBackfill.BlockDecoder decoder,
      IndexPoint indexTip,
      IndexPoint resumeAfter,
      Path checkpointDir,
      boolean captureCompleteStake)
      throws IOException {
    Objects.requireNonNull(reader, "reader");
    Objects.requireNonNull(accounting, "accounting");
    Objects.requireNonNull(decoder, "decoder");
    Objects.requireNonNull(indexTip, "indexTip");
    // Unseeded ⇒ nothing to tick; the accounting fields stay stubbed whether or not we fold. No-op.
    if (accounting.currentEpoch() < 0) {
      return Result.noop();
    }
    // Already caught up (checkpoint restore, or a prior fold) ⇒ no gap between the seed and T.
    // No-op.
    if (accounting.tip().map(t -> t.compareTo(indexTip) >= 0).orElse(false)) {
      return Result.noop();
    }
    // Truncated-store guard (task #41): a genesis seed (resumeAfter == null) folds from origin, so
    // ImmutableDbBackfill starts at the reader's first retained block. If the settled store has
    // been
    // truncated (--history-retention) its first retained block is ABOVE genesis, so folding it into
    // an epoch-0 (genesis) seed would silently apply mid-chain blocks as if continuing from genesis
    // — a silent prefix gap that corrupts σ / UTxO stake / pots. Detect it (a non-empty store that
    // does not hold genesis) and DEGRADE rather than mis-fold: freeze the projection at the seed
    // and
    // fold nothing. A snapshot seed (resumeAfter != null) resumes after a known point, so a
    // truncated
    // store that still holds the post-snapshot tail is fine and not guarded here.
    Optional<SettledBlockReader.Block> first = reader.first();
    if (resumeAfter == null && first.isPresent() && first.orElseThrow().blockNumber() != 0) {
      accounting.markDegraded(
          "settled store is truncated (first retained block "
              + first.orElseThrow().blockNumber()
              + " is above genesis) but the projection was genesis-seeded — folding it would"
              + " silently skip the pre-store prefix; refusing to mis-fold");
      return Result.truncatedStore();
    }
    long folded =
        ImmutableDbBackfill.run(reader, accounting::apply, decoder, resumeAfter, indexTip);
    // Checkpoint only if the fold actually reached T. If the settled store did not hold a block at
    // T (truncated history), the projection stops short — leave it uncheckpointed so the tail is
    // re-folded next start rather than pinning a checkpoint at a tip the projection never reached.
    Optional<ProjectionSnapshot> checkpoint = Optional.empty();
    if (checkpointDir != null && accounting.tip().map(indexTip::equals).orElse(false)) {
      checkpoint =
          Optional.of(
              AccountingCheckpointWriter.write(
                  checkpointDir, indexTip, accounting, captureCompleteStake));
    }
    return new Result(folded, checkpoint, false);
  }
}
