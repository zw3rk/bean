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

import com.zw3rk.bean.index.backend.ProjectionBundleStore;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoder;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The <b>projection-only bootstrap catch-up</b> for a persistent RocksDB backend whose persisted
 * projection bundle has fallen <em>below the retained rollback window</em> (plan {@code
 * configurable-backend-rocksdb-projection-persistence.md} §3 Option A, Phase 1/3).
 *
 * <p><b>The gap this closes.</b> The RocksDB index tip is persisted continuously (on every applied
 * block) while the projection bundle is only checkpointed at settled points, so a long-uptime
 * unclean shutdown can leave the bundle lagging the index by <em>more</em> than the retained
 * roll-back window. The index cannot be rolled back to that stale bundle tip, so the previous
 * fallback discarded the whole persisted index ({@code resetToEmpty} + re-fold from genesis —
 * expensive). This catches the projections up instead: it keeps the index at its tip {@code T} and
 * re-folds <em>only</em> the four projections over the settled store from the bundle tip {@code S}
 * to {@code T}, exactly analogous to {@link AccountingBootstrapCatchup} for the accounting
 * projection.
 *
 * <p><b>Reuse, not reinvention.</b> The fold is {@link ImmutableDbBackfill#run(ImmutableDb,
 * java.util.function.Consumer, ImmutableDbBackfill.BlockDecoder, IndexPoint, IndexPoint)} bounded
 * to {@code (S, T]}, with a sink that feeds ONLY the four rollback-aware trackers (handle /
 * dex-pools / dex-trades / ledger) — <b>never the index</b>, which already holds those blocks. The
 * trackers are seeded from the old bundle at {@code S} (via their {@code restore(...)} APIs, the
 * same ones the offline LSM build and live-follow restore use), then folded to {@code T} and
 * re-snapshotted into a fresh {@link ProjectionBundleStore.Bundle} at {@code T}.
 *
 * <p><b>Coverage &amp; safety.</b> The catch-up requires a settled store (a co-located {@code
 * --immutabledb}) that reaches {@code T}. If the store does not cover {@code (S, T]} — its tip is
 * short of {@code T}, or it holds a divergent block at {@code T}'s slot — the fold cannot reach
 * {@code T}; {@link #run} then returns an <em>empty</em> bundle so the caller falls back to the
 * existing reset/degrade recovery rather than binding projections that never reached the served
 * tip.
 */
public final class ProjectionBootstrapCatchup {

  private ProjectionBootstrapCatchup() {}

  /**
   * The outcome of a catch-up: the number of settled blocks folded into the projections, and the
   * fresh bundle at the index tip — present iff the fold reached the index tip, empty when the
   * settled store did not cover the gap (a coverage failure the caller must fall back on).
   */
  public record Result(long folded, Optional<ProjectionBundleStore.Bundle> bundle) {
    public Result {
      Objects.requireNonNull(bundle, "bundle");
    }

    /** A coverage failure: the settled store did not reach the index tip. */
    static Result coverageInsufficient(long folded) {
      return new Result(folded, Optional.empty());
    }
  }

  /**
   * Re-fold the four projections over {@code db} from {@code resumeAfter} (exclusive; the old
   * bundle tip {@code S}) up to and including {@code indexTip} ({@code T}), seeding them from
   * {@code seed} (the old bundle at {@code S}), and return a fresh bundle at {@code T} — or an
   * empty bundle when the settled store does not cover {@code (S, T]}.
   *
   * @param db the settled block store to fold from (a co-located {@code --immutabledb})
   * @param seed the old projection bundle at {@code S} to seed the trackers from (its tip must
   *     equal {@code resumeAfter})
   * @param decoder the block decoder — {@code MultiEraBlockDecoder.allEras()} / {@code
   *     ImmutableDbBackfill.conway()} in production; tests inject a synthetic decoder
   * @param indexTip the persisted index tip {@code T} the projections must catch up to
   * @param resumeAfter the old bundle tip {@code S} (exclusive lower bound of the fold)
   * @param dexRegistry the network's DEX registry (for the DEX trackers)
   * @param datumIndex the live index used by the DEX trackers for datum/context resolution (may be
   *     {@code null} when no context-trade decoders are configured)
   * @param maxRollbackDepth the trackers' in-memory rollback-journal depth (irrelevant to the
   *     resulting snapshot, which excludes the undo log — it is folded forward only)
   * @param contextTradeDecoders the configured context-trade decoders (empty in the default build)
   */
  public static Result run(
      ImmutableDb db,
      ProjectionBundleStore.Bundle seed,
      ImmutableDbBackfill.BlockDecoder decoder,
      IndexPoint indexTip,
      IndexPoint resumeAfter,
      DexRegistry dexRegistry,
      QueryIndex datumIndex,
      int maxRollbackDepth,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(seed, "seed");
    Objects.requireNonNull(decoder, "decoder");
    Objects.requireNonNull(indexTip, "indexTip");
    Objects.requireNonNull(resumeAfter, "resumeAfter");
    Objects.requireNonNull(dexRegistry, "dexRegistry");
    Objects.requireNonNull(contextTradeDecoders, "contextTradeDecoders");
    if (!resumeAfter.equals(seed.tip())) {
      throw new IllegalArgumentException(
          "seed bundle tip " + seed.tip() + " does not match resumeAfter " + resumeAfter);
    }
    if (resumeAfter.compareTo(indexTip) >= 0) {
      throw new IllegalArgumentException(
          "resumeAfter " + resumeAfter + " must precede the index tip " + indexTip);
    }

    // Coverage early-out: the settled store must at least reach the index tip's slot. The exact
    // reach (right block at T) is confirmed after the fold by the tip check below; this only avoids
    // building + folding trackers when the store obviously cannot cover the gap.
    Optional<StoredBlock> storeTip = db.tip();
    if (storeTip.isEmpty() || storeTip.get().slotNo() < indexTip.slot()) {
      return Result.coverageInsufficient(0L);
    }

    HandleIndex handleIndex = new HandleIndex();
    handleIndex.restore(seed.handles());
    DexPoolTracker dexPools = new DexPoolTracker(dexRegistry, maxRollbackDepth, datumIndex);
    dexPools.restore(seed.dexPools());
    DexTradeTracker dexTrades =
        new DexTradeTracker(dexRegistry, maxRollbackDepth, datumIndex, contextTradeDecoders);
    dexTrades.restore(seed.dexTrades());
    LedgerProjection ledger = new LedgerProjection(maxRollbackDepth);
    ledger.restore(seed.ledger());

    // Fold ONLY the projections over (S, T] — the index is NOT touched (it already holds these
    // blocks). Same tracker apply-order as the offline LSM build (BeanIndexMain.runLsmBuild).
    long folded =
        ImmutableDbBackfill.run(
            db,
            block -> {
              handleIndex.apply(block);
              dexPools.apply(block);
              dexTrades.apply(block);
              ledger.apply(block);
            },
            decoder,
            resumeAfter,
            indexTip);

    ProjectionBundleStore.Bundle bundle =
        new ProjectionBundleStore.Bundle(
            handleIndex.snapshot(), dexPools.snapshot(), dexTrades.snapshot(), ledger.snapshot());
    // The fold reached T iff the trackers now sit exactly at the index tip. A short/divergent
    // landing (a truncated store, or a fork at T's slot) leaves them below T — treat as a coverage
    // failure so the caller falls back rather than binding a bundle that never reached the tip.
    if (!bundle.tip().equals(indexTip)) {
      return Result.coverageInsufficient(folded);
    }
    return new Result(folded, Optional.of(bundle));
  }
}
