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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Regression for PERF-1: the single-peer {@link NodeFollower} (the documented relay-only fallback)
 * must fetch a block the instant its header reaches the peer's advertised tip — <b>not</b> defer
 * the fetch to the next chain-sync reply. Deferring cost a full extra RTT (50-250 ms to a fly
 * anycast) on every block adopted at the live edge, because {@code flushBatch} otherwise fired only
 * on a full 32-block run, on {@code AwaitReply}, or on an unparsed header.
 *
 * <p>{@link NodeFollower#shouldFlushAfterRollForward} is the decision seam the RollForward path
 * consults: flush when the run is full OR the header has caught up to the peer's tip
 * ({@code headerSlot >= peerTipSlot}), mirroring {@code MultiPeerFollower}'s reachedPeerTip flush.
 *
 * <p>RED against the pre-fix predicate {@code bufferedCount >= FETCH_BATCH_BLOCKS} alone (a lone
 * tip block, run size 1, would NOT flush and waits for the next AwaitReply); GREEN once the tip
 * clause is added.
 */
final class Regression_perf1_follow_flushes_at_tip {

  private static final long TIP_SLOT = 1_000_000L;

  @Test
  void aLoneTipBlockFlushesImmediately() {
    // One buffered header (a single block at the tip), well below the 32-block batch cap, whose slot
    // equals the peer's advertised tip slot: it must flush NOW, not wait for the following reply.
    assertTrue(
        NodeFollower.shouldFlushAfterRollForward(1, TIP_SLOT, TIP_SLOT),
        "a lone header AT the peer tip must flush immediately (no extra-RTT wait)");
  }

  @Test
  void aHeaderPastTheAdvertisedTipFlushesImmediately() {
    // A header whose slot is beyond the last-advertised tip (the peer moved ahead) is at/past the
    // live edge — flush at once rather than buffer it for a batch that will never fill at the tip.
    assertTrue(
        NodeFollower.shouldFlushAfterRollForward(1, TIP_SLOT + 5, TIP_SLOT),
        "a header at/after the advertised tip flushes immediately");
  }

  @Test
  void aPreTipHeaderDoesNotFlushUntilTheRunFills() {
    // During bulk catch-up (header slot well below the peer tip, run not yet full) we keep buffering
    // so blocks are still batch-fetched in one range request — the throughput lever is preserved.
    assertFalse(
        NodeFollower.shouldFlushAfterRollForward(1, TIP_SLOT - 500_000, TIP_SLOT),
        "a pre-tip header keeps buffering (batched catch-up, not a premature per-block fetch)");
    assertFalse(
        NodeFollower.shouldFlushAfterRollForward(31, TIP_SLOT - 1, TIP_SLOT),
        "a not-yet-full pre-tip run keeps buffering");
  }

  @Test
  void aFullRunFlushesEvenBelowTheTip() {
    // The bulk-catch-up cap still fires: a full 32-block run is fetched in one range request even
    // far below the tip, exactly as before PERF-1 (the tip clause only ADDS an earlier flush).
    assertTrue(
        NodeFollower.shouldFlushAfterRollForward(32, TIP_SLOT - 500_000, TIP_SLOT),
        "a full run flushes on the throughput cap, tip or not");
  }
}
