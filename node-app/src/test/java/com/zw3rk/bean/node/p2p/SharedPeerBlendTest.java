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
package com.zw3rk.bean.node.p2p;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * #131: the pure blend that mixes a bounded sample of PeerSharing-discovered (unregistered) peers
 * into the ledger-peer follow set, so the producer can find hidden relays that --ledger-peers (which
 * only sees on-chain-registered relays) cannot. The scoreboard (StickyPeers + PeerHealth) then
 * curates the wider set down to the fastest; #130 bans any wrong-network ones. This unit pins the
 * mix policy: reserve up to {@code maxShared} audition slots for discovered peers, fill the rest with
 * ledger peers, never exceed {@code target}, dedup, and never starve (fall back to discovered when
 * ledger is short).
 */
final class SharedPeerBlendTest {

  @Test
  void reservesAuditionSlotsForDiscoveredThenFillsWithLedger() {
    List<String> out =
        SharedPeerBlend.blend(
            List.of("a:1", "b:1", "c:1", "d:1", "e:1"), List.of("x:1", "y:1", "z:1"), 5, 2);
    assertEquals(5, out.size());
    // up to maxShared=2 discovered are auditioned…
    assertTrue(out.contains("x:1") && out.contains("y:1"), "two discovered peers auditioned");
    assertEquals(2, out.stream().filter(p -> p.startsWith("x") || p.startsWith("y") || p.startsWith("z")).count(),
        "exactly maxShared discovered when ledger can fill the rest");
    // …and the rest are ledger peers
    assertEquals(3, out.stream().filter(p -> "abcde".contains(p.substring(0, 1))).count());
  }

  @Test
  void noDiscoveredYet_isJustLedgerUpToTarget() {
    List<String> out = SharedPeerBlend.blend(List.of("a:1", "b:1", "c:1"), List.of(), 5, 2);
    assertEquals(List.of("a:1", "b:1", "c:1"), out);
  }

  @Test
  void dedupsAcrossSources() {
    List<String> out =
        SharedPeerBlend.blend(List.of("a:1", "b:1"), List.of("a:1", "x:1"), 4, 2);
    assertEquals(out.size(), out.stream().distinct().count(), "no duplicates");
    assertTrue(out.contains("x:1"), "the genuinely-new discovered peer is included");
  }

  @Test
  void ledgerShort_doesNotStarve_fillsFromDiscovered() {
    // ledger has only 1 peer but target is 4 — discovered must fill beyond maxShared rather than
    // leave the follow set starved.
    List<String> out =
        SharedPeerBlend.blend(List.of("a:1"), List.of("x:1", "y:1", "z:1", "w:1"), 4, 2);
    assertEquals(4, out.size());
    assertTrue(out.contains("a:1"));
  }

  @Test
  void neverExceedsTarget() {
    List<String> out =
        SharedPeerBlend.blend(
            List.of("a:1", "b:1", "c:1"), List.of("x:1", "y:1", "z:1"), 4, 2);
    assertEquals(4, out.size());
  }
}
