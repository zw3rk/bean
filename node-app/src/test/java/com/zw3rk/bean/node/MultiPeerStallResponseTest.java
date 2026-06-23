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

import com.zw3rk.bean.node.MultiPeerFollower.StallResponse;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * #136: the pure stall-response decision behind the #69 watchdog tick — given our tip's block
 * number, every connected peer's candidate-tip block number, and how many consecutive watchdog
 * fires the current frozen tip has survived, decide whether a watched 150 s stall should reconnect
 * (a peer is genuinely ahead → a real fetch-stall) preserve the diffusion duplexes (a quiet stall,
 * first window), or — the key safety property — ESCALATE to a reconnect once a quiet stall persists
 * (so a no-fresh-peers freeze can never wedge the node, the d650e668 regression). The threaded
 * watchdog loop is exercised by the owner-gated live soak; this nails the decision down.
 */
final class MultiPeerStallResponseTest {

  // STALL_PRESERVE_QUIET_WINDOWS == 1: window 1 preserves, window 2+ escalates.
  private static final int FIRST_WINDOW = 1;
  private static final int SECOND_WINDOW = 2;

  @Test
  void aPeerAheadIsARealFetchStallAndReconnects() {
    // One peer reports a candidate tip beyond our chain → blocks we should be fetching but are
    // stuck
    // on. Reconnecting re-anchors the read — regardless of how long the stall has run.
    assertEquals(
        StallResponse.RECONNECT_PEER_AHEAD,
        MultiPeerFollower.stallResponse(100, List.of(101L), FIRST_WINDOW));
  }

  @Test
  void oneAheadAmongManyCaughtUpStillReconnectsAsPeerAhead() {
    assertEquals(
        StallResponse.RECONNECT_PEER_AHEAD,
        MultiPeerFollower.stallResponse(100, List.of(100L, 100L, 105L, 99L), FIRST_WINDOW));
  }

  @Test
  void firstQuietWindowPreservesDiffusion() {
    // The common stall (see chainsync-stall-rca.md): the tip is frozen yet no peer is ahead of us.
    // On the first window we hold the diffusion duplexes rather than churn — a transient quiet
    // stall
    // recovers via a fresh peer (live: <100 s) without tearing diffusion down.
    assertEquals(
        StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(100, List.of(100L, 100L, 99L), FIRST_WINDOW));
  }

  @Test
  void persistentQuietStallEscalatesToReconnect() {
    // The d650e668 wedge: a quiet stall that PERSISTS past the preserve window with no fresh peers.
    // Preserving forever wedged the node (stuck >30 min); the second window must escalate to a
    // blunt reconnect — the never-wedge fallback.
    assertEquals(
        StallResponse.RECONNECT_ESCALATED,
        MultiPeerFollower.stallResponse(100, List.of(100L, 100L, 99L), SECOND_WINDOW));
  }

  @Test
  void peersBehindUsPreserveOnTheFirstWindow() {
    assertEquals(
        StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(100, List.of(50L, 99L), FIRST_WINDOW));
  }

  @Test
  void noConnectedPeersPreservesThenEscalates() {
    // Nothing to fetch — preserve the first window, but still escalate if it persists (a reconnect
    // re-dials; never hold forever).
    assertEquals(
        StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(100, List.of(), FIRST_WINDOW));
    assertEquals(
        StallResponse.RECONNECT_ESCALATED,
        MultiPeerFollower.stallResponse(100, List.of(), SECOND_WINDOW));
  }
}
