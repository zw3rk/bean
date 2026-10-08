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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.network.protocols.Point;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * The store seam the parallel {@link FromGenesisSync} pipeline drives: it validates + persists each
 * in-chain-order batch of era-tagged blocks the fetch workers deliver, and reports where to resume
 * the header stream. Extracting it lets the <b>same</b> proven fetch/reorder/peer-scoring/hedge
 * machinery build different targets:
 *
 * <ul>
 *   <li>{@link ChainStore} — the from-genesis {@code ImmutableDb} builder (coin-only validating
 *       fold), the original and default target;
 *   <li>a snapshot-residue store that advances a <b>live</b> node's ChainDb + LSM UTxO + Praos
 *       nonce over the settled span {@code [S, T−k]} (TURBO catch-up,
 *       lode/plan/turbo-snapshot-residue.md).
 * </ul>
 *
 * <p>Contract: {@link #applyAndStore} receives blocks <b>in chain order</b>, one contiguous
 * settled-history batch at a time, and must apply them in that order (the ledger fold is
 * sequential; a batch's witnesses may be verified in one parallel pass first). It is driven from a
 * single store thread — implementations need not be thread-safe.
 */
public interface SyncStore {

  /**
   * The ChainSync intersect point to (re)start the header stream from — the store's current tip so
   * the stream yields only new blocks — or empty to start at {@link Point#ORIGIN} (a fresh store).
   */
  Optional<Point> resumePoint();

  /** Validate a contiguous chain-order batch of era-tagged blocks and persist them. */
  void applyAndStore(List<byte[]> eraTaggedBlocks);

  /** Blocks stored this run (and over the store's lifetime). */
  long storedBlocks();

  /**
   * A-HIGH-08: the <b>network</b> block height of the store's current (durable) tip, or empty when
   * the store cannot answer it — an empty store, or one whose block numbering is its own rather
   * than the network's.
   *
   * <p>Load-bearing for a <b>restart-resume</b>: {@link #storedBlocks()} counts only THIS run, so a
   * caller that budgets a pass as {@code anchorHeight + storedBlocks()} computes the anchor itself
   * on a resume (0 stored so far) while {@link #resumePoint()} already resumes the header stream at
   * the stored tip — over-running the requested boundary by exactly the blocks a previous run
   * stored (see {@link TurboResidueCatchUp#storeHeight}).
   */
  default java.util.OptionalLong storedTipBlockNo() {
    return java.util.OptionalLong.empty();
  }

  /**
   * The highest block number the store may store in this pass: {@code quorum tip − k}, the settled
   * boundary the engine authenticated by block number (not by a count). A store that enforces it
   * stores no block above it. The default imposes none.
   */
  default void settledBoundary(long blockNo) {}

  /**
   * The block height of the snapshot point as the engine learned it from its peers. A store that
   * checks it compares it with the block number of the first block it validates. The default does
   * nothing.
   */
  default void snapshotHeight(long blockNo) {}

  /**
   * Blocks whose {@code prev_hash} did not link to the previously stored block (0 on a clean run).
   */
  long chainLinkViolations();

  /** Blocks that carried an invalid vkey witness (0 for a valid chain). */
  long witnessViolations();

  /** Blocks whose header the stage's validator refused (0 for a store with no header check). */
  default long headerRefusals() {
    return 0;
  }

  /** Blocks whose body check refused them (0 for a store with no body check). */
  default long bodyRefusals() {
    return 0;
  }

  /** Blocks the ledger judge refused (0 for a store with no ledger judge). */
  default long ledgerRefusals() {
    return 0;
  }

  /**
   * Register a sink for the pool-registration relays ({@code host:port}) the validating fold sees —
   * the from-genesis ledger-peer source (the chain's own registered relays feed the fetch pool). A
   * store with no ledger fold (or that does not want the harvest) may leave this a no-op.
   */
  default void onPoolRelays(Consumer<List<String>> sink) {
    // no-op by default: a store without a validating ledger fold surfaces no relays.
  }
}
