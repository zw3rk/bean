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

import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * A-MED-07 (2026-08-17 pre-publication catalogue) — the single-peer 12 s stall watchdog raced the
 * un-byte-bounded 32-block batch fetch.
 *
 * <p>The {@code --target} follow buffers up to {@code FETCH_BATCH_BLOCKS = 32} headers and fetches
 * their bodies in ONE BlockFetch range. The batch was capped by COUNT only, while the multi-peer path
 * has been byte-capped since #184b. On a slow link 32 heavy (Leios) blocks take longer than the 12 s
 * window, and the watchdog is armed whenever the peer is ahead — i.e. throughout catch-up — so it
 * force-closed the mux MID-FETCH on every connection: the tip never advanced, the same batch was
 * re-fetched from scratch each time (up to 3 full-range refetches per freeze window), and the follow
 * made zero progress forever until the operator overrode {@code
 * -Dcardano.bean.follow.stall.millis}.
 *
 * <p>Two fixes, both pinned here: the buffered run is bounded by <b>charged body bytes</b> (an
 * under-declaring Leios header is charged a nominal, the #184b lesson), and the watchdog treats a body
 * fetch that is inside its own — much larger — budget as PROGRESS rather than as the keepalive-masked
 * ChainSync freeze it exists to break. A fetch past that budget is still broken, well inside the 135 s
 * mux backstop.
 */
final class Regression_amed07_single_peer_stall_watchdog_races_the_batch_fetch {

  private static final long TIP_SLOT = 1_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BlockHeader header(long bodySize) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        10,
        100,
        filled(32, 0x11),
        filled(28, 0xA1),
        filled(64, 0x20),
        bodySize,
        filled(32, 0x44),
        0L,
        9L,
        0L,
        new byte[] {0x01});
  }

  // ------------------------------------------------------------------ the byte bound on the batch

  @Test
  void aHeavyRunFlushesOnTheByteCapWellBeforeThe32BlockCountCap() {
    // 16 blocks × 1 MiB of declared body = 16 MiB: twice the byte cap. Under the count-only cap this
    // kept buffering to 32 blocks (~32 MiB in one all-or-nothing fetch) — which cannot complete inside
    // the 12 s stall window on a slow link, so the watchdog closed the mux mid-fetch, forever.
    assertTrue(
        NodeFollower.shouldFlushAfterRollForward(
            16, 16L * 1024 * 1024, TIP_SLOT - 500_000, TIP_SLOT),
        "a heavy run must flush on the byte cap, long before the 32-block count cap");
    assertFalse(
        NodeFollower.shouldFlushAfterRollForward(16, 1024L, TIP_SLOT - 500_000, TIP_SLOT),
        "a LIGHT 16-block run keeps buffering — the throughput lever is preserved");
  }

  @Test
  void anUnderDeclaringLeiosHeaderIsChargedANominalSoTheCapIsNotInert() {
    // A Leios ranking-block header declares block_body_size ≈ 0 (its txs live in Endorser Blocks)
    // while the fetched payload is large — a purely declared-byte cap would be INERT on exactly the
    // network whose blocks are heavy (the live #184b follow-up finding).
    assertTrue(
        NodeFollower.chargedBodyBytes(header(0)) > 0,
        "an under-declaring header must not be charged zero");
    long charged = NodeFollower.chargedBodyBytes(header(0));
    long blocksToCap = NodeFollower.MAX_FETCH_BATCH_BYTES / charged;
    assertTrue(
        blocksToCap < 32,
        "…so an all-under-declaring run is bounded to a fetchable COUNT ("
            + blocksToCap
            + ") below the 32-block cap");
    assertTrue(
        NodeFollower.shouldFlushAfterRollForward(
            (int) blocksToCap, blocksToCap * charged, TIP_SLOT - 500_000, TIP_SLOT),
        "the nominal charge makes the run flush");
    // A header that declares a real size is charged that size (the small-block fast path unchanged).
    assertTrue(
        NodeFollower.chargedBodyBytes(header(2048)) == 2048,
        "a declared size is charged as-is — Conway small blocks keep the count-capped path");
  }

  @Test
  void theExistingFlushTriggersStillHold() {
    // The pre-existing decisions must be untouched: a full run flushes, a tip-reaching header flushes
    // immediately (PERF-1), and a light pre-tip run keeps buffering.
    assertTrue(NodeFollower.shouldFlushAfterRollForward(32, 0L, TIP_SLOT - 500_000, TIP_SLOT));
    assertTrue(NodeFollower.shouldFlushAfterRollForward(1, 0L, TIP_SLOT, TIP_SLOT));
    assertFalse(NodeFollower.shouldFlushAfterRollForward(1, 0L, TIP_SLOT - 500_000, TIP_SLOT));
  }

  // ------------------------------------------------------- the watchdog does not race a live fetch

  @Test
  void aBatchFetchInsideItsBudgetCountsAsProgressNotAsAStall() {
    long budget = 60_000;
    long fetchStarted = 10_000;
    // 20 s into a batch fetch: longer than the 12 s tip-freeze window, but the fetch is transferring —
    // the watchdog must NOT be armed (before the fix it force-closed the mux mid-fetch here).
    assertTrue(
        NodeFollower.fetchProgressing(fetchStarted, fetchStarted + 20_000, budget),
        "a fetch inside its budget is progress, not a ChainSync freeze");
    assertTrue(
        NodeFollower.fetchProgressing(fetchStarted, fetchStarted + budget, budget),
        "…up to and including the budget");
  }

  @Test
  void aHungFetchPastItsBudgetIsStillBrokenAndNoFetchIsNeverCredited() {
    long budget = 60_000;
    long fetchStarted = 10_000;
    assertFalse(
        NodeFollower.fetchProgressing(fetchStarted, fetchStarted + budget + 1, budget),
        "a fetch past its budget stops being credited — a genuinely hung BlockFetch is still broken");
    assertFalse(
        NodeFollower.fetchProgressing(0L, 999_999L, budget),
        "no fetch in flight ⇒ never credited: the 12 s ChainSync-freeze detector stays fully armed"
            + " (the #124 producer requirement)");
  }

  @Test
  void theFetchBudgetSitsBetweenTheStallWindowAndTheMuxBackstop() {
    // The fix only holds if the fetch budget is (a) far above the 12 s window it defers, and (b) below
    // the 135 s socket backstop, so bean — not the socket — breaks a hung fetch.
    long stallWindow = Long.getLong("cardano.bean.follow.stall.millis", 12_000L);
    long fetchBudget = Long.getLong("cardano.bean.follow.fetch.stall.millis", 60_000L);
    assertTrue(fetchBudget > stallWindow, "the fetch budget must exceed the tip-freeze window");
    assertTrue(
        fetchBudget < com.zw3rk.bean.network.mux.Mux.DEFAULT_READ_TIMEOUT_MILLIS,
        "…and stay under the mux read backstop");
  }
}
