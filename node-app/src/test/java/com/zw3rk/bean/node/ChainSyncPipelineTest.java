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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The pipelined-ChainSync window state machine ({@link ChainSyncPipeline}) — the pure core that
 * lets the multi-peer follow keep several {@code MsgRequestNext} in flight so a header backlog
 * drains in ~one RTT per window instead of one RTT per header (the producer's forge-on-stale-tip
 * root; see lode/plan/adoption-latency.md). Every correctness condition of the window is pinned
 * here, off the network, so the risky live-loop wiring only has to feed this machine.
 */
final class ChainSyncPipelineTest {

  private static final long UNKNOWN = Long.MIN_VALUE;

  // ── depth-1 is exactly the synchronous loop (the byte-identical default) ───────────────

  @Test
  void depthOneNeverKeepsMoreThanOneInFlight() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(1);
    pipe.observePeerTip(1000); // a big backlog ahead
    // First top-up sends exactly one; the window never grows past one in flight.
    assertEquals(1, pipe.topUp(0), "depth 1 issues a single request per round-trip");
    assertEquals(1, pipe.inFlight());
    // No reply yet ⇒ no free slot ⇒ nothing more to send.
    assertEquals(0, pipe.topUp(0), "no reply yet — window stays at one");
    pipe.onFinalReply();
    assertEquals(1, pipe.topUp(1), "one freed ⇒ send one");
    assertEquals(1, pipe.inFlight());
  }

  @Test
  void depthClampedToAtLeastOne() {
    // A misconfigured depth of 0 must not stall the follow (target is always ≥1).
    ChainSyncPipeline pipe = new ChainSyncPipeline(0);
    assertEquals(1, pipe.depth());
    assertEquals(1, pipe.topUp(UNKNOWN));
  }

  // ── the window fills to depth during catch-up (the whole point) ────────────────────────

  @Test
  void windowFillsToDepthDuringCatchUp() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(8);
    pipe.observePeerTip(100); // peer is 100 blocks ahead
    // A single top-up opens the whole window — eight requests in flight, not one.
    assertEquals(8, pipe.topUp(0), "the backlog opens the full window in one shot");
    assertEquals(8, pipe.inFlight());
  }

  @Test
  void neverExceedsDepth() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(4);
    pipe.observePeerTip(100);
    assertEquals(4, pipe.topUp(0));
    // Already full ⇒ subsequent top-ups add nothing while replies are outstanding.
    assertEquals(0, pipe.topUp(0));
    assertEquals(0, pipe.topUp(1));
    assertTrue(pipe.inFlight() <= pipe.depth(), "in-flight is bounded by depth");
  }

  @Test
  void cappedByPeerTipDistance() {
    // Depth is generous but only five blocks separate us from the peer's tip: never request past it
    // (a request past the tip would block on AwaitReply, wasting a window slot).
    ChainSyncPipeline pipe = new ChainSyncPipeline(16);
    pipe.observePeerTip(5);
    assertEquals(5, pipe.topUp(0), "cap the window at the peer-tip distance, not depth");
    assertEquals(5, pipe.inFlight());
  }

  @Test
  void unknownPeerTipStillFillsWindow() {
    // Before the first RollForward the peer tip is unknown; assume a backlog and fill the window so
    // the initial catch-up is pipelined from the first iteration.
    ChainSyncPipeline pipe = new ChainSyncPipeline(8);
    assertEquals(8, pipe.topUp(UNKNOWN), "unknown tip ⇒ assume backlog ⇒ fill the window");
  }

  // ── AwaitReply accounting — the #1 correctness risk ────────────────────────────────────

  @Test
  void awaitReplyKeepsItsRequestInFlight() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(8);
    pipe.observePeerTip(8);
    pipe.topUp(0); // fill to 8
    assertEquals(8, pipe.inFlight());
    // A request reached the tip: AwaitReply is intermediate — its final Roll* is still coming, so
    // it
    // must NOT free a window slot (freeing it would let us over-request and desynchronise the
    // count).
    pipe.onAwaitReply();
    assertEquals(8, pipe.inFlight(), "AwaitReply does not free an in-flight slot");
  }

  @Test
  void finalReplyFreesExactlyOneSlot() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(8);
    pipe.observePeerTip(100);
    pipe.topUp(0); // 8 in flight
    pipe.onFinalReply(); // one RollForward's final reply
    assertEquals(7, pipe.inFlight());
    assertEquals(1, pipe.topUp(1), "a freed slot is refilled (window stays full)");
    assertEquals(8, pipe.inFlight());
  }

  @Test
  void finalReplyNeverUnderflows() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(4);
    pipe.onFinalReply(); // no requests outstanding — must not go negative
    assertEquals(0, pipe.inFlight());
  }

  // ── at the tip: keep exactly one request in flight to await the next block ──────────────

  @Test
  void atTipKeepsExactlyOneInFlight() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(8);
    pipe.observePeerTip(50);
    // We are level with the peer (received == peerTip): only one request should await the next
    // block.
    assertEquals(1, pipe.topUp(50), "at the tip, one request awaits the next block");
    assertEquals(1, pipe.inFlight());
  }

  // ── the end-to-end latency property: pipelined drain is depth× fewer round-trips ───────

  @Test
  void pipelinedDrainUsesFewerRoundTripsThanSynchronous() {
    long tip = 40;
    int syncRounds = drainRoundTrips(1, tip);
    int pipeRounds = drainRoundTrips(8, tip);
    assertEquals(40, syncRounds, "synchronous: one round-trip per header");
    // Pipelined: the 40-header backlog is in flight 8-at-a-time, so it clears in far fewer serial
    // receive rounds. This is the recovery-lag cut that stops the producer forging on a stale tip.
    assertTrue(
        pipeRounds <= syncRounds / 4,
        "pipelined drain should need far fewer serial round-trips (got " + pipeRounds + ")");
  }

  /**
   * Simulate draining a {@code tip}-block backlog through the window and count the RTT-latency
   * rounds it takes. Each round tops the window up (issues the sends concurrently — one RTT) and
   * then the replies for every currently in-flight request stream back within that same RTT
   * (pipelined: the first costs a round-trip, the rest arrive back-to-back at wire speed). So with
   * depth 1 a round clears one header (synchronous, one RTT per header); with depth D a round
   * clears up to D, collapsing the drain to ~N/D rounds — the recovery-lag cut.
   */
  private static int drainRoundTrips(int depth, long tip) {
    ChainSyncPipeline pipe = new ChainSyncPipeline(depth);
    pipe.observePeerTip(tip);
    long received = 0;
    int rounds = 0;
    while (received < tip) {
      pipe.topUp(received);
      int batch = pipe.inFlight(); // every in-flight request's reply streams back this RTT
      for (int i = 0; i < batch && received < tip; i++) {
        pipe.onFinalReply();
        received++;
      }
      rounds++;
    }
    return rounds;
  }
}
