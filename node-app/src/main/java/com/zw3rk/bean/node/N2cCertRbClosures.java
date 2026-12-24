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

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.localchainsync.CertRbInline;
import com.zw3rk.bean.network.protocols.localchainsync.CertRbWithdrawn;
import com.zw3rk.bean.network.protocols.localchainsync.CertRbWithoutEbTxs;
import com.zw3rk.bean.network.protocols.localchainsync.ClientLeft;
import com.zw3rk.bean.network.protocols.localchainsync.LocalChainSyncServer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * The certified-EB source of the N2C LocalChainSync server (rc-2026w44 CertRB inlining): the
 * announcement from the CertRB's parent header in the {@link ChainDb}, the transactions from the
 * durable {@code eb-txs} store ({@link EbTxStore}), keyed by (announce slot, EB hash) as every
 * closure lookup is.
 *
 * <p><b>When a closure counts as missing.</b> Upstream adopts a CertRB only once it holds the
 * closure, and its N2C server serves only adopted blocks, so "not in the LeiosDB" there means "will
 * never be". bean stores the block first and folds it after ({@code
 * NodeFollower.persistFollowedBlock}, the reorg path, the forge's #169 announce buffer); a client
 * parked at the tip meets the CertRB while the fold may still be fetching its closure. So this
 * source answers "missing" only once the fold has finished that block ({@link CertRbFoldProgress}:
 * the closure was folded, which persisted it, or was conceded body-only). Until then it waits,
 * re-checking the store, for at most {@value #WAIT_PROPERTY} ms (default {@link
 * #DEFAULT_WAIT_MILLIS}, longer than the fold's own budget: 3 fetch rounds of up to 10 s plus the
 * 45 s stall). A block the fold finished before (history) answers at once. The wait happens while
 * the server has agency, so the client just sees a later reply. Waiting only for CertRBs, rather
 * than serving every block from the fold's tip, keeps every other block's serve unchanged.
 *
 * <p><b>The lowest stored block.</b> A snapshot boot opens the ChainDb on a bare anchor point (no
 * anchor header), and history retention prunes below its horizon. If the lowest stored block is a
 * CertRB, its parent's announcement is unknown here, as it is to the fold (which applies it
 * body-only, "no known announcing parent"). The answer is then {@code NO_ANNOUNCEMENT}, upstream's
 * reason for exactly that, for a client that reads from the very bottom of the stored chain.
 * Upstream does not meet this: its ImmutableDB holds the chain from genesis.
 *
 * <p>Read-only: unlike the fold's resolver it marks nothing certified and writes nothing. {@link
 * EbTxStore#get} runs on the store's own threads and the caller waits uninterruptibly; a storage
 * failure propagates (node-wide, WS81).
 */
final class N2cCertRbClosures {

  private static final System.Logger LOG = System.getLogger(N2cCertRbClosures.class.getName());

  /** The longest wait for the fold to finish a CertRB, in ms. */
  static final String WAIT_PROPERTY = "cardano.bean.n2c.certRbClosureWaitMillis";

  static final long DEFAULT_WAIT_MILLIS = 120_000L;

  /** How often a wait re-checks the store when the fold does not move. */
  private static final long RECHECK_NANOS = 250_000_000L;

  private N2cCertRbClosures() {}

  /**
   * {@link CertRbInline.ClosureSource#NONE} when there is no chain store or no EB store; with the
   * Dijkstra era on and no EB store, a WARNING says that every CertRB will end its client's
   * connection.
   */
  static CertRbInline.ClosureSource of(
      ChainDb chainDb,
      ChainReader reader,
      EbTxStore ebTxStore,
      CertRbFoldProgress progress,
      N2cCertRbStats stats) {
    return of(
        chainDb,
        reader,
        ebTxStore,
        progress,
        stats,
        Long.getLong(WAIT_PROPERTY, DEFAULT_WAIT_MILLIS));
  }

  /**
   * As above with the wait cap given. {@code reader} (may be null) is the chain the server serves:
   * a CertRB it no longer serves has left the chain; with no reader the ChainDb alone says so.
   */
  static CertRbInline.ClosureSource of(
      ChainDb chainDb,
      ChainReader reader,
      EbTxStore ebTxStore,
      CertRbFoldProgress progress,
      N2cCertRbStats stats,
      long waitMillis) {
    if (chainDb == null || ebTxStore == null) {
      // Only a Dijkstra-era process (a Leios prototype line, or the flagless released V12_0
      // follower) can ever serve a certifying block, so only it is warned: a stock Conway node
      // opens no eb-txs store and has nothing to warn about.
      if (chainDb != null
          && LocalChainSyncServer.inlineEnabled()
          && LeiosPrototype.active().atLeast(LeiosPrototype.W42)) {
        // L1: --leios with --leios-wire none opens no eb-txs store (StorageStage). bean then holds
        // no closure, so no CertRB can go out with its EB's transactions. Fail closed, as upstream
        // never sends one without them; the override is the operator's way back to as-stored.
        LOG.log(
            System.Logger.Level.WARNING,
            "n2c LocalChainSync: the Dijkstra era is on but this node keeps no EB transactions"
                + " (no eb-txs store, e.g. --leios-wire none). A local client that follows the"
                + " chain is disconnected at the first certifying block. Set -D"
                + LocalChainSyncServer.INLINE_PROPERTY
                + "=false to send such blocks as stored (without their EB's transactions).");
      }
      return CertRbInline.ClosureSource.NONE;
    }
    Function<byte[], Optional<EbFoldingBlockSink.Announced>> announcement =
        FoldSinkStage.parentAnnouncement(chainDb);
    long waitNanos = Math.max(0L, waitMillis) * 1_000_000L;
    return new CertRbInline.ClosureSource() {
      @Override
      public Optional<CertRbInline.Announcement> announcementOf(byte[] blockHash) {
        return announcement
            .apply(blockHash)
            .map(a -> new CertRbInline.Announcement(a.announceSlot(), a.ebHash()));
      }

      @Override
      public Optional<List<byte[]>> closure(long slot, byte[] ebHash, Point certRb) {
        return closure(slot, ebHash, certRb, () -> true);
      }

      @Override
      public Optional<List<byte[]>> closure(
          long slot, byte[] ebHash, Point certRb, BooleanSupplier clientPresent) {
        long start = System.nanoTime();
        try {
          return lookup(
              ebTxStore,
              progress,
              chainDb::contains,
              () -> served(chainDb, reader, certRb),
              clientPresent,
              slot,
              ebHash,
              certRb,
              start + waitNanos);
        } finally {
          stats.lookedUp(System.nanoTime() - start);
        }
      }
    };
  }

  /**
   * Whether {@code point} is still served: in the ChainDb, or the reader's #169 announce buffer.
   */
  private static boolean served(ChainDb chainDb, ChainReader reader, Point point) {
    return chainDb.contains(point.hash())
        || (reader != null && reader.peekBlock(point).isPresent());
  }

  /**
   * The closure once held; empty once the fold has finished the CertRB without it (the fold's last
   * block at or above the CertRB's slot and on the chain {@code onChain} accepts, or the CertRB at
   * or below the point the fold resumed at).
   *
   * @throws ClientLeft the client went while waiting (end quietly)
   * @throws CertRbWithdrawn the CertRB is no longer served (the responder answers again)
   * @throws CertRbWithoutEbTxs {@code INTERRUPTED}, or {@code TIMED_OUT} at the deadline
   */
  static Optional<List<byte[]>> lookup(
      EbTxStore store,
      CertRbFoldProgress progress,
      java.util.function.Predicate<byte[]> onChain,
      BooleanSupplier stillServed,
      BooleanSupplier clientPresent,
      long slot,
      byte[] ebHash,
      Point certRb,
      long deadlineNanos) {
    while (true) {
      // Read before the fold check: a fold that folded the closure persisted it first.
      boolean finished = progress.foldedThrough(certRb.slotNo(), onChain);
      if (store.contains(slot, ebHash)) {
        return store.get(slot, ebHash);
      }
      if (finished) {
        return Optional.empty(); // the fold is done with this block and the closure is not held
      }
      if (!clientPresent.getAsBoolean()) {
        throw new ClientLeft(); // nobody to answer, nothing to count
      }
      if (!stillServed.getAsBoolean()) {
        throw new CertRbWithdrawn(certRb); // e.g. the fold parked it and the follower dropped it
      }
      if (Thread.currentThread().isInterrupted()) {
        throw new CertRbWithoutEbTxs(
            certRb, CertRbWithoutEbTxs.Reason.INTERRUPTED, "the wait for the fold was interrupted");
      }
      long left = deadlineNanos - System.nanoTime();
      if (left <= 0) {
        throw new CertRbWithoutEbTxs(
            certRb,
            CertRbWithoutEbTxs.Reason.TIMED_OUT,
            "the fold did not finish this block within "
                + WAIT_PROPERTY
                + " ("
                + (progress.tracking() ? "a fold reports progress" : "no fold reports progress")
                + ")");
      }
      progress.awaitMove(Math.min(left, RECHECK_NANOS));
    }
  }
}
