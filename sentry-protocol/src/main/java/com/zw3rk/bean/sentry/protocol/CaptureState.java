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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The small, bounded per-sensor capture state shared across all of a sensor's peer connections: a
 * seenpool of transaction ids and one of block hashes, so the {@code new-local}/{@code first-peer}
 * policies fetch each body once across peers; plus the best (highest {@link Tip#blockNo}) chain tip
 * observed across every followed peer, so the sentry can advertise a real network-liveness tip over
 * ChainSync instead of a hardcoded {@code Tip(ORIGIN, 0)} (see {@link BestSeenTipReader}). This is
 * the <em>entire</em> mutable state a lightweight sentry keeps — no chain, no UTxO, no mempool.
 *
 * @param seenTx the transaction-id seenpool
 * @param seenBlocks the block-hash seenpool
 * @param bestTip the monotone best-seen-tip holder — mutate only via {@link #observeTip}, read via
 *     {@link #bestSeenTip()}. A single {@link AtomicReference}, CAS'd from many concurrent follower
 *     virtual threads (one per followed peer) — the smallest possible mutable surface for state
 *     that is inherently a running max over a concurrent stream.
 */
public record CaptureState(SeenCache seenTx, SeenCache seenBlocks, AtomicReference<Tip> bestTip) {

  /** Create caches bounded to the given sizes (ids age out under a sustained flood). */
  public static CaptureState create(int maxTxIds, int maxBlockHashes) {
    return new CaptureState(
        new SeenCache(maxTxIds),
        new SeenCache(maxBlockHashes),
        new AtomicReference<>(new Tip(Point.ORIGIN, 0)));
  }

  /** A default-sized state: 1,000,000 txids, 4,096 block hashes. */
  public static CaptureState createDefault() {
    return create(1_000_000, 4_096);
  }

  /**
   * The best (highest {@link Tip#blockNo}) tip observed so far, across every peer this sentry has
   * ever followed. {@code Tip(ORIGIN, 0)} until the first header is observed.
   */
  public Tip bestSeenTip() {
    return bestTip.get();
  }

  /**
   * Observe a candidate tip derived from a followed peer's header stream (see {@link
   * CaptureFollow}): adopts it as the new best-seen tip ONLY if its {@link Tip#blockNo} is strictly
   * greater than the current best — monotone, and never lowered by a peer rollback or a shorter
   * fork from a different peer. A sentry follows many peers/branches concurrently with no
   * chain-selection rule of its own, so "highest blockNo ever seen" is the honest network-liveness
   * proxy; anything less than strictly-monotone would let a stale/short peer regress the advertised
   * tip.
   */
  public void observeTip(Tip candidate) {
    bestTip.updateAndGet(current -> candidate.blockNo() > current.blockNo() ? candidate : current);
  }
}
