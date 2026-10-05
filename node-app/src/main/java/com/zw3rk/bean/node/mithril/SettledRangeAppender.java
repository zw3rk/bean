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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Consumer;

/**
 * Feeds {@link TxRangeRootStore} as bean's own settled chain grows (plan §9, S2a; the gap MW3's
 * review found: nothing else appends, so CardanoTransactions could never produce a root in
 * production).
 *
 * <p>Each {@link #tick()} looks at {@link TxRangeRootStore#settledEnd()} (the store's checkpoint is
 * the ONLY committed state; this class keeps none, so a restart, a crash between two appends or a
 * store seeded by the off-box backfill all resume the same way) and, for every complete {@link
 * TxRangeRootStore#BLOCK_RANGE_LENGTH}-block window {@code [s, s+15)} whose last block is at or
 * below the settled tip, in strict order:
 *
 * <ul>
 *   <li>a window with at least one transaction: {@link TxRangeRootStore#append} with the sub-root
 *       {@link MithrilMmr#computeRoot} over {@link VolatileTxTail#leavesFor} (same leaf order as
 *       the volatile tail and as upstream, so a settled and a tail window agree byte for byte);
 *   <li>a window with none: {@link TxRangeRootStore#appendEmpty} (not a leaf, as upstream).
 * </ul>
 *
 * <p>Upstream citations (mithril 3f6cb73f): an empty legacy range is skipped, not a leaf, at {@code
 * internal/cardano-node/mithril-cardano-node-chain/src/chain_importer/block_ranges_importer.rs:127-129};
 * the leaf order is {@code ORDER BY block_number, transaction_hash} at {@code
 * internal/mithril-persistence/src/database/query/cardano_transaction/get_cardano_transaction.rs:81}.
 *
 * <p>A volatile window is never touched: only blocks the {@link SettledBlocks} source reports at or
 * below its settled tip are read. A window whose blocks the source cannot supply (pruned, or the
 * store starts after {@code settledEnd}) is NEVER treated as empty: the tick stops and reports
 * {@link State#BLOCKED} with a reason, because an empty-for-missing window would silently corrupt
 * every later root. The handover from a backfilled store works because the backfill's frontier is
 * always {@link TxRangeRootStore#BLOCK_RANGE_LENGTH}-aligned (a window is never half backfilled).
 *
 * <p>Trust anchor: {@link ImmutableDb} is canonical and never rolled back, and the store is
 * append-only with no rebuild path. If the node ever settled a non-canonical block, every later CTx
 * root is wrong. Recovery: stop the node, remove {@code ctx-ranges.bin} and {@code
 * ctx-ranges.ckpt}, and re-seed from the off-box backfill; the shadow comparator is the detector.
 *
 * <p>Bounded: at most {@code maxWindowsPerTick} windows (15 block decodes each) per call. The class
 * owns no thread; a caller's tick drives it and must not run it on the block-production path.
 */
public final class SettledRangeAppender {

  private static final System.Logger LOG = System.getLogger(SettledRangeAppender.class.getName());

  /**
   * Default per-tick budget: 8 windows = 120 blocks (about 40 minutes of mainnet at 20 s/block),
   * 120 decodes per tick. After a larger backlog (store seeded far behind, long outage) the caller
   * must repeat {@link #tick()} while the result is {@link State#MORE_PENDING}, under its own time
   * budget.
   */
  public static final int DEFAULT_MAX_WINDOWS_PER_TICK = 8;

  /** Read access to bean's settled (immutable) blocks by block number. */
  public interface SettledBlocks {
    /** The highest settled block number, empty when nothing is settled. */
    OptionalLong tipBlockNo();

    /** The settled block with this number, empty when the source does not hold it. */
    Optional<BlockSource> block(long blockNo) throws IOException;

    /** The production source: bean's {@link ImmutableDb}, decoded as {@link VolatileTxTail}. */
    static SettledBlocks of(ImmutableDb db) {
      return new SettledBlocks() {
        @Override
        public OptionalLong tipBlockNo() {
          return db.tipNumber();
        }

        @Override
        public Optional<BlockSource> block(long blockNo) {
          return db.atNumber(blockNo).map(VolatileTxTail::decodeBlockSource);
        }
      };
    }
  }

  /** How a tick ended. */
  public enum State {
    /** Every settled complete window is in the store. */
    CAUGHT_UP,
    /** The per-tick budget ran out first; call again. */
    MORE_PENDING,
    /** The next window cannot be built from the settled store; see {@link Result#reason()}. */
    BLOCKED
  }

  /**
   * @param appended windows appended as a range root
   * @param empty windows advanced over with no transaction
   * @param state how the tick ended
   * @param reason the operator message when {@code state == BLOCKED}, otherwise empty
   */
  public record Result(int appended, int empty, State state, Optional<String> reason) {}

  private final TxRangeRootStore store;
  private final SettledBlocks blocks;
  private final int maxWindowsPerTick;
  private final Consumer<String> warningSink;
  private String lastWarning;

  public SettledRangeAppender(TxRangeRootStore store, SettledBlocks blocks, int maxWindowsPerTick) {
    this(store, blocks, maxWindowsPerTick, msg -> LOG.log(System.Logger.Level.WARNING, msg));
  }

  SettledRangeAppender(
      TxRangeRootStore store,
      SettledBlocks blocks,
      int maxWindowsPerTick,
      Consumer<String> warningSink) {
    if (store == null || blocks == null || warningSink == null) {
      throw new IllegalArgumentException("store, blocks and warningSink must not be null");
    }
    if (maxWindowsPerTick < 1) {
      throw new IllegalArgumentException("maxWindowsPerTick must be >= 1: " + maxWindowsPerTick);
    }
    this.store = store;
    this.blocks = blocks;
    this.maxWindowsPerTick = maxWindowsPerTick;
    this.warningSink = warningSink;
  }

  /**
   * Append up to {@code maxWindowsPerTick} newly settled windows. A BLOCKED reason is logged at
   * WARNING once per distinct reason (a permanent wedge does not flood the log).
   *
   * @throws IOException if the store cannot persist; the store's checkpoint then still names the
   *     last committed window and the next call resumes there
   */
  public synchronized Result tick() throws IOException {
    int appended = 0;
    int empty = 0;
    final long len = TxRangeRootStore.BLOCK_RANGE_LENGTH;
    for (int done = 0; ; done++) {
      OptionalLong tip = blocks.tipBlockNo();
      long start = store.settledEnd();
      if (tip.isEmpty() || start + len - 1 > tip.getAsLong()) {
        lastWarning = null;
        return new Result(appended, empty, State.CAUGHT_UP, Optional.empty());
      }
      if (done == maxWindowsPerTick) {
        return new Result(appended, empty, State.MORE_PENDING, Optional.empty());
      }
      List<BlockSource> window = new ArrayList<>((int) len);
      for (long n = start; n < start + len; n++) {
        Optional<BlockSource> b;
        try {
          b = blocks.block(n);
        } catch (RuntimeException e) {
          // IllegalArgumentException: a pre-Conway block (the decoder is Conway/Dijkstra only), and
          // the backfill is the remedy. Anything else (a corrupt block, ImmutableDb's content
          // check, a read under an interrupt) is a storage fault; the backfill would not help.
          // Nothing is appended.
          String cause = e.getClass().getSimpleName() + ": " + e.getMessage();
          return blocked(
              appended,
              empty,
              e instanceof IllegalArgumentException
                  ? "block "
                      + n
                      + " cannot be decoded ("
                      + cause
                      + "); the settled store must hold Conway/Dijkstra blocks from settledEnd, so"
                      + " a store still at pre-Conway history needs the Mithril history backfill to"
                      + " hand over at a "
                      + len
                      + "-block boundary"
                  : "block "
                      + n
                      + " could not be read from the settled store (storage fault: "
                      + cause
                      + "); nothing was appended and the tick is retried");
        }
        if (b.isEmpty() || b.get().blockNo() != n) {
          return blocked(
              appended,
              empty,
              "the settled store does not hold block "
                  + n
                  + " of window ["
                  + start
                  + ","
                  + (start + len)
                  + "): it was pruned or starts later; the backfill must hand over at a"
                  + " "
                  + len
                  + "-block boundary at or after the store's first block");
        }
        window.add(b.get());
      }
      List<byte[]> leaves = VolatileTxTail.leavesFor(window);
      if (leaves.isEmpty()) {
        store.appendEmpty(start);
        empty++;
      } else {
        store.append(start, MithrilMmr.computeRoot(leaves));
        appended++;
      }
    }
  }

  private Result blocked(int appended, int empty, String reason) {
    if (!reason.equals(lastWarning)) {
      lastWarning = reason;
      warningSink.accept(
          "settled-range-appender: blocked at settledEnd=" + store.settledEnd() + ": " + reason);
    }
    return new Result(appended, empty, State.BLOCKED, Optional.of(reason));
  }
}
