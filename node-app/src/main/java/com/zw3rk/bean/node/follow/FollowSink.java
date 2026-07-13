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
import java.util.OptionalLong;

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
   * As {@link #addBlock(ChainDb.Block)} but carrying a {@code via} provenance label (the ingest
   * path the block arrived by — e.g. {@code "pull"} / {@code "push"}) for TW-1 (#173) tip-diffusion
   * telemetry. The default ignores the label (a non-windowed sink emits no arrival line); {@code
   * WindowedChainReader} stamps it on the emitted {@code [tip-arrival]} line so the SW-2 producer
   * push and the pull-follow are distinguishable in the wavefront.
   */
  default boolean addBlock(ChainDb.Block block, String via) {
    return addBlock(block);
  }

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

  /**
   * RELAY-1: re-anchor the window at {@code block} as the sole new anchor — the EGRESS bounded-tip
   * re-anchor ({@link FollowPolicy#boundedTipReanchor}). When a resume sits too deep below the
   * producer tip, the egress jumps to the producer's leading tip; this installs that tip BLOCK
   * (with body) so the served window carries the chain <b>immediately</b> ({@code tip() != ORIGIN})
   * rather than sitting empty until the producer's next roll-forward — which stranded every parked
   * downstream peer and cascaded a fleet-wide {@code relayTipSlot=-1} wipe. Unlike {@link
   * #reanchorAhead} (the swarm laggard's advance-only, body-on-demand header install), this is the
   * sole-upstream authority's install: it carries a body and does not require the block to be
   * strictly ahead (a producer reorg may re-anchor at an equal/lower height on a different fork).
   *
   * <p>The default composes {@code rollbackTo(ORIGIN)} + {@code addBlock} — correct for a sink not
   * concurrently served; {@code WindowedChainReader} overrides it with an ATOMIC clear+install so a
   * concurrent serving thread never observes the window momentarily empty.
   */
  default boolean reanchorTo(ChainDb.Block block) {
    rollbackTo(Point.ORIGIN);
    return addBlock(block);
  }

  /** The current tip (origin / blockNo 0 when empty). */
  Tip tip();

  /** Number of headers currently held. */
  int headerCount();

  /**
   * The sink's header-window capacity (the header ring cap). A non-windowed / unbounded sink
   * returns {@link Integer#MAX_VALUE}. Sizes the resume ladder / deep-backfill and is the MAGNITUDE
   * threshold that tells a bounded-tip egress ORIGIN resume ({@link
   * FollowPolicy#boundedTipReanchor}) a from-genesis re-sync (tip a whole window-depth above an
   * empty window) from a shallow snapshot backfill; a CONCRETE resume uses {@link
   * N2nFollowEngine#EGRESS_REANCHOR_DEPTH} instead.
   */
  default int maxHeaders() {
    return Integer.MAX_VALUE;
  }

  /**
   * The block number of {@code point} if the sink can place it on its held chain — used by the
   * bounded-tip egress re-anchor ({@link FollowPolicy#boundedTipReanchor}) to measure how far the
   * <em>resolved resume point</em> sits below the producer's advertised tip (rather than the
   * egress's stale current tip, which masks a deep resume). {@link Point#ORIGIN} is block 0. Empty
   * when the point is not on the held chain (an evicted / unknown point, or a non-windowed sink) —
   * the guard then treats the resume as maximally deep and re-anchors, the fail-safe direction for
   * a diffusion egress.
   */
  default OptionalLong blockNoAt(Point point) {
    return point.isOrigin() ? OptionalLong.of(0L) : OptionalLong.empty();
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
