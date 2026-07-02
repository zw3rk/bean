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
 */
public record FollowPolicy(int hotWindowBlocks, boolean sharedWindow, int deepBackfillMinHeaders) {

  /** Ingress / sole-upstream follow: every body fetched, clear-and-re-anchor on no-intersect. */
  public static FollowPolicy ingress() {
    return ingress(0);
  }

  /** Ingress follow with optional one-shot deep backfill for an under-filled window. */
  public static FollowPolicy ingress(int deepBackfillMinHeaders) {
    return new FollowPolicy(Integer.MAX_VALUE, false, deepBackfillMinHeaders);
  }

  /** A swarm follower: hot-window body split + the shared-window no-intersection policy. */
  public static FollowPolicy swarm(int hotWindowBlocks) {
    return new FollowPolicy(hotWindowBlocks, true, 0);
  }
}
