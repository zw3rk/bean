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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SelectView;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #175 (leios follow fork-convergence). The definitive live RCA (ac3dd9d4) found bean orphaning
 * ~95% of its leios forges because the {@code --abandon-equal-height-fork} (#171) producer policy
 * abandoned its own forge to <em>any</em> different equal-height sibling — even one far outside the
 * Praos VRF-comparability window, which the {@link ChainOrder} deems incomparable (keep
 * first-seen). The decisive trace: at slot 3239458 bean switched its OWN {@code 134398@3239458} to
 * a peer's {@code 134398@3239500} — a 42-slot gap, ≫ the Conway {@code RestrictedVRFTiebreaker 5}
 * window — a switch onto a <em>worse</em>, later-slot sibling that then reorged (one of 248 reorgs
 * that re-anchored repeatedly to the same ancestor).
 *
 * <p>The fix gates the equal-height self-abandon on {@link ChainOrder#withinVrfWindow}: bean
 * abandons its forge only to a VRF-comparable in-window competitor (the common same-slot fork, so
 * #171's strand-escape is preserved), and keeps ours against an out-of-window sibling (matching
 * strict Praos), letting clause-1 longest-chain converge it by length instead of churning onto a
 * minority fork. It reuses the comparator's own window — no re-invented distance rule.
 */
final class Regression_175_equal_height_abandon_gated_to_vrf_window {

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static SelectView tip(long blockNo, long slot, int issuer, int vrf) {
    return new SelectView(blockNo, slot, fill(28, issuer), 0, fill(64, vrf));
  }

  // The no-relay / --abandon-equal-height-fork multi-peer PRODUCER (the live leios wiring).
  private final MultiPeerSelection producer =
      new MultiPeerSelection(ChainOrder.conway(), /* abandonOwnForkAtEqualHeight= */ true);

  @Test
  void doesNotAbandonToAnOutOfWindowEqualHeightSibling_theLiveRcaTrace() {
    // The exact live trace: our own forge at slot 3239458 vs a peer's equal-height block 42 slots
    // later (3239500) — well beyond the 5-slot window. Pre-#175 the abandon fired and bean switched
    // onto the worse, later sibling; the fix keeps ours.
    SelectView ourForge = tip(134_398L, 3_239_458L, 0xBE, 0x10);
    Map<String, SelectView> peer = Map.of("later", tip(134_398L, 3_239_500L, 0x77, 0x90));
    assertTrue(
        producer.bestPeer(ourForge, peer).isEmpty(),
        "an out-of-window equal-height sibling is incomparable under Praos — keep ours, don't"
            + " churn");
  }

  @Test
  void stillAbandonsToAnInWindowEqualHeightCompetitor_171StrandEscapePreserved() {
    // The genuine same-slot fork #171 targets: a competitor 3 slots away (within the 5-slot window)
    // still triggers the abandon, so the no-relay producer rejoins the network and escapes the
    // 100%-orphan strand exactly as before #175.
    SelectView ourForge = tip(4_410_509L, 115_555_946L, 0xBE, 0x11);
    Map<String, SelectView> peer = Map.of("near", tip(4_410_509L, 115_555_949L, 0x77, 0x90));
    assertEquals(
        Optional.of("near"),
        producer.bestPeer(ourForge, peer),
        "an in-window competing branch still abandons — #171 strand-escape intact");
  }

  @Test
  void keepsMinorityForkButConvergesByLengthWhenTheNetworkOutgrowsIt() {
    // Bean sits on the minority equal-height fork (adopted 134396@3239406); the canonical branch is
    // 204 slots earlier (3239202) — far out of window. We do NOT abandon to it (incomparable), so
    // no
    // churn. But the moment the canonical branch is strictly LONGER (clause-1 longest chain), bean
    // switches regardless of the window — convergence by length, unchanged by #175.
    SelectView ourMinority = tip(134_396L, 3_239_406L, 0xA0, 0x40);
    Map<String, SelectView> equalHeightCanonical =
        Map.of("canon", tip(134_396L, 3_239_202L, 0xC0, 0x40));
    assertTrue(
        producer.bestPeer(ourMinority, equalHeightCanonical).isEmpty(),
        "an out-of-window equal-height canonical sibling is not abandoned to — wait for length");

    Map<String, SelectView> longerCanonical =
        Map.of("canon", tip(134_397L, 3_239_202L, 0xC0, 0x40));
    assertEquals(
        Optional.of("canon"),
        producer.bestPeer(ourMinority, longerCanonical),
        "a strictly longer canonical chain still wins by clause-1 longest chain");
  }

  @Test
  void chainOrderWindowMatchesTheComparatorArming() {
    // withinVrfWindow reuses the comparator's own arming: in-window (≤5) true, out-of-window false.
    ChainOrder order = ChainOrder.conway();
    SelectView a = tip(100, 100, 0xA0, 0x10);
    assertTrue(order.withinVrfWindow(a, tip(100, 105, 0xB0, 0x10)), "5 slots apart is in-window");
    assertFalse(
        order.withinVrfWindow(a, tip(100, 106, 0xB0, 0x10)), "6 slots apart is out-of-window");
  }
}
