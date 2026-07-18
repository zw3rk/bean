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

/**
 * The per-follow variation knobs an {@link N2nFollowEngine} reads. Exactly two axes vary across the
 * relay follow paths today; the pipeline tuning (depth, batch, retries, ladder) is invariant and
 * lives on the engine as constants.
 *
 * @param hotWindowBlocks blocks this-many-or-fewer behind the upstream tip are fetched in FULL
 *     (body held + re-served); older ones are appended header-only (#32). {@link Integer#MAX_VALUE}
 *     &rArr; fetch every block's body (the ingress / sole-upstream behaviour, since {@code tip -
 *     blockNo} can never reach {@code MAX_VALUE}).
 * @param sharedWindow {@code true} for a SWARM follower writing into a window other writers also
 *     fill: a no-intersection upstream that is empty or behind is SKIPPED (never wipe a co-written
 *     window), but an AHEAD upstream still re-anchors to catch up. {@code false} (the ingress /
 *     sole-upstream follow) always clears + re-anchors on no-intersection.
 * @param deepBackfillMinHeaders when {@code > 0} (ingress only), and fewer than this many headers
 *     are held as the follow starts, the engine may force a one-shot ORIGIN re-anchor against an
 *     archival upstream so its relay-backfill reader serves the recent suffix instead of growing
 *     forward-only from a shallow near-tip anchor. {@code 0} means disabled.
 * @param boundedTipReanchor when {@code true} (the producer-dial-in EGRESS path), the engine
 *     re-anchors to the producer's <b>leading tip</b> whenever the resolved intersection's own
 *     chain depth sits more than {@link N2nFollowEngine#EGRESS_REANCHOR_DEPTH} below the producer's
 *     advertised tip — instead of following forward from that deep point. Against a from-genesis
 *     producer (whose ORIGIN-successor is block 0) the plain resume would re-sync the whole chain;
 *     and a within-window but deep resume (a reorg / re-serve that drops the near-tip checkpoints)
 *     would re-pull hundreds+ of blocks — so under reconnect churn a non-archival relay egress
 *     never reaches the tip and every forged block orphans ({@code relay_n_pulls=0}). Measured from
 *     the resume point's block number (not the egress's stale current tip, which masks a deep
 *     resume), so the egress stays pinned near the tip on every reconnect (#138). In steady state
 *     (resume within {@code EGRESS_REANCHOR_DEPTH} of the tip) the guard is inert, keeping the
 *     served tail. Egress-only (implies {@code sharedWindow=false}); a swarm follower uses the
 *     extend-only {@code reanchorAhead} path.
 */
public record FollowPolicy(
    int hotWindowBlocks,
    boolean sharedWindow,
    int deepBackfillMinHeaders,
    boolean boundedTipReanchor) {

  /** Ingress / sole-upstream follow: every body fetched, clear-and-re-anchor on no-intersect. */
  public static FollowPolicy ingress() {
    return ingress(0);
  }

  /** Ingress follow with optional one-shot deep backfill for an under-filled window. */
  public static FollowPolicy ingress(int deepBackfillMinHeaders) {
    return new FollowPolicy(Integer.MAX_VALUE, false, deepBackfillMinHeaders, false);
  }

  /** A swarm follower: hot-window body split + the shared-window no-intersection policy. */
  public static FollowPolicy swarm(int hotWindowBlocks) {
    return new FollowPolicy(hotWindowBlocks, true, 0, false);
  }

  /**
   * Producer-dial-in EGRESS follow (topology-(i), {@code :400x}): fetch every body (sole upstream),
   * and RE-ANCHOR to the producer's <b>leading tip</b> on reconnect rather than following deep
   * history / genesis — the win-rate path, whose one job is diffusing the producer's CURRENT forged
   * block. Deep backfill is OFF: a from-genesis producer's ORIGIN-successor is block 0, so a
   * backfill would re-sync the whole chain (the observed {@code :4003} genesis re-sync loop).
   */
  public static FollowPolicy egress() {
    return new FollowPolicy(Integer.MAX_VALUE, false, 0, true);
  }

  /**
   * Relay-side NETWORK follow (2026-07-17 freshness): follow a public node (the bootstrap) to keep
   * the served window fresh between the producer's forge-triggered block-pushes. It combines both
   * needs: {@code sharedWindow=true} so it co-writes the window with the egress block-push (SKIPs
   * on IntersectNotFound, yields rollback authority to the producer feed — never a second sole
   * authority fighting it), AND {@code boundedTipReanchor=true} so it RE-ANCHORS to the canonical
   * leading tip instead of following deep history from genesis (a crypto-free relay cannot window
   * pre-Conway era headers — the "Alonzo/Byron" failure the swarm policy hit on an empty window).
   * Deep backfill is OFF for the same reason. Hot-window body split like {@link #swarm}.
   */
  public static FollowPolicy networkFollow(int hotWindowBlocks) {
    return new FollowPolicy(hotWindowBlocks, true, 0, true);
  }
}
