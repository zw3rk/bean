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
 * number and every connected peer's candidate-tip block number, decide whether a watched 150 s
 * stall warrants the blunt {@code forceReconnectAll} (a peer is genuinely ahead → a real
 * fetch-stall) or should preserve the diffusion duplexes (every peer caught up to us → a quiet
 * network / poor peer set, where reconnecting only churns and tears down diffusion). The threaded
 * watchdog loop is exercised by the owner-gated live soak; this nails the decision down.
 */
final class MultiPeerStallResponseTest {

  @Test
  void aPeerAheadIsARealFetchStallAndReconnects() {
    // One peer reports a candidate tip beyond our chain → blocks we should be fetching but are
    // stuck
    // on. Reconnecting re-anchors the read; this is the case forceReconnectAll exists for.
    assertEquals(StallResponse.RECONNECT, MultiPeerFollower.stallResponse(100, List.of(101L)));
  }

  @Test
  void oneAheadAmongManyCaughtUpStillReconnects() {
    assertEquals(
        StallResponse.RECONNECT,
        MultiPeerFollower.stallResponse(100, List.of(100L, 100L, 105L, 99L)));
  }

  @Test
  void everyPeerCaughtUpToUsPreservesDiffusion() {
    // The common stall (see chainsync-stall-rca.md): the tip is frozen yet no peer is ahead of us.
    // A blanket reconnect gets nothing new and would tear down the outbound diffusion duplexes → a
    // forge right after lands 0-pull. Preserve them and await fresh peers instead.
    assertEquals(
        StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(100, List.of(100L, 100L, 99L)));
  }

  @Test
  void peersBehindUsNeverTriggerAReconnect() {
    assertEquals(
        StallResponse.PRESERVE_DIFFUSION, MultiPeerFollower.stallResponse(100, List.of(50L, 99L)));
  }

  @Test
  void noConnectedPeersPreservesDiffusion() {
    // Nothing to reconnect to and nothing to fetch — never churn the (empty) working set.
    assertEquals(StallResponse.PRESERVE_DIFFUSION, MultiPeerFollower.stallResponse(100, List.of()));
  }
}
