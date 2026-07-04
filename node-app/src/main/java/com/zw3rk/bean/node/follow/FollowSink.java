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

  /**
   * Fix S (swarm re-anchor-to-leading-tip): append a header as the new tip <b>even when it does not
   * link the current tip</b> — it is a block STRICTLY AHEAD (a higher {@code blockNo}) served by a
   * trusted swarm sibling that a laggard follower has drifted below. Implementations must keep the
   * advertised window contiguous; for a jump across a gap this means dropping stale retained tail
   * entries below the new anchor so old downstream cursors re-intersect instead of being stranded.
   * The window is never left empty — this can therefore never feed the #33 {@code relayTipSlot=-1}
   * cascade, and it never rewrites or adopts a lower / already-held block (#52). Returns {@code
   * false} when {@code blockNo} is not strictly greater than the current tip (so an equal/behind
   * sibling can never drive it).
   *
   * <p>The default is a no-op that re-anchors nothing: only a shared-window swarm follower is ever
   * a laggard, and the engine calls this solely on that path.
   */
  default boolean reanchorAhead(
      long blockNo, long slotNo, byte[] hash, byte[] prevHash, byte[] header) {
    return false;
  }

  /** The current tip (origin / blockNo 0 when empty). */
  Tip tip();

  /** Number of headers currently held. */
  int headerCount();

  /**
   * The sink's header-window capacity — the depth beyond which a bounded-tip egress re-anchor
   * ({@link FollowPolicy#boundedTipReanchor}) jumps to the producer's leading tip rather than
   * following forward from a deeper point. A non-windowed / unbounded sink returns {@link
   * Integer#MAX_VALUE}, so the bounded-tip guard is inert for it.
   */
  default int maxHeaders() {
    return Integer.MAX_VALUE;
  }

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
