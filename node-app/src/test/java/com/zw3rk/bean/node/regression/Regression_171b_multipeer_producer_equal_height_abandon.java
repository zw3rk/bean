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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SelectView;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #171 (Part B) — the MULTI-PEER producer counterpart of the single-peer {@code
 * SinglePeerForkReorg} equal-height self-abandon. The RCA ({@code
 * lode/research/consensus/forge-fragility-rca.md}) found that {@code followMultiPeer} wired {@code
 * new MultiPeerSelection(ChainOrder.conway())} — the STRICT Praos order — for every path, including
 * a producer. On a NAT'd edge producer (the leios/magic-164 node, no {@code --relay}) that cannot
 * diffuse its own forge, strict selection is fatal at exactly equal height: when our tip is our own
 * forged block and it happens to win the VRF tiebreak, strict Praos keeps it, we re-forge on it,
 * and our un-diffusable private fork stays ahead of the network's competing branch forever (the
 * #114 100%-orphan strand) — bean never adopts the real chain, so it never lands an adopted block.
 *
 * <p>The fix threads the {@code abandonOwnForkAtEqualHeight} producer policy into the multi-peer
 * selection: at equal height a DIFFERENT (competing network) branch is preferred over our own
 * forge, so bean rejoins the network chain the instant the network matches our height. This
 * regression pins the exact forge-on-fork scenario from the RCA (a leader-slot block forged on a
 * stale/own fork while the network competes at equal height) and asserts the STRICT selection
 * strands us (documents the bug) while the PRODUCER selection abandons to the network (pins the
 * fix). It fails against the pre-#171 wiring (which had only the strict constructor).
 */
final class Regression_171b_multipeer_producer_equal_height_abandon {

  // The strict order every path used pre-#171 — the bug is that a producer used THIS.
  private final MultiPeerSelection strict = new MultiPeerSelection(ChainOrder.conway());
  // The no-relay multi-peer producer wiring: abandonOwnForkAtEqualHeight = true.
  private final MultiPeerSelection producer =
      new MultiPeerSelection(ChainOrder.conway(), /* abandonOwnForkAtEqualHeight= */ true);

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static SelectView tip(long blockNo, long slot, int issuer, int vrf) {
    return new SelectView(blockNo, slot, fill(28, issuer), 0, fill(64, vrf));
  }

  @Test
  void strictStrandsTheProducerOnItsForkButTheProducerAbandonsToTheNetwork() {
    // Our tip is the block WE just forged (block 4410509 at its leader slot) with a low VRF, so it
    // WINS the strict Praos tiebreak. The network produced its own block at the same height on a
    // competing fork (a different issuer, higher VRF) — the branch our peers are actually on.
    SelectView ourForge = tip(4_410_509L, 115_555_946L, 0xBE, 0x11);
    // Insertion-ordered (peerA first): the abandon race ranks same-height peers with the
    // unrestricted order, which ties on identical issuer+VRF, and a tie keeps the first entry
    // iterated. Map.of randomises iteration per JVM, which made the winner flip between runs.
    Map<String, SelectView> peersOnNetworkFork = new LinkedHashMap<>();
    peersOnNetworkFork.put("peerA", tip(4_410_509L, 115_555_949L, 0x77, 0x90));
    peersOnNetworkFork.put("peerB", tip(4_410_509L, 115_555_950L, 0x77, 0x90));

    // Pre-#171 (strict): our fork wins the tiebreak, so bean keeps it — the orphan strand. bean
    // would re-forge on top and never rejoin the network. This is the fatal behaviour.
    assertTrue(
        strict.bestPeer(ourForge, peersOnNetworkFork).isEmpty(),
        "the pre-#171 strict selection keeps our un-diffusable equal-height fork (the bug)");

    // The fix: the no-relay producer abandons its own fork for the network's equal-height branch,
    // so the next leader slot forges on the adopted network tip — a landable block.
    assertEquals(
        Optional.of("peerA"),
        producer.bestPeer(ourForge, peersOnNetworkFork),
        "the multi-peer producer abandons its equal-height fork and rejoins the network");
  }

  @Test
  void theProducerNeverForgesOnOrAdoptsAStrictlyShorterOrShorterLosingFork() {
    // Guardrails so the abandon never adopts the WRONG fork:
    //  (a) a strictly-shorter peer set is NEVER adopted — our newest block may still land;
    //  (b) a peer that has ADOPTED our block (same view) is not a competing fork — our block is
    //      diffusing and winning, so we keep it rather than churn to an identical chain.
    SelectView ours = tip(4_410_510L, 115_555_970L, 0xBE, 0x05);
    assertTrue(
        producer
            .bestPeer(ours, Map.of("behind", tip(4_410_509L, 115_555_950L, 0x77, 0x00)))
            .isEmpty(),
        "never abandon to a strictly shorter chain");
    assertTrue(
        producer
            .bestPeer(ours, Map.of("mirror", tip(4_410_510L, 115_555_970L, 0xBE, 0x05)))
            .isEmpty(),
        "a peer serving our own block back is not an abandon trigger");
  }
}
