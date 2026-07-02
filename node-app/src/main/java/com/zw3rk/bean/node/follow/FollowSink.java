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
package com.zw3rk.bean.node.follow;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.storage.ChainDb;
import java.util.List;

/**
 * The write target an {@link N2nFollowEngine} drives as it mirrors an upstream's chain — the small
 * ingest + resume surface the pipelined ChainSync&rarr;BlockFetch loop needs, independent of
 * <b>where</b> the blocks land. The relay's {@code WindowedChainReader} implements it verbatim (an
 * in-RAM window); a future node adapter implements it over {@code ChainDb} + the ledger (the
 * owner-gated W2.3 {@code NodeFollower} migration). Pinning the engine to this seam is what lets
 * the same loop serve both without forking the AwaitReply-pipelining accounting, the #32 hot/cold
 * body split, the resume ladder, and the shared-window no-intersection policy.
 *
 * <p>Implementations are written from a single follow thread per upstream but observed by serving
 * threads, so they are expected to be internally synchronized (as {@code WindowedChainReader} is).
 */
public interface FollowSink {

  /** Append a full block (body present); returns false if it does not link the current tip. */
  boolean addBlock(ChainDb.Block block);

  /**
   * Append a header-only entry (the #32 cold tail — the body is pulled on demand); returns false if
   * it does not link the current tip.
   */
  boolean addHeader(long blockNo, long slotNo, byte[] hash, byte[] prevHash, byte[] header);

  /** Roll back to {@code point} ({@link Point#ORIGIN} clears); false if the target is not held. */
  boolean rollbackTo(Point point);

  /** The current tip (origin / blockNo 0 when empty). */
  Tip tip();

  /** Number of headers currently held. */
  int headerCount();

  /**
   * Claim the one allowed destructive ORIGIN re-anchor for ingress deep-backfill. Sinks that do not
   * need cross-session state can keep the default.
   */
  default boolean claimDeepBackfill() {
    return true;
  }

  /** Release a previously claimed deep-backfill attempt when the upstream refused ORIGIN. */
  default void releaseDeepBackfillClaim() {}

  /** Recent resume points — tip + exponential-offset ancestors — offered on a findIntersect. */
  List<Point> recentCheckpoints(int max);
}
