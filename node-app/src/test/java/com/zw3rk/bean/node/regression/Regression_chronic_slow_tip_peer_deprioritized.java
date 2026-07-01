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
import com.zw3rk.bean.node.p2p.PeerHealth;
import com.zw3rk.bean.node.p2p.PeerHealth.Observation;
import com.zw3rk.bean.node.p2p.PeerHealth.Thresholds;
import com.zw3rk.bean.node.p2p.PeerHealth.Verdict;
import com.zw3rk.bean.node.p2p.TipDeliveryTracker;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression — the residual after pipelining (Part A) was <b>steady-state chronic-slow-peer
 * lag</b>: the multi-peer follow ranked peer retention/eviction by <em>adoption-recency</em>
 * ({@code MultiPeerFollower.lastServedAtMillis}, stamped only on the cross-peer fork-choice winner;
 * and the coarse {@code PeerHealth} 3-block/30-s gates), so a peer that is always on the right
 * chain but consistently a few seconds slow to hand us each new tip was indistinguishable from a
 * fast one — yet it drags the producer's tip back just enough to lose the forge propagation race
 * (lode/plan/adoption-latency.md Part B).
 *
 * <p>Increment 1 adds the missing signal — a per-peer tip-delivery-lag EWMA ({@link
 * TipDeliveryTracker}) — and Increment 3 lets it drive retention + a new {@link
 * Verdict#EVICT_SLOW_TIP} eviction, behind {@code --peer-rank tip-delivery} (default ADOPTION =
 * byte-identical). This pins the two load-bearing properties as a synthetic ground truth (no
 * network, hand-computable): a chronically-slow-but-on-chain peer is deprioritised once the mode is
 * on, and — crucially — the chain-adoption fork choice ({@code MultiPeerSelection.bestPeer} folding
 * the Praos {@code ChainOrder}) is <b>completely independent</b> of the tip-delivery signal, so the
 * ranking change never alters which chain we accept.
 */
final class Regression_chronic_slow_tip_peer_deprioritized {

  // The tip-delivery-mode thresholds (mirrors MultiPeerFollower.HEALTH_THRESHOLDS_TIP): coarse
  // gates
  // unchanged (3 blocks / 8 s grace / 30 s silent / keep 4) PLUS a 4 s slow-tip eviction.
  private static final Thresholds TIP = new Thresholds(3, 8_000, 30_000, 4, OptionalLong.of(4_000));
  // The default (ADOPTION) thresholds — slow-tip gate disabled ⇒ the legacy behaviour.
  private static final Thresholds DEFAULT = new Thresholds(3, 8_000, 30_000, 4);

  @Test
  void aChronicallySlowButOnChainPeerIsDeprioritisedOnlyOnceTheModeIsOn() {
    // Drive a realistic sequence through the REAL tracker: 'fast' delivers each new height first;
    // 'slow' delivers the SAME height 6 s later, every time. Both stay on the one canonical chain.
    TipDeliveryTracker tracker = new TipDeliveryTracker(0.5, 3); // 3-sample hysteresis, real alpha
    long now = 0;
    long height = 1000;
    for (int i = 0; i < 8; i++) {
      tracker.record("fast", height, now); // first to deliver height ⇒ lag 0
      tracker.record("slow", height, now + 6_000); // 6 s behind the field, consistently
      height++;
      now +=
          20_000; // Preview inter-block gap (~20 s at f=0.05) — sparse, but 'slow' is always late
    }

    // The tracker has learned the split: 'fast' ~0 ms, 'slow' ~6 s behind the field.
    double fastLag = tracker.smoothedMillis("fast").orElseThrow();
    double slowLag = tracker.smoothedMillis("slow").orElseThrow();
    assertTrue(fastLag < 500.0, "fast deliverer ≈ 0 ms behind, was " + fastLag);
    assertTrue(slowLag > 4_000.0, "slow deliverer well past the 4 s gate, was " + slowLag);

    // BOTH peers are AT the network tip (0 blocks behind) — the coarse block/silent gates can never
    // catch the slow one. Only the tip-delivery signal distinguishes them.
    long bestHeight = height - 1;
    Observation fast = onChainWithTipLag("fast", bestHeight, now, fastLag);
    Observation slow = onChainWithTipLag("slow", bestHeight, now, slowLag);

    // ADOPTION (default): the slow peer is HEALTHY — indistinguishable from fast (the regression).
    assertEquals(Verdict.HEALTHY, PeerHealth.verdict(slow, bestHeight, now, DEFAULT));
    assertEquals(Verdict.HEALTHY, PeerHealth.verdict(fast, bestHeight, now, DEFAULT));

    // TIP_DELIVERY: the chronic-slow-but-on-chain peer is now deprioritised; the fast one is kept.
    assertEquals(Verdict.EVICT_SLOW_TIP, PeerHealth.verdict(slow, bestHeight, now, TIP));
    assertEquals(Verdict.HEALTHY, PeerHealth.verdict(fast, bestHeight, now, TIP));
  }

  @Test
  void chainAdoptionIsIndependentOfTheTipDeliveryRanking() {
    // The fork choice must pick the strictly-best VALID chain regardless of who delivers fastest —
    // tip-delivery ranking changes only which peers we KEEP, never which chain we ADOPT. Here the
    // *slow* deliverer happens to be on the strictly-longer chain: it MUST still win adoption.
    MultiPeerSelection selection = new MultiPeerSelection(ChainOrder.conway());
    SelectView ours = view(100, 100, 0xA0, 0x40);
    Map<String, SelectView> tips =
        Map.of(
            "fast", view(101, 101, 0xB0, 0x10), // fastest deliverer, shorter chain
            "slow", view(103, 103, 0xC0, 0xFF)); // chronic-slow deliverer, but strictly longer
    assertEquals(
        Optional.of("slow"),
        selection.bestPeer(ours, tips),
        "bestPeer folds ChainOrder only — the tip-delivery lag plays no part");
  }

  /** A peer at the network tip (0 blocks behind) with a known smoothed tip-delivery lag. */
  private static Observation onChainWithTipLag(
      String id, long height, long now, double tipLagMillis) {
    return new Observation(
        id, OptionalLong.of(height), now, 0L, java.util.OptionalDouble.of(tipLagMillis));
  }

  private static SelectView view(long blockNo, long slot, int issuer, int vrf) {
    return new SelectView(blockNo, slot, filled(28, issuer), 0, filled(64, vrf));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
