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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SelectView;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for the T10 abandon-arm ranking defect: the equal-height self-abandon used to rank
 * only the single globally-highest peer against ours, so when that peer was blocked (our own block
 * served back, or out of the VRF window) the whole race collapsed to empty even though a lesser
 * in-window sibling was a valid convergence target. The abandon is now a race over every
 * same-height in-window candidate (mirrors included), ranked by the unrestricted order; a mirror
 * can never win the race — when it does, our block is diffusing, so we keep ours.
 */
final class Regression_multipeer_abandon_ranks_all_window_admitted_peers {

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static SelectView tip(long blockNo, long slot, int issuer, int vrf) {
    return new SelectView(blockNo, slot, fill(28, issuer), 0, fill(64, vrf));
  }

  private final MultiPeerSelection producer =
      new MultiPeerSelection(ChainOrder.conway(), /* abandonOwnForkAtEqualHeight= */ true);

  @Test
  void abandonFallsThroughToALesserInWindowSibling() {
    SelectView ours = tip(100L, 1_000L, 0xBE, 0x80);
    Map<String, SelectView> peers = new LinkedHashMap<>();
    // Our own block served back: participates in the fold but ties ours, so the strictly
    // better in-window sibling below outranks it.
    peers.put("own", tip(100L, 1_000L, 0xBE, 0x80));
    // The globally highest distinct peer by VRF (0x10 < 0x40 < 0x80) — but 20 slots away, outside
    // the 5-slot Conway window, so incomparable.
    peers.put("far", tip(100L, 1_020L, 0x77, 0x10));
    // In-window (2 slots) and competing: the only eligible abandon target.
    peers.put("near", tip(100L, 1_002L, 0x77, 0x40));

    assertEquals(
        Optional.of("near"),
        producer.bestPeer(ours, peers),
        "the abandon must rank every window-admitted same-height peer, not only the global best");
  }

  @Test
  void abandonStillEmptyWhenNoPeerIsWindowAdmitted() {
    SelectView ours = tip(100L, 1_000L, 0xBE, 0x80);
    Map<String, SelectView> peers = new LinkedHashMap<>();
    peers.put("own", tip(100L, 1_000L, 0xBE, 0x80));
    peers.put("far", tip(100L, 1_020L, 0x77, 0x10));

    assertEquals(
        Optional.empty(),
        producer.bestPeer(ours, peers),
        "with every distinct peer out of window there is no evidence-based target — keep ours");
  }
}
